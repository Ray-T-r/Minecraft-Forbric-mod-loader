package net.forbric.kernel.transform;

import java.util.ArrayList;
import java.util.List;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * The item-level twin of {@link TransferCapabilityFallback}: a fallback at NeoForge's "every item provider declined"
 * result of {@code ItemCapability.getCapability(ItemStack, context)}, and nowhere else.
 *
 * <p>That method has two absent results. The first answers an empty stack, which holds nothing in either ecosystem and
 * must stay absent; the second follows the provider loop. They are told apart by what leads to them, not by offsets: a
 * null return that the stack's own {@code isEmpty()} test leads to (falling through its {@code IFEQ}, or jumped to by
 * its {@code IFNE}) is the guard, and every other null return is a decline. Exactly one decline must remain; it becomes
 * {@code ItemTransferBridge.neoFallback(this, stack, context)}. Any other shape is left unchanged, and the REQUIRED
 * anchor reports the miss: a guessed splice could hand a foreign store to an empty stack.
 */
public final class TransferItemCapabilityFallback implements ClassTransformer {
	public static final String TARGET = "net.neoforged.neoforge.capabilities.ItemCapability";
	/** Added to the target once hooked; ItemTransferBridge.install refuses to expose anything without it. */
	public static final String MARKER = "forbric$itemTransferFallback";
	static final String HOOK = "net/forbric/kernel/runtime/transfer/ItemTransferBridge";
	private static final String STACK = "net/minecraft/world/item/ItemStack";
	private static final String DESC = "(L" + STACK + ";Ljava/lang/Object;)Ljava/lang/Object;";
	private static final String HOOK_DESC = "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;";

	@Override public String name() { return "forbric:transfer-item-capability-fallback"; }
	@Override public AnchorSet anchors() {
		return AnchorSet.of(new AnchorSet.Anchor(TARGET, AnchorSet.Severity.REQUIRED,
				"NeoForge cannot see what a Fabric mod's tank, cell, battery or backpack item holds"));
	}
	@Override public byte[] transform(String name, byte[] bytes, TransformContext context) {
		if (!TARGET.equals(name)) return bytes;
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, 0);
		MethodNode method = null;
		for (MethodNode candidate : node.methods) {
			if (candidate.name.equals(MARKER)) return bytes;
			if (candidate.name.equals("getCapability") && candidate.desc.equals(DESC) && (candidate.access & Opcodes.ACC_STATIC) == 0) method = candidate;
		}
		if (method == null) return bytes;
		List<AbstractInsnNode> declines = declines(method);
		if (declines.size() != 1) return bytes;
		AbstractInsnNode absent = declines.getFirst();
		InsnList call = new InsnList();
		for (int local = 0; local <= 2; local++) call.add(new VarInsnNode(Opcodes.ALOAD, local));
		call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "neoFallback", HOOK_DESC, false));
		method.instructions.insertBefore(absent, call);
		method.instructions.remove(absent);
		MethodNode marker = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, MARKER, "()V", null, null);
		marker.visitCode(); marker.visitInsn(Opcodes.RETURN); marker.visitMaxs(0, 0); marker.visitEnd();
		node.methods.add(marker);
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		node.accept(writer);
		return writer.toByteArray();
	}

	/** The method's null returns ({@code ACONST_NULL} straight into {@code ARETURN}), less those the empty-stack test leads to. */
	static List<AbstractInsnNode> declines(MethodNode method) {
		List<AbstractInsnNode> out = new ArrayList<>();
		for (AbstractInsnNode insn : method.instructions) {
			AbstractInsnNode next = real(insn.getNext(), true);
			if (insn.getOpcode() != Opcodes.ACONST_NULL || next == null || next.getOpcode() != Opcodes.ARETURN) continue;
			if (!emptyStackLeadsTo(method, insn)) out.add(insn);
		}
		return out;
	}
	private static boolean emptyStackLeadsTo(MethodNode method, AbstractInsnNode absent) {
		// if (stack.isEmpty()) return null;  compiles to  isEmpty ; IFEQ past ; ACONST_NULL ; ARETURN
		AbstractInsnNode before = real(absent.getPrevious(), false);
		if (before instanceof JumpInsnNode test && test.getOpcode() == Opcodes.IFEQ && isEmptyTest(real(test.getPrevious(), false))) return true;
		// ...or, inverted, isEmpty ; IFNE to the null return
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof JumpInsnNode test && test.getOpcode() == Opcodes.IFNE && isEmptyTest(real(test.getPrevious(), false))
					&& target(test.label) == absent) return true;
		}
		return false;
	}
	private static boolean isEmptyTest(AbstractInsnNode insn) {
		return insn instanceof MethodInsnNode call && call.owner.equals(STACK) && call.name.equals("isEmpty") && call.desc.equals("()Z");
	}
	private static AbstractInsnNode target(LabelNode label) { return real(label, true); }
	/** The nearest instruction with an opcode, skipping labels, line numbers and frames. */
	private static AbstractInsnNode real(AbstractInsnNode insn, boolean forward) {
		while (insn != null && insn.getOpcode() < 0) insn = forward ? insn.getNext() : insn.getPrevious();
		return insn;
	}
}
