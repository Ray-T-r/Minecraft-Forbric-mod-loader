/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;
import static net.forbric.kernel.mixin.CallbackSourceFixture.*;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Function;

import net.forbric.api.Ecosystem;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

/**
 * Callbacks inside the lambda vanilla's {@code StructureTemplate.placeEntities} creates for each entity it places, on the
 * staged base, where NeoForge replaced {@code placeEntities} with {@code addEntitiesToWorld} and the lambda went with it:
 * the base declares no {@code lambda$placeEntities$0} at all, only {@code lambda$addEntitiesToWorld$0}, which takes the
 * placement settings where vanilla's took the rotation, the mirror and the finalize flag the settings answer. A handler
 * selecting vanilla's lambda bound nothing, so its whole mixin was left out as unfit (friendsandfoes' structure spawn
 * event, written here as another mod would: any class, any handler name).
 *
 * <p>Moved, it selects the live lambda: a handler that takes none of the lambda's own arguments keeps its body; one that
 * takes them is handed, by a shim in its place, each value the live lambda uses where vanilla's used that argument —
 * {@code settings.getRotation()} for the rotation. Anything not proved stays as compiled: a live lambda whose body is not
 * vanilla's with those substitutions, a getter the placement call does not hand vanilla's method, two handlers at one
 * point, a capture nothing proves, and the switch off.
 */
@ResourceLock("system-properties")
class ReplacedMethodLambdasStagedTest {
	private static final String ST = MixinStructurePlacementAdapter.TARGET;
	private static final String SWITCH = MixinStructurePlacementAdapter.LAMBDAS_PROPERTY;
	private static final String NATIVE_LAMBDA = "lambda$placeEntities$0", LIVE_LAMBDA = "lambda$addEntitiesToWorld$0";
	private static final String SETTINGS = "net/minecraft/world/level/levelgen/structure/templatesystem/StructurePlaceSettings";
	private static final String ROTATION = "Lnet/minecraft/world/level/block/Rotation;", MIRROR = "Lnet/minecraft/world/level/block/Mirror;";
	private static final String VEC3 = "Lnet/minecraft/world/phys/Vec3;", LEVEL = "Lnet/minecraft/world/level/ServerLevelAccessor;";
	private static final String ENTITY = "Lnet/minecraft/world/entity/Entity;", MOB = "Lnet/minecraft/world/entity/Mob;";
	private static final String NATIVE_ARGUMENTS = ROTATION + MIRROR + VEC3 + "Z" + LEVEL + ENTITY;
	private static final String LIVE_ARGUMENTS = "L" + SETTINGS + ";" + VEC3 + LEVEL + ENTITY;
	private static final String NATIVE_DESC = "(" + NATIVE_ARGUMENTS + ")V", LIVE_DESC = "(" + LIVE_ARGUMENTS + ")V";
	private static final String DATA = "Lnet/minecraft/world/entity/SpawnGroupData;";
	private static final String SPAWN_OPERANDS = MOB + LEVEL + "Lnet/minecraft/world/DifficultyInstance;Lnet/minecraft/world/entity/EntitySpawnReason;" + DATA;
	private static final String FINALIZE = "Lnet/minecraft/world/entity/Mob;finalizeSpawn(" + LEVEL
			+ "Lnet/minecraft/world/DifficultyInstance;Lnet/minecraft/world/entity/EntitySpawnReason;" + DATA + ")" + DATA;
	private static final String MODIFY_ARG = "Lorg/spongepowered/asm/mixin/injection/ModifyArg;";
	private static final BiFunction<Ecosystem, String, ClassNode> VANILLA = (family, name) -> CreateInjectionAdaptersTest.nativeTarget(name);

	/** The staged base first: without it every test here is a skip, never a pass or a resolver's failure. */
	@BeforeEach void stagedBase() {
		CarpetMixinAdapterTest.target(ST);
	}

	private static int adapt(ClassNode mixin) {
		return adapt(mixin, CarpetMixinAdapterTest::target, VANILLA);
	}

