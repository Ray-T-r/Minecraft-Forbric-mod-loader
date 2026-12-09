package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import net.fabricmc.api.EnvType;
import net.forbric.api.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.*;

@ResourceLock("ModCatalog") @ResourceLock("system-properties")
class CandidateContractScannerTest {
	@TempDir Path dir;
	@BeforeEach @AfterEach void reset() {
		DuplicateModArbiter.reset(); CompatibilityFindings.reset();
		System.clearProperty(DuplicateModArbiter.OWNER_OVERRIDE);
		System.setProperty("forbric.dupeIdPreference", "neoforge,fabric,minecraftforge");
	}
	@AfterEach void clearPreference() { System.clearProperty("forbric.dupeIdPreference"); }

	@Test void mandatoryVersionsOverrideAnOtherwisePreferredEcosystem() throws Exception {
		var claims = versionPack(">=2", false);
		var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
		assertTrue(decision.suppressed(claims.get(1).jar()));
		assertFalse(decision.suppressed(claims.get(2).jar()));
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
	}

	@Test void impossibleVersionProducesAConfirmedFindingAndKeepsTheOverride() throws Exception {
		var claims = versionPack(">=2", false);
		System.setProperty(DuplicateModArbiter.OWNER_OVERRIDE, "dep=neoforge");
		var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
		assertFalse(decision.suppressed(claims.get(1).jar()));
		assertTrue(decision.suppressed(claims.get(2).jar()));
		assertTrue(CompatibilityFindings.confirmedRequired().stream().anyMatch(f -> f.detail().contains("requires dep >=2")));
	}

	@Test void aSoftMetadataRecommendationCannotEliminateAnInstalledCandidate() throws Exception {
		var claims = versionPack(">=2", true);
		var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
		assertFalse(decision.suppressed(claims.get(1).jar()));
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
	}

	@Test void anUnconditionalRequiredMixinChoosesTheCandidateThatActuallyHasItsTarget() throws Exception {
		var claims = targetPack(true, false);
		var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
		assertTrue(decision.suppressed(claims.get(1).jar()));
		assertFalse(decision.suppressed(claims.get(2).jar()));
	}

	/**
	 * Iris' Fabric build beside only sodium's NeoForge build: a required mixin into a class only the dependency's build
	 * for the consumer's own ecosystem has. No installed jar has the target, so the contract scan used to drop the
	 * reference as "not a dependency's" and the mixin went silently inert. It is named now, in both directions, and
	 * since no installed build could change it, it neither moves the selection nor stops the launch.
	 */
	@Test void aRequiredMixinIntoTheOtherEcosystemsBuildOfADependencyNamesTheBuildItNeeds() throws Exception {
		for (boolean fabricConsumer : List.of(true, false)) {
			reset();
			String platform = fabricConsumer ? "fabric" : "neoforge";
			Path mods = foreignBuildInstance(fabricConsumer, "org/example/dep/" + platform + "/Impl", false, "org/example/dep");
			var decision = DuplicateModArbiter.arbitrate(mods, EnvType.CLIENT);
			assertTrue(decision.suppressedJars().isEmpty(), "there is nothing to choose between: the selection stands");
			var finding = ecosystemBuildFinding().orElseThrow(() -> new AssertionError(platform + ": "
					+ CompatibilityFindings.all()));
			assertEquals(CompatibilityFinding.Confidence.CONFIRMED, finding.confidence(), finding.toString());
			assertFalse(finding.required(), "native Mixin only warns about a missing target: named, never a launch stop");
			assertTrue(finding.detail().contains("org.example.dep." + platform + ".Impl"), finding.detail());
			assertTrue(finding.detail().contains((fabricConsumer ? Ecosystem.FABRIC : Ecosystem.NEOFORGE) + " build"), finding.detail());
			assertTrue(CompatibilityFindings.confirmedRequired().isEmpty(), CompatibilityFindings.all().toString());
		}
	}

	/** An unconditional entrypoint call into the missing build is the same contract as a required mixin target. */
	@Test void anUnconditionalEntrypointCallIntoTheOtherEcosystemsBuildIsNamedToo() throws Exception {
		ClassWriter entry = new ClassWriter(0); entry.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Main", null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor method = entry.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); method.visitCode();
		method.visitMethodInsn(Opcodes.INVOKESTATIC, "org/example/dep/fabric/Hooks", "init", "()V", false);
		method.visitInsn(Opcodes.RETURN); method.visitMaxs(0, 1); method.visitEnd(); entry.visitEnd();
		Path app = fabric("app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}", Map.of("app/Main.class", entry.toByteArray()));
		Path mods = instance(app, neo("dep-neo.jar", "dep", "1", depClasses("org/example/dep", "neoforge")));
		DuplicateModArbiter.arbitrate(mods, EnvType.CLIENT);
		var finding = ecosystemBuildFinding().orElseThrow(() -> new AssertionError(CompatibilityFindings.all().toString()));
		assertEquals(CompatibilityFinding.Confidence.CONFIRMED, finding.confidence(), finding.toString());
		assertTrue(finding.detail().contains("org.example.dep.fabric.Hooks"), finding.detail());
	}

	@Test void aPluginControlledMixinIntoTheOtherEcosystemsBuildIsOnlyASuspicion() throws Exception {
		Path mods = foreignBuildInstance(true, "org/example/dep/fabric/Impl", true, "org/example/dep");
		DuplicateModArbiter.arbitrate(mods, EnvType.CLIENT);
		var finding = ecosystemBuildFinding().orElseThrow(() -> new AssertionError(CompatibilityFindings.all().toString()));
		assertEquals(CompatibilityFinding.Confidence.SUSPECTED, finding.confidence(), "a plugin may never apply it");
	}

	/**
	 * What the attribution must NOT claim. A missing class outside the dependency's own packages belongs to no
	 * dependency (a compat mixin for a mod that is not installed is ordinary); a dependency whose own classes share no
	 * package root of three segments has no namespace to attribute by; and a dependency that does have a build for
	 * the consumer's ecosystem installed is version drift or a choice, which the existing contracts handle.
	 */
	@Test void aMissingClassIsAttributedOnlyInsideAForeignOnlyDependencysOwnPackages() throws Exception {
		DuplicateModArbiter.arbitrate(foreignBuildInstance(true, "org/elsewhere/compat/Impl", false, "org/example/dep"), EnvType.CLIENT);
		assertTrue(ecosystemBuildFinding().isEmpty(), "outside the dependency's packages: " + CompatibilityFindings.all());
		reset();
		DuplicateModArbiter.arbitrate(foreignBuildInstance(true, "dep/fabric/Impl", false, "dep"), EnvType.CLIENT);
		assertTrue(ecosystemBuildFinding().isEmpty(), "a one-segment root names no namespace: " + CompatibilityFindings.all());
		reset();
		Path mods = foreignBuildInstance(true, "org/example/dep/fabric/Impl", false, "org/example/dep");
		Files.write(mods.resolve("dep-fab.jar"), Files.readAllBytes(fabric("dep-fab.jar", "dep", "2", "", depClasses("org/example/dep", "fabric"))));
		DuplicateModArbiter.arbitrate(mods, EnvType.CLIENT);
		assertTrue(ecosystemBuildFinding().isEmpty(), "the consumer's own ecosystem has a build installed: " + CompatibilityFindings.all());
	}

	private static Optional<CompatibilityFinding> ecosystemBuildFinding() {
		return CompatibilityFindings.all().stream().filter(f -> f.modId().equals("app") && f.id().startsWith("arbitration:ecosystem-build:")).findFirst();
	}

	/**
	 * app (Fabric when {@code fabricConsumer}, NeoForge otherwise) requires dep and has one mixin on {@code target};
	 * the only installed dep is the other ecosystem's build, holding {@code <root>/common/Api} and its own platform class.
	 */
	private Path foreignBuildInstance(boolean fabricConsumer, String target, boolean plugin, String depRoot) throws Exception {
		String config = "{\"required\":true,\"package\":\"app.mixin\",\"mixins\":[\"Target\"]" + (plugin ? ",\"plugin\":\"app.ConditionalPlugin\"" : "") + "}";
		Map<String, byte[]> resources = Map.of("app.mixins.json", config.getBytes(StandardCharsets.UTF_8), "app/mixin/Target.class", mixinOn(target, writer -> { }));
		Path app;
		Path dep;
		if (fabricConsumer) {
			app = fabric("app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"mixins\":[\"app.mixins.json\"]", resources);
			dep = neo("dep-neo.jar", "dep", "1", depClasses(depRoot, "neoforge"));
		} else {
			String toml = "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"app\"\nversion=\"1\"\n"
					+ "[[mixins]]\nconfig=\"app.mixins.json\"\n"
					+ "[[dependencies.app]]\nmodId=\"dep\"\ntype=\"required\"\nversionRange=\"[0,)\"\nordering=\"NONE\"\nside=\"BOTH\"\n";
			Map<String, byte[]> all = new LinkedHashMap<>(resources); all.put("META-INF/neoforge.mods.toml", toml.getBytes(StandardCharsets.UTF_8));
			app = jar("app-neo.jar", all);
			dep = fabric("dep-fab.jar", "dep", "1", "", depClasses(depRoot, "fabric"));
		}
		return instance(app, dep);
	}

	private static Map<String, byte[]> depClasses(String root, String platform) {
		return Map.of(root + "/common/Api.class", api(root + "/common/Api", true), root + "/" + platform + "/Platform.class", api(root + "/" + platform + "/Platform", false));
	}

	private Path instance(Path... jars) throws Exception {
		Path mods = Files.createDirectories(dir.resolve("instance-" + System.nanoTime()).resolve("mods"));
		for (Path jar : jars) Files.copy(jar, mods.resolve(jar.getFileName()));
		return mods;
	}

	@Test void optionalAndPluginControlledMixinsAreOnlySuspicions() throws Exception {
		for (boolean plugin : List.of(false, true)) {
			reset();
			var claims = targetPack(plugin, plugin);
			var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
			assertFalse(decision.suppressed(claims.get(1).jar()));
			assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
			assertTrue(CompatibilityFindings.all().stream().anyMatch(f -> f.confidence() == CompatibilityFinding.Confidence.SUSPECTED));
		}
	}

