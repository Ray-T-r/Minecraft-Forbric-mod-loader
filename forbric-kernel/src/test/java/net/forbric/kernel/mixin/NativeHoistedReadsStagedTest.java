/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.zip.ZipFile;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import net.forbric.api.Ecosystem;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;

/**
 * {@link NativeHoistedReads} on the game's own bytes: vanilla's {@code PhantomSpawner.tick} as Fabric mods are compiled against
 * it, NeoForge's patched one as the game runs it, and NeoForge's {@code EventHooks.firePlayerSpawnPhantoms} as its jar has it.
 * NeoForge computes the spawn-group size in that hook before any check and reads {@code getPhantomsToSpawn()} where vanilla
 * computes {@code 1 + random.nextInt(difficulty.getDifficulty().getId() + 1)}; its event can also allow the spawn past
 * vanilla's difficulty and rest checks. A moment-only {@code @Inject} on either call of vanilla's expression stands on that
 * read; a handler that reads a local it is not handed (a stripped {@code @Local}) does not.
 */
class NativeHoistedReadsStagedTest {
	private static final String SPAWNER = "net/minecraft/world/level/levelgen/PhantomSpawner";
	private static final String TICK = "(Lnet/minecraft/server/level/ServerLevel;Z)V";
	private static final String HOOK = "net/neoforged/neoforge/event/EventHooks.firePlayerSpawnPhantoms";

	@Test void theMomentInjectorOnVanillasGroupSizeStandsOnNeoForgesReadOfItsEvent() throws Exception {
		for (String call : List.of("getDifficulty", "getId")) {
			Bodies bodies = bodies();
			List<NativeHoistedReads.Read> reads = NativeHoistedReads.of(inject(), handler(4), bodies.nativeOwner, bodies.nativeTick, SPAWNER,
					bodies.tick, bodies.calls(call), bodies.aligned, NativeHoistedReadsStagedTest::carrierClass);
			assertNotNull(reads, call + ": " + NativeHoistedReads.DECLINED.get());
			assertEquals(1, reads.size(), call);
			assertTrue(reads.getFirst().getter() instanceof MethodInsnNode getter && getter.name.equals("getPhantomsToSpawn")
					&& getter.desc.equals("()I"), call + " stands on the event's getter");
			assertEquals(HOOK, reads.getFirst().hook().owner + "." + reads.getFirst().hook().name, call);
		}
	}

	/** A handler in a {@code @Group} is one of the mod's own alternatives and must not be moved onto the read. */
	@Test void aGroupAlternativeIsLeftAsWritten() throws Exception {
		Bodies bodies = bodies();
		MethodNode grouped = handler(4);
		grouped.invisibleAnnotations = List.of(new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Group;"));
		assertNull(NativeHoistedReads.of(inject(), grouped, bodies.nativeOwner, bodies.nativeTick, SPAWNER, bodies.tick,
				bodies.calls("getDifficulty"), bodies.aligned, NativeHoistedReadsStagedTest::carrierClass));
		assertEquals("the injector is one alternative of a @Group", NativeHoistedReads.DECLINED.get());
	}

	/** The same handler with one slot more than its descriptor hands it, never stored: a {@code @Local} MixinExtras took off. */
	@Test void aHandlerReadingAStrippedLocalIsLeftAsWritten() throws Exception {
		Bodies bodies = bodies();
		assertNull(NativeHoistedReads.of(inject(), handler(5), bodies.nativeOwner, bodies.nativeTick, SPAWNER, bodies.tick,
				bodies.calls("getDifficulty"), bodies.aligned, NativeHoistedReadsStagedTest::carrierClass));
		assertEquals("the injector reads more than its target's arguments", NativeHoistedReads.DECLINED.get());
	}

	/** Without NeoForge's hook body the read is not proved to stand for vanilla's call. */
	@Test void withoutTheHooksBodyNothingIsChosen() throws Exception {
		Bodies bodies = bodies();
		assertNull(NativeHoistedReads.of(inject(), handler(4), bodies.nativeOwner, bodies.nativeTick, SPAWNER, bodies.tick,
				bodies.calls("getDifficulty"), bodies.aligned, owner -> null));
		assertEquals("the hook does not make the occurrence", NativeHoistedReads.DECLINED.get());
	}

	private record Bodies(String nativeOwner, MethodNode nativeTick, MethodNode tick, Map<AbstractInsnNode, AbstractInsnNode> aligned) {
		List<AbstractInsnNode> calls(String name) {
			List<AbstractInsnNode> out = new ArrayList<>();
			for (AbstractInsnNode at : nativeTick.instructions) if (at instanceof MethodInsnNode call && call.name.equals(name)) out.add(at);
			assertEquals(1, out.size(), "vanilla's tick makes " + name + " once");
			return out;
		}
	}

	private static Bodies bodies() throws Exception {
		ClassNode nativeClass = NativeCallTestEvidence.staged().apply(Ecosystem.FABRIC, SPAWNER);
		TestFixtures.require(Fixture.MC_LIBRARIES, nativeClass != null, "vanilla's PhantomSpawner as Fabric mods see it");
		ClassNode current = StagedFabricMixinFixture.game(SPAWNER, false);
		MethodNode nativeTick = NativeOccurrencePoint.copy(NativeCallInlining.method(nativeClass, "tick" + TICK));
		MethodNode tick = NativeCallInlining.method(current, "tick" + TICK);
		assertNotNull(tick, "NeoForge's PhantomSpawner.tick");
		for (AbstractInsnNode at : tick.instructions)
			assertFalse(at instanceof MethodInsnNode call && call.name.equals("getDifficulty"), "NeoForge's tick no longer asks the difficulty itself");
		Map<AbstractInsnNode, AbstractInsnNode> aligned = CodeAlignment.align(nativeClass.name, nativeTick, current.name, tick);
		assertNotNull(aligned);
		return new Bodies(nativeClass.name, nativeTick, tick, aligned);
	}

	private static ClassNode carrierClass(String owner) {
		try (ZipFile zip = new ZipFile(TestFixtures.neoCarrier().toFile())) {
			var entry = zip.getEntry(owner + ".class");
			return entry == null ? null : MixinFit.parse(zip.getInputStream(entry).readAllBytes());
		} catch (java.io.IOException unreadable) {
			throw new AssertionError(unreadable);
		}
	}

	private static AnnotationNode inject() {
		AnnotationNode inject = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");
		inject.visit("method", List.of("tick"));
		return inject;
	}

	/** A handler {@code (ServerLevel, boolean, CallbackInfo)V} whose frame has {@code locals} slots, none stored. */
	private static MethodNode handler(int locals) {
		MethodNode handler = new MethodNode(Opcodes.ACC_PRIVATE, "setCooldown",
				"(Lnet/minecraft/server/level/ServerLevel;ZLorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, null);
		handler.instructions.add(new InsnNode(Opcodes.RETURN));
		handler.maxLocals = locals;
		assertEquals(4, Type.getArgumentsAndReturnSizes(handler.desc) >> 2, "this, the level, the flag and the callback");
		return handler;
	}
}
