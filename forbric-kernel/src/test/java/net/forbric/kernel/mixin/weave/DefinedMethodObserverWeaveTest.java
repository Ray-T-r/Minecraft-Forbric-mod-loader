/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.boot.DefinedMethodContracts;
import net.forbric.kernel.boot.DefinedMethodContracts.MethodContract;
import net.forbric.kernel.mixin.MixinInstructionFingerprint;
import net.forbric.kernel.transform.InjectorExecution;

/**
 * {@link DefinedMethodContracts#woven} over what the real Mixin weaves into a method shaped like the native fluid
 * {@code update}: a loop over cells that hands each cell's tracker a value. Every non-cancellable {@code @Inject} -- at the
 * tail, at the call inside the loop with the loop's tracker captured by MixinExtras' {@code @Local}, at the head, with its
 * CallbackInfo handed on as null (the handler never reads it) or made (it does), at the returns of a value method -- is left
 * out, so the method's fingerprint is its fingerprint as compiled, and each handler is named with what it writes and calls.
 * A cancellable callback, a redirect, a {@code @ModifyVariable} and a written-back {@code @Share} reference change what the
 * method does and keep the fingerprint changed. Through the ledger, a receiver of the woven class validates beside its
 * observers where the exact contract does not.
 */
class DefinedMethodObserverWeaveTest {
	private static final String POOL = "fixture/woven/Pool", CELL = POOL + "$Cell", MIXINS = "fixture.woven.mixin.";
	@TempDir static Path work;
	private static WeaveHarness.Result run;
	private static ClassNode original, woven;
	private static Path fixture;
	private static final List<URLClassLoader> LOADERS = new ArrayList<>();

