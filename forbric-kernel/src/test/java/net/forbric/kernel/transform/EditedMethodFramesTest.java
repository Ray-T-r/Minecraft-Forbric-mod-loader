/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.transform;

import static org.junit.jupiter.api.Assertions.*;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.util.Textifier;
import org.objectweb.asm.util.TraceMethodVisitor;

/**
 * {@link EditedMethodFrames}: a class whose every join can be read is written as the whole-class frame computation
 * writes it, byte for byte; a join of a type no class file gives, in a method the edit left as it was, no longer stops
 * the edit, and that method keeps the frames it came with; in a method the edit changed, it still does.
 *
 * <p>The classes are compiled by javac and edited with ASM under invented names. "No class file" is the hierarchy's view
 * only: the loader that runs the result has every class, as the game has a library its resources do not carry.
 */
class EditedMethodFramesTest {
	private static final String HOST = "q/Host";
	private static final Map<String, String> SOURCES = Map.of(
			"q.Base", "package q; public class Base { }",
			"q.Left", "package q; public class Left extends Base { }",
			"q.Right", "package q; public class Right extends Base { }",
			"q.Gone", "package q; public class Gone { }",
			"q.Here", "package q; public class Here { }",
			"q.Host", """
					package q;

					public class Host {
						public static Object sibling(boolean first) {
							return first ? new Gone() : new Here();
						}

						private static Object hidden(boolean first) {
							return first ? new Here() : new Gone();
						}

						public static Object edited(boolean first) {
							return "before the edit";
						}

						public Object instance(boolean first) {
							return first ? this : hidden(first);
						}
					}
					""");

	private static Map<String, byte[]> compile(Path work) throws Exception {
		return InjectorExecution.compile(work, SOURCES);
	}

	/** The hierarchy as the class files in {@code classes} give it, but for {@code without}. */
	private static MergedBaseFrameRecomputer hierarchy(Map<String, byte[]> classes, String without) {
		return new MergedBaseFrameRecomputer(path -> {
			String internal = path.substring(0, path.length() - ".class".length());
			return internal.equals(without) ? null : classes.get(internal);
		});
	}