	private static int adapt(ClassNode mixin, Function<String, ClassNode> targets, BiFunction<Ecosystem, String, ClassNode> references) {
		return MixinStructurePlacementAdapter.adapt(mixin, targets, references);
	}

	private static List<String> selectors(MethodNode handler) {
		return MixinFit.stringList(MixinFit.value(MixinFit.injectorOf(handler), "method"));
	}

	/** {@code return (SpawnGroupData) original.call(mob, level, difficulty, reason, data);}, the operands in slots 0–4 and the operation in 5. */
	private static void passSpawn(org.objectweb.asm.MethodVisitor code) {
		code.visitVarInsn(Opcodes.ALOAD, 5);
		array(code, 0, 1, 2, 3, 4);
		code.visitMethodInsn(Opcodes.INVOKEINTERFACE, "com/llamalad7/mixinextras/injector/wrapoperation/Operation", "call", "([Ljava/lang/Object;)Ljava/lang/Object;", true);
		code.visitTypeInsn(Opcodes.CHECKCAST, "net/minecraft/world/entity/SpawnGroupData");
		code.visitInsn(Opcodes.ARETURN);
	}

	/** A static wrap of the spawn finalization in vanilla's lambda, appending {@code extra} after its operation. */
	private static ClassNode spawnWrap(String mixin, String handler, String selector, String extra) {
		CallbackSourceFixture source = new CallbackSourceFixture(mixin, ST);
		source.handler(handler, "(" + SPAWN_OPERANDS + OPERATION + extra + ")" + DATA, WRAP, "method", List.of(selector),
				"at", List.of(at("INVOKE", FINALIZE))).statik().code(ReplacedMethodLambdasStagedTest::passSpawn);
		return source.build();
	}

	@Test void premiseTheLambdaWentWithItsMethodAndTakesTheSettingsInstead() throws Exception {
		ClassNode live = CarpetMixinAdapterTest.target(ST);
		assertTrue(live.methods.stream().noneMatch(m -> m.name.equals(NATIVE_LAMBDA)), "the base declares no vanilla lambda of that name");
		assertNotNull(MixinPlayerWorldCallbackAdapter.selector(live, LIVE_LAMBDA + LIVE_DESC));
		ClassNode vanilla = CarpetMixinAdapterTest.from(net.forbric.kernel.TestFixtures.Fixture.MC_LIBRARIES, net.forbric.kernel.TestFixtures.vanillaJar(), ST);
		assertNotNull(MixinPlayerWorldCallbackAdapter.selector(vanilla, NATIVE_LAMBDA + NATIVE_DESC));
	}

	@Test void aWrapTakingTheLambdasArgumentsIsHandedWhatTheLiveLambdaUsesInTheirPlace() throws Exception {
		ClassNode mixin = spawnWrap("org/example/camp/mixin/CampSpawnMixin", "camp$spawned", NATIVE_LAMBDA, NATIVE_ARGUMENTS);
		byte[] unadapted = CarpetMixinAdapterTest.bytes(mixin);
		assertEquals(MixinFit.Verdict.UNFIT, MixinFit.evaluate(unadapted, CarpetMixinAdapterTest::staged).verdict(), "premise: as compiled it binds nothing");
		assertEquals(1, adapt(mixin));
		MethodNode shim = MixinPlayerWorldCallbackAdapter.named(mixin, "camp$spawned");
		assertEquals(List.of(LIVE_LAMBDA + LIVE_DESC), selectors(shim));
		assertEquals("(" + SPAWN_OPERANDS + OPERATION + LIVE_ARGUMENTS + ")" + DATA, shim.desc, "the live lambda's arguments follow the operation");
		assertTrue((shim.access & Opcodes.ACC_STATIC) != 0);
		MethodNode aside = mixin.methods.stream().filter(m -> m != shim && m.desc.equals("(" + SPAWN_OPERANDS + OPERATION + NATIVE_ARGUMENTS + ")" + DATA)).findFirst().orElseThrow();
		assertNull(MixinFit.injectorOf(aside), "the mod's own body is set aside, its injector on the shim");
		assertEquals(List.of("getRotation", "getMirror", "shouldFinalizeEntities"), getters(shim), "vanilla's arguments, read off the settings as the live lambda reads them");
		assertTrue(calls(shim, mixin.name, aside.name, aside.desc), "the shim hands them to the mod's body");
		CarpetMixinAdapterTest.verify(mixin);
		assertEquals(MixinFit.Verdict.FIT, MixinFit.evaluate(CarpetMixinAdapterTest.bytes(mixin), CarpetMixinAdapterTest::staged).verdict());
		assertEquals(0, adapt(mixin), "idempotence");
	}

