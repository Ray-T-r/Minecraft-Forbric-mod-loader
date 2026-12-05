/*
 * Copyright 2026 The Forbric Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import net.fabricmc.api.EnvType;
import net.forbric.api.CompatibilityFindings;
import net.forbric.api.DiscoveredMod;
import net.forbric.kernel.discovery.EarlyServiceJars;
import net.forbric.kernel.discovery.MetadataFailures;

/**
 * A jar directly in {@code mods/} that lists one of FML's early services is a service jar, not a mod: genuine FML 11
 * finds it in {@code EarlyServiceDiscovery} (a walk of depth one over {@code mods/}), builds its {@code IModFile} with
 * {@code JarModsDotTomlModFileReader.manifestParser} — a file info with no mod in it — and the mods-folder locator then
 * skips it as already located. Its {@code neoforge.mods.toml} is never read; the mod is the one its JarJar carries.
 * Ixeris ({@code ixeris_dummy} outside, {@code ixeris} inside), Sodium's NeoForge build and Crash Assistant are this
 * shape. The trigger is the services list, never the mod's name: the control jars below are the same bytes without it.
 */
@ResourceLock("ModCatalog") @ResourceLock("system-properties")
class EarlyServiceJarMetadataTest {
	private static final String BOOTSTRAPPER = "META-INF/services/net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper";

	@TempDir Path root;

	@BeforeEach @AfterEach void reset() {
		DuplicateModArbiter.reset(); MultiLoaderArbiter.reset(); CompatibilityFindings.reset(); MetadataFailures.reset();
		EarlyServiceJars.reset();
	}

	/** RED before the fix: [kiln_dummy, kiln] — the wrapper's launcher toml became a mod of its own. */
	@Test void theWrapperDeclaresNoModAndItsJarJarModIsTheOneThatLoads() throws Exception {
		Path kiln = install("kiln-2.0.jar", wrapper("kiln_dummy", true, true, false));
		DuplicateModArbiter.Decision decision = decide();

		assertEquals(List.of("kiln"), forgeFamilyIds(), "the NeoForge mods this boot lists, as genuine FML lists them");
		assertFalse(decision.suppressed(kiln), "the wrapper is not a loser: its classes and services stay");

		KernelBoot.ForgeFamilyMods forgeFamily = KernelBoot.discoverForgeFamilyModJars(mods(), decision);
		assertTrue(forgeFamily.jars().contains(kiln), "still a NeoForge jar of mods/: on the class path, and its "
				+ "GraphicsBootstrapper still runs");
		assertTrue(forgeFamily.mixinConfigs().stream().noneMatch(c -> c.config().equals("kiln_dummy.mixins.json")),
				"nor do the [[mixins]] of a manifest genuine FML never reads register: " + forgeFamily.mixinConfigs());

		Path nested = only(DuplicateModArbiter.currentPlan().nestedFiles());
		assertEquals("", KernelModCatalog.bundledBy(nested.toString(), mods()),
				"the mod the player installed is listed as installed, not as something its wrapper carries");
	}

	/** Control: the same bytes without the services file are a mod jar like any other, read as before. */
	@Test void withoutTheServicesListTheSameJarIsAModJar() throws Exception {
		install("kiln-2.0.jar", wrapper("kiln_dummy", false, true, false));
		decide();
		assertEquals(List.of("kiln_dummy", "kiln"), forgeFamilyIds());
	}

	/** Control: only a jar of mods/ itself is looked at; a JarJar child listing the service is read like any nested mod. */
	@Test void aServicesListInsideTheJarJarDoesNotMakeTheWrapperAServiceJar() throws Exception {
		install("kiln-2.0.jar", wrapper("kiln_dummy", false, true, true));
		decide();
		assertEquals(List.of("kiln_dummy", "kiln"), forgeFamilyIds());
	}

