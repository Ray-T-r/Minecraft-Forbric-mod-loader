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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import net.forbric.kernel.ExpectCaught;
import net.forbric.api.CompatibilityFindings;

/**
 * Tells a cross-mod compatibility mixin apart from genuine dead weight.
 *
 * <p>The adapter drops a guest mixin whose anchors all fail to resolve against the base, on the reasoning
 * that it was going to be dead weight. That is wrong exactly when the missing member is ANOTHER mod's mixin's
 * contribution — measured with Physics Mod, whose two Sodium/Iris integration mixins were the two the adapter
 * deleted, silently. These tests pin the question the adapter now asks first.
 */
class ForeignMixinTargetsTest {
	private static final String RELAX = "forbric.relaxGuestMixins";
	private String relaxBefore;

	@BeforeEach
	void clear() {
		relaxBefore = System.getProperty(RELAX);
		System.clearProperty(ForeignMixinTargets.PROPERTY);
		ForeignMixinTargets.reset();
		MixinAddedMembers.reset();
		KernelGuestMixinAdapter.resetForTests();
		MixinCompatibility.reset();
		CompatibilityFindings.reset();
	}

	@AfterEach
	void restore() {
		if (relaxBefore == null) System.clearProperty(RELAX);
		else System.setProperty(RELAX, relaxBefore);
		System.clearProperty(ForeignMixinTargets.PROPERTY);
		ForbricMixinService.setGuestConfigs(List.of());
		ForeignMixinTargets.reset();
		MixinAddedMembers.reset();
		KernelGuestMixinAdapter.resetForTests();
		MixinCompatibility.reset();
		CompatibilityFindings.reset();
	}

	/** The Physics Mod case: physicsmod's mixin and sodium's mixin name the same target class. */
	@Test
	void aTargetAnotherConfigAlsoMixesIntoIsClaimed() {
		Stage stage = new Stage();
		stage.config("physicsmod.mixins.json", "physicsmod.mixin", "MixinVertexTransform", "net/example/SpriteCoordinateExpander");
		stage.config("sodium.mixins.json", "sodium.mixin", "SpriteCoordinateExpanderMixin", "net/example/SpriteCoordinateExpander");
		ForbricMixinService.setGuestConfigs(stage.names());

		assertTrue(ForeignMixinTargets.claimedByAnotherConfig("physicsmod.mixins.json",
				List.of("net/example/SpriteCoordinateExpander"), stage),
				"sodium's mixin adds the member physicsmod's mixin is looking for — the mixin must be kept");
	}

	/** The negative: a config that is the ONLY one touching its target really is on its own. */
	@Test
	void aTargetOnlyThisConfigMixesIntoIsNotClaimed() {
		Stage stage = new Stage();
		stage.config("physicsmod.mixins.json", "physicsmod.mixin", "MixinVertexTransform", "net/example/SpriteCoordinateExpander");
		stage.config("sodium.mixins.json", "sodium.mixin", "SomethingElseMixin", "net/example/Unrelated");
		ForbricMixinService.setGuestConfigs(stage.names());

		assertFalse(ForeignMixinTargets.claimedByAnotherConfig("physicsmod.mixins.json",
				List.of("net/example/SpriteCoordinateExpander"), stage),
				"nobody else adds to that class, so an unresolvable anchor really is dead weight");
	}

	/** A config never sees itself as the other mod, even when it declares two mixins on one class. */
	@Test
	void aConfigDoesNotClaimItsOwnTarget() {
		Stage stage = new Stage();
		stage.config("physicsmod.mixins.json", "physicsmod.mixin", "MixinVertexTransform", "net/example/Shared");
		ForbricMixinService.setGuestConfigs(stage.names());

		assertFalse(ForeignMixinTargets.claimedByAnotherConfig("physicsmod.mixins.json",
				List.of("net/example/Shared"), stage),
				"the asking config's own claim must not count as a foreign one");
	}

	@Test
	void noTargetsIsNeverClaimed() {
		Stage stage = new Stage();
		stage.config("a.mixins.json", "a.mixin", "AMixin", "net/example/Foo");
		ForbricMixinService.setGuestConfigs(stage.names());

		assertFalse(ForeignMixinTargets.claimedByAnotherConfig("b.mixins.json", List.of(), stage));
	}

