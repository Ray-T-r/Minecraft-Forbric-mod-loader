/*
 * Copyright 2026 The Forbric Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.forbric.kernel.transform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;

import net.fabricmc.api.EnvType;
import net.forbric.kernel.ExpectCaught;

/**
 * Proves {@link GuestMixinPluginGuard} actually contains a throwing plugin — by DEFINING the transformed class and
 * calling it, not by inspecting the bytecode it produced.
 *
 * <p>An untested guard is the thing most likely not to guard, and this one is load-bearing: Mixin guards plugin
 * INSTANTIATION but not the calls, so a throw out of {@code shouldApplyMixin} or {@code acceptTargets} propagates
 * through {@code select()} and aborts config preparation for the WHOLE instance. Both plugins in this instance hit
 * it — mixinconstraints with an {@code IncompatibleClassChangeError} (which then killed the client in
 * {@code Options.<init>} with an unrelated NPE), CustomSkinLoader with an unresolvable {@code SkinManager$3}
 * (boot dead, no crash report).
 *
 * <p>Defining the class also checks something no inspection can: the wrapper's stack map frames are written BY
 * HAND (COMPUTE_FRAMES would need to resolve guest types through a loader this transformer does not have), so a
 * wrong frame is a VerifyError at definition time. Every test here loads the class, so every test pays that check.
 */
class GuestMixinPluginGuardTest {
	private static final String PLUGIN_INTERFACE = "org/spongepowered/asm/mixin/extensibility/IMixinConfigPlugin";
	private static final String NAME = "com.example.GuestPlugin";

	private final GuestMixinPluginGuard guard = new GuestMixinPluginGuard();

	/** Fail OPEN: the plugin threw, so behave as if it had no opinion and apply the mixin. */
	@Test
	void aThrowingShouldApplyMixinAnswersTrueInsteadOfPropagating() throws Exception {
		Object plugin = guarded(true);
		Method m = plugin.getClass().getMethod("shouldApplyMixin", String.class, String.class);

		assertTrue((boolean) m.invoke(plugin, "target", "mixin"),
				"a plugin that throws must be treated as absent — dropping the mixin instead would silently remove "
						+ "behaviour the plugin would have allowed");
	}

	/** And a plugin that works keeps its answer: the guard must not turn every 'no' into a 'yes'. */
	@Test
	void aWorkingPluginKeepsItsOwnAnswer() throws Exception {
		Object plugin = guarded(false);
		Method m = plugin.getClass().getMethod("shouldApplyMixin", String.class, String.class);

		assertFalse((boolean) m.invoke(plugin, "target", "mixin"),
				"the guard only catches; it must not change a successful answer");
	}

	/** The object-returning queries fail open as null — CustomSkinLoader's case was acceptTargets. */
	@Test
	void aThrowingAcceptTargetsAnswersNull() throws Exception {
		Object plugin = guarded(true);
		Method m = plugin.getClass().getMethod("acceptTargets", java.util.Set.class, java.util.Set.class);

		assertNull(m.invoke(plugin, java.util.Set.of(), java.util.Set.of()));
	}

	/** A void hook that throws simply returns. */
	@Test
	void aThrowingOnLoadReturnsQuietly() throws Exception {
		Object plugin = guarded(true);
		plugin.getClass().getMethod("onLoad", String.class).invoke(plugin, "pkg");
	}

	/** The original body is kept, renamed and made private, so nothing is lost — only wrapped. */
	@Test
	void theOriginalBodySurvivesUnderAPrivateAlias() throws Exception {
		Class<?> type = guarded(true).getClass();

		Method alias = type.getDeclaredMethod("forbric$unguarded$shouldApplyMixin", String.class, String.class);
		assertNotNull(alias);
		assertTrue(java.lang.reflect.Modifier.isPrivate(alias.getModifiers()),
				"the unguarded body must not stay callable from outside");
	}

	/** A class that is not a mixin config plugin is not this transformer's business. */
	@Test
	void aClassThatIsNotAPluginIsUntouched() {
		byte[] in = pluginClass(true, false);
		assertSame(in, guard.transform(NAME, in, ctx()));
	}

