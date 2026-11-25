/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import net.forbric.api.Ecosystem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

/**
 * A counted loop variable is read as its start and the bound it is tested against, and the bound is read the same way.
 * When the bound is itself counted against the variable (an upper bound raised once by {@code n++} before the loop, as in
 * vanilla's {@code ChorusFlowerBlock.randomTick} and NeoForge's {@code ServerPlayer.doTick}; or two indices closing on
 * each other) each was read through the other without end: a StackOverflowError out of the Mixin prepare step, and the
 * server never started once any mod pointed an {@code @At(INVOKE)} into such a method. A counted value met again while its
 * own bound is being read has no expression through itself.
 */
class NativeCallChangesCountedBoundTest {
	private static final String SINK = "sink";

	/** {@code static void m(Random r, boolean extra) { int n = r.nextInt(4); if (extra) n++; for (int i = 0; i < n; i++) T.sink(i); }} */
	private static MethodNode raisedBound() {
		MethodNode m = new MethodNode(Opcodes.ACC_STATIC, "m", "(Ljava/util/Random;Z)V", null, null);
		InsnList c = m.instructions;
		LabelNode skip = new LabelNode(), head = new LabelNode(), end = new LabelNode();
		c.add(new VarInsnNode(Opcodes.ALOAD, 0));
		c.add(new InsnNode(Opcodes.ICONST_4));
		c.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/util/Random", "nextInt", "(I)I", false));
		c.add(new VarInsnNode(Opcodes.ISTORE, 2));
		c.add(new VarInsnNode(Opcodes.ILOAD, 1));
		c.add(new JumpInsnNode(Opcodes.IFEQ, skip));
		c.add(new IincInsnNode(2, 1));
		c.add(skip);
		c.add(new InsnNode(Opcodes.ICONST_0));
		c.add(new VarInsnNode(Opcodes.ISTORE, 3));
		c.add(head);
		c.add(new VarInsnNode(Opcodes.ILOAD, 3));
		c.add(new VarInsnNode(Opcodes.ILOAD, 2));
		c.add(new JumpInsnNode(Opcodes.IF_ICMPGE, end));
		c.add(new VarInsnNode(Opcodes.ILOAD, 3));
		c.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "t/T", SINK, "(I)V", false));
		c.add(new IincInsnNode(3, 1));
		c.add(new JumpInsnNode(Opcodes.GOTO, head));
		c.add(end);
		c.add(new InsnNode(Opcodes.RETURN));
		m.maxLocals = 4;
		m.maxStack = 2;
		return m;
	}

	/** {@code static void c(int a, int b) { for (int i = a, j = b; i < j; i++, j--) T.sink(i); }} */
	private static MethodNode closing() {
		MethodNode m = new MethodNode(Opcodes.ACC_STATIC, "c", "(II)V", null, null);
		InsnList c = m.instructions;
		LabelNode head = new LabelNode(), end = new LabelNode();
		c.add(new VarInsnNode(Opcodes.ILOAD, 0));
		c.add(new VarInsnNode(Opcodes.ISTORE, 2));
		c.add(new VarInsnNode(Opcodes.ILOAD, 1));
		c.add(new VarInsnNode(Opcodes.ISTORE, 3));
		c.add(head);
		c.add(new VarInsnNode(Opcodes.ILOAD, 2));
		c.add(new VarInsnNode(Opcodes.ILOAD, 3));
		c.add(new JumpInsnNode(Opcodes.IF_ICMPGE, end));
		c.add(new VarInsnNode(Opcodes.ILOAD, 2));
		c.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "t/T", SINK, "(I)V", false));
		c.add(new IincInsnNode(2, 1));
		c.add(new IincInsnNode(3, -1));
		c.add(new JumpInsnNode(Opcodes.GOTO, head));
		c.add(end);
		c.add(new InsnNode(Opcodes.RETURN));
		m.maxLocals = 4;
		m.maxStack = 2;
		return m;
	}

	private static ClassNode owner(String name, MethodNode method) {
		ClassNode owner = new ClassNode();
		owner.name = name;
		owner.superName = "java/lang/Object";
		owner.methods.add(method);
		return owner;
	}

	/** {@code @Mixin(target) class … { @Inject(method = method, at = @At(value = "INVOKE", target = call)) void h(CallbackInfo ci) { } }} */
	private static ClassNode mixin(String name, String target, String method, String call) {
		ClassNode mixin = new ClassNode();
		mixin.name = name;
		mixin.superName = "java/lang/Object";
		AnnotationNode targets = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		targets.values = new ArrayList<>(List.of("value", new ArrayList<>(List.of(Type.getObjectType(target)))));
		mixin.invisibleAnnotations = new ArrayList<>(List.of(targets));
		MethodNode handler = new MethodNode(Opcodes.ACC_PRIVATE, "h", "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, null);
		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new ArrayList<>(List.of("value", "INVOKE", "target", call));
		AnnotationNode inject = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");
		inject.values = new ArrayList<>(List.of("method", new ArrayList<>(List.of(method)), "at", new ArrayList<>(List.of(at))));
		handler.visibleAnnotations = new ArrayList<>(List.of(inject));
		handler.instructions.add(new InsnNode(Opcodes.RETURN));
		mixin.methods.add(handler);
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.NEOFORGE);
		return mixin;
	}

	private static MethodInsnNode call(MethodNode method, String name) {
		for (AbstractInsnNode i : method.instructions) if (i instanceof MethodInsnNode call && call.name.equals(name)) return call;
		throw new AssertionError("no call to " + name);
	}

	private static List<JumpInsnNode> comparisons(MethodNode method) {
		List<JumpInsnNode> result = new ArrayList<>();
		for (AbstractInsnNode i : method.instructions) if (i instanceof JumpInsnNode jump
				&& jump.getOpcode() >= Opcodes.IF_ICMPEQ && jump.getOpcode() <= Opcodes.IF_ICMPLE) result.add(jump);
		return result;
	}

	/** Every way the adapters read a method: each must return, whatever it answers. */
	private static void readsEveryWay(ClassNode owner, MethodNode method, String where) {
		List<Executable> reads = new ArrayList<>();
		reads.add(() -> NativeCallChanges.sites(owner, method));
		reads.add(() -> NativeCallChanges.sites(owner, method, true));
		for (AbstractInsnNode i : method.instructions) if (i instanceof MethodInsnNode call) {
			reads.add(() -> NativeCallChanges.localsAt(owner.name, method, call));
			reads.add(() -> NativeCallChanges.argumentValuesAt(owner, method, call));
			reads.add(() -> NativeCallChanges.context(owner, method, call, Function.identity(), Set.of()));
		}
		for (JumpInsnNode branch : comparisons(method)) reads.add(() -> NativeCallChanges.argumentValuesOfBranch(owner.name, method, branch));
		for (int k = 0; k < reads.size(); k++) assertDoesNotThrow(reads.get(k), where + ", read " + k);
	}

	@Test void aBoundRaisedBeforeTheLoopIsReadWithoutReadingItselfThroughTheCounter() {
		MethodNode m = raisedBound();
		ClassNode owner = owner("t/T", m);
		readsEveryWay(owner, m, "raised bound");
		assertDoesNotThrow(() -> AddedCallOccurrences.adapt(mixin("t/CountedBoundRaised", "t/T", "m", "Lt/T;sink(I)V"), name -> owner,
				(ecosystem, name) -> owner("t/T", raisedBound())));

		MethodInsnNode nextInt = call(m, "nextInt"), sink = call(m, SINK);
		List<NativeCallChanges.Site> plain = NativeCallChanges.sites(owner, m);
		assertTrue(plain.stream().anyMatch(site -> site.call() == nextInt), "the bound's own call still reads: " + plain);

		NativeCallChanges.Site counted = NativeCallChanges.sites(owner, m, true).stream().filter(site -> site.call() == sink).findFirst().orElseThrow();
		JumpInsnNode test = comparisons(m).getFirst();
		IincInsnNode raise = (IincInsnNode) m.instructions.get(6);
		String bound = Arrays.toString(new int[] {m.instructions.indexOf(nextInt), m.instructions.indexOf(raise)});
		assertEquals(List.of(new NativeCallChanges.Expr("iteration", "1:" + test.getOpcode() + ":true",
				List.of(new NativeCallChanges.Expr("constant", Integer.toString(Opcodes.ICONST_0)), new NativeCallChanges.Expr("join", bound)))),
				counted.operands(), "the counter is its start and the bound's producers; the bound does not read through the counter");
	}

	@Test void twoIndicesClosingOnEachOtherAreReadWithoutEnd() {
		MethodNode c = closing();
		ClassNode owner = owner("t/T", c);
		readsEveryWay(owner, c, "closing indices");
		assertDoesNotThrow(() -> AddedCallOccurrences.adapt(mixin("t/CountedBoundClosing", "t/T", "c", "Lt/T;sink(I)V"), name -> owner,
				(ecosystem, name) -> owner("t/T", closing())));
		NativeCallChanges.Site counted = NativeCallChanges.sites(owner, c, true).stream().filter(site -> site.call() == call(c, SINK)).findFirst().orElseThrow();
		assertEquals("iteration", counted.operands().getFirst().kind());
		assertEquals(new NativeCallChanges.Expr("parameter", "0"), counted.operands().getFirst().inputs().getFirst(), "starts at a");
	}

	/**
	 * The game's own two shapes: vanilla's {@code ChorusFlowerBlock.randomTick} ({@code int n = random.nextInt(4); if (…) n++;
	 * for (int i = 0; i < n; i++)}) on both bodies, and NeoForge's {@code ServerPlayer.doTick}, which adds the same shape.
	 * SpringLotus's {@code @Inject} at {@code ServerLevel.setBlock} in {@code randomTick} took the server down this way.
	 */
	@Test void theGamesRaisedBoundLoopsReadAndAnInvokePointIntoThemIsCounted() throws Exception {
		String chorus = "net/minecraft/world/level/block/ChorusFlowerBlock", player = "net/minecraft/server/level/ServerPlayer";
		ClassNode merged = StagedFabricMixinFixture.game(chorus, false), vanilla = StagedFabricMixinFixture.game(chorus, true);
		ClassNode mergedPlayer = StagedFabricMixinFixture.game(player, false);
		readsEveryWay(merged, StagedFabricMixinFixture.method(merged, "randomTick"), "merged ChorusFlowerBlock.randomTick");
		readsEveryWay(merged, StagedFabricMixinFixture.method(merged, "growTreeRecursive"), "merged ChorusFlowerBlock.growTreeRecursive");
		readsEveryWay(vanilla, StagedFabricMixinFixture.method(vanilla, "randomTick"), "vanilla ChorusFlowerBlock.randomTick");
		readsEveryWay(vanilla, StagedFabricMixinFixture.method(vanilla, "growTreeRecursive"), "vanilla ChorusFlowerBlock.growTreeRecursive");
		readsEveryWay(mergedPlayer, StagedFabricMixinFixture.method(mergedPlayer, "doTick"), "merged ServerPlayer.doTick");

		ClassNode mixin = mixin("t/CountedBoundChorusMixin", chorus, "randomTick",
				"Lnet/minecraft/server/level/ServerLevel;setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;I)Z");
		assertDoesNotThrow(() -> AddedCallOccurrences.adapt(mixin, name -> name.equals(chorus) ? merged : null,
				(ecosystem, name) -> name.equals(chorus) ? vanilla : null));
	}
}