	@BeforeAll static void weave() throws Exception {
		Path src = Files.createDirectories(work.resolve("src"));
		List<Path> files = new ArrayList<>();
		files.add(write(src, "fixture/woven/Probe.java", """
			package fixture.woven;
			public class Probe {
			  public static final java.util.List<String> seen = new java.util.ArrayList<>();
			  public static String run() {
			    Pool pool = new Pool();
			    pool.update("e", o -> true); pool.headed("ab"); pool.used("c"); pool.cancellable(""); pool.redirected("abc");
			    pool.modified("m"); pool.shared("s");
			    return Pool.returned(null) + "|" + Pool.returned("v") + "|splashes=" + pool.splashes + "|seen=" + seen;
			  }
			}
			"""));
		files.add(write(src, "fixture/woven/Pool.java", """
			package fixture.woven;
			public class Pool {
			  public static final class Cell { public double height; public void push(double v) { height += v; } }
			  public int splashes;
			  public void update(Object entity, java.util.function.Predicate<Object> pushed) {
			    Cell cell = new Cell();
			    for (int i = 0; i < 3; i++) { double h = i * 0.5; if (pushed.test(entity)) cell.push(h); }
			  }
			  public void headed(String s) { splashes += s.length(); }
			  public void used(String s) { splashes += 1; }
			  public static Object returned(Object a) { if (a == null) return "none"; return a; }
			  public void cancellable(String s) { splashes += 1; }
			  public void redirected(String s) { splashes += s.length(); }
			  public void modified(String s) { splashes += s.length(); }
			  public void shared(String s) { splashes += s.length(); }
			}
			"""));
		files.add(write(src, "fixture/woven/mixin/Observer.java", """
			package fixture.woven.mixin;
			import fixture.woven.*;
			import org.spongepowered.asm.mixin.*;
			import org.spongepowered.asm.mixin.injection.*;
			import org.spongepowered.asm.mixin.injection.callback.*;
			import com.llamalad7.mixinextras.sugar.Local;
			@Mixin(Pool.class) public class Observer {
			  @Shadow public int splashes;
			  @Inject(method = "update", at = @At("TAIL")) private void tail(Object e, java.util.function.Predicate<Object> p, CallbackInfo ci) { splashes += 10; }
			  @Inject(method = "update", at = @At(value = "INVOKE", target = "Lfixture/woven/Pool$Cell;push(D)V"))
			  private void cell(Object e, java.util.function.Predicate<Object> p, CallbackInfo ci, @Local Pool.Cell cell) { Probe.seen.add("cell:" + cell.height); }
			  @Inject(method = "headed", at = @At("HEAD")) private void head(String s, CallbackInfo ci) { Probe.seen.add("head:" + s); }
			  @Inject(method = "used", at = @At("TAIL")) private void used(String s, CallbackInfo ci) { Probe.seen.add("used:" + ci.getId()); }
			  @Inject(method = "returned", at = @At("RETURN")) private static void ret(Object a, CallbackInfoReturnable<Object> cir) { Probe.seen.add("ret:" + cir.getReturnValue()); }
			}
			"""));
		files.add(write(src, "fixture/woven/mixin/Changer.java", """
			package fixture.woven.mixin;
			import fixture.woven.*;
			import org.spongepowered.asm.mixin.Mixin;
			import org.spongepowered.asm.mixin.injection.*;
			import org.spongepowered.asm.mixin.injection.callback.*;
			import com.llamalad7.mixinextras.sugar.Share;
			import com.llamalad7.mixinextras.sugar.ref.LocalRef;
			@Mixin(Pool.class) public class Changer {
			  @Inject(method = "cancellable", at = @At("HEAD"), cancellable = true) private void cancel(String s, CallbackInfo ci) { if (s.isEmpty()) ci.cancel(); }
			  @Redirect(method = "redirected", at = @At(value = "INVOKE", target = "Ljava/lang/String;length()I")) private int redirect(String s) { return 7; }
			  @ModifyVariable(method = "modified", at = @At("HEAD"), argsOnly = true) private String modify(String s) { return s + "!"; }
			  @Inject(method = "shared", at = @At("HEAD")) private void share(String s, CallbackInfo ci, @Share("x") LocalRef<String> ref) { ref.set("x"); }
			}
			"""));
		Path json = work.resolve("woven.mixins.json");
		Files.writeString(json, "{\"required\":true,\"package\":\"fixture.woven.mixin\",\"mixins\":[\"Observer\",\"Changer\"]}");
		fixture = WeaveHarness.fixture(work, "woven", files, Map.of("woven.mixins.json", json));
		run = WeaveHarness.run(work, "on", fixture, List.of(new WeaveHarness.Config("woven.mixins.json", "woven", Ecosystem.FABRIC)),
				List.of(), EnvType.SERVER, "fixture.woven.Probe", "run", Map.of());
		try (var jar = new java.util.zip.ZipFile(fixture.toFile())) { original = node(jar.getInputStream(jar.getEntry(POOL + ".class")).readAllBytes()); }
		woven = node(run.defined(POOL));
	}

	@AfterAll static void close() throws Exception { for (URLClassLoader loader : LOADERS) loader.close(); }

	/** Premise: every injector wove and ran, so each method below is really the woven one. */
	@Test void everyInjectorWoveAndRan() {
		assertTrue(run.printed(WeaveHarnessMain.DONE + " none|v|splashes=23|seen=[cell:0.0, cell:0.0, cell:0.5, head:ab, used:used, ret:none, ret:v]"), run.describe());
	}

