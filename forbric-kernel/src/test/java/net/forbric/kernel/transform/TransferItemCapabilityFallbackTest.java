package net.forbric.kernel.transform;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;

import net.forbric.kernel.TestFixtures;

/**
 * NeoForge's ItemCapability.getCapability answers null twice: for an empty stack, and after every provider declined.
 * The fallback goes on the second only, found by what leads to each, and nowhere when the shape is not that.
 */
class TransferItemCapabilityFallbackTest {
	private static final String TARGET = TransferItemCapabilityFallback.TARGET;
	private static final String STACK = "net/minecraft/world/item/ItemStack";
	private static final String DESC = "(L" + STACK + ";Ljava/lang/Object;)Ljava/lang/Object;";

	/** NeoForge's own ItemCapability, as the carrier ships it. */
	@Test void onNeoForgesItemCapabilityOnlyTheDeclineAfterTheProviderLoopIsHooked() throws Exception {
		Path neo = TestFixtures.stagedRoot().resolve(TestFixtures.NEO_CARRIER_JAR);
		byte[] original = TestFixtures.requireEntry(NativeCoremodParityTest.fixtureOf(neo), neo, TARGET.replace('.', '/') + ".class");
		var transformer = new TransferItemCapabilityFallback();
		byte[] changed = transformer.transform(TARGET, original, null);
		assertNotSame(original, changed, "NeoForge's ItemCapability was not hooked");
		assertSame(changed, transformer.transform(TARGET, changed, null), "hooked twice");
		ClassNode parsed = node(changed);
		assertTrue(parsed.methods.stream().anyMatch(m -> m.name.equals(TransferItemCapabilityFallback.MARKER)));
		MethodNode method = getCapability(parsed);
		new Analyzer<>(new BasicVerifier()).analyze(parsed.name, method);
		assertEquals(1, hooks(method));
		assertEquals(List.of("guard"), nullReturns(method), "the empty-stack guard must keep its null and only it");
	}

	@Test void theJavacShapeIsHookedAtTheDeclineAndKeepsItsGuard() throws Exception {
		byte[] original = itemCapability(false, 1);
		byte[] changed = new TransferItemCapabilityFallback().transform(TARGET, original, null);
		assertNotSame(original, changed);
		MethodNode method = getCapability(node(changed));
		new Analyzer<>(new BasicVerifier()).analyze(TARGET.replace('.', '/'), method);
		assertEquals(1, hooks(method));
		assertEquals(List.of("guard"), nullReturns(method));
	}
	/** if (!stack.isEmpty()) { ... } return null;  -- the guard as the jump target of an IFNE is still the guard. */
	@Test void anInvertedEmptyStackTestIsStillTheGuard() throws Exception {
		byte[] changed = new TransferItemCapabilityFallback().transform(TARGET, itemCapability(true, 1), null);
		MethodNode method = getCapability(node(changed));
		new Analyzer<>(new BasicVerifier()).analyze(TARGET.replace('.', '/'), method);
		assertEquals(1, hooks(method));
		assertEquals(List.of("guard"), nullReturns(method));
	}
	/** Two declines (or none) is not the shape this splice understands: nothing is guessed, the anchor reports the miss. */
	@Test void anyOtherNumberOfDeclinesIsRefused() {
		for (int declines : new int[] { 0, 2 }) {
			byte[] original = itemCapability(false, declines);
			assertSame(original, new TransferItemCapabilityFallback().transform(TARGET, original, null), declines + " declines");
		}
	}
	@Test void onlyItsAnchorIsItsTarget() {
		var transformer = new TransferItemCapabilityFallback();
		assertEquals(List.of(TARGET), transformer.anchors().anchors().stream().map(AnchorSet.Anchor::binaryName).toList());
		assertEquals(AnchorSet.Severity.REQUIRED, transformer.anchors().anchors().getFirst().severity());
		byte[] other = itemCapability(false, 1);
		assertSame(other, transformer.transform("net.neoforged.neoforge.capabilities.EntityCapability", other, null));
	}

	/**
	 * A stand-in ItemCapability whose getCapability opens with the empty-stack guard (IFEQ past it, or IFNE to it when
	 * {@code inverted}) and then returns its context when non-null, with {@code declines} null returns after that.
	 */
	private static byte[] itemCapability(boolean inverted, int declines) {
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
			@Override protected String getCommonSuperClass(String first, String second) { return "java/lang/Object"; }
		};
		String self = TARGET.replace('.', '/');
		writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER, self, null, "java/lang/Object", null);
		MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC, "getCapability", DESC, null, null);
		method.visitCode();
		Label guard = new Label(), body = new Label();
		method.visitVarInsn(Opcodes.ALOAD, 1);
		method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STACK, "isEmpty", "()Z", false);
		if (inverted) {
			method.visitJumpInsn(Opcodes.IFNE, guard);
			method.visitJumpInsn(Opcodes.GOTO, body);
		} else {
			method.visitJumpInsn(Opcodes.IFEQ, body);
		}
		method.visitLabel(guard);
		method.visitInsn(Opcodes.ACONST_NULL);
		method.visitInsn(Opcodes.ARETURN);
		method.visitLabel(body);
		for (int i = 0; i < declines; i++) {
			Label next = new Label();
			method.visitVarInsn(Opcodes.ALOAD, 2);
			method.visitJumpInsn(Opcodes.IFNONNULL, next);
			method.visitInsn(Opcodes.ACONST_NULL);
			method.visitInsn(Opcodes.ARETURN);
			method.visitLabel(next);
		}
		method.visitVarInsn(Opcodes.ALOAD, 2);
		method.visitInsn(Opcodes.ARETURN);
		method.visitMaxs(0, 0);
		method.visitEnd();
		writer.visitEnd();
		return writer.toByteArray();
	}
	private static ClassNode node(byte[] bytes) { ClassNode node = new ClassNode(); new ClassReader(bytes).accept(node, 0); return node; }
	private static MethodNode getCapability(ClassNode node) {
		return node.methods.stream().filter(m -> m.name.equals("getCapability") && m.desc.equals(DESC)).findFirst().orElseThrow();
	}
	private static int hooks(MethodNode method) {
		int hooks = 0;
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof MethodInsnNode call && call.owner.equals(TransferItemCapabilityFallback.HOOK) && call.name.equals("neoFallback")) hooks++;
		}
		return hooks;
	}
	/** Each remaining null return: "guard" when the empty-stack test leads to it, else "decline". */
	private static List<String> nullReturns(MethodNode method) {
		List<String> out = new ArrayList<>();
		List<AbstractInsnNode> declines = TransferItemCapabilityFallback.declines(method);
		for (AbstractInsnNode insn : method.instructions) {
			if (insn.getOpcode() != Opcodes.ACONST_NULL) continue;
			AbstractInsnNode next = insn.getNext();
			while (next != null && next.getOpcode() < 0) next = next.getNext();
			if (next == null || next.getOpcode() != Opcodes.ARETURN) continue;
			out.add(declines.contains(insn) ? "decline" : "guard");
		}
		return out;
	}
}
