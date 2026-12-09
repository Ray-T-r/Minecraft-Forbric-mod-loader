/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.transform;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Writes a class some of whose methods a transform edited, with the frames of the methods it edited computed.
 *
 * <p>An edit that adds branches needs its method's stack map frames computed again, and ASM computes the frames of a
 * whole class at once: every join of two reference types in every method is asked of the hierarchy
 * ({@link MergedBaseFrameRecomputer#commonSuperClass}), which throws when a class file the join needs is not here and
 * must not be answered with a stand-in. So a join in a method the edit never touched, of a type no class file here gives
 * (a library of another operating system, a class of an optional dependency), made the whole edit give up.
 *
 * <p>The whole class is computed first, exactly as before, and where that succeeds its bytes are what they always were.
 * Only when a class file is missing is the class written method by method: a method whose code is the code the class
 * came with keeps the frames and maximums it came with, which were written for that very code, and each method whose code
 * the edit changed (or added) has its frames computed alone, in a class with the same header. A method keeps its frames
 * only if its code is identical, so no frame is ever kept for code it was not written for. When a method the edit
 * changed needs the missing class file itself, its frames cannot be computed, and that is thrown as before.
 */
public final class EditedMethodFrames {
	private EditedMethodFrames() {
	}

	/**
	 * {@code edited} as a class file, with every method's frames and maximums right for its code.
	 *
	 * @param edited    the class as the transform left it, read from {@code original} (with or without its frames)
	 * @param original  the class file {@code edited} was read from
	 * @param hierarchy the joins of reference types, read from the class files here
	 * @throws TypeNotPresentException when a method whose code differs from {@code original}'s needs a join no class file
	 *                                 here gives, or the edit changed what the kept frames depend on (the class's name, its
	 *                                 superclass or its version); {@code edited} is then as it was
	 */
	public static byte[] write(ClassNode edited, byte[] original, MergedBaseFrameRecomputer hierarchy) {
		try {
			ClassWriter writer = writer(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS, hierarchy);
			edited.accept(writer);
			return writer.toByteArray();
		} catch (TypeNotPresentException absent) {
			// The answer that the class is written method by method; what is thrown from there on is the caller's to report.
			Caught.expected(absent);
			resetLabels(edited);
			return byMethod(edited, original, hierarchy, absent);
		}
	}

	private static byte[] byMethod(ClassNode edited, byte[] original, MergedBaseFrameRecomputer hierarchy, TypeNotPresentException absent) {
		ClassNode before = new ClassNode();
		new ClassReader(original).accept(before, ClassReader.EXPAND_FRAMES);
		// The frames a method keeps were written for the class's name, its superclass and its version.
		if (!before.name.equals(edited.name) || !Objects.equals(before.superName, edited.superName) || before.version != edited.version) throw absent;
		Map<String, MethodNode> came = new HashMap<>();
		for (MethodNode method : before.methods) came.put(method.name + method.desc, method);
		// Everything is worked out before anything is changed, so a method that cannot be computed leaves edited as it was.
		Map<MethodNode, MethodNode> code = new LinkedHashMap<>();
		List<String> computed = new ArrayList<>();
		for (MethodNode method : edited.methods) {
			if (method.instructions.size() == 0) continue;
			MethodNode kept = came.get(method.name + method.desc);
			if (kept != null && Arrays.equals(code(kept), code(method))) {
				code.put(method, kept);
			} else {
				code.put(method, alone(edited, method, hierarchy));
				computed.add(method.name + method.desc);
			}
		}
		for (Map.Entry<MethodNode, MethodNode> entry : code.entrySet()) adopt(entry.getKey(), entry.getValue());
		ClassWriter writer = writer(0, hierarchy);
		edited.accept(writer);
		byte[] out = writer.toByteArray();
		ForbricLog.info("[Forbric/Frames] wrote %s with frames computed for %s alone: a join in a method the edit left as it was needs %s,"
				+ " of which no class file is here, so the methods the edit left as they were keep the frames they came with",
				edited.name.replace('/', '.'), computed, absent.typeName().replace('/', '.'));
		return out;
	}

	/** {@code method}'s frames and maximums computed in a class with {@code host}'s header and no other method. */
	private static MethodNode alone(ClassNode host, MethodNode method, MergedBaseFrameRecomputer hierarchy) {
		method.instructions.resetLabels();
		try {
			ClassWriter writer = writer(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS, hierarchy);
			String[] interfaces = host.interfaces == null ? null : host.interfaces.toArray(String[]::new);
			writer.visit(host.version, host.access, host.name, null, host.superName, interfaces);
			method.accept(writer);
			writer.visitEnd();
			ClassNode written = new ClassNode();
			new ClassReader(writer.toByteArray()).accept(written, ClassReader.EXPAND_FRAMES);
			return written.methods.getFirst();
		} finally {
			method.instructions.resetLabels();
		}
	}

	/**
	 * {@code method}'s code as a class file holds it, without frames: equal for two methods exactly when their instructions,
	 * handlers, maximums, line numbers and variables are. Of the access flags only {@code static} is kept, the one frames
	 * depend on, so a member the transform made more visible still counts as unchanged.
	 */
	private static byte[] code(MethodNode method) {
		method.instructions.resetLabels();
		try {
			ClassWriter writer = new ClassWriter(0);
			writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "code", null, "java/lang/Object", null);
			MethodVisitor visitor = writer.visitMethod(method.access & Opcodes.ACC_STATIC, method.name, method.desc, null, null);
			method.accept(new MethodVisitor(Opcodes.ASM9, visitor) {
				@Override public void visitFrame(int type, int numLocal, Object[] local, int numStack, Object[] stack) {
				}
			});
			writer.visitEnd();
			return writer.toByteArray();
		} finally {
			method.instructions.resetLabels();
		}
	}

	/**
	 * Discards any {@link org.objectweb.asm.Label} state left behind by a visitor that threw before
	 * {@link MethodNode#accept} set {@code visited = true}.
	 */
	private static void resetLabels(ClassNode node) {
		for (MethodNode method : node.methods) {
			if (method.instructions != null) method.instructions.resetLabels();
		}
	}

	/** Gives {@code into} the code of {@code from}: instructions with their frames, handlers, variables and maximums. */
	private static void adopt(MethodNode into, MethodNode from) {
		into.instructions = from.instructions;
		into.tryCatchBlocks = from.tryCatchBlocks;
		into.localVariables = from.localVariables;
		into.visibleLocalVariableAnnotations = from.visibleLocalVariableAnnotations;
		into.invisibleLocalVariableAnnotations = from.invisibleLocalVariableAnnotations;
		into.maxStack = from.maxStack;
		into.maxLocals = from.maxLocals;
	}

	private static ClassWriter writer(int flags, MergedBaseFrameRecomputer hierarchy) {
		return new ClassWriter(flags) {
			@Override protected String getCommonSuperClass(String a, String b) {
				return hierarchy.commonSuperClass(a, b);
			}
		};
	}
}
