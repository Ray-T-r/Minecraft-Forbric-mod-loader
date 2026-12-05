/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The second evidence InsertedLambdaArgumentShim acts on: the class the mod was compiled against declares the lambda in
 * the shape the handler was written for, and the merged class has that lambda only with an argument inserted. The pruner
 * never saw the native shape — both carriers' bodies have the inserted argument (Screenshot.grab's
 * {@code lambda$grab$3} takes a {@code ScreenshotEvent} on MinecraftForge and NeoForge, not on Fabric), and it dropped
 * the other carrier's — so its record alone named nothing, Mixin rejected the handler's descriptor and Essential's whole
 * screenshot-capture mixin failed. The fixture is invented: a camera whose lambda gained an {@code Object}.
 */
@ResourceLock("system-properties")
@org.junit.jupiter.api.extension.ExtendWith(net.forbric.kernel.mixin.VanillaLambdaReference.class)
class InsertedLambdaNativeShapeTest {
	private static final String LAMBDA = "lambda$snap$3", LENS = "spry/Lens";
	private static final String OLD = "(ILjava/lang/String;)V", NEW = "(ILjava/lang/Object;Ljava/lang/String;)V";

	public static class Photographer {
		public static Object[] seen;
		private static void onSnap(int frame, String name, CallbackInfo callback) { seen = new Object[] {frame, name, callback}; }
	}

	@AfterEach void clear() {
		System.clearProperty(InsertedLambdaArgumentShim.NATIVE_SHAPES);
	}

	/** The other carrier's body was pruned, the native shape never was: a bare name and a spelled one both move. */
	@Test
	void aLambdaBothCarriersWidenedMovesWhereItsNativeShapeIsTheHandlers() throws Exception {
		String owner = "spry/CameraPruned";
		net.forbric.kernel.mixin.VanillaLambdaReference.declare(owner, LAMBDA, "(ILjava/lang/Integer;Ljava/lang/String;)V");
		for (List<String> selectors : List.of(List.of(LAMBDA), List.of(LAMBDA + OLD))) {
			ClassNode mixin = mixin(owner, selectors, "L" + LENS + ";open()V"), target = target(owner, true);
			assertEquals(1, InsertedLambdaArgumentShim.adapt(mixin, n -> target, natives(owner, OLD)), selectors.toString());
			assertEquals(List.of(LAMBDA + NEW), MixinFit.stringList(MixinFit.value(MixinFit.injectorOf(method(mixin, "forbric$expanded$onSnap")), "method")));
		}
	}

	/** A lambda the merge carried once, with the argument inserted: no pruner record at all. */
	@Test
	void aLambdaCarriedOnceWithAnInsertedArgumentMovesToo() throws Exception {
		String owner = "spry/CameraOnce";
		ClassNode mixin = mixin(owner, List.of(LAMBDA), "L" + LENS + ";open()V"), target = target(owner, true);
		assertEquals(1, InsertedLambdaArgumentShim.adapt(mixin, n -> target, natives(owner, OLD)));
		// The JVM runs the shim: the inserted argument is skipped, the rest reach the handler in order.
		byte[] bytes = StagedFabricMixinFixture.bytes(mixin);
		Class<?> defined = new ClassLoader(getClass().getClassLoader()) {
			Class<?> define() { return defineClass(mixin.name.replace('/', '.'), bytes, 0, bytes.length); }
		}.define();
		var invoke = defined.getDeclaredMethod("forbric$expanded$onSnap", int.class, Object.class, String.class, CallbackInfo.class);
		invoke.setAccessible(true);
		CallbackInfo callback = new CallbackInfo("snap", false);
		invoke.invoke(null, 7, new Object(), "flash", callback);
		assertArrayEquals(new Object[] {7, "flash", callback}, (Object[]) defined.getField("seen").get(null));
	}