	@Test void anInjectTakingTheLambdasArgumentsIsHandedThemFromTheSettings() throws Exception {
		CallbackSourceFixture source = new CallbackSourceFixture("org/example/camp/mixin/CampHeadMixin", ST);
		source.handler("beforeEntity", "(" + NATIVE_ARGUMENTS + CI + ")V", INJECT, "method", List.of(NATIVE_LAMBDA + NATIVE_DESC),
				"at", List.of(at("HEAD", null))).statik().code(code -> code.visitInsn(Opcodes.RETURN));
		ClassNode mixin = source.build();
		assertEquals(1, adapt(mixin));
		MethodNode shim = MixinPlayerWorldCallbackAdapter.named(mixin, "beforeEntity");
		assertEquals(List.of(LIVE_LAMBDA + LIVE_DESC), selectors(shim));
		assertEquals("(" + LIVE_ARGUMENTS + CI + ")V", shim.desc);
		assertEquals(List.of("getRotation", "getMirror", "shouldFinalizeEntities"), getters(shim));
		CarpetMixinAdapterTest.verify(mixin);
	}

	@Test void anInjectTakingCallbackAndDerivedLocalPutsTheLiveArgumentsBeforeItsCallback() throws Exception {
		CallbackSourceFixture source = new CallbackSourceFixture("org/example/camp/mixin/CampLocalHeadMixin", ST);
		source.handler("headLocal", "(" + CI + ROTATION + ")V", INJECT, "method", List.of(NATIVE_LAMBDA),
				"at", List.of(at("HEAD", null))).statik().local(1, "argsOnly", Boolean.TRUE).code(code -> code.visitInsn(Opcodes.RETURN));
		ClassNode mixin = source.build();
		assertEquals(1, adapt(mixin));
		MethodNode shim = MixinPlayerWorldCallbackAdapter.named(mixin, "headLocal");
		assertEquals(List.of(LIVE_LAMBDA + LIVE_DESC), selectors(shim));
		assertEquals("(" + LIVE_ARGUMENTS + CI + ")V", shim.desc, "live lambda arguments precede CallbackInfo");
		assertEquals(List.of("getRotation"), getters(shim));
		assertNull(shim.invisibleParameterAnnotations, "the derived @Local does not travel onto the shim");
		MethodNode aside = mixin.methods.stream().filter(m -> m != shim && m.desc.equals("(" + CI + ROTATION + ")V")).findFirst().orElseThrow();
		assertNull(MixinFit.injectorOf(aside));
		assertTrue(calls(shim, mixin.name, aside.name, aside.desc));
		CarpetMixinAdapterTest.verify(mixin);
		assertEquals(MixinFit.Verdict.FIT, MixinFit.evaluate(CarpetMixinAdapterTest.bytes(mixin), CarpetMixinAdapterTest::staged).verdict());
		assertEquals(0, adapt(mixin), "idempotence");
	}

	@Test void aModifyArgTakingADerivedLocalStaysAsCompiled() throws Exception {
		CallbackSourceFixture source = new CallbackSourceFixture("org/example/camp/mixin/ArgSpawnMixin", ST);
		source.handler("argLevel", "(" + LEVEL + ROTATION + ")" + LEVEL, MODIFY_ARG, "method", List.of(NATIVE_LAMBDA),
				"at", List.of(at("INVOKE", FINALIZE)), "index", 0).statik().local(1, "argsOnly", Boolean.TRUE)
				.code(code -> { code.visitVarInsn(Opcodes.ALOAD, 0); code.visitInsn(Opcodes.ARETURN); });
		assertUntouched(source.build(), CarpetMixinAdapterTest::target, VANILLA);
	}

