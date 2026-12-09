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

package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Pins which registered configs get relaxed. The distinction is invisible until exactly one injector fails to
 * patch, at which point it decides between a soft skip and a fatal {@code MixinApplyError} that aborts the launch.
 */
@org.junit.jupiter.api.extension.ExtendWith(VanillaLambdaReference.class)
class ForbricMixinServiceTest {
	private static final List<String> SAMPLE = List.of(
			"forge.mixins.json",
			"neoforge.mixins.json",
			"minecraft.mixins.json",
			"forbric-kernel.mixins.json",
			"bookshelf.common.mixins.json",
			"geckolib.mixins.json");

	@AfterEach
	void reset() {
		System.clearProperty("forbric.relaxGuestMixins");
		System.clearProperty("forbric.relaxMixinOverwrites");
		System.clearProperty("forbric.suppressMixins");
		System.clearProperty("forbric.keepMixins");
		System.clearProperty(net.forbric.kernel.transform.GuestInjectorPruner.PROPERTY);
		System.clearProperty(FabricRegistryInitializationMixinAdapter.PROPERTY);
		ForbricMixinService.setGuestConfigs(List.of());
	}

	/**
	 * No configuration is suppressed by name, with the pruner on or off. Leaving the reader-deserializer pair out
	 * whole while the pruner is off is decided from the mixin's source (PrunerOffWholeMixinRefusalTest), not from a
	 * config identity listed here.
	 */
    @Test void noConfigurationIdentityIsSuppressedWithoutItsSourceProtocol() {
        MergedBaseMixinCompat.reset();
        assertTrue(MergedBaseMixinCompat.SUPPRESSED_UNLESS_PRUNED.isEmpty());
        assertTrue(ForbricMixinService.suppressedMixinsFor("fabric-model-loading-api-v1.mixins.json").isEmpty());
        System.setProperty(net.forbric.kernel.transform.GuestInjectorPruner.PROPERTY,"off");
        assertTrue(ForbricMixinService.suppressedMixinsFor("fabric-model-loading-api-v1.mixins.json").isEmpty());
    }

