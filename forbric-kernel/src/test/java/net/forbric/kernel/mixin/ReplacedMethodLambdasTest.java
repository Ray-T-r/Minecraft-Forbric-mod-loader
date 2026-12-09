/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;

import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.MethodNode;

/**
 * {@link ReplacedMethodLambdas#equivalence} on bodies written here, without the game: what it reads a native lambda's
 * arguments as in a live one, and every way two bodies that look alike are not the same body with those arguments read in.
 */
class ReplacedMethodLambdasTest {
	private static final String SETTINGS = "org/example/Settings", TURN = "org/example/Turn", SINK = "org/example/Sink";
	/** Native: (Turn turn, boolean keep, Sink sink, String entity). Live: (Settings settings, Sink sink, String entity). */
	private static final String NATIVE = "(L" + TURN + ";ZL" + SINK + ";Ljava/lang/String;)V", LIVE = "(L" + SETTINGS + ";L" + SINK + ";Ljava/lang/String;)V";

	private static MethodNode lambda(String desc, Consumer<MethodVisitor> code) {
		MethodNode method = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, "lambda", desc, null, null);
		method.visitCode();
		code.accept(method);
		method.visitMaxs(0, 0);
		method.visitEnd();
		return method;
	}

	/** {@code if (keep) sink.accept(entity + turn);} read off the native arguments: turn 0, keep 1, sink 2, entity 3. */
	private static final Consumer<MethodVisitor> NATIVE_BODY = code -> {
		Label skip = new Label();
		code.visitVarInsn(Opcodes.ILOAD, 1);
		code.visitJumpInsn(Opcodes.IFEQ, skip);
		code.visitVarInsn(Opcodes.ALOAD, 3);
		code.visitVarInsn(Opcodes.ALOAD, 0);
		code.visitMethodInsn(Opcodes.INVOKESTATIC, "org/example/Text", "join", "(Ljava/lang/String;L" + TURN + ";)Ljava/lang/String;", false);
		code.visitVarInsn(Opcodes.ASTORE, 4);
		code.visitVarInsn(Opcodes.ALOAD, 2);
		code.visitVarInsn(Opcodes.ALOAD, 4);
		code.visitMethodInsn(Opcodes.INVOKEINTERFACE, SINK, "accept", "(Ljava/lang/String;)V", true);
		code.visitLabel(skip);
		code.visitInsn(Opcodes.RETURN);
	};

	/** The same body reading the turn and the flag off the settings: settings 0, sink 1, entity 2, its local in 3. */
	private static Consumer<MethodVisitor> liveBody(boolean labelBeforeFlag, String turnGetter) {
		return code -> {
			Label skip = new Label();
			code.visitVarInsn(Opcodes.ALOAD, 0);
			code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, SETTINGS, "keep", "()Z", false);
			code.visitJumpInsn(Opcodes.IFEQ, skip);
			code.visitVarInsn(Opcodes.ALOAD, 2);
			code.visitVarInsn(Opcodes.ALOAD, 0);
			code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, SETTINGS, turnGetter, "()L" + TURN + ";", false);
			code.visitMethodInsn(Opcodes.INVOKESTATIC, "org/example/Text", "join", "(Ljava/lang/String;L" + TURN + ";)Ljava/lang/String;", false);
			code.visitVarInsn(Opcodes.ASTORE, 3);
			code.visitVarInsn(Opcodes.ALOAD, 1);
			code.visitVarInsn(Opcodes.ALOAD, 3);
			code.visitMethodInsn(Opcodes.INVOKEINTERFACE, SINK, "accept", "(Ljava/lang/String;)V", true);
			if (!labelBeforeFlag) code.visitLabel(skip);
			code.visitInsn(Opcodes.RETURN);
			if (labelBeforeFlag) code.visitLabel(skip);
		};
	}

	@Test void eachNativeArgumentIsReadAsALiveParameterOrItsGetter() {
		ReplacedMethodLambdas.Derivation[] derived = ReplacedMethodLambdas.equivalence(lambda(NATIVE, NATIVE_BODY), lambda(LIVE, liveBody(false, "turn")));
		assertNotNull(derived);
		assertEquals("argument 0.turn()", derived[0].toString());
		assertEquals("argument 0.keep()", derived[1].toString());
		assertEquals("argument 1", derived[2].toString());
		assertEquals("argument 2", derived[3].toString());
	}

	@Test void theSameBodyIsReadAsItsOwnArguments() {
		ReplacedMethodLambdas.Derivation[] derived = ReplacedMethodLambdas.equivalence(lambda(NATIVE, NATIVE_BODY), lambda(NATIVE, NATIVE_BODY));
		assertNotNull(derived);
		for (int p = 0; p < derived.length; p++) assertEquals("argument " + p, derived[p].toString());
	}

	@Test void aJumpThatLandsElsewhereIsAnotherBody() {
		assertNull(ReplacedMethodLambdas.equivalence(lambda(NATIVE, NATIVE_BODY), lambda(LIVE, liveBody(true, "turn"))),
				"the live jump lands past the return");
	}

	@Test void aGetterOfAnotherTypeOrAnotherCallIsAnotherBody() {
		MethodNode live = lambda(LIVE, liveBody(false, "turn"));
		for (var instruction : live.instructions)
			if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call && call.name.equals("join")) call.name = "concat";
		assertNull(ReplacedMethodLambdas.equivalence(lambda(NATIVE, NATIVE_BODY), live));
		MethodNode taking = lambda(LIVE, code -> {
			code.visitVarInsn(Opcodes.ALOAD, 0);
			code.visitInsn(Opcodes.ICONST_1);
			code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, SETTINGS, "keep", "(I)Z", false);
			code.visitInsn(Opcodes.POP);
			code.visitInsn(Opcodes.RETURN);
		});
		MethodNode reading = lambda(NATIVE, code -> {
			code.visitVarInsn(Opcodes.ILOAD, 1);
			code.visitInsn(Opcodes.POP);
			code.visitInsn(Opcodes.RETURN);
		});
		assertNull(ReplacedMethodLambdas.equivalence(reading, taking), "a getter takes no argument");
	}

	@Test void aParameterWrittenIsNoArgumentAnyMore() {
		MethodNode native_ = lambda(NATIVE, code -> {
			code.visitInsn(Opcodes.ACONST_NULL);
			code.visitVarInsn(Opcodes.ASTORE, 0);
			code.visitInsn(Opcodes.RETURN);
		});
		MethodNode live = lambda(LIVE, code -> {
			code.visitInsn(Opcodes.ACONST_NULL);
			code.visitVarInsn(Opcodes.ASTORE, 3);
			code.visitInsn(Opcodes.RETURN);
		});
		assertNull(ReplacedMethodLambdas.equivalence(native_, live));
	}

	@Test void twoNativeLocalsAreNeverOneLiveLocal() {
		MethodNode native_ = lambda(NATIVE, code -> {
			code.visitVarInsn(Opcodes.ALOAD, 3);
			code.visitVarInsn(Opcodes.ASTORE, 4);
			code.visitVarInsn(Opcodes.ALOAD, 3);
			code.visitVarInsn(Opcodes.ASTORE, 5);
			code.visitInsn(Opcodes.RETURN);
		});
		MethodNode live = lambda(LIVE, code -> {
			code.visitVarInsn(Opcodes.ALOAD, 2);
			code.visitVarInsn(Opcodes.ASTORE, 3);
			code.visitVarInsn(Opcodes.ALOAD, 2);
			code.visitVarInsn(Opcodes.ASTORE, 3);
			code.visitInsn(Opcodes.RETURN);
		});
		assertNull(ReplacedMethodLambdas.equivalence(native_, live));
	}

	@Test void oneNativeArgumentIsReadOneWayOnly() {
		MethodNode native_ = lambda(NATIVE, code -> {
			code.visitVarInsn(Opcodes.ILOAD, 1);
			code.visitInsn(Opcodes.POP);
			code.visitVarInsn(Opcodes.ILOAD, 1);
			code.visitInsn(Opcodes.POP);
			code.visitInsn(Opcodes.RETURN);
		});
		MethodNode live = lambda(LIVE, code -> {
			code.visitVarInsn(Opcodes.ALOAD, 0);
			code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, SETTINGS, "keep", "()Z", false);
			code.visitInsn(Opcodes.POP);
			code.visitVarInsn(Opcodes.ALOAD, 0);
			code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, SETTINGS, "hold", "()Z", false);
			code.visitInsn(Opcodes.POP);
			code.visitInsn(Opcodes.RETURN);
		});
		assertNull(ReplacedMethodLambdas.equivalence(native_, live));
	}

	@Test void aLiveBodyThatDoesMoreIsAnotherBody() {
		MethodNode live = lambda(LIVE, code -> {
			liveBody(false, "turn").accept(code);
		});
		live.instructions.insert(new org.objectweb.asm.tree.InsnNode(Opcodes.NOP));
		assertNull(ReplacedMethodLambdas.equivalence(lambda(NATIVE, NATIVE_BODY), live));
	}
}