	@Test void aClientOnlyMixinIsNotARequiredServerContract() throws Exception {
		var claims = targetPack(true, false, "CLIENT");
		var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.SERVER);
		assertFalse(decision.suppressed(claims.get(1).jar()));
		assertTrue(CompatibilityFindings.all().isEmpty(), "a known disabled mixin is neither broken nor suspected");
	}

	@Test void aShadowedFieldChoosesTheBuildThatDeclaresIt() throws Exception {
		var claims = memberPack(true, "", mixin(shadowField("count", "I", false)), shared(), shared("f:count:I"));
		var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
		assertTrue(decision.suppressed(claims.get(1).jar()), "the preferred NeoForge build lacks the shadowed field");
		assertFalse(decision.suppressed(claims.get(2).jar()));
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
	}

	@Test void aShadowMustAlsoMatchTheTargetsStaticModifier() throws Exception {
		var claims = memberPack(true, "", mixin(shadowField("count", "I", false)), shared("sf:count:I"), shared("f:count:I"));
		assertTrue(DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT).suppressed(claims.get(1).jar()));
	}

	@Test void shadowPrefixesAndAliasesAreTheNamesMixinLooksFor() throws Exception {
		var claims = memberPack(true, "", mixin(shadowMethod("shadow$tick", "()V", null, List.of())), shared(), shared("m:tick()V"));
		assertTrue(DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT).suppressed(claims.get(1).jar()));
		reset();
		claims = memberPack(true, "", mixin(shadowMethod("tick", "()V", null, List.of("legacyTick"))), shared("m:legacyTick()V"), shared("m:tick()V"));
		assertFalse(DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT).suppressed(claims.get(1).jar()),
				"an alias the preferred build declares satisfies the shadow");
	}

	@Test void accessorAndInvokerNamesAreInflectedLikeMixinDoes() throws Exception {
		for (var shape : List.of(
				List.of("accessor:getCount:()I", "f:count:I"),
				List.of("accessor:setCount:(I)V", "f:count:I"),
				List.of("accessor:getMAX_SIZE:()I", "f:MAX_SIZE:I"),
				List.of("invoker:callTick:()V", "m:tick()V"),
				List.of("invoker:createShared:()Ldep/Shared;", "m:<init>()V"))) {
			reset();
			String[] parts = shape.get(0).split(":");
			var claims = memberPack(true, "", mixin(generated(parts[0], parts[1], parts[2])), shared(), shared(shape.get(1)));
			assertTrue(DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT).suppressed(claims.get(1).jar()), shape.toString());
		}
	}

	@Test void anInjectorTargetIsRequiredOnlyWhenMixinWouldRequireAMatch() throws Exception {
		var claims = memberPack(true, "", mixin(inject("tick", null)), shared(), shared("m:tick()V"));
		assertFalse(DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT).suppressed(claims.get(1).jar()));
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
		assertTrue(CompatibilityFindings.all().stream().anyMatch(f -> f.detail().contains("injects into dep/Shared#tick")),
				"an unrequired injector that cannot match is still reported");
		for (String requirement : List.of("config", "annotation")) {
			reset();
			claims = memberPack(true, requirement.equals("config") ? ",\"injectors\":{\"defaultRequire\":1}" : "",
					mixin(inject("tick()V", requirement.equals("annotation") ? 1 : null)), shared("m:tock()V"), shared("m:tick()V"));
			assertTrue(DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT).suppressed(claims.get(1).jar()), requirement);
		}
	}

	@Test void aMemberThatAnotherMixinAddsIsUnprovedRatherThanMissing() throws Exception {
		var claims = memberPack(true, "", mixin(shadowField("count", "I", false)), shared(), shared());
		addMixin(claims.get(0).jar(), "Adds", "dep/Shared", writer -> writer.visitField(Opcodes.ACC_PRIVATE, "count", "I", null, null).visitEnd());
		var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
		assertFalse(decision.suppressed(claims.get(1).jar()), "no build is proved to miss it, so the preference stands");
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
	}

	@Test void optionalMixinMembersAreOnlySuspicions() throws Exception {
		var claims = memberPack(false, "", mixin(shadowField("count", "I", false)), shared(), shared("f:count:I"));
		assertFalse(DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT).suppressed(claims.get(1).jar()));
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
		assertTrue(CompatibilityFindings.all().stream().anyMatch(f -> f.detail().contains("shadows field dep/Shared#count:I")));
	}

	@Test void noInstalledBuildWithTheMemberIsReportedButNeverAStop() throws Exception {
		var claims = memberPack(true, "", mixin(shadowField("count", "I", false)), shared(), shared());
		var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
		assertFalse(decision.suppressed(claims.get(1).jar()));
		assertTrue(CompatibilityFindings.all().stream().anyMatch(f -> f.detail().contains("shadows field dep/Shared#count:I")));
	}

	@Test void whatAMixinBodyCallsInADependencyIsASuspicionNotAChoice() throws Exception {
		var claims = memberPack(true, "", mixinOn("net/minecraft/Game", writer -> {
			MethodVisitor handler = writer.visitMethod(Opcodes.ACC_PRIVATE, "onTick", "()V", null, null); handler.visitCode();
			handler.visitMethodInsn(Opcodes.INVOKESTATIC, "dep/Shared", "needed", "()V", false);
			handler.visitInsn(Opcodes.RETURN); handler.visitMaxs(0, 1); handler.visitEnd();
		}), shared(), shared("sm:needed()V"));
		assertFalse(DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT).suppressed(claims.get(1).jar()));
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
		assertTrue(CompatibilityFindings.all().stream().anyMatch(f -> f.detail().contains("runs only when its target does")
				&& f.detail().contains("dep/Shared#needed()V")));
		reset();
		claims = memberPack(true, "", mixinOn("net/minecraft/Game", writer -> {
			MethodVisitor handler = writer.visitMethod(Opcodes.ACC_PRIVATE, "onTick", "()V", null, null); handler.visitCode();
			handler.visitMethodInsn(Opcodes.INVOKESTATIC, "dep/Shared", "needed", "()V", false);
			handler.visitInsn(Opcodes.RETURN); handler.visitMaxs(0, 1); handler.visitEnd();
		}), shared("sm:needed()V"), shared("sm:needed()V"));
		DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
		assertTrue(CompatibilityFindings.all().isEmpty(), "a body reference the chosen build meets is silent");
	}

	@Test void aTargetTheModShipsItselfIsNotAChoiceBetweenBuilds() throws Exception {
		var claims = memberPack(true, "", mixinOn("app/Own", writer -> writer.visitField(Opcodes.ACC_PRIVATE, "count", "I", null, null)
				.visitAnnotation("Lorg/spongepowered/asm/mixin/Shadow;", false).visitEnd()), shared(), shared());
		addClass(claims.get(0).jar(), "app/Own", classWith("app/Own"));
		DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
		assertTrue(CompatibilityFindings.all().stream().noneMatch(f -> f.detail().contains("shadows field")));
	}

	@Test void theWholeInstanceSelectionAlsoHonoursMixinMembers() throws Exception {
		var claims = memberPack(true, "", mixin(shadowField("count", "I", false)), shared(), shared("f:count:I"));
		Path mods = Files.createDirectories(dir.resolve("instance").resolve("mods"));
		for (var claim : claims) Files.copy(claim.jar(), mods.resolve(claim.jar().getFileName()));
		var decision = DuplicateModArbiter.arbitrate(mods, EnvType.CLIENT);
		assertTrue(decision.suppressed(mods.resolve("dep-neo.jar")), "the preferred NeoForge build lacks the shadowed field");
		assertFalse(decision.suppressed(mods.resolve("dep-fab.jar")));
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
	}

	@Test void aLifecycleListenerIsHeldToTheMembersItCalls() throws Exception {
		var claims = subscriberPack("Lnet/neoforged/fml/event/lifecycle/FMLCommonSetupEvent;", null);
		var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
		assertTrue(decision.suppressed(claims.get(1).jar()), "common setup runs on every launch and calls what the preferred build lacks");
		assertFalse(decision.suppressed(claims.get(2).jar()));
	}

	@Test void anyOtherListenerIsOnlyASuspicion() throws Exception {
		var claims = subscriberPack("Lnet/neoforged/neoforge/event/tick/ServerTickEvent$Post;", null);
		assertFalse(DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT).suppressed(claims.get(1).jar()));
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
		assertTrue(CompatibilityFindings.all().stream().anyMatch(f -> f.detail().contains("dep/Api#needed()V")));
		assertTrue(CompatibilityFindings.all().stream().noneMatch(f -> f.detail().contains("closure remains unproved")),
				"what the scan cannot follow in a listener that may never run is not reported");
	}

	@Test void aListenerForTheOtherSideIsNotScanned() throws Exception {
		var claims = subscriberPack("Lnet/neoforged/fml/event/lifecycle/FMLCommonSetupEvent;", "CLIENT");
		assertFalse(DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.SERVER).suppressed(claims.get(1).jar()));
		assertTrue(CompatibilityFindings.all().stream().noneMatch(f -> f.detail().contains("dep/Api#needed()V")));
	}

	@Test void whatTheScanCouldNotFollowOnAPathThatMayNotRunIsNotAPlayerNote() throws Exception {
		var claims = helperPack("entry-branch", Opcodes.ACC_PUBLIC, false, 1);
		assertTrue(helperSelection(claims).uncertain().stream().anyMatch(r -> !r.hard() && r.id().startsWith("entry-closure:")),
				"the rule itself is kept");
		reset();
		claims = helperPack("entry-branch", Opcodes.ACC_PUBLIC, false, 1);
		DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
		assertTrue(CompatibilityFindings.all().stream().noneMatch(f -> f.detail().contains("closure remains unproved")));
	}

	@Test void selectorsAreParsedTheWayMixinReadsThem() {
		assertEquals("tick", CandidateContractScanner.selector("tick", "dep/Shared").name());
		assertNull(CandidateContractScanner.selector("tick", "dep/Shared").desc());
		assertEquals("(I)V", CandidateContractScanner.selector("tick(I)V", "dep/Shared").desc());
		assertEquals("tick", CandidateContractScanner.selector("Ldep/Shared;tick(I)V", "dep/Shared").name());
		assertEquals("tick", CandidateContractScanner.selector("dep.Shared.tick(I)V", "dep/Shared").name());
		assertEquals("count", CandidateContractScanner.selector("count:I", "dep/Shared").name());
		assertEquals("tick", CandidateContractScanner.selector("tick*", "dep/Shared").name());
		assertEquals("<init>", CandidateContractScanner.selector("<init>(I)V", "dep/Shared").name());
		assertNull(CandidateContractScanner.selector("*", "dep/Shared").name(), "a wildcard names no member");
		assertNull(CandidateContractScanner.selector("Ldep/Other;tick(I)V", "dep/Shared"), "another class's member");
		assertNull(CandidateContractScanner.selector("/tick.*/", "dep/Shared"));
		assertNull(CandidateContractScanner.selector("@Dynamic", "dep/Shared"));
		assertNull(CandidateContractScanner.selector("tick(I", "dep/Shared"), "an unterminated descriptor");
	}

	@Test void directUnconditionalEntrypointCallsCheckTheActualMemberDescriptor() throws Exception {
		var claims = apiPack(false);
		var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
		assertTrue(decision.suppressed(claims.get(1).jar()));
		assertFalse(decision.suppressed(claims.get(2).jar()));
	}

	@Test void anUnexecutedPlatformBranchIsNotPromotedToAHardDependency() throws Exception {
		var claims = apiPack(true);
		var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
		assertFalse(decision.suppressed(claims.get(1).jar()));
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
		assertTrue(CompatibilityFindings.all().stream().anyMatch(f -> f.confidence() == CompatibilityFinding.Confidence.SUSPECTED));
	}

	@Test void staticAndInstanceMethodCallsCannotShareAnIncompatibleSameNamedMember() throws Exception {
		for (int opcode : List.of(Opcodes.INVOKESTATIC, Opcodes.INVOKEVIRTUAL)) {
			reset(); boolean needsStatic = opcode == Opcodes.INVOKESTATIC;
			var claims = abiPack(opcode, false, false, !needsStatic, false, needsStatic, false, false);
			var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
			assertTrue(decision.suppressed(claims.get(1).jar()), "same descriptor is not proof when staticness differs");
			assertFalse(decision.suppressed(claims.get(2).jar()));
		}
	}

	@Test void theConstantPoolClassOrInterfaceKindMustMatchInBothDirections() throws Exception {
		for (boolean interfaceCall : List.of(false, true)) {
			reset();
			var claims = abiPack(interfaceCall ? Opcodes.INVOKEINTERFACE : Opcodes.INVOKEVIRTUAL, interfaceCall,
					!interfaceCall, false, interfaceCall, false, false, false);
			var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
			assertTrue(decision.suppressed(claims.get(1).jar()), "Methodref and InterfaceMethodref cannot be interchanged");
			assertFalse(decision.suppressed(claims.get(2).jar()));
		}
	}

	@Test void fieldOpcodesAlsoRequireTheMatchingStaticness() throws Exception {
		for (int opcode : List.of(Opcodes.GETSTATIC, Opcodes.GETFIELD, Opcodes.PUTSTATIC, Opcodes.PUTFIELD)) {
			reset(); boolean needsStatic = opcode == Opcodes.GETSTATIC || opcode == Opcodes.PUTSTATIC;
			var claims = abiPack(opcode, false, false, !needsStatic, false, needsStatic, true, false);
			var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
			assertTrue(decision.suppressed(claims.get(1).jar()), "a field name and descriptor do not establish GET/PUT linkage");
		}
	}

	@Test void aPrivateMemberThatAnAccessWidenerCouldExposeIsUnknownRatherThanBrokenOrProved() throws Exception {
		var claims = abiPack(Opcodes.INVOKESTATIC, false, false, true, false, true, false, true);
		var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
		assertTrue(decision.suppressed(claims.get(1).jar()), "the build that provably links is preferred");
		assertFalse(decision.suppressed(claims.get(2).jar()));
		assertTrue(CompatibilityFindings.all().isEmpty());
		// Unknown is not broken: chosen explicitly it loads and is reported unproved, never confirmed.
		reset(); System.setProperty(DuplicateModArbiter.OWNER_OVERRIDE, "dep=neoforge");
		decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
		assertFalse(decision.suppressed(claims.get(1).jar()));
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
		assertTrue(CompatibilityFindings.all().stream().anyMatch(f -> f.id().equals("arbitration:selection")
				&& f.confidence() == CompatibilityFinding.Confidence.SUSPECTED && f.detail().contains("unproved")));
	}

	@Test void aDeclaredMixinCanProvideTheMissingMemberEvenWhenItsActivationIsConditional() throws Exception {
		for (boolean plugin : List.of(false, true)) {
			reset(); var claims = apiPack(false);
			addAugmentingMixin(claims.getFirst().jar(), plugin, null);
			var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
			assertTrue(decision.suppressed(claims.get(1).jar()), "the build that already has the member is preferred");
			assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
			reset(); System.setProperty(DuplicateModArbiter.OWNER_OVERRIDE, "dep=neoforge");
			decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
			assertFalse(decision.suppressed(claims.get(1).jar()), "pre-Mixin absence cannot disqualify a candidate whose target may change");
			assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
			assertTrue(CompatibilityFindings.all().stream().anyMatch(f -> f.confidence() == CompatibilityFinding.Confidence.SUSPECTED));
		}
	}

	@Test void aKnownDisabledMixinCannotMaskAGenuineServerMemberMismatch() throws Exception {
		var claims = apiPack(false);
		addAugmentingMixin(claims.getFirst().jar(), false, "CLIENT");
		var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.SERVER);
		assertTrue(decision.suppressed(claims.get(1).jar()));
		assertFalse(decision.suppressed(claims.get(2).jar()));
	}

	@Test void uniquelyDispatchedHelperChainsConstrainTheActualExternalMember() throws Exception {
		for (int access : List.of(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, Opcodes.ACC_PRIVATE, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL)) {
			reset(); var claims = helperPack("straight", access, false, 3);
			var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
			assertTrue(decision.suppressed(claims.get(1).jar()), "proved helper closure must reject the missing API");
			assertFalse(decision.suppressed(claims.get(2).jar()));
			assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
		}
		reset(); var claims = helperPack("straight", Opcodes.ACC_PUBLIC, true, 2);
		assertTrue(DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT).suppressed(claims.get(1).jar()),
				"a final receiver class also proves the unique method body");
		reset(); claims = helperPack("other-class", Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, false, 2);
		assertTrue(DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT).suppressed(claims.get(1).jar()),
				"a separate same-jar helper class is included in the closure");
	}

	@Test void conditionalAndExceptionHandledHelpersNeverBecomeHardDependencies() throws Exception {
		for (String shape : List.of("entry-branch", "helper-branch", "helper-catch")) {
			reset(); var claims = helperPack(shape, Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, false, 2);
			var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
			assertFalse(decision.suppressed(claims.get(1).jar()), shape);
			assertTrue(CompatibilityFindings.confirmedRequired().isEmpty(), shape);
			assertTrue(CompatibilityFindings.all().stream().anyMatch(f -> f.confidence() == CompatibilityFinding.Confidence.SUSPECTED
					&& f.detail().contains("dep/Api#needed")), "retain the conditional member observation");
		}
	}

	@Test void satisfiedConditionalHelpersDoNotInventUnknownContracts() throws Exception {
		for (String shape : List.of("jdk-guard", "helper-branch-satisfied", "helper-catch-satisfied")) {
			reset(); var claims = helperPack(shape, Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, false, 1);
			var result = helperSelection(claims);
			assertEquals(JointCandidateSelector.Status.SOLVED, result.status(), shape);
			assertTrue(result.uncertain().isEmpty(), () -> shape + ": " + result.uncertain());
			assertTrue(result.unsatisfied().isEmpty());
		}
	}

	@Test void recursiveAndPolymorphicHelpersRemainExplicitlyUnproved() throws Exception {
		for (String shape : List.of("recursive", "polymorphic")) {
			reset(); var claims = helperPack(shape, shape.equals("recursive") ? Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC : Opcodes.ACC_PUBLIC, false, 1);
			var result = helperSelection(claims);
			assertEquals(JointCandidateSelector.Status.UNPROVED, result.status(), shape);
			assertTrue(result.selected().contains(claims.get(1).jar()), "an unproved body must not force the other ecosystem");
			assertTrue(result.unsatisfied().isEmpty());
			assertTrue(result.uncertain().stream().anyMatch(r -> r.detail().contains(shape.equals("recursive") ? "recursive helper" : "another body")));
			assertTrue(result.uncertain().stream().anyMatch(r -> r.detail().contains("dep/Api#needed") && !r.hard()));
		}
	}

	@Test void depthAndNodeBudgetsAreVisibleAndCannotTurnOmittedCallsIntoProof() throws Exception {
		for (String shape : List.of("straight", "fanout")) {
			reset(); int count = shape.equals("straight") ? CandidateContractScanner.HELPER_DEPTH_LIMIT + 2 : CandidateContractScanner.HELPER_NODE_LIMIT + 1;
			var claims = helperPack(shape, Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, false, count);
			var result = helperSelection(claims);
			assertEquals(JointCandidateSelector.Status.UNPROVED, result.status(), shape);
			assertTrue(result.selected().contains(claims.get(1).jar()));
			assertTrue(result.unsatisfied().isEmpty());
			assertTrue(result.uncertain().stream().anyMatch(r -> r.detail().contains("closure limit")));
		}
	}

	@Test void manualSelectionCannotSatisfyAMemberMissingBehindAProvedHelper() throws Exception {
		var claims = helperPack("straight", Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, false, 2);
		System.setProperty(DuplicateModArbiter.OWNER_OVERRIDE, "dep=neoforge");
		var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
		assertFalse(decision.suppressed(claims.get(1).jar()), "keep the explicit choice visible");
		assertTrue(CompatibilityFindings.confirmedRequired().stream().anyMatch(f -> f.detail().contains("dep/Api#needed")));
		assertTrue(CompatibilityFindings.confirmedRequired().stream().anyMatch(f -> f.id().equals("arbitration:selection")));
	}

	@Test void instructionBudgetAlsoLeavesAnExplicitUnprovedResult() throws Exception {
		var claims = helperPack("instruction-limit", Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, false, 1);
		var result = helperSelection(claims);
		assertEquals(JointCandidateSelector.Status.UNPROVED, result.status());
		assertTrue(result.selected().contains(claims.get(1).jar()));
		assertTrue(result.uncertain().stream().anyMatch(r -> r.detail().contains("instruction limit")));
	}

	@Test void anUnreachableMemberAfterRecursiveCallOrReturnCannotBecomeHard() throws Exception {
		for (String shape : List.of("recursive", "early-return")) {
			reset(); var claims = helperPack(shape, Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, false, 1);
			var result = helperSelection(claims);
			assertTrue(result.selected().contains(claims.get(1).jar()));
			assertTrue(result.unsatisfied().isEmpty());
		}
	}

	@Test void invokespecialConstructorAndSuperHelperAreStaticallyBound() throws Exception {
		// Shape 1: new app/Helper(); INVOKESPECIAL <init>()V on a non-final class with a public ctor.
		ClassWriter main = new ClassWriter(0);
		main.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Main", null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor init = main.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); init.visitCode();
		init.visitTypeInsn(Opcodes.NEW, "app/Helper"); init.visitInsn(Opcodes.DUP);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "app/Helper", "<init>", "()V", false); init.visitInsn(Opcodes.POP);
		init.visitInsn(Opcodes.RETURN); init.visitMaxs(2, 1); init.visitEnd(); main.visitEnd();
		ClassWriter helper = new ClassWriter(0);
		helper.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Helper", null, "java/lang/Object", null);
		MethodVisitor ctor = helper.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null); ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0); ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		ctor.visitMethodInsn(Opcodes.INVOKESTATIC, "dep/Api", "needed", "()V", false);
		ctor.visitInsn(Opcodes.RETURN); ctor.visitMaxs(1, 1); ctor.visitEnd(); helper.visitEnd();
		Path app = fabric("ctor-app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}",
				Map.of("app/Main.class", main.toByteArray(), "app/Helper.class", helper.toByteArray()));
		Path neo = neo("ctor-dep-neo.jar", "dep", "1", Map.of("dep/Api.class", api("dep/Api", false)));
		Path fab = fabric("ctor-dep-fab.jar", "dep", "2", "", Map.of("dep/Api.class", api("dep/Api", true)));
		var claims = claims(app, neo, fab);
		var rules = CandidateContractScanner.scan(claims, EnvType.CLIENT);
		var result = JointCandidateSelector.solve(claims, rules, List.of(Ecosystem.NEOFORGE, Ecosystem.FABRIC), Map.of(), 1000);
		assertEquals(JointCandidateSelector.Status.SOLVED, result.status(), rules.toString());
		assertFalse(result.selected().contains(neo.toAbsolutePath().normalize()), "neo build missing dep/Api#needed must be suppressed");
		assertTrue(result.selected().contains(fab.toAbsolutePath().normalize()));
		assertTrue(rules.stream().anyMatch(r -> r.hard() && r.id().contains("dep/Api#needed()V")), rules.toString());
		assertTrue(rules.stream().noneMatch(r -> r.id().startsWith("entry-closure:")), rules.toString());

		// Shape 2: INVOKESPECIAL super.setup()V calling a protected non-final method in an in-jar superclass in another package.
		reset();
		ClassWriter base = new ClassWriter(0);
		base.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/base/Base", null, "java/lang/Object", null);
		MethodVisitor setup = base.visitMethod(Opcodes.ACC_PROTECTED, "setup", "()V", null, null); setup.visitCode();
		setup.visitMethodInsn(Opcodes.INVOKESTATIC, "dep/Api", "needed", "()V", false);
		setup.visitInsn(Opcodes.RETURN); setup.visitMaxs(0, 1); setup.visitEnd(); base.visitEnd();
		ClassWriter sub = new ClassWriter(0);
		sub.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/sub/Main", null, "app/base/Base", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor onInit = sub.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); onInit.visitCode();
		onInit.visitVarInsn(Opcodes.ALOAD, 0); onInit.visitMethodInsn(Opcodes.INVOKESPECIAL, "app/base/Base", "setup", "()V", false);
		onInit.visitInsn(Opcodes.RETURN); onInit.visitMaxs(1, 1); onInit.visitEnd(); sub.visitEnd();
		Path superApp = fabric("super-app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.sub.Main\"]}",
				Map.of("app/base/Base.class", base.toByteArray(), "app/sub/Main.class", sub.toByteArray()));
		var superClaims = claims(superApp, neo, fab);
		var superRules = CandidateContractScanner.scan(superClaims, EnvType.CLIENT);
		var superResult = JointCandidateSelector.solve(superClaims, superRules, List.of(Ecosystem.NEOFORGE, Ecosystem.FABRIC), Map.of(), 1000);
		assertEquals(JointCandidateSelector.Status.SOLVED, superResult.status(), superRules.toString());
		assertTrue(superResult.selected().contains(fab.toAbsolutePath().normalize()));
		assertTrue(superRules.stream().noneMatch(r -> r.id().startsWith("entry-closure:")), superRules.toString());
	}

	@Test void aProtectedSuperclassConstructorInADependencyIsAccessibleToItsSubclass() throws Exception {
		ClassWriter main = new ClassWriter(0);
		main.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Main", null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor onInit = main.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); onInit.visitCode();
		onInit.visitTypeInsn(Opcodes.NEW, "app/Sub"); onInit.visitInsn(Opcodes.DUP);
		onInit.visitMethodInsn(Opcodes.INVOKESPECIAL, "app/Sub", "<init>", "()V", false); onInit.visitInsn(Opcodes.POP);
		onInit.visitInsn(Opcodes.RETURN); onInit.visitMaxs(2, 1); onInit.visitEnd(); main.visitEnd();
		ClassWriter sub = new ClassWriter(0);
		sub.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Sub", null, "dep/Base", null);
		MethodVisitor subCtor = sub.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null); subCtor.visitCode();
		subCtor.visitVarInsn(Opcodes.ALOAD, 0); subCtor.visitMethodInsn(Opcodes.INVOKESPECIAL, "dep/Base", "<init>", "()V", false);
		subCtor.visitInsn(Opcodes.RETURN); subCtor.visitMaxs(1, 1); subCtor.visitEnd(); sub.visitEnd();
		ClassWriter neoBase = new ClassWriter(0);
		neoBase.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "dep/Base", null, "java/lang/Object", null);
		MethodVisitor neoCtor = neoBase.visitMethod(Opcodes.ACC_PROTECTED, "<init>", "(I)V", null, null); neoCtor.visitCode();
		neoCtor.visitVarInsn(Opcodes.ALOAD, 0); neoCtor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		neoCtor.visitInsn(Opcodes.RETURN); neoCtor.visitMaxs(1, 2); neoCtor.visitEnd(); neoBase.visitEnd();
		ClassWriter fabBase = new ClassWriter(0);
		fabBase.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "dep/Base", null, "java/lang/Object", null);
		MethodVisitor fabCtor = fabBase.visitMethod(Opcodes.ACC_PROTECTED, "<init>", "()V", null, null); fabCtor.visitCode();
		fabCtor.visitVarInsn(Opcodes.ALOAD, 0); fabCtor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		fabCtor.visitInsn(Opcodes.RETURN); fabCtor.visitMaxs(1, 1); fabCtor.visitEnd(); fabBase.visitEnd();

		Path app = fabric("prot-app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}",
				Map.of("app/Main.class", main.toByteArray(), "app/Sub.class", sub.toByteArray()));
		Path neo = neo("prot-dep-neo.jar", "dep", "1", Map.of("dep/Base.class", neoBase.toByteArray()));
		Path fab = fabric("prot-dep-fab.jar", "dep", "2", "", Map.of("dep/Base.class", fabBase.toByteArray()));
		var claims = claims(app, neo, fab);
		var rules = CandidateContractScanner.scan(claims, EnvType.CLIENT);
		var ctorRule = rules.stream().filter(r -> r.id().contains("dep/Base#<init>()V")).findFirst()
				.orElseThrow(() -> new AssertionError(rules.toString()));
		assertEquals(Set.of(fab.toAbsolutePath().normalize()), ctorRule.providers(), ctorRule.toString());
		assertTrue(ctorRule.uncertainProviders().isEmpty(), ctorRule.toString());
		var result = JointCandidateSelector.solve(claims, rules, List.of(Ecosystem.NEOFORGE, Ecosystem.FABRIC), Map.of(), 1000);
		assertEquals(JointCandidateSelector.Status.SOLVED, result.status(), rules.toString());
		assertTrue(result.selected().contains(fab.toAbsolutePath().normalize()));
	}

	@Test void anInheritedHelperIsResolvedTheWayTheJvmResolvesIt() throws Exception {
		// 1) inherited-static in same jar: app/Helpers extends app/Base, INVOKESTATIC app/Helpers.h0()V -> app/Base.h0()V -> dep/Api.needed()V
		ClassWriter main = new ClassWriter(0);
		main.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Main", null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor onInit = main.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); onInit.visitCode();
		onInit.visitMethodInsn(Opcodes.INVOKESTATIC, "app/Helpers", "h0", "()V", false);
		onInit.visitInsn(Opcodes.RETURN); onInit.visitMaxs(0, 1); onInit.visitEnd(); main.visitEnd();
		ClassWriter base = new ClassWriter(0);
		base.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Base", null, "java/lang/Object", null);
		MethodVisitor h0 = base.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "h0", "()V", null, null); h0.visitCode();
		h0.visitMethodInsn(Opcodes.INVOKESTATIC, "dep/Api", "needed", "()V", false);
		h0.visitInsn(Opcodes.RETURN); h0.visitMaxs(0, 0); h0.visitEnd(); base.visitEnd();
		ClassWriter helpers = new ClassWriter(0);
		helpers.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Helpers", null, "app/Base", null); helpers.visitEnd();
		Path app = fabric("inh-static-app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}",
				Map.of("app/Main.class", main.toByteArray(), "app/Base.class", base.toByteArray(), "app/Helpers.class", helpers.toByteArray()));
		Path neo = neo("inh-static-dep-neo.jar", "dep", "1", Map.of("dep/Api.class", api("dep/Api", false)));
		Path fab = fabric("inh-static-dep-fab.jar", "dep", "2", "", Map.of("dep/Api.class", api("dep/Api", true)));
		var claims = claims(app, neo, fab);
		var rules = CandidateContractScanner.scan(claims, EnvType.CLIENT);
		assertTrue(rules.stream().noneMatch(r -> r.id().contains("resolution is not unique")), rules.toString());
		var decision = DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
		assertTrue(decision.suppressed(neo), "inherited static helper must constrain dep/Api#needed");
		assertTrue(CompatibilityFindings.all().isEmpty(), CompatibilityFindings.all().toString());

		// 2) inherited-from-dependency: app/Config extends dep/Base, INVOKESTATIC app/Config.reg()V -> dep/Base.reg()V
		reset();
		ClassWriter cfgMain = new ClassWriter(0);
		cfgMain.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Main", null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor cfgInit = cfgMain.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); cfgInit.visitCode();
		cfgInit.visitMethodInsn(Opcodes.INVOKESTATIC, "app/Config", "reg", "()V", false);
		cfgInit.visitInsn(Opcodes.RETURN); cfgInit.visitMaxs(0, 1); cfgInit.visitEnd(); cfgMain.visitEnd();
		ClassWriter cfg = new ClassWriter(0);
		cfg.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Config", null, "dep/Base", null); cfg.visitEnd();
		ClassWriter neoDepBase = new ClassWriter(0);
		neoDepBase.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "dep/Base", null, "java/lang/Object", null); neoDepBase.visitEnd();
		ClassWriter fabDepBase = new ClassWriter(0);
		fabDepBase.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "dep/Base", null, "java/lang/Object", null);
		MethodVisitor reg = fabDepBase.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "reg", "()V", null, null);
		reg.visitCode(); reg.visitInsn(Opcodes.RETURN); reg.visitMaxs(0, 0); reg.visitEnd(); fabDepBase.visitEnd();
		Path cfgApp = fabric("inh-dep-app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}",
				Map.of("app/Main.class", cfgMain.toByteArray(), "app/Config.class", cfg.toByteArray()));
		Path cfgNeo = neo("inh-dep-neo.jar", "dep", "1", Map.of("dep/Base.class", neoDepBase.toByteArray()));
		Path cfgFab = fabric("inh-dep-fab.jar", "dep", "2", "", Map.of("dep/Base.class", fabDepBase.toByteArray()));
		var cfgClaims = claims(cfgApp, cfgNeo, cfgFab);
		var cfgRules = CandidateContractScanner.scan(cfgClaims, EnvType.CLIENT);
		assertTrue(cfgRules.stream().noneMatch(r -> r.id().contains("resolution is not unique")), cfgRules.toString());
		assertTrue(DuplicateModArbiter.arbitrateJoint(cfgClaims, List.of(), EnvType.CLIENT).suppressed(cfgNeo),
				"inherited static call leaving jar to a dependency superclass must constrain that dependency");

		// 3) inherited non-final virtual (balm shape): resolved to superclass body (no "resolution is not unique"),
		//    still reports dispatch uncertainty because non-final, and walks the superclass method body.
		reset();
		ClassWriter vMain = new ClassWriter(0);
		vMain.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Main", null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor vInit = vMain.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); vInit.visitCode();
		vInit.visitInsn(Opcodes.ACONST_NULL);
		vInit.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "app/SubRuntime", "initializeRuntime", "()V", false);
		vInit.visitInsn(Opcodes.RETURN); vInit.visitMaxs(1, 1); vInit.visitEnd(); vMain.visitEnd();
		ClassWriter vBase = new ClassWriter(0);
		vBase.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/CommonRuntime", null, "java/lang/Object", null);
		MethodVisitor vRun = vBase.visitMethod(Opcodes.ACC_PUBLIC, "initializeRuntime", "()V", null, null); vRun.visitCode();
		vRun.visitMethodInsn(Opcodes.INVOKESTATIC, "dep/Api", "needed", "()V", false);
		vRun.visitInsn(Opcodes.RETURN); vRun.visitMaxs(0, 1); vRun.visitEnd(); vBase.visitEnd();
		ClassWriter vSub = new ClassWriter(0);
		vSub.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/SubRuntime", null, "app/CommonRuntime", null); vSub.visitEnd();
		Path vApp = fabric("inh-virt-app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}",
				Map.of("app/Main.class", vMain.toByteArray(), "app/CommonRuntime.class", vBase.toByteArray(), "app/SubRuntime.class", vSub.toByteArray()));
		var vClaims = claims(vApp, neo, fab);
		var vRules = CandidateContractScanner.scan(vClaims, EnvType.CLIENT);
		assertTrue(vRules.stream().noneMatch(r -> r.id().contains("resolution is not unique")), vRules.toString());
		assertTrue(vRules.stream().anyMatch(r -> r.id().contains("app/CommonRuntime#initializeRuntime()V:local helper dispatch may select another body")), vRules.toString());
		assertTrue(vRules.stream().anyMatch(r -> !r.hard() && r.id().contains("dep/Api#needed()V")), "superclass body must still be walked: " + vRules);

		// 4) inherited interface default method on a final receiver class is uniquely dispatched.
		reset();
		ClassWriter dMain = new ClassWriter(0);
		dMain.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Main", null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor dInit = dMain.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); dInit.visitCode();
		dInit.visitInsn(Opcodes.ACONST_NULL);
		dInit.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "app/Impl", "run", "()V", false);
		dInit.visitInsn(Opcodes.RETURN); dInit.visitMaxs(1, 1); dInit.visitEnd(); dMain.visitEnd();
		ClassWriter dIface = new ClassWriter(0);
		dIface.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, "app/Iface", null, "java/lang/Object", null);
		MethodVisitor dDef = dIface.visitMethod(Opcodes.ACC_PUBLIC, "run", "()V", null, null); dDef.visitCode();
		dDef.visitMethodInsn(Opcodes.INVOKESTATIC, "dep/Api", "needed", "()V", false);
		dDef.visitInsn(Opcodes.RETURN); dDef.visitMaxs(0, 1); dDef.visitEnd(); dIface.visitEnd();
		ClassWriter dImpl = new ClassWriter(0);
		dImpl.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "app/Impl", null, "java/lang/Object", new String[] {"app/Iface"}); dImpl.visitEnd();
		Path dApp = fabric("inh-def-app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}",
				Map.of("app/Main.class", dMain.toByteArray(), "app/Iface.class", dIface.toByteArray(), "app/Impl.class", dImpl.toByteArray()));
		var dClaims = claims(dApp, neo, fab);
		var dResult = helperSelection(dClaims);
		assertEquals(JointCandidateSelector.Status.SOLVED, dResult.status(), dResult.uncertain().toString());
		assertTrue(dResult.selected().contains(fab.toAbsolutePath().normalize()));

		// 5) ambiguous maximally-specific default methods across two in-jar superinterfaces must stay unproved.
		reset();
		ClassWriter ambMain = new ClassWriter(0);
		ambMain.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Main", null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor ambInit = ambMain.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); ambInit.visitCode();
		ambInit.visitInsn(Opcodes.ACONST_NULL);
		ambInit.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "app/Both", "run", "()V", false);
		ambInit.visitInsn(Opcodes.RETURN); ambInit.visitMaxs(1, 1); ambInit.visitEnd(); ambMain.visitEnd();
		ClassWriter i1 = new ClassWriter(0);
		i1.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, "app/I1", null, "java/lang/Object", null);
		MethodVisitor i1m = i1.visitMethod(Opcodes.ACC_PUBLIC, "run", "()V", null, null); i1m.visitCode(); i1m.visitInsn(Opcodes.RETURN); i1m.visitMaxs(0, 1); i1m.visitEnd(); i1.visitEnd();
		ClassWriter i2 = new ClassWriter(0);
		i2.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, "app/I2", null, "java/lang/Object", null);
		MethodVisitor i2m = i2.visitMethod(Opcodes.ACC_PUBLIC, "run", "()V", null, null); i2m.visitCode(); i2m.visitInsn(Opcodes.RETURN); i2m.visitMaxs(0, 1); i2m.visitEnd(); i2.visitEnd();
		ClassWriter both = new ClassWriter(0);
		both.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "app/Both", null, "java/lang/Object", new String[] {"app/I1", "app/I2"}); both.visitEnd();
		Path ambApp = fabric("inh-amb-app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}",
				Map.of("app/Main.class", ambMain.toByteArray(), "app/I1.class", i1.toByteArray(), "app/I2.class", i2.toByteArray(), "app/Both.class", both.toByteArray()));
		var ambResult = helperSelection(claims(ambApp, neo, fab));
		assertEquals(JointCandidateSelector.Status.UNPROVED, ambResult.status(), ambResult.uncertain().toString());
		assertTrue(ambResult.uncertain().stream().anyMatch(r -> r.detail().contains("ambiguous across superinterfaces")), ambResult.uncertain().toString());

		// 6) Object.toString() on an in-jar class implementing a dependency marker interface must not demand toString() on the dependency interface.
		reset();
		ClassWriter objMain = new ClassWriter(0);
		objMain.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Main", null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor objInit = objMain.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); objInit.visitCode();
		objInit.visitInsn(Opcodes.ACONST_NULL);
		objInit.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "app/Tagged", "toString", "()Ljava/lang/String;", false);
		objInit.visitInsn(Opcodes.POP); objInit.visitInsn(Opcodes.RETURN); objInit.visitMaxs(1, 1); objInit.visitEnd(); objMain.visitEnd();
		ClassWriter tagged = new ClassWriter(0);
		tagged.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "app/Tagged", null, "java/lang/Object", new String[] {"dep/Marker"}); tagged.visitEnd();
		ClassWriter marker = new ClassWriter(0);
		marker.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, "dep/Marker", null, "java/lang/Object", null); marker.visitEnd();
		Path objApp = fabric("inh-obj-app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}",
				Map.of("app/Main.class", objMain.toByteArray(), "app/Tagged.class", tagged.toByteArray()));
		Path objNeo = neo("inh-obj-neo.jar", "dep", "1", Map.of("dep/Marker.class", marker.toByteArray()));
		Path objFab = fabric("inh-obj-fab.jar", "dep", "2", "", Map.of("dep/Marker.class", marker.toByteArray()));
		var objResult = helperSelection(claims(objApp, objNeo, objFab));
		assertEquals(JointCandidateSelector.Status.SOLVED, objResult.status(), objResult.toString());
		assertTrue(objResult.unsatisfied().isEmpty(), objResult.unsatisfied().toString());
		assertTrue(objResult.uncertain().isEmpty(), objResult.uncertain().toString());
	}

	@Test void aMemberInheritedFromAnAncestorInAnotherCandidateResolvesWithoutUncertainty() throws Exception {
		// app calls INVOKEVIRTUAL mid/Host.isValid()Z; mid/Host extends base/ItemHost (in base.jar) which declares isValid()Z.
		ClassWriter main = new ClassWriter(0);
		main.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Main", null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor onInit = main.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); onInit.visitCode();
		onInit.visitInsn(Opcodes.ACONST_NULL);
		onInit.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "mid/Host", "isValid", "()Z", false);
		onInit.visitInsn(Opcodes.POP); onInit.visitInsn(Opcodes.RETURN); onInit.visitMaxs(1, 1); onInit.visitEnd(); main.visitEnd();
		ClassWriter host = new ClassWriter(0);
		host.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "mid/Host", null, "base/ItemHost", null); host.visitEnd();
		ClassWriter itemHostWith = new ClassWriter(0);
		itemHostWith.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "base/ItemHost", null, "java/lang/Object", null);
		MethodVisitor isValid = itemHostWith.visitMethod(Opcodes.ACC_PUBLIC, "isValid", "()Z", null, null); isValid.visitCode();
		isValid.visitInsn(Opcodes.ICONST_1); isValid.visitInsn(Opcodes.IRETURN); isValid.visitMaxs(1, 1); isValid.visitEnd(); itemHostWith.visitEnd();
		ClassWriter itemHostWithout = new ClassWriter(0);
		itemHostWithout.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "base/ItemHost", null, "java/lang/Object", null); itemHostWithout.visitEnd();

		Path app = fabric("xinv-app.jar", "app", "1", ",\"depends\":{\"mid\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}",
				Map.of("app/Main.class", main.toByteArray()));
		Path mid = fabric("xinv-mid.jar", "mid", "1", ",\"depends\":{\"base\":\"*\"}", Map.of("mid/Host.class", host.toByteArray()));
		Path baseWith = fabric("xinv-base-yes.jar", "base", "1", "", Map.of("base/ItemHost.class", itemHostWith.toByteArray()));
		Path otherNeo = neo("xinv-other-neo.jar", "other", "1", Map.of());
		Path otherFab = fabric("xinv-other-fab.jar", "other", "2", "", Map.of());
		var claimsWith = List.of(
				new DuplicateModArbiter.Claim(app, Ecosystem.FABRIC, List.of("app"), Map.of("app", "1")),
				new DuplicateModArbiter.Claim(mid, Ecosystem.FABRIC, List.of("mid"), Map.of("mid", "1")),
				new DuplicateModArbiter.Claim(baseWith, Ecosystem.FABRIC, List.of("base"), Map.of("base", "1")),
				new DuplicateModArbiter.Claim(otherNeo, Ecosystem.NEOFORGE, List.of("other"), Map.of("other", "1")),
				new DuplicateModArbiter.Claim(otherFab, Ecosystem.FABRIC, List.of("other"), Map.of("other", "2")));
		var rulesWith = CandidateContractScanner.scan(claimsWith, EnvType.CLIENT);
		var validRule = rulesWith.stream().filter(r -> r.id().contains("mid/Host#isValid()Z")).findFirst()
				.orElseThrow(() -> new AssertionError(rulesWith.toString()));
		assertEquals(Set.of(mid.toAbsolutePath().normalize()), validRule.providers(), validRule.toString());
		assertTrue(validRule.uncertainProviders().isEmpty(), validRule.toString());

		// Safety: when the ancestor in the other candidate lacks the member, it MUST stay UNKNOWN, never NO.
		Path baseWithout = fabric("xinv-base-no.jar", "base", "1", "", Map.of("base/ItemHost.class", itemHostWithout.toByteArray()));
		var claimsWithout = List.of(
				new DuplicateModArbiter.Claim(app, Ecosystem.FABRIC, List.of("app"), Map.of("app", "1")),
				new DuplicateModArbiter.Claim(mid, Ecosystem.FABRIC, List.of("mid"), Map.of("mid", "1")),
				new DuplicateModArbiter.Claim(baseWithout, Ecosystem.FABRIC, List.of("base"), Map.of("base", "1")),
				new DuplicateModArbiter.Claim(otherNeo, Ecosystem.NEOFORGE, List.of("other"), Map.of("other", "1")),
				new DuplicateModArbiter.Claim(otherFab, Ecosystem.FABRIC, List.of("other"), Map.of("other", "2")));
		var rulesWithout = CandidateContractScanner.scan(claimsWithout, EnvType.CLIENT);
		var unknownRule = rulesWithout.stream().filter(r -> r.id().contains("mid/Host#isValid()Z")).findFirst()
				.orElseThrow(() -> new AssertionError(rulesWithout.toString()));
		assertTrue(unknownRule.providers().isEmpty(), unknownRule.toString());
		assertEquals(Set.of(mid.toAbsolutePath().normalize()), unknownRule.uncertainProviders(),
				"cross-inventory lookup must never invent Match.NO: " + unknownRule);
	}

	@Test void eachEntrypointGetsItsOwnHelperNodeBudget() throws Exception {
		// 300 entrypoints each calling 2 helpers (900 total visits > 256); the last calls dep/Api.needed().
		int entries = CandidateContractScanner.HELPER_NODE_LIMIT + 44;
		ClassWriter w = new ClassWriter(0);
		w.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Entries", null, "java/lang/Object", null);
		List<String> mainList = new ArrayList<>();
		for (int i = 0; i < entries; i++) {
			mainList.add("\"app.Entries::e" + i + "\"");
			MethodVisitor e = w.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "e" + i, "()V", null, null); e.visitCode();
			e.visitMethodInsn(Opcodes.INVOKESTATIC, "app/Entries", "a" + i, "()V", false);
			e.visitMethodInsn(Opcodes.INVOKESTATIC, "app/Entries", "b" + i, "()V", false);
			e.visitInsn(Opcodes.RETURN); e.visitMaxs(0, 0); e.visitEnd();
			MethodVisitor a = w.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "a" + i, "()V", null, null);
			a.visitCode(); a.visitInsn(Opcodes.RETURN); a.visitMaxs(0, 0); a.visitEnd();
			MethodVisitor b = w.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "b" + i, "()V", null, null);
			b.visitCode();
			if (i == entries - 1) b.visitMethodInsn(Opcodes.INVOKESTATIC, "dep/Api", "needed", "()V", false);
			b.visitInsn(Opcodes.RETURN); b.visitMaxs(0, 0); b.visitEnd();
		}
		w.visitEnd();
		Path app = fabric("many-entries-app.jar", "app", "1",
				",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[" + String.join(",", mainList) + "]}",
				Map.of("app/Entries.class", w.toByteArray()));
		Path neo = neo("many-entries-dep-neo.jar", "dep", "1", Map.of("dep/Api.class", api("dep/Api", false)));
		Path fab = fabric("many-entries-dep-fab.jar", "dep", "2", "", Map.of("dep/Api.class", api("dep/Api", true)));
		var claims = claims(app, neo, fab);
		var rules = CandidateContractScanner.scan(claims, EnvType.CLIENT);
		assertTrue(rules.stream().noneMatch(r -> r.detail().contains("closure limit (depth=0")), rules.toString());
		var result = JointCandidateSelector.solve(claims, rules, List.of(Ecosystem.NEOFORGE, Ecosystem.FABRIC), Map.of(), 1000);
		assertEquals(JointCandidateSelector.Status.SOLVED, result.status(), result.uncertain().toString());
		assertTrue(result.selected().contains(fab.toAbsolutePath().normalize()));
	}

	@Test void anUncontestedModsPolymorphicClosureDoesNotPolluteArbitration() throws Exception {
		// Unrelated id 'other' is contested; 'app' does not depend on 'other' and has a polymorphic local helper.
		ClassWriter w = new ClassWriter(0);
		w.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Main", null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor onInit = w.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); onInit.visitCode();
		onInit.visitVarInsn(Opcodes.ALOAD, 0); onInit.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "app/Main", "poly", "()V", false);
		onInit.visitInsn(Opcodes.RETURN); onInit.visitMaxs(1, 1); onInit.visitEnd();
		MethodVisitor poly = w.visitMethod(Opcodes.ACC_PUBLIC, "poly", "()V", null, null);
		poly.visitCode(); poly.visitInsn(Opcodes.RETURN); poly.visitMaxs(0, 1); poly.visitEnd();
		w.visitEnd();
		Path app = fabric("unrel-app.jar", "app", "1", ",\"entrypoints\":{\"main\":[\"app.Main\"]}", Map.of("app/Main.class", w.toByteArray()));
		Path otherNeo = neo("unrel-other-neo.jar", "other", "1", Map.of());
		Path otherFab = fabric("unrel-other-fab.jar", "other", "2", "", Map.of());
		var claims = List.of(
				new DuplicateModArbiter.Claim(app, Ecosystem.FABRIC, List.of("app"), Map.of("app", "1")),
				new DuplicateModArbiter.Claim(otherNeo, Ecosystem.NEOFORGE, List.of("other"), Map.of("other", "1")),
				new DuplicateModArbiter.Claim(otherFab, Ecosystem.FABRIC, List.of("other"), Map.of("other", "2")));
		var rules = CandidateContractScanner.scan(claims, EnvType.CLIENT);
		assertTrue(rules.stream().noneMatch(r -> r.id().startsWith("entry-closure:")), rules.toString());
		var result = JointCandidateSelector.solve(claims, rules, List.of(Ecosystem.NEOFORGE, Ecosystem.FABRIC), Map.of(), 1000);
		assertEquals(JointCandidateSelector.Status.SOLVED, result.status(), result.uncertain().toString());
		DuplicateModArbiter.arbitrateJoint(claims, List.of(), EnvType.CLIENT);
		assertTrue(CompatibilityFindings.all().isEmpty(), CompatibilityFindings.all().toString());
	}

	@Test void aBundledEntrypointClassIsFoundInPhysicalScan() throws Exception {
		ClassWriter boot = new ClassWriter(0);
		boot.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "bundled/Boot", null, "java/lang/Object", null);
		MethodVisitor init = boot.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "init", "()V", null, null); init.visitCode();
		init.visitMethodInsn(Opcodes.INVOKESTATIC, "dep/Api", "needed", "()V", false);
		init.visitInsn(Opcodes.RETURN); init.visitMaxs(0, 0); init.visitEnd(); boot.visitEnd();
		Path app = fabric("bundled-app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"bundled.Boot::init\"]}", Map.of());
		Path lib = jar("bundled-lib.jar", Map.of("bundled/Boot.class", boot.toByteArray()));
		Path neo = neo("bundled-dep-neo.jar", "dep", "1", Map.of("dep/Api.class", api("dep/Api", false)));
		Path fab = fabric("bundled-dep-fab.jar", "dep", "2", "", Map.of("dep/Api.class", api("dep/Api", true)));
		var claims = List.of(
				new DuplicateModArbiter.Claim(app, Ecosystem.FABRIC, List.of("app"), Map.of("app", "1")),
				new DuplicateModArbiter.Claim(lib, null, List.of(), Map.of()),
				new DuplicateModArbiter.Claim(neo, Ecosystem.NEOFORGE, List.of("dep"), Map.of("dep", "1")),
				new DuplicateModArbiter.Claim(fab, Ecosystem.FABRIC, List.of("dep"), Map.of("dep", "2")));
		Map<Path, Set<String>> symbolOwners = new LinkedHashMap<>();
		symbolOwners.put(app.toAbsolutePath().normalize(), Set.of("app"));
		symbolOwners.put(lib.toAbsolutePath().normalize(), Set.of("app"));
		symbolOwners.put(neo.toAbsolutePath().normalize(), Set.of("dep"));
		symbolOwners.put(fab.toAbsolutePath().normalize(), Set.of("dep"));
		var rules = CandidateContractScanner.scanPhysical(claims, EnvType.CLIENT, symbolOwners);
		assertTrue(rules.stream().noneMatch(r -> r.id().startsWith("entry-closure:")), rules.toString());
		assertTrue(rules.stream().anyMatch(r -> r.hard() && r.id().contains("dep/Api#needed()V")), rules.toString());
	}

	@Test void localDefaultInterfaceMethodWithExternalSuperclassDoesNotDemandSuperclassDeclareIt() throws Exception {
		// Major #1a: app/Sub extends dep/Base (external) and implements app/LocalIface with default foo()V.
		ClassWriter main = new ClassWriter(0);
		main.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Main", null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor onInit = main.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); onInit.visitCode();
		onInit.visitInsn(Opcodes.ACONST_NULL);
		onInit.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "app/Sub", "foo", "()V", false);
		onInit.visitInsn(Opcodes.RETURN); onInit.visitMaxs(1, 1); onInit.visitEnd(); main.visitEnd();

		ClassWriter localIface = new ClassWriter(0);
		localIface.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, "app/LocalIface", null, "java/lang/Object", null);
		MethodVisitor defFoo = localIface.visitMethod(Opcodes.ACC_PUBLIC, "foo", "()V", null, null);
		defFoo.visitCode(); defFoo.visitInsn(Opcodes.RETURN); defFoo.visitMaxs(0, 1); defFoo.visitEnd(); localIface.visitEnd();

		ClassWriter sub = new ClassWriter(0);
		sub.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Sub", null, "dep/Base", new String[] {"app/LocalIface"});
		sub.visitEnd();

		ClassWriter base = new ClassWriter(0);
		base.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "dep/Base", null, "java/lang/Object", null);
		base.visitEnd();

		Path app = fabric("extsup-def-app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}",
				Map.of("app/Main.class", main.toByteArray(), "app/LocalIface.class", localIface.toByteArray(), "app/Sub.class", sub.toByteArray()));
		Path neo = neo("extsup-def-neo.jar", "dep", "1", Map.of("dep/Base.class", base.toByteArray()));
		Path fab = fabric("extsup-def-fab.jar", "dep", "2", "", Map.of("dep/Base.class", base.toByteArray()));
		var claims = claims(app, neo, fab);
		var rules = CandidateContractScanner.scan(claims, EnvType.CLIENT);
		assertTrue(rules.stream().noneMatch(r -> r.id().contains("dep/Base#foo()V")),
				"must not demand external superclass declare local default interface method: " + rules);
		var result = JointCandidateSelector.solve(claims, rules, List.of(Ecosystem.NEOFORGE, Ecosystem.FABRIC), Map.of(), 1000);
		assertNotEquals(JointCandidateSelector.Status.UNSATISFIABLE, result.status(), result.unsatisfied().toString());
		assertTrue(result.unsatisfied().isEmpty(), result.unsatisfied().toString());
	}

	@Test void objectMethodOnClassWithExternalSuperclassAndOnExternalClassIsAlwaysSatisfied() throws Exception {
		// Major #1b: INVOKEVIRTUAL app/Sub#toString() when app/Sub extends dep/Base, and direct INVOKEVIRTUAL dep/Base#toString().
		ClassWriter base = new ClassWriter(0);
		base.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "dep/Base", null, "java/lang/Object", null);
		base.visitEnd();

		ClassWriter sub = new ClassWriter(0);
		sub.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Sub", null, "dep/Base", null);
		sub.visitEnd();

		ClassWriter main = new ClassWriter(0);
		main.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Main", null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor onInit = main.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); onInit.visitCode();
		onInit.visitInsn(Opcodes.ACONST_NULL);
		onInit.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "app/Sub", "toString", "()Ljava/lang/String;", false);
		onInit.visitInsn(Opcodes.POP);
		onInit.visitInsn(Opcodes.RETURN); onInit.visitMaxs(1, 1); onInit.visitEnd(); main.visitEnd();

		Path app = fabric("extsup-obj-app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}",
				Map.of("app/Main.class", main.toByteArray(), "app/Sub.class", sub.toByteArray()));
		Path neo = neo("extsup-obj-neo.jar", "dep", "1", Map.of("dep/Base.class", base.toByteArray()));
		Path fab = fabric("extsup-obj-fab.jar", "dep", "2", "", Map.of("dep/Base.class", base.toByteArray()));
		var claims = claims(app, neo, fab);
		var rules = CandidateContractScanner.scan(claims, EnvType.CLIENT);
		assertTrue(rules.stream().noneMatch(r -> r.id().contains("dep/Base#toString")), rules.toString());
		var result = JointCandidateSelector.solve(claims, rules, List.of(Ecosystem.NEOFORGE, Ecosystem.FABRIC), Map.of(), 1000);
		assertEquals(JointCandidateSelector.Status.SOLVED, result.status(), result.toString());
		assertTrue(result.unsatisfied().isEmpty(), result.unsatisfied().toString());
		assertTrue(result.uncertain().isEmpty(), result.uncertain().toString());

		// Direct call to java.lang.Object#toString() on external dep/Base must also resolve to Match.YES in Inventory.memberInHierarchy.
		reset();
		ClassWriter directMain = new ClassWriter(0);
		directMain.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Main", null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor directInit = directMain.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); directInit.visitCode();
		directInit.visitInsn(Opcodes.ACONST_NULL);
		directInit.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "dep/Base", "toString", "()Ljava/lang/String;", false);
		directInit.visitInsn(Opcodes.POP);
		directInit.visitInsn(Opcodes.RETURN); directInit.visitMaxs(1, 1); directInit.visitEnd(); directMain.visitEnd();
		Path directApp = fabric("extdir-obj-app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}",
				Map.of("app/Main.class", directMain.toByteArray()));
		var directClaims = claims(directApp, neo, fab);
		var directRules = CandidateContractScanner.scan(directClaims, EnvType.CLIENT);
		var directRule = directRules.stream().filter(r -> r.id().contains("dep/Base#toString()Ljava/lang/String;")).findFirst()
				.orElseThrow(() -> new AssertionError(directRules.toString()));
		assertEquals(Set.of(neo.toAbsolutePath().normalize(), fab.toAbsolutePath().normalize()), directRule.providers(), directRule.toString());
		var directResult = JointCandidateSelector.solve(directClaims, directRules, List.of(Ecosystem.NEOFORGE, Ecosystem.FABRIC), Map.of(), 1000);
		assertEquals(JointCandidateSelector.Status.SOLVED, directResult.status(), directResult.toString());
		assertTrue(directResult.unsatisfied().isEmpty(), directResult.unsatisfied().toString());
	}

	@Test void localAbstractSuperinterfaceWithExternalMarkerInterfaceDoesNotDemandMarkerDeclareIt() throws Exception {
		// Major #2: app/SubIface extends app/LocalIface (abstract foo()V) and dep/Marker (no foo()V).
		ClassWriter main = new ClassWriter(0);
		main.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Main", null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor onInit = main.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); onInit.visitCode();
		onInit.visitInsn(Opcodes.ACONST_NULL);
		onInit.visitMethodInsn(Opcodes.INVOKEINTERFACE, "app/SubIface", "foo", "()V", true);
		onInit.visitInsn(Opcodes.RETURN); onInit.visitMaxs(1, 1); onInit.visitEnd(); main.visitEnd();

		ClassWriter localIface = new ClassWriter(0);
		localIface.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, "app/LocalIface", null, "java/lang/Object", null);
		localIface.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "foo", "()V", null, null).visitEnd();
		localIface.visitEnd();

		ClassWriter subIface = new ClassWriter(0);
		subIface.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, "app/SubIface", null, "java/lang/Object",
				new String[] {"app/LocalIface", "dep/Marker"});
		subIface.visitEnd();

		ClassWriter marker = new ClassWriter(0);
		marker.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, "dep/Marker", null, "java/lang/Object", null);
		marker.visitEnd();

		Path app = fabric("iface-marker-app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}",
				Map.of("app/Main.class", main.toByteArray(), "app/LocalIface.class", localIface.toByteArray(), "app/SubIface.class", subIface.toByteArray()));
		Path neo = neo("iface-marker-neo.jar", "dep", "1", Map.of("dep/Marker.class", marker.toByteArray()));
		Path fab = fabric("iface-marker-fab.jar", "dep", "2", "", Map.of("dep/Marker.class", marker.toByteArray()));
		var claims = claims(app, neo, fab);
		var rules = CandidateContractScanner.scan(claims, EnvType.CLIENT);
		assertTrue(rules.stream().noneMatch(r -> r.id().contains("dep/Marker#foo()V")),
				"must not blame external marker superinterface when a local superinterface declares the method: " + rules);
		var result = JointCandidateSelector.solve(claims, rules, List.of(Ecosystem.NEOFORGE, Ecosystem.FABRIC), Map.of(), 1000);
		assertNotEquals(JointCandidateSelector.Status.UNSATISFIABLE, result.status(), result.unsatisfied().toString());
		assertTrue(result.unsatisfied().isEmpty(), result.unsatisfied().toString());
	}

	@Test void inheritedProtectedVirtualMethodViaLocalSubclassPreservesSymbolicOwner() throws Exception {
		// Major #3: app/Sub extends dep/Base and calls INVOKEVIRTUAL app/Sub#helper()V where dep/Base declares protected void helper().
		ClassWriter sub = new ClassWriter(0);
		sub.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Sub", null, "dep/Base", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor onInit = sub.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); onInit.visitCode();
		onInit.visitVarInsn(Opcodes.ALOAD, 0);
		onInit.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "app/Sub", "helper", "()V", false);
		onInit.visitInsn(Opcodes.RETURN); onInit.visitMaxs(1, 1); onInit.visitEnd(); sub.visitEnd();

		ClassWriter baseWith = new ClassWriter(0);
		baseWith.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "dep/Base", null, "java/lang/Object", null);
		MethodVisitor helper = baseWith.visitMethod(Opcodes.ACC_PROTECTED, "helper", "()V", null, null);
		helper.visitCode(); helper.visitInsn(Opcodes.RETURN); helper.visitMaxs(0, 1); helper.visitEnd(); baseWith.visitEnd();

		ClassWriter baseWithout = new ClassWriter(0);
		baseWithout.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "dep/Base", null, "java/lang/Object", null);
		baseWithout.visitEnd();

		Path app = fabric("prot-virt-app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.Sub\"]}",
				Map.of("app/Sub.class", sub.toByteArray()));
		Path neo = neo("prot-virt-neo.jar", "dep", "1", Map.of("dep/Base.class", baseWithout.toByteArray()));
		Path fab = fabric("prot-virt-fab.jar", "dep", "2", "", Map.of("dep/Base.class", baseWith.toByteArray()));
		var claims = claims(app, neo, fab);
		var rules = CandidateContractScanner.scan(claims, EnvType.CLIENT);
		var helperRule = rules.stream().filter(r -> r.id().contains("dep/Base#helper()V")).findFirst()
				.orElseThrow(() -> new AssertionError(rules.toString()));
		assertEquals(Set.of(fab.toAbsolutePath().normalize()), helperRule.providers(), helperRule.toString());
		assertTrue(helperRule.uncertainProviders().isEmpty(), helperRule.toString());
		var result = JointCandidateSelector.solve(claims, rules, List.of(Ecosystem.NEOFORGE, Ecosystem.FABRIC), Map.of(), 1000);
		assertEquals(JointCandidateSelector.Status.SOLVED, result.status(), result.toString());
		assertTrue(result.selected().contains(fab.toAbsolutePath().normalize()));
		assertFalse(result.selected().contains(neo.toAbsolutePath().normalize()));
	}

	@Test
	@net.forbric.kernel.ExpectCaught("could not read class base/ItemHost")
	void twoFabricCandidatesWithCorruptAncestorBytesReturnUnknownWithoutStackOverflow() throws Exception {
		// Major #4: two Fabric candidates both shipping unreadable bytes for an ancestor must return UNKNOWN, never StackOverflowError.
		ClassWriter main = new ClassWriter(0);
		main.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Main", null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor onInit = main.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); onInit.visitCode();
		onInit.visitInsn(Opcodes.ACONST_NULL);
		onInit.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "mid/Host", "isValid", "()Z", false);
		onInit.visitInsn(Opcodes.POP); onInit.visitInsn(Opcodes.RETURN); onInit.visitMaxs(1, 1); onInit.visitEnd(); main.visitEnd();

		ClassWriter host = new ClassWriter(0);
		host.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "mid/Host", null, "base/ItemHost", null); host.visitEnd();

		byte[] corrupt = new byte[] {0x00, 0x01, 0x02, 0x03};
		Path app = fabric("corrupt-anc-app.jar", "app", "1", ",\"depends\":{\"mid\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}",
				Map.of("app/Main.class", main.toByteArray()));
		Path mid = fabric("corrupt-anc-mid.jar", "mid", "1", ",\"depends\":{\"base\":\"*\"}",
				Map.of("mid/Host.class", host.toByteArray()));
		// Case 1: both Fabric candidates have unreadable zip payloads for base/ItemHost.class (IOException in read() -> node() == null).
		byte[] dummyPayload = "unreadable-deflate-payload-for-base-item-host-0123456789abcdef".getBytes(StandardCharsets.UTF_8);
		Path baseZipA = corruptZipEntry(fabric("corrupt-zip-base-a.jar", "base", "1", "", Map.of("base/ItemHost.class", dummyPayload)), "base/ItemHost.class");
		Path baseZipB = corruptZipEntry(fabric("corrupt-zip-base-b.jar", "base", "2", "", Map.of("base/ItemHost.class", dummyPayload)), "base/ItemHost.class");
		var zipClaims = List.of(
				new DuplicateModArbiter.Claim(app, Ecosystem.FABRIC, List.of("app"), Map.of("app", "1")),
				new DuplicateModArbiter.Claim(mid, Ecosystem.FABRIC, List.of("mid"), Map.of("mid", "1")),
				new DuplicateModArbiter.Claim(baseZipA, Ecosystem.FABRIC, List.of("base"), Map.of("base", "1")),
				new DuplicateModArbiter.Claim(baseZipB, Ecosystem.FABRIC, List.of("base"), Map.of("base", "2")));
		var zipRules = assertDoesNotThrow(() -> CandidateContractScanner.scan(zipClaims, EnvType.CLIENT));
		var zipRule = zipRules.stream().filter(r -> r.id().contains("mid/Host#isValid()Z")).findFirst()
				.orElseThrow(() -> new AssertionError(zipRules.toString()));
		assertTrue(zipRule.providers().isEmpty(), zipRule.toString());
		assertEquals(Set.of(mid.toAbsolutePath().normalize()), zipRule.uncertainProviders(), zipRule.toString());

		// Case 2: both Fabric candidates have corrupt classfile bytes (ClassReader throws RuntimeException -> node() must return null, not empty ClassNode).
		reset();
		Path baseFabA = fabric("corrupt-anc-base-a.jar", "base", "1", "", Map.of("base/ItemHost.class", corrupt));
		Path baseFabB = fabric("corrupt-anc-base-b.jar", "base", "2", "", Map.of("base/ItemHost.class", corrupt));
		var claims = List.of(
				new DuplicateModArbiter.Claim(app, Ecosystem.FABRIC, List.of("app"), Map.of("app", "1")),
				new DuplicateModArbiter.Claim(mid, Ecosystem.FABRIC, List.of("mid"), Map.of("mid", "1")),
				new DuplicateModArbiter.Claim(baseFabA, Ecosystem.FABRIC, List.of("base"), Map.of("base", "1")),
				new DuplicateModArbiter.Claim(baseFabB, Ecosystem.FABRIC, List.of("base"), Map.of("base", "2")));
		var rules = assertDoesNotThrow(() -> CandidateContractScanner.scan(claims, EnvType.CLIENT));
		var validRule = rules.stream().filter(r -> r.id().contains("mid/Host#isValid()Z")).findFirst()
				.orElseThrow(() -> new AssertionError(rules.toString()));
		assertTrue(validRule.providers().isEmpty(), validRule.toString());
		assertEquals(Set.of(mid.toAbsolutePath().normalize()), validRule.uncertainProviders(), validRule.toString());

		// Case 3: Owned-but-unreadable ancestor class in a candidate jar must stay UNKNOWN and never borrow another jar's valid class.
		reset();
		ClassWriter itemHostGood = new ClassWriter(0);
		itemHostGood.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "base/ItemHost", null, "java/lang/Object", null);
		MethodVisitor isValid = itemHostGood.visitMethod(Opcodes.ACC_PUBLIC, "isValid", "()Z", null, null); isValid.visitCode();
		isValid.visitInsn(Opcodes.ICONST_1); isValid.visitInsn(Opcodes.IRETURN); isValid.visitMaxs(1, 1); isValid.visitEnd(); itemHostGood.visitEnd();
		Path midWithCorruptOwn = fabric("corrupt-own-mid.jar", "mid", "1", ",\"depends\":{\"base\":\"*\"}",
				Map.of("mid/Host.class", host.toByteArray(), "base/ItemHost.class", corrupt));
		Path baseGood = fabric("corrupt-own-base-good.jar", "base", "1", "",
				Map.of("base/ItemHost.class", itemHostGood.toByteArray()));
		var ownClaims = List.of(
				new DuplicateModArbiter.Claim(app, Ecosystem.FABRIC, List.of("app"), Map.of("app", "1")),
				new DuplicateModArbiter.Claim(midWithCorruptOwn, Ecosystem.FABRIC, List.of("mid"), Map.of("mid", "1")),
				new DuplicateModArbiter.Claim(baseGood, Ecosystem.FABRIC, List.of("base"), Map.of("base", "1")));
		var ownRules = CandidateContractScanner.scan(ownClaims, EnvType.CLIENT);
		var ownRule = ownRules.stream().filter(r -> r.id().contains("mid/Host#isValid()Z")).findFirst()
				.orElseThrow(() -> new AssertionError(ownRules.toString()));
		assertTrue(ownRule.providers().isEmpty(), ownRule.toString());
		assertEquals(Set.of(midWithCorruptOwn.toAbsolutePath().normalize()), ownRule.uncertainProviders(), ownRule.toString());
	}

	private static Path corruptZipEntry(Path jarPath, String entryName) throws Exception {
		byte[] bytes = Files.readAllBytes(jarPath);
		byte[] needle = entryName.getBytes(StandardCharsets.UTF_8);
		for (int i = 0; i <= bytes.length - needle.length - 8; i++) {
			boolean match = true;
			for (int j = 0; j < needle.length; j++) if (bytes[i + j] != needle[j]) { match = false; break; }
			// Local file header starts 30 bytes before the filename with PK\x03\x04.
			if (match && i >= 30 && bytes[i - 30] == 'P' && bytes[i - 29] == 'K' && bytes[i - 28] == 3 && bytes[i - 27] == 4) {
				int extraLen = (bytes[i - 2] & 0xFF) | ((bytes[i - 1] & 0xFF) << 8);
				int dataStart = i + needle.length + extraLen;
				for (int k = 0; k < 4 && dataStart + k < bytes.length; k++) bytes[dataStart + k] ^= (byte) 0xFF;
				Files.write(jarPath, bytes);
				return jarPath;
			}
		}
		throw new AssertionError("entry not found in jar: " + entryName);
	}

	@Test void nestHostOfRequiresAgreementAcrossContestedCandidatesRegardlessOfOrder() throws Exception {
		// Minor #1: nestHostOf must not depend on map iteration order when two candidates disagree on a class's nest host.
		ClassWriter bootNested = new ClassWriter(0);
		bootNested.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "lib/Boot", null, "java/lang/Object", null);
		bootNested.visitNestHost("dep/Outer");
		MethodVisitor initA = bootNested.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "init", "()V", null, null); initA.visitCode();
		initA.visitMethodInsn(Opcodes.INVOKESTATIC, "dep/Outer", "secret", "()V", false);
		initA.visitInsn(Opcodes.RETURN); initA.visitMaxs(0, 0); initA.visitEnd(); bootNested.visitEnd();

		ClassWriter bootUnnested = new ClassWriter(0);
		bootUnnested.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "lib/Boot", null, "java/lang/Object", null);
		MethodVisitor initB = bootUnnested.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "init", "()V", null, null); initB.visitCode();
		initB.visitMethodInsn(Opcodes.INVOKESTATIC, "dep/Outer", "secret", "()V", false);
		initB.visitInsn(Opcodes.RETURN); initB.visitMaxs(0, 0); initB.visitEnd(); bootUnnested.visitEnd();

		ClassWriter outer = new ClassWriter(0);
		outer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "dep/Outer", null, "java/lang/Object", null);
		outer.visitNestMember("lib/Boot");
		MethodVisitor secret = outer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "secret", "()V", null, null);
		secret.visitCode(); secret.visitInsn(Opcodes.RETURN); secret.visitMaxs(0, 0); secret.visitEnd(); outer.visitEnd();

		Path app = fabric("nest-app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"lib.Boot::init\"]}", Map.of());
		Path lib = jar("nest-lib.jar", Map.of("lib/Boot.class", bootNested.toByteArray()));
		Path otherDisagree = fabric("nest-other-disagree.jar", "other", "1", "", Map.of("lib/Boot.class", bootUnnested.toByteArray()));
		Path dep = fabric("nest-dep.jar", "dep", "1", "", Map.of("dep/Outer.class", outer.toByteArray()));

		var appClaim = new DuplicateModArbiter.Claim(app, Ecosystem.FABRIC, List.of("app"), Map.of("app", "1"));
		var libClaim = new DuplicateModArbiter.Claim(lib, null, List.of(), Map.of());
		var otherClaim = new DuplicateModArbiter.Claim(otherDisagree, Ecosystem.FABRIC, List.of("other"), Map.of("other", "1"));
		var depClaim = new DuplicateModArbiter.Claim(dep, Ecosystem.FABRIC, List.of("dep"), Map.of("dep", "1"));

		Map<Path, Set<String>> owners = new LinkedHashMap<>();
		owners.put(app.toAbsolutePath().normalize(), Set.of("app"));
		owners.put(lib.toAbsolutePath().normalize(), Set.of("app"));
		owners.put(otherDisagree.toAbsolutePath().normalize(), Set.of("other"));
		owners.put(dep.toAbsolutePath().normalize(), Set.of("dep"));

		// Order 1: lib before otherDisagree. Must NOT falsely report providers=[dep] due to map order break.
		var rulesLibFirst = CandidateContractScanner.scanPhysical(List.of(appClaim, libClaim, otherClaim, depClaim), EnvType.CLIENT, owners);
		var rule1 = rulesLibFirst.stream().filter(r -> r.id().contains("dep/Outer#secret()V")).findFirst()
				.orElseThrow(() -> new AssertionError(rulesLibFirst.toString()));
		assertTrue(rule1.providers().isEmpty(), "disagreeing nest hosts must not prove access: " + rule1);
		assertEquals(Set.of(dep.toAbsolutePath().normalize()), rule1.uncertainProviders(), rule1.toString());

		// Order 2: otherDisagree before lib. Must match Order 1 identically.
		reset();
		var rulesOtherFirst = CandidateContractScanner.scanPhysical(List.of(appClaim, otherClaim, libClaim, depClaim), EnvType.CLIENT, owners);
		var rule2 = rulesOtherFirst.stream().filter(r -> r.id().contains("dep/Outer#secret()V")).findFirst()
				.orElseThrow(() -> new AssertionError(rulesOtherFirst.toString()));
		assertTrue(rule2.providers().isEmpty(), rule2.toString());
		assertEquals(Set.of(dep.toAbsolutePath().normalize()), rule2.uncertainProviders(), rule2.toString());

		// Agreement case: when both jars agree on nestHost = dep/Outer, both orders prove access.
		reset();
		Path otherAgree = fabric("nest-other-agree.jar", "other", "1", "", Map.of("lib/Boot.class", bootNested.toByteArray()));
		var agreeClaim = new DuplicateModArbiter.Claim(otherAgree, Ecosystem.FABRIC, List.of("other"), Map.of("other", "1"));
		Map<Path, Set<String>> agreeOwners = new LinkedHashMap<>(owners);
		agreeOwners.remove(otherDisagree.toAbsolutePath().normalize());
		agreeOwners.put(otherAgree.toAbsolutePath().normalize(), Set.of("other"));
		var rulesAgree = CandidateContractScanner.scanPhysical(List.of(appClaim, agreeClaim, libClaim, depClaim), EnvType.CLIENT, agreeOwners);
		var ruleAgree = rulesAgree.stream().filter(r -> r.id().contains("dep/Outer#secret()V")).findFirst()
				.orElseThrow(() -> new AssertionError(rulesAgree.toString()));
		assertEquals(Set.of(dep.toAbsolutePath().normalize()), ruleAgree.providers(), ruleAgree.toString());
		assertTrue(ruleAgree.uncertainProviders().isEmpty(), ruleAgree.toString());
	}

	private static JointCandidateSelector.Result helperSelection(List<DuplicateModArbiter.Claim> claims) {
		return JointCandidateSelector.solve(claims, CandidateContractScanner.scan(claims, EnvType.CLIENT),
				List.of(Ecosystem.NEOFORGE, Ecosystem.FABRIC), Map.of(), 1000);
	}

	private List<DuplicateModArbiter.Claim> helperPack(String shape, int helperAccess, boolean finalClass, int count) throws Exception {
		ClassWriter writer = new ClassWriter(0);
		writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | (finalClass ? Opcodes.ACC_FINAL : 0), "app/Main", null,
				"java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor entry = writer.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); entry.visitCode();
		String helperOwner = shape.equals("other-class") ? "app/Helpers" : "app/Main";
		Label skip = new Label();
		if (shape.equals("entry-branch")) { entry.visitInsn(Opcodes.ICONST_0); entry.visitJumpInsn(Opcodes.IFEQ, skip); }
		for (int i = 0; i < (shape.equals("fanout") ? count : 1); i++) helperCall(entry, helperOwner, helperAccess, "h" + i);
		entry.visitLabel(skip); entry.visitInsn(Opcodes.RETURN); entry.visitMaxs(2, 1); entry.visitEnd();
		Map<String, byte[]> classes = new LinkedHashMap<>();
		if (shape.equals("other-class")) {
			writer.visitEnd(); classes.put("app/Main.class", writer.toByteArray()); writer = new ClassWriter(0);
			writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, helperOwner, null, "java/lang/Object", null);
		}
		if (shape.equals("jdk-guard")) writer.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "registered", "Z", null, null).visitEnd();
		for (int i = 0; i < count; i++) {
			MethodVisitor helper = writer.visitMethod(helperAccess, "h" + i, "()V", null, null); helper.visitCode();
			boolean last = i == count - 1;
			Label end = new Label(), begin = new Label(), caught = new Label();
			if (last && shape.startsWith("helper-catch")) helper.visitTryCatchBlock(begin, end, caught, "java/lang/Exception");
			helper.visitLabel(begin);
			if (last && shape.startsWith("helper-branch")) { helper.visitInsn(Opcodes.ICONST_0); helper.visitJumpInsn(Opcodes.IFEQ, end); }
			if (shape.equals("jdk-guard")) {
				// M19's NestLibRegistry shape: reject a duplicate registration; otherwise record it and log.
				Label register = new Label();
				helper.visitFieldInsn(Opcodes.GETSTATIC, helperOwner, "registered", "Z"); helper.visitJumpInsn(Opcodes.IFEQ, register);
				helper.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException"); helper.visitInsn(Opcodes.DUP);
				helper.visitLdcInsn("duplicate registration"); helper.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "(Ljava/lang/String;)V", false);
				helper.visitInsn(Opcodes.ATHROW); helper.visitLabel(register); helper.visitInsn(Opcodes.ICONST_1);
				helper.visitFieldInsn(Opcodes.PUTSTATIC, helperOwner, "registered", "Z");
				helper.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "out", "Ljava/io/PrintStream;"); helper.visitLdcInsn("registered");
				helper.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/PrintStream", "println", "(Ljava/lang/String;)V", false);
			}
			if (shape.equals("recursive")) helperCall(helper, helperOwner, helperAccess, "h0");
			if (shape.equals("early-return")) helper.visitInsn(Opcodes.RETURN);
			if (shape.equals("instruction-limit")) for (int j = 0; j < CandidateContractScanner.HELPER_INSTRUCTION_LIMIT; j++) helper.visitInsn(Opcodes.NOP);
			if (!last && !shape.equals("fanout")) helperCall(helper, helperOwner, helperAccess, "h" + (i + 1));
			if (last && !shape.equals("jdk-guard")) helper.visitMethodInsn(Opcodes.INVOKESTATIC, "dep/Api", "needed", "()V", false);
			helper.visitLabel(end); helper.visitInsn(Opcodes.RETURN);
			if (last && shape.startsWith("helper-catch")) { helper.visitLabel(caught); helper.visitInsn(Opcodes.POP); helper.visitInsn(Opcodes.RETURN); }
			helper.visitMaxs(3, (helperAccess & Opcodes.ACC_STATIC) == 0 ? 1 : 0); helper.visitEnd();
		}
		writer.visitEnd(); classes.put(helperOwner + ".class", writer.toByteArray());
		Path app = fabric("app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}", classes);
		Path neo = neo("dep-neo.jar", "dep", "1", Map.of("dep/Api.class", api("dep/Api", shape.endsWith("-satisfied"))));
		Path fab = fabric("dep-fab.jar", "dep", "2", "", Map.of("dep/Api.class", api("dep/Api", true)));
		return claims(app, neo, fab);
	}

	private static void helperCall(MethodVisitor method, String owner, int access, String name) {
		boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;
		if (!isStatic) method.visitVarInsn(Opcodes.ALOAD, 0);
		method.visitMethodInsn(isStatic ? Opcodes.INVOKESTATIC : (access & Opcodes.ACC_PRIVATE) != 0 ? Opcodes.INVOKESPECIAL : Opcodes.INVOKEVIRTUAL,
				owner, name, "()V", false);
	}

	private List<DuplicateModArbiter.Claim> abiPack(int opcode, boolean interfaceCall, boolean neoInterface,
			boolean neoStatic, boolean fabricInterface, boolean fabricStatic, boolean field, boolean neoPrivate) throws Exception {
		ClassWriter entry = new ClassWriter(0); entry.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Main", null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor method = entry.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); method.visitCode();
		boolean staticCall = opcode == Opcodes.INVOKESTATIC || opcode == Opcodes.GETSTATIC || opcode == Opcodes.PUTSTATIC;
		if (!staticCall) method.visitInsn(Opcodes.ACONST_NULL);
		if (opcode == Opcodes.PUTFIELD || opcode == Opcodes.PUTSTATIC) method.visitInsn(Opcodes.ICONST_0);
		if (field) method.visitFieldInsn(opcode, "dep/Api", "needed", "I");
		else method.visitMethodInsn(opcode, "dep/Api", "needed", "()V", interfaceCall);
		if (opcode == Opcodes.GETFIELD || opcode == Opcodes.GETSTATIC) method.visitInsn(Opcodes.POP);
		method.visitInsn(Opcodes.RETURN); method.visitMaxs(2, 1); method.visitEnd(); entry.visitEnd();
		Path app = fabric("app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}", Map.of("app/Main.class", entry.toByteArray()));
		Path neo = neo("dep-neo.jar", "dep", "1", Map.of("dep/Api.class", apiShape(neoInterface, neoStatic, field, neoPrivate)));
		Path fabric = fabric("dep-fab.jar", "dep", "2", "", Map.of("dep/Api.class", apiShape(fabricInterface, fabricStatic, field, false)));
		return claims(app, neo, fabric);
	}

	private static byte[] apiShape(boolean isInterface, boolean isStatic, boolean field, boolean isPrivate) {
		ClassWriter writer = new ClassWriter(0);
		writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | (isInterface ? Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT : 0), "dep/Api", null, "java/lang/Object", null);
		int access = (isPrivate ? Opcodes.ACC_PRIVATE : Opcodes.ACC_PUBLIC) | (isStatic ? Opcodes.ACC_STATIC : 0);
		if (field) writer.visitField(access, "needed", "I", null, null).visitEnd();
		else {
			boolean abstractMethod = isInterface && !isStatic;
			MethodVisitor method = writer.visitMethod(access | (abstractMethod ? Opcodes.ACC_ABSTRACT : 0), "needed", "()V", null, null);
			if (!abstractMethod) { method.visitCode(); method.visitInsn(Opcodes.RETURN); method.visitMaxs(0, isStatic ? 0 : 1); }
			method.visitEnd();
		}
		writer.visitEnd(); return writer.toByteArray();
	}

	/** A NeoForge app requiring dep, whose @EventBusSubscriber listens for {@code event} and calls dep/Api.needed(). */
	private List<DuplicateModArbiter.Claim> subscriberPack(String event, String dist) throws Exception {
		ClassWriter writer = new ClassWriter(0); writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Events", null, "java/lang/Object", null);
		AnnotationVisitor subscriber = writer.visitAnnotation("Lnet/neoforged/fml/common/EventBusSubscriber;", true);
		subscriber.visit("modid", "app");
		if (dist != null) { AnnotationVisitor dists = subscriber.visitArray("value"); dists.visitEnum(null, "Lnet/neoforged/api/distmarker/Dist;", dist); dists.visitEnd(); }
		subscriber.visitEnd();
		MethodVisitor listener = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "on", "(" + event + ")V", null, null);
		listener.visitAnnotation("Lnet/neoforged/bus/api/SubscribeEvent;", true).visitEnd();
		listener.visitCode(); listener.visitMethodInsn(Opcodes.INVOKESTATIC, "dep/Api", "needed", "()V", false);
		// A native helper the closure cannot follow.
		listener.visitMethodInsn(Opcodes.INVOKESTATIC, "app/Events", "opaque", "()V", false);
		listener.visitInsn(Opcodes.RETURN); listener.visitMaxs(0, 1); listener.visitEnd();
		writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE, "opaque", "()V", null, null).visitEnd();
		writer.visitEnd();
		String toml = "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"app\"\nversion=\"1\"\n"
				+ "[[dependencies.app]]\nmodId=\"dep\"\ntype=\"required\"\nversionRange=\"[0,)\"\nordering=\"NONE\"\nside=\"BOTH\"\n";
		Path app = jar("app-neo.jar", Map.of("META-INF/neoforge.mods.toml", toml.getBytes(StandardCharsets.UTF_8), "app/Events.class", writer.toByteArray()));
		Path neo = neo("dep-neo.jar", "dep", "1", Map.of("dep/Api.class", api("dep/Api", false)));
		Path fab = fabric("dep-fab.jar", "dep", "2", "", Map.of("dep/Api.class", api("dep/Api", true)));
		return List.of(new DuplicateModArbiter.Claim(app, Ecosystem.NEOFORGE, List.of("app"), Map.of("app", "1")),
				new DuplicateModArbiter.Claim(neo, Ecosystem.NEOFORGE, List.of("dep"), Map.of("dep", "1")),
				new DuplicateModArbiter.Claim(fab, Ecosystem.FABRIC, List.of("dep"), Map.of("dep", "2")));
	}

	private List<DuplicateModArbiter.Claim> memberPack(boolean required, String configExtra, byte[] mixin, byte[] neoShared, byte[] fabShared) throws Exception {
		String config = "{\"required\":" + required + ",\"package\":\"app.mixin\",\"mixins\":[\"Target\"]" + configExtra + "}";
		Path app = fabric("app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"mixins\":[\"app.mixins.json\"]",
				Map.of("app.mixins.json", config.getBytes(StandardCharsets.UTF_8), "app/mixin/Target.class", mixin));
		Path neo = neo("dep-neo.jar", "dep", "1", Map.of("dep/Shared.class", neoShared));
		Path fab = fabric("dep-fab.jar", "dep", "2", "", Map.of("dep/Shared.class", fabShared));
		return claims(app, neo, fab);
	}

	/** dep/Shared with members written as f:name:desc, sf: (static field), m:name(desc) or sm: (static method). */
	private static byte[] shared(String... members) {
		ClassWriter writer = new ClassWriter(0); writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "dep/Shared", null, "java/lang/Object", null);
		for (String member : members) {
			String[] parts = member.split(":", 2);
			boolean isStatic = parts[0].startsWith("s");
			int access = Opcodes.ACC_PRIVATE | (isStatic ? Opcodes.ACC_STATIC : 0);
			if (parts[0].endsWith("f")) {
				String[] field = parts[1].split(":");
				writer.visitField(access, field[0], field[1], null, null).visitEnd();
			} else {
				int paren = parts[1].indexOf('(');
				MethodVisitor method = writer.visitMethod(access, parts[1].substring(0, paren), parts[1].substring(paren), null, null);
				method.visitCode(); method.visitInsn(Opcodes.RETURN); method.visitMaxs(0, isStatic ? 0 : 1); method.visitEnd();
			}
		}
		writer.visitEnd(); return writer.toByteArray();
	}

	private static byte[] mixin(java.util.function.Consumer<ClassWriter> body) { return mixinOn("dep/Shared", body); }

	private static byte[] mixinOn(String target, java.util.function.Consumer<ClassWriter> body) {
		ClassWriter writer = new ClassWriter(0); writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "app/mixin/Target", null, "java/lang/Object", null);
		AnnotationVisitor annotation = writer.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		AnnotationVisitor targets = annotation.visitArray("value"); targets.visit(null, Type.getObjectType(target)); targets.visitEnd(); annotation.visitEnd();
		body.accept(writer); writer.visitEnd(); return writer.toByteArray();
	}

	private static java.util.function.Consumer<ClassWriter> shadowField(String name, String desc, boolean isStatic) {
		return writer -> {
			FieldVisitor field = writer.visitField(Opcodes.ACC_PRIVATE | (isStatic ? Opcodes.ACC_STATIC : 0), name, desc, null, null);
			field.visitAnnotation("Lorg/spongepowered/asm/mixin/Shadow;", false).visitEnd(); field.visitEnd();
		};
	}

	private static java.util.function.Consumer<ClassWriter> shadowMethod(String name, String desc, String prefix, List<String> aliases) {
		return writer -> {
			MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, name, desc, null, null);
			AnnotationVisitor shadow = method.visitAnnotation("Lorg/spongepowered/asm/mixin/Shadow;", false);
			if (prefix != null) shadow.visit("prefix", prefix);
			if (!aliases.isEmpty()) { AnnotationVisitor list = shadow.visitArray("aliases"); for (String alias : aliases) list.visit(null, alias); list.visitEnd(); }
			shadow.visitEnd(); method.visitEnd();
		};
	}

	/** An @Accessor or @Invoker method whose target name Mixin infers from the method name. */
	private static java.util.function.Consumer<ClassWriter> generated(String kind, String name, String desc) {
		return writer -> {
			boolean factory = name.startsWith("create");
			MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | (factory ? Opcodes.ACC_STATIC : Opcodes.ACC_ABSTRACT), name, desc, null, null);
			method.visitAnnotation(kind.equals("accessor") ? "Lorg/spongepowered/asm/mixin/gen/Accessor;" : "Lorg/spongepowered/asm/mixin/gen/Invoker;", false).visitEnd();
			if (factory) {
				method.visitCode(); method.visitTypeInsn(Opcodes.NEW, "java/lang/AssertionError"); method.visitInsn(Opcodes.DUP);
				method.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/AssertionError", "<init>", "()V", false); method.visitInsn(Opcodes.ATHROW);
				method.visitMaxs(2, 0);
			}
			method.visitEnd();
		};
	}

	private static java.util.function.Consumer<ClassWriter> inject(String selector, Integer require) {
		return writer -> {
			MethodVisitor method = writer.visitMethod(Opcodes.ACC_PRIVATE, "onTick", "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, null);
			AnnotationVisitor inject = method.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", false);
			AnnotationVisitor list = inject.visitArray("method"); list.visit(null, selector); list.visitEnd();
			if (require != null) inject.visit("require", require);
			inject.visitEnd(); method.visitCode(); method.visitInsn(Opcodes.RETURN); method.visitMaxs(0, 2); method.visitEnd();
		};
	}

	private static byte[] classWith(String name) {
		ClassWriter writer = new ClassWriter(0); writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
		writer.visitEnd(); return writer.toByteArray();
	}

	/** Adds one more Mixin to the app jar's config, targeting {@code target}. */
	private static void addMixin(Path appJar, String name, String target, java.util.function.Consumer<ClassWriter> body) throws Exception {
		Map<String, byte[]> resources = read(appJar);
		String config = new String(resources.get("app.mixins.json"), StandardCharsets.UTF_8).replace("\"mixins\":[\"Target\"]", "\"mixins\":[\"Target\",\"" + name + "\"]");
		resources.put("app.mixins.json", config.getBytes(StandardCharsets.UTF_8));
		ClassWriter writer = new ClassWriter(0); writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/mixin/" + name, null, "java/lang/Object", null);
		AnnotationVisitor annotation = writer.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		AnnotationVisitor targets = annotation.visitArray("value"); targets.visit(null, Type.getObjectType(target)); targets.visitEnd(); annotation.visitEnd();
		body.accept(writer); writer.visitEnd();
		resources.put("app/mixin/" + name + ".class", writer.toByteArray());
		write(appJar, resources);
	}

	private static void addClass(Path jar, String name, byte[] bytes) throws Exception {
		Map<String, byte[]> resources = read(jar); resources.put(name + ".class", bytes); write(jar, resources);
	}

	private static Map<String, byte[]> read(Path jar) throws Exception {
		Map<String, byte[]> resources = new LinkedHashMap<>();
		try (java.util.jar.JarFile zip = new java.util.jar.JarFile(jar.toFile())) {
			for (ZipEntry entry : zip.stream().toList()) resources.put(entry.getName(), zip.getInputStream(entry).readAllBytes());
		}
		return resources;
	}

	private static void write(Path jar, Map<String, byte[]> resources) throws Exception {
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			for (var entry : resources.entrySet()) { zip.putNextEntry(new ZipEntry(entry.getKey())); zip.write(entry.getValue()); zip.closeEntry(); }
		}
	}

	private static void addAugmentingMixin(Path appJar, boolean plugin, String environment) throws Exception {
		Map<String, byte[]> resources = new LinkedHashMap<>();
		try (java.util.jar.JarFile zip = new java.util.jar.JarFile(appJar.toFile())) {
			for (ZipEntry entry : zip.stream().toList()) resources.put(entry.getName(), zip.getInputStream(entry).readAllBytes());
		}
		String metadata = new String(resources.get("fabric.mod.json"), StandardCharsets.UTF_8);
		resources.put("fabric.mod.json", (metadata.substring(0, metadata.length() - 1) + ",\"mixins\":[\"augment.mixins.json\"]}").getBytes(StandardCharsets.UTF_8));
		resources.put("augment.mixins.json", ("{\"required\":false,\"package\":\"app.mixin\",\"mixins\":[\"Augment\"]"
				+ (plugin ? ",\"plugin\":\"app.ConditionalPlugin\"" : "") + "}").getBytes(StandardCharsets.UTF_8));
		ClassWriter writer = new ClassWriter(0); writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/mixin/Augment", null, "java/lang/Object", null);
		AnnotationVisitor annotation = writer.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		AnnotationVisitor values = annotation.visitArray("value"); values.visit(null, Type.getObjectType("dep/Api")); values.visitEnd(); annotation.visitEnd();
		if (environment != null) { AnnotationVisitor env = writer.visitAnnotation("Lnet/fabricmc/api/Environment;", false); env.visitEnum("value", "Lnet/fabricmc/api/EnvType;", environment); env.visitEnd(); }
		MethodVisitor supplied = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "needed", "()V", null, null);
		supplied.visitCode(); supplied.visitInsn(Opcodes.RETURN); supplied.visitMaxs(0, 0); supplied.visitEnd(); writer.visitEnd();
		resources.put("app/mixin/Augment.class", writer.toByteArray());
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(appJar))) {
			for (var entry : resources.entrySet()) { zip.putNextEntry(new ZipEntry(entry.getKey())); zip.write(entry.getValue()); zip.closeEntry(); }
		}
	}

	private List<DuplicateModArbiter.Claim> versionPack(String range, boolean optional) throws Exception {
		String section = optional ? "recommends" : "depends";
		Path app = fabric("app.jar", "app", "1", ",\"" + section + "\":{\"dep\":\"" + range + "\"}", Map.of());
		Path neo = neo("dep-neo.jar", "dep", "1", Map.of());
		Path fab = fabric("dep-fab.jar", "dep", "2", "", Map.of());
		return claims(app, neo, fab);
	}

	private List<DuplicateModArbiter.Claim> targetPack(boolean required, boolean plugin) throws Exception {
		return targetPack(required, plugin, null);
	}

	private List<DuplicateModArbiter.Claim> targetPack(boolean required, boolean plugin, String environment) throws Exception {
		String config = "{\"required\":" + required + ",\"package\":\"app.mixin\",\"mixins\":[\"Target\"]"
				+ (plugin ? ",\"plugin\":\"app.ConditionalPlugin\"" : "") + "}";
		ClassWriter mixin = new ClassWriter(0); mixin.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/mixin/Target", null, "java/lang/Object", null);
		AnnotationVisitor annotation = mixin.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		AnnotationVisitor targets = annotation.visitArray("value"); targets.visit(null, Type.getObjectType("dep/FabricOnly")); targets.visitEnd(); annotation.visitEnd();
		if (environment != null) {
			AnnotationVisitor env = mixin.visitAnnotation("Lnet/fabricmc/api/Environment;", false);
			env.visitEnum("value", "Lnet/fabricmc/api/EnvType;", environment); env.visitEnd();
		}
		mixin.visitEnd();
		Path app = fabric("app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"mixins\":[\"app.mixins.json\"]",
				Map.of("app.mixins.json", config.getBytes(StandardCharsets.UTF_8), "app/mixin/Target.class", mixin.toByteArray()));
		Path neo = neo("dep-neo.jar", "dep", "1", Map.of("dep/Shared.class", api("dep/Shared", false)));
		Path fab = fabric("dep-fab.jar", "dep", "2", "", Map.of("dep/FabricOnly.class", api("dep/FabricOnly", false)));
		return claims(app, neo, fab);
	}

	private List<DuplicateModArbiter.Claim> apiPack(boolean conditional) throws Exception {
		ClassWriter entry = new ClassWriter(0); entry.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "app/Main", null, "java/lang/Object", new String[] {"net/fabricmc/api/ModInitializer"});
		MethodVisitor method = entry.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize", "()V", null, null); method.visitCode();
		Label skip = new Label(); if (conditional) { method.visitInsn(Opcodes.ICONST_0); method.visitJumpInsn(Opcodes.IFEQ, skip); }
		method.visitMethodInsn(Opcodes.INVOKESTATIC, "dep/Api", "needed", "()V", false);
		if (conditional) method.visitLabel(skip); method.visitInsn(Opcodes.RETURN); method.visitMaxs(1, 1); method.visitEnd(); entry.visitEnd();
		Path app = fabric("app.jar", "app", "1", ",\"depends\":{\"dep\":\"*\"},\"entrypoints\":{\"main\":[\"app.Main\"]}", Map.of("app/Main.class", entry.toByteArray()));
		Path neo = neo("dep-neo.jar", "dep", "1", Map.of("dep/Api.class", api("dep/Api", false)));
		Path fab = fabric("dep-fab.jar", "dep", "2", "", Map.of("dep/Api.class", api("dep/Api", true)));
		return claims(app, neo, fab);
	}

	private static byte[] api(String name, boolean method) {
		ClassWriter writer = new ClassWriter(0); writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
		if (method) { MethodVisitor m = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "needed", "()V", null, null); m.visitCode(); m.visitInsn(Opcodes.RETURN); m.visitMaxs(0, 0); m.visitEnd(); }
		writer.visitEnd(); return writer.toByteArray();
	}

	private static List<DuplicateModArbiter.Claim> claims(Path app, Path neo, Path fab) {
		return List.of(new DuplicateModArbiter.Claim(app, Ecosystem.FABRIC, List.of("app"), Map.of("app", "1")),
				new DuplicateModArbiter.Claim(neo, Ecosystem.NEOFORGE, List.of("dep"), Map.of("dep", "1")),
				new DuplicateModArbiter.Claim(fab, Ecosystem.FABRIC, List.of("dep"), Map.of("dep", "2")));
	}
	private Path fabric(String file, String id, String version, String extra, Map<String, byte[]> resources) throws Exception {
		Map<String, byte[]> all = new LinkedHashMap<>(resources);
		all.put("fabric.mod.json", ("{\"schemaVersion\":1,\"id\":\"" + id + "\",\"version\":\"" + version + "\"" + extra + "}").getBytes(StandardCharsets.UTF_8));
		return jar(file, all);
	}
	private Path neo(String file, String id, String version, Map<String, byte[]> resources) throws Exception {
		Map<String, byte[]> all = new LinkedHashMap<>(resources);
		all.put("META-INF/neoforge.mods.toml", ("modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"" + id + "\"\nversion=\"" + version + "\"\n").getBytes(StandardCharsets.UTF_8));
		return jar(file, all);
	}
	private Path jar(String file, Map<String, byte[]> resources) throws Exception {
		Path path = dir.resolve(file);
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(path))) {
			for (var entry : resources.entrySet()) { zip.putNextEntry(new ZipEntry(entry.getKey())); zip.write(entry.getValue()); zip.closeEntry(); }
		}
		return path;
	}
}
