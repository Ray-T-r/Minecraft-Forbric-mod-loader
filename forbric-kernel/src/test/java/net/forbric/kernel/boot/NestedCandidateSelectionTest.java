package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.*;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import net.fabricmc.api.EnvType;
import net.forbric.api.CompatibilityFindings;
import net.forbric.kernel.fabric.FabricModDiscovery;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.*;

@ResourceLock("ModCatalog") @ResourceLock("system-properties")
class NestedCandidateSelectionTest {
	@TempDir Path root;
	@BeforeEach @AfterEach void reset() {
		DuplicateModArbiter.reset(); MultiLoaderArbiter.reset(); CompatibilityFindings.reset();
		KernelBundledJars.mixinExtrasVersionForTests(null);
		for (String property : List.of("forbric.modOwner", "forbric.dupeIdPreference", "forbric.nestedDupePreference",
				"forbric.multiLoaderPreference", "forbric.arbitrationMaxNodes", "forbric.arbitrationTimeoutMillis")) System.clearProperty(property);
	}
	private Path mods() throws Exception { Path mods = root.resolve("mods"); Files.createDirectories(mods); return mods; }
	private Path install(String name, byte[] bytes) throws Exception { Path path = mods().resolve(name); Files.write(path, bytes); return path; }
	private DuplicateModArbiter.Decision decide() throws Exception { return DuplicateModArbiter.arbitrate(mods(), EnvType.CLIENT); }

	@Test void manifestlessRuntimeBundleLoadsItsDeclaredLibrariesWithoutInventingAModIdentity() throws Exception {
		String path = "META-INF/jarjar/stdlib.jar";
		String metadata = "{\"jars\":[{\"path\":\"" + path + "\",\"identifier\":{\"group\":\"example\",\"artifact\":\"stdlib\"},"
				+ "\"version\":{\"range\":\"[1,2)\",\"artifactVersion\":\"1\"}}]}";
		Path bundle = install("runtime-all.jar", bytes(Map.of(path, bytes(Map.of("example/Runtime.class", type("example/Runtime"))),
				"META-INF/jarjar/metadata.json", metadata.getBytes(StandardCharsets.UTF_8))));
		install("unrelated-library.jar", bytes(Map.of("ignored.marker", new byte[] {1})));
		String hash = NestedCandidateInventory.digest(bundle);
		var decision = decide(); var plan = DuplicateModArbiter.currentPlan();
		assertNotNull(plan); assertEquals(JointCandidateSelector.Status.SOLVED, plan.selection().status());
		assertTrue(plan.selected().contains(bundle.toAbsolutePath()));
		assertTrue(plan.inventory().nodes().get(bundle.toAbsolutePath()).claim().modIds().isEmpty());
		assertEquals(1, plan.nestedFiles().size()); assertTrue(decision.ownerByModId().isEmpty());
		assertEquals(hash, NestedCandidateInventory.digest(bundle)); assertTrue(plan.verify(plan.nestedFiles()));
		try (var loader = new java.net.URLClassLoader(new java.net.URL[] {plan.nestedFiles().getFirst().toUri().toURL()}, null)) {
			assertEquals("example.Runtime", loader.loadClass("example.Runtime").getName());
		}
	}

	/**
	 * A refused MinecraftForge build is never read as a plain library. Its jar can carry JarJar metadata too (a
	 * kotlinforforge-style {@code -all} jar, or any Forge mod with jar-in-jar), and a manifestless bundle's children are
	 * kept and loaded; a refused jar's must not be. Red-checked: with the bundle test asking for no owner instead of an
	 * unowned claim, the refused jar was selected and its child extracted.
	 */
	@Test void aRefusedMinecraftForgeBuildIsNotALibraryBundle() throws Exception {
		String path = "META-INF/jarjar/stdlib.jar";
		String metadata = "{\"jars\":[{\"path\":\"" + path + "\",\"identifier\":{\"group\":\"example\",\"artifact\":\"stdlib\"},"
				+ "\"version\":{\"range\":\"[1,2)\",\"artifactVersion\":\"1\"}}]}";
		String toml = "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"onlyforge\"\nversion=\"1\"\n";
		Path refused = install("onlyforge-all.jar", bytes(Map.of(path, bytes(Map.of("example/Runtime.class", type("example/Runtime"))),
				"META-INF/jarjar/metadata.json", metadata.getBytes(StandardCharsets.UTF_8),
				"META-INF/mods.toml", toml.getBytes(StandardCharsets.UTF_8))));
		install("other.jar", fabric("other", "1", Map.of(), "", Map.of()));
		decide(); var plan = DuplicateModArbiter.currentPlan();
		assertTrue(MultiLoaderArbiter.refused(refused));
		assertFalse(MultiLoaderArbiter.claimOf(refused).unowned());
		assertNotNull(plan);
		assertFalse(plan.selected().contains(refused.toAbsolutePath()), "a refused jar is not a candidate");
		assertEquals(List.of(), plan.nestedFiles(), "nor are the jars it carries");
	}

	@Test void sameBasenameWithDifferentContentGetsTwoStablePhysicalFiles() throws Exception {
		byte[] a = fabric("lib_a", "1", Map.of(), "", Map.of());
		byte[] b = fabric("lib_b", "1", Map.of(), "", Map.of());
		Path first = install("a.jar", fabric("a", "1", Map.of("META-INF/jars/shared.jar", a), "", Map.of()));
		Path second = install("b.jar", fabric("b", "1", Map.of("META-INF/jars/shared.jar", b), "", Map.of()));
		String firstHash = NestedCandidateInventory.digest(first), secondHash = NestedCandidateInventory.digest(second);
		decide(); NestedCandidatePlan plan = DuplicateModArbiter.currentPlan();
		assertEquals(2, plan.nestedFiles().size());
		assertNotEquals(plan.nestedFiles().get(0).getParent(), plan.nestedFiles().get(1).getParent());
		assertTrue(plan.nestedFiles().stream().allMatch(p -> p.getFileName().toString().equals("shared.jar")));
		assertEquals(firstHash, NestedCandidateInventory.digest(first)); assertEquals(secondHash, NestedCandidateInventory.digest(second));
		FabricModDiscovery discovery = new FabricModDiscovery(EnvType.CLIENT, root.resolve("legacy-cache")); discovery.discover(mods());
		assertEquals(Set.of("a", "b", "lib_a", "lib_b"), discovery.getContainers().stream().map(c -> c.getMetadata().getId()).collect(java.util.stream.Collectors.toSet()));
		assertTrue(plan.verify(discovery.getClasspathJars()));
		assertFalse(Files.exists(root.resolve("legacy-cache")), "planned discovery must not extract through the old name/size cache");
	}

	@Test void oneSharedChildKeepsBothParentEdgesButIsLoadedOnce() throws Exception {
		byte[] shared = fabric("shared", "1", Map.of(), "", Map.of());
		install("a.jar", fabric("a", "1", Map.of("META-INF/jars/shared.jar", shared), "", Map.of()));
		install("b.jar", fabric("b", "1", Map.of("META-INF/jars/shared.jar", shared), "", Map.of()));
		decide(); var plan = DuplicateModArbiter.currentPlan();
		assertEquals(1, plan.nestedFiles().size());
		Path child = plan.nestedFiles().getFirst();
		assertEquals(2, plan.inventory().edges().stream().filter(e -> e.child().equals(child)).count());
		assertEquals(KernelModCatalog.UNKNOWN_PARENT, KernelModCatalog.bundledBy(child.toString(), mods()), "shared content must not invent a single parent");
		FabricModDiscovery discovery = new FabricModDiscovery(EnvType.CLIENT, root.resolve("old")); discovery.discover(mods());
		assertEquals(1, discovery.getContainers().stream().filter(c -> c.getMetadata().getId().equals("shared")).count());
	}
	@Test void selectedParentIdentitySurvivesContentAddressedExtraction() throws Exception {
		Path parent = install("api.jar", fabric("fabric-api", "1", Map.of("META-INF/jars/module.jar", fabric("module", "1", Map.of(), "", Map.of())), "", Map.of()));
		decide(); var plan = DuplicateModArbiter.currentPlan(); Path child = plan.nestedFiles().getFirst();
		assertEquals("fabric-api", KernelModCatalog.bundledBy(child.toString(), mods()));
		assertEquals("", KernelModCatalog.bundledBy(parent.toString(), mods()));
		assertTrue(plan.bundledBy(root.resolve("never-selected.jar")).isEmpty());
	}

	@Test void aChildOfAnUnselectedParentCannotActivateItsParentOrLeakOntoTheClasspath() throws Exception {
		Path neo = install("host-neo.jar", neo("host", "1", Map.of(), Map.of(), Map.of()));
		Path fabric = install("host-fabric.jar", fabric("host", "1",
				Map.of("META-INF/jars/ghost.jar", fabric("ghost", "1", Map.of(), "", Map.of())), "", Map.of()));
		var decision = decide(); var plan = DuplicateModArbiter.currentPlan();
		assertFalse(decision.suppressed(neo)); assertTrue(decision.suppressed(fabric));
		assertTrue(plan.nestedFiles().isEmpty());
		assertTrue(plan.inventory().nodes().values().stream().anyMatch(n -> n.claim() != null && n.claim().modIds().contains("ghost")));
		FabricModDiscovery discovery = new FabricModDiscovery(EnvType.CLIENT, root.resolve("old")); discovery.discover(mods());
		assertTrue(discovery.getContainers().isEmpty());
	}

