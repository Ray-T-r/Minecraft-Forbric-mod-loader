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

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;

import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Contains a guest {@code IMixinConfigPlugin} that throws, so one mod's plugin cannot abort mixin configuration
 * for every other mod in the instance.
 *
 * <p>Mixin guards plugin INSTANTIATION — a plugin whose constructor blows up is reported as "may be out of date"
 * and skipped. It does not guard the calls. {@code MixinProcessor.prepareConfigs} invokes {@code acceptTargets}
 * and {@code shouldApplyMixin} bare, so a throw propagates out of {@code select()} and takes down config
 * preparation for the WHOLE game — every config after the throwing one silently never prepares, and the failure
 * lands somewhere with no connection to the mod that caused it.
 *
 * <p>Both mods in this instance that ship a plugin hit it, for unrelated reasons:
 *
 * <ul>
 *   <li>{@code mixinconstraints} (nested in Flashback) probed the wrong platform and died on a Forge ABI —
 *       {@code IncompatibleClassChangeError} inside {@code shouldApplyMixin}. That aborted preparation, so
 *       {@code ModList} was never seeded and the client died in {@code Options.<init>} seconds later with an
 *       unrelated NPE. Sodium lost a mixin accessor in the same sweep.</li>
 *   <li>CustomSkinLoader's plugin resolves {@code SkinManager$3} from {@code acceptTargets}; anonymous inner
 *       classes renumber in the game base, so it threw {@code Could not resolve target ClassInfo} and killed
 *       the boot outright — {@code Exception in thread "main"}, no crash report, no clue.</li>
 * </ul>
 *
 * <p>Each guarded method keeps its body under a private alias and gets a wrapper that catches {@code Throwable}
 * and returns the value that means "this plugin had no opinion": {@code true} for {@code shouldApplyMixin} (apply
 * the mixin, i.e. behave as if the plugin were absent), {@code null} for the list/string queries, nothing for the
 * void hooks. Failing open is the conservative direction — the alternative is silently dropping mixins the plugin
 * would have allowed.
 *
 * <p>The failure is still reported, once per plugin and method, naming the mod's class. That line is the whole
 * point: it says which plugin misbehaved, at the moment it did.
 *
 * <p>One answer is also read on its way out: what {@code getMixins} adds goes through {@link #pluginAdded}, which takes
 * out a mixin extending one the kernel left out of the mod's configs — Mixin would only reject it, naming no reason.
 */
public final class GuestMixinPluginGuard implements ClassTransformer {

	private static final String PLUGIN_INTERFACE = "org/spongepowered/asm/mixin/extensibility/IMixinConfigPlugin";
	private static final String GUARD = "net/forbric/kernel/transform/GuestMixinPluginGuard";
	private static final String ALIAS_PREFIX = "forbric$unguarded$";

	/**
	 * Whether the class declares Mixin's config-plugin interface, read from the class header alone.
	 *
	 * <p>Unreadable bytes answer no: something else in the chain will fail on them and say so properly, and a
	 * guard is not the place to raise it.
	 */
	static boolean declaresThePluginInterface(byte[] classBytes) {
		if (classBytes == null || classBytes.length == 0) return false;
		try {
			for (String iface : new ClassReader(classBytes).getInterfaces()) {
				if (PLUGIN_INTERFACE.equals(iface)) return true;
			}
		} catch (Throwable unreadable) {
			Caught.warn(unreadable, "[Forbric/Mixin] could not read a class header to check for a mixin config plugin;"
					+ " treated as not one, so its plugin is not guarded");
			return false;
		}
		return false;
	}

	/** The interface's methods, all of which Mixin calls without a guard of its own. */
	private static final Set<String> GUARDED = Set.of(
			"onLoad", "getRefMapperConfig", "shouldApplyMixin", "acceptTargets", "getMixins", "preApply", "postApply");

	private static final Map<String, Boolean> REPORTED = new ConcurrentHashMap<>();

	private int guarded;

	@Override
	public byte[] transform(String className, byte[] classBytes, TransformContext context) {
		// Header only, before anything else. Every class the game loads passes through here and about three of
		// them in a hundred-jar pack are mixin config plugins, so the decision that matters is the rejection —
		// and it used to cost a full ClassNode: every method, every instruction, of every class, parsed and
		// allocated only to read one line of the header. ClassReader.getInterfaces() reads the constant pool and
		// the interface table and stops.
		if (!declaresThePluginInterface(classBytes)) return classBytes;

		ClassNode node = new ClassNode();
		new ClassReader(classBytes).accept(node, 0);

		// Before the wrapping, so a method given here is guarded like a declared one: the onLoad wrapper is also
		// where the plugin is remembered, and a backfilled onLoad must not lose that.
		java.util.List<MethodNode> given = backfillAbsentDefaults(node);
		int backfilled = given.size();
		if (backfilled > 0) {
			ForbricLog.info("[Forbric/Mixin] gave guest mixin config plugin %s the default of %d method(s) it does not "
					+ "implement — the plugin interface the mod was built against has a default for every method, the "
					+ "bundled Mixin's has none, and Mixin calls them all (-D%s=off leaves them out)", className,
					backfilled, DEFAULTS_SWITCH);
		}

		int wrapped = 0;
		for (MethodNode method : node.methods.toArray(new MethodNode[0])) {
			if (!GUARDED.contains(method.name) || (method.access & Opcodes.ACC_ABSTRACT) != 0) continue;
			if (method.name.startsWith(ALIAS_PREFIX)) continue;

			// A backfilled method is never observed as a postApply: with nothing to inherit it is a bare return, and
			// what it does inherit is observed where it is declared, if it is declared on a plugin. Observing the
			// backfill would make every plugin that leaves postApply out look like one that patches.
			node.methods.add(wrap(node, method, !given.contains(method)));
			wrapped++;
		}
		if (wrapped == 0) return classBytes;

		guarded++;
		ForbricLog.info("[Forbric/Mixin] guarded %d method(s) of guest mixin config plugin %s — a plugin that throws "
				+ "would otherwise abort config preparation for every mod", wrapped, className);

		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		node.accept(writer);
		return writer.toByteArray();
	}

	/** {@code -Dforbric.mixinPluginDefaults=off}: a plugin that leaves a method out fails on Mixin's call, as upstream. */
	static final String DEFAULTS_SWITCH = "forbric.mixinPluginDefaults";

	/**
	 * The plugin interface's methods that the Mixin running here declares abstract, as {@code name + descriptor}.
	 *
	 * <p>Read from the interface itself rather than from a version number, so the backfill follows whichever Mixin is
	 * bundled: sponge-mixin 0.17.3 declared all seven abstract; 0.17.4 — the kernel's since the Fabric Loader 0.19.5
	 * level, and what Fabric Loader and NeoForge 26.2.0.93 ship natively — gives every one of them a default
	 * ({@code return}, {@code null}, {@code true}), so on it this set is empty and the backfill never fires. It stays
	 * as a forward-compatibility guard for a Mixin that makes one abstract again.
	 */
	private static final Set<String> ABSTRACT_IN_RUNNING_MIXIN = abstractPluginMethods();

	private static Set<String> abstractPluginMethods() {
		Set<String> abstracts = new java.util.HashSet<>();
		try {
			for (java.lang.reflect.Method m : org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin.class.getMethods()) {
				if (m.getDeclaringClass().isInterface() && !m.isDefault() && GUARDED.contains(m.getName())) {
					abstracts.add(m.getName() + Type.getMethodDescriptor(m));
				}
			}
		} catch (Throwable unreadable) {
			Caught.warn(unreadable, "[Forbric/Mixin] could not read Mixin's config plugin interface; a guest plugin that "
					+ "leaves a method out is not given its default");
		}
		return Set.copyOf(abstracts);
	}

	/**
	 * Gives {@code node} — a class or interface that declares the plugin interface — a body for every method of that
	 * interface it does not declare and that the running Mixin declares abstract.
	 *
	 * <p>Mixin 0.17.4 made every plugin method a default, and a plugin built against it may implement only the one it
	 * cares about (Boids' implements {@code shouldApplyMixin} alone). Natively that is a complete plugin. On the
	 * kernel's 0.17.3 the same class does not implement {@code onLoad}, and Mixin's {@code PluginHandle.onLoad} — the
	 * first call, during config selection on whatever class is woven first — dies with {@code AbstractMethodError}. The
	 * guard below could not catch it: it wraps the methods a class declares, and an absent method is not one. The
	 * selection that died was the kernel's own {@code Class.forName} of NeoForge's {@code ModList}, so ModList was
	 * never seeded and the boot died later, on an NPE that names neither Mixin nor the mod.
	 *
	 * <p>The body is what the JVM would have run with 0.17.4's interface: whatever implementation the class inherits
	 * otherwise — tried through its superclass and its other direct interfaces, each by {@code invokespecial}, an
	 * {@link IncompatibleClassChangeError} meaning that one has none — and when none does, the interface's default.
	 * The defaults are 0.17.4's: nothing for the void hooks, {@code null} for the list and refmap queries, {@code true}
	 * for {@code shouldApplyMixin}. A subclass that implements the method still overrides it.
	 *
	 * <p>Two costs of trying the inherited owners, both on the fail-open side the guard already takes: an
	 * {@code IncompatibleClassChangeError} thrown from INSIDE a real inherited implementation cannot be told apart from
	 * "no such method there" and also falls through to the default, without a report line; and a superclass that is
	 * not {@code Object} but has no such method costs a thrown {@code NoSuchMethodError} on every call
	 * ({@code shouldApplyMixin} runs once per mixin of the config). Telling them apart would need the superclass's
	 * bytes, which a header-only transformer does not have.
	 *
	 * @return the methods that were added, in the order they were added
	 */
	static java.util.List<MethodNode> backfillAbsentDefaults(ClassNode node) {
		return backfillAbsentDefaults(node, ABSTRACT_IN_RUNNING_MIXIN);
	}

	/**
	 * {@link #backfillAbsentDefaults(ClassNode)} for a given set of abstract interface methods ({@code name +
	 * descriptor}). On sponge-mixin 0.17.4 the running Mixin's set is empty — every {@code IMixinConfigPlugin} method
	 * is a default — and the backfill is a forward-compatibility guard for a Mixin that declares one abstract again;
	 * a test drives it with the set such a Mixin would give.
	 */
	static java.util.List<MethodNode> backfillAbsentDefaults(ClassNode node, Set<String> abstractMethods) {
		java.util.List<MethodNode> added = new java.util.ArrayList<>();
		if (abstractMethods.isEmpty() || !defaultsEnabled()) return added;
		Set<String> declared = new java.util.HashSet<>();
		for (MethodNode method : node.methods) declared.add(method.name + method.desc);

		boolean isInterface = (node.access & Opcodes.ACC_INTERFACE) != 0;
		java.util.List<String[]> inherited = new java.util.ArrayList<>(); // {owner, isInterface}
		if (!isInterface && node.superName != null && !"java/lang/Object".equals(node.superName)) {
			inherited.add(new String[] {node.superName, "false"});
		}
		for (String iface : node.interfaces) {
			if (!PLUGIN_INTERFACE.equals(iface)) inherited.add(new String[] {iface, "true"});
		}

		for (String key : new java.util.TreeSet<>(abstractMethods)) {
			if (declared.contains(key)) continue;
			int split = key.indexOf('(');
			MethodNode method = backfill(key.substring(0, split), key.substring(split), inherited);
			node.methods.add(method);
			added.add(method);
		}
		return added;
	}

	static boolean defaultsEnabled() {
		return !"off".equalsIgnoreCase(System.getProperty(DEFAULTS_SWITCH, "on"));
	}

	/**
	 * {@code name desc}: try each inherited owner by {@code invokespecial}, falling through on
	 * {@link IncompatibleClassChangeError} (no such method there, or an abstract one), then the interface's default.
	 *
	 * <p>Each handler's frame is written by hand, as in {@link #wrap}: the starting locals and one error on the stack.
	 */
	private static MethodNode backfill(String name, String desc, java.util.List<String[]> inherited) {
		MethodNode method = new MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC, name, desc, null, null);
		Type returnType = Type.getReturnType(desc);
		InsnList code = method.instructions;
		for (String[] owner : inherited) {
			LabelNode start = new LabelNode(new Label());
			LabelNode end = new LabelNode(new Label());
			LabelNode handler = new LabelNode(new Label());
			method.tryCatchBlocks.add(new TryCatchBlockNode(start, end, handler, "java/lang/IncompatibleClassChangeError"));
			code.add(start);
			code.add(new VarInsnNode(Opcodes.ALOAD, 0));
			int slot = 1;
			for (Type arg : Type.getArgumentTypes(desc)) {
				code.add(new VarInsnNode(arg.getOpcode(Opcodes.ILOAD), slot));
				slot += arg.getSize();
			}
			code.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, owner[0], name, desc, Boolean.parseBoolean(owner[1])));
			code.add(new InsnNode(returnType.getOpcode(Opcodes.IRETURN)));
			code.add(end);
			code.add(handler);
			code.add(new FrameNode(Opcodes.F_SAME1, 0, null, 1, new Object[] {"java/lang/IncompatibleClassChangeError"}));
			code.add(new InsnNode(Opcodes.POP));
		}
		// A void default is a bare return, as 0.17.4's are: no NOP standing in for a value.
		if (returnType.getSort() != Type.VOID) code.add(fallback(returnType));
		code.add(new InsnNode(returnType.getOpcode(Opcodes.IRETURN)));
		return method;
	}

	/**
	 * Renames {@code method}'s body to a private alias and returns a replacement with the original name that calls
	 * it inside a {@code try}/{@code catch (Throwable)}.
	 *
	 * <p>Frames are written by hand rather than computed: the wrapper is a straight call with one handler, so the
	 * handler's frame is exactly "the locals this method started with, one {@code Throwable} on the stack".
	 * {@code COMPUTE_FRAMES} would need to resolve guest types through a loader this transformer does not have.
	 */
	private static MethodNode wrap(ClassNode owner, MethodNode method, boolean observable) {
		String original = method.name;
		method.name = ALIAS_PREFIX + original;
		method.access = (method.access & ~(Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PRIVATE;

		MethodNode wrapper = new MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC, original, method.desc, method.signature,
				method.exceptions == null ? null : method.exceptions.toArray(new String[0]));

		Type returnType = Type.getReturnType(method.desc);
		Type[] args = Type.getArgumentTypes(method.desc);
		LabelNode start = new LabelNode(new Label());
		LabelNode end = new LabelNode(new Label());
		LabelNode handler = new LabelNode(new Label());
		InsnList code = wrapper.instructions;

		wrapper.tryCatchBlocks.add(new TryCatchBlockNode(start, end, handler, "java/lang/Throwable"));

		if ("onLoad".equals(original)) {
			// Mixin calls onLoad exactly once, right after it constructs the plugin and before it asks it
			// anything, so this is where the instance can be captured for PluginDeclinedMixins to ask later.
			// Outside the try/catch on purpose: the callee has its own, and keeping the protected region to the
			// delegation alone keeps the handler's hand-written frame exactly "the starting locals, one
			// Throwable" — see the note on this method.
			code.add(new VarInsnNode(Opcodes.ALOAD, 0));
			code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, GUARD, "rememberPlugin", "(Ljava/lang/Object;)V", false));
		}

		// A postApply that does something is where a raw post-Mixin patch lives; ContendedCallSites looks at the
		// target on either side of it. Outside the try/catch like rememberPlugin: neither hook throws, and the
		// handler's frame stays "the starting locals, one Throwable".
		boolean observed = observable && observesPostApply(method);
		if (observed) code.add(postApplyHook("beforePostApply"));

		code.add(start);
		code.add(new VarInsnNode(Opcodes.ALOAD, 0));
		int slot = 1;
		for (Type arg : args) {
			code.add(new VarInsnNode(arg.getOpcode(Opcodes.ILOAD), slot));
			slot += arg.getSize();
		}
		// The alias is private, so invokespecial is both correct and immune to a subclass overriding it. In an interface
		// (a plugin library's default methods, cicada's CompatMixinPlugin) the call must name an interface method:
		// a plain Methodref to an interface's private method is an IncompatibleClassChangeError on every call, which the
		// handler below would swallow, so every answer of the plugin became the no-opinion fallback.
		code.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, owner.name, method.name, method.desc, (owner.access & Opcodes.ACC_INTERFACE) != 0));
		if (observed) code.add(postApplyHook("afterPostApply"));
		if ("getMixins".equals(original) && GET_MIXINS_DESC.equals(method.desc)) {
			// The answer, then the plugin under it, swapped into pluginAdded's (plugin, answer) order. Inside the try, so a
			// hook that throws is answered like a plugin that throws; it does not throw (see pluginAdded).
			code.add(new VarInsnNode(Opcodes.ALOAD, 0));
			code.add(new InsnNode(Opcodes.SWAP));
			code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, GUARD, "pluginAdded", PLUGIN_ADDED_DESC, false));
		}
		code.add(new InsnNode(returnType.getOpcode(Opcodes.IRETURN)));
		code.add(end);

		code.add(handler);
		code.add(new FrameNode(Opcodes.F_SAME1, 0, null, 1, new Object[] {"java/lang/Throwable"}));
		code.add(new VarInsnNode(Opcodes.ASTORE, slot));
		code.add(new LdcInsnNode(owner.name.replace('/', '.')));
		code.add(new LdcInsnNode(original));
		code.add(new VarInsnNode(Opcodes.ALOAD, slot));
		code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, GUARD, "report",
				"(Ljava/lang/String;Ljava/lang/String;Ljava/lang/Throwable;)V", false));
		if (observed) {
			code.add(new VarInsnNode(Opcodes.ALOAD, 2));
			code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, GUARD, "abandonPostApply", "(Ljava/lang/Object;)V", false));
		}
		code.add(fallback(returnType));
		code.add(new InsnNode(returnType.getOpcode(Opcodes.IRETURN)));

		return wrapper;
	}

	/** {@code postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo)}. */
	static final String POST_APPLY_DESC = "(Ljava/lang/String;Lorg/objectweb/asm/tree/ClassNode;Ljava/lang/String;"
			+ "Lorg/spongepowered/asm/mixin/extensibility/IMixinInfo;)V";
	private static final String HOOK_DESC = "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/Object;Ljava/lang/String;)V";

	/**
	 * Whether the wrapper of {@code method} (still under its own name) reports to {@link
	 * net.forbric.kernel.mixin.ContendedCallSites}: a {@code postApply} of Mixin's shape whose body does anything at
	 * all. Most plugins' {@code postApply} is a bare {@code return}, and those get no hook and pay nothing.
	 */
	static boolean observesPostApply(MethodNode method) {
		if (!"postApply".equals(method.name.startsWith(ALIAS_PREFIX) ? method.name.substring(ALIAS_PREFIX.length()) : method.name)
				|| !POST_APPLY_DESC.equals(method.desc) || !net.forbric.kernel.mixin.ContendedCallSites.enabled()) {
			return false;
		}
		for (org.objectweb.asm.tree.AbstractInsnNode insn : method.instructions) {
			if (insn.getOpcode() >= 0 && insn.getOpcode() != Opcodes.RETURN) return true;
		}
		return false;
	}

	/** {@code GUARD.<hook>(this, targetClassName, targetClass, mixinClassName)}. */
	private static InsnList postApplyHook(String hook) {
		InsnList call = new InsnList();
		for (int slot = 0; slot <= 3; slot++) call.add(new VarInsnNode(Opcodes.ALOAD, slot));
		call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, GUARD, hook, HOOK_DESC, false));
		return call;
	}

	/** {@code List getMixins()}: the mixins a plugin adds to its config. */
	static final String GET_MIXINS_DESC = "()Ljava/util/List;";
	private static final String PLUGIN_ADDED_DESC = "(Ljava/lang/Object;Ljava/util/List;)Ljava/util/List;";

	/**
	 * Called from a guarded {@code getMixins} with what the plugin answered: the answer less every mixin in it that
	 * extends a mixin the kernel left out ({@link net.forbric.kernel.mixin.KernelGuestMixinAdapter#pluginAddedWithoutLeftOutParents}),
	 * which Mixin would only reject. Never throws into the guest: a failure answers as the plugin did.
	 */
	@SuppressWarnings({"unchecked", "rawtypes"})
	public static java.util.List pluginAdded(Object plugin, java.util.List added) {
		try {
			return net.forbric.kernel.mixin.KernelGuestMixinAdapter.pluginAddedWithoutLeftOutParents(plugin, added);
		} catch (Throwable ignored) {
			Caught.warn(ignored, "[Forbric/Mixin] could not check the mixins %s adds for ones extending a left-out mixin; "
					+ "its answer stands", plugin == null ? null : plugin.getClass().getName());
			return added;
		}
	}

	/** Called from a guarded {@code postApply} before its body runs. Never throws into the guest. */
	public static void beforePostApply(Object plugin, String target, Object targetClass, String mixin) {
		try {
			net.forbric.kernel.mixin.ContendedCallSites.before(plugin, target, targetClass, mixin);
		} catch (Throwable ignored) {
			// an observation must not cost the guest its patch
			Caught.warn(ignored, "[Forbric/Mixin] could not observe %s's postApply of %s on %s; its contended call"
					+ " sites go unrecorded", plugin == null ? null : plugin.getClass().getName(), mixin, target);
		}
	}

	/** Called from a guarded {@code postApply} after its body returned. Never throws into the guest. */
	public static void afterPostApply(Object plugin, String target, Object targetClass, String mixin) {
		try {
			net.forbric.kernel.mixin.ContendedCallSites.after(plugin, target, targetClass, mixin);
		} catch (Throwable ignored) {
			// an observation must not cost the guest its patch
			Caught.warn(ignored, "[Forbric/Mixin] could not observe the end of %s's postApply of %s on %s; its"
					+ " contended call sites go unrecorded", plugin == null ? null : plugin.getClass().getName(), mixin,
					target);
		}
	}

	/** Called from a guarded {@code postApply}'s handler, after its body threw. */
	public static void abandonPostApply(Object targetClass) {
		try {
			net.forbric.kernel.mixin.ContendedCallSites.forget(targetClass);
		} catch (Throwable ignored) {
			// bookkeeping only
			Caught.warn(ignored, "[Forbric/Mixin] could not drop the contended-call bookkeeping of a failed postApply");
		}
	}

	/** The value that means "this plugin had no opinion", by return type. */
	private static InsnNode fallback(Type returnType) {
		return switch (returnType.getSort()) {
			// shouldApplyMixin: apply it. A plugin that cannot answer must not be read as a veto.
			case Type.BOOLEAN -> new InsnNode(Opcodes.ICONST_1);
			case Type.VOID -> new InsnNode(Opcodes.NOP);
			case Type.OBJECT, Type.ARRAY -> new InsnNode(Opcodes.ACONST_NULL);
			case Type.LONG -> new InsnNode(Opcodes.LCONST_0);
			case Type.FLOAT -> new InsnNode(Opcodes.FCONST_0);
			case Type.DOUBLE -> new InsnNode(Opcodes.DCONST_0);
			default -> new InsnNode(Opcodes.ICONST_0);
		};
	}

	/**
	 * Called from the generated {@code onLoad} wrapper, with the plugin Mixin just built.
	 *
	 * <p>Never throws into the guest: a plugin that cannot be remembered only costs the later question, and
	 * {@link net.forbric.kernel.mixin.PluginDeclinedMixins} attributes when it has no answer.
	 */
	public static void rememberPlugin(Object plugin) {
		try {
			net.forbric.kernel.mixin.PluginDeclinedMixins.rememberPlugin(plugin);
		} catch (Throwable ignored) {
			// bookkeeping for a report, on the boot path of every plugin
			Caught.warn(ignored, "[Forbric/Mixin] could not remember mixin config plugin %s; its declines are"
					+ " attributed without asking it", plugin == null ? null : plugin.getClass().getName());
		}
	}

	/** Called from the generated handler. Reports each plugin/method pair once, however often it throws. */
	public static void report(String plugin, String method, Throwable t) {
		if (REPORTED.putIfAbsent(plugin + "#" + method, Boolean.TRUE) != null) return;

		ForbricLog.warn("[Forbric/Mixin] mixin config plugin " + plugin + "." + method + " threw — treated as no "
				+ "opinion so the other mods' configs still prepare (unguarded this aborts ALL of them)", t);
	}

	/** How many guest plugins have been guarded, for the boot summary. */
	public int guardedPlugins() {
		return guarded;
	}

	@Override
	public String name() {
		return "guest-mixin-plugin-guard";
	}

	@Override
	public AnchorSet anchors() {
		return AnchorSet.scanned("targets whatever guest class implements IMixinConfigPlugin, which depends "
				+ "entirely on which mods are installed");
	}
}
