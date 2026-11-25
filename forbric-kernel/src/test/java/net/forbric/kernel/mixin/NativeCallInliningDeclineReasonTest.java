/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Why a call the native method makes is not put back names the calls that lead to it, not the ones that cannot.
 *
 * <p>The native method makes {@code Level.setBlock} itself; the current one makes it nowhere of its own: it calls a static
 * hook that builds an event (whose setter makes a non-virtual call, so it cannot be inlined -- and leads nowhere near
 * {@code setBlock}), and a state's interface method whose default reaches {@code setBlock} through a block's interface
 * default, on a receiver whose class is not proved. The reason has to be the second, and say what was not proved.
 * Every shape runs under two unrelated sets of names.
 */
class NativeCallInliningDeclineReasonTest {
	@ParameterizedTest
	@ValueSource(strings = {"decline/", "other/names/deep/"})
	void theReasonNamesTheCallThatLeadsToTheMissingCallNotAnUnrelatedRefusal(String p) {
		World world = new World(p);
		NativeCallInlining.Outcome outcome = world.derive();
		assertNull(outcome.plan(), "premise: nothing can be put back");
		String reason = outcome.declined();
		assertNotNull(reason);
		String state = (p + "State").replace('/', '.');
		assertTrue(reason.contains(state + ".destroy"), "the call that leads to the missing one is named: " + reason);
		assertTrue(reason.contains("not proved"), "with what stopped it: " + reason);
		assertFalse(reason.contains("setCanceled"), "a refusal on a way that never reaches the call is no reason: " + reason);
	}

	/** Where the only refusal is on the way that does lead to the call, it is still the reason. */
	@ParameterizedTest
	@ValueSource(strings = {"decline/", "other/names/deep/"})
	void aRefusalOnTheWayThatLeadsToTheCallIsStillTheReason(String p) {
		World world = new World(p);
		// The hook now reaches the call too, through the same event setter that cannot be inlined.
		world.classes.put(p + "Event", world.event(true));
		String reason = world.derive().declined();
		assertNotNull(reason);
		assertTrue(reason.contains((p + "Event").replace('/', '.') + ".setCanceled makes a non-virtual call"), reason);
	}

	private static final class World {
		final String p, level, event, hooks, state, block, blockExt, target;
		final Map<String, ClassNode> classes = new HashMap<>();