	@Test void observingCallbacksAreLeftOutAndNamed() {
		Map<String,List<String>> expected = new LinkedHashMap<>();
		expected.put("update", List.of("Observer#cell", "Observer#tail"));
		expected.put("headed", List.of("Observer#head"));
		expected.put("used", List.of("Observer#used"));
		expected.put("returned", List.of("Observer#ret", "Observer#ret"));
		Map<String,List<String>> actual = new LinkedHashMap<>();
		for (String name : expected.keySet()) {
			MethodNode before = method(original, name), after = method(woven, name);
			assertNotEquals(MixinInstructionFingerprint.hash(before), MixinInstructionFingerprint.hash(after), "premise: " + name + " was woven");
			DefinedMethodContracts.Woven weave = DefinedMethodContracts.woven(woven, after);
			assertEquals(MixinInstructionFingerprint.hash(before), weave.fingerprint(), () -> name + " without its observing callbacks is the method as compiled; woven:\n" + dump(after) + "\nleft out: " + weave.observers());
			actual.put(name, weave.observers().stream().map(o -> o.mixin().substring(MIXINS.length()) + "#" + o.handler().substring(o.handler().lastIndexOf('$') + 1)).toList());
		}
		assertEquals(expected, actual);
		DefinedMethodContracts.Woven update = DefinedMethodContracts.woven(woven, method(woven, "update"));
		assertTrue(update.observers().get(1).writes().contains(POOL + ".splashes"), "the tail handler's own write is listed: " + update.observers().get(1));
		assertTrue(update.observers().get(0).calls().stream().noneMatch(call -> call.startsWith(CELL + ".")), "the cell handler reads its tracker, calls none of it: " + update.observers().get(0));
	}

	@Test void callbacksThatChangeTheMethodKeepItsFingerprintChangedAndAreNamed() {
		for (String name : List.of("cancellable", "redirected", "modified", "shared")) {
			MethodNode before = method(original, name), after = method(woven, name);
			DefinedMethodContracts.Woven weave = DefinedMethodContracts.woven(woven, after);
			assertNotEquals(MixinInstructionFingerprint.hash(before), weave.fingerprint(), name);
			if (!name.equals("shared")) assertTrue(weave.observers().isEmpty(), name + ": " + weave.observers());
			assertTrue(weave.merged().stream().anyMatch(id -> id.startsWith(MIXINS + "Changer#")), name + " names the handler that changed it: " + weave.merged());
		}
	}

	/** The same callbacks unmerged -- no {@code @MixinMerged} on their handlers -- are nobody's observers. */
	@Test void onlyAHandlerMixinMergedIsAnObserver() throws Exception {
		ClassNode unmerged = node(run.defined(POOL));
		for (MethodNode handler : unmerged.methods) handler.visibleAnnotations = null;
		DefinedMethodContracts.Woven weave = DefinedMethodContracts.woven(unmerged, method(unmerged, "update"));
		assertNotEquals(MixinInstructionFingerprint.hash(method(original, "update")), weave.fingerprint());
		assertTrue(weave.observers().isEmpty());
	}

	/** Through the ledger a definition fills: the exact contract fails on the woven class, and holds beside its observers. */
	@Test void aWovenReceiverValidatesBesideItsObservers() throws Throwable {
		byte[] bytes = run.defined(POOL);
		URLClassLoader parent = new URLClassLoader(new URL[]{fixture.toUri().toURL(), Path.of(WeaveHarness.mixinExtrasJar()).toUri().toURL()}, getClass().getClassLoader());
		LOADERS.add(parent);
		ClassLoader loader = InjectorExecution.load(Map.of(POOL, bytes), parent);
		Class<?> pool = loader.loadClass(POOL.replace('/', '.'));
		DefinedMethodContracts.observe(loader, pool.getName(), bytes);
		Object receiver = pool.getConstructor().newInstance();
		MethodNode update = method(original, "update"), headed = method(original, "headed"), changed = method(original, "redirected");
		MethodContract asCompiled = new MethodContract(POOL, update.name, update.desc, DefinedMethodContracts.fingerprint(update));
		assertFalse(DefinedMethodContracts.validates(receiver, asCompiled), "premise: the woven body is not the compiled one");
		List<DefinedMethodContracts.Observer> beside = DefinedMethodContracts.validatesBeside(receiver, asCompiled);
		assertNotNull(beside);
		assertEquals(List.of("cell", "tail"), beside.stream().map(o -> o.handler().substring(o.handler().lastIndexOf('$') + 1)).toList());
		assertNotNull(DefinedMethodContracts.validatesBeside(receiver, new MethodContract(POOL, headed.name, headed.desc, DefinedMethodContracts.fingerprint(headed))));
		MethodContract redirected = new MethodContract(POOL, changed.name, changed.desc, DefinedMethodContracts.fingerprint(changed));
		assertNull(DefinedMethodContracts.validatesBeside(receiver, redirected), "a redirect is no observer");
		assertTrue(DefinedMethodContracts.mergedCalls(receiver, redirected).stream().anyMatch(id -> id.startsWith(MIXINS + "Changer#")));
		MethodNode unwoven = method(woven, "update");
		MethodContract current = new MethodContract(POOL, unwoven.name, unwoven.desc, DefinedMethodContracts.fingerprint(unwoven));
		assertEquals(List.of(), DefinedMethodContracts.validatesBeside(receiver, current), "an exact match stands beside nothing");
	}

