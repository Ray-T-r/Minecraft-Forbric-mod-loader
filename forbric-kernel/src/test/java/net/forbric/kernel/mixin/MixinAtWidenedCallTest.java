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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

/**
 * Holds the injection-point widening to the cases where moving a point cannot break the handler.
 *
 * <p>The staged base declares vanilla's {@code CustomPacketPayload.codec(FallbackProvider, List)} beside
 * NeoForge's four-argument one and calls only the long one. Polymer's {@code @ModifyExpressionValue} names the
 * short signature, matched nothing, and its payload codec patch never landed — so {@code polymer:hello} went out
 * with the unknown-id fallback codec and the client was disconnected at world join.
 *
 * <p>The restriction is the part that was learned the hard way. Written without it, this moved
 * fabric-networking's own {@code @WrapOperation} on the same call, whose handler mirrors the call's arguments —
 * Mixin then rejected the handler outright and the mixin stopped applying at all. A handler that describes the
 * call must never be pointed at a different call.
 */
@org.junit.jupiter.api.parallel.ResourceLock("system-properties")
@org.junit.jupiter.api.extension.ExtendWith(net.forbric.kernel.mixin.VanillaLambdaReference.class)
class MixinAtWidenedCallTest {
	private static final String OWNER = "net/minecraft/network/protocol/common/custom/CustomPacketPayload";
	private static final String SHORT = "L" + OWNER + ";codec(Ljava/util/List;)Lnet/minecraft/network/codec/StreamCodec;";
	private static final String LONG_DESC = "(Ljava/util/List;Lnet/minecraft/network/protocol/PacketFlow;)"
			+ "Lnet/minecraft/network/codec/StreamCodec;";
	private static final String MOVED = "L" + OWNER + ";codec" + LONG_DESC;

	@Test
	void anInjectionPointIsMovedToTheCallTheCarrierLengthened() {
		ClassNode mixin = mixin("Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;");

		assertEquals(1, MixinAtWidenedCall.widen(mixin, name -> targetClass(LONG_DESC)));
		assertEquals(MOVED, atTarget(mixin));
	}

	@Test void aSingleModifiedArgumentAtAnExplicitIndexSurvivesAppendedParameters() {
		ClassNode mixin = mixin("Lorg/spongepowered/asm/mixin/injection/ModifyArg;");
		MethodNode handler = mixin.methods.getFirst();
		handler.desc = "(Ljava/util/List;)Ljava/util/List;";
		handler.visibleAnnotations.getFirst().values.addAll(List.of("index", 0));
		assertEquals(1, MixinAtWidenedCall.widen(mixin, name -> targetClass(LONG_DESC)));
		assertEquals(MOVED, atTarget(mixin));
	}

	@Test void aModifyArgThatCapturesAllParametersOrInfersItsIndexRemainsUntouched() {
		for (String desc : List.of("(Ljava/util/List;Ljava/lang/Object;)Ljava/util/List;", "(Ljava/util/List;)Z")) {
			ClassNode mixin = mixin("Lorg/spongepowered/asm/mixin/injection/ModifyArg;");
			mixin.methods.getFirst().desc = desc;
			mixin.methods.getFirst().visibleAnnotations.getFirst().values.addAll(List.of("index", 0));
			assertEquals(0, MixinAtWidenedCall.widen(mixin, name -> targetClass(LONG_DESC)));
		}
		ClassNode mixin = mixin("Lorg/spongepowered/asm/mixin/injection/ModifyArg;");
		mixin.methods.getFirst().desc = "(Ljava/util/List;)Ljava/util/List;";
		assertEquals(0, MixinAtWidenedCall.widen(mixin, name -> targetClass(LONG_DESC)));
	}

	@Test void namedSugarLocalKeepsItsScopeWhenOnlyTheCallGainsAnArgument() {
		ClassNode mixin = mixin("Lorg/spongepowered/asm/mixin/injection/ModifyArg;");
		MethodNode handler = mixin.methods.getFirst();
		handler.desc = "(Ljava/util/List;Ljava/lang/Object;)Ljava/util/List;";
		handler.visibleAnnotations.getFirst().values.addAll(List.of("index", 0));
		AnnotationNode local = new AnnotationNode("Lcom/llamalad7/mixinextras/sugar/Local;");
		local.values = new ArrayList<>(List.of("name", List.of("captured")));
		handler.invisibleParameterAnnotations = new List[2];
		handler.invisibleParameterAnnotations[1] = List.of(local);
		ClassNode target = targetClass(LONG_DESC); MethodNode body = target.methods.getFirst();
		var start = new org.objectweb.asm.tree.LabelNode(); var end = new org.objectweb.asm.tree.LabelNode();
		body.instructions.insert(start); body.instructions.add(end);
		body.localVariables = new ArrayList<>(List.of(new org.objectweb.asm.tree.LocalVariableNode("captured", "Ljava/lang/Object;", null, start, end, 2)));
		assertEquals(1, MixinAtWidenedCall.widen(mixin, name -> target));
		for (String name : List.of("missing", "ambiguous")) {
			AnnotationNode point = MixinFit.atNodes(MixinFit.injectorOf(handler)).getFirst();
			point.values.set(point.values.indexOf("target") + 1, SHORT);
			if (name.equals("missing")) body.localVariables.clear();
			else body.localVariables.addAll(List.of(new org.objectweb.asm.tree.LocalVariableNode("captured", "Ljava/lang/Object;", null, start, end, 2),
					new org.objectweb.asm.tree.LocalVariableNode("captured", "Ljava/lang/Object;", null, start, end, 3)));
			assertEquals(0, MixinAtWidenedCall.widen(mixin, ignored -> target));
		}
	}

	@Test void actualFabricTagReplacementKeepsItsBuilderCaptureOnTheExpandedConstructor() throws Exception {
		String configured = System.getProperty("forbric.fabricApi");
		java.nio.file.Path api = configured == null ? TestFixtures.fabricApi() : java.nio.file.Path.of(configured);
		java.nio.file.Path base = TestFixtures.stagedBase();
		TestFixtures.require(Fixture.STAGED, java.nio.file.Files.isRegularFile(api) && java.nio.file.Files.isRegularFile(base), "actual Fabric API and staged game required");
		byte[] bytes = null;
		try (var outer = new java.util.zip.ZipFile(api.toFile())) {
			var module = outer.stream().filter(e -> e.getName().startsWith("META-INF/jars/fabric-data-generation-api-v1-")).findFirst().orElseThrow();
			try (var inner = new java.util.zip.ZipInputStream(outer.getInputStream(module))) {
				for (var entry = inner.getNextEntry(); entry != null; entry = inner.getNextEntry()) {
					if (entry.getName().equals("net/fabricmc/fabric/mixin/datagen/TagsProviderMixin.class")) bytes = inner.readAllBytes();
				}
			}
		}
		assertNotNull(bytes); ClassNode mixin = MixinFit.parse(bytes), target;
		try (var game = new java.util.zip.ZipFile(base.toFile())) {
			target = new ClassNode(); new org.objectweb.asm.ClassReader(game.getInputStream(game.getEntry("net/minecraft/data/tags/TagsProvider.class"))).accept(target, 0);
		}
		assertEquals(1, MixinAtWidenedCall.widen(mixin, ignored -> target));
		MethodNode handler = mixin.methods.stream().filter(m -> m.name.equals("addReplaced")).findFirst().orElseThrow();
		assertTrue(MixinFit.value(MixinFit.atNodes(MixinFit.injectorOf(handler)).getFirst(), "target").toString().contains("Ljava/util/List;ZLjava/util/List;)V"));
	}

	@Test void fixedIndexMustNameAnOriginalArgumentAndGroupsStillDoNotMove() {
		for (int index : List.of(-1, 1)) {
			ClassNode mixin = mixin("Lorg/spongepowered/asm/mixin/injection/ModifyArg;");
			mixin.methods.getFirst().desc = "(Ljava/util/List;)Ljava/util/List;";
			mixin.methods.getFirst().visibleAnnotations.getFirst().values.addAll(List.of("index", index));
			assertEquals(0, MixinAtWidenedCall.widen(mixin, name -> targetClass(LONG_DESC)));
		}
		ClassNode mixin = mixin("Lorg/spongepowered/asm/mixin/injection/ModifyArg;");
		mixin.methods.getFirst().desc = "(Ljava/util/List;)Ljava/util/List;";
		mixin.methods.getFirst().visibleAnnotations.getFirst().values.addAll(List.of("index", 0));
		mixin.methods.getFirst().invisibleAnnotations = List.of(new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Group;"));
		assertEquals(0, MixinAtWidenedCall.widen(mixin, name -> targetClass(LONG_DESC)));
	}

	@Test void actualFabricRegistryListReplacementTargetsTheCurrentFiveArgumentLoader() throws Exception {
		java.nio.file.Path api = TestFixtures.fabricApi();
		java.nio.file.Path base = TestFixtures.stagedBase();
		TestFixtures.require(Fixture.STAGED, java.nio.file.Files.isRegularFile(api) && java.nio.file.Files.isRegularFile(base),
				"actual Fabric API and game inputs required");
		byte[] mixinBytes = null, targetBytes;
		try (java.util.zip.ZipFile outer = new java.util.zip.ZipFile(api.toFile())) {
			var module = outer.stream().filter(e -> e.getName().startsWith("META-INF/jars/fabric-registry-sync-v0-")).findFirst().orElseThrow();
			try (var inner = new java.util.zip.ZipInputStream(outer.getInputStream(module))) {
				for (java.util.zip.ZipEntry e; (e = inner.getNextEntry()) != null;) {
					if (e.getName().equals("net/fabricmc/fabric/mixin/registry/sync/WorldLoaderMixin.class")) { mixinBytes = inner.readAllBytes(); break; }
				}
			}
		}
		try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(base.toFile())) {
			targetBytes = zip.getInputStream(zip.getEntry("net/minecraft/server/WorldLoader.class")).readAllBytes();
		}
		org.junit.jupiter.api.Assertions.assertNotNull(mixinBytes);
		ClassNode target = MixinFit.parse(targetBytes), mixin = MixinFit.parse(mixinBytes);
		assertEquals(1, MixinAtWidenedCall.widen(mixin, name -> target));
		MethodNode handler = mixin.methods.stream().filter(m -> m.name.equals("modifyLoadedEntries")).findFirst().orElseThrow();
		AnnotationNode at = MixinFit.atNodes(MixinFit.injectorOf(handler)).getFirst();
		String member = (String) MixinFit.value(at, "target");
		org.junit.jupiter.api.Assertions.assertTrue(member.contains("Ljava/util/concurrent/Executor;Ljava/util/List;)Ljava/util/concurrent/CompletableFuture;"), member);
	}