	/**
	 * Sodium's shape: the wrapper's toml names the same id as the mod inside it. Only the inner one claims it, so there
	 * is no duplicate to arbitrate and the id loads from the inner jar.
	 */
	@Test void aWrapperNamingTheIdOfItsOwnJarJarModIsNoDuplicate() throws Exception {
		Path kiln = install("kiln-2.0.jar", wrapper("kiln", true, true, false));
		decide();
		assertEquals(List.of("kiln"), forgeFamilyIds());
		Path claimant = DuplicateModArbiter.loadedClaimant("kiln");
		assertNotNull(claimant);
		assertFalse(claimant.equals(kiln.toAbsolutePath()), "kiln loads from the jar inside, not from the wrapper: " + claimant);
	}

	/**
	 * Crash Assistant's shape: no {@code metadata.json}, the mod jar just sits in {@code META-INF/jarjar/} (its own
	 * dependency locator adds it on NeoForge). The wrapper still roots the walk that finds it.
	 */
	@Test void aWrapperWithoutJarJarMetadataStillCarriesItsMod() throws Exception {
		install("kiln-2.0.jar", wrapper("kiln_dummy", true, false, false));
		decide();
		assertEquals(List.of("kiln"), forgeFamilyIds());
	}

	/**
	 * The merged-pack shape: the wrapper beside a Fabric build of the same mod. The wrapped mod is what the player
	 * installed, so it contends as a jar of mods/ does and wins by the top-level preference (NeoForge first), as the
	 * wrapper did when it claimed the id itself. Pinned to Fabric, the Fabric build loads and the whole wrapper — its
	 * classes and its services — stays out with the mod it carries.
	 */
	@Test void besideAnotherBuildTheWrappedModContendsAsAnInstalledJar() throws Exception {
		Path kiln = install("kiln-2.0.jar", wrapper("kiln", true, true, false));
		Path fabric = install("kiln-fabric-2.0.jar", zip(Map.of("fabric.mod.json",
				"{\"schemaVersion\":1,\"id\":\"kiln\",\"version\":\"2.0\"}".getBytes(StandardCharsets.UTF_8))));
		DuplicateModArbiter.Decision decision = decide();
		assertFalse(decision.suppressed(kiln));
		assertTrue(decision.suppressed(fabric), "the NeoForge build loads, by the top-level preference");
		assertEquals(List.of("kiln"), forgeFamilyIds());

		reset();
		System.setProperty("forbric.modOwner", "kiln=fabric");
		try {
			decision = decide();
			assertFalse(decision.suppressed(fabric), "pinned: the Fabric build loads");
			assertTrue(decision.suppressed(kiln), "and the wrapper of the build that lost stays out with it");
			assertEquals(List.of(), DuplicateModArbiter.currentPlan().nestedFiles());
			assertFalse(KernelBoot.discoverForgeFamilyModJars(mods(), decision).jars().contains(kiln));
		} finally {
			System.clearProperty("forbric.modOwner");
		}
	}

	/**
	 * The same, when the bounded search gives up before the pin is settled and the selection falls back: the wrapper
	 * still follows the mod it carries, as the model's clause has it, rather than loading because it has no identity.
	 */
	@Test void theFallbackSelectionKeepsAWrapperWithTheModItCarries() throws Exception {
		Path kiln = install("kiln-2.0.jar", wrapper("kiln", true, true, false));
		Path fabric = install("kiln-fabric-2.0.jar", zip(Map.of("fabric.mod.json",
				"{\"schemaVersion\":1,\"id\":\"kiln\",\"version\":\"2.0\"}".getBytes(StandardCharsets.UTF_8))));
		System.setProperty("forbric.modOwner", "kiln=fabric");
		System.setProperty("forbric.arbitrationMaxNodes", "1");
		try {
			DuplicateModArbiter.Decision decision = decide();
			assertFalse(decision.suppressed(fabric), "pinned: the Fabric build loads");
			assertTrue(decision.suppressed(kiln), "and the wrapper of the build that lost stays out with it");
		} finally {
			System.clearProperty("forbric.modOwner");
			System.clearProperty("forbric.arbitrationMaxNodes");
		}
	}