	/**
	 * {@code -Dforbric.keepMixins} has to reach the SHIPPED suppression list, not just the adapter's derived one.
	 * It did not, and the failure mode is the expensive kind: re-testing a hand-pinned entry changed nothing while
	 * looking exactly like the mixin having been tried and re-suppressed. Both former pins
	 * ({@code SynchronizeRegistriesTaskMixin}, jade's {@code FogRendererMixin}) were diagnosed only once this
	 * worked.
	 */
	/**
	 * A hand-listed or property-listed suppression removes the mixin before Mixin reads the config, so it never
	 * runs — and it used to leave one log line and nothing in the report. It is a confirmed removal the kernel
	 * made on purpose: in the ledger, on the mod's row, and not a continue-or-quit question.
	 */
	@Test
	void aSuppressionByNameIsAConfirmedFindingThatAsksNothing(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
			throws Exception {
		System.setProperty(FabricRegistryInitializationMixinAdapter.PROPERTY, "off");
		String config = "fabric-registry-sync-v0.mixins.json";
		String pkg = "net.fabricmc.fabric.mixin.registry.sync";
		System.setProperty("forbric.suppressMixins",config+":BootstrapMixin,"+config+":PropertyListedMixin");
		java.nio.file.Path jar = dir.resolve("registry-sync.jar");
		try (var out = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(jar))) {
			out.putNextEntry(new java.util.jar.JarEntry(config));
			out.write(("{\"required\":true,\"package\":\"" + pkg + "\",\"mixins\":[\"BootstrapMixin\",\"StillRunsMixin\","
					+ "\"PropertyListedMixin\"]}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
			out.closeEntry();
		}
		System.setProperty("forbric.suppressMixins", config + ":BootstrapMixin," + config + ":PropertyListedMixin");
		net.forbric.api.CompatibilityFindings.reset();
		try (var loader = new net.forbric.kernel.classloading.ForbricClassLoader(new java.net.URL[] {jar.toUri().toURL()},
				getClass().getClassLoader())) {
			ForbricMixinService.bind(loader, net.fabricmc.api.EnvType.CLIENT);
			String rewritten;
			try (var in = new ForbricMixinService().getResourceAsStream(config)) {
				rewritten = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
			}
			assertFalse(rewritten.contains("BootstrapMixin") || rewritten.contains("PropertyListedMixin"), rewritten);

			var findings = net.forbric.api.CompatibilityFindings.all();
			var hand = findings.stream().filter(f -> f.id().equals(MixinCompatibility.id(config, pkg + ".BootstrapMixin")))
					.findFirst().orElseThrow(() -> new AssertionError("no finding for the hand-listed mixin: " + findings));
			assertTrue(hand.confidence() == net.forbric.api.CompatibilityFinding.Confidence.CONFIRMED && !hand.required(),
					hand.toString());
			assertTrue(hand.evidence().contains("source=-Dforbric.suppressMixins"), hand.evidence().toString());
			assertTrue(hand.evidence().contains("config required=true"), "the mod's own declaration is kept: " + hand.evidence());
			var property = findings.stream().filter(f -> f.id().equals(MixinCompatibility.id(config, pkg + ".PropertyListedMixin")))
					.findFirst().orElseThrow();
			assertTrue(property.evidence().contains("source=-Dforbric.suppressMixins"), property.evidence().toString());
			assertTrue(findings.stream().noneMatch(f -> f.id().contains("StillRunsMixin")), "a kept mixin is not reported");
			assertTrue(net.forbric.api.CompatibilityFindings.confirmedRequired().isEmpty());
		} finally {
			ForbricMixinService.bind(null, net.fabricmc.api.EnvType.SERVER);
			net.forbric.api.CompatibilityFindings.reset();
		}
	}

	/**
	 * What MixinOverlapLint reads: the config as Mixin was served it, so a mixin the kernel dropped is not half of an
	 * overlap, and the jar's own bytes for a config nothing rewrote.
	 */
	@Test
	void theServedConfigIsTheOneMixinReadNotTheJars(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
			throws Exception {
		String config = "overlap-served.mixins.json";
		String untouched = "overlap-untouched.mixins.json";
		String json = "{\"package\":\"x.y\",\"mixins\":[\"Kept\",\"Dropped\"]}";
		java.nio.file.Path jar = dir.resolve("served.jar");
		try (var out = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(jar))) {
			for (String name : List.of(config, untouched)) {
				out.putNextEntry(new java.util.jar.JarEntry(name));
				out.write(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
				out.closeEntry();
			}
		}
		System.setProperty("forbric.suppressMixins", config + ":Dropped");
		try (var loader = new net.forbric.kernel.classloading.ForbricClassLoader(new java.net.URL[] {jar.toUri().toURL()},
				getClass().getClassLoader())) {
			ForbricMixinService.bind(loader, net.fabricmc.api.EnvType.CLIENT);
			byte[] read;
			try (var in = new ForbricMixinService().getResourceAsStream(config)) {
				read = in.readAllBytes();
			}
			assertFalse(new String(read, java.nio.charset.StandardCharsets.UTF_8).contains("Dropped"), "precondition");
			assertArrayEquals(read, ForbricMixinService.servedConfig(config));
			assertEquals(json, new String(ForbricMixinService.servedConfig(untouched), java.nio.charset.StandardCharsets.UTF_8));
		} finally {
			ForbricMixinService.bind(null, net.fabricmc.api.EnvType.SERVER);
			net.forbric.api.CompatibilityFindings.reset();
		}
	}

	/**
	 * What NativeCallInlining reads as the registered mixins an inline may conflict with: only the ones Mixin applies. A
	 * mixin named as suppressed is not listed; one the list named is asked again later, so a config served afterwards
	 * without it (here a property-named drop, as a derived one would be) takes it out of the conflicts too.
	 */
	@Test
	void theRegisteredMixinsAnInlineConflictsWithAreTheOnesMixinApplies(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
			throws Exception {
		String early = "registered-early.mixins.json", late = "registered-late.mixins.json";
		java.nio.file.Path jar = dir.resolve("registered.jar");
		try (var out = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(jar))) {
			for (var config : java.util.Map.of(early, List.of("Kept", "Named"), late, List.of("Late", "DroppedLater")).entrySet()) {
				out.putNextEntry(new java.util.jar.JarEntry(config.getKey()));
				out.write(("{\"package\":\"x.y\",\"mixins\":[\"" + String.join("\",\"", config.getValue()) + "\"]}")
						.getBytes(java.nio.charset.StandardCharsets.UTF_8));
				out.closeEntry();
				for (String mixin : config.getValue()) {
					out.putNextEntry(new java.util.jar.JarEntry("x/y/" + mixin + ".class"));
					org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(0);
					writer.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC, "x/y/" + mixin, null, "java/lang/Object", null);
					writer.visitEnd();
					out.write(writer.toByteArray());
					out.closeEntry();
				}
			}
		}
		System.setProperty("forbric.suppressMixins", early + ":Named");
		ForbricMixinService.setGuestConfigs(List.of(early, late));
		try (var loader = new net.forbric.kernel.classloading.ForbricClassLoader(new java.net.URL[] {jar.toUri().toURL()},
				getClass().getClassLoader())) {
			ForbricMixinService.bind(loader, net.fabricmc.api.EnvType.CLIENT);
			assertEquals(List.of("x/y/Kept", "x/y/Late", "x/y/DroppedLater"),
					ForbricMixinService.registeredMixins().stream().map(m -> m.name).toList(), "a mixin named as suppressed is not listed");
			assertFalse(ForbricMixinService.registeredMixinApplies("x/y/Named"));
			assertTrue(ForbricMixinService.registeredMixinApplies("x/y/DroppedLater"), "listed, and its config not served yet");

			System.setProperty("forbric.suppressMixins", late + ":DroppedLater");
			try (var in = new ForbricMixinService().getResourceAsStream(late)) {
				assertFalse(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).contains("DroppedLater"), "precondition");
			}
			System.clearProperty("forbric.suppressMixins");
			assertFalse(ForbricMixinService.registeredMixinApplies("x/y/DroppedLater"), "its config was served without it");
			assertTrue(ForbricMixinService.registeredMixinApplies("x/y/Late"));
			assertTrue(ForbricMixinService.registeredMixinApplies("x/y/NeverListed"), "a mixin the list never named is applied");
		} finally {
			ForbricMixinService.bind(null, net.fabricmc.api.EnvType.SERVER);
			net.forbric.api.CompatibilityFindings.reset();
		}
	}

	@Test
	void keepMixinsOverridesTheShippedSuppressionList() {
		System.setProperty(FabricRegistryInitializationMixinAdapter.PROPERTY, "off");
		String config = "discovered.mixins.json";
        MergedBaseMixinCompat.SUPPRESSED_MIXINS.addAll(List.of(config+":BootstrapMixin",config+":MainMixin"));
		assertTrue(ForbricMixinService.suppressedMixinsFor(config).contains("BootstrapMixin"),
				"precondition: this entry ships in MergedBaseMixinCompat.SUPPRESSED_MIXINS");

		System.setProperty("forbric.keepMixins", config + ":BootstrapMixin");
		assertFalse(ForbricMixinService.suppressedMixinsFor(config).contains("BootstrapMixin"),
				"an explicit keepMixins must beat the shipped default");
		assertTrue(ForbricMixinService.suppressedMixinsFor(config).contains("MainMixin"),
				"and must not disturb its siblings — it names one mixin, not the config");
	}

	@Test
	void keepMixinsAlsoOverridesAnExplicitSuppressMixins() {
		String config = "example.mixins.json";
		System.setProperty("forbric.suppressMixins", config + ":SomeMixin");
		assertTrue(ForbricMixinService.suppressedMixinsFor(config).contains("SomeMixin"));

		System.setProperty("forbric.keepMixins", config + ":SomeMixin");
		assertFalse(ForbricMixinService.suppressedMixinsFor(config).contains("SomeMixin"),
				"keepMixins subtracts last, so it wins over suppressMixins too");
	}

	@Test
	void keepMixinsForAnUnrelatedConfigChangesNothing() {
		System.setProperty(FabricRegistryInitializationMixinAdapter.PROPERTY, "off");
		String config = "discovered.mixins.json";
        MergedBaseMixinCompat.SUPPRESSED_MIXINS.add(config+":BootstrapMixin");
		System.setProperty("forbric.keepMixins", "other.mixins.json:BootstrapMixin");
		assertTrue(ForbricMixinService.suppressedMixinsFor(config).contains("BootstrapMixin"),
				"the config name is part of the key — a same-named mixin elsewhere must not unpin this one");
	}

	@Test
	void restoredRegistryMixinsRunByDefaultAndExplicitSuppressionsStillWin() {
		String config = "fabric-registry-sync-v0.mixins.json";
		assertFalse(ForbricMixinService.suppressedMixinsFor(config).contains("BootstrapMixin"));
		assertFalse(ForbricMixinService.suppressedMixinsFor(config).contains("RegistryDataLoaderMixin"));
		System.setProperty("forbric.suppressMixins", config + ":BootstrapMixin");
		assertTrue(ForbricMixinService.suppressedMixinsFor(config).contains("BootstrapMixin"));
	}

	@Test
	void aGuestConfigNamedAfterAnEcosystemIsStillRelaxed() {
		// The exclusion used to be a PREFIX match on forge./neoforge./minecraft., which was harmless only while the
		// registered set was Fabric-only. A guest mod may legitimately name its config forge.mixins.json, and
		// leaving it strict turns one moved anchor into a fatal apply error.
		ForbricMixinService.setGuestConfigs(SAMPLE);

		assertTrue(ForbricMixinService.isRelaxedConfig("forge.mixins.json"));
		assertTrue(ForbricMixinService.isRelaxedConfig("neoforge.mixins.json"));
		assertTrue(ForbricMixinService.isRelaxedConfig("minecraft.mixins.json"));
		assertTrue(ForbricMixinService.isRelaxedConfig("bookshelf.common.mixins.json"));
		assertTrue(ForbricMixinService.isRelaxedConfig("geckolib.mixins.json"));
	}

	/**
	 * A config is a mixin config because a mod declared it, not because of how it is named: the boot's registration says
	 * so whatever the file is called (a renamed Mod Menu's {@code modmenu_mixins.modmenu.json} was never read by the
	 * guest-mixin adapter, so no pass knew which family wrote its mixins). An undeclared resource still needs the usual name.
	 */
	@Test
	void aDeclaredConfigIsAMixinConfigWhateverItIsCalled() {
		ForbricMixinService.setGuestConfigs(List.of("modmenu_mixins.modmenu.json"));
		assertTrue(ForbricMixinService.isMixinConfigName("modmenu_mixins.modmenu.json"));
		assertFalse(ForbricMixinService.isMixinConfigName("assets/modmenu/lang/en_us.json"));
		assertTrue(ForbricMixinService.isMixinConfigName("other.mixins.json"), "a config registered later keeps the usual name");
		ForbricMixinService.setGuestConfigs(List.of());
		assertFalse(ForbricMixinService.isMixinConfigName("modmenu_mixins.modmenu.json"), "only while declared");
	}

	/**
	 * A relaxed config's parent is relaxed too: Mixin reads it right after the child names it, and the child inherits
	 * the options it leaves out — C2ME's module configs take their injectors' defaultRequire of 1 from
	 * {@code c2me.mixins.json}, which no mod declares, and one injector that found nothing failed its whole target class.
	 */
	@Test
	void aParentThatARelaxedConfigNamesIsRelaxedToo() {
		ForbricMixinService.setGuestConfigs(List.of("c2me-base.mixins.json"));
		assertFalse(ForbricMixinService.isRelaxedConfig("c2me.mixins.json"), "never declared by itself");
		ForbricMixinService.noteParent("{ \"parent\" : \"c2me.mixins.json\", \"required\": true, \"package\": \"a.b\" }");
		assertTrue(ForbricMixinService.isRelaxedConfig("c2me.mixins.json"));
		ForbricMixinService.noteParent("{\"parent\":\"forbric-kernel.mixins.json\"}");
		assertFalse(ForbricMixinService.isRelaxedConfig("forbric-kernel.mixins.json"), "the kernel's own stays strict");
		ForbricMixinService.setGuestConfigs(List.of("c2me-base.mixins.json"));
		assertFalse(ForbricMixinService.isRelaxedConfig("c2me.mixins.json"), "a new registration starts over");
	}

	/**
	 * A config a mod registers after the boot ({@code Mixins.addConfiguration} from {@code preLaunch}) is a guest config:
	 * Essential's loader registers fabric-networking's for the jar it injects, whose accessor met NeoForge's own
	 * {@code getConnection} under the strict {@code @Overwrite} rule and failed the class.
	 */
	@Test
	void aConfigAModRegistersAfterTheBootIsAGuestConfigToo() {
		ForbricMixinService.setGuestConfigs(SAMPLE);
		assertFalse(ForbricMixinService.isRelaxedConfig("fabric-networking-api-v1.mixins.json"));
		ForbricMixinService.noteLateGuest("fabric-networking-api-v1.mixins.json");
		assertTrue(ForbricMixinService.isRelaxedConfig("fabric-networking-api-v1.mixins.json"), "read through the service after the boot");
		ForbricMixinService.noteLateGuest("forbric-kernel.mixins.json");
		assertFalse(ForbricMixinService.isRelaxedConfig("forbric-kernel.mixins.json"), "the kernel's own stays strict");
		ForbricMixinService.noteLateGuest("not-a-config.txt");
		assertFalse(ForbricMixinService.isRelaxedConfig("not-a-config.txt"));
		ForbricMixinService.setGuestConfigs(SAMPLE);
		assertFalse(ForbricMixinService.isRelaxedConfig("fabric-networking-api-v1.mixins.json"), "a new registration starts over");
	}

	@Test
	void theKernelsOwnConfigIsNeverRelaxed() {
		// The kernel authors no mixins today, but a failure in one it did author must crash loudly rather than be
		// silently skipped.
		ForbricMixinService.setGuestConfigs(SAMPLE);

		assertFalse(ForbricMixinService.isRelaxedConfig("forbric-kernel.mixins.json"));
	}

	@Test
	void aConfigThatWasNeverRegisteredIsNotRelaxed() {
		ForbricMixinService.setGuestConfigs(SAMPLE);

		assertFalse(ForbricMixinService.isRelaxedConfig("something-else.mixins.json"));
	}

	@Test
	void relaxGuestMixinsOffRestoresStrictBehaviourForEveryone() {
		System.setProperty("forbric.relaxGuestMixins", "off");
		ForbricMixinService.setGuestConfigs(SAMPLE);

		assertFalse(ForbricMixinService.isRelaxedConfig("bookshelf.common.mixins.json"));
		assertFalse(ForbricMixinService.isRelaxedConfig("geckolib.mixins.json"));
	}

	@Test
	void relaxMixinOverwritesStillWorksAsAnExplicitOverride() {
		ForbricMixinService.setGuestConfigs(List.of());

		System.setProperty("forbric.relaxMixinOverwrites", "explicit.mixins.json,prefixed.*");
		assertTrue(ForbricMixinService.isRelaxedConfig("explicit.mixins.json"));
		assertTrue(ForbricMixinService.isRelaxedConfig("prefixed.anything.json"));
		assertFalse(ForbricMixinService.isRelaxedConfig("unlisted.mixins.json"));
	}

	/**
	 * After {@link ForbricMixinService#getClassNode} moves a Fabric mixin's swapped anonymous target ({@code ItemStack$1 -> $2},
	 * {@code ItemStack$2 -> $1}), every downstream adapter that reads native references ({@link AddedCallOccurrences},
	 * {@link ThinnedCallOrdinals}, {@link MixinShiftedPoints}) must compare against the vanilla counterpart ({@code $1} for
	 * moved {@code $2}, {@code $2} for moved {@code $1}) rather than the unrelated vanilla class that shares the base number.
	 */
	@Test
	@org.junit.jupiter.api.parallel.ResourceLock("native-game-references")
	void retargetedFabricAnonymousMixinComparesAgainstItsVanillaCounterpartInGetClassNode(
			@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
		String stack1 = "net/minecraft/world/item/ItemStack$1";
		String stack2 = "net/minecraft/world/item/ItemStack$2";
		String helper = "net/example/CodecHelper";
		String stepMember = "L" + helper + ";step(Ljava/lang/Object;)Ljava/lang/Object;";
		String optionalMixinName = "com/example/anonpipe/OptionalMixin";
		String wrapperMixinName = "com/example/anonpipe/WrapperMixin";

		// Swapped pair: vanilla $1 == base $2 (3 step calls + trailing extra()), vanilla $2 == base $1 (2 step calls).
		org.objectweb.asm.tree.ClassNode baseStack2 = syntheticCodec(stack2, helper, true);
		org.objectweb.asm.tree.ClassNode baseStack1 = syntheticCodec(stack1, helper, false);
		org.objectweb.asm.tree.ClassNode vanillaStack1 = syntheticCodec(stack1, helper, true);
		org.objectweb.asm.tree.ClassNode vanillaStack2 = syntheticCodec(stack2, helper, false);

		org.objectweb.asm.tree.ClassNode optionalMixin = new org.objectweb.asm.tree.ClassNode();
		optionalMixin.version = org.objectweb.asm.Opcodes.V21;
		optionalMixin.access = org.objectweb.asm.Opcodes.ACC_PUBLIC;
		optionalMixin.name = optionalMixinName;
		optionalMixin.superName = "java/lang/Object";
		org.objectweb.asm.tree.AnnotationNode optTarget = new org.objectweb.asm.tree.AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		optTarget.values = new java.util.ArrayList<>(List.of("targets", new java.util.ArrayList<>(List.of(stack1))));
		optionalMixin.invisibleAnnotations = new java.util.ArrayList<>(List.of(optTarget));
		optionalMixin.methods.add(invokeHandler("onAnyStep", stepMember, null));
		optionalMixin.methods.add(invokeHandler("onFirstStep", stepMember, 0));
		optionalMixin.methods.add(shiftedTailHandler("onShiftedTail", -2));

		org.objectweb.asm.tree.ClassNode wrapperMixin = new org.objectweb.asm.tree.ClassNode();
		wrapperMixin.version = org.objectweb.asm.Opcodes.V21;
		wrapperMixin.access = org.objectweb.asm.Opcodes.ACC_PUBLIC;
		wrapperMixin.name = wrapperMixinName;
		wrapperMixin.superName = "java/lang/Object";
		org.objectweb.asm.tree.AnnotationNode wrapTarget = new org.objectweb.asm.tree.AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		wrapTarget.values = new java.util.ArrayList<>(List.of("targets", new java.util.ArrayList<>(List.of(stack2))));
		wrapperMixin.invisibleAnnotations = new java.util.ArrayList<>(List.of(wrapTarget));
		wrapperMixin.methods.add(invokeHandler("onSecondStep", stepMember, 1));

		java.nio.file.Path jar = dir.resolve("anon-pipe.jar");
		try (var out = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(jar))) {
			writeClass(out, baseStack1);
			writeClass(out, baseStack2);
			writeClass(out, optionalMixin);
			writeClass(out, wrapperMixin);
		}

		MixinStubRebind.noteEcosystem(optionalMixinName, net.forbric.api.Ecosystem.FABRIC);
		MixinStubRebind.noteEcosystem(wrapperMixinName, net.forbric.api.Ecosystem.FABRIC);
		NativeGameReferences.referenceForTest((eco, owner) -> {
			if (eco != net.forbric.api.Ecosystem.FABRIC) return null;
			if (stack1.equals(owner)) return cloneNode(vanillaStack1);
			if (stack2.equals(owner)) return cloneNode(vanillaStack2);
			return null;
		});
		try (var loader = new net.forbric.kernel.classloading.ForbricClassLoader(new java.net.URL[] {jar.toUri().toURL()},
				getClass().getClassLoader())) {
			ForbricMixinService.bind(loader, net.fabricmc.api.EnvType.SERVER);
			ForbricMixinService service = new ForbricMixinService();

			org.objectweb.asm.tree.ClassNode loadedOptional = service.getClassNode(optionalMixinName.replace('/', '.'));
			List<org.objectweb.asm.tree.AnnotationNode> anyAts = MixinFit.atNodes(MixinFit.injectorOf(
					loadedOptional.methods.stream().filter(m -> m.name.equals("onAnyStep")).findFirst().orElseThrow()));
			List<org.objectweb.asm.tree.AnnotationNode> firstAts = MixinFit.atNodes(MixinFit.injectorOf(
					loadedOptional.methods.stream().filter(m -> m.name.equals("onFirstStep")).findFirst().orElseThrow()));
			List<org.objectweb.asm.tree.AnnotationNode> shiftedAts = MixinFit.atNodes(MixinFit.injectorOf(
					loadedOptional.methods.stream().filter(m -> m.name.equals("onShiftedTail")).findFirst().orElseThrow()));

			org.objectweb.asm.tree.ClassNode loadedWrapper = service.getClassNode(wrapperMixinName.replace('/', '.'));
			List<org.objectweb.asm.tree.AnnotationNode> secondAts = MixinFit.atNodes(MixinFit.injectorOf(
					loadedWrapper.methods.stream().filter(m -> m.name.equals("onSecondStep")).findFirst().orElseThrow()));

			org.junit.jupiter.api.Assertions.assertAll(
					() -> assertEquals(List.of(stack2), MixinFit.mixinTargets(loadedOptional)),
					() -> assertEquals(1, anyAts.size(),
							"AddedCallOccurrences must not split an unnumbered point by comparing against vanilla $2"),
					() -> assertEquals(null, MixinFit.value(anyAts.getFirst(), "ordinal"),
							"unnumbered INVOKE must keep no ordinal"),
					() -> assertEquals(0, MixinFit.value(firstAts.getFirst(), "ordinal"),
							"AddedCallOccurrences must not shift ordinal=0 by comparing against vanilla $2"),
					() -> assertEquals("TAIL", MixinFit.value(shiftedAts.getFirst(), "value"),
							"MixinShiftedPoints must not respell TAIL by=-2 by comparing against vanilla $2"),
					() -> assertEquals(-2, MixinFit.value(shiftedAts.getFirst(), "by")),
					() -> assertEquals(List.of(stack1), MixinFit.mixinTargets(loadedWrapper)),
					() -> assertEquals(1, MixinFit.value(secondAts.getFirst(), "ordinal"),
							"ThinnedCallOrdinals must not rewrite ordinal=1 -> 0 by comparing against vanilla $1"));
		} finally {
			NativeGameReferences.referenceForTest(null);
			ForbricMixinService.bind(null, net.fabricmc.api.EnvType.SERVER);
			MixinStubRebind.forget();
		}
	}