	/**
	 * The reason {@code registeredConfigs} is recorded BEFORE the relax gate and unconditionally: whether configs
	 * are relaxed is a different question from which classes some other mod's mixin adds members to. Emptying the
	 * index with {@code -Dforbric.relaxGuestMixins=off} would silently restore the bug this whole class fixes.
	 */
	@Test
	void theIndexSurvivesRelaxGuestMixinsBeingOff() {
		System.setProperty(RELAX, "off");
		Stage stage = new Stage();
		stage.config("physicsmod.mixins.json", "physicsmod.mixin", "MixinVertexTransform", "net/example/SpriteCoordinateExpander");
		stage.config("sodium.mixins.json", "sodium.mixin", "SpriteCoordinateExpanderMixin", "net/example/SpriteCoordinateExpander");
		ForbricMixinService.setGuestConfigs(stage.names());

		assertEquals(2, ForbricMixinService.registeredConfigNames().size(),
				"the relax switch must not empty the config index");
		assertTrue(ForeignMixinTargets.claimedByAnotherConfig("physicsmod.mixins.json",
				List.of("net/example/SpriteCoordinateExpander"), stage));
	}

	/** An unreadable or non-mixin resource must cost only itself, never the rest of the index. */
	@ExpectCaught("could not parse mixin config broken.mixins.json")
	@Test
	void oneUnparseableConfigDoesNotCostTheOthers() {
		Stage stage = new Stage();
		stage.raw("broken.mixins.json", "this is not json {{{".getBytes(StandardCharsets.UTF_8));
		stage.config("physicsmod.mixins.json", "physicsmod.mixin", "MixinVertexTransform", "net/example/Shared");
		stage.config("sodium.mixins.json", "sodium.mixin", "SharedMixin", "net/example/Shared");
		ForbricMixinService.setGuestConfigs(stage.names());

		assertTrue(ForeignMixinTargets.claimedByAnotherConfig("physicsmod.mixins.json",
				List.of("net/example/Shared"), stage),
				"a broken config must not take the working ones' contribution with it");
	}

	// --- member-level foreign keep ----------------------------------------------------------------------------

	private static final String TARGET = "net/minecraft/world/ForeignTarget";
	private static final String CI = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";

	/**
	 * Another config targeting the same class with only an injector and an unrelated helper does NOT supply the
	 * missing lambda: the verdict must match running alone (suppressed, CONFIRMED).
	 */
	@Test
	void anUnfitMixinIsNotKeptWhenAnotherConfigOnlyAddsUnrelatedMembers() {
		Stage stage = new Stage();
		stage.put(TARGET + ".class", targetClass(TARGET, "place", "()V"));
		stage.mixinConfig("alpha.mixins.json", "alpha.mixin", "SpawnMixin",
				mixin(TARGET, "alpha/mixin/SpawnMixin", null).inject("onSpawn", "lambda$placeEntities$0"));
		ForbricMixinService.setGuestConfigs(List.of("alpha.mixins.json"));
		assertEquals(List.of("SpawnMixin"), KernelGuestMixinAdapter.unfitMixins(
				"alpha.mixins.json", stage.apply("alpha.mixins.json"), stage),
				"premise: alone, the UNFIT mixin is suppressed");

		stage.mixinConfig("beta.mixins.json", "beta.mixin", "UnrelatedMixin",
				mixin(TARGET, "beta/mixin/UnrelatedMixin", null)
						.inject("onPlace", "place")
						.uniqueMethod("unrelatedHelper", "()V", Opcodes.ACC_PRIVATE));
		ForbricMixinService.setGuestConfigs(stage.names());
		ForeignMixinTargets.reset();
		MixinAddedMembers.reset();
		KernelGuestMixinAdapter.resetForTests();

		assertEquals(List.of("SpawnMixin"), KernelGuestMixinAdapter.unfitMixins(
				"alpha.mixins.json", stage.apply("alpha.mixins.json"), stage),
				"beta does not add lambda$placeEntities$0, so alpha's UNFIT mixin must still be suppressed");
	}