		World(String p) {
			this.p = p;
			level = p + "Level";
			event = p + "Event";
			hooks = p + "Hooks";
			state = p + "State";
			block = p + "Block";
			blockExt = p + "BlockExt";
			target = p + "Target";
			classes.put(level, type(level, false, "java/lang/Object", List.of(), w -> {
				init(w, "java/lang/Object");
				MethodVisitor m = w.visitMethod(Opcodes.ACC_PUBLIC, "setBlock", "(I)Z", null, null);
				m.visitCode();
				m.visitInsn(Opcodes.ICONST_1);
				m.visitInsn(Opcodes.IRETURN);
				m.visitMaxs(0, 0);
				m.visitEnd();
			}));
			classes.put(event, event(false));
			classes.put(hooks, type(hooks, false, "java/lang/Object", List.of(), w -> {
				MethodVisitor m = w.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "fire", "(L" + level + ";)V", null, null);
				m.visitCode();
				m.visitTypeInsn(Opcodes.NEW, event);
				m.visitInsn(Opcodes.DUP);
				m.visitMethodInsn(Opcodes.INVOKESPECIAL, event, "<init>", "()V", false);
				m.visitVarInsn(Opcodes.ALOAD, 0);
				m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, event, "setCanceled", "(L" + level + ";)V", false);
				m.visitInsn(Opcodes.RETURN);
				m.visitMaxs(0, 0);
				m.visitEnd();
			}));
			// state.destroy(level) -> state.block().destroy(level) -> BlockExt's default -> level.setBlock(0)
			classes.put(state, type(state, true, "java/lang/Object", List.of(), w -> {
				w.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "block", "()L" + block + ";", null, null).visitEnd();
				MethodVisitor m = w.visitMethod(Opcodes.ACC_PUBLIC, "destroy", "(L" + level + ";)V", null, null);
				m.visitCode();
				m.visitVarInsn(Opcodes.ALOAD, 0);
				m.visitMethodInsn(Opcodes.INVOKEINTERFACE, state, "block", "()L" + block + ";", true);
				m.visitVarInsn(Opcodes.ALOAD, 1);
				m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, block, "destroy", "(L" + level + ";)V", false);
				m.visitInsn(Opcodes.RETURN);
				m.visitMaxs(0, 0);
				m.visitEnd();
			}));
			classes.put(blockExt, type(blockExt, true, "java/lang/Object", List.of(), w -> setBlockOnce(w, "destroy", 1)));
			classes.put(block, type(block, false, "java/lang/Object", List.of(blockExt), w -> init(w, "java/lang/Object")));
			classes.put(target, host(false));
		}

		/** The event; {@code leads}: its setter also makes the missing call. */
		ClassNode event(boolean leads) {
			return type(event, false, "java/lang/Object", List.of(), w -> {
				init(w, "java/lang/Object");
				MethodVisitor m = w.visitMethod(Opcodes.ACC_PUBLIC, "setCanceled", "(L" + level + ";)V", null, null);
				m.visitCode();
				m.visitVarInsn(Opcodes.ALOAD, 0);
				m.visitMethodInsn(Opcodes.INVOKESPECIAL, event, "cancel", "()V", false);
				if (leads) {
					m.visitVarInsn(Opcodes.ALOAD, 1);
					m.visitInsn(Opcodes.ICONST_0);
					m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, level, "setBlock", "(I)Z", false);
					m.visitInsn(Opcodes.POP);
				}
				m.visitInsn(Opcodes.RETURN);
				m.visitMaxs(0, 0);
				m.visitEnd();
				MethodVisitor cancel = w.visitMethod(Opcodes.ACC_PRIVATE, "cancel", "()V", null, null);
				cancel.visitCode();
				cancel.visitInsn(Opcodes.RETURN);
				cancel.visitMaxs(0, 0);
				cancel.visitEnd();
			});
		}

		/** {@code breakBlock(level, state)}: natively the call itself, currently the hook and the state's method. */
		ClassNode host(boolean natively) {
			return type(target, false, "java/lang/Object", List.of(), w -> {
				init(w, "java/lang/Object");
				MethodVisitor m = w.visitMethod(Opcodes.ACC_PUBLIC, "breakBlock", "(L" + level + ";L" + state + ";)V", null, null);
				m.visitCode();
				if (natively) {
					m.visitVarInsn(Opcodes.ALOAD, 1);
					m.visitInsn(Opcodes.ICONST_0);
					m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, level, "setBlock", "(I)Z", false);
					m.visitInsn(Opcodes.POP);
				} else {
					m.visitVarInsn(Opcodes.ALOAD, 1);
					m.visitMethodInsn(Opcodes.INVOKESTATIC, hooks, "fire", "(L" + level + ";)V", false);
					m.visitVarInsn(Opcodes.ALOAD, 2);
					m.visitVarInsn(Opcodes.ALOAD, 1);
					m.visitMethodInsn(Opcodes.INVOKEINTERFACE, state, "destroy", "(L" + level + ";)V", true);
				}
				m.visitInsn(Opcodes.RETURN);
				m.visitMaxs(0, 0);
				m.visitEnd();
			});
		}

		NativeCallInlining.Outcome derive() {
			ClassNode merged = classes.get(target), original = host(true);
			AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
			at.values = List.of("value", "INVOKE", "target", "L" + level + ";setBlock(I)Z");
			AnnotationNode inject = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");
			inject.values = List.of("method", List.of("breakBlock"), "at", List.of(at));
			MethodNode handler = new MethodNode(Opcodes.ACC_PRIVATE, "onBreak",
					"(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, null);
			handler.visibleAnnotations = List.of(inject);
			return NativeCallInlining.derive(merged, original, handler, at, classes::get, NativeCallInlining.Conflicts.none(),
					p + "mixin/TargetMixin", null, null, null);
		}

		private void setBlockOnce(ClassWriter w, String name, int levelSlot) {
			MethodVisitor m = w.visitMethod(Opcodes.ACC_PUBLIC, name, "(L" + level + ";)V", null, null);
			m.visitCode();
			m.visitVarInsn(Opcodes.ALOAD, levelSlot);
			m.visitInsn(Opcodes.ICONST_0);
			m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, level, "setBlock", "(I)Z", false);
			m.visitInsn(Opcodes.POP);
			m.visitInsn(Opcodes.RETURN);
			m.visitMaxs(0, 0);
			m.visitEnd();
		}
	}

	private static void init(ClassWriter w, String parent) {
		MethodVisitor m = w.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		m.visitCode();
		m.visitVarInsn(Opcodes.ALOAD, 0);
		m.visitMethodInsn(Opcodes.INVOKESPECIAL, parent, "<init>", "()V", false);
		m.visitInsn(Opcodes.RETURN);
		m.visitMaxs(0, 0);
		m.visitEnd();
	}

	private static ClassNode type(String name, boolean itf, String parent, List<String> interfaces, Consumer<ClassWriter> body) {
		ClassWriter w = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		w.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | (itf ? Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT : 0), name, null, parent,
				interfaces.toArray(new String[0]));
		body.accept(w);
		w.visitEnd();
		ClassNode node = new ClassNode();
		new ClassReader(w.toByteArray()).accept(node, 0);
		return node;
	}
}