	@Test void aSodiumStyleWrapperAndSameIdPayloadStayTogetherWithoutCompetingForTheIdentity() throws Exception {
		byte[] payload = neo("sodium", "1", Map.of(), Map.of(), Map.of("payload.marker", new byte[] {1}));
		Path wrapper = install("sodium.jar", neo("sodium", "1", Map.of("META-INF/jarjar/implementation.jar", payload), Map.of(), Map.of()));
		var decision = decide(); var plan = DuplicateModArbiter.currentPlan();
		assertEquals(JointCandidateSelector.Status.SOLVED, plan.selection().status());
		assertFalse(decision.suppressed(wrapper)); assertEquals(1, plan.nestedFiles().size());
		assertFalse(decision.suppressed(plan.nestedFiles().getFirst()));
		assertTrue(plan.inventory().edges().getFirst().payload());
		assertTrue(plan.verify(plan.nestedFiles()));
		assertTrue(decision.ownerByModId().isEmpty(), () -> "a wrapper and its own same-id payload are one mod, not a duplicate: " + decision.ownerByModId());
		assertTrue(decision.crossEcosystemIds().isEmpty());
		assertFalse(Files.exists(root.resolve(DuplicateModArbiter.OVERRIDE_FILE)), "a single wrapper+payload mod must not generate forbric-mods.txt");
		assertFalse(Files.exists(root.resolve(".forbric-kernel").resolve("merge-report.txt")), "a single wrapper+payload mod must not generate merge-report.txt");
		try (ZipFile zip = new ZipFile(plan.nestedFiles().getFirst().toFile())) { assertNotNull(zip.getEntry("payload.marker")); }

		// Control: add a Fabric build of the same id beside the NeoForge wrapper+payload; NOW it is a real cross-ecosystem contest.
		reset();
		Path fabricBuild = install("sodium-fabric.jar", fabric("sodium", "1", Map.of(), "", Map.of()));
		var cross = decide();
		assertTrue(cross.suppressed(fabricBuild));
		assertFalse(cross.suppressed(wrapper));
		assertEquals(wrapper.toAbsolutePath(), cross.ownerByModId().get("sodium"));
		assertEquals(Set.of("sodium"), cross.crossEcosystemIds());
		assertTrue(Files.exists(root.resolve(DuplicateModArbiter.OVERRIDE_FILE)));
		assertTrue(Files.readString(root.resolve(DuplicateModArbiter.OVERRIDE_FILE)).contains("# sodium = neoforge"));
		assertTrue(Files.exists(root.resolve(".forbric-kernel").resolve("merge-report.txt")));
	}

	@Test void aNestedDependencyCanForceChangingTheTopLevelWinner() throws Exception {
		Path preferred = install("host-neo.jar", neo("host", "1", Map.of("META-INF/jarjar/shared.jar",
				neo("shared", "1", Map.of(), Map.of(), Map.of())), Map.of(), Map.of()));
		Path alternative = install("host-fabric.jar", fabric("host", "1", Map.of("META-INF/jars/shared.jar",
				fabric("shared", "2", Map.of(), "", Map.of())), "", Map.of()));
		install("consumer.jar", fabric("consumer", "1", Map.of(), ",\"depends\":{\"shared\":\">=2\"}", Map.of()));
		var decision = decide(); var plan = DuplicateModArbiter.currentPlan();
		assertEquals(JointCandidateSelector.Status.SOLVED, plan.selection().status());
		assertTrue(decision.suppressed(preferred)); assertFalse(decision.suppressed(alternative));
		assertEquals("2", plan.inventory().nodes().get(plan.nestedFiles().getFirst()).claim().versionOf("shared"));
	}

	@Test void jarJarRangesChooseOneArtifactAndActualDiscoveryDoesNotChooseTheHighestAgain() throws Exception {
		byte[] one = bytes(Map.of("version.txt", "one".getBytes(StandardCharsets.UTF_8)));
		byte[] two = bytes(Map.of("version.txt", "two".getBytes(StandardCharsets.UTF_8)));
		install("a.jar", neo("a", "1", Map.of("META-INF/jarjar/lib-1.jar", one),
				Map.of("META-INF/jarjar/lib-1.jar", new NestedCandidateInventory.Coordinate("example:lib", "[1,2)", "1")), Map.of()));
		install("b.jar", neo("b", "1", Map.of("META-INF/jarjar/lib-2.jar", two),
				Map.of("META-INF/jarjar/lib-2.jar", new NestedCandidateInventory.Coordinate("example:lib", "[1,3)", "2")), Map.of()));
		var decision = decide(); var plan = DuplicateModArbiter.currentPlan();
		assertEquals(JointCandidateSelector.Status.SOLVED, plan.selection().status());
		assertEquals(1, plan.nestedFiles().size()); assertEquals("lib-1.jar", plan.nestedFiles().getFirst().getFileName().toString());
		System.setProperty("forbric.nestedDupePreference", "fabric,minecraftforge,neoforge");
		assertSame(decision, DuplicateModArbiter.arbitrateNested(EnvType.CLIENT, plan.nestedFiles()));
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
	}

	@Test void aFabricParentAlsoDiscoversJarJarMetadataPathsOutsideTheUsualDirectories() throws Exception {
		String path = "private-libraries/unusual-location.jar";
		String metadata = "{\"jars\":[{\"path\":\"" + path + "\",\"identifier\":{\"group\":\"example\",\"artifact\":\"library\"},"
				+ "\"version\":{\"range\":\"[2,3)\",\"artifactVersion\":\"2\"}}]}";
		install("fabric-parent.jar", fabric("parent", "1", Map.of(), ",\"depends\":{\"library\":\">=2\"}",
				Map.of(path, fabric("library", "2", Map.of(), "", Map.of()),
						"META-INF/jarjar/metadata.json", metadata.getBytes(StandardCharsets.UTF_8))));
		decide(); var plan = DuplicateModArbiter.currentPlan();
		assertEquals(JointCandidateSelector.Status.SOLVED, plan.selection().status());
		assertEquals(1, plan.nestedFiles().size(), "JarJar declarations do not depend on which ecosystem owns the parent");
		assertEquals(path, plan.inventory().edges().getFirst().entry());
		FabricModDiscovery discovery = new FabricModDiscovery(EnvType.CLIENT, root.resolve("legacy")); discovery.discover(mods());
		assertEquals(Set.of("parent", "library"), discovery.getContainers().stream().map(c -> c.getMetadata().getId()).collect(java.util.stream.Collectors.toSet()));
		assertTrue(plan.verify(discovery.getClasspathJars()));
	}