	/** Same method name with a different descriptor is not the member the injector selects. */
	@Test
	void anUnfitMixinIsNotKeptWhenAnotherConfigAddsSameNameWithDifferentDescriptor() {
		Stage stage = new Stage();
		stage.put(TARGET + ".class", targetClass(TARGET, "place", "()V"));
		stage.mixinConfig("alpha.mixins.json", "alpha.mixin", "WrongDescMixin",
				mixin(TARGET, "alpha/mixin/WrongDescMixin", null).inject("onTransform", "transform(I)V"));
		stage.mixinConfig("beta.mixins.json", "beta.mixin", "OtherTransformMixin",
				mixin(TARGET, "beta/mixin/OtherTransformMixin", null)
						.plainMethod("transform", "(Ljava/lang/String;)V", Opcodes.ACC_PUBLIC));
		ForbricMixinService.setGuestConfigs(stage.names());

		assertEquals(List.of("WrongDescMixin"), KernelGuestMixinAdapter.unfitMixins(
				"alpha.mixins.json", stage.apply("alpha.mixins.json"), stage),
				"transform(Ljava/lang/String;)V does not satisfy transform(I)V");
	}

	/** An injector handler in another config is renamed by Mixin and never added under its declared name. */
	@Test
	void anUnfitMixinIsNotKeptWhenAnotherConfigOnlyHasAnInjectorHandlerOfThatName() {
		Stage stage = new Stage();
		stage.put(TARGET + ".class", targetClass(TARGET, "place", "()V"));
		stage.mixinConfig("alpha.mixins.json", "alpha.mixin", "HandlerTargetMixin",
				mixin(TARGET, "alpha/mixin/HandlerTargetMixin", null).inject("hook", "onPlace"));
		stage.mixinConfig("beta.mixins.json", "beta.mixin", "InjectorMixin",
				mixin(TARGET, "beta/mixin/InjectorMixin", null).inject("onPlace", "place"));
		ForbricMixinService.setGuestConfigs(stage.names());

		assertEquals(List.of("HandlerTargetMixin"), KernelGuestMixinAdapter.unfitMixins(
				"alpha.mixins.json", stage.apply("alpha.mixins.json"), stage),
				"Mixin renames injector handlers, so onPlace is not added to the target");
	}

	/** Synthetic methods (lambdas), @Shadow and @Overwrite methods in another config are never added under their name. */
	@Test
	void anUnfitMixinIsNotKeptWhenAnotherConfigOnlyHasSyntheticShadowOrOverwriteOfThatName() {
		Stage stage = new Stage();
		stage.put(TARGET + ".class", targetClass(TARGET, "place", "()V"));
		stage.mixinConfig("alpha.mixins.json", "alpha.mixin", "SyntheticTargetMixin",
				mixin(TARGET, "alpha/mixin/SyntheticTargetMixin", null)
						.inject("hookLambda", "lambda$place$0")
						.inject("hookShadow", "shadowGone")
						.inject("hookOverwrite", "overwritten"));
		stage.mixinConfig("beta.mixins.json", "beta.mixin", "NonMergedMixin",
				mixin(TARGET, "beta/mixin/NonMergedMixin", null)
						.plainMethod("lambda$place$0", "()V", Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC)
						.shadowMethod("shadowGone", "()V")
						.overwriteMethod("overwritten", "()V"));
		ForbricMixinService.setGuestConfigs(stage.names());

		assertEquals(List.of("SyntheticTargetMixin"), KernelGuestMixinAdapter.unfitMixins(
				"alpha.mixins.json", stage.apply("alpha.mixins.json"), stage),
				"synthetic, @Shadow and @Overwrite methods are not added to the target under those names");
	}