	/**
	 * The restriction. {@code @WrapOperation}'s handler takes the call's own arguments, so a longer call means a
	 * handler Mixin rejects — the mixin stops applying entirely, which is worse than the point not matching. This rule
	 * never moves a wrap of a call by itself: MixinWrapOperationShim binds a well-shaped one with a wrapper, and this
	 * handler is not one.
	 */
	@Test
	void anInjectorWhoseHandlerMirrorsTheCallIsLeftAlone() {
		ClassNode mixin = mixin("Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;");

		assertEquals(0, MixinAtWidenedCall.widen(mixin, name -> targetClass(LONG_DESC)));
		assertEquals(SHORT, atTarget(mixin));
	}

	/** The named call really being there is the ordinary case, and it must never be rewritten. */
	@Test
	void aPointThatAlreadyResolvesIsNotMoved() {
		ClassNode mixin = mixin("Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;");

		assertEquals(0, MixinAtWidenedCall.widen(mixin,
				name -> targetClass("(Ljava/util/List;)Lnet/minecraft/network/codec/StreamCodec;")));
		assertEquals(SHORT, atTarget(mixin));
	}

	@Test
	void aDifferentReturnTypeIsADifferentMethod() {
		assertNull(MixinAtWidenedCall.widenedIn(
				body("(Ljava/util/List;Lnet/minecraft/network/protocol/PacketFlow;)Ljava/lang/Object;"), SHORT));
	}

	@Test
	void theNamedParametersMustBeAPrefix() {
		assertNull(MixinAtWidenedCall.widenedIn(
				body("(Ljava/lang/String;Ljava/util/List;)Lnet/minecraft/network/codec/StreamCodec;"), SHORT));
	}

	@Test
	void theSwitchLeavesEveryPointAsCompiled() {
		String previous = System.getProperty(MixinAtWidenedCall.PROPERTY);
		System.setProperty(MixinAtWidenedCall.PROPERTY, "off");
		try {
			ClassNode mixin = mixin("Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;");
			assertEquals(0, MixinAtWidenedCall.widen(mixin, name -> targetClass(LONG_DESC)));
			assertEquals(SHORT, atTarget(mixin));
		} finally {
			if (previous == null) System.clearProperty(MixinAtWidenedCall.PROPERTY);
			else System.setProperty(MixinAtWidenedCall.PROPERTY, previous);
		}
	}