	private static ClassNode read(byte[] bytes, int flags) {
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, flags);
		return node;
	}

	private static MethodNode method(ClassNode node, String name) {
		return node.methods.stream().filter(m -> m.name.equals(name)).findFirst().orElseThrow();
	}

	/** {@code edited}'s body replaced by a join of two classes under one superclass: {@code first ? new Left() : new Right()}. */
	private static ClassNode edit(byte[] original) {
		ClassNode node = read(original, ClassReader.SKIP_FRAMES);
		MethodNode edited = method(node, "edited");
		LabelNode right = new LabelNode(), join = new LabelNode();
		InsnList code = new InsnList();
		code.add(new VarInsnNode(Opcodes.ILOAD, 0));
		code.add(new JumpInsnNode(Opcodes.IFEQ, right));
		code.add(new TypeInsnNode(Opcodes.NEW, "q/Left"));
		code.add(new InsnNode(Opcodes.DUP));
		code.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "q/Left", "<init>", "()V", false));
		code.add(new JumpInsnNode(Opcodes.GOTO, join));
		code.add(right);
		code.add(new TypeInsnNode(Opcodes.NEW, "q/Right"));
		code.add(new InsnNode(Opcodes.DUP));
		code.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "q/Right", "<init>", "()V", false));
		code.add(join);
		code.add(new InsnNode(Opcodes.ARETURN));
		edited.instructions = code;
		edited.tryCatchBlocks.clear();
		edited.localVariables = null;
		return node;
	}

	/** One method as a class file has it: its instructions, its declared frames and its maximums. */
	private static String listing(byte[] bytes, String name) {
		Textifier text = new Textifier();
		method(read(bytes, 0), name).accept(new TraceMethodVisitor(text));
		StringWriter out = new StringWriter();
		text.print(new PrintWriter(out));
		return out.toString();
	}

	private static boolean joinsAt(MethodNode method, String type) {
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof FrameNode frame && frame.stack != null && frame.stack.contains(type)) return true;
		}
		return false;
	}

	@Test void whereEveryJoinCanBeReadTheClassIsWrittenAsTheWholeClassComputationWritesIt(@TempDir Path work) throws Exception {
		Map<String, byte[]> classes = compile(work);
		MergedBaseFrameRecomputer hierarchy = hierarchy(classes, null);
		ClassWriter whole = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
			@Override protected String getCommonSuperClass(String a, String b) { return hierarchy.commonSuperClass(a, b); }
		};
		edit(classes.get(HOST)).accept(whole);
		byte[] out = EditedMethodFrames.write(edit(classes.get(HOST)), classes.get(HOST), hierarchy(classes, null));
		assertArrayEquals(whole.toByteArray(), out);
		assertTrue(joinsAt(method(read(out, ClassReader.EXPAND_FRAMES), "edited"), "q/Base"), "the join was read from the hierarchy");
	}

	@Test void aJoinOfAnUnreadableTypeInAMethodTheEditLeftAloneKeepsThatMethodsFrames(@TempDir Path work) throws Throwable {
		Map<String, byte[]> classes = compile(work);
		byte[] original = classes.get(HOST);
		MergedBaseFrameRecomputer hierarchy = hierarchy(classes, "q/Gone");
		ClassWriter whole = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
			@Override protected String getCommonSuperClass(String a, String b) { return hierarchy.commonSuperClass(a, b); }
		};
		ClassNode node = edit(original);
		assertThrows(TypeNotPresentException.class, () -> node.accept(whole), "premise: the whole class cannot be computed");

		// As a transform that makes a member more visible does: the access changes, the code does not.
		MethodNode hidden = method(node, "hidden");
		hidden.access = (hidden.access & ~Opcodes.ACC_PRIVATE) | Opcodes.ACC_PUBLIC;
		// And one method the edit adds, with a join of its own.
		MethodNode added = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "added", "(Z)Ljava/lang/Object;", null, null);
		method(edit(original), "edited").accept(added);
		node.methods.add(added);

		byte[] out = EditedMethodFrames.write(node, original, hierarchy);
		for (String kept : new String[] {"sibling", "hidden", "instance", "<init>"}) {
			assertEquals(listing(original, kept), listing(out, kept), kept + " keeps its instructions, frames and maximums");
		}
		ClassNode written = read(out, ClassReader.EXPAND_FRAMES);
		assertTrue(joinsAt(method(written, "edited"), "q/Base"), "the edited method's join was computed from the hierarchy");
		assertTrue(joinsAt(method(written, "added"), "q/Base"), "the added method's join was computed from the hierarchy");
		assertEquals(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, method(written, "hidden").access);

		Map<String, byte[]> run = new java.util.HashMap<>(classes);
		run.put(HOST, out);
		ClassLoader loader = InjectorExecution.load(run);
		assertEquals("", InjectorExecution.verify(out, loader));
		Class<?> host = loader.loadClass("q.Host");
		assertEquals("q.Left", InjectorExecution.invokeStatic(host, "edited", true).getClass().getName());
		assertEquals("q.Right", InjectorExecution.invokeStatic(host, "added", false).getClass().getName());
		assertEquals("q.Gone", InjectorExecution.invokeStatic(host, "sibling", true).getClass().getName());
		assertEquals("q.Gone", InjectorExecution.invokeStatic(host, "hidden", false).getClass().getName());
	}

	@Test void aJoinOfAnUnreadableTypeInAMethodTheEditChangedStillCannotBeWritten(@TempDir Path work) throws Exception {
		Map<String, byte[]> classes = compile(work);
		byte[] original = classes.get(HOST);
		ClassNode node = edit(original);
		MethodNode sibling = method(node, "sibling");
		sibling.instructions.insert(new InsnNode(Opcodes.NOP));
		InsnList before = sibling.instructions;
		TypeNotPresentException thrown = assertThrows(TypeNotPresentException.class,
				() -> EditedMethodFrames.write(node, original, hierarchy(classes, "q/Gone")));
		assertEquals("q/Gone", thrown.typeName());
		assertSame(before, sibling.instructions, "nothing was changed");
		assertFalse(joinsAt(method(node, "edited"), "q/Base"), "nothing was changed");
	}

	@Test void aClassWhoseSuperclassTheEditChangedIsNotWrittenMethodByMethod(@TempDir Path work) throws Exception {
		Map<String, byte[]> classes = compile(work);
		byte[] original = classes.get(HOST);
		ClassNode node = edit(original);
		node.superName = "q/Base";
		for (MethodNode init : node.methods) {
			if (!init.name.equals("<init>")) continue;
			for (AbstractInsnNode insn : init.instructions) {
				if (insn instanceof MethodInsnNode call && call.name.equals("<init>")) call.owner = "q/Base";
			}
		}
		TypeNotPresentException thrown = assertThrows(TypeNotPresentException.class,
				() -> EditedMethodFrames.write(node, original, hierarchy(classes, "q/Gone")));
		assertEquals("q/Gone", thrown.typeName());
	}
}