	/**
	 * Positive control: when another config genuinely adds the missing method (even at higher priority, since Mixin
	 * merges all mixins' MAIN passes before running INJECT), the compatibility mixin is kept — for bare names,
	 * name+desc, owner-prefixed selectors and regex matchers.
	 */
	@Test
	void anUnfitMixinIsKeptWhenAnotherConfigAddsTheMissingInjectorTarget() {
		Stage stage = new Stage();
		stage.put(TARGET + ".class", targetClass(TARGET, "place", "()V"));
		stage.mixinConfig("provider.mixins.json", "provider.mixin", "ProviderMixin",
				mixin(TARGET, "provider/mixin/ProviderMixin", 2000)
						.uniqueMethod("transform", "(J)V", Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC)
						.plainMethod("bindAttributes", "(ZI)V", Opcodes.ACC_PUBLIC));

		for (String[] pair : new String[][] {
				{"BareMixin", "transform"},
				{"DescMixin", "transform(J)V"},
				{"OwnerMixin", "L" + TARGET + ";bindAttributes(ZI)V"},
				{"PatternMixin", "/^bindAttributes.*$/"}
		}) {
			String simple = pair[0], selector = pair[1];
			String cfg = simple.toLowerCase(java.util.Locale.ROOT) + ".mixins.json";
			stage.mixinConfig(cfg, "compat.mixin", simple,
					mixin(TARGET, "compat/mixin/" + simple, 1000).inject("onAdded", selector));
			ForbricMixinService.setGuestConfigs(stage.names());
			ForeignMixinTargets.reset();
			MixinAddedMembers.reset();
			KernelGuestMixinAdapter.resetForTests();

			assertEquals(List.of(), KernelGuestMixinAdapter.unfitMixins(cfg, stage.apply(cfg), stage),
					"provider adds the member matched by " + selector + ", so " + simple + " must be kept");
		}
	}

	/** A non-pure mixin whose @Invoker targets a method another config adds is kept, and suppressed when absent. */
	@Test
	void aMixedMixinWithAnInvokerForAnotherConfigsAddedMethodIsKeptAndSuppressedWhenAbsent() {
		Stage stage = new Stage();
		stage.put(TARGET + ".class", targetClass(TARGET, "place", "()V"));
		stage.mixinConfig("alpha.mixins.json", "alpha.mixin", "MixedInvokerMixin",
				mixin(TARGET, "alpha/mixin/MixedInvokerMixin", null)
						.invoker("invokeAddedHelper", "addedHelper", "()V")
						.uniqueMethod("ownHelper", "()V", Opcodes.ACC_PRIVATE));
		stage.mixinConfig("beta.mixins.json", "beta.mixin", "BetaMixin",
				mixin(TARGET, "beta/mixin/BetaMixin", null)
						.plainMethod("unrelated", "()V", Opcodes.ACC_PUBLIC));
		ForbricMixinService.setGuestConfigs(stage.names());

		assertEquals(List.of("MixedInvokerMixin"), KernelGuestMixinAdapter.unfitMixins(
				"alpha.mixins.json", stage.apply("alpha.mixins.json"), stage),
				"beta does not add addedHelper()V");

		stage.mixinConfig("beta.mixins.json", "beta.mixin", "BetaMixin",
				mixin(TARGET, "beta/mixin/BetaMixin", null)
						.plainMethod("addedHelper", "()V", Opcodes.ACC_PUBLIC));
		ForeignMixinTargets.reset();
		MixinAddedMembers.reset();
		KernelGuestMixinAdapter.resetForTests();

		assertEquals(List.of(), KernelGuestMixinAdapter.unfitMixins(
				"alpha.mixins.json", stage.apply("alpha.mixins.json"), stage),
				"beta adds addedHelper()V, so the invoker binds in PREINJECT and the mixin must be kept");
	}