	@Test void aRootCannotSupplyAClassThatOnlyItsSuppressedNestedCandidateContains() throws Exception {
		byte[] only = type("dep/OnlyInFabric");
		byte[] helper = fabric("helper", "1", Map.of(), "", Map.of("dep/OnlyInFabric.class", only));
		Path preferred = install("dep-neo.jar", neo("dep", "1", Map.of("META-INF/jarjar/helper.jar", helper), Map.of(), Map.of()));
		Path alternative = install("dep-fabric.jar", fabric("dep", "1", Map.of(), "", Map.of("dep/OnlyInFabric.class", only)));
		install("helper-neo.jar", neo("helper", "1", Map.of(), Map.of(), Map.of()));
		String config = "{\"required\":true,\"package\":\"app.mixin\",\"mixins\":[\"Need\"]}";
		install("app.jar", fabric("app", "1", Map.of(), ",\"depends\":{\"dep\":\"*\"},\"mixins\":[\"need.mixins.json\"]",
				Map.of("need.mixins.json", config.getBytes(StandardCharsets.UTF_8), "app/mixin/Need.class", mixin("app/mixin/Need", "dep/OnlyInFabric"))));
		System.setProperty("forbric.modOwner", "helper=neoforge");
		var decision = decide();
		assertTrue(decision.suppressed(preferred)); assertFalse(decision.suppressed(alternative));
		assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status());
	}

	@Test void replacingASelectedCacheFileIsDetectedWithoutReArbitrating() throws Exception {
		install("a.jar", fabric("a", "1", Map.of("META-INF/jars/child.jar", fabric("child", "1", Map.of(), "", Map.of())), "", Map.of()));
		var decision = decide(); var plan = DuplicateModArbiter.currentPlan(); Path selected = plan.nestedFiles().getFirst();
		Files.write(selected, fabric("different", "2", Map.of(), "", Map.of()));
		assertFalse(plan.verify(plan.nestedFiles()));
		assertSame(decision, DuplicateModArbiter.arbitrateNested(EnvType.CLIENT, plan.nestedFiles()));
		assertTrue(CompatibilityFindings.confirmedRequired().stream().anyMatch(f -> f.id().equals("arbitration:materialization")));
	}

	@Test void aMissingOrOutOfRangeDependencyWithNoContestIsLeftToTheDependencyAudit() throws Exception {
		// gate-m20's shape: an ordinary pack whose only issue is a dependency nobody installed. DependencyAudit
		// warns and offers its dialog; arbitration has no choice to make and must not turn it into a launch stop.
		install("lonely.jar", fabric("lonely", "1", Map.of(), ",\"depends\":{\"forbricnosuchmod\":\"*\"}", Map.of()));
		install("wants-new.jar", fabric("wants_new", "1", Map.of(), ",\"depends\":{\"old\":\">=5\"}", Map.of()));
		install("old.jar", fabric("old", "4", Map.of(), "", Map.of()));
		var decision = decide(); var plan = DuplicateModArbiter.currentPlan();
		assertEquals(JointCandidateSelector.Status.SOLVED, plan.selection().status());
		assertTrue(decision.suppressedJars().isEmpty());
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty(), () -> CompatibilityFindings.all().toString());
		assertTrue(CompatibilityFindings.all().stream().noneMatch(f -> f.id().startsWith("arbitration:")), () -> CompatibilityFindings.all().toString());
	}

	@Test void aDependencySpelledTheOtherEcosystemsWayIsTheSameLibraryHereToo() throws Exception {
		// gate-m20's second canary: DependencyAudit already calls forbric_dep_canary and forbricdepcanary one mod.
		install("forbricdepcanary.jar", fabric("forbricdepcanary", "1.0.0", Map.of(), "", Map.of()));
		install("forbriccrosseco.jar", fabric("forbriccrosseco", "1", Map.of(), ",\"depends\":{\"forbric_dep_canary\":\">=1.0.0\"}", Map.of()));
		decide();
		assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status());
		assertTrue(CompatibilityFindings.all().stream().noneMatch(f -> f.id().startsWith("arbitration:")), () -> CompatibilityFindings.all().toString());
	}

	@Test void aRespelledVersionRequirementStillSteersTheContestedChoice() throws Exception {
		Path preferred = install("foobar-neo.jar", neo("foobar", "1", Map.of(), Map.of(), Map.of()));
		Path wanted = install("foobar-fabric.jar", fabric("foobar", "2", Map.of(), "", Map.of()));
		install("consumer.jar", fabric("consumer", "1", Map.of(), ",\"depends\":{\"foo_bar\":\">=2\"}", Map.of()));
		var decision = decide();
		assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status());
		assertTrue(decision.suppressed(preferred)); assertFalse(decision.suppressed(wanted));
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
	}

	@Test void anAmbiguousRespellingIsNotGuessedAt() throws Exception {
		// Two different mods collapse to the requested key: ModIds declines, so arbitration must not pick one.
		Path first = install("foobar.jar", fabric("foobar", "1", Map.of(), "", Map.of()));
		Path second = install("foo-dot-bar.jar", neo("foo.bar", "1", Map.of(), Map.of(), Map.of()));
		install("consumer.jar", fabric("consumer", "1", Map.of(), ",\"depends\":{\"foo_bar\":\">=2\"}", Map.of()));
		var decision = decide();
		assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status());
		assertFalse(decision.suppressed(first)); assertFalse(decision.suppressed(second));
		assertTrue(CompatibilityFindings.all().stream().noneMatch(f -> f.id().startsWith("arbitration:")));
	}

	@Test void aMalformedJarJarRangeIsUnprovedInsteadOfAbortingTheBoot() throws Exception {
		for (String range : List.of("[1.0", "[]")) {
			reset();
			byte[] lib = bytes(Map.of("version.txt", range.getBytes(StandardCharsets.UTF_8)));
			install("parent.jar", neo("parent", "1", Map.of("META-INF/jarjar/lib.jar", lib),
					Map.of("META-INF/jarjar/lib.jar", new NestedCandidateInventory.Coordinate("example:lib", range, "1")), Map.of()));
			decide(); var plan = DuplicateModArbiter.currentPlan();
			assertEquals(JointCandidateSelector.Status.UNPROVED, plan.selection().status(), range);
			assertEquals(1, plan.nestedFiles().size(), "the library is still loaded, as the legacy extractor did");
			assertTrue(plan.selection().uncertain().stream().anyMatch(r -> r.detail().contains("malformed JarJar version range")), range);
			assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
			Files.delete(mods().resolve("parent.jar"));
		}
	}

	/**
	 * The xaero pair on the families that load: two parents name their own platform artifact of one shared mod id.
	 * The real pair was a MinecraftForge minimap, now refused (see {@link #xaeroForgePair}); its Fabric build nests
	 * through JiJ, and here also names the artifact in JarJar metadata, as a multiloader-built Fabric jar can.
	 */
	private void xaeroPair() throws Exception {
		install("xaerominimap-fabric.jar", fabric("xaerominimap", "26.5.1", Map.of("META-INF/jars/xaerolib-fabric.jar", fabric("xaerolib", "1.7.3", Map.of(), "", Map.of())), "",
				Map.of("META-INF/jarjar/metadata.json", jarJar(Map.of("META-INF/jars/xaerolib-fabric.jar",
						new NestedCandidateInventory.Coordinate("xaero.lib:xaerolib-fabric-26.2", "[1.7.3,)", "1.7.3"))))));
		xaeroWorldMap();
	}
	/** The real xaero pair: the MinecraftForge minimap that Stage 3 refuses, beside the NeoForge world map. */
	private Path xaeroForgePair() throws Exception {
		Path minimap = install("xaerominimap-forge.jar", forge("xaerominimap", "26.5.1", Map.of("META-INF/jarjar/xaerolib-forge.jar", forge("xaerolib", "1.7.3", Map.of(), Map.of(), Map.of())),
				Map.of("META-INF/jarjar/xaerolib-forge.jar", new NestedCandidateInventory.Coordinate("xaero.lib:xaerolib-forge-26.2", "[1.7.3,)", "1.7.3")), Map.of()));
		xaeroWorldMap();
		return minimap;
	}
	private void xaeroWorldMap() throws Exception {
		install("xaeroworldmap-neoforge.jar", neo("xaeroworldmap", "1.46.0", Map.of("META-INF/jarjar/xaerolib-neoforge.jar", neo("xaerolib", "1.7.3", Map.of(), Map.of(), Map.of())),
				Map.of("META-INF/jarjar/xaerolib-neoforge.jar", new NestedCandidateInventory.Coordinate("xaero.lib:xaerolib-neoforge-26.2", "[1.7.0,1.8)", "1.7.3")), Map.of()));
	}
	private net.forbric.api.Ecosystem selectedFamily(String id) {
		var plan = DuplicateModArbiter.currentPlan();
		var chosen = plan.inventory().nodes().values().stream().filter(n -> plan.selected().contains(n.path()) && n.claim() != null
				&& n.claim().modIds().contains(id)).toList();
		assertEquals(1, chosen.size(), () -> id + " selected " + chosen);
		return chosen.getFirst().claim().ecosystem();
	}

	@Test void samePlatformLibraryUnderTwoPlatformArtifactsFollowsTheNestedPreference() throws Exception {
		xaeroPair();
		decide();
		assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status());
		assertEquals(net.forbric.api.Ecosystem.NEOFORGE, selectedFamily("xaerolib"));
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty(), () -> CompatibilityFindings.all().toString());
		// The order is a preference among satisfying builds, not an artifact the first-sorted identity forced.
		reset(); System.setProperty("forbric.nestedDupePreference", "fabric,neoforge");
		xaeroPair(); decide();
		assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status());
		assertEquals(net.forbric.api.Ecosystem.FABRIC, selectedFamily("xaerolib"));
		reset(); System.setProperty("forbric.modOwner", "xaerolib=fabric");
		xaeroPair(); decide();
		assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status());
		assertEquals(net.forbric.api.Ecosystem.FABRIC, selectedFamily("xaerolib"));
		// The real MinecraftForge minimap is refused, so its xaerolib-forge never enters the contest: neither a
		// MinecraftForge-first order nor a pin to it (dropped as it is read) can choose it.
		for (String setting : List.of("forbric.nestedDupePreference=minecraftforge,neoforge,fabric", "forbric.modOwner=xaerolib=minecraftforge")) {
			reset(); Files.deleteIfExists(mods().resolve("xaerominimap-fabric.jar"));
			System.setProperty(setting.substring(0, setting.indexOf('=')), setting.substring(setting.indexOf('=') + 1));
			Path minimap = xaeroForgePair(); decide(); var plan = DuplicateModArbiter.currentPlan();
			assertTrue(MultiLoaderArbiter.refused(minimap), setting);
			assertEquals(JointCandidateSelector.Status.SOLVED, plan.selection().status(), setting);
			assertEquals(net.forbric.api.Ecosystem.NEOFORGE, selectedFamily("xaerolib"), setting);
			assertEquals(1, plan.inventory().nodes().values().stream().filter(n -> n.claim() != null && n.claim().modIds().contains("xaerolib")).count(),
					() -> setting + ": a refused parent's nested build is not a candidate");
		}
	}

	@Test void aFabricBuildWithoutJarJarMetadataCanStandInForAForgeFamilyCoordinate() throws Exception {
		// Real Fabric JiJ parents ship no META-INF/jarjar/metadata.json (xaerominimap-fabric), yet the NeoForge
		// parent's coordinate is met by any build of the same mod whose version is in range. (The parent was a
		// MinecraftForge build, refused now, which left its coordinate nothing to constrain.) The Fabric parent's
		// dependency forces the Fabric build against the NeoForge-first nested preference, and that is SOLVED only
		// because the Fabric build may stand in for the NeoForge parent's artifact.
		install("parent-fabric.jar", fabric("parentfabric", "1", Map.of("META-INF/jars/lib-fabric.jar", fabric("lib", "2.0.0", Map.of(), "", Map.of())),
				",\"depends\":{\"lib\":\">=2.0.0\"}", Map.of()));
		install("parent-neo.jar", neo("parentneo", "1", Map.of("META-INF/jarjar/lib-neoforge.jar", neo("lib", "1.5.0", Map.of(), Map.of(), Map.of())),
				Map.of("META-INF/jarjar/lib-neoforge.jar", new NestedCandidateInventory.Coordinate("example:lib-neoforge", "[1.5,)", "1.5.0")), Map.of()));
		for (String pin : List.of("", "lib=fabric")) {
			reset(); if (!pin.isEmpty()) System.setProperty("forbric.modOwner", pin);
			decide();
			assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status(), pin);
			assertEquals(net.forbric.api.Ecosystem.FABRIC, selectedFamily("lib"), pin);
			assertTrue(CompatibilityFindings.confirmedRequired().isEmpty(), () -> pin + CompatibilityFindings.all());
		}
	}

	@Test void aNewerTopLevelCopySatisfiesABundlingParentsCoordinate() throws Exception {
		install("a.jar", neo("a", "1", Map.of("META-INF/jarjar/lib-1.jar", neo("lib", "1.0", Map.of(), Map.of(), Map.of())),
				Map.of("META-INF/jarjar/lib-1.jar", new NestedCandidateInventory.Coordinate("example:lib", "[1.0,)", "1.0")), Map.of()));
		Path topLevel = install("lib-2.jar", neo("lib", "2.0", Map.of(), Map.of(), Map.of()));
		for (boolean consumer : List.of(false, true)) {
			reset();
			if (consumer) install("b.jar", fabric("b", "1", Map.of(), ",\"depends\":{\"lib\":\">=2.0\"}", Map.of()));
			var decision = decide(); var plan = DuplicateModArbiter.currentPlan();
			assertEquals(JointCandidateSelector.Status.SOLVED, plan.selection().status(), "consumer=" + consumer);
			assertFalse(decision.suppressed(topLevel), "the jar the player installed is not silently replaced");
			assertTrue(plan.nestedFiles().isEmpty(), "the older bundled copy stays out");
			assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
		}
	}

	@Test void sameFamilyNestedDuplicatesResolveToTheHighestVersionNotTheDigestOrder() throws Exception {
		// Distant Horizons nests fabric-api 0.149's modules next to the player's fabric-api 0.161. The candidate
		// directory is the content digest, so ordering by path picked whichever hash sorted first.
		byte[] newer = fabric("fabric-screen-api-v1", "2.0.4", Map.of(), "", Map.of());
		byte[] older = null;
		for (int pad = 0; older == null || sha(older).compareTo(sha(newer)) > 0; pad++)
			older = fabric("fabric-screen-api-v1", "2.0.3", Map.of(), "", Map.of("pad-" + pad, new byte[] {1}));
		assertTrue(sha(older).compareTo(sha(newer)) < 0, "the older copy's cache directory sorts first");
		install("fabric-api.jar", fabric("fabric-api", "0.161.0", Map.of("META-INF/jars/screen.jar", newer), "", Map.of()));
		install("distanthorizons.jar", fabric("distanthorizons", "3.3.0", Map.of("META-INF/jars/screen.jar", older), "", Map.of()));
		decide(); var plan = DuplicateModArbiter.currentPlan();
		assertEquals(JointCandidateSelector.Status.SOLVED, plan.selection().status());
		assertEquals(1, plan.nestedFiles().size());
		assertEquals("2.0.4", plan.inventory().nodes().get(plan.nestedFiles().getFirst()).claim().versionOf("fabric-screen-api-v1"));
	}

	@Test void aNestedForgeFamilyMixinExtrasNoNewerThanTheKernelsOwnIsNotLoaded() throws Exception {
		// badpackets-forge nests mixinextras-forge 0.3.5, whose @Mod constructor calls ModList.get(), gone from
		// MinecraftForge 26.2. MinecraftForge ships 0.5.3 and its JarJar selection closes the nested copy unopened.
		// That build is refused now (below); the rule is the Forge family's, so a NeoForge parent's nested
		// mixinextras-neoforge no newer than the kernel's own is what it still closes.
		Map<String, NestedCandidateInventory.Coordinate> coordinate = Map.of("META-INF/jarjar/mixinextras-neoforge.jar",
				new NestedCandidateInventory.Coordinate("io.github.llamalad7:mixinextras-neoforge", "[0.3.5,)", "0.3.5"));
		for (String nested : List.of("0.3.5", "0.5.5", "0.6.0")) for (String kernel : List.of("0.5.5", "")) {
			reset(); Files.deleteIfExists(mods().resolve("badpackets.jar"));
			KernelBundledJars.mixinExtrasVersionForTests(kernel);
			byte[] wrapper = neo("mixinextras", nested, Map.of(), Map.of(),
					Map.of("com/llamalad7/mixinextras/platform/neoforge/MixinExtrasMod.class", type("com/llamalad7/mixinextras/platform/neoforge/MixinExtrasMod")));
			install("badpackets.jar", neo("badpackets", "0.12.2", Map.of("META-INF/jarjar/mixinextras-neoforge.jar", wrapper), coordinate, Map.of()));
			decide(); var plan = DuplicateModArbiter.currentPlan(); String label = "nested " + nested + ", kernel " + kernel;
			assertEquals(JointCandidateSelector.Status.SOLVED, plan.selection().status(), label);
			boolean superseded = !kernel.isEmpty() && !nested.equals("0.6.0");
			assertEquals(superseded ? 0 : 1, plan.nestedFiles().size(), label);
			assertTrue(plan.verify(plan.nestedFiles()), label);
		}
		// The real badpackets-forge is a MinecraftForge-only build: refused, it claims nothing, so neither it nor the
		// MixinExtras it nests is inventoried at all.
		reset(); Files.deleteIfExists(mods().resolve("badpackets.jar")); KernelBundledJars.mixinExtrasVersionForTests("0.5.5");
		byte[] forgeWrapper = forge("mixinextras", "0.3.5", Map.of(), Map.of(),
				Map.of("com/llamalad7/mixinextras/platform/forge/MixinExtrasMod.class", type("com/llamalad7/mixinextras/platform/forge/MixinExtrasMod")));
		Path forgeOnly = install("badpackets.jar", forge("badpackets", "0.12.2", Map.of("META-INF/jarjar/mixinextras-forge.jar", forgeWrapper),
				Map.of("META-INF/jarjar/mixinextras-forge.jar", new NestedCandidateInventory.Coordinate("io.github.llamalad7:mixinextras-forge", "[0.3.5,)", "0.3.5")), Map.of()));
		var refused = decide();
		assertTrue(MultiLoaderArbiter.refused(forgeOnly));
		assertNull(DuplicateModArbiter.currentPlan(), "a refused jar is no claim, so there is nothing to plan");
		assertTrue(refused.ownerByModId().isEmpty());

		// A Fabric mod's own nested mixinextras-fabric is the Fabric dependency graph's business, not this rule's.
		reset(); KernelBundledJars.mixinExtrasVersionForTests("0.5.5");
		assertFalse(NestedCandidateInventory.supersededByKernelMixinExtras(new DuplicateModArbiter.Claim(root, net.forbric.api.Ecosystem.FABRIC,
				List.of("mixinextras"), Map.of("mixinextras", "0.3.5")), "0.5.5"));
	}

	@Test void twoCopiesOfOneJarJarArtifactKeepTheNewestArtifactVersionWhateverTheirModsTomlSays() throws Exception {
		// FML keeps the newest in-range artifactVersion of one artifact. Nested mods.toml files often declare the
		// same literal for every build, or an unresolved ${file.jarVersion}, and the cache directory is a content
		// digest: the mod-id contest must not hand the artifact to whichever copy's hash sorts first.
		for (String declared : List.of("1", "${file.jarVersion}")) for (boolean olderSortsFirst : List.of(true, false)) {
			reset(); Files.deleteIfExists(mods().resolve("a.jar")); Files.deleteIfExists(mods().resolve("b.jar"));
			byte[] newer = neo("lib", declared, Map.of(), Map.of(), Map.of("lib/OnlyInTwo.class", type("lib/OnlyInTwo")));
			byte[] older = null;
			for (int pad = 0; older == null || sha(older).compareTo(sha(newer)) < 0 != olderSortsFirst; pad++)
				older = neo("lib", declared, Map.of(), Map.of(), Map.of("pad-" + pad, new byte[] {1}));
			install("a.jar", neo("a", "1", Map.of("META-INF/jarjar/lib.jar", older),
					Map.of("META-INF/jarjar/lib.jar", new NestedCandidateInventory.Coordinate("example:lib", "[1.0,)", "1.0")), Map.of()));
			install("b.jar", neo("b", "1", Map.of("META-INF/jarjar/lib.jar", newer),
					Map.of("META-INF/jarjar/lib.jar", new NestedCandidateInventory.Coordinate("example:lib", "[1.0,)", "2.0")), Map.of()));
			decide(); var plan = DuplicateModArbiter.currentPlan(); String label = declared + " olderSortsFirst=" + olderSortsFirst;
			assertEquals(JointCandidateSelector.Status.SOLVED, plan.selection().status(), label);
			assertEquals(1, plan.nestedFiles().size(), label);
			try (ZipFile zip = new ZipFile(plan.nestedFiles().getFirst().toFile())) { assertNotNull(zip.getEntry("lib/OnlyInTwo.class"), label); }
		}
	}

	/** jade has a NeoForge and a Fabric build; the addon's required Mixin needs the non-preferred Fabric one. */
	private Path[] jadePair() throws Exception {
		Path neo = install("jade-neo.jar", neo("jade", "1", Map.of(), Map.of(), Map.of("jade/Shared.class", type("jade/Shared"))));
		Path fabric = install("jade-fabric.jar", fabric("jade", "1", Map.of(), "", Map.of("jade/FabricOnly.class", type("jade/FabricOnly"))));
		requiredMixin("addon", "jade", "jade/FabricOnly");
		return new Path[] {neo, fabric};
	}
	private Path requiredMixin(String id, String dependency, String target) throws Exception {
		String config = "{\"required\":true,\"package\":\"" + id + ".mixin\",\"mixins\":[\"Need\"]}";
		return install(id + ".jar", fabric(id, "1", Map.of(), ",\"depends\":{\"" + dependency + "\":\"*\"},\"mixins\":[\"" + id + ".mixins.json\"]",
				Map.of(id + ".mixins.json", config.getBytes(StandardCharsets.UTF_8), id + "/mixin/Need.class", mixin(id + "/mixin/Need", target))));
	}

	@Test void oneUnsatisfiableContractDoesNotSwitchOffEveryOtherContract() throws Exception {
		Path[] jade = jadePair();
		install("dep-neo.jar", neo("dep", "1", Map.of(), Map.of(), Map.of("dep/NeoOnly.class", type("dep/NeoOnly"))));
		install("dep-fabric.jar", fabric("dep", "1", Map.of(), "", Map.of("dep/FabricOnly.class", type("dep/FabricOnly"))));
		Path first = requiredMixin("app1", "dep", "dep/FabricOnly");
		Path second = requiredMixin("app2", "dep", "dep/NeoOnly");
		var decision = decide(); var result = DuplicateModArbiter.currentPlan().selection();
		assertEquals(JointCandidateSelector.Status.UNSATISFIABLE, result.status());
		assertFalse(decision.suppressed(jade[1]), "the unrelated addon's satisfiable contract still picks jade-fabric");
		assertEquals(1, result.unsatisfied().size(), () -> result.unsatisfied().toString());
		assertTrue(Set.of(first, second).contains(result.unsatisfied().getFirst().consumer()));
		assertTrue(CompatibilityFindings.all().stream().noneMatch(f -> f.id().contains("addon.mixins.json")),
				"the addon's own contract is met, so it has no finding");
	}

	@Test void aStalePinForAnEcosystemWithNoCandidateIsWarnedAboutNotObeyedAtEveryContractsExpense() throws Exception {
		// The addon has only a Fabric build, so a NeoForge pin names an ecosystem with no candidate. (This used to pin
		// jade to minecraftforge; such a pin is now dropped as it is read, see aMinecraftForgePinIsDroppedAsItIsRead.)
		Path[] jade = jadePair();
		System.setProperty("forbric.modOwner", "addon=neoforge");
		var decision = decide(); var result = DuplicateModArbiter.currentPlan().selection();
		assertEquals(JointCandidateSelector.Status.SOLVED, result.status());
		assertFalse(decision.suppressed(jade[1]));
		assertTrue(result.unsatisfied().isEmpty());
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty(), () -> CompatibilityFindings.all().toString());
		assertTrue(CompatibilityFindings.all().stream().anyMatch(f -> f.modId().equals("addon")
				&& f.confidence() == net.forbric.api.CompatibilityFinding.Confidence.SUSPECTED), "the ignored pin stays visible");
	}

	@Test void aMinecraftForgePinIsDroppedAsItIsRead() throws Exception {
		Path[] jade = jadePair();
		System.setProperty("forbric.modOwner", "jade=minecraftforge");
		var decision = decide(); var result = DuplicateModArbiter.currentPlan().selection();
		assertEquals(JointCandidateSelector.Status.SOLVED, result.status());
		assertFalse(decision.suppressed(jade[1]));
		assertTrue(CompatibilityFindings.all().stream().noneMatch(f -> f.modId().equals("jade")),
				() -> "a pin read as absent is no pin to report: " + CompatibilityFindings.all());
	}

	@Test void theSelectionDoesNotDependOnTheMachinesSpeed() throws Exception {
		Path[] jade = jadePair();
		for (int i = 0; i < 24; i++) install("filler-" + i + ".jar", fabric("filler" + i, "1", Map.of(), "", Map.of()));
		System.setProperty("forbric.arbitrationTimeoutMillis", "1");
		var decision = decide();
		assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status());
		assertFalse(decision.suppressed(jade[1]));
	}

	@Test void aSearchBoundKeepsTheBestModelAndNeverConfirmsItsOwnViolations() throws Exception {
		jadePair();
		System.setProperty("forbric.arbitrationMaxNodes", "1");
		decide(); var result = DuplicateModArbiter.currentPlan().selection();
		assertEquals(JointCandidateSelector.Status.SEARCH_LIMIT, result.status());
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty(), () -> CompatibilityFindings.all().toString());
		assertEquals(1, result.selected().stream().filter(p -> p.getFileName().toString().startsWith("jade-")).count(),
				"a bounded search still returns one build per id");
	}

	@Test void aSearchBoundNeverDropsThePlayersPin() throws Exception {
		// The first model the solver returns has seen only the structure, never a pin. Wherever the bound falls,
		// the pinned build loads; a pin the structure or another pin refuses is still reported as refused.
		for (String family : List.of("neoforge", "fabric")) for (int bound = 1; bound <= 12; bound++) {
			reset(); Files.deleteIfExists(mods().resolve("addon.jar"));
			Path[] jade = jadePair();
			System.setProperty("forbric.modOwner", "jade=" + family); System.setProperty("forbric.arbitrationMaxNodes", Integer.toString(bound));
			var decision = decide(); String label = family + " bound=" + bound + " " + DuplicateModArbiter.currentPlan().selection().status();
			assertFalse(decision.suppressed(family.equals("neoforge") ? jade[0] : jade[1]), label);
			assertTrue(decision.suppressed(family.equals("neoforge") ? jade[1] : jade[0]), label);
		}
		for (int bound = 1; bound <= 12; bound++) {
			reset(); Files.deleteIfExists(mods().resolve("addon.jar"));
			jadePair(); // work left after the pins, so some bounds stop with the pins settled but the search unfinished
			Path fabric = install("x-fabric.jar", fabric("x", "1", Map.of(), "", Map.of()));
			Path bundle = install("bundle-neo.jar", neo("x", "1", Map.of(), Map.of(), Map.of(), "[[mods]]\nmodId=\"y\"\nversion=\"1\"\n"));
			System.setProperty("forbric.modOwner", "x=fabric,y=neoforge"); System.setProperty("forbric.arbitrationMaxNodes", Integer.toString(bound));
			var decision = decide(); String label = "bound=" + bound + " " + DuplicateModArbiter.currentPlan().selection().status();
			var refused = CompatibilityFindings.confirmedRequired().stream().filter(f -> f.id().startsWith("arbitration:override:")).map(f -> f.modId()).toList();
			if (decision.suppressed(fabric)) assertTrue(refused.contains("x"), () -> label + " " + CompatibilityFindings.all());
			if (decision.suppressed(bundle)) assertTrue(refused.contains("y"), () -> label + " " + CompatibilityFindings.all());
		}
	}

	@Test void aCandidateThatProvablyLinksBeatsThePreferredOneThatOnlyMight() throws Exception {
		// dep-neo's member is private before transformation (UNKNOWN), dep-fabric's is public (YES).
		Path neo = install("dep-neo.jar", neo("dep", "1", Map.of(), Map.of(), Map.of("dep/Api.class", api("dep/Api", Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC))));
		Path fab = install("dep-fabric.jar", fabric("dep", "1", Map.of(), "", Map.of("dep/Api.class", api("dep/Api", Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC))));
		install("app.jar", fabric("app", "1", Map.of(), ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}",
				Map.of("app/Main.class", caller("app/Main", "dep/Api"))));
		var decision = decide();
		assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status());
		assertTrue(decision.suppressed(neo)); assertFalse(decision.suppressed(fab));
		// Preferring proof is not rejecting the unproved build: pinned, it runs and stays merely unproved.
		reset(); System.setProperty("forbric.modOwner", "dep=neoforge");
		decision = decide();
		assertEquals(JointCandidateSelector.Status.UNPROVED, DuplicateModArbiter.currentPlan().selection().status());
		assertFalse(decision.suppressed(neo));
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty(), () -> CompatibilityFindings.all().toString());
	}

	@Test void anUnsatisfiableCombinationIsFiledUnderItsPartiesNotUnderTheFirstJarInTheFolder() throws Exception {
		install("aaa-unrelated.jar", fabric("aaa", "1", Map.of(), "", Map.of()));
		install("dep-neo.jar", neo("dep", "1", Map.of(), Map.of(), Map.of("dep/NeoOnly.class", type("dep/NeoOnly"))));
		install("dep-fabric.jar", fabric("dep", "1", Map.of(), "", Map.of("dep/FabricOnly.class", type("dep/FabricOnly"))));
		requiredMixin("app1", "dep", "dep/FabricOnly");
		requiredMixin("app2", "dep", "dep/NeoOnly");
		decide();
		assertEquals(JointCandidateSelector.Status.UNSATISFIABLE, DuplicateModArbiter.currentPlan().selection().status());
		var selection = CompatibilityFindings.all().stream().filter(f -> f.id().equals("arbitration:selection")).toList();
		assertEquals(1, selection.size());
		assertEquals("forbric", selection.getFirst().modId(), "the aggregate row is the arbitration itself, not a mod");
		assertTrue(selection.getFirst().evidence().stream().anyMatch(e -> e.startsWith("involved=") && (e.contains("app1") || e.contains("app2"))));
		assertTrue(CompatibilityFindings.all().stream().noneMatch(f -> f.modId().equals("aaa")), () -> CompatibilityFindings.all().toString());
	}

	@Test void twoContradictoryPinsAreFiledUnderThePinnedMod() throws Exception {
		install("aaa-unrelated.jar", fabric("aaa", "1", Map.of(), "", Map.of()));
		install("x-fabric.jar", fabric("x", "1", Map.of(), "", Map.of()));
		install("bundle-neo.jar", neo("x", "1", Map.of(), Map.of(), Map.of(), "[[mods]]\nmodId=\"y\"\nversion=\"1\"\n"));
		System.setProperty("forbric.modOwner", "x=fabric,y=neoforge");
		decide();
		assertEquals(JointCandidateSelector.Status.UNSATISFIABLE, DuplicateModArbiter.currentPlan().selection().status());
		var refused = CompatibilityFindings.confirmedRequired().stream().filter(f -> f.id().startsWith("arbitration:override:")).toList();
		assertEquals(1, refused.size(), () -> CompatibilityFindings.all().toString());
		assertTrue(Set.of("x", "y").contains(refused.getFirst().modId()));
		assertTrue(CompatibilityFindings.all().stream().noneMatch(f -> f.modId().equals("aaa")));
	}

	@Test void aMaterializationMismatchIsFiledUnderTheModWhoseFileChanged() throws Exception {
		install("aaa-unrelated.jar", fabric("aaa", "1", Map.of(), "", Map.of()));
		install("zzz.jar", fabric("zzz", "1", Map.of("META-INF/jars/child.jar", fabric("zchild", "1", Map.of(), "", Map.of())), "", Map.of()));
		decide(); var plan = DuplicateModArbiter.currentPlan();
		Files.write(plan.nestedFiles().getFirst(), fabric("different", "2", Map.of(), "", Map.of()));
		assertFalse(plan.verify(plan.nestedFiles()));
		var findings = CompatibilityFindings.all().stream().filter(f -> f.id().equals("arbitration:materialization")).toList();
		assertFalse(findings.isEmpty());
		assertTrue(findings.stream().allMatch(f -> Set.of("zchild", "zzz").contains(f.modId())), findings::toString);
	}

	@Test void aKitchenSinkPackPastAThousandArchivesStillDiscoversEveryNestedLibrary() throws Exception {
		for (int i = 0; i < 1030; i++) install(String.format("a-%04d.jar", i), fabric("filler" + i, "1", Map.of(), "", Map.of("n", Integer.toString(i).getBytes(StandardCharsets.UTF_8))));
		install("zz-parent.jar", fabric("zzparent", "1", Map.of("META-INF/jars/lib.jar", fabric("zzlib", "1", Map.of(), "", Map.of())), "", Map.of()));
		decide(); var plan = DuplicateModArbiter.currentPlan();
		assertEquals(JointCandidateSelector.Status.SOLVED, plan.selection().status());
		assertEquals(1, plan.nestedFiles().size(), "the parents queued after 1024 archives lost their libraries");
	}

	@Test void aNestedJarLargerThanSixtyFourMegabytesIsStillExtracted() throws Exception {
		ByteArrayOutputStream big = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(big)) {
			zip.putNextEntry(new ZipEntry("fabric.mod.json"));
			zip.write("{\"schemaVersion\":1,\"id\":\"natives\",\"version\":\"1\"}".getBytes(StandardCharsets.UTF_8)); zip.closeEntry();
			byte[] payload = new byte[65 * 1024 * 1024]; java.util.zip.CRC32 crc = new java.util.zip.CRC32(); crc.update(payload);
			ZipEntry stored = new ZipEntry("natives.bin"); stored.setMethod(ZipEntry.STORED); stored.setSize(payload.length); stored.setCrc(crc.getValue());
			zip.putNextEntry(stored); zip.write(payload); zip.closeEntry();
		}
		install("host.jar", fabric("host", "1", Map.of("META-INF/jars/natives.jar", big.toByteArray()), "", Map.of()));
		decide(); var plan = DuplicateModArbiter.currentPlan();
		assertEquals(JointCandidateSelector.Status.SOLVED, plan.selection().status());
		assertEquals(1, plan.nestedFiles().size());
		assertTrue(plan.inventory().issues().isEmpty(), () -> plan.inventory().issues().toString());
	}

	@Test void aScanBoundIsAnExplicitFindingNotASilentlyTruncatedPlan() throws Exception {
		byte[] inner = fabric("level9", "1", Map.of(), "", Map.of());
		for (int level = 8; level >= 1; level--) inner = fabric("level" + level, "1", Map.of("META-INF/jars/l" + (level + 1) + ".jar", inner), "", Map.of());
		install("deep.jar", fabric("deep", "1", Map.of("META-INF/jars/l1.jar", inner), "", Map.of()));
		decide();
		assertTrue(CompatibilityFindings.confirmedRequired().stream().anyMatch(f -> f.id().equals("arbitration:inventory")
				&& !f.modId().equals("forbric")), () -> CompatibilityFindings.all().toString());
	}

	/** Loads {@code name} through a real kernel loader whose only rescue jars are the ones the boot would offer. */
	private boolean rescued(DuplicateModArbiter.Decision decision, String name) throws Exception {
		Path empty = root.resolve("owned-" + System.nanoTime() + ".jar"); Files.write(empty, bytes(Map.of("owned.txt", new byte[] {1})));
		try (var loader = new net.forbric.kernel.classloading.ForbricClassLoader(new java.net.URL[] {empty.toUri().toURL()}, getClass().getClassLoader())) {
			loader.setRescueJars(KernelBoot.rescueUrls(decision));
			try { loader.loadClass(name); return true; } catch (ClassNotFoundException absent) { return false; }
		}
	}

	@Test void onlyTheOtherEcosystemsBuildOfAWinningModIsOfferedAsARescueJar() throws Exception {
		// The one rescue the loader was built for: a mod on the losing side linking a class only the dropped build has.
		install("host-neo.jar", neo("host", "1", Map.of(), Map.of(), Map.of()));
		install("host-fabric.jar", fabric("host", "1", Map.of("META-INF/jars/ghost.jar",
				fabric("ghost", "1", Map.of(), "", Map.of("ghost/Only.class", type("ghost/Only")))), "", Map.of("hostfab/Only.class", type("hostfab/Only"))));
		var decision = decide();
		assertTrue(rescued(decision, "hostfab.Only"), "a class only the superseded other-ecosystem build has stays linkable");
		assertFalse(rescued(decision, "ghost.Only"), "a losing root's whole nested tree must not come back through rescue");
	}

	@Test void aSideExcludedOrVersionLosingJarIsNeverARescueJar() throws Exception {
		byte[] clientOnly = bytes(Map.of("fabric.mod.json", "{\"schemaVersion\":1,\"id\":\"keys\",\"version\":\"1\",\"environment\":\"client\"}".getBytes(StandardCharsets.UTF_8),
				"keys/ClientApi.class", type("keys/ClientApi")));
		install("api.jar", fabric("api", "1", Map.of("META-INF/jars/keys.jar", clientOnly), "", Map.of()));
		install("a.jar", neo("a", "1", Map.of("META-INF/jarjar/lib-1.jar", bytes(Map.of("lib/Core.class", type("lib/Core")))),
				Map.of("META-INF/jarjar/lib-1.jar", new NestedCandidateInventory.Coordinate("example:lib", "[1,2)", "1")), Map.of()));
		install("b.jar", neo("b", "1", Map.of("META-INF/jarjar/lib-2.jar", bytes(Map.of("lib/Core.class", type("lib/Core"), "lib/OnlyInTwo.class", type("lib/OnlyInTwo")))),
				Map.of("META-INF/jarjar/lib-2.jar", new NestedCandidateInventory.Coordinate("example:lib", "[1,3)", "2")), Map.of()));
		var decision = DuplicateModArbiter.arbitrate(mods(), EnvType.SERVER);
		assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status());
		assertFalse(rescued(decision, "keys.ClientApi"), "a client-only nested module must not become loadable on a server");
		assertFalse(rescued(decision, "lib.OnlyInTwo"), "two builds of one library must not be mixed through rescue");
	}

	@Test void aSameEcosystemVersionLoserOfAClaimedLibraryIsNeverARescueJar() throws Exception {
		// The anonymous libraries above never reach the ecosystem test. Here lib 2 is a real NeoForge mod, reachable
		// through its selected parent b, and it loses only on a's range: the ecosystem test alone keeps it out.
		install("a.jar", neo("a", "1", Map.of("META-INF/jarjar/lib-1.jar", neo("lib", "1", Map.of(), Map.of(), Map.of("lib/Core.class", type("lib/Core")))),
				Map.of("META-INF/jarjar/lib-1.jar", new NestedCandidateInventory.Coordinate("example:lib", "[1,2)", "1")), Map.of()));
		install("b.jar", neo("b", "1", Map.of("META-INF/jarjar/lib-2.jar", neo("lib", "2", Map.of(), Map.of(),
						Map.of("lib/Core.class", type("lib/Core"), "lib/OnlyInTwo.class", type("lib/OnlyInTwo")))),
				Map.of("META-INF/jarjar/lib-2.jar", new NestedCandidateInventory.Coordinate("example:lib", "[1,3)", "2")), Map.of()));
		var decision = decide(); var plan = DuplicateModArbiter.currentPlan();
		assertEquals(JointCandidateSelector.Status.SOLVED, plan.selection().status());
		assertEquals(1, plan.nestedFiles().size());
		assertEquals("1", plan.inventory().nodes().get(plan.nestedFiles().getFirst()).claim().versionOf("lib"));
		Path loser = plan.inventory().nodes().values().stream().filter(n -> n.claim() != null && "2".equals(n.claim().versionOf("lib"))).findFirst().orElseThrow().path();
		assertTrue(decision.suppressed(loser), "the losing build stays off the classpath");
		assertFalse(rescued(decision, "lib.OnlyInTwo"), "two builds of one library must not be mixed through rescue");
	}

	/**
	 * Two builds of one mod that look independent at the top level: the NeoForge build bundles its common half as a
	 * separate mod (its own id), the Fabric build inlines it. Whichever loses, it is still the other BUILD of the mod that
	 * loaded, keeps lending its platform class, and is never reported as a different mod. The control for
	 * {@code DuplicateModArbiterTest.twoIndependentImplementationsOfOneIdNeverLendEachOtherClasses}.
	 */
	@Test void aBuildThatBundlesItsCommonHalfAsAnotherModIsStillTheOtherBuild() throws Exception {
		for (String preference : List.of("neoforge,fabric", "fabric,neoforge")) {
			reset();
			System.setProperty("forbric.dupeIdPreference", preference);
			Path neo = install("foo-neo.jar", neo("foo", "1", Map.of("META-INF/jarjar/foo-common.jar",
							neo("foo_common", "1", Map.of(), Map.of(), Map.of("foo/common/Core.class", type("foo/common/Core")))),
					Map.of("META-INF/jarjar/foo-common.jar", new NestedCandidateInventory.Coordinate("example:foo-common", "[1,2)", "1")),
					Map.of("foo/neoforge/Glue.class", type("foo/neoforge/Glue"))));
			Path fabric = install("foo-fabric.jar", fabric("foo", "1", Map.of(), "", Map.of("foo/common/Core.class", type("foo/common/Core"),
					"foo/fabric/Glue.class", type("foo/fabric/Glue"))));
			var decision = decide();
			Path loser = preference.startsWith("neoforge") ? fabric : neo;
			assertTrue(decision.suppressed(loser), preference);
			assertTrue(decision.independent().isEmpty(), preference + ": " + decision.independent());
			assertTrue(decision.rescueJars().contains(loser.toAbsolutePath().normalize()), preference + ": " + decision.rescueJars());
			assertTrue(rescued(decision, preference.startsWith("neoforge") ? "foo.fabric.Glue" : "foo.neoforge.Glue"), preference);
			assertTrue(CompatibilityFindings.all().stream().noneMatch(f -> f.id().startsWith("arbitration:independent:")),
					() -> preference + ": " + CompatibilityFindings.all());
		}
	}

	@Test void kotlinAndMethodReferenceEntrypointsConstrainTheChoiceLikeAnyOther() throws Exception {
		// dep/Api#needed exists only in the Fabric build; the preferred NeoForge build would throw NoSuchMethodError.
		for (String entry : List.of("{\"adapter\":\"kotlin\",\"value\":\"app.Main\"}", "\"app.Main::start\"")) {
			reset();
			Path neo = install("dep-neo.jar", neo("dep", "1", Map.of(), Map.of(), Map.of("dep/Api.class", type("dep/Api"))));
			Path fab = install("dep-fabric.jar", fabric("dep", "1", Map.of(), "", Map.of("dep/Api.class", api("dep/Api", Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC))));
			byte[] main = entry.contains("::") ? caller("app/Main", "dep/Api", "start", true) : caller("app/Main", "dep/Api");
			install("app.jar", fabric("app", "1", Map.of(), ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[" + entry + "]}", Map.of("app/Main.class", main)));
			var decision = decide();
			assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status(), entry);
			assertTrue(decision.suppressed(neo), entry); assertFalse(decision.suppressed(fab), entry);
			Files.delete(mods().resolve("app.jar"));
		}
	}

	@Test void anEntrypointFormTheScanCannotFollowIsUnprovedNotSolved() throws Exception {
		for (String entry : List.of("{\"adapter\":\"scala\",\"value\":\"app.Main\"}", "\"app.Main::INSTANCE\"")) {
			reset();
			install("dep-neo.jar", neo("dep", "1", Map.of(), Map.of(), Map.of("dep/Api.class", type("dep/Api"))));
			install("dep-fabric.jar", fabric("dep", "1", Map.of(), "", Map.of("dep/Api.class", api("dep/Api", Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC))));
			install("app.jar", fabric("app", "1", Map.of(), ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[" + entry + "]}",
					Map.of("app/Main.class", caller("app/Main", "dep/Api"))));
			decide(); var result = DuplicateModArbiter.currentPlan().selection();
			assertEquals(JointCandidateSelector.Status.UNPROVED, result.status(), entry);
			assertTrue(result.uncertain().stream().anyMatch(r -> r.detail().contains("app/Main")), entry);
			assertTrue(CompatibilityFindings.confirmedRequired().isEmpty(), entry);
			Files.delete(mods().resolve("app.jar"));
		}
	}

	/** foo 2.0 (Fabric, preferred here) and foo 1.9 (NeoForge); {@code app} declares it cannot run with foo >=2.0. */
	private Path[] fooPair() throws Exception {
		System.setProperty("forbric.dupeIdPreference", "fabric,neoforge,minecraftforge");
		return new Path[] {install("foo-neo.jar", neo("foo", "1.9", Map.of(), Map.of(), Map.of())),
				install("foo-fabric.jar", fabric("foo", "2.0", Map.of(), "", Map.of()))};
	}

	@Test void aDeclaredBreakSteersTheChoiceToTheBuildItCanRunWith() throws Exception {
		for (String kind : List.of("fabric", "neoforge")) {
			reset(); Path[] foo = fooPair();
			if (kind.equals("fabric")) install("app.jar", fabric("app", "1", Map.of(), ",\"breaks\":{\"foo\":\">=2.0\"}", Map.of()));
			else install("app.jar", neo("app", "1", Map.of(), Map.of(), Map.of(),
					"[[dependencies.app]]\nmodId=\"foo\"\ntype=\"incompatible\"\nversionRange=\"[2.0,)\"\nside=\"BOTH\"\n"));
			var decision = decide();
			assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status(), kind);
			assertFalse(decision.suppressed(foo[0]), kind); assertTrue(decision.suppressed(foo[1]), kind);
			assertTrue(CompatibilityFindings.all().isEmpty(), () -> kind + CompatibilityFindings.all());
		}
		// Pinned to the build it declared it cannot run with: an explicit, confirmed conflict under the declaring mod.
		reset(); fooPair(); System.setProperty("forbric.modOwner", "foo=fabric");
		decide();
		assertEquals(JointCandidateSelector.Status.UNSATISFIABLE, DuplicateModArbiter.currentPlan().selection().status());
		assertTrue(CompatibilityFindings.confirmedRequired().stream().anyMatch(f -> f.id().equals("arbitration:breaks:foo") && f.modId().equals("app")));
	}

	@Test void aSoftConflictOrABreakNoBuildCanAvoidIsReportedButDoesNotStopTheLaunch() throws Exception {
		Path[] foo = fooPair();
		install("app.jar", fabric("app", "1", Map.of(), ",\"conflicts\":{\"foo\":\">=2.0\"}", Map.of()));
		var decision = decide();
		assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status());
		assertTrue(decision.suppressed(foo[0]), "a soft conflict never overrides the preference");
		assertTrue(CompatibilityFindings.all().stream().anyMatch(f -> f.id().equals("arbitration:conflicts:foo")
				&& f.confidence() == net.forbric.api.CompatibilityFinding.Confidence.SUSPECTED));
		reset(); Files.delete(foo[0]);
		install("app.jar", fabric("app", "1", Map.of(), ",\"breaks\":{\"foo\":\">=2.0\"}", Map.of()));
		decide();
		assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status());
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty(), "no choice here could avoid it: main loaded it anyway");
		assertTrue(CompatibilityFindings.all().stream().anyMatch(f -> f.id().equals("arbitration:breaks:foo") && f.modId().equals("app")));
	}

	/** gate-m19's NeoForge pair: Fabric JiJ with no JarJar metadata, NeoForge JarJar naming its platform artifact. */
	private void m19(String range, String artifactVersion) throws Exception {
		m19Fabric();
		install("forbricnestneo.jar", neo("forbricnestneo", "1.0.0", Map.of("META-INF/jarjar/forbricnestlib-neoforge.jar",
				neo("forbricnestlib", "1.0.0", Map.of(), Map.of(), Map.of())), Map.of("META-INF/jarjar/forbricnestlib-neoforge.jar",
				new NestedCandidateInventory.Coordinate("forbric.nestlib:forbricnestlib-neoforge", range, artifactVersion)), Map.of()));
	}
	/** gate-m19's original pair, whose MinecraftForge parent Stage 3 refuses. */
	private Path m19MinecraftForge(String range, String artifactVersion) throws Exception {
		m19Fabric();
		return install("forbricnestforge.jar", forge("forbricnestforge", "1.0.0", Map.of("META-INF/jarjar/forbricnestlib-forge.jar",
				forge("forbricnestlib", "1.0.0", Map.of(), Map.of(), Map.of())), Map.of("META-INF/jarjar/forbricnestlib-forge.jar",
				new NestedCandidateInventory.Coordinate("forbric.nestlib:forbricnestlib-forge", range, artifactVersion)), Map.of()));
	}
	private void m19Fabric() throws Exception {
		install("forbricnestfab.jar", fabric("forbricnestfab", "1.0.0", Map.of("META-INF/jars/forbricnestlib-fabric.jar",
				fabric("forbricnestlib", "1.0.0", Map.of(), "", Map.of())), "", Map.of()));
	}

	@Test void theRealM19ShapeFollowsThePreferenceThePinAndTheRange() throws Exception {
		// The NeoForge build wins by the nested preference, as gate-m19's NeoForge pair measures; the pin flips it.
		m19("[1.0.0,)", "1.0.0"); decide();
		assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status());
		assertEquals(net.forbric.api.Ecosystem.NEOFORGE, selectedFamily("forbricnestlib"));
		assertTrue(CompatibilityFindings.all().isEmpty(), () -> CompatibilityFindings.all().toString());
		reset(); System.setProperty("forbric.modOwner", "forbricnestlib=fabric"); m19("[1.0.0,)", "1.0.0"); decide();
		assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status());
		assertEquals(net.forbric.api.Ecosystem.FABRIC, selectedFamily("forbricnestlib"));
		// With the order turned Fabric-first, the range must be what keeps the NeoForge build.
		reset(); System.setProperty("forbric.nestedDupePreference", "fabric,neoforge"); m19("[2.0.0,)", "2.0.0"); decide();
		assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status());
		assertEquals(net.forbric.api.Ecosystem.NEOFORGE, selectedFamily("forbricnestlib"), "the range, not the preference, decides");
		reset(); System.setProperty("forbric.modOwner", "forbricnestlib=fabric"); m19("[2.0.0,)", "2.0.0"); decide();
		assertEquals(JointCandidateSelector.Status.UNSATISFIABLE, DuplicateModArbiter.currentPlan().selection().status());
		assertEquals(net.forbric.api.Ecosystem.FABRIC, selectedFamily("forbricnestlib"), "the explicit choice is kept and reported");
		assertTrue(CompatibilityFindings.confirmedRequired().stream().anyMatch(f -> f.id().startsWith("arbitration:jarjar:")
				&& f.modId().equals("forbricnestneo")), () -> CompatibilityFindings.all().toString());
		// The original MinecraftForge parent is refused: its nested build is no candidate, a pin to it is dropped as it
		// is read, and its range (one the Fabric build misses) constrains nothing.
		reset(); Files.delete(mods().resolve("forbricnestneo.jar")); System.setProperty("forbric.modOwner", "forbricnestlib=minecraftforge");
		Path forge = m19MinecraftForge("[2.0.0,)", "2.0.0"); decide();
		assertTrue(MultiLoaderArbiter.refused(forge));
		assertEquals(JointCandidateSelector.Status.SOLVED, DuplicateModArbiter.currentPlan().selection().status());
		assertEquals(net.forbric.api.Ecosystem.FABRIC, selectedFamily("forbricnestlib"));
		assertTrue(CompatibilityFindings.all().stream().noneMatch(f -> f.id().startsWith("arbitration:")), () -> CompatibilityFindings.all().toString());
	}

	private static byte[] api(String name, int access) {
		ClassWriter writer = new ClassWriter(0); writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
		MethodVisitor method = writer.visitMethod(access, "needed", "()V", null, null);
		method.visitCode(); method.visitInsn(Opcodes.RETURN); method.visitMaxs(0, 0); method.visitEnd(); writer.visitEnd();
		return writer.toByteArray();
	}
	/** A Fabric main entrypoint whose straight-line body calls {@code target.needed()} statically. */
	private static byte[] caller(String name, String target) {
		return caller(name, target, "onInitialize", false);
	}
	private static byte[] caller(String name, String target, String entry, boolean isStatic) {
		ClassWriter writer = new ClassWriter(0);
		writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | (isStatic ? Opcodes.ACC_STATIC : 0), entry, "()V", null, null); method.visitCode();
		method.visitMethodInsn(Opcodes.INVOKESTATIC, target, "needed", "()V", false);
		method.visitInsn(Opcodes.RETURN); method.visitMaxs(1, 1); method.visitEnd(); writer.visitEnd();
		return writer.toByteArray();
	}

	@Test void equalVersionFabricNestedCandidatesFollowFabricNestLevelAndParentPriority() throws Exception {
		byte[] libA = fabric("lib", "1.0.0+a", Map.of(), "", Map.of("marker.txt", "copy-a".getBytes(StandardCharsets.UTF_8)));
		byte[] libB = fabric("lib", "1.0.0+b", Map.of(), "", Map.of("marker.txt", "copy-b".getBytes(StandardCharsets.UTF_8)));
		assertNotEquals(sha(libA), sha(libB));

		// Orientation 1: aaa nests libA, zzz nests libB -> aaa wins.
		Path dir1 = root.resolve("tie1");
		Files.createDirectories(dir1);
		Files.write(dir1.resolve("aaa.jar"), fabric("aaa", "1.0.0", Map.of("META-INF/jars/lib.jar", libA), "", Map.of()));
		Files.write(dir1.resolve("zzz.jar"), fabric("zzz", "1.0.0", Map.of("META-INF/jars/lib.jar", libB), "", Map.of()));
		DuplicateModArbiter.arbitrate(dir1, EnvType.CLIENT);
		var plan1 = DuplicateModArbiter.currentPlan();
		assertEquals(1, plan1.nestedFiles().size());
		assertEquals("copy-a", new String(zip(Files.readAllBytes(plan1.nestedFiles().getFirst())).get("marker.txt"), StandardCharsets.UTF_8),
				"aaa has higher parent priority than zzz (orientation 1)");

		// Orientation 2: swap payloads so aaa nests libB and zzz nests libA -> aaa STILL wins regardless of content digest.
		DuplicateModArbiter.reset();
		MultiLoaderArbiter.reset();
		Path dir2 = root.resolve("tie2");
		Files.createDirectories(dir2);
		Files.write(dir2.resolve("aaa.jar"), fabric("aaa", "1.0.0", Map.of("META-INF/jars/lib.jar", libB), "", Map.of()));
		Files.write(dir2.resolve("zzz.jar"), fabric("zzz", "1.0.0", Map.of("META-INF/jars/lib.jar", libA), "", Map.of()));
		DuplicateModArbiter.arbitrate(dir2, EnvType.CLIENT);
		var plan2 = DuplicateModArbiter.currentPlan();
		assertEquals(1, plan2.nestedFiles().size());
		assertEquals("copy-b", new String(zip(Files.readAllBytes(plan2.nestedFiles().getFirst())).get("marker.txt"), StandardCharsets.UTF_8),
				"aaa has higher parent priority than zzz even with content digests swapped (orientation 2)");

		// Nest level precedes parent priority: zzz nests lib at depth 1, aaa nests mid -> lib at depth 2 -> shallower zzz wins.
		DuplicateModArbiter.reset();
		MultiLoaderArbiter.reset();
		Path dir3 = root.resolve("tie3");
		Files.createDirectories(dir3);
		byte[] mid = fabric("mid", "1.0.0", Map.of("META-INF/jars/lib.jar", libA), "", Map.of());
		Files.write(dir3.resolve("aaa.jar"), fabric("aaa", "1.0.0", Map.of("META-INF/jars/mid.jar", mid), "", Map.of()));
		Files.write(dir3.resolve("zzz.jar"), fabric("zzz", "1.0.0", Map.of("META-INF/jars/lib.jar", libB), "", Map.of()));
		DuplicateModArbiter.arbitrate(dir3, EnvType.CLIENT);
		var plan3 = DuplicateModArbiter.currentPlan();
		Path chosenLib = plan3.nestedFiles().stream()
				.filter(p -> p.getFileName().toString().equals("lib.jar")).findFirst().orElseThrow();
		assertEquals("copy-b", new String(zip(Files.readAllBytes(chosenLib)).get("marker.txt"), StandardCharsets.UTF_8),
				"shallower nest level (depth 1 under zzz) must beat deeper nest level (depth 2 under aaa -> mid)");
	}

	private static String sha(byte[] bytes) throws Exception {
		return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
	}
	private static byte[] forge(String id, String version, Map<String, byte[]> children, Map<String, NestedCandidateInventory.Coordinate> coordinates, Map<String, byte[]> resources) throws Exception {
		Map<String, byte[]> all = new LinkedHashMap<>();
		for (var entry : zip(neo(id, version, children, coordinates, resources)).entrySet()) {
			all.put(entry.getKey().equals("META-INF/neoforge.mods.toml") ? "META-INF/mods.toml" : entry.getKey(), entry.getValue());
		}
		return bytes(all);
	}
	private static Map<String, byte[]> zip(byte[] jar) throws Exception {
		Map<String, byte[]> entries = new LinkedHashMap<>();
		try (ZipInputStream in = new ZipInputStream(new java.io.ByteArrayInputStream(jar))) {
			for (ZipEntry entry; (entry = in.getNextEntry()) != null;) entries.put(entry.getName(), in.readAllBytes());
		}
		return entries;
	}

	private static byte[] fabric(String id, String version, Map<String, byte[]> children, String extra, Map<String, byte[]> resources) throws Exception {
		Map<String, byte[]> all = new LinkedHashMap<>(resources); all.putAll(children);
		String jars = String.join(",", children.keySet().stream().map(name -> "{\"file\":\"" + name + "\"}").toList());
		all.put("fabric.mod.json", ("{\"schemaVersion\":1,\"id\":\"" + id + "\",\"version\":\"" + version + "\",\"jars\":[" + jars + "]" + extra + "}").getBytes(StandardCharsets.UTF_8));
		return bytes(all);
	}
	private static byte[] neo(String id, String version, Map<String, byte[]> children, Map<String, NestedCandidateInventory.Coordinate> coordinates, Map<String, byte[]> resources) throws Exception {
		return neo(id, version, children, coordinates, resources, "");
	}
	private static byte[] neo(String id, String version, Map<String, byte[]> children, Map<String, NestedCandidateInventory.Coordinate> coordinates, Map<String, byte[]> resources, String extraToml) throws Exception {
		Map<String, byte[]> all = new LinkedHashMap<>(resources); all.putAll(children);
		all.put("META-INF/neoforge.mods.toml", ("modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"" + id + "\"\nversion=\"" + version + "\"\n" + extraToml).getBytes(StandardCharsets.UTF_8));
		if (!coordinates.isEmpty()) all.put("META-INF/jarjar/metadata.json", jarJar(coordinates));
		return bytes(all);
	}
	/** A {@code META-INF/jarjar/metadata.json} declaring {@code coordinates}, keyed by nested path. */
	private static byte[] jarJar(Map<String, NestedCandidateInventory.Coordinate> coordinates) {
		List<String> entries = new ArrayList<>();
		for (var entry : coordinates.entrySet()) { String[] parts = entry.getValue().id().split(":", 2);
			entries.add("{\"path\":\"" + entry.getKey() + "\",\"identifier\":{\"group\":\"" + parts[0] + "\",\"artifact\":\"" + parts[1] + "\"},\"version\":{\"range\":\"" + entry.getValue().range() + "\",\"artifactVersion\":\"" + entry.getValue().version() + "\"}}"); }
		return ("{\"jars\":[" + String.join(",", entries) + "]}").getBytes(StandardCharsets.UTF_8);
	}
	private static byte[] bytes(Map<String, byte[]> resources) throws Exception {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
			for (var entry : new TreeMap<>(resources).entrySet()) { ZipEntry part = new ZipEntry(entry.getKey()); part.setTime(0); zip.putNextEntry(part); zip.write(entry.getValue()); zip.closeEntry(); }
		}
		return bytes.toByteArray();
	}
	private static byte[] type(String name) { ClassWriter writer = new ClassWriter(0); writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null); writer.visitEnd(); return writer.toByteArray(); }
	private static byte[] mixin(String name, String target) {
		ClassWriter writer = new ClassWriter(0); writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
		var annotation = writer.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false); var values = annotation.visitArray("value");
		values.visit(null, Type.getObjectType(target)); values.visitEnd(); annotation.visitEnd(); writer.visitEnd(); return writer.toByteArray();
	}
}