	/**
	 * A universal jar — fabric.mod.json, a NeoForge @Mod and its toml — that also lists an early service. NeoForge loads
	 * it as a service jar with no mod, so its NeoForge half has nothing to load; it loads as its Fabric mod, as on native
	 * Fabric. RED before: NeoForge won by preference, the Fabric half was suppressed, and the mod loaded on neither side.
	 */
	@Test void aUniversalJarListingAnEarlyServiceLoadsAsItsFabricMod() throws Exception {
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("fabric.mod.json", ("{\"schemaVersion\":1,\"id\":\"foo\",\"version\":\"1.0\","
				+ "\"entrypoints\":{\"main\":[\"foo.FooFabric\"]}}").getBytes(StandardCharsets.UTF_8));
		entries.put("META-INF/neoforge.mods.toml", toml("foo", "").getBytes(StandardCharsets.UTF_8));
		entries.put(BOOTSTRAPPER, "foo.Boot\n".getBytes(StandardCharsets.UTF_8));
		entries.put("foo/FooFabric.class", type("foo/FooFabric", "net/fabricmc/api/ModInitializer", null));
		entries.put("foo/FooNeo.class", type("foo/FooNeo", null, "Lnet/neoforged/fml/common/Mod;"));
		Path foo = install("foo-universal.jar", zip(entries));
		DuplicateModArbiter.Decision decision = decide();

		assertEquals(new JarClaim.Owned(net.forbric.api.Ecosystem.FABRIC), MultiLoaderArbiter.claimOf(foo),
				"the half that can load a mod from it");
		assertFalse(MultiLoaderArbiter.suppressedFor(foo, net.forbric.api.Ecosystem.FABRIC));
		assertFalse(decision.suppressed(foo));
		assertEquals(foo.toAbsolutePath(), DuplicateModArbiter.loadedClaimant("foo"), "foo loads, from this jar");
		assertEquals(List.of(), forgeFamilyIds(), "and not as a NeoForge mod, which genuine FML never reads from it");
	}

	/** A wrapper carrying no mod — only its services — is still the player's install: on the class path, never suppressed. */
	@Test void aServiceJarCarryingNoModStillLoadsItsClasses() throws Exception {
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("META-INF/neoforge.mods.toml", toml("probe_dummy", "").getBytes(StandardCharsets.UTF_8));
		entries.put(BOOTSTRAPPER, "probe.Boot\n".getBytes(StandardCharsets.UTF_8));
		entries.put("probe/Boot.class", type("probe/Boot"));
		Path probe = install("probe.jar", zip(entries));
		DuplicateModArbiter.Decision decision = decide();
		assertFalse(decision.suppressed(probe));
		assertTrue(KernelBoot.discoverForgeFamilyModJars(mods(), decision).jars().contains(probe));
		assertEquals(List.of(), PassiveSeeder.arbitratedForgeFamilyMods(mods()).stream().map(DiscoveredMod::getId).toList());
	}

	private List<String> forgeFamilyIds() throws Exception {
		List<String> ids = new ArrayList<>();
		Set<String> seen = new LinkedHashSet<>();
		for (DiscoveredMod mod : PassiveSeeder.arbitratedForgeFamilyMods(mods())) {
			ids.add(mod.getId());
			seen.add(mod.getId());
		}
		NestedCandidatePlan plan = DuplicateModArbiter.currentPlan();
		assertNotNull(plan, "arbitration planned this instance");
		for (DiscoveredMod mod : PassiveSeeder.arbitratedNestedForgeFamilyMods(plan.nestedFiles(), seen)) ids.add(mod.getId());
		return ids;
	}

	private static Path only(List<Path> paths) {
		assertEquals(1, paths.size(), "one nested jar: " + paths);
		return paths.get(0);
	}