	@Test void selfCallsAndMethodHandlesToASetAsideHandlerFollowItsNewName() throws Exception {
		ClassNode mixin = spawnWrap("org/example/camp/mixin/SelfRefSpawnMixin", "camp$spawned", NATIVE_LAMBDA, NATIVE_ARGUMENTS);
		String origDesc = "(" + SPAWN_OPERANDS + OPERATION + NATIVE_ARGUMENTS + ")" + DATA;
		MethodNode helper = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "callOwn", origDesc, null, null);
		helper.visitCode();
		int[] slots = MixinCallbackProofs.slots(helper);
		Type[] params = Type.getArgumentTypes(origDesc);
		for (int i = 0; i < params.length; i++) helper.visitVarInsn(params[i].getOpcode(Opcodes.ILOAD), slots[i]);
		helper.visitMethodInsn(Opcodes.INVOKESTATIC, mixin.name, "camp$spawned", origDesc, false);
		helper.visitLdcInsn(new org.objectweb.asm.Handle(Opcodes.H_INVOKESTATIC, mixin.name, "camp$spawned", origDesc, false));
		helper.visitInsn(Opcodes.POP);
		helper.visitInsn(Opcodes.ARETURN);
		helper.visitMaxs(16, 16);
		helper.visitEnd();
		mixin.methods.add(helper);
		assertEquals(1, adapt(mixin));
		MethodNode shim = MixinPlayerWorldCallbackAdapter.named(mixin, "camp$spawned");
		MethodNode aside = mixin.methods.stream().filter(m -> m != shim && m != helper && m.desc.equals(origDesc)).findFirst().orElseThrow();
		assertTrue(calls(helper, mixin.name, aside.name, origDesc), "direct call inside the mixin follows the set-aside name");
		assertFalse(calls(helper, mixin.name, "camp$spawned", origDesc));
		boolean handleMoved = false;
		for (AbstractInsnNode insn : helper.instructions)
			if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof org.objectweb.asm.Handle h && h.getName().equals(aside.name) && h.getDesc().equals(origDesc))
				handleMoved = true;
		assertTrue(handleMoved, "method handle inside the mixin follows the set-aside name");
		CarpetMixinAdapterTest.verify(mixin);
	}

	@Test void aWrapTakingNoneOfTheLambdasArgumentsOnlyMovesItsSelector() throws Exception {
		ClassNode mixin = spawnWrap("org/example/camp/mixin/PlainSpawnMixin", "plain", NATIVE_LAMBDA, "");
		byte[] body = bodyOf(MixinPlayerWorldCallbackAdapter.named(mixin, "plain"));
		assertEquals(1, adapt(mixin));
		MethodNode handler = MixinPlayerWorldCallbackAdapter.named(mixin, "plain");
		assertEquals(List.of(LIVE_LAMBDA + LIVE_DESC), selectors(handler));
		assertEquals(1, mixin.methods.stream().filter(m -> m.name.startsWith("plain")).count(), "no shim, no aside");
		assertArrayEquals(body, bodyOf(handler));
		CarpetMixinAdapterTest.verify(mixin);
	}

	@Test void aBodyLocalIsReadWhereTheLiveLambdaKeepsTheSameValue() throws Exception {
		for (Object[] discriminator : List.of(new Object[0], new Object[]{"index", 7})) {
			CallbackSourceFixture source = new CallbackSourceFixture("org/example/camp/mixin/MobSpawnMixin", ST);
			source.handler("mobSpawned", "(" + SPAWN_OPERANDS + OPERATION + MOB + ")" + DATA, WRAP, "method", List.of(NATIVE_LAMBDA),
					"at", List.of(at("INVOKE", FINALIZE))).statik().local(6, discriminator).code(ReplacedMethodLambdasStagedTest::passSpawn);
			ClassNode mixin = source.build();
			assertEquals(1, adapt(mixin));
			MethodNode handler = MixinPlayerWorldCallbackAdapter.named(mixin, "mobSpawned");
			assertEquals(List.of(LIVE_LAMBDA + LIVE_DESC), selectors(handler));
			MethodNode live = MixinPlayerWorldCallbackAdapter.selector(CarpetMixinAdapterTest.target(ST), LIVE_LAMBDA + LIVE_DESC);
			int point = live.instructions.indexOf(MixinPlayerWorldCallbackAdapter.first(live, FINALIZE));
			AnnotationNode local = handler.invisibleParameterAnnotations[6].getFirst();
			assertEquals(5, MixinLocalOriginProof.slot(local, Type.getType(MOB), live, point),
					"vanilla's mob is slot 7, the live lambda's slot 5: both the entity cast to a mob " + List.of(discriminator));
			CarpetMixinAdapterTest.verify(mixin);
		}
	}

	@Test void aLiveLambdaThatIsNotVanillasWithTheSettingsReadInIsLeftAlone() throws Exception {
		Function<String, ClassNode> changed = name -> {
			ClassNode node = CarpetMixinAdapterTest.target(name);
			if (ST.equals(name)) for (AbstractInsnNode instruction : MixinPlayerWorldCallbackAdapter.selector(node, LIVE_LAMBDA + LIVE_DESC).instructions)
				if (instruction instanceof FieldInsnNode field && field.name.equals("STRUCTURE")) field.name = "SPAWNER";
			return node;
		};
		assertUntouched(spawnWrap("org/example/camp/mixin/OtherSpawnMixin", "other", NATIVE_LAMBDA, NATIVE_ARGUMENTS), changed, VANILLA);
		assertUntouched(spawnWrap("org/example/camp/mixin/OtherPlainMixin", "other", NATIVE_LAMBDA, ""), changed, VANILLA);
	}

	@Test void aGetterThePlacementCallDoesNotHandVanillasMethodIsNotGuessed() throws Exception {
		BiFunction<Ecosystem, String, ClassNode> renamed = (family, name) -> {
			ClassNode node = CreateInjectionAdaptersTest.nativeTarget(name);
			if (node != null && ST.equals(name)) for (MethodNode method : node.methods) if (method.name.equals("placeInWorld"))
				for (AbstractInsnNode instruction : method.instructions)
					if (instruction instanceof MethodInsnNode call && call.owner.equals(SETTINGS) && call.name.equals("getRotation")) call.name = "getRotationAlone";
			return node;
		};
		assertUntouched(spawnWrap("org/example/camp/mixin/PivotSpawnMixin", "pivot", NATIVE_LAMBDA, NATIVE_ARGUMENTS), CarpetMixinAdapterTest::target, renamed);
	}

	@Test void aDirectParameterCaptureThatTheCallsDoNotMatchIsRefused() throws Exception {
		BiFunction<Ecosystem, String, ClassNode> nullLevel = (family, name) -> {
			ClassNode node = CreateInjectionAdaptersTest.nativeTarget(name);
			if (node != null && ST.equals(name)) for (MethodNode method : node.methods) if (method.name.equals("placeInWorld")) {
				MethodInsnNode place = MixinPlayerWorldCallbackAdapter.first(method, "L" + ST + ";" + MixinStructurePlacementAdapter.OLD);
				// Replace the ServerLevelAccessor argument (slot 1) loaded just before placeEntities with null.
				for (AbstractInsnNode cur = place.getPrevious(); cur != null; cur = cur.getPrevious()) {
					if (cur instanceof VarInsnNode load && load.getOpcode() == Opcodes.ALOAD && load.var == 1) {
						method.instructions.set(cur, new InsnNode(Opcodes.ACONST_NULL));
						break;
					}
				}
			}
			return node;
		};
		assertUntouched(spawnWrap("org/example/camp/mixin/NullLevelSpawnMixin", "nullLevel", NATIVE_LAMBDA, NATIVE_ARGUMENTS), CarpetMixinAdapterTest::target, nullLevel);
	}

	@Test void withoutTheClassTheModWasCompiledAgainstNothingIsProved() throws Exception {
		assertUntouched(spawnWrap("org/example/camp/mixin/BlindSpawnMixin", "blind", NATIVE_LAMBDA + NATIVE_DESC, NATIVE_ARGUMENTS),
				CarpetMixinAdapterTest::target, (family, name) -> null);
	}

	@Test void twoWrapsAtOnePointStayAsCompiled() throws Exception {
		CallbackSourceFixture source = new CallbackSourceFixture("org/example/camp/mixin/TwoSpawnMixin", ST);
		for (String name : List.of("first", "second"))
			source.handler(name, "(" + SPAWN_OPERANDS + OPERATION + ")" + DATA, WRAP, "method", List.of(NATIVE_LAMBDA),
					"at", List.of(at("INVOKE", FINALIZE))).statik().code(ReplacedMethodLambdasStagedTest::passSpawn);
		assertUntouched(source.build(), CarpetMixinAdapterTest::target, VANILLA);
	}

	@Test void aBodyLocalBesideADerivedArgumentIsNotGuessed() throws Exception {
		CallbackSourceFixture source = new CallbackSourceFixture("org/example/camp/mixin/MixedSpawnMixin", ST);
		source.handler("mixed", "(" + SPAWN_OPERANDS + OPERATION + NATIVE_ARGUMENTS + MOB + ")" + DATA, WRAP, "method", List.of(NATIVE_LAMBDA),
				"at", List.of(at("INVOKE", FINALIZE))).statik().local(12).code(ReplacedMethodLambdasStagedTest::passSpawn);
		assertUntouched(source.build(), CarpetMixinAdapterTest::target, VANILLA);
	}

	@Test void switchedOffTheLambdaStaysWhereItWasWritten() throws Exception {
		String old = System.setProperty(SWITCH, "off");
		try {
			assertUntouched(spawnWrap("org/example/camp/mixin/OffSpawnMixin", "off", NATIVE_LAMBDA, NATIVE_ARGUMENTS), CarpetMixinAdapterTest::target, VANILLA);
		} finally {
			if (old == null) System.clearProperty(SWITCH); else System.setProperty(SWITCH, old);
		}
	}

	private static void assertUntouched(ClassNode mixin, Function<String, ClassNode> targets, BiFunction<Ecosystem, String, ClassNode> references) {
		byte[] before = CarpetMixinAdapterTest.bytes(mixin);
		assertEquals(0, adapt(mixin, targets, references));
		assertArrayEquals(before, CarpetMixinAdapterTest.bytes(mixin));
	}

	/** The no-argument calls {@code method} makes on the settings, in order. */
	private static List<String> getters(MethodNode method) {
		List<String> out = new ArrayList<>();
		for (AbstractInsnNode instruction : method.instructions)
			if (instruction instanceof MethodInsnNode call && call.owner.equals(SETTINGS) && Type.getArgumentTypes(call.desc).length == 0) out.add(call.name);
		return out;
	}

	private static boolean calls(MethodNode method, String owner, String name, String desc) {
		for (AbstractInsnNode instruction : method.instructions)
			if (instruction instanceof MethodInsnNode call && call.owner.equals(owner) && call.name.equals(name) && call.desc.equals(desc)) return true;
		return false;
	}

	private static byte[] bodyOf(MethodNode method) {
		ClassNode holder = new ClassNode();
		holder.version = Opcodes.V21;
		holder.name = "Holder";
		holder.superName = "java/lang/Object";
		MethodNode copy = new MethodNode(method.access, "body", method.desc, null, null);
		method.instructions.accept(copy);
		holder.methods.add(copy);
		return CarpetMixinAdapterTest.bytes(holder);
	}
}