	/**
	 * A callback group is the mod's own statement that some of its alternatives are MEANT to miss — they are the
	 * shapes other game versions have. Iris paid for this one: moving one member of a {@code max=1} group made two
	 * match, the group's check failed, and its whole LevelRenderer mixin — every shader hook in it — went with it.
	 */
	@Test
	void aHandlerInACallbackGroupIsLeftAlone() {
		ClassNode mixin = mixin("Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;");
		mixin.methods.get(0).visibleAnnotations.add(
				new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Group;"));

		assertEquals(0, MixinAtWidenedCall.widen(mixin, name -> targetClass(LONG_DESC)));
		assertEquals(SHORT, atTarget(mixin));
	}

	/** A mixin with one injector of {@code injectorDesc}, selecting {@code <clinit>}, pointed at the short call. */
	private static ClassNode mixin(String injectorDesc) {
		ClassNode mixin = new ClassNode();
		mixin.name = "com/example/SomeMixin";
		mixin.version = Opcodes.V21;

		AnnotationNode target = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		target.values = new ArrayList<>(List.of("value",
				new ArrayList<>(List.of(Type.getObjectType("net/example/Target")))));
		mixin.invisibleAnnotations = new ArrayList<>(List.of(target));

		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new ArrayList<>(List.of("value", "INVOKE", "target", SHORT));
		AnnotationNode injector = new AnnotationNode(injectorDesc);
		injector.values = new ArrayList<>(List.of("method", new ArrayList<>(List.of("<clinit>")), "at", at));

		MethodNode handler = new MethodNode(Opcodes.ACC_PRIVATE, "handler", "()V", null, null);
		handler.visibleAnnotations = new ArrayList<>(List.of(injector));
		mixin.methods = new ArrayList<>(List.of(handler));
		return mixin;
	}

	private static final String PARTICLE_NEW = "(Lnet/minecraft/core/particles/ParticleType;Lnet/minecraft/world/level/block/state/BlockState;)"
			+ "Lnet/minecraft/core/particles/BlockParticleOption;";
	private static final String PARTICLE_WIDE = "(Lnet/minecraft/core/particles/ParticleType;Lnet/minecraft/world/level/block/state/BlockState;"
			+ "Lnet/minecraft/core/BlockPos;)Lnet/minecraft/core/particles/BlockParticleOption;";

	/** fabric-particles puts the ground block on sprint and landing dust; NeoForge builds that dust with the position appended. */
	@Test void fabricParticlesDustFollowsNeoForgesPositionedConstructor() throws Exception {
		for (String[] pair : new String[][] {{"EntityMixin", "net/minecraft/world/entity/Entity"}, {"LivingEntityMixin", "net/minecraft/world/entity/LivingEntity"}}) {
			System.clearProperty(MixinAtWidenedCall.NEW_PROPERTY);
			ClassNode mixin = StagedFabricMixinFixture.mixin("fabric-particles-v1", "net/fabricmc/fabric/mixin/particle/" + pair[0]);
			ClassNode merged = StagedFabricMixinFixture.game(pair[1], false);
			assertEquals(PARTICLE_NEW, MixinFit.value(StagedFabricMixinFixture.at(mixin, "modifyBlockStateParticleOption"), "target"), "premise");
			assertEquals(1, MixinAtWidenedCall.widen(mixin, name -> merged), pair[0]);
			assertEquals(PARTICLE_WIDE, MixinFit.value(StagedFabricMixinFixture.at(mixin, "modifyBlockStateParticleOption"), "target"));
			assertEquals(0, MixinAtWidenedCall.widen(mixin, name -> merged), "a second pass changes nothing");
			ClassNode vanilla = StagedFabricMixinFixture.game(pair[1], true);
			ClassNode fresh = StagedFabricMixinFixture.mixin("fabric-particles-v1", "net/fabricmc/fabric/mixin/particle/" + pair[0]);
			assertEquals(0, MixinAtWidenedCall.widen(fresh, name -> vanilla), "vanilla builds the named constructor");
			System.setProperty(MixinAtWidenedCall.NEW_PROPERTY, "off");
			ClassNode off = StagedFabricMixinFixture.mixin("fabric-particles-v1", "net/fabricmc/fabric/mixin/particle/" + pair[0]);
			assertEquals(0, MixinAtWidenedCall.widen(off, name -> merged), "the NEW switch");
			System.clearProperty(MixinAtWidenedCall.NEW_PROPERTY);
		}
	}

	/** Fabric's own ServerPlayer landing burst still builds the two-argument option: its point is left as written. */
	@Test void aNamedConstructorThatIsBuiltIsNotMoved() throws Exception {
		ClassNode mixin = StagedFabricMixinFixture.mixin("fabric-particles-v1", "net/fabricmc/fabric/mixin/particle/ServerPlayerMixin");
		ClassNode merged = StagedFabricMixinFixture.game("net/minecraft/server/level/ServerPlayer", false);
		assertEquals(0, MixinAtWidenedCall.widen(mixin, name -> merged));
	}

	/** A construction nested in another's arguments pairs with its own init; two widened forms are ambiguous. */
	@Test void nestedConstructionsPairAndTwoWidenedFormsDecline() {
		String t = "p/T";
		MethodNode body = new MethodNode(Opcodes.ACC_STATIC, "m", "()V", null, null);
		body.instructions.add(new TypeInsnNode(Opcodes.NEW, "p/Outer"));
		body.instructions.add(new InsnNode(Opcodes.DUP));
		body.instructions.add(new TypeInsnNode(Opcodes.NEW, t));
		body.instructions.add(new InsnNode(Opcodes.DUP));
		body.instructions.add(new InsnNode(Opcodes.ICONST_1));
		body.instructions.add(new InsnNode(Opcodes.ICONST_2));
		body.instructions.add(new InsnNode(Opcodes.ICONST_3));
		body.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, t, "<init>", "(III)V", false));
		body.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "p/Outer", "<init>", "(Lp/T;)V", false));
		body.instructions.add(new InsnNode(Opcodes.RETURN));
		assertEquals("(III)Lp/T;", MixinAtWidenedCall.widenedNewIn(body, "(II)Lp/T;"));
		body.instructions.insertBefore(body.instructions.getLast(), new TypeInsnNode(Opcodes.NEW, t));
		body.instructions.insertBefore(body.instructions.getLast(), new InsnNode(Opcodes.DUP));
		body.instructions.insertBefore(body.instructions.getLast(), new InsnNode(Opcodes.ICONST_1));
		body.instructions.insertBefore(body.instructions.getLast(), new InsnNode(Opcodes.ICONST_2));
		body.instructions.insertBefore(body.instructions.getLast(), new InsnNode(Opcodes.LCONST_0));
		body.instructions.insertBefore(body.instructions.getLast(), new MethodInsnNode(Opcodes.INVOKESPECIAL, t, "<init>", "(IIJ)V", false));
		assertNull(MixinAtWidenedCall.widenedNewIn(body, "(II)Lp/T;"), "two widened constructors");
		assertNull(MixinAtWidenedCall.widenedNewIn(body, "Lp/T;"), "a class-name NEW target is not a constructor");
	}

	/** MixinFit judges the particle NEW anchors as the rewrite does: fit on the staged base, named when switched off. */
	@Test void theVerdictAgreesWithTheRewrite() throws Exception {
		byte[] mixin = StagedFabricMixinFixture.bytes(StagedFabricMixinFixture.mixin("fabric-particles-v1", "net/fabricmc/fabric/mixin/particle/EntityMixin"));
		byte[] entity = StagedFabricMixinFixture.bytes(StagedFabricMixinFixture.game("net/minecraft/world/entity/Entity", false));
		java.util.function.Function<String, byte[]> resolver = name -> name.equals("net/minecraft/world/entity/Entity.class") ? entity : null;
		MixinFit.Result fit = MixinFit.evaluate(mixin, resolver);
		assertEquals(MixinFit.Verdict.FIT, fit.verdict(), fit.toString());
		org.junit.jupiter.api.Assertions.assertTrue(fit.total() > 0, "the target was judged: " + fit);
		System.setProperty(MixinAtWidenedCall.NEW_PROPERTY, "off");
		try {
			MixinFit.Result off = MixinFit.evaluate(mixin, resolver);
			assertEquals(MixinFit.Verdict.PARTIAL, off.verdict(), off.toString());
			assertEquals(1, off.unresolved().stream().filter(u -> u.contains("names the 2-arg constructor, the call site constructs with 3")).count(),
					off.unresolved().toString());
		} finally {
			System.clearProperty(MixinAtWidenedCall.NEW_PROPERTY);
		}
	}

	/**
	 * For every injector kind, MixinFit calls the widened INVOKE point resolved exactly when the rewrite will move it.
	 * It used to call it resolved for ANY kind, so a @Redirect or @WrapOperation read FIT while nothing would ever
	 * attach it.
	 */
	@Test void theInvokeVerdictAgreesWithTheRewriteForEveryInjector() throws Exception {
		String[][] kinds = {
				{ "Lorg/spongepowered/asm/mixin/injection/Inject;", "()V", null },
				{ "Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;", "()V", null },
				{ "Lorg/spongepowered/asm/mixin/injection/Redirect;", "(Ljava/util/List;)Lnet/minecraft/network/codec/StreamCodec;", null },
				{ "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;", "()V", null },
				{ "Lorg/spongepowered/asm/mixin/injection/ModifyArgs;", "()V", null },
				{ "Lcom/llamalad7/mixinextras/injector/WrapWithCondition;", "()V", null },
				{ "Lorg/spongepowered/asm/mixin/injection/ModifyArg;", "(Ljava/util/List;)Ljava/util/List;", null },
				{ "Lorg/spongepowered/asm/mixin/injection/ModifyArg;", "(Ljava/util/List;)Ljava/util/List;", "index" } };
		int moved = 0;
		for (String[] kind : kinds) {
			ClassNode mixin = mixin(kind[0]);
			mixin.methods.getFirst().desc = kind[1];
			if ("index".equals(kind[2])) mixin.methods.getFirst().visibleAnnotations.getFirst().values.addAll(List.of("index", 0));
			if ("group".equals(kind[2])) mixin.methods.getFirst().visibleAnnotations.add(new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Group;"));
			byte[] target = bytes(targetClass(LONG_DESC));
			MixinFit.Result verdict = MixinFit.evaluate(bytes(mixin), name -> name.equals("net/example/Target.class") ? target : null);
			int widened = MixinAtWidenedCall.widen(mixin, name -> targetClass(LONG_DESC));
			moved += widened;
			assertEquals(widened == 1 ? MixinFit.Verdict.FIT : MixinFit.Verdict.PARTIAL, verdict.verdict(),
					java.util.Arrays.toString(kind) + ": " + verdict.reason());
		}
		assertEquals(3, moved, "@Inject, @ModifyExpressionValue and the fixed-index @ModifyArg");

		// The switch: a widened call reads as resolved for any kind again, the @Redirect included.
		System.setProperty(MixinFit.ANCHOR_MOVERS_PROPERTY, "off");
		try {
			ClassNode redirect = mixin("Lorg/spongepowered/asm/mixin/injection/Redirect;");
			redirect.methods.getFirst().desc = "(Ljava/util/List;)Lnet/minecraft/network/codec/StreamCodec;";
			byte[] target = bytes(targetClass(LONG_DESC));
			assertEquals(MixinFit.Verdict.FIT, MixinFit.evaluate(bytes(redirect), name -> name.equals("net/example/Target.class") ? target : null).verdict());
		} finally {
			System.clearProperty(MixinFit.ANCHOR_MOVERS_PROPERTY);
		}
	}

	/**
	 * A @Group alternative is never moved, and is still judged by whether its call is there in widened form: Iris's
	 * addMainPass group names vanilla's six-argument call beside NeoForge's seven-argument one, and the group — not
	 * that one point — has to hit. Judged by the rewrite, the satisfied group would read as a miss.
	 */
	@Test void aGroupAlternativeOnAWidenedCallIsJudgedAsAnAlternative() throws Exception {
		ClassNode mixin = mixin("Lorg/spongepowered/asm/mixin/injection/Inject;");
		mixin.methods.getFirst().visibleAnnotations.add(new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Group;"));
		byte[] target = bytes(targetClass(LONG_DESC));
		assertEquals(MixinFit.Verdict.FIT, MixinFit.evaluate(bytes(mixin), name -> name.equals("net/example/Target.class") ? target : null).verdict());
		assertEquals(0, MixinAtWidenedCall.widen(mixin, name -> targetClass(LONG_DESC)), "and it is not moved");
	}

	/**
	 * creativecore's shape: a @Redirect of RegistryFriendlyByteBuf.decorator(RegistryAccess), which NeoForge's
	 * configuration listener calls with a ConnectionType appended. A static call on a REDIRECTABLE row: the point moves to
	 * the widened call and the handler is wrapped to take its arguments, so the verdict reads FIT. Before the row it read
	 * PARTIAL and the required redirect stopped a strict launch; -Dforbric.mixinAtWidenRedirect=off is that, still.
	 */
	@Test void aRedirectOfAReviewedWidenedStaticCallMovesThroughAWrapper() {
		byte[] targetBytes = bytes(listener());
		MixinFit.Result verdict = MixinFit.evaluate(bytes(creativecoreShaped()), name -> name.equals(LISTENER + ".class") ? targetBytes : null);
		assertEquals(MixinFit.Verdict.FIT, verdict.verdict(), verdict.reason());
		ClassNode mixin = creativecoreShaped();
		assertEquals(1, MixinAtWidenedCall.widen(mixin, name -> listener()));
		MethodNode outer = mixin.methods.stream().filter(m -> m.name.equals("handleConfigurationFinished")).findFirst().orElseThrow();
		assertEquals("(Lnet/minecraft/core/RegistryAccess;Lnet/neoforged/neoforge/network/connection/ConnectionType;)"
				+ "Ljava/util/function/Function;", outer.desc, "the wrapper takes the widened call's arguments");
		assertEquals(DECORATOR_WIDE, MixinFit.value(MixinFit.atNodes(MixinFit.injectorOf(outer)).getFirst(), "target"));
		String aside = MixinHandlerShim.asideName(mixin.name, "handleConfigurationFinished", MixinAtWidenedCall.REDIRECT_SUFFIX);
		MethodNode inner = mixin.methods.stream().filter(m -> m.name.equals(aside)).findFirst().orElseThrow();
		assertEquals("(Lnet/minecraft/core/RegistryAccess;)Ljava/util/function/Function;", inner.desc);
		assertNull(MixinFit.injectorOf(inner), "the original keeps its body and gives its annotation to the wrapper");
	}

	/** RED control: the switch leaves the redirect as compiled, and the verdict says which point is missing. */
	@Test void withTheRedirectRuleOffTheWidenedStaticCallIsPartial() {
		System.setProperty(MixinAtWidenedCall.REDIRECT_PROPERTY, "off");
		try {
			byte[] targetBytes = bytes(listener());
			MixinFit.Result verdict = MixinFit.evaluate(bytes(creativecoreShaped()), name -> name.equals(LISTENER + ".class") ? targetBytes : null);
			assertEquals(MixinFit.Verdict.PARTIAL, verdict.verdict(), verdict.reason());
			assertEquals(List.of("@At(INVOKE) net.minecraft.network.RegistryFriendlyByteBuf.decorator in "
					+ "ServerConfigurationPacketListenerImpl.handleConfigurationFinished"), verdict.unresolved());
			assertEquals(0, MixinAtWidenedCall.widen(creativecoreShaped(), name -> listener()), "and the rewrite agrees: nothing moves");
		} finally {
			System.clearProperty(MixinAtWidenedCall.REDIRECT_PROPERTY);
		}
	}

	/**
	 * Only a reviewed static call: the same redirect onto an instance call (whose overrides it would replace) or onto a
	 * static call no row reviews (whose appended arguments may be the carrier's mechanism) stays as compiled.
	 */
	@Test void anUnreviewedOrInstanceWidenedCallKeepsItsRedirect() {
		ClassNode instance = listener();
		MethodInsnNode call = (MethodInsnNode) instance.methods.getFirst().instructions.get(2);
		call.setOpcode(Opcodes.INVOKEVIRTUAL);
		instance.methods.getFirst().instructions.insert(new InsnNode(Opcodes.ACONST_NULL));
		assertEquals(0, MixinAtWidenedCall.widen(creativecoreShaped(), name -> instance));
		ClassNode unreviewed = listener();
		((MethodInsnNode) unreviewed.methods.getFirst().instructions.get(2)).name = "decorated";
		ClassNode mixin = creativecoreShaped();
		AnnotationNode at = MixinFit.atNodes(MixinFit.injectorOf(mixin.methods.getFirst())).getFirst();
		at.values.set(3, ((String) at.values.get(3)).replace(";decorator(", ";decorated("));
		assertEquals(0, MixinAtWidenedCall.widen(mixin, name -> unreviewed));
	}

	/** Every reviewed row is a static method of the staged base that keeps the vanilla form it widened, both declared. */
	@Test void everyRedirectableRowIsAStaticCallBesideTheVanillaFormItWidened() throws Exception {
		java.nio.file.Path merged = TestFixtures.stagedBase();
		TestFixtures.require(Fixture.STAGED, java.nio.file.Files.isRegularFile(merged), "staged base required");
		java.nio.file.Path vanilla = TestFixtures.vanillaJar();
		TestFixtures.require(Fixture.MC_LIBRARIES, java.nio.file.Files.isRegularFile(vanilla), "vanilla 26.2 required");
		for (MixinAtWidenedCall.Redirectable row : MixinAtWidenedCall.REDIRECTABLE) {
			MixinAtWidenedCall.Member wide = MixinAtWidenedCall.parse(row.member());
			MethodNode widened = declared(merged, wide.owner(), wide.name(), wide.descriptor());
			assertNotNull(widened, row.member() + " is no longer in the staged base: delete its row");
			assertTrue((widened.access & Opcodes.ACC_STATIC) != 0, row.member() + " must be static");
			int forms = 0;
			for (MethodNode form : declaredAll(vanilla, wide.owner())) {
				if (!form.name.equals(wide.name()) || !MixinAtWidenedCall.widens(form.desc, wide.descriptor())) continue;
				forms++;
				assertNotNull(declared(merged, wide.owner(), form.name, form.desc), "the staged base dropped vanilla's " + form.name + form.desc);
			}
			assertEquals(1, forms, "exactly one vanilla form widens to " + row.member());
		}
	}

	private static MethodNode declared(java.nio.file.Path jar, String owner, String name, String desc) throws Exception {
		for (MethodNode m : declaredAll(jar, owner)) if (m.name.equals(name) && m.desc.equals(desc)) return m;
		return null;
	}

	private static List<MethodNode> declaredAll(java.nio.file.Path jar, String owner) throws Exception {
		try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile())) {
			java.util.zip.ZipEntry entry = zip.getEntry(owner + ".class");
			if (entry == null) return List.of();
			return MixinFit.parse(zip.getInputStream(entry).readAllBytes()).methods;
		}
	}

	private static final String LISTENER = "net/minecraft/server/network/ServerConfigurationPacketListenerImpl";
	private static final String BUF = "net/minecraft/network/RegistryFriendlyByteBuf";
	private static final String DECORATOR_WIDE = "L" + BUF + ";decorator(Lnet/minecraft/core/RegistryAccess;"
			+ "Lnet/neoforged/neoforge/network/connection/ConnectionType;)Ljava/util/function/Function;";

	/** NeoForge's listener in miniature: handleConfigurationFinished makes the widened static call; another hook resolves. */
	private static ClassNode listener() {
		ClassNode target = new ClassNode();
		target.version = Opcodes.V21;
		target.access = Opcodes.ACC_PUBLIC;
		target.name = LISTENER;
		target.superName = "java/lang/Object";
		MethodNode finished = new MethodNode(Opcodes.ACC_PUBLIC, "handleConfigurationFinished", "()V", null, null);
		finished.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		finished.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		finished.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, BUF, "decorator",
				"(Lnet/minecraft/core/RegistryAccess;Lnet/neoforged/neoforge/network/connection/ConnectionType;)Ljava/util/function/Function;", false));
		finished.instructions.add(new InsnNode(Opcodes.POP));
		finished.instructions.add(new InsnNode(Opcodes.RETURN));
		target.methods = new ArrayList<>(List.of(finished, new MethodNode(Opcodes.ACC_PUBLIC, "startConfiguration", "()V", null, null)));
		target.methods.get(1).instructions.add(new InsnNode(Opcodes.RETURN));
		return target;
	}

	/** creativecore's ServerConfigurationPacketListenerImplMixin, as compiled, beside a hook that resolves. */
	private static ClassNode creativecoreShaped() {
		ClassNode mixin = new ClassNode();
		mixin.version = Opcodes.V21;
		mixin.name = "team/creative/creativecore/mixin/ServerConfigurationPacketListenerImplMixin";
		mixin.superName = "java/lang/Object";
		AnnotationNode type = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		type.values = new ArrayList<>(List.of("value", new ArrayList<>(List.of(Type.getObjectType(LISTENER)))));
		mixin.invisibleAnnotations = new ArrayList<>(List.of(type));
		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new ArrayList<>(List.of("value", "INVOKE", "target",
				"L" + BUF + ";decorator(Lnet/minecraft/core/RegistryAccess;)Ljava/util/function/Function;"));
		AnnotationNode redirect = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Redirect;");
		redirect.values = new ArrayList<>(List.of("method", new ArrayList<>(List.of("handleConfigurationFinished")), "at", at, "require", 1));
		MethodNode handler = new MethodNode(Opcodes.ACC_PRIVATE, "handleConfigurationFinished",
				"(Lnet/minecraft/core/RegistryAccess;)Ljava/util/function/Function;", null, null);
		handler.visibleAnnotations = new ArrayList<>(List.of(redirect));
		AnnotationNode head = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		head.values = new ArrayList<>(List.of("value", "HEAD"));
		AnnotationNode inject = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");
		inject.values = new ArrayList<>(List.of("method", new ArrayList<>(List.of("startConfiguration")), "at", new ArrayList<>(List.of(head))));
		MethodNode other = new MethodNode(Opcodes.ACC_PRIVATE, "onStart", "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, null);
		other.visibleAnnotations = new ArrayList<>(List.of(inject));
		mixin.methods = new ArrayList<>(List.of(handler, other));
		return mixin;
	}

	private static byte[] bytes(ClassNode node) {
		if (node.version == 0) node.version = Opcodes.V21;
		if (node.superName == null) node.superName = "java/lang/Object";
		org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		node.accept(writer);
		return writer.toByteArray();
	}

	/**
	 * A wrap of NEW whose handler is not the named construction's shape — here fabric-particles' value handler under a
	 * {@code @WrapOperation} — has nothing a wrapper could hand the construction's arguments to: never widened.
	 */
	@Test void aConstructorWrapIsNeverWidened() throws Exception {
		ClassNode mixin = StagedFabricMixinFixture.mixin("fabric-particles-v1", "net/fabricmc/fabric/mixin/particle/EntityMixin");
		AnnotationNode injector = MixinFit.injectorOf(StagedFabricMixinFixture.method(mixin, "modifyBlockStateParticleOption"));
		injector.desc = "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
		ClassNode merged = StagedFabricMixinFixture.game("net/minecraft/world/entity/Entity", false);
		assertEquals(0, MixinAtWidenedCall.widen(mixin, name -> merged));
		assertEquals(PARTICLE_NEW, MixinFit.value(StagedFabricMixinFixture.at(mixin, "modifyBlockStateParticleOption"), "target"));
	}

	// ---- The carrier widened two overloads: the owner's declarations say which widened form is whose ----

	private static final String OUTLINE = "p/Outline";
	private static final String EXTRACTOR = "net/example/Extractor";
	private static final String OUTLINE_SHORT = "(Lp/Pos;Z)Lp/Outline;";
	private static final String OUTLINE_SHORT_WIDE = "(Lp/Pos;ZLjava/util/List;)Lp/Outline;";
	private static final String OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";
	private static final String WRAP_OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
	private static final String MODIFY_EXPRESSION_VALUE = "Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;";

	/**
	 * The owner: vanilla's short {@code (Pos, boolean)} and, unless {@code withoutLongVanillaForm}, its long
	 * {@code (Pos, boolean, Shape, Shape)}; and each with the carrier's {@code List} appended.
	 */
	private static ClassNode outline(boolean withoutLongVanillaForm) {
		ClassNode owner = new ClassNode();
		owner.version = Opcodes.V21;
		owner.access = Opcodes.ACC_PUBLIC;
		owner.name = OUTLINE;
		owner.superName = "java/lang/Object";
		owner.methods = new ArrayList<>();
		List<String> forms = new ArrayList<>(List.of("(Lp/Pos;Z)V", "(Lp/Pos;ZLp/Shape;Lp/Shape;)V", "(Lp/Pos;ZLjava/util/List;)V",
				"(Lp/Pos;ZLp/Shape;Lp/Shape;Ljava/util/List;)V"));
		if (withoutLongVanillaForm) forms.remove("(Lp/Pos;ZLp/Shape;Lp/Shape;)V");
		for (String form : forms) {
			MethodNode init = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", form, null, null);
			init.instructions.add(new InsnNode(Opcodes.RETURN));
			owner.methods.add(init);
		}
		return owner;
	}

	/** The carrier's body: both of its constructions in widened forms, the long one first. */
	private static ClassNode extractor() {
		ClassNode target = new ClassNode();
		target.version = Opcodes.V21;
		target.access = Opcodes.ACC_PUBLIC;
		target.name = EXTRACTOR;
		target.superName = "java/lang/Object";
		MethodNode extract = new MethodNode(Opcodes.ACC_PUBLIC, "extract", "()Lp/Outline;", null, null);
		extract.instructions.add(construction("(Lp/Pos;ZLp/Shape;Lp/Shape;Ljava/util/List;)V"));
		extract.instructions.add(new InsnNode(Opcodes.POP));
		extract.instructions.add(construction("(Lp/Pos;ZLjava/util/List;)V"));
		extract.instructions.add(new InsnNode(Opcodes.ARETURN));
		target.methods = new ArrayList<>(List.of(extract));
		return target;
	}

	private static org.objectweb.asm.tree.InsnList construction(String init) {
		org.objectweb.asm.tree.InsnList code = new org.objectweb.asm.tree.InsnList();
		code.add(new TypeInsnNode(Opcodes.NEW, OUTLINE));
		code.add(new InsnNode(Opcodes.DUP));
		for (Type argument : Type.getArgumentTypes(init)) {
			code.add(new InsnNode(argument.getSort() == Type.BOOLEAN ? Opcodes.ICONST_0 : Opcodes.ACONST_NULL));
		}
		code.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, OUTLINE, "<init>", init, false));
		return code;
	}

	/** One handler on {@code extract} with one {@code @At(atValue, atTarget)}, under {@code injectorDesc}. */
	private static ClassNode outlineMixin(String injectorDesc, String handlerDesc, String atValue, String atTarget) {
		ClassNode mixin = new ClassNode();
		mixin.version = Opcodes.V21;
		mixin.name = "com/example/OutlineMixin";
		mixin.superName = "java/lang/Object";
		AnnotationNode type = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		type.values = new ArrayList<>(List.of("value", new ArrayList<>(List.of(Type.getObjectType(EXTRACTOR)))));
		mixin.invisibleAnnotations = new ArrayList<>(List.of(type));
		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new ArrayList<>(List.of("value", atValue, "target", atTarget));
		AnnotationNode injector = new AnnotationNode(injectorDesc);
		injector.values = new ArrayList<>(List.of("method", new ArrayList<>(List.of("extract")), "at", new ArrayList<>(List.of(at))));
		MethodNode handler = new MethodNode(Opcodes.ACC_PRIVATE, "handler", handlerDesc, null, null);
		handler.visibleAnnotations = new ArrayList<>(List.of(injector));
		Type returned = Type.getReturnType(handlerDesc);
		handler.instructions.add(new InsnNode(returned.getSort() == Type.VOID ? Opcodes.RETURN : Opcodes.ACONST_NULL));
		if (returned.getSort() != Type.VOID) handler.instructions.add(new InsnNode(Opcodes.ARETURN));
		mixin.methods = new ArrayList<>(List.of(handler));
		return mixin;
	}

	private static java.util.function.Function<String, ClassNode> outlineBase(boolean withoutLongVanillaForm) {
		return name -> name.equals(OUTLINE) ? outline(withoutLongVanillaForm) : name.equals(EXTRACTOR) ? extractor() : null;
	}

	private static MixinFit.Result outlineVerdict(ClassNode mixin, boolean withoutLongVanillaForm) {
		byte[] owner = bytes(outline(withoutLongVanillaForm)), target = bytes(extractor());
		return MixinFit.evaluate(bytes(mixin), name -> name.equals(OUTLINE + ".class") ? owner : name.equals(EXTRACTOR + ".class") ? target : null);
	}

	private static String outlinePoint(ClassNode mixin) {
		MethodNode carrying = mixin.methods.stream().filter(m -> MixinFit.injectorOf(m) != null).findFirst().orElseThrow();
		return (String) MixinFit.value(MixinFit.atNodes(MixinFit.injectorOf(carrying)).getFirst(), "target");
	}

	/**
	 * The construction behind a block outline: vanilla's short and long forms both gained the carrier's list, and the body
	 * builds both widened forms. By prefix both are the short form widened; the owner declares the long vanilla form, and the
	 * long widened form is that one's. The short point lands on the short widened construction, and reads FIT.
	 */
	@Test void aConstructionWidenedBesideALongerWidenedOverloadIsTheShortFormsWidening() {
		ClassNode mixin = outlineMixin(MODIFY_EXPRESSION_VALUE, "(Lp/Outline;)Lp/Outline;", "NEW", OUTLINE_SHORT);
		MixinFit.Result verdict = outlineVerdict(mixin, false);
		assertEquals(1, MixinAtWidenedCall.widen(mixin, outlineBase(false)));
		assertEquals(OUTLINE_SHORT_WIDE, outlinePoint(mixin));
		assertEquals(MixinFit.Verdict.FIT, verdict.verdict(), verdict.reason());
		assertNull(MixinAtWidenedCall.widenedNewIn(extractor().methods.getFirst(), OUTLINE_SHORT),
				"read off the body alone, without the owner's declarations, the two widened forms stay ambiguous");
	}

	/** Control: an owner that does not declare the long vanilla form says nothing about whose either widened form is. */
	@Test void withoutALongerDeclaredFormTwoWidenedConstructionsStayAmbiguous() {
		ClassNode mixin = outlineMixin(MODIFY_EXPRESSION_VALUE, "(Lp/Outline;)Lp/Outline;", "NEW", OUTLINE_SHORT);
		MixinFit.Result verdict = outlineVerdict(mixin, true);
		assertEquals(0, MixinAtWidenedCall.widen(mixin, outlineBase(true)));
		assertEquals(OUTLINE_SHORT, outlinePoint(mixin));
		assertEquals(MixinFit.Verdict.PARTIAL, verdict.verdict(), verdict.reason());
	}

	private static final String DECORATING_BUF = "p/Buf";
	private static final String DECORATE_SHORT = "L" + DECORATING_BUF + ";decorate(Lp/Access;)Lp/Fn;";

	/** The same for a call: the owner declares {@code decorate(Access)} and {@code decorate(Access, Flags)}, each widened. */
	@Test void aCallWidenedBesideALongerWidenedOverloadIsTheShortFormsWidening() {
		ClassNode buf = new ClassNode();
		buf.version = Opcodes.V21;
		buf.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT;
		buf.name = DECORATING_BUF;
		buf.superName = "java/lang/Object";
		buf.methods = new ArrayList<>();
		for (String form : List.of("(Lp/Access;)Lp/Fn;", "(Lp/Access;Lp/Flags;)Lp/Fn;", "(Lp/Access;Lp/Type;)Lp/Fn;",
				"(Lp/Access;Lp/Flags;Lp/Type;)Lp/Fn;")) {
			MethodNode declared = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "decorate", form, null, null);
			declared.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
			declared.instructions.add(new InsnNode(Opcodes.ARETURN));
			buf.methods.add(declared);
		}
		ClassNode target = new ClassNode();
		target.version = Opcodes.V21;
		target.name = EXTRACTOR;
		target.superName = "java/lang/Object";
		MethodNode extract = new MethodNode(Opcodes.ACC_PUBLIC, "extract", "()V", null, null);
		for (String form : List.of("(Lp/Access;Lp/Flags;Lp/Type;)Lp/Fn;", "(Lp/Access;Lp/Type;)Lp/Fn;")) {
			for (Type argument : Type.getArgumentTypes(form)) extract.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
			extract.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, DECORATING_BUF, "decorate", form, true));
			extract.instructions.add(new InsnNode(Opcodes.POP));
		}
		extract.instructions.add(new InsnNode(Opcodes.RETURN));
		target.methods = new ArrayList<>(List.of(extract));
		ClassNode mixin = outlineMixin("Lorg/spongepowered/asm/mixin/injection/Inject;",
				"(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", "INVOKE", DECORATE_SHORT);
		byte[] bufBytes = bytes(buf), targetBytes = bytes(target);
		MixinFit.Result verdict = MixinFit.evaluate(bytes(mixin),
				name -> name.equals(DECORATING_BUF + ".class") ? bufBytes : name.equals(EXTRACTOR + ".class") ? targetBytes : null);
		assertEquals(1, MixinAtWidenedCall.widen(mixin, name -> name.equals(DECORATING_BUF) ? buf : name.equals(EXTRACTOR) ? target : null));
		assertEquals("L" + DECORATING_BUF + ";decorate(Lp/Access;Lp/Type;)Lp/Fn;", outlinePoint(mixin));
		assertEquals(MixinFit.Verdict.FIT, verdict.verdict(), verdict.reason());
	}

	/**
	 * A {@code @WrapOperation} of the short construction: its handler takes the short form's arguments, so the point moves
	 * only with a wrapper. The handler keeps its name and annotation on a method shaped for the widened construction, whose
	 * {@code @Local} capture moves with it; the original is set aside and is handed the arguments it was written for, with
	 * an {@code Operation} that appends the call site's list ({@code KernelWrapOperations.reordered}).
	 */
	@Test void aConstructionWrapMovesThroughAWrapperThatHandsOnTheAppendedArguments() {
		ClassNode mixin = wrapOfShortOutline();
		MixinFit.Result verdict = outlineVerdict(mixin, false);
		assertEquals(1, MixinAtWidenedCall.widen(mixin, outlineBase(false)));
		MethodNode outer = mixin.methods.stream().filter(m -> m.name.equals("handler")).findFirst().orElseThrow();
		assertEquals("(Lp/Pos;ZLjava/util/List;" + OPERATION + "Lp/State;)Lp/Outline;", outer.desc);
		assertEquals(WRAP_OPERATION, MixinFit.injectorOf(outer).desc);
		assertEquals(OUTLINE_SHORT_WIDE, outlinePoint(mixin));
		assertEquals("Lcom/llamalad7/mixinextras/sugar/Local;", outer.invisibleParameterAnnotations[4].getFirst().desc,
				"the capture moves with its parameter");
		assertTrue(outer.instructions.toArray().length > 0 && java.util.Arrays.stream(outer.instructions.toArray()).anyMatch(insn ->
				insn instanceof MethodInsnNode call && call.name.equals("reordered")), "the Operation is wrapped");
		String aside = MixinHandlerShim.asideName(mixin.name, "handler", MixinHandlerShim.INNER_SUFFIX);
		MethodNode inner = mixin.methods.stream().filter(m -> m.name.equals(aside)).findFirst().orElseThrow();
		assertEquals("(Lp/Pos;Z" + OPERATION + "Lp/State;)Lp/Outline;", inner.desc);
		assertNull(MixinFit.injectorOf(inner), "the original gives its annotation to the wrapper");
		assertEquals(MixinFit.Verdict.FIT, verdict.verdict(), verdict.reason());
		assertEquals(0, MixinAtWidenedCall.widen(mixin, outlineBase(false)), "a second pass changes nothing");
	}

	/**
	 * The wrapper is made only for a handler whose shape is the named construction's: its arguments first, unannotated,
	 * then the Operation, returning the constructed type; one point, no ordinal; and not with the rule switched off.
	 */
	@Test void aConstructionWrapOfAnotherShapeOrSwitchedOffStaysAsCompiled() {
		List<java.util.function.Consumer<ClassNode>> spoilers = List.of(
				mixin -> mixin.methods.getFirst().desc = "(Lp/Pos;Z" + OPERATION + "Lp/State;)Ljava/lang/Object;",
				mixin -> mixin.methods.getFirst().desc = "(Lp/Pos;" + OPERATION + "Lp/State;)Lp/Outline;",
				mixin -> mixin.methods.getFirst().invisibleParameterAnnotations[1] = List.of(new AnnotationNode("Lcom/llamalad7/mixinextras/sugar/Local;")),
				mixin -> MixinFit.atNodes(MixinFit.injectorOf(mixin.methods.getFirst())).getFirst().values.addAll(List.of("ordinal", 0)),
				mixin -> mixin.methods.getFirst().access |= Opcodes.ACC_STATIC);
		for (int i = 0; i < spoilers.size(); i++) {
			ClassNode mixin = wrapOfShortOutline();
			spoilers.get(i).accept(mixin);
			assertEquals(0, MixinAtWidenedCall.widen(mixin, outlineBase(false)), "spoiler " + i);
			assertEquals(OUTLINE_SHORT, outlinePoint(mixin), "spoiler " + i);
		}
		System.setProperty(MixinAtWidenedCall.WRAP_PROPERTY, "off");
		try {
			ClassNode mixin = wrapOfShortOutline();
			MixinFit.Result verdict = outlineVerdict(mixin, false);
			assertEquals(0, MixinAtWidenedCall.widen(mixin, outlineBase(false)));
			assertEquals(MixinFit.Verdict.PARTIAL, verdict.verdict(), verdict.reason());
			assertEquals(1, verdict.unresolved().stream().filter(u -> u.contains("handler wraps a 2-arg constructor")).count(),
					verdict.unresolved().toString());
		} finally {
			System.clearProperty(MixinAtWidenedCall.WRAP_PROPERTY);
		}
	}

	/** {@code (Pos, boolean, Operation, @Local(ordinal = 0) State) -> Outline}, wrapping the short construction. */
	@SuppressWarnings("unchecked")
	private static ClassNode wrapOfShortOutline() {
		ClassNode mixin = outlineMixin(WRAP_OPERATION, "(Lp/Pos;Z" + OPERATION + "Lp/State;)Lp/Outline;", "NEW", OUTLINE_SHORT);
		AnnotationNode local = new AnnotationNode("Lcom/llamalad7/mixinextras/sugar/Local;");
		local.values = new ArrayList<>(List.of("ordinal", 0));
		MethodNode handler = mixin.methods.getFirst();
		handler.invisibleParameterAnnotations = new List[4];
		handler.invisibleParameterAnnotations[3] = new ArrayList<>(List.of(local));
		return mixin;
	}

	/**
	 * A fixed-index {@code @ModifyArg} whose other parameter is a MixinExtras {@code @Share}: a value the target method shares
	 * among its handlers, neither an argument of the call nor a local of the method, so it says nothing about the call and
	 * the point moves as a single-argument handler's does. A {@code @Share} on what is not a reference type, or beside a
	 * {@code @Local}, still keeps the point as compiled.
	 */
	@SuppressWarnings("unchecked")
	@Test void aSharedSugarParameterDoesNotDescribeTheWidenedCall() {
		String shared = "(Ljava/util/List;Lcom/llamalad7/mixinextras/sugar/ref/LocalRef;)Ljava/util/List;";
		AnnotationNode share = new AnnotationNode("Lcom/llamalad7/mixinextras/sugar/Share;");
		share.values = new ArrayList<>(List.of("value", "usedResources"));
		ClassNode mixin = mixin("Lorg/spongepowered/asm/mixin/injection/ModifyArg;");
		MethodNode handler = mixin.methods.getFirst();
		handler.desc = shared;
		handler.visibleAnnotations.getFirst().values.addAll(List.of("index", 0));
		handler.invisibleParameterAnnotations = new List[2];
		handler.invisibleParameterAnnotations[1] = List.of(share);
		assertEquals(1, MixinAtWidenedCall.widen(mixin, name -> targetClass(LONG_DESC)));
		assertEquals(MOVED, atTarget(mixin));

		ClassNode notARef = mixin("Lorg/spongepowered/asm/mixin/injection/ModifyArg;");
		notARef.methods.getFirst().desc = "(Ljava/util/List;Ljava/lang/Object;)Ljava/util/List;";
		notARef.methods.getFirst().visibleAnnotations.getFirst().values.addAll(List.of("index", 0));
		notARef.methods.getFirst().invisibleParameterAnnotations = new List[2];
		notARef.methods.getFirst().invisibleParameterAnnotations[1] = List.of(share);
		assertEquals(0, MixinAtWidenedCall.widen(notARef, name -> targetClass(LONG_DESC)), "@Share on what is no LocalRef");

		ClassNode withLocal = mixin("Lorg/spongepowered/asm/mixin/injection/ModifyArg;");
		withLocal.methods.getFirst().desc = shared;
		withLocal.methods.getFirst().visibleAnnotations.getFirst().values.addAll(List.of("index", 0));
		withLocal.methods.getFirst().invisibleParameterAnnotations = new List[2];
		withLocal.methods.getFirst().invisibleParameterAnnotations[1] = List.of(share, new AnnotationNode("Lcom/llamalad7/mixinextras/sugar/Local;"));
		assertEquals(0, MixinAtWidenedCall.widen(withLocal, name -> targetClass(LONG_DESC)), "@Share beside @Local");
	}

	private static final String BLOCK_OUTLINE = "net/minecraft/client/renderer/state/level/BlockOutlineRenderState";
	private static final String LEVEL_EXTRACTOR = "net/minecraft/client/renderer/extract/LevelExtractor";
	private static final String OUTLINE_ARGS = "Lnet/minecraft/core/BlockPos;ZZLnet/minecraft/world/phys/shapes/VoxelShape;";
	private static final String SHAPES = "Lnet/minecraft/world/phys/shapes/VoxelShape;Lnet/minecraft/world/phys/shapes/VoxelShape;"
			+ "Lnet/minecraft/world/phys/shapes/VoxelShape;";

	/**
	 * The staged base's block outline: the extractor builds the outline state only through the carrier's two widened
	 * constructors, and the state still declares both vanilla forms. A wrap of vanilla's four-argument form, shaped as a
	 * highlight library writes it, lands on the five-argument widened one and reads FIT; a point on the seven-argument
	 * vanilla form still lands on the eight-argument one, as it always did.
	 */
	@SuppressWarnings("unchecked")
	@Test void theStagedOutlineConstructionsEachMoveToTheirOwnWidenedForm() throws Exception {
		ClassNode extractor = StagedFabricMixinFixture.game(LEVEL_EXTRACTOR, false);
		ClassNode state = StagedFabricMixinFixture.game(BLOCK_OUTLINE, false);
		java.util.function.Function<String, ClassNode> base = name -> name.equals(LEVEL_EXTRACTOR) ? extractor
				: name.equals(BLOCK_OUTLINE) ? state : null;
		java.util.function.Function<String, byte[]> resolver = name -> name.equals(LEVEL_EXTRACTOR + ".class")
				? StagedFabricMixinFixture.bytes(extractor) : name.equals(BLOCK_OUTLINE + ".class") ? StagedFabricMixinFixture.bytes(state) : null;

		ClassNode wrap = stagedOutlineMixin(WRAP_OPERATION, "(" + OUTLINE_ARGS + OPERATION
				+ "Lnet/minecraft/world/level/block/state/BlockState;)L" + BLOCK_OUTLINE + ";", "(" + OUTLINE_ARGS + ")L" + BLOCK_OUTLINE + ";");
		AnnotationNode local = new AnnotationNode("Lcom/llamalad7/mixinextras/sugar/Local;");
		local.values = new ArrayList<>(List.of("ordinal", 0));
		wrap.methods.getFirst().invisibleParameterAnnotations = new List[6];
		wrap.methods.getFirst().invisibleParameterAnnotations[5] = List.of(local);
		MixinFit.Result verdict = MixinFit.evaluate(StagedFabricMixinFixture.bytes(wrap), resolver);
		assertEquals(MixinFit.Verdict.FIT, verdict.verdict(), verdict.reason());
		assertEquals(1, MixinAtWidenedCall.widen(wrap, base));
		assertEquals("(" + OUTLINE_ARGS + "Ljava/util/List;)L" + BLOCK_OUTLINE + ";", outlinePoint(wrap));

		ClassNode longForm = stagedOutlineMixin(MODIFY_EXPRESSION_VALUE, "(L" + BLOCK_OUTLINE + ";)L" + BLOCK_OUTLINE + ";",
				"(" + OUTLINE_ARGS + SHAPES + ")L" + BLOCK_OUTLINE + ";");
		assertEquals(1, MixinAtWidenedCall.widen(longForm, base));
		assertEquals("(" + OUTLINE_ARGS + SHAPES + "Ljava/util/List;)L" + BLOCK_OUTLINE + ";", outlinePoint(longForm));
	}

	// ---- @Redirect of a widened static call whose short form is a constant-appending carrier stub ----

	private static final String HELPER = "p/LangHelper";
	private static final String HELPER_SHORT = "(Ljava/io/InputStream;Ljava/util/function/BiConsumer;)V";
	private static final String HELPER_WIDE = "(Ljava/io/InputStream;Ljava/util/function/BiConsumer;Ljava/util/function/BiConsumer;)V";
	private static final String LOADER = "net/example/LangLoader";

	/**
	 * A {@code @Redirect} of a widened static call not on {@code REDIRECTABLE}, where the short form is a pure
	 * constant-appending stub forwarding to the widened form and the handler calls the short form directly: the point
	 * widens, the aside handler receives the appended parameter at its end (shifting body locals and updating frames)
	 * and forwards it into every short-form call.
	 */
	@Test void aRedirectCallingAConstantAppendingShortFormStubForwardsTheAppendedArguments() throws Exception {
		ClassNode helper = langHelper(false);
		ClassNode loader = langLoader(Opcodes.INVOKESTATIC);
		java.util.function.Function<String, ClassNode> base = name -> name.equals(LOADER) ? loader
				: name.equals(HELPER) ? helper : null;
		byte[] loaderBytes = bytes(loader), helperBytes = bytes(helper);
		java.util.function.Function<String, byte[]> resolver = name -> name.equals(LOADER + ".class") ? loaderBytes
				: name.equals(HELPER + ".class") ? helperBytes : null;

		ClassNode mixin = shortFormRedirectMixin(true);
		MixinFit.Result verdict = MixinFit.evaluate(bytes(mixin), resolver);
		assertEquals(MixinFit.Verdict.FIT, verdict.verdict(), verdict.reason());

		assertEquals(1, MixinAtWidenedCall.widen(mixin, base));
		MethodNode outer = mixin.methods.stream().filter(m -> m.name.equals("onLoad")).findFirst().orElseThrow();
		assertEquals("L" + HELPER + ";load" + HELPER_WIDE,
				MixinFit.value(MixinFit.atNodes(MixinFit.injectorOf(outer)).getFirst(), "target"));
		assertEquals("(Ljava/io/InputStream;Ljava/util/function/BiConsumer;Ljava/util/function/BiConsumer;Ljava/lang/String;)V",
				outer.desc, "outer takes the widened call's arguments plus the trailing capture");
		String asideName = MixinHandlerShim.asideName(mixin.name, "onLoad", MixinAtWidenedCall.REDIRECT_SUFFIX);
		MethodNode aside = mixin.methods.stream().filter(m -> m.name.equals(asideName)).findFirst().orElseThrow();
		assertEquals("(Ljava/io/InputStream;Ljava/util/function/BiConsumer;Ljava/lang/String;Ljava/util/function/BiConsumer;)V",
				aside.desc, "aside appends the carrier's extra parameter after the handler's own parameters");
		long wideCalls = java.util.Arrays.stream(aside.instructions.toArray())
				.filter(i -> i instanceof MethodInsnNode m && m.owner.equals(HELPER) && m.name.equals("load") && m.desc.equals(HELPER_WIDE))
				.count();
		long shortCalls = java.util.Arrays.stream(aside.instructions.toArray())
				.filter(i -> i instanceof MethodInsnNode m && m.owner.equals(HELPER) && m.name.equals("load") && m.desc.equals(HELPER_SHORT))
				.count();
		assertEquals(2, wideCalls, "both short-form calls inside the handler are rewritten to the widened form");
		assertEquals(0, shortCalls, "no short-form call remains");
		new org.objectweb.asm.tree.analysis.Analyzer<>(new org.objectweb.asm.tree.analysis.BasicVerifier()).analyze(mixin.name, outer);
		new org.objectweb.asm.tree.analysis.Analyzer<>(new org.objectweb.asm.tree.analysis.BasicVerifier()).analyze(mixin.name, aside);
		assertEquals(0, MixinAtWidenedCall.widen(mixin, base), "a second pass is a no-op");

		System.setProperty(MixinAtWidenedCall.SHORT_FORM_REDIRECT_PROPERTY, "off");
		try {
			ClassNode off = shortFormRedirectMixin(true);
			assertEquals(MixinFit.Verdict.PARTIAL, MixinFit.evaluate(bytes(off), resolver).verdict());
			assertEquals(0, MixinAtWidenedCall.widen(off, base), "the switch leaves it as compiled");
		} finally {
			System.clearProperty(MixinAtWidenedCall.SHORT_FORM_REDIRECT_PROPERTY);
		}
	}

	/**
	 * Negative guards for short-form static redirects: a handler that replaces the call without calling the short form,
	 * a short-form stub that computes the appended argument from an input, and an instance call all stay as compiled.
	 */
	@Test void aRedirectWithoutShortFormCallOrConstantStubStaysAsCompiled() {
		ClassNode helper = langHelper(false);
		ClassNode computedHelper = langHelper(true);
		ClassNode loader = langLoader(Opcodes.INVOKESTATIC);
		ClassNode virtualLoader = langLoader(Opcodes.INVOKEVIRTUAL);

		assertEquals(0, MixinAtWidenedCall.widen(shortFormRedirectMixin(false),
				name -> name.equals(LOADER) ? loader : name.equals(HELPER) ? helper : null),
				"a handler that never calls the short form needs a reviewed REDIRECTABLE row");
		assertEquals(0, MixinAtWidenedCall.widen(shortFormRedirectMixin(true),
				name -> name.equals(LOADER) ? loader : name.equals(HELPER) ? computedHelper : null),
				"a short-form stub that computes the appended argument from its inputs is not constant-appending");
		assertEquals(0, MixinAtWidenedCall.widen(shortFormRedirectMixin(true),
				name -> name.equals(LOADER) ? virtualLoader : name.equals(HELPER) ? helper : null),
				"an instance call never moves");
	}

	/**
	 * A short-form redirect whose widened call appends a two-slot {@code long} and whose handler uses body locals with
	 * {@code IINC}, {@code F_CHOP} into parameter slots, and {@code F_FULL}: all body slots shift by 2, frames stay
	 * valid under verification, and the appended {@code long} is forwarded into the widened call.
	 */
	@Test void aShortFormRedirectWithTwoSlotAppendedArgIincAndChopFramesVerifiesCleanly() throws Exception {
		String shortDesc = "(I)V";
		String wideDesc = "(IJ)V";
		ClassNode helper = new ClassNode();
		helper.version = Opcodes.V21;
		helper.access = Opcodes.ACC_PUBLIC;
		helper.name = HELPER;
		helper.superName = "java/lang/Object";
		MethodNode stub = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "load", shortDesc, null, null);
		stub.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ILOAD, 0));
		stub.instructions.add(new InsnNode(Opcodes.LCONST_0));
		stub.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "load", wideDesc, false));
		stub.instructions.add(new InsnNode(Opcodes.RETURN));
		MethodNode body = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "load", wideDesc, null, null);
		body.instructions.add(new InsnNode(Opcodes.RETURN));
		helper.methods = new ArrayList<>(List.of(stub, body));

		ClassNode loader = new ClassNode();
		loader.version = Opcodes.V21;
		loader.access = Opcodes.ACC_PUBLIC;
		loader.name = LOADER;
		loader.superName = "java/lang/Object";
		MethodNode run = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "(I)V", null, null);
		run.instructions.add(new InsnNode(Opcodes.ICONST_1));
		run.instructions.add(new InsnNode(Opcodes.LCONST_1));
		run.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "load", wideDesc, false));
		run.instructions.add(new InsnNode(Opcodes.RETURN));
		loader.methods = new ArrayList<>(List.of(run));

		ClassNode mixin = new ClassNode();
		mixin.version = Opcodes.V21;
		mixin.name = "com/example/TwoSlotShortFormMixin";
		mixin.superName = "java/lang/Object";
		AnnotationNode type = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		type.values = new ArrayList<>(List.of("value", new ArrayList<>(List.of(Type.getObjectType(LOADER)))));
		mixin.invisibleAnnotations = new ArrayList<>(List.of(type));
		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new ArrayList<>(List.of("value", "INVOKE", "target", "L" + HELPER + ";load" + shortDesc));
		AnnotationNode redirect = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Redirect;");
		redirect.values = new ArrayList<>(List.of("method", new ArrayList<>(List.of("run(I)V")), "at", at));
		MethodNode handler = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "onLoad", "(II)V", null, null);
		handler.visibleAnnotations = new ArrayList<>(List.of(redirect));
		org.objectweb.asm.tree.LabelNode skip = new org.objectweb.asm.tree.LabelNode();
		org.objectweb.asm.tree.LabelNode done = new org.objectweb.asm.tree.LabelNode();
		handler.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ILOAD, 0));
		handler.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ISTORE, 2)); // body local at slot 2
		handler.instructions.add(new org.objectweb.asm.tree.IincInsnNode(2, 1));
		handler.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ILOAD, 1));
		handler.instructions.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.IFEQ, skip));
		handler.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ILOAD, 2));
		handler.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "load", shortDesc, false));
		handler.instructions.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.GOTO, done));
		handler.instructions.add(skip);
		// F_CHOP(1) from [INT, INT] chops the second parameter — must convert to F_FULL keeping the appended LONG!
		handler.instructions.add(new org.objectweb.asm.tree.FrameNode(Opcodes.F_CHOP, 1, null, 0, null));
		handler.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ILOAD, 0));
		handler.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "load", shortDesc, false));
		handler.instructions.add(done);
		handler.instructions.add(new org.objectweb.asm.tree.FrameNode(Opcodes.F_FULL, 1, new Object[] {Opcodes.INTEGER}, 0, new Object[0]));
		handler.instructions.add(new InsnNode(Opcodes.RETURN));
		handler.maxLocals = 3;
		handler.maxStack = 2;
		mixin.methods = new ArrayList<>(List.of(handler));

		assertEquals(1, MixinAtWidenedCall.widen(mixin, name -> name.equals(LOADER) ? loader : name.equals(HELPER) ? helper : null));
		MethodNode outer = mixin.methods.stream().filter(m -> m.name.equals("onLoad")).findFirst().orElseThrow();
		assertEquals("(IJI)V", outer.desc);
		String asideName = MixinHandlerShim.asideName(mixin.name, "onLoad", MixinAtWidenedCall.REDIRECT_SUFFIX);
		MethodNode aside = mixin.methods.stream().filter(m -> m.name.equals(asideName)).findFirst().orElseThrow();
		assertEquals("(IIJ)V", aside.desc);
		// Body local slot 2 shifted by 2 -> slot 4 (including IINC).
		assertTrue(java.util.Arrays.stream(aside.instructions.toArray())
				.anyMatch(i -> i instanceof org.objectweb.asm.tree.IincInsnNode inc && inc.var == 4),
				"IINC on body local shifted past two-slot long parameter");
		// Both F_CHOP (into param) and F_FULL kept the appended LONG at slot 2.
		List<org.objectweb.asm.tree.FrameNode> frames = java.util.Arrays.stream(aside.instructions.toArray())
				.filter(org.objectweb.asm.tree.FrameNode.class::isInstance).map(org.objectweb.asm.tree.FrameNode.class::cast).toList();
		assertEquals(2, frames.size());
		for (org.objectweb.asm.tree.FrameNode frame : frames) {
			assertEquals(Opcodes.F_FULL, frame.type);
			assertEquals(List.of(Opcodes.INTEGER, Opcodes.TOP, Opcodes.LONG), frame.local);
		}
		new org.objectweb.asm.tree.analysis.Analyzer<>(new org.objectweb.asm.tree.analysis.BasicVerifier()).analyze(mixin.name, outer);
		new org.objectweb.asm.tree.analysis.Analyzer<>(new org.objectweb.asm.tree.analysis.BasicVerifier()).analyze(mixin.name, aside);
		// Round-trip through ClassWriter(0) without throwing on frame structure.
		assertNotNull(bytes(mixin));
	}

	private static ClassNode langHelper(boolean computedExtra) {
		ClassNode owner = new ClassNode();
		owner.version = Opcodes.V21;
		owner.access = Opcodes.ACC_PUBLIC;
		owner.name = HELPER;
		owner.superName = "java/lang/Object";
		MethodNode stub = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "load", HELPER_SHORT, null, null);
		stub.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
		stub.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
		if (computedExtra) {
			// Computes the 3rd arg from input arg 1 rather than passing a constant.
			stub.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
			stub.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "derive",
					"(Ljava/util/function/BiConsumer;)Ljava/util/function/BiConsumer;", false));
		} else {
			stub.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		}
		stub.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "load", HELPER_WIDE, false));
		stub.instructions.add(new InsnNode(Opcodes.RETURN));
		stub.maxLocals = 2;
		stub.maxStack = 3;
		MethodNode body = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "load", HELPER_WIDE, null, null);
		body.instructions.add(new InsnNode(Opcodes.RETURN));
		body.maxLocals = 3;
		body.maxStack = 0;
		owner.methods = new ArrayList<>(List.of(stub, body));
		return owner;
	}

	private static ClassNode langLoader(int opcode) {
		ClassNode target = new ClassNode();
		target.version = Opcodes.V21;
		target.access = Opcodes.ACC_PUBLIC;
		target.name = LOADER;
		target.superName = "java/lang/Object";
		MethodNode run = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "(Ljava/lang/String;)V", null, null);
		if (opcode != Opcodes.INVOKESTATIC) run.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		run.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		run.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		run.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		run.instructions.add(new MethodInsnNode(opcode, HELPER, "load", HELPER_WIDE, false));
		run.instructions.add(new InsnNode(Opcodes.RETURN));
		run.maxLocals = 1;
		run.maxStack = 4;
		target.methods = new ArrayList<>(List.of(run));
		return target;
	}

	private static ClassNode shortFormRedirectMixin(boolean callsShortForm) {
		ClassNode mixin = new ClassNode();
		mixin.version = Opcodes.V21;
		mixin.name = "com/example/ShortFormRedirectMixin";
		mixin.superName = "java/lang/Object";
		AnnotationNode type = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		type.values = new ArrayList<>(List.of("value", new ArrayList<>(List.of(Type.getObjectType(LOADER)))));
		mixin.invisibleAnnotations = new ArrayList<>(List.of(type));
		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new ArrayList<>(List.of("value", "INVOKE", "target", "L" + HELPER + ";load" + HELPER_SHORT));
		AnnotationNode redirect = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Redirect;");
		redirect.values = new ArrayList<>(List.of("method", new ArrayList<>(List.of("run(Ljava/lang/String;)V")), "at", at));
		MethodNode handler = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "onLoad",
				"(Ljava/io/InputStream;Ljava/util/function/BiConsumer;Ljava/lang/String;)V", null, null);
		handler.visibleAnnotations = new ArrayList<>(List.of(redirect));
		if (callsShortForm) {
			org.objectweb.asm.tree.LabelNode start = new org.objectweb.asm.tree.LabelNode();
			org.objectweb.asm.tree.LabelNode elseBranch = new org.objectweb.asm.tree.LabelNode();
			org.objectweb.asm.tree.LabelNode end = new org.objectweb.asm.tree.LabelNode();
			handler.instructions.add(start);
			// Store a body local in slot 3 (must be shifted to slot 4 when appended param takes slot 3).
			handler.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 2));
			handler.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ASTORE, 3));
			handler.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 3));
			handler.instructions.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.IFNULL, elseBranch));
			handler.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
			handler.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
			handler.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "load", HELPER_SHORT, false));
			handler.instructions.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.GOTO, end));
			handler.instructions.add(elseBranch);
			handler.instructions.add(new org.objectweb.asm.tree.FrameNode(Opcodes.F_APPEND, 1, new Object[] {"java/lang/String"}, 0, null));
			handler.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
			handler.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
			handler.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "load", HELPER_SHORT, false));
			handler.instructions.add(end);
			handler.instructions.add(new org.objectweb.asm.tree.FrameNode(Opcodes.F_SAME, 0, null, 0, null));
			handler.instructions.add(new InsnNode(Opcodes.RETURN));
			handler.localVariables = new ArrayList<>(List.of(
					new org.objectweb.asm.tree.LocalVariableNode("tag", "Ljava/lang/String;", null, start, end, 3)));
			handler.maxLocals = 4;
			handler.maxStack = 2;
		} else {
			handler.instructions.add(new InsnNode(Opcodes.RETURN));
			handler.maxLocals = 3;
			handler.maxStack = 0;
		}
		mixin.methods = new ArrayList<>(List.of(handler));
		return mixin;
	}

	private static ClassNode stagedOutlineMixin(String injectorDesc, String handlerDesc, String atTarget) {
		ClassNode mixin = outlineMixin(injectorDesc, handlerDesc, "NEW", atTarget);
		AnnotationNode type = mixin.invisibleAnnotations.getFirst();
		type.values.set(1, new ArrayList<>(List.of(Type.getObjectType(LEVEL_EXTRACTOR))));
		AnnotationNode injector = MixinFit.injectorOf(mixin.methods.getFirst());
		injector.values.set(1, new ArrayList<>(List.of("extractBlockOutline")));
		return mixin;
	}

	/** A target class whose {@code <clinit>} makes one call to {@code OWNER.codec} with {@code descriptor}. */
	private static ClassNode targetClass(String descriptor) {
		ClassNode target = new ClassNode();
		target.name = "net/example/Target";
		target.methods = new ArrayList<>(List.of(body(descriptor)));
		return target;
	}

	private static MethodNode body(String descriptor) {
		MethodNode clinit = new MethodNode(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
		clinit.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "codec", descriptor, true));
		clinit.instructions.add(new InsnNode(Opcodes.RETURN));
		return clinit;
	}

	private static String atTarget(ClassNode mixin) {
		AnnotationNode injector = mixin.methods.get(0).visibleAnnotations.get(0);
		for (int i = 0; i + 1 < injector.values.size(); i += 2) {
			if ("at".equals(injector.values.get(i)) && injector.values.get(i + 1) instanceof AnnotationNode at) {
				for (int j = 0; j + 1 < at.values.size(); j += 2) {
					if ("target".equals(at.values.get(j))) return (String) at.values.get(j + 1);
				}
			}
		}
		return null;
	}
}