	private Path mods() throws Exception {
		Path mods = root.resolve("mods");
		Files.createDirectories(mods);
		return mods;
	}

	private Path install(String name, byte[] bytes) throws Exception {
		Path path = mods().resolve(name);
		Files.write(path, bytes);
		return path;
	}

	private DuplicateModArbiter.Decision decide() throws Exception {
		return DuplicateModArbiter.arbitrate(mods(), EnvType.CLIENT);
	}

	/**
	 * {@code kiln-2.0.jar}: a toml declaring {@code outerId} with a {@code [[mixins]]} config it carries, a JarJar child
	 * {@code kiln-mod.jar} declaring {@code kiln}, and — when {@code services} — a GraphicsBootstrapper services file.
	 * {@code metadata}: whether the child is declared in {@code META-INF/jarjar/metadata.json}; {@code nestedServices}:
	 * whether the child (rather than the wrapper) lists the service.
	 */
	private static byte[] wrapper(String outerId, boolean services, boolean metadata, boolean nestedServices) throws Exception {
		Map<String, byte[]> child = new LinkedHashMap<>();
		child.put("META-INF/neoforge.mods.toml", toml("kiln", "").getBytes(StandardCharsets.UTF_8));
		child.put("kiln/KilnMod.class", type("kiln/KilnMod"));
		if (nestedServices) child.put(BOOTSTRAPPER, "kiln.Boot\n".getBytes(StandardCharsets.UTF_8));

		Map<String, byte[]> outer = new LinkedHashMap<>();
		outer.put("META-INF/neoforge.mods.toml", toml(outerId, "[[mixins]]\nconfig=\"kiln_dummy.mixins.json\"\n")
				.getBytes(StandardCharsets.UTF_8));
		outer.put("kiln_dummy.mixins.json", "{\"package\":\"kiln.mixin\",\"mixins\":[]}".getBytes(StandardCharsets.UTF_8));
		outer.put("kiln/Boot.class", type("kiln/Boot"));
		outer.put("META-INF/jarjar/kiln-mod.jar", zip(child));
		if (metadata) {
			outer.put("META-INF/jarjar/metadata.json", ("{\"jars\":[{\"path\":\"META-INF/jarjar/kiln-mod.jar\",\"identifier\":"
					+ "{\"group\":\"example\",\"artifact\":\"kiln\"},\"version\":{\"range\":\"[2,)\",\"artifactVersion\":\"2.0\"}}]}")
					.getBytes(StandardCharsets.UTF_8));
		}
		if (services) outer.put(BOOTSTRAPPER, "kiln.Boot\n".getBytes(StandardCharsets.UTF_8));
		return zip(outer);
	}

	private static byte[] type(String name) {
		return type(name, null, null);
	}

	/** A class {@code name} implementing {@code itf} (or nothing) and annotated {@code annotation(value = "foo")}. */
	private static byte[] type(String name, String itf, String annotation) {
		org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(0);
		writer.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC, name, null, "java/lang/Object",
				itf == null ? null : new String[] {itf});
		if (annotation != null) {
			var visitor = writer.visitAnnotation(annotation, true);
			visitor.visit("value", "foo");
			visitor.visitEnd();
		}
		writer.visitEnd();
		return writer.toByteArray();
	}

	private static String toml(String id, String extra) {
		return "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n" + extra + "[[mods]]\nmodId=\"" + id
				+ "\"\nversion=\"2.0\"\n";
	}

	private static byte[] zip(Map<String, byte[]> resources) throws Exception {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
			for (var entry : new TreeMap<>(resources).entrySet()) {
				ZipEntry part = new ZipEntry(entry.getKey());
				part.setTime(0);
				zip.putNextEntry(part);
				zip.write(entry.getValue());
				zip.closeEntry();
			}
		}
		return bytes.toByteArray();
	}
}