	/** Direct suppliesMissing contract: reports the supplying config/mixin/member, excludes own config, wrong owner and @Shadow. */
	@Test
	void suppliesMissingIdentifiesTheSupplyingConfigAndExcludesOwnConfigWrongOwnerAndShadow() {
		Stage stage = new Stage();
		stage.mixinConfig("provider.mixins.json", "provider.mixin", "ProviderMixin",
				mixin(TARGET, "provider/mixin/ProviderMixin", null)
						.uniqueMethod("transform", "(J)V", Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC)
						.uniqueField("extraState", "I", Opcodes.ACC_PRIVATE));
		stage.mixinConfig("consumer.mixins.json", "consumer.mixin", "ConsumerMixin",
				mixin(TARGET, "consumer/mixin/ConsumerMixin", null)
						.inject("onTransform", "transform(J)V"));
		ForbricMixinService.setGuestConfigs(stage.names());

		ForeignMixinTargets.Supplied supplied = ForeignMixinTargets.suppliesMissing(
				"consumer.mixins.json", MixinFit.parse(stage.apply("consumer/mixin/ConsumerMixin.class")), stage);
		assertEquals(new ForeignMixinTargets.Supplied(TARGET, "transform(J)V", "provider.mixins.json", "ProviderMixin"), supplied);

		// Own config never counts as foreign.
		assertEquals(null, ForeignMixinTargets.suppliesMissing(
				"provider.mixins.json", MixinFit.parse(stage.apply("consumer/mixin/ConsumerMixin.class")), stage));

		// Wrong owner in selector is rejected.
		byte[] wrongOwner = mixin(TARGET, "consumer/mixin/WrongOwner", null)
				.inject("onOther", "Lnet/example/Other;transform(J)V").bytes();
		assertEquals(null, ForeignMixinTargets.suppliesMissing("consumer.mixins.json", MixinFit.parse(wrongOwner), stage));

		// @Shadow-only mixin is NOT kept by suppliesMissing (order-sensitive; MixinAddedMembers.before handles in-order shadows).
		byte[] shadowOnly = mixin(TARGET, "consumer/mixin/ShadowOnly", null)
				.shadowMethod("transform", "(J)V")
				.shadowField("extraState", "I").bytes();
		assertEquals(null, ForeignMixinTargets.suppliesMissing("consumer.mixins.json", MixinFit.parse(shadowOnly), stage));

		// @Accessor (field) and @Overwrite (method) match members added by another config.
		byte[] accessorMixin = mixin(TARGET, "consumer/mixin/AccessorMixin", null)
				.accessor("getExtraState", null, "()I").bytes();
		assertEquals(new ForeignMixinTargets.Supplied(TARGET, "extraState:I", "provider.mixins.json", "ProviderMixin"),
				ForeignMixinTargets.suppliesMissing("consumer.mixins.json", MixinFit.parse(accessorMixin), stage));

		byte[] overwriteMixin = mixin(TARGET, "consumer/mixin/OverwriteMixin", null)
				.overwriteMethod("transform", "(J)V").bytes();
		assertEquals(new ForeignMixinTargets.Supplied(TARGET, "transform(J)V", "provider.mixins.json", "ProviderMixin"),
				ForeignMixinTargets.suppliesMissing("consumer.mixins.json", MixinFit.parse(overwriteMixin), stage));
	}

	/** A mixin in another config's client-only array is not applied on a dedicated server and cannot supply members there. */
	@Test
	void aClientOnlyAdderDoesNotSupplyOnADedicatedServer() {
		Stage stage = new Stage();
		stage.put(TARGET + ".class", targetClass(TARGET, "place", "()V"));
		stage.mixinConfig("alpha.mixins.json", "alpha.mixin", "CompatMixin",
				mixin(TARGET, "alpha/mixin/CompatMixin", null).inject("onAdded", "clientOnlyMethod"));
		stage.clientMixinConfig("clientprovider.mixins.json", "client.mixin", "ClientOnlyMixin",
				mixin(TARGET, "client/mixin/ClientOnlyMixin", null).plainMethod("clientOnlyMethod", "()V", Opcodes.ACC_PUBLIC));
		ForbricMixinService.setGuestConfigs(stage.names());

		net.fabricmc.api.EnvType previous = ForbricMixinService.side();
		try {
			ForbricMixinService.bind(null, net.fabricmc.api.EnvType.SERVER);
			ForeignMixinTargets.reset();
			assertEquals(null, ForeignMixinTargets.suppliesMissing(
					"alpha.mixins.json", MixinFit.parse(stage.apply("alpha/mixin/CompatMixin.class")), stage));

			ForbricMixinService.bind(null, net.fabricmc.api.EnvType.CLIENT);
			ForeignMixinTargets.reset();
			assertEquals(new ForeignMixinTargets.Supplied(TARGET, "clientOnlyMethod()V", "clientprovider.mixins.json", "ClientOnlyMixin"),
					ForeignMixinTargets.suppliesMissing(
							"alpha.mixins.json", MixinFit.parse(stage.apply("alpha/mixin/CompatMixin.class")), stage));
		} finally {
			ForbricMixinService.bind(null, previous);
		}
	}