	/**
	 * A plugin library's interface whose default methods are the plugin (cicada's {@code CompatMixinPlugin}; mods'
	 * plugins only implement it): the guarded defaults still reach their own bodies. Before, the wrapper called the
	 * interface's private alias through a plain method reference, every call threw IncompatibleClassChangeError, and
	 * the guard answered for the plugin: a veto became an approval.
	 */
	@Test
	void anInterfacePluginsDefaultMethodsKeepTheirAnswers() throws Exception {
		for (boolean throwing : new boolean[] {false, true}) {
			byte[] api = guard.transform(API.replace('/', '.'), interfacePlugin(throwing), ctx());
			assertNotSame(interfacePlugin(throwing), api, "the interface's defaults are guarded");
			Object plugin = defineWithApi(api);
			Method should = plugin.getClass().getMethod("shouldApplyMixin", String.class, String.class);
			assertEquals(throwing, (boolean) should.invoke(plugin, "target", "mixin"),
					throwing ? "a throwing default fails open" : "a working default keeps its veto");
		}
	}

	private static final String API = "com/example/GuestPluginApi", IMPL = "com/example/GuestPluginImpl";

	/** {@code interface GuestPluginApi extends IMixinConfigPlugin} with a default {@code shouldApplyMixin} answering false or throwing. */
	private static byte[] interfacePlugin(boolean throwing) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, API, null, "java/lang/Object",
				new String[] {PLUGIN_INTERFACE});
		body(cw, "shouldApplyMixin", "(Ljava/lang/String;Ljava/lang/String;)Z", throwing, Opcodes.ICONST_0, Opcodes.IRETURN);
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** Defines the guarded interface and a class implementing it with nothing of its own, and instantiates that. */
	private static Object defineWithApi(byte[] api) throws Exception {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, IMPL, null, "java/lang/Object", new String[] {API});
		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(0, 0);
		ctor.visitEnd();
		cw.visitEnd();
		byte[] impl = cw.toByteArray();
		ClassLoader loader = new ClassLoader(GuestMixinPluginGuardTest.class.getClassLoader()) {
			@Override protected Class<?> findClass(String name) throws ClassNotFoundException {
				byte[] b = name.equals(API.replace('/', '.')) ? api : name.equals(IMPL.replace('/', '.')) ? impl : null;
				if (b == null) throw new ClassNotFoundException(name);
				return defineClass(name, b, 0, b.length);
			}
		};
		return Class.forName(IMPL.replace('/', '.'), true, loader).getDeclaredConstructor().newInstance();
	}

	// --- a plugin that leaves methods out, as Mixin 0.17.4's defaults allow -----------------------------------------

	/**
	 * Boids' plugin implements {@code shouldApplyMixin} alone — complete against sponge-mixin 0.17.4, which Fabric
	 * Loader 0.19.5 and NeoForge 26.2.0.93 ship and where every plugin method is a default. On the kernel's 0.17.3 the
	 * interface methods are abstract, and Mixin's first call, {@code onLoad}, was an AbstractMethodError the guard
	 * could not catch (it wraps declared methods). Called through the interface, the way {@code PluginHandle} calls it.
	 */
	@Test
	void aPluginThatImplementsOneMethodAnswersTheOthersWithTheInterfaceDefaults() throws Exception {
		IMixinConfigPlugin plugin = (IMixinConfigPlugin) defineAll(Map.of(NAME, guard.transform(NAME,
				partialPlugin(NAME, "java/lang/Object"), ctx())), NAME);

		plugin.onLoad("pkg");
		assertNull(plugin.getRefMapperConfig());
		plugin.acceptTargets(java.util.Set.of(), java.util.Set.of());
		assertNull(plugin.getMixins());
		plugin.preApply("a.Target", new org.objectweb.asm.tree.ClassNode(), "a.Mixin", null);
		plugin.postApply("a.Target", new org.objectweb.asm.tree.ClassNode(), "a.Mixin", null);
		assertFalse(plugin.shouldApplyMixin("a.Target", "a.Mixin"), "the method it does implement keeps its own answer");
	}

	/** A method the plugin inherits from its superclass is that superclass's, not the default. */
	@Test
	void aMethodTheSuperclassImplementsIsStillTheSuperclasssOwn() throws Exception {
		String base = "com.example.GuestPluginBase";
		IMixinConfigPlugin plugin = (IMixinConfigPlugin) defineAll(Map.of(base, baseWithMixins(base),
				NAME, guard.transform(NAME, partialPlugin(NAME, base.replace('.', '/')), ctx())), NAME);

		assertEquals(java.util.List.of("from.base"), plugin.getMixins());
		plugin.onLoad("pkg");
	}

	/** An interface plugins implement is given the defaults too, so a class with nothing of its own works. */
	@Test
	void aPluginInterfaceIsGivenTheDefaultsItLeavesOut() throws Exception {
		IMixinConfigPlugin plugin = (IMixinConfigPlugin) defineWithApi(
				guard.transform(API.replace('/', '.'), interfacePlugin(false), ctx()));
		plugin.onLoad("pkg");
		assertNull(plugin.getMixins());
		assertFalse(plugin.shouldApplyMixin("t", "m"), "the interface's own default keeps its veto");
	}

	/**
	 * A postApply the plugin left out is the interface's empty default, not a patch: no ContendedCallSites hooks. The
	 * backfill used to stand a NOP in for the void default, and any opcode but RETURN read as "this postApply does
	 * something", so every such plugin was fingerprinted on each mixin apply and could be blamed for contentions.
	 */
	@Test
	void aBackfilledPostApplyIsNotObserved() {
		byte[] out = guard.transform(NAME, partialPlugin(NAME, "java/lang/Object"), ctx());
		assertFalse(calls(out, "beforePostApply") || calls(out, "afterPostApply") || calls(out, "abandonPostApply"),
				"a postApply the plugin does not have cannot have patched a call site another mod took");

		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(partialPlugin(NAME, "java/lang/Object")).accept(node, 0);
		for (org.objectweb.asm.tree.MethodNode method : GuestMixinPluginGuard.backfillAbsentDefaults(node)) {
			if ("postApply".equals(method.name)) {
				assertFalse(GuestMixinPluginGuard.observesPostApply(method), "the void default is a bare return");
			}
		}
	}

	/** What a Mixin that declares every plugin method abstract (0.17.3, or a later one that reverts) would report. */
	private static java.util.Set<String> allPluginMethodsAbstract() {
		java.util.Set<String> keys = new java.util.HashSet<>();
		for (java.lang.reflect.Method m : IMixinConfigPlugin.class.getMethods()) {
			keys.add(m.getName() + org.objectweb.asm.Type.getMethodDescriptor(m));
		}
		return keys;
	}

	private static byte[] backfilled(byte[] plugin, java.util.Set<String> abstractMethods) {
		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(plugin).accept(node, 0);
		assertEquals(abstractMethods.size() - 1,
				GuestMixinPluginGuard.backfillAbsentDefaults(node, abstractMethods).size(), "every absent method but the declared one");
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		node.accept(writer);
		return writer.toByteArray();
	}

	/**
	 * The backfill path itself, driven with the set a Mixin declaring every method abstract would give — on 0.17.4 the
	 * running set is empty, so nothing else runs it. The class is defined and called through the interface, so the
	 * hand-written frames of the generated bodies are verified as well.
	 */
	@Test
	void theBackfillGivesEveryAbsentMethodItsDefaultWhenTheMixinDeclaresThemAbstract() throws Exception {
		byte[] out = backfilled(partialPlugin(NAME, "java/lang/Object"), allPluginMethodsAbstract());
		IMixinConfigPlugin plugin = (IMixinConfigPlugin) defineAll(Map.of(NAME, out), NAME);

		plugin.onLoad("pkg");
		assertNull(plugin.getRefMapperConfig());
		plugin.acceptTargets(java.util.Set.of(), java.util.Set.of());
		assertNull(plugin.getMixins());
		plugin.preApply("a.Target", new org.objectweb.asm.tree.ClassNode(), "a.Mixin", null);
		plugin.postApply("a.Target", new org.objectweb.asm.tree.ClassNode(), "a.Mixin", null);
		assertFalse(plugin.shouldApplyMixin("a.Target", "a.Mixin"), "the method it does implement keeps its own answer");
	}

	/** Driven the same way, a method the superclass implements is the superclass's, not the default. */
	@Test
	void theBackfillLeavesWhatTheSuperclassImplements() throws Exception {
		String base = "com.example.GuestPluginBase";
		byte[] out = backfilled(partialPlugin(NAME, base.replace('.', '/')), allPluginMethodsAbstract());
		IMixinConfigPlugin plugin = (IMixinConfigPlugin) defineAll(Map.of(base, baseWithMixins(base), NAME, out), NAME);

		assertEquals(java.util.List.of("from.base"), plugin.getMixins());
		plugin.onLoad("pkg");
	}

	/**
	 * Sponge-mixin 0.17.4 gives every {@code IMixinConfigPlugin} method a default, so on the Mixin the kernel runs the
	 * backfill set is empty: nothing is added, and with {@code -Dforbric.mixinPluginDefaults=off} the absent method is
	 * the interface's own default instead of the {@code AbstractMethodError} 0.17.3 gave (the backfill's reason to exist).
	 */
	@Test
	void onMixin0174AnAbsentMethodIsTheInterfacesDefaultWhateverTheSwitchSays() throws Exception {
		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(partialPlugin(NAME, "java/lang/Object")).accept(node, 0);
		assertEquals(java.util.List.of(), GuestMixinPluginGuard.backfillAbsentDefaults(node), "every method has a default");
		for (java.lang.reflect.Method m : IMixinConfigPlugin.class.getMethods()) {
			assertTrue(m.isDefault(), "the running Mixin gives " + m.getName() + " a default");
		}
		String old = System.getProperty(GuestMixinPluginGuard.DEFAULTS_SWITCH);
		System.setProperty(GuestMixinPluginGuard.DEFAULTS_SWITCH, "off");
		try {
			IMixinConfigPlugin plugin = (IMixinConfigPlugin) defineAll(Map.of(NAME, guard.transform(NAME,
					partialPlugin(NAME, "java/lang/Object"), ctx())), NAME);
			plugin.onLoad("pkg");
		} finally {
			if (old == null) System.clearProperty(GuestMixinPluginGuard.DEFAULTS_SWITCH);
			else System.setProperty(GuestMixinPluginGuard.DEFAULTS_SWITCH, old);
		}
	}

	/** {@code class <name> extends <superName> implements IMixinConfigPlugin} with only {@code shouldApplyMixin} (false). */
	private static byte[] partialPlugin(String name, String superName) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, superName, new String[] {PLUGIN_INTERFACE});
		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(0, 0);
		ctor.visitEnd();
		body(cw, "shouldApplyMixin", "(Ljava/lang/String;Ljava/lang/String;)Z", false, Opcodes.ICONST_0, Opcodes.IRETURN);
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** A plain class, no plugin interface, whose {@code getMixins} answers {@code ["from.base"]}. */
	private static byte[] baseWithMixins(String name) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(0, 0);
		ctor.visitEnd();
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "getMixins", "()Ljava/util/List;", null, null);
		mv.visitCode();
		mv.visitLdcInsn("from.base");
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/List", "of", "(Ljava/lang/Object;)Ljava/util/List;", true);
		mv.visitInsn(Opcodes.ARETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/**
	 * A mixin a config's plugin adds from {@code getMixins()} that extends a mixin the kernel left out of that mod's
	 * config is dropped from the plugin's answer: Mixin would reject it ("Super class … was not found in the hierarchy
	 * of target class"), as an ERROR naming no reason. AsyncParticles' class-adjuster plugin generates such a copy of a
	 * conditional mixin. A name the guard cannot tie to a left-out mixin stays.
	 */
	@Test
	@org.junit.jupiter.api.parallel.ResourceLock("ModCatalog")
	void aMixinThePluginAddsGoesWithTheLeftOutMixinItExtends() throws Exception {
		String plugin = "com.example.inherit.InheritPlugin";
		String pkg = "com/example/inherit/mixin";
		String group = "net/minecraft/fixture/InheritGroup";
		Map<String, byte[]> classes = new java.util.HashMap<>();
		classes.put(group + ".class", plainClass(group, "java/lang/Object", null));
		classes.put(pkg + "/LeftOutParentMixin.class", danglingMixin(pkg + "/LeftOutParentMixin", "java/lang/Object", group));
		classes.put(pkg + "/AddedChildMixin.class", plainMixin(pkg + "/AddedChildMixin", pkg + "/LeftOutParentMixin", group));
		classes.put(pkg + "/AddedOtherMixin.class", plainMixin(pkg + "/AddedOtherMixin", "java/lang/Object", group));
		net.forbric.kernel.mixin.KernelGuestMixinAdapter.resetForTests();
		byte[] cfg = ("{\"package\":\"" + pkg.replace('/', '.') + "\",\"plugin\":\"" + plugin
				+ "\",\"client\":[\"LeftOutParentMixin\"]}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
		try {
			assertEquals(java.util.List.of("LeftOutParentMixin"),
					net.forbric.kernel.mixin.KernelGuestMixinAdapter.unfitMixins("inherit.mixins.json", cfg, classes::get));

			byte[] out = guard.transform(plugin, addingPlugin(plugin, "AddedChildMixin", "AddedOtherMixin"), ctx());
			Object guarded = defineAll(Map.of(plugin, out), plugin);
			assertEquals(java.util.List.of("AddedOtherMixin"), guarded.getClass().getMethod("getMixins").invoke(guarded),
					"the child of the left-out mixin goes; the unrelated one stays");
		} finally {
			net.forbric.api.CompatibilityFindings.reset();
			net.forbric.kernel.mixin.KernelGuestMixinAdapter.resetForTests();
		}
	}

	/** A class {@code name extends superName} with a {@code render} to anchor on, and nothing else. */
	private static byte[] plainClass(String name, String superName, String[] interfaces) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name, null, superName, interfaces);
		MethodVisitor render = cw.visitMethod(Opcodes.ACC_PUBLIC, "render", "()V", null, null);
		render.visitCode();
		render.visitInsn(Opcodes.RETURN);
		render.visitMaxs(0, 0);
		render.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** A mixin on {@code target} whose one @Inject names {@code render}, or a method the target lacks when {@code dangling}. */
	private static byte[] mixinOn(String name, String superName, String target, boolean dangling) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, name, null, superName, null);
		org.objectweb.asm.AnnotationVisitor mixin = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		org.objectweb.asm.AnnotationVisitor targets = mixin.visitArray("value");
		targets.visit(null, org.objectweb.asm.Type.getObjectType(target));
		targets.visitEnd();
		mixin.visitEnd();
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE, "onRender", "()V", null, null);
		org.objectweb.asm.AnnotationVisitor inject = mv.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", false);
		org.objectweb.asm.AnnotationVisitor method = inject.visitArray("method");
		method.visit(null, dangling ? "methodThatNoLongerExists" : "render");
		method.visitEnd();
		inject.visitEnd();
		mv.visitCode();
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] danglingMixin(String name, String superName, String target) {
		return mixinOn(name, superName, target, true);
	}

	private static byte[] plainMixin(String name, String superName, String target) {
		return mixinOn(name, superName, target, false);
	}

	/** A plugin (only {@code getMixins} declared, the guard backfills the rest) whose {@code getMixins} answers {@code added}. */
	private static byte[] addingPlugin(String name, String... added) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", new String[] {PLUGIN_INTERFACE});
		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(0, 0);
		ctor.visitEnd();
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "getMixins", "()Ljava/util/List;", null, null);
		mv.visitCode();
		mv.visitLdcInsn(added.length);
		mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
		for (int i = 0; i < added.length; i++) {
			mv.visitInsn(Opcodes.DUP);
			mv.visitLdcInsn(i);
			mv.visitLdcInsn(added[i]);
			mv.visitInsn(Opcodes.AASTORE);
		}
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/List", "of", "([Ljava/lang/Object;)Ljava/util/List;", true);
		mv.visitInsn(Opcodes.ARETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** Defines every class of {@code classes} in one loader and instantiates {@code main}. */
	private static Object defineAll(Map<String, byte[]> classes, String main) throws Exception {
		ClassLoader loader = new ClassLoader(GuestMixinPluginGuardTest.class.getClassLoader()) {
			@Override protected Class<?> findClass(String name) throws ClassNotFoundException {
				byte[] b = classes.get(name);
				if (b == null) throw new ClassNotFoundException(name);
				return defineClass(name, b, 0, b.length);
			}
		};
		return Class.forName(main, true, loader).getDeclaredConstructor().newInstance();
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	private static TransformContext ctx() {
		return new TransformContext(EnvType.CLIENT, false, "intermediary");
	}

	/** Transform a synthetic plugin, define it, and instantiate it. Definition is where a bad frame would show. */
	private Object guarded(boolean throwing) throws Exception {
		byte[] out = guard.transform(NAME, pluginClass(throwing, true), ctx());
		assertTrue(out != pluginClass(throwing, true), "the plugin was not guarded");

		Class<?> type = new ClassLoader(GuestMixinPluginGuardTest.class.getClassLoader()) {
			Class<?> define(byte[] b) {
				return defineClass(NAME, b, 0, b.length);
			}
		}.define(out);
		return type.getDeclaredConstructor().newInstance();
	}

	/**
	 * A minimal {@code IMixinConfigPlugin}: {@code shouldApplyMixin}, {@code acceptTargets} and {@code onLoad}
	 * either throw or answer normally.
	 */
	private static byte[] pluginClass(boolean throwing, boolean declaresInterface) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, NAME.replace('.', '/'), null, "java/lang/Object",
				declaresInterface ? new String[] {PLUGIN_INTERFACE} : null);

		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(0, 0);
		ctor.visitEnd();

		body(cw, "shouldApplyMixin", "(Ljava/lang/String;Ljava/lang/String;)Z", throwing, Opcodes.ICONST_0,
				Opcodes.IRETURN);
		body(cw, "acceptTargets", "(Ljava/util/Set;Ljava/util/Set;)V", throwing, -1, Opcodes.RETURN);
		body(cw, "onLoad", "(Ljava/lang/String;)V", throwing, -1, Opcodes.RETURN);

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static void body(ClassWriter cw, String name, String desc, boolean throwing, int constant, int ret) {
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, name, desc, null, null);
		mv.visitCode();
		if (throwing) {
			mv.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException");
			mv.visitInsn(Opcodes.DUP);
			mv.visitLdcInsn("guest plugin blew up");
			mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException", "<init>",
					"(Ljava/lang/String;)V", false);
			mv.visitInsn(Opcodes.ATHROW);
		} else {
			if (constant >= 0) mv.visitInsn(constant);
			mv.visitInsn(ret);
		}
		mv.visitMaxs(0, 0);
		mv.visitEnd();
	}

	/**
	 * The rejection is the hot path: every class the game loads reaches this transformer, and about three in a
	 * hundred-jar pack are plugins. It used to cost a full ClassNode — every method and instruction of every
	 * class parsed and allocated — to read one line of the header.
	 */
	@org.junit.jupiter.api.Test
	void aClassThatIsNotAPluginIsRejectedFromTheHeaderAlone() {
		org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/example/Ordinary", null, "java/lang/Object",
				new String[] {"java/lang/Runnable"});
		cw.visitEnd();

		assertFalse(GuestMixinPluginGuard.declaresThePluginInterface(cw.toByteArray()));
	}

	@org.junit.jupiter.api.Test
	void aPluginIsRecognisedFromTheHeaderAlone() {
		org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/example/Plugin", null, "java/lang/Object",
				new String[] {"org/spongepowered/asm/mixin/extensibility/IMixinConfigPlugin"});
		cw.visitEnd();

		assertTrue(GuestMixinPluginGuard.declaresThePluginInterface(cw.toByteArray()));
	}

	@ExpectCaught("could not read a class header to check for a mixin config plugin")
	@org.junit.jupiter.api.Test
	void bytesThatAreNotAClassAnswerNoRatherThanThrowing() {
		// Something else in the chain will fail on these and say so properly; a guard is not the place to raise it.
		assertFalse(GuestMixinPluginGuard.declaresThePluginInterface(new byte[] {1, 2, 3}));
		assertFalse(GuestMixinPluginGuard.declaresThePluginInterface(new byte[0]));
		assertFalse(GuestMixinPluginGuard.declaresThePluginInterface(null));
	}

	// --- postApply, where a raw post-Mixin patch lives ------------------------------------------------------------

	/** A bare-return postApply (most plugins') gets the plain wrapper: nothing to observe, nothing paid. */
	@Test
	void aPostApplyThatDoesNothingIsNotObserved() {
		byte[] out = guard.transform(NAME, postApplyPlugin(false, false), ctx());
		assertFalse(calls(out, "beforePostApply") || calls(out, "afterPostApply") || calls(out, "abandonPostApply"),
				"an empty postApply has no patch whose call site another mod could have taken");
	}

	/**
	 * A postApply with a body is observed on both sides of it, and a throw out of it is still contained — the
	 * hand-written handler frame has to hold with the hooks in place, so the class is defined and called.
	 */
	@Test
	void aPostApplyThatPatchesIsObservedAndAThrowIsStillContained() throws Exception {
		byte[] out = guard.transform(NAME, postApplyPlugin(true, true), ctx());
		assertTrue(calls(out, "beforePostApply") && calls(out, "afterPostApply") && calls(out, "abandonPostApply"));
		Object plugin = define(out);
		plugin.getClass().getMethod("postApply", String.class, org.objectweb.asm.tree.ClassNode.class, String.class,
				org.spongepowered.asm.mixin.extensibility.IMixinInfo.class)
				.invoke(plugin, "a.Target", new org.objectweb.asm.tree.ClassNode(), "a.mixin.TargetMixin", null);
	}

	/** And one that works runs its body once, between the two observations, and returns normally. */
	@Test
	void anObservedPostApplyStillRunsItsBody() throws Exception {
		Object plugin = define(guard.transform(NAME, postApplyPlugin(true, false), ctx()));
		org.objectweb.asm.tree.ClassNode target = new org.objectweb.asm.tree.ClassNode();
		plugin.getClass().getMethod("postApply", String.class, org.objectweb.asm.tree.ClassNode.class, String.class,
				org.spongepowered.asm.mixin.extensibility.IMixinInfo.class)
				.invoke(plugin, "a.Target", target, "a.mixin.TargetMixin", null);
		assertTrue("patched".equals(target.sourceFile), "the plugin's own postApply body did not run");
	}

	private static Object define(byte[] bytes) throws Exception {
		Class<?> type = new ClassLoader(GuestMixinPluginGuardTest.class.getClassLoader()) {
			Class<?> define(byte[] b) {
				return defineClass(NAME, b, 0, b.length);
			}
		}.define(bytes);
		return type.getDeclaredConstructor().newInstance();
	}

	private static boolean calls(byte[] bytes, String hook) {
		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(bytes).accept(node, 0);
		for (org.objectweb.asm.tree.MethodNode method : node.methods) {
			for (org.objectweb.asm.tree.AbstractInsnNode insn : method.instructions) {
				if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call && call.name.equals(hook)) return true;
			}
		}
		return false;
	}

	/**
	 * A plugin whose {@code postApply} has Mixin's descriptor and either a bare {@code return} or a body: it marks the
	 * target ({@code sourceFile = "patched"}), or throws.
	 */
	private static byte[] postApplyPlugin(boolean body, boolean throwing) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, NAME.replace('.', '/'), null, "java/lang/Object",
				new String[] {PLUGIN_INTERFACE});
		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(0, 0);
		ctor.visitEnd();

		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "postApply", GuestMixinPluginGuard.POST_APPLY_DESC, null, null);
		mv.visitCode();
		if (throwing) {
			mv.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException");
			mv.visitInsn(Opcodes.DUP);
			mv.visitLdcInsn("raw patch blew up");
			mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "(Ljava/lang/String;)V", false);
			mv.visitInsn(Opcodes.ATHROW);
		} else {
			if (body) {
				mv.visitVarInsn(Opcodes.ALOAD, 2);
				mv.visitLdcInsn("patched");
				mv.visitFieldInsn(Opcodes.PUTFIELD, "org/objectweb/asm/tree/ClassNode", "sourceFile", "Ljava/lang/String;");
			}
			mv.visitInsn(Opcodes.RETURN);
		}
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}
}
