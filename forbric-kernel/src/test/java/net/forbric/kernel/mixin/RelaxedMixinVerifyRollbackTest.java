/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

class RelaxedMixinVerifyRollbackTest {
	@AfterEach
	void reset() {
		System.clearProperty(LateInjectionIsolation.VERIFY_ROLLBACK_PROPERTY);
	}

	@Test
	void prunesOrphanedBrokenMergedMethodWhileKeepingHealthyMixinMethod() {
		ClassNode node = baseTarget();
		ClassWriter cw = new ClassWriter(0);
		node.accept(cw);
		byte[] preApply = cw.toByteArray();
		Set<String> original = Set.of("<init>()V", "work(Ljava/lang/Object;)Ljava/lang/Object;");

		// Healthy mixin method (valid bytecode)
		MethodNode healthy = new MethodNode(Opcodes.ACC_PRIVATE, "healthy$hook", "()V", null, null);
		healthy.instructions.add(new InsnNode(Opcodes.RETURN));
		healthy.maxStack = 0;
		healthy.maxLocals = 1;
		node.methods.add(healthy);

		// Broken merged handler from failed optional mixin: descriptor takes 1 arg (slot 1), body reads slot 2 (TOP!)
		MethodNode broken = new MethodNode(Opcodes.ACC_PRIVATE, "modify$broken$local", "(Ljava/lang/Object;)Ljava/lang/Object;", null, null);
		broken.instructions.add(new VarInsnNode(Opcodes.ALOAD, 2));
		broken.instructions.add(new InsnNode(Opcodes.ARETURN));
		broken.maxStack = 1;
		broken.maxLocals = 3;
		node.methods.add(broken);

		assertNotNull(LateInjectionIsolation.unsound(node), "premise: broken merged method fails BasicVerifier");

		boolean repaired = LateInjectionIsolation.repairOrRollbackBrokenClass(node,
				new LateInjectionIsolation.PreApplySnapshot(preApply, original));
		assertTrue(repaired);
		assertNull(LateInjectionIsolation.unsound(node), "class passes BasicVerifier after pruning orphaned broken method");
		assertTrue(node.methods.stream().anyMatch(m -> m.name.equals("healthy$hook")), "healthy mixin method is preserved");
		assertFalse(node.methods.stream().anyMatch(m -> m.name.equals("modify$broken$local")), "orphaned broken method is removed");
	}

	@Test
	void rollsBackWholeClassWhenReferencedMethodFailsVerification() {
		ClassNode node = baseTarget();
		ClassWriter cw = new ClassWriter(0);
		node.accept(cw);
		byte[] preApply = cw.toByteArray();
		Set<String> original = Set.of("<init>()V", "work(Ljava/lang/Object;)Ljava/lang/Object;");

		// Corrupt an original method directly (referenced / cannot be pruned)
		MethodNode work = node.methods.stream().filter(m -> m.name.equals("work")).findFirst().orElseThrow();
		work.instructions.clear();
		work.instructions.add(new VarInsnNode(Opcodes.ALOAD, 5)); // uninitialized local
		work.instructions.add(new InsnNode(Opcodes.ARETURN));

		assertNotNull(LateInjectionIsolation.unsound(node), "premise: corrupted target method fails BasicVerifier");
		boolean repaired = LateInjectionIsolation.repairOrRollbackBrokenClass(node,
				new LateInjectionIsolation.PreApplySnapshot(preApply, original));
		assertTrue(repaired);
		assertNull(LateInjectionIsolation.unsound(node), "rolled-back class passes BasicVerifier");
	}

	@Test
	void snapshotResetsLabelsSoSubsequentComputeFramesWriteSucceeds() throws Exception {
		ClassWriter initial = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		initial.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "pkg/BranchingTarget", null, "java/lang/Object", null);
		var init = initial.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();

		var branch = initial.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "choose", "(Z)Ljava/lang/String;", null, null);
		branch.visitCode();
		org.objectweb.asm.Label elseLbl = new org.objectweb.asm.Label();
		org.objectweb.asm.Label endLbl = new org.objectweb.asm.Label();
		branch.visitVarInsn(Opcodes.ILOAD, 0);
		branch.visitJumpInsn(Opcodes.IFEQ, elseLbl);
		branch.visitLdcInsn("yes");
		branch.visitJumpInsn(Opcodes.GOTO, endLbl);
		branch.visitLabel(elseLbl);
		branch.visitLdcInsn("no");
		branch.visitLabel(endLbl);
		branch.visitInsn(Opcodes.ARETURN);
		branch.visitMaxs(0, 0);
		branch.visitEnd();
		initial.visitEnd();

		ClassNode node = new ClassNode();
		new org.objectweb.asm.ClassReader(initial.toByteArray()).accept(node, org.objectweb.asm.ClassReader.EXPAND_FRAMES);
		LateInjectionIsolation.PreApplySnapshot snap = LateInjectionIsolation.snapshotClassNode(node);
		assertNotNull(snap);

		// Simulate Mixin mutating the same ClassNode and then writing it with COMPUTE_FRAMES.
		MethodNode choose = node.methods.stream().filter(m -> m.name.equals("choose")).findFirst().orElseThrow();
		org.objectweb.asm.tree.LabelNode extra = new org.objectweb.asm.tree.LabelNode();
		org.objectweb.asm.tree.InsnList prefix = new org.objectweb.asm.tree.InsnList();
		prefix.add(new VarInsnNode(Opcodes.ILOAD, 0));
		prefix.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.IFNE, extra));
		prefix.add(extra);
		choose.instructions.insert(prefix);

		ClassWriter out = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
		node.accept(out);
		byte[] woven = out.toByteArray();

		ClassLoader cl = new ClassLoader(getClass().getClassLoader()) {
			@Override
			protected Class<?> findClass(String name) throws ClassNotFoundException {
				if ("pkg.BranchingTarget".equals(name)) return defineClass(name, woven, 0, woven.length);
				throw new ClassNotFoundException(name);
			}
		};
		Class<?> cls = cl.loadClass("pkg.BranchingTarget");
		assertEquals("yes", cls.getMethod("choose", boolean.class).invoke(null, true));
		assertEquals("no", cls.getMethod("choose", boolean.class).invoke(null, false));
	}

	@Test
	void respectsVerifyRollbackSwitch() {
		assertTrue(LateInjectionIsolation.verifyRollbackEnabled());
		System.setProperty(LateInjectionIsolation.VERIFY_ROLLBACK_PROPERTY, "off");
		assertFalse(LateInjectionIsolation.verifyRollbackEnabled());
	}

	private static ClassNode baseTarget() {
		ClassNode node = new ClassNode();
		node.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "pkg/Target", null, "java/lang/Object", null);
		MethodNode init = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		init.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false));
		init.instructions.add(new InsnNode(Opcodes.RETURN));
		init.maxStack = 1;
		init.maxLocals = 1;
		node.methods.add(init);

		MethodNode work = new MethodNode(Opcodes.ACC_PUBLIC, "work", "(Ljava/lang/Object;)Ljava/lang/Object;", null, null);
		work.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
		work.instructions.add(new InsnNode(Opcodes.ARETURN));
		work.maxStack = 1;
		work.maxLocals = 2;
		node.methods.add(work);
		return node;
	}
}