	@Test
	void withoutTheNativeShapeOrWithItStillInTheMergedClassNothingMoves() throws Exception {
		String owner = "spry/CameraRefused";
		ClassNode target = target(owner, true);
		assertEquals(0, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA), "L" + LENS + ";open()V"), n -> target, n -> null),
				"no class the mod was compiled against");
		assertEquals(0, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA), "L" + LENS + ";open()V"), n -> target, natives(owner, NEW)),
				"natively the lambda already has the merged shape");
		assertEquals(0, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA + OLD), "L" + LENS + ";open()V"), n -> target, n -> null),
				"a spelled shape no class declares");
		ClassNode both = target(owner, true);
		MethodNode old = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, LAMBDA, OLD, null, null);
		old.instructions.add(new InsnNode(Opcodes.RETURN));
		both.methods.add(old);
		assertEquals(0, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA + OLD), "L" + LENS + ";open()V"), n -> both, natives(owner, OLD)),
				"the native shape is still in the merged class: it binds as written");
	}

	/** A lambda of the same name that does not make the anchored call is another lambda, not this one widened. */
	@Test
	void aLiveLambdaWithoutTheAnchorIsNotTheNativeOne() throws Exception {
		String owner = "spry/CameraDrifted";
		ClassNode target = target(owner, false);
		assertEquals(0, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA), "L" + LENS + ";open()V"), n -> target, natives(owner, OLD)));
	}

	/** The control: with the second evidence switched off the handler stays as written, as before. */
	@Test
	void switchedOffTheNativeShapeIsNoEvidence() throws Exception {
		System.setProperty(InsertedLambdaArgumentShim.NATIVE_SHAPES, "off");
		String owner = "spry/CameraOff";
		ClassNode target = target(owner, true);
		assertEquals(0, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA), "L" + LENS + ";open()V"), n -> target, natives(owner, OLD)));
		assertEquals(0, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA + OLD), "L" + LENS + ";open()V"), n -> target, natives(owner, OLD)));
	}

	/**
	 * NeoForge's SoundEngine.lambda$play$4 in miniature: the carrier's lambda takes this and an inserted argument, so it is
	 * an instance method where the native one is static, and it makes a call after the native body (the event it posts).
	 * The handler is static and anchors at the TAIL, as the mod was written. Mixin itself injects a static callback into
	 * an instance method, and its TAIL is the live lambda's last return: the shim follows it there and stays static.
	 */
	@Test
	void aStaticHandlerFollowsALambdaTheCarrierMadeAnInstanceMethodAtItsTail() throws Exception {
		String owner = "spry/CameraTail";
		ClassNode mixin = mixin(owner, List.of(LAMBDA), at("TAIL")), target = widened(owner, 0, "snap", "open", "flash");
		assertEquals(1, InsertedLambdaArgumentShim.adapt(mixin, n -> target, natives(owner, OLD, "snap", "open")));
		MethodNode shim = method(mixin, "forbric$expanded$onSnap");
		assertEquals(List.of(LAMBDA + NEW), MixinFit.stringList(MixinFit.value(MixinFit.injectorOf(shim), "method")));
		assertTrue((shim.access & Opcodes.ACC_STATIC) != 0, "the shim keeps the handler's static: Mixin injects it into the instance lambda");
		assertEquals("(ILjava/lang/Object;Ljava/lang/String;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", shim.desc);
		byte[] bytes = StagedFabricMixinFixture.bytes(mixin);
		Class<?> defined = new ClassLoader(getClass().getClassLoader()) {
			Class<?> define() { return defineClass(mixin.name.replace('/', '.'), bytes, 0, bytes.length); }
		}.define();
		var invoke = defined.getDeclaredMethod("forbric$expanded$onSnap", int.class, Object.class, String.class, CallbackInfo.class);
		invoke.setAccessible(true);
		CallbackInfo callback = new CallbackInfo("snap", false);
		invoke.invoke(null, 7, new Object(), "flash", callback);
		assertArrayEquals(new Object[] {7, "flash", callback}, (Object[]) defined.getField("seen").get(null));
	}

	/** The static rule alone, at an anchored call: a static handler is Mixin's to inject into an instance lambda. */
	@Test
	void aStaticHandlerFollowsTheInstanceLambdaAtItsAnchoredCall() throws Exception {
		String owner = "spry/CameraInstanceCall";
		ClassNode target = widened(owner, 0, "snap", "open", "flash");
		assertEquals(1, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA), "L" + LENS + ";open()V"), n -> target, natives(owner, OLD)));
	}

	/** HEAD is the live lambda's first instruction and RETURN its returns, as Mixin finds them: they move like the TAIL. */
	@Test
	void headAndReturnAnchorsMoveLikeTheTail() throws Exception {
		String owner = "spry/CameraEdges";
		for (int access : new int[] {Opcodes.ACC_STATIC, 0}) {
			ClassNode target = widened(owner, access, "snap", "open", "flash");
			for (AnnotationNode at : List.of(at("HEAD"), at("RETURN"), at("RETURN", "ordinal", 0), at("TAIL", "shift", shift("NONE"))))
				assertEquals(1, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA), at), n -> target, natives(owner, OLD, "snap", "open")),
						at.values + " static=" + (access != 0));
		}
	}

	/**
	 * An edge names no call of the lambda's, so the live lambda must prove it is the native one: every call the native
	 * body makes, in order, among the live body's, and a method of the same name making both lambdas. A lambda the
	 * numbering drifted onto (no lens opened), a native body that makes no call, another maker, a second return the
	 * ordinal names that is not there, a shift or arguments Mixin's edge points do not take: nothing moves.
	 */
	@Test
	void anEdgeMovesOnlyOntoTheLambdaTheNativeBodyProvesItIs() throws Exception {
		String owner = "spry/CameraEdgeRefused";
		Function<String, ClassNode> natives = natives(owner, OLD, "snap", "open");
		assertEquals(0, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA), at("TAIL")), n -> widened(owner, 0, "snap", "flash"), natives),
				"the live lambda never opens the lens: another lambda under the name");
		assertEquals(0, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA), at("TAIL")), n -> widened(owner, 0, "snap", "close", "open", "flash"),
				natives(owner, OLD, "snap", "open", "close")), "the native calls out of order");
		assertEquals(1, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA), at("TAIL")), n -> widened(owner, 0, "snap", "open", "flash", "close"),
				natives(owner, OLD, "snap", "open", "close")), "the same calls in order, the carrier's between them");
		assertEquals(0, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA), at("TAIL")), n -> widened(owner, 0, "snap", "open", "flash"), natives(owner, OLD, "snap")),
				"a native body that makes no call proves nothing");
		assertEquals(0, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA), at("TAIL")), n -> widened(owner, 0, "develop", "open", "flash"), natives),
				"made by another method");
		assertEquals(0, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA), at("TAIL")), n -> widened(owner, 0, "snap", "open", "flash"), n -> null),
				"no class the mod was compiled against");
		assertEquals(0, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA), at("RETURN", "ordinal", 1)), n -> widened(owner, 0, "snap", "open", "flash"), natives),
				"one return, ordinal 1");
		assertEquals(0, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA), at("TAIL", "shift", shift("BEFORE"))), n -> widened(owner, 0, "snap", "open", "flash"), natives),
				"a shifted edge");
		assertEquals(0, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA), at("TAIL", "args", List.of("x"))), n -> widened(owner, 0, "snap", "open", "flash"), natives),
				"arguments");
		assertEquals(0, InsertedLambdaArgumentShim.adapt(mixin(owner, List.of(LAMBDA), at("CONSTANT", "args", List.of("intValue=1"))), n -> widened(owner, 0, "snap", "open", "flash"), natives),
				"a point that is neither a call nor an edge");
	}

	/** Mixin's other half of the rule: an instance handler is never injected into a static lambda, at a call or an edge. */
	@Test
	void anInstanceHandlerNeverMovesOntoAStaticLambda() throws Exception {
		String owner = "spry/CameraInstanceHandler";
		ClassNode target = widened(owner, Opcodes.ACC_STATIC, "snap", "open", "flash");
		for (Object anchor : List.of("L" + LENS + ";open()V", at("TAIL"))) {
			for (boolean instance : new boolean[] {false, true}) {
				ClassNode mixin = anchor instanceof String s ? mixin(owner, List.of(LAMBDA), s) : mixin(owner, List.of(LAMBDA), (AnnotationNode) anchor);
				if (instance) method(mixin, "onSnap").access &= ~Opcodes.ACC_STATIC;
				assertEquals(instance ? 0 : 1, InsertedLambdaArgumentShim.adapt(mixin, n -> target, natives(owner, OLD, "snap", "open")),
						anchor + " instance handler=" + instance);
			}
		}
	}

	// ---------------------------------------------------------------------------------------------------------------

	private ClassNode mixin(String owner, List<String> selectors, String anchor) throws Exception {
		return mixin(owner, selectors, at("INVOKE", "target", anchor));
	}

	/** An {@code @At} of {@code value}, with more {@code key, value} pairs. */
	private static AnnotationNode at(String value, Object... more) {
		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new ArrayList<>(List.of("value", value));
		at.values.addAll(List.of(more));
		return at;
	}

	private static String[] shift(String shift) {
		return new String[] {"Lorg/spongepowered/asm/mixin/injection/At$Shift;", shift};
	}

	private ClassNode mixin(String owner, List<String> selectors, AnnotationNode at) throws Exception {
		ClassNode node;
		try (var in = Photographer.class.getResourceAsStream("InsertedLambdaNativeShapeTest$Photographer.class")) {
			node = MixinFit.parse(in.readAllBytes());
		}
		node.nestHostClass = null;
		node.innerClasses.clear();
		AnnotationNode mixin = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		mixin.values = new ArrayList<>(List.of("value", List.of(Type.getObjectType(owner))));
		node.invisibleAnnotations = new ArrayList<>(List.of(mixin));
		AnnotationNode inject = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");
		inject.values = new ArrayList<>(List.of("method", new ArrayList<>(selectors), "at", List.of(at)));
		method(node, "onSnap").visibleAnnotations = new ArrayList<>(List.of(inject));
		return node;
	}

	/** The merged camera: its one lambda of the name took an {@code Object} after the frame; it opens the lens when {@code anchored}. */
	private static ClassNode target(String owner, boolean anchored) {
		ClassNode target = new ClassNode();
		target.name = owner;
		target.superName = "java/lang/Object";
		MethodNode lambda = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, LAMBDA, NEW, null, null);
		lambda.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, LENS, anchored ? "open" : "close", "()V", false));
		lambda.instructions.add(new InsnNode(Opcodes.RETURN));
		target.methods.add(lambda);
		MethodNode caller = new MethodNode(Opcodes.ACC_PUBLIC, "snap", "()V", null, null);
		caller.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, owner, LAMBDA, NEW, false));
		caller.instructions.add(new InsnNode(Opcodes.RETURN));
		target.methods.add(caller);
		return target;
	}

	/** The camera the mod was compiled against: the lambda of that name with {@code desc}. */
	private static Function<String, ClassNode> natives(String owner, String desc) {
		return name -> {
			if (!name.equals(owner)) return null;
			ClassNode node = new ClassNode();
			node.name = owner;
			node.superName = "java/lang/Object";
			MethodNode lambda = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, LAMBDA, desc, null, null);
			lambda.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, LENS, "open", "()V", false));
			lambda.instructions.add(new InsnNode(Opcodes.RETURN));
			node.methods.add(lambda);
			return node;
		};
	}

	/**
	 * The merged camera with its one lambda of the name taking an {@code Object} after the frame: {@code access} beside
	 * private ({@code 0}: an instance method, as a lambda that captures {@code this} is), its body calling the lens's
	 * {@code calls} in order, and {@code referrer} the method that makes it.
	 */
	private static ClassNode widened(String owner, int access, String referrer, String... calls) {
		return camera(owner, access, NEW, referrer, calls);
	}

	/** The camera the mod was compiled against: the static lambda with {@code desc}, calling {@code calls}, made by {@code referrer}. */
	private static Function<String, ClassNode> natives(String owner, String desc, String referrer, String... calls) {
		return name -> name.equals(owner) ? camera(owner, Opcodes.ACC_STATIC, desc, referrer, calls) : null;
	}

	private static ClassNode camera(String owner, int access, String desc, String referrer, String... calls) {
		ClassNode target = new ClassNode();
		target.name = owner;
		target.superName = "java/lang/Object";
		MethodNode lambda = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC | access, LAMBDA, desc, null, null);
		for (String call : calls) lambda.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, LENS, call, "()V", false));
		lambda.instructions.add(new InsnNode(Opcodes.RETURN));
		target.methods.add(lambda);
		MethodNode caller = new MethodNode(Opcodes.ACC_PUBLIC, referrer, "()V", null, null);
		boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;
		caller.instructions.add(new MethodInsnNode(isStatic ? Opcodes.INVOKESTATIC : Opcodes.INVOKEVIRTUAL, owner, LAMBDA, desc, false));
		caller.instructions.add(new InsnNode(Opcodes.RETURN));
		target.methods.add(caller);
		return target;
	}

	private static MethodNode method(ClassNode node, String name) {
		return StagedFabricMixinFixture.method(node, name);
	}
}
