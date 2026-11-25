/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.transform;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

/**
 * Delivers late compatibility decisions at a client tick, never inside class loading or a server callback -- and holds a
 * launcher's quick play until the launch's own question, asked at that tick, has been answered.
 *
 * <p>The quick play ({@code --quickPlaySingleplayer}, {@code --quickPlayMultiplayer}, {@code --quickPlayRealms}) reaches
 * the game as one static entry, {@code QuickPlay.connect(Minecraft, QuickPlayVariant, RealmsClient)}, which the game calls
 * the moment it has loaded: before the first tick, so before the prompt could ask anything. Its head now asks {@code
 * KernelCompatibilityPrompts.connectWhenAnswered} first, and returns when that took the connection over. Guarded at the
 * entry rather than at its caller in {@code Gui}: every caller waits, and a mod's own mixin on that call site still
 * finds the call it was written against.
 */
public final class CompatibilityPromptTickInjector implements ClassTransformer {
	private static final String TARGET = "net.minecraft.client.Minecraft";
	private static final String OWNER = "net/forbric/kernel/runtime/KernelCompatibilityPrompts";
	/** The class whose static entry a launcher's quick play goes through. */
	public static final String QUICK_PLAY = "net.minecraft.client.quickplay.QuickPlay";
	private static final String CONNECT = "connect";
	private static final String CONNECT_DESC = "(Lnet/minecraft/client/Minecraft;Lnet/minecraft/client/main/GameConfig$QuickPlayVariant;"
			+ "Lcom/mojang/realmsclient/client/RealmsClient;)V";
	private static final String HOLD = "connectWhenAnswered";
	private static final String HOLD_DESC = CONNECT_DESC.substring(0, CONNECT_DESC.length() - 1) + "Z";

	@Override public String name() { return "forbric-compatibility-prompt-tick"; }
	@Override public AnchorSet anchors() {
		return AnchorSet.of(new AnchorSet.Anchor(TARGET, AnchorSet.Severity.REQUIRED,
				"confirmed failures discovered after startup must reach the client at a safe tick"),
				new AnchorSet.Anchor(QUICK_PLAY, AnchorSet.Severity.REQUIRED,
						"a launcher's quick play would open its world before the game could ask the launch's own question"));
	}

	@Override public byte[] transform(String className, byte[] bytes, TransformContext context) {
		if (bytes == null || bytes.length == 0) return bytes;
		if (TARGET.equals(className)) return tick(bytes);
		if (QUICK_PLAY.equals(className)) return holdQuickPlay(bytes);
		return bytes;
	}

	private static byte[] tick(byte[] bytes) {
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, 0);
		for (MethodNode method : node.methods) {
			if (!"tick".equals(method.name) || !"()V".equals(method.desc)) continue;
			for (AbstractInsnNode insn : method.instructions) {
				if (insn instanceof MethodInsnNode call && OWNER.equals(call.owner) && "tick".equals(call.name)) return bytes;
			}
			InsnList hook = new InsnList();
			hook.add(new VarInsnNode(Opcodes.ALOAD, 0));
			hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "tick", "(Lnet/minecraft/client/Minecraft;)V", false));
			method.instructions.insert(hook);
			method.maxStack = Math.max(method.maxStack, 1);
			ClassWriter writer = new ClassWriter(0);
			node.accept(writer);
			return writer.toByteArray();
		}
		return bytes;
	}

	/**
	 * Whether {@code quickPlay} -- the game's {@link #QUICK_PLAY}, as the boot reads it before any game class loads --
	 * has the entry this transformer guards, so that a launcher's quick play will wait for the launch's question. The
	 * same test {@link #transform} applies; null (the class is absent) is no.
	 */
	public static boolean holdsQuickPlay(ClassNode quickPlay) {
		return quickPlay != null && entry(quickPlay) != null;
	}

	/** The static {@code connect(Minecraft, QuickPlayVariant, RealmsClient)} with a body, or null. */
	private static MethodNode entry(ClassNode node) {
		for (MethodNode method : node.methods) {
			if (CONNECT.equals(method.name) && CONNECT_DESC.equals(method.desc) && (method.access & Opcodes.ACC_STATIC) != 0
					&& method.instructions.size() > 0) {
				return method;
			}
		}
		return null;
	}

	private static byte[] holdQuickPlay(byte[] bytes) {
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, 0);
		MethodNode connect = entry(node);
		if (connect == null) return bytes;
		for (AbstractInsnNode insn : connect.instructions) {
			if (insn instanceof MethodInsnNode call && OWNER.equals(call.owner) && HOLD.equals(call.name)) return bytes;
		}
		LabelNode run = new LabelNode();
		InsnList guard = new InsnList();
		guard.add(new VarInsnNode(Opcodes.ALOAD, 0));
		guard.add(new VarInsnNode(Opcodes.ALOAD, 1));
		guard.add(new VarInsnNode(Opcodes.ALOAD, 2));
		guard.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, HOLD, HOLD_DESC, false));
		guard.add(new JumpInsnNode(Opcodes.IFEQ, run));
		guard.add(new InsnNode(Opcodes.RETURN));
		guard.add(run);
		// The locals the method was entered with and an empty stack. A frame the body already opens with says the same.
		if (!(firstReal(connect) instanceof FrameNode)) guard.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
		connect.instructions.insert(guard);
		connect.maxStack = Math.max(connect.maxStack, 3);
		ClassWriter writer = new ClassWriter(0);
		node.accept(writer);
		return writer.toByteArray();
	}

	/** The method's first node that is neither a label nor a line number. */
	private static AbstractInsnNode firstReal(MethodNode method) {
		AbstractInsnNode node = method.instructions.getFirst();
		while (node instanceof LabelNode || node instanceof LineNumberNode) node = node.getNext();
		return node;
	}
}