	/** An overridable virtual handler on a non-final class stands for that class itself, not a subclass that could override it. */
	@Test void aVirtualMergedHandlerDoesNotValidateOnASubclass() throws Throwable {
		String base = "fixture/sub/Base", sub = "fixture/sub/Sub";
		String ci = "org/spongepowered/asm/mixin/injection/callback/CallbackInfo";
		String mergedDesc = "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;";
		ClassNode baseNode = new ClassNode();
		baseNode.version = Opcodes.V21; baseNode.access = Opcodes.ACC_PUBLIC; baseNode.name = base; baseNode.superName = "java/lang/Object";
		MethodNode init = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		init.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false));
		init.instructions.add(new InsnNode(Opcodes.RETURN));
		baseNode.methods.add(init);
		MethodNode plain = new MethodNode(Opcodes.ACC_PUBLIC, "work", "()V", null, null);
		plain.instructions.add(new InsnNode(Opcodes.RETURN));
		MethodContract asCompiled = new MethodContract(base, "work", "()V", DefinedMethodContracts.fingerprint(plain));
		MethodNode work = new MethodNode(Opcodes.ACC_PUBLIC, "work", "()V", null, null);
		work.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		work.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		work.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, base, "handler$obs", "(L" + ci + ";)V", false));
		work.instructions.add(new InsnNode(Opcodes.RETURN));
		MethodNode handler = new MethodNode(Opcodes.ACC_PUBLIC, "handler$obs", "(L" + ci + ";)V", null, null);
		AnnotationNode ann = new AnnotationNode(mergedDesc);
		ann.values = List.of("mixin", "fixture.sub.ObsMixin");
		handler.visibleAnnotations = List.of(ann);
		handler.instructions.add(new InsnNode(Opcodes.RETURN));
		baseNode.methods.addAll(List.of(work, handler));
		ClassNode subNode = new ClassNode();
		subNode.version = Opcodes.V21; subNode.access = Opcodes.ACC_PUBLIC; subNode.name = sub; subNode.superName = base;
		MethodNode subInit = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		subInit.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		subInit.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, base, "<init>", "()V", false));
		subInit.instructions.add(new InsnNode(Opcodes.RETURN));
		subNode.methods.add(subInit);
		byte[] baseBytes = writeClass(baseNode), subBytes = writeClass(subNode);
		ClassLoader loader = InjectorExecution.load(Map.of(base, baseBytes, sub, subBytes), getClass().getClassLoader());
		DefinedMethodContracts.observe(loader, base.replace('/', '.'), baseBytes);
		DefinedMethodContracts.observe(loader, sub.replace('/', '.'), subBytes);
		Object baseInstance = loader.loadClass(base.replace('/', '.')).getConstructor().newInstance();
		Object subInstance = loader.loadClass(sub.replace('/', '.')).getConstructor().newInstance();
		assertNotNull(DefinedMethodContracts.validatesBeside(baseInstance, asCompiled), "exact class cannot override its own virtual handler");
		assertNull(DefinedMethodContracts.validatesBeside(subInstance, asCompiled), "a subclass could override a non-final virtual handler");
	}

	/** A parameter slot is never treated as a callback-owned prelude local. */
	@Test void aParameterSlotIsNotTreatedAsACallbackPrelude() {
		String ownerName = "fixture/param/Host";
		String ci = "org/spongepowered/asm/mixin/injection/callback/CallbackInfo";
		String mergedDesc = "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;";
		ClassNode owner = new ClassNode();
		owner.version = Opcodes.V21; owner.access = Opcodes.ACC_PUBLIC; owner.name = ownerName; owner.superName = "java/lang/Object";
		MethodNode handler = new MethodNode(Opcodes.ACC_PRIVATE, "handler$p", "(L" + ci + ";)V", null, null);
		AnnotationNode ann = new AnnotationNode(mergedDesc);
		ann.values = List.of("mixin", "fixture.param.ParamMixin");
		handler.visibleAnnotations = List.of(ann);
		handler.instructions.add(new InsnNode(Opcodes.RETURN));
		MethodNode method = new MethodNode(Opcodes.ACC_PUBLIC, "step", "(L" + ci + ";Z)V", null, null);
		LabelNode skip = new LabelNode();
		method.instructions.add(new VarInsnNode(Opcodes.ILOAD, 2));
		method.instructions.add(new JumpInsnNode(Opcodes.IFEQ, skip));
		method.instructions.add(new TypeInsnNode(Opcodes.NEW, ci));
		method.instructions.add(new InsnNode(Opcodes.DUP));
		method.instructions.add(new LdcInsnNode("step"));
		method.instructions.add(new InsnNode(Opcodes.ICONST_0));
		method.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, ci, "<init>", "(Ljava/lang/String;Z)V", false));
		method.instructions.add(new VarInsnNode(Opcodes.ASTORE, 1));
		method.instructions.add(skip);
		method.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Thread", "onSpinWait", "()V", false));
		method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
		method.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, ownerName, "handler$p", "(L" + ci + ";)V", false));
		method.instructions.add(new InsnNode(Opcodes.RETURN));
		owner.methods.addAll(List.of(method, handler));
		DefinedMethodContracts.Woven weave = DefinedMethodContracts.woven(owner, method);
		assertTrue(weave.observers().isEmpty(), "parameter slot 1 may hold a caller-supplied CallbackInfo on the untaken branch");
	}

	/** A native @MixinMerged handler or one that reaches a same-class native helper has an unknown body and is never an observer. */
	@Test void aNativeMergedHandlerOrNativeHelperIsNeverAnObserver() {
		String ownerName = "fixture/nat/Host";
		String ci = "org/spongepowered/asm/mixin/injection/callback/CallbackInfo";
		String mergedDesc = "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;";
		// Case 1: handler itself is native
		ClassNode direct = new ClassNode();
		direct.version = Opcodes.V21; direct.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL; direct.name = ownerName; direct.superName = "java/lang/Object";
		MethodNode nativeHandler = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_NATIVE, "handler$nat", "(L" + ci + ";)V", null, null);
		AnnotationNode ann1 = new AnnotationNode(mergedDesc); ann1.values = List.of("mixin", "fixture.nat.NatMixin");
		nativeHandler.visibleAnnotations = List.of(ann1);
		MethodNode m1 = new MethodNode(Opcodes.ACC_PUBLIC, "work", "()V", null, null);
		m1.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		m1.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		m1.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, ownerName, "handler$nat", "(L" + ci + ";)V", false));
		m1.instructions.add(new InsnNode(Opcodes.RETURN));
		direct.methods.addAll(List.of(m1, nativeHandler));
		assertTrue(DefinedMethodContracts.woven(direct, m1).observers().isEmpty(), "native handler cannot be proved an observer");
		// Case 2: non-native handler calling a same-class private native helper
		ClassNode indirect = new ClassNode();
		indirect.version = Opcodes.V21; indirect.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL; indirect.name = ownerName; indirect.superName = "java/lang/Object";
		MethodNode nativeHelper = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_NATIVE, "secretMutate", "()V", null, null);
		MethodNode handler = new MethodNode(Opcodes.ACC_PRIVATE, "handler$wrap", "(L" + ci + ";)V", null, null);
		AnnotationNode ann2 = new AnnotationNode(mergedDesc); ann2.values = List.of("mixin", "fixture.nat.NatMixin");
		handler.visibleAnnotations = List.of(ann2);
		handler.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		handler.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, ownerName, "secretMutate", "()V", false));
		handler.instructions.add(new InsnNode(Opcodes.RETURN));
		MethodNode m2 = new MethodNode(Opcodes.ACC_PUBLIC, "work", "()V", null, null);
		m2.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		m2.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		m2.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, ownerName, "handler$wrap", "(L" + ci + ";)V", false));
		m2.instructions.add(new InsnNode(Opcodes.RETURN));
		indirect.methods.addAll(List.of(m2, handler, nativeHelper));
		assertTrue(DefinedMethodContracts.woven(indirect, m2).observers().isEmpty(), "handler reaching a same-class native helper cannot be proved an observer");
	}

	/** A callback woven inside an enclosing tryCatchBlock could throw into the catch handler and alter control flow. */
	@Test void aCallbackInsideATryCatchBlockIsNotAnObserver() {
		String ownerName = "fixture/trycatch/Host";
		String ci = "org/spongepowered/asm/mixin/injection/callback/CallbackInfo";
		String mergedDesc = "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;";
		ClassNode owner = new ClassNode();
		owner.version = Opcodes.V21; owner.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL; owner.name = ownerName; owner.superName = "java/lang/Object";
		MethodNode handler = new MethodNode(Opcodes.ACC_PRIVATE, "handler$tc", "(L" + ci + ";)V", null, null);
		AnnotationNode ann = new AnnotationNode(mergedDesc); ann.values = List.of("mixin", "fixture.trycatch.TryMixin");
		handler.visibleAnnotations = List.of(ann);
		handler.instructions.add(new InsnNode(Opcodes.RETURN));
		MethodNode method = new MethodNode(Opcodes.ACC_PUBLIC, "work", "()V", null, null);
		LabelNode tryStart = new LabelNode(), tryEnd = new LabelNode(), catchHandler = new LabelNode(), done = new LabelNode();
		method.tryCatchBlocks.add(new TryCatchBlockNode(tryStart, tryEnd, catchHandler, "java/lang/RuntimeException"));
		method.instructions.add(tryStart);
		method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		method.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		method.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, ownerName, "handler$tc", "(L" + ci + ";)V", false));
		method.instructions.add(tryEnd);
		method.instructions.add(new JumpInsnNode(Opcodes.GOTO, done));
		method.instructions.add(catchHandler);
		method.instructions.add(new InsnNode(Opcodes.POP));
		method.instructions.add(done);
		method.instructions.add(new InsnNode(Opcodes.RETURN));
		owner.methods.addAll(List.of(method, handler));
		assertTrue(DefinedMethodContracts.woven(owner, method).observers().isEmpty(), "a callback guarded by an enclosing tryCatchBlock is not treated as an observer");
	}

	private static byte[] writeClass(ClassNode node) {
		var writer = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		node.accept(writer);
		return writer.toByteArray();
	}

	private static MethodNode method(ClassNode owner, String name) {
		return owner.methods.stream().filter(m -> m.name.equals(name) && (m.access & Opcodes.ACC_SYNTHETIC) == 0).findFirst().orElseThrow();
	}
	private static String dump(MethodNode method) {
		var printer = new org.objectweb.asm.util.Textifier();
		method.accept(new org.objectweb.asm.util.TraceMethodVisitor(printer));
		var out = new java.io.StringWriter();
		printer.print(new java.io.PrintWriter(out));
		return out.toString();
	}
	private static ClassNode node(byte[] bytes) { ClassNode node = new ClassNode(); new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES); return node; }
	private static Path write(Path root, String path, String source) throws Exception {
		Path file = root.resolve(path); Files.createDirectories(file.getParent()); Files.writeString(file, source); return file;
	}
}