	/** -Dforbric.foreignKeep=class restores the legacy class-level heuristic as a rollback switch. */
	@Test
	void classLevelFallbackSwitchRestoresLegacyBehaviour() {
		System.setProperty(ForeignMixinTargets.PROPERTY, "class");
		Stage stage = new Stage();
		stage.put(TARGET + ".class", targetClass(TARGET, "place", "()V"));
		stage.mixinConfig("alpha.mixins.json", "alpha.mixin", "SpawnMixin",
				mixin(TARGET, "alpha/mixin/SpawnMixin", null).inject("onSpawn", "lambda$placeEntities$0"));
		stage.mixinConfig("beta.mixins.json", "beta.mixin", "UnrelatedMixin",
				mixin(TARGET, "beta/mixin/UnrelatedMixin", null).inject("onPlace", "place"));
		ForbricMixinService.setGuestConfigs(stage.names());

		assertEquals(List.of(), KernelGuestMixinAdapter.unfitMixins(
				"alpha.mixins.json", stage.apply("alpha.mixins.json"), stage),
				"-Dforbric.foreignKeep=class must fall back to the legacy class-level rule");
	}

	// --- staging ----------------------------------------------------------------------------------------------

	/** A fake jar: config name -> config JSON, and {@code pkg/Name.class} -> mixin bytes. */
	private static final class Stage implements Function<String, byte[]> {
		private final Map<String, byte[]> resources = new HashMap<>();
		private final java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();

		void put(String path, byte[] bytes) {
			resources.put(path, bytes);
		}

		void raw(String configName, byte[] bytes) {
			names.add(configName);
			resources.put(configName, bytes);
		}

		/** One config declaring one mixin class, which targets {@code target}. */
		void config(String configName, String pkg, String mixinName, String target) {
			raw(configName, ("{\"package\": \"" + pkg + "\", \"mixins\": [\"" + mixinName + "\"]}")
					.getBytes(StandardCharsets.UTF_8));
			String path = pkg.replace('.', '/') + "/" + mixinName + ".class";
			resources.put(path, mixinClass(pkg.replace('.', '/') + "/" + mixinName, target));
		}

		void mixinConfig(String configName, String pkg, String mixinName, MixinBuilder builder) {
			raw(configName, ("{\"package\": \"" + pkg + "\", \"mixins\": [\"" + mixinName + "\"]}")
					.getBytes(StandardCharsets.UTF_8));
			resources.put(pkg.replace('.', '/') + "/" + mixinName + ".class", builder.bytes());
		}

		void clientMixinConfig(String configName, String pkg, String mixinName, MixinBuilder builder) {
			raw(configName, ("{\"package\": \"" + pkg + "\", \"client\": [\"" + mixinName + "\"]}")
					.getBytes(StandardCharsets.UTF_8));
			resources.put(pkg.replace('.', '/') + "/" + mixinName + ".class", builder.bytes());
		}

		java.util.Collection<String> names() {
			return names;
		}

		@Override
		public byte[] apply(String path) {
			return resources.get(path);
		}
	}