	private static org.objectweb.asm.tree.ClassNode syntheticCodec(String name, String helper, boolean optionalShape) {
		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
		node.version = org.objectweb.asm.Opcodes.V21;
		node.access = org.objectweb.asm.Opcodes.ACC_PUBLIC;
		node.name = name;
		node.superName = "java/lang/Object";
		org.objectweb.asm.tree.MethodNode encode = new org.objectweb.asm.tree.MethodNode(
				org.objectweb.asm.Opcodes.ACC_PUBLIC, "encode", "(Ljava/lang/Object;)V", null, null);
		org.objectweb.asm.tree.InsnList c = encode.instructions;
		if (optionalShape) emitStep(c, helper, "first");
		emitStep(c, helper, "second");
		emitStep(c, helper, "third");
		if (optionalShape) c.add(new org.objectweb.asm.tree.MethodInsnNode(
				org.objectweb.asm.Opcodes.INVOKESTATIC, helper, "extra", "()V", false));
		c.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.RETURN));
		encode.maxLocals = 2;
		encode.maxStack = 2;
		node.methods.add(encode);
		return node;
	}

	private static void emitStep(org.objectweb.asm.tree.InsnList c, String helper, String consumer) {
		c.add(new org.objectweb.asm.tree.VarInsnNode(org.objectweb.asm.Opcodes.ALOAD, 1));
		c.add(new org.objectweb.asm.tree.MethodInsnNode(
				org.objectweb.asm.Opcodes.INVOKESTATIC, helper, "step", "(Ljava/lang/Object;)Ljava/lang/Object;", false));
		c.add(new org.objectweb.asm.tree.MethodInsnNode(
				org.objectweb.asm.Opcodes.INVOKESTATIC, helper, consumer, "(Ljava/lang/Object;)V", false));
	}

	private static org.objectweb.asm.tree.MethodNode invokeHandler(String name, String target, Integer ordinal) {
		org.objectweb.asm.tree.MethodNode m = new org.objectweb.asm.tree.MethodNode(
				org.objectweb.asm.Opcodes.ACC_PRIVATE, name,
				"(Ljava/lang/Object;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, null);
		org.objectweb.asm.tree.AnnotationNode at = new org.objectweb.asm.tree.AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new java.util.ArrayList<>(List.of("value", "INVOKE", "target", target));
		if (ordinal != null) {
			at.values.add("ordinal");
			at.values.add(ordinal);
		}
		org.objectweb.asm.tree.AnnotationNode inject = new org.objectweb.asm.tree.AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");
		inject.values = new java.util.ArrayList<>(List.of("method", new java.util.ArrayList<>(List.of("encode")), "at", new java.util.ArrayList<>(List.of(at))));
		m.visibleAnnotations = new java.util.ArrayList<>(List.of(inject));
		m.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.RETURN));
		m.maxLocals = 3;
		m.maxStack = 1;
		return m;
	}

	private static org.objectweb.asm.tree.MethodNode shiftedTailHandler(String name, int by) {
		org.objectweb.asm.tree.MethodNode m = new org.objectweb.asm.tree.MethodNode(
				org.objectweb.asm.Opcodes.ACC_PRIVATE, name,
				"(Ljava/lang/Object;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, null);
		org.objectweb.asm.tree.AnnotationNode at = new org.objectweb.asm.tree.AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new java.util.ArrayList<>(List.of("value", "TAIL", "shift",
				new String[] {"Lorg/spongepowered/asm/mixin/injection/At$Shift;", "BY"}, "by", by));
		org.objectweb.asm.tree.AnnotationNode inject = new org.objectweb.asm.tree.AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");
		inject.values = new java.util.ArrayList<>(List.of("method", new java.util.ArrayList<>(List.of("encode")), "at", new java.util.ArrayList<>(List.of(at))));
		m.visibleAnnotations = new java.util.ArrayList<>(List.of(inject));
		m.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.RETURN));
		m.maxLocals = 3;
		m.maxStack = 1;
		return m;
	}

	private static void writeClass(java.util.jar.JarOutputStream out, org.objectweb.asm.tree.ClassNode node) throws Exception {
		out.putNextEntry(new java.util.jar.JarEntry(node.name + ".class"));
		org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
		node.accept(cw);
		out.write(cw.toByteArray());
		out.closeEntry();
	}

	private static org.objectweb.asm.tree.ClassNode cloneNode(org.objectweb.asm.tree.ClassNode source) {
		org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
		source.accept(cw);
		org.objectweb.asm.tree.ClassNode copy = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(cw.toByteArray()).accept(copy, 0);
		return copy;
	}
}