	private static byte[] targetClass(String internalName, String methodName, String desc) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, methodName, desc, null, null);
		mv.visitCode();
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 1);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static MixinBuilder mixin(String target, String internalName, Integer priority) {
		return new MixinBuilder(target, internalName, priority);
	}

	private static final class MixinBuilder {
		private final ClassWriter cw = new ClassWriter(0);

		MixinBuilder(String target, String internalName, Integer priority) {
			cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, internalName, null, "java/lang/Object", null);
			AnnotationVisitor mixin = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
			AnnotationVisitor targets = mixin.visitArray("value");
			targets.visit(null, Type.getObjectType(target));
			targets.visitEnd();
			if (priority != null) mixin.visit("priority", priority);
			mixin.visitEnd();
		}

		MixinBuilder inject(String handlerName, String selector) {
			MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE, handlerName, "(" + CI + ")V", null, null);
			AnnotationVisitor inject = mv.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", true);
			AnnotationVisitor methods = inject.visitArray("method");
			methods.visit(null, selector);
			methods.visitEnd();
			AnnotationVisitor ats = inject.visitArray("at");
			AnnotationVisitor at = ats.visitAnnotation(null, "Lorg/spongepowered/asm/mixin/injection/At;");
			at.visit("value", "HEAD");
			at.visitEnd();
			ats.visitEnd();
			inject.visitEnd();
			mv.visitCode();
			mv.visitInsn(Opcodes.RETURN);
			mv.visitMaxs(0, 2);
			mv.visitEnd();
			return this;
		}

		MixinBuilder uniqueMethod(String name, String desc, int access) {
			MethodVisitor mv = cw.visitMethod(access, name, desc, null, null);
			mv.visitAnnotation("Lorg/spongepowered/asm/mixin/Unique;", false).visitEnd();
			mv.visitCode();
			mv.visitInsn(Opcodes.RETURN);
			mv.visitMaxs(0, 4);
			mv.visitEnd();
			return this;
		}

		MixinBuilder plainMethod(String name, String desc, int access) {
			MethodVisitor mv = cw.visitMethod(access, name, desc, null, null);
			mv.visitCode();
			mv.visitInsn(Opcodes.RETURN);
			mv.visitMaxs(0, 4);
			mv.visitEnd();
			return this;
		}

		MixinBuilder shadowMethod(String name, String desc) {
			MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, name, desc, null, null);
			mv.visitAnnotation("Lorg/spongepowered/asm/mixin/Shadow;", true).visitEnd();
			mv.visitEnd();
			return this;
		}

		MixinBuilder overwriteMethod(String name, String desc) {
			MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, name, desc, null, null);
			mv.visitAnnotation("Lorg/spongepowered/asm/mixin/Overwrite;", true).visitEnd();
			mv.visitCode();
			mv.visitInsn(Opcodes.RETURN);
			mv.visitMaxs(0, 1);
			mv.visitEnd();
			return this;
		}

		MixinBuilder invoker(String methodName, String targetName, String desc) {
			MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, methodName, desc, null, null);
			AnnotationVisitor inv = mv.visitAnnotation("Lorg/spongepowered/asm/mixin/gen/Invoker;", true);
			inv.visit("value", targetName);
			inv.visitEnd();
			mv.visitEnd();
			return this;
		}

		MixinBuilder accessor(String methodName, String targetName, String desc) {
			MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, methodName, desc, null, null);
			AnnotationVisitor acc = mv.visitAnnotation("Lorg/spongepowered/asm/mixin/gen/Accessor;", true);
			if (targetName != null) acc.visit("value", targetName);
			acc.visitEnd();
			mv.visitEnd();
			return this;
		}

		MixinBuilder uniqueField(String name, String desc, int access) {
			var fv = cw.visitField(access, name, desc, null, null);
			fv.visitAnnotation("Lorg/spongepowered/asm/mixin/Unique;", false).visitEnd();
			fv.visitEnd();
			return this;
		}

		MixinBuilder shadowField(String name, String desc) {
			var fv = cw.visitField(Opcodes.ACC_PRIVATE, name, desc, null, null);
			fv.visitAnnotation("Lorg/spongepowered/asm/mixin/Shadow;", true).visitEnd();
			fv.visitEnd();
			return this;
		}

		byte[] bytes() {
			cw.visitEnd();
			return cw.toByteArray();
		}
	}

	/** {@code @Mixin(targets = "<target>") class <internalName> {}} */
	private static byte[] mixinClass(String internalName, String target) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, internalName, null, "java/lang/Object", null);

		AnnotationVisitor mixin = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		AnnotationVisitor targets = mixin.visitArray("value");
		targets.visit(null, Type.getObjectType(target));
		targets.visitEnd();
		mixin.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}
}
