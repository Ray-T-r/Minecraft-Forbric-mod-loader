/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * A redirect the base already performs: report-only proof that a {@code @Redirect} which found no call to attach to is no
 * loss, because the base already makes, at every site where the game the mod was compiled against made the redirected call,
 * the very call the handler makes instead. No guest, game or handler name is listed, and nothing is rewritten.
 *
 * <p>The handler, read by its data flow, re-issues the redirected call {@code O.m(D)} as one call of a same-named, wider
 * overload {@code O.m(D, X…)} of the same owner and return type: the receiver and every original operand are the handler's
 * own parameters, in order; each added operand {@code X} is a chain of argument-less getters on the target instance; the
 * result is returned as it is. Nothing else runs — no branch, no other call, no write. A getter the mixin declares as a
 * {@code @Shadow} is the target's.
 *
 * <p>The method the handler's selector binds must make no {@code O.m(D)} call any more, where the class the mod was compiled
 * against makes {@code N ≥ 1}. Read by {@link NativeCallChanges#sites}, every one of those {@code N} sites must have exactly
 * one counterpart among the current method's {@code O.m(D, X…)} calls whose leading operands are equal to its own, and those
 * counterparts must be exactly what the current method makes beyond the native method's own wide calls. Each counterpart's
 * added operands must equal the handler's: a chain of argument-less getters on the method's own instance, resolved to the
 * same declarations once a back-reference is taken out — {@code this.G1().G2()} is {@code this} when {@code G1} (as the
 * target dispatches it) returns a final field of its class that every constructor assigns once, to a {@code new C(…)}
 * handed {@code this}, and {@code G2} (as {@code C} dispatches it) returns a final field of {@code C} that the constructor
 * called there assigns once, from that argument. A subclass overriding {@code G1} is outside what one class can show.
 */
final class MixinWidenedRedirectEquivalence {
	private static final String REDIRECT = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
	private static final String SHADOW = "Lorg/spongepowered/asm/mixin/Shadow;";
	private static final Map<String, Plan> PLANS = new ConcurrentHashMap<>();

	private MixinWidenedRedirectEquivalence() { }

	/** An argument-less instance call of a getter chain, by the owner Mixin binds it to. */
	record Getter(int opcode, String owner, String name, String desc) { }

	/**
	 * One remembered widening redirect: the handler as written, the call it replaces ({@code narrow}), the overload it makes
	 * instead ({@code wide}), how many operands lead (the receiver, if any, and the replaced call's arguments) and, for each
	 * added operand, its getter chain from the target instance outwards.
	 */
	record Plan(MethodNode handler, String owner, String name, String narrow, String wide, int lead, List<List<Getter>> added) { }

	static void reset() { PLANS.clear(); }

	/** Remembers every widening redirect of {@code mixin}, as the final-application ledger reads it. */
	static void remember(ClassNode mixin) {
		String prefix = mixin.name.replace('/', '.') + "#";
		PLANS.keySet().removeIf(key -> key.startsWith(prefix));
		List<String> targets = MixinFit.mixinTargets(mixin);
		if (targets.size() != 1) return; // a shadow belongs to one target class, or to none this can tell
		String target = targets.getFirst().replace('.', '/');
		for (MethodNode handler : mixin.methods) {
			Plan plan = plan(mixin, target, handler);
			if (plan != null) PLANS.put(prefix + handler.name + handler.desc, plan);
		}
	}

	private static Plan plan(ClassNode mixin, String target, MethodNode handler) {
		AnnotationNode injector = MixinFit.injectorOf(handler);
		if (injector == null || !REDIRECT.equals(injector.desc) || MixinFit.value(injector, "slice") != null) return null;
		List<AnnotationNode> points = MixinFit.atNodes(injector);
		if (points.size() != 1) return null;
		AnnotationNode at = points.getFirst();
		Object ordinal = MixinFit.value(at, "ordinal");
		if (!"INVOKE".equals(MixinFit.value(at, "value")) || ordinal instanceof Integer o && o >= 0 || MixinFit.value(at, "shift") != null
				|| MixinFit.value(at, "slice") != null) return null;
		MixinFit.Member point = MixinFit.parseMember(MixinFit.asString(MixinFit.value(at, "target")));
		if (point == null || point.owner() == null || point.desc() == null || !point.desc().startsWith("(")) return null;
		// An instance handler: the added values come from the target instance, its `this`.
		if ((handler.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) != 0) return null;
		HandlerFlow flow = HandlerFlow.of(mixin.name, handler);
		if (flow == null || !flow.acyclic()) return null;
		Type[] narrow = Type.getArgumentTypes(point.desc());
		Type returned = Type.getReturnType(point.desc());
		List<MethodInsnNode> wides = flow.calls(c -> c.owner.equals(point.owner()) && c.name.equals(point.name()) && wider(point.desc(), c.desc));
		if (wides.size() != 1) return null;
		MethodInsnNode wide = wides.getFirst();
		int receiver = wide.getOpcode() == Opcodes.INVOKESTATIC ? 0 : 1;
		// The handler takes exactly what the redirected call took (the receiver first, for an instance call) and returns its result.
		List<Type> expected = new ArrayList<>();
		if (receiver == 1) expected.add(Type.getObjectType(point.owner()));
		expected.addAll(List.of(narrow));
		if (!List.of(Type.getArgumentTypes(handler.desc)).equals(expected) || !Type.getReturnType(handler.desc).equals(returned)) return null;
		int lead = receiver + narrow.length, slot = 1;
		for (int k = 0; k < lead; k++) {
			if (!HandlerFlow.onlyParameter(flow.argument(wide, k), slot)) return null;
			slot += expected.get(k).getSize();
		}
		int operands = lead + Type.getArgumentTypes(wide.desc).length - narrow.length;
		List<List<Getter>> added = new ArrayList<>();
		Set<AbstractInsnNode> chainCalls = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		for (int k = lead; k < operands; k++) {
			List<MethodInsnNode> chain = chain(flow, handler, wide, k, operands);
			if (chain == null) return null;
			List<Getter> getters = new ArrayList<>();
			for (MethodInsnNode call : chain) {
				Getter getter = bound(mixin, target, call);
				if (getter == null) return null;
				getters.add(getter);
				chainCalls.add(call);
			}
			added.add(List.copyOf(getters));
		}
		// Nothing but parameter loads, the getters, the wider call, casts and the one return.
		int returns = 0;
		for (AbstractInsnNode instruction : handler.instructions) {
			int opcode = instruction.getOpcode();
			if (opcode < 0 || opcode == Opcodes.NOP || opcode == Opcodes.CHECKCAST) continue;
			if (instruction instanceof VarInsnNode load && opcode >= Opcodes.ILOAD && opcode <= Opcodes.ALOAD) continue;
			if (instruction == wide || chainCalls.contains(instruction)) continue;
			if (opcode == returned.getOpcode(Opcodes.IRETURN)) { returns++; continue; }
			return null;
		}
		if (returns != 1 || !flow.onlyCalls(c -> c == wide || chainCalls.contains(c))) return null;
		if (returned.getSort() != Type.VOID && !flow.returned().equals(identity(wide))) return null;
		MethodNode copy = new MethodNode(Opcodes.ASM9, handler.access, handler.name, handler.desc, handler.signature, null);
		handler.accept(copy);
		return new Plan(copy, point.owner(), point.name(), point.desc(), wide.desc, lead, List.copyOf(added));
	}

	/** Whether {@code wide} takes {@code narrow}'s arguments and then more, and returns the same. */
	private static boolean wider(String narrow, String wide) {
		Type[] old = Type.getArgumentTypes(narrow), now = Type.getArgumentTypes(wide);
		return now.length > old.length && java.util.Arrays.equals(old, java.util.Arrays.copyOf(now, old.length))
				&& Type.getReturnType(narrow).equals(Type.getReturnType(wide));
	}

	private static Set<AbstractInsnNode> identity(AbstractInsnNode only) {
		Set<AbstractInsnNode> out = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		out.add(only);
		return out;
	}

	/**
	 * The getter chain computing operand {@code k} of {@code call}, innermost first: each an argument-less instance call made
	 * directly on the previous one's result (a cast between them aside), the innermost on the method's own instance. Null when
	 * the operand is anything else, or the method ever overwrites its {@code this}.
	 */
	private static List<MethodInsnNode> chain(HandlerFlow flow, MethodNode method, MethodInsnNode call, int k, int operands) {
		if ((method.access & Opcodes.ACC_STATIC) != 0) return null;
		for (AbstractInsnNode instruction : method.instructions)
			if (instruction instanceof VarInsnNode store && store.var == 0 && store.getOpcode() >= Opcodes.ISTORE && store.getOpcode() <= Opcodes.ASTORE
					|| instruction instanceof org.objectweb.asm.tree.IincInsnNode step && step.var == 0) return null;
		List<MethodInsnNode> chain = new ArrayList<>();
		AbstractInsnNode at = skipCasts(flow, flow.producer(call, k, operands));
		while (at instanceof MethodInsnNode getter) {
			if (getter.getOpcode() != Opcodes.INVOKEVIRTUAL && getter.getOpcode() != Opcodes.INVOKEINTERFACE
					|| Type.getArgumentTypes(getter.desc).length != 0 || Type.getReturnType(getter.desc).getSort() != Type.OBJECT) return null;
			chain.addFirst(getter);
			at = skipCasts(flow, flow.producer(getter, 0, 1));
		}
		return at instanceof VarInsnNode load && load.getOpcode() == Opcodes.ALOAD && load.var == 0 ? chain : null;
	}

	private static AbstractInsnNode skipCasts(HandlerFlow flow, AbstractInsnNode at) {
		while (at != null && at.getOpcode() == Opcodes.CHECKCAST) at = flow.producer(at, 0, 1);
		return at;
	}

	/**
	 * {@code call} as Mixin binds it: a call on the mixin itself is a call on the target, provided the mixin declares no
	 * body for it but a {@code @Shadow} under the target's own name (or inherits it); anything else stays as written.
	 */
	private static Getter bound(ClassNode mixin, String target, MethodInsnNode call) {
		if (!call.owner.equals(mixin.name)) return new Getter(call.getOpcode(), call.owner, call.name, call.desc);
		for (MethodNode declared : mixin.methods) {
			if (!declared.name.equals(call.name) || !declared.desc.equals(call.desc)) continue;
			AnnotationNode shadow = annotation(declared, SHADOW);
			if (shadow == null || MixinFit.value(shadow, "prefix") != null || MixinFit.value(shadow, "aliases") != null
					|| declared.name.startsWith("shadow$")) return null;
		}
		return new Getter(call.getOpcode(), target, call.name, call.desc);
	}

	private static AnnotationNode annotation(MethodNode method, String desc) {
		for (List<AnnotationNode> list : java.util.Arrays.asList(method.visibleAnnotations, method.invisibleAnnotations))
			if (list != null) for (AnnotationNode a : list) if (a.desc.equals(desc)) return a;
		return null;
	}

	/**
	 * The proof for the remembered handler {@code name + descriptor} of {@code mixin} against the defined {@code target}, the
	 * game's classes read as the current pipeline holds them and the native class as the mod's own platform compiled it; null
	 * when it does not hold.
	 */
	static String proof(String mixin, String name, String descriptor, ClassNode target) {
		return proof(mixin, name, descriptor, target,
				owner -> owner.equals(target.name) ? target : NativeGameReferences.current(owner),
				owner -> MixinBindings.nativeClass(mixin.replace('.', '/'), owner));
	}

	/**
	 * {@link #proof(String, String, String, ClassNode)} with {@code classes} giving a class by internal name as the current
	 * pipeline holds it, and {@code natives} the class the mod was compiled against (null: none).
	 */
	static String proof(String mixin, String name, String descriptor, ClassNode target, Function<String, ClassNode> classes,
			Function<String, ClassNode> natives) {
		Plan plan = PLANS.get(mixin.replace('/', '.') + "#" + name + descriptor);
		if (plan == null || classes == null || natives == null) return null;
		MethodNode current = MixinTargetSelectors.unambiguous(plan.handler(), target);
		if (current == null || (current.access & Opcodes.ACC_STATIC) != 0 || MixinNativeEquivalence.knownDead(target, current)) return null;
		ClassNode nativeOwner = natives.apply(target.name);
		MethodNode nativeMethod = nativeOwner == null ? null : MixinTargetSelectors.unambiguous(plan.handler(), nativeOwner);
		if (nativeMethod == null || !(nativeMethod.name + nativeMethod.desc).equals(current.name + current.desc)) return null;
		// The redirect found nothing because the base makes the call no more; natively it is made at least once.
		if (count(current, plan, plan.narrow()) != 0) return null;
		List<NativeCallChanges.Site> narrowNative = sites(nativeOwner, nativeMethod, plan, plan.narrow());
		List<NativeCallChanges.Site> wideNative = sites(nativeOwner, nativeMethod, plan, plan.wide());
		List<NativeCallChanges.Site> wideCurrent = sites(target, current, plan, plan.wide());
		if (narrowNative == null || narrowNative.isEmpty() || wideNative == null || wideCurrent == null
				|| wideCurrent.size() != wideNative.size() + narrowNative.size()) return null;
		// Each native wide call is still made, and each native narrow call has become exactly one of the others.
		List<NativeCallChanges.Site> extra = new ArrayList<>(wideCurrent);
		for (NativeCallChanges.Site kept : wideNative) if (!extra.remove(only(extra, kept, plan.lead()))) return null;
		HandlerFlow flow = HandlerFlow.of(target.name, current);
		if (flow == null) return null;
		int operands = plan.lead() + plan.added().size();
		Values values = new Values(target, classes);
		for (NativeCallChanges.Site widened : narrowNative) {
			NativeCallChanges.Site counterpart = only(extra, widened, plan.lead());
			if (counterpart == null) return null;
			extra.remove(counterpart);
			for (int k = 0; k < plan.added().size(); k++) {
				List<MethodInsnNode> chain = chain(flow, current, counterpart.call(), plan.lead() + k, operands);
				if (chain == null) return null;
				List<Getter> made = chain.stream().map(c -> new Getter(c.getOpcode(), c.owner, c.name, c.desc)).toList();
				if (!values.equal(plan.added().get(k), made)) return null;
			}
		}
		return "The final selected method already makes " + plan.name() + "'s wider overload, which the handler makes instead of the "
				+ "redirected call, at every site where the class the mod was compiled against makes the redirected call: the same "
				+ "leading operands, and each added operand the value the handler computes from the target instance";
	}

	/** How many calls of {@code O.m(desc)} {@code method} makes. */
	private static int count(MethodNode method, Plan plan, String desc) {
		int count = 0;
		for (AbstractInsnNode instruction : method.instructions)
			if (instruction instanceof MethodInsnNode call && call.owner.equals(plan.owner()) && call.name.equals(plan.name()) && call.desc.equals(desc)) count++;
		return count;
	}

	/** The sites of {@code O.m(desc)} in {@code method}; null when any of its calls has operands that cannot be read. */
	private static List<NativeCallChanges.Site> sites(ClassNode owner, MethodNode method, Plan plan, String desc) {
		List<NativeCallChanges.Site> out = NativeCallChanges.sites(owner, method).stream().filter(site -> site.call().owner.equals(plan.owner())
				&& site.call().name.equals(plan.name()) && site.call().desc.equals(desc)).toList();
		return out.size() == count(method, plan, desc) ? out : null;
	}

	/** The one site of {@code among} whose leading operands equal {@code site}'s; null for none or several. */
	private static NativeCallChanges.Site only(List<NativeCallChanges.Site> among, NativeCallChanges.Site site, int lead) {
		if (site.operands().size() < lead) return null;
		List<NativeCallChanges.Expr> leading = site.operands().subList(0, lead);
		NativeCallChanges.Site found = null;
		for (NativeCallChanges.Site candidate : among) {
			if (candidate.operands().size() < lead || !candidate.operands().subList(0, lead).equals(leading)) continue;
			if (found != null) return null;
			found = candidate;
		}
		return found;
	}

	/** Value equality of two getter chains on the target instance. */
	private static final class Values {
		private final ClassNode target;
		private final Function<String, ClassNode> classes;

		Values(ClassNode target, Function<String, ClassNode> classes) {
			this.target = target;
			this.classes = classes;
		}

		/**
		 * Whether both chains compute the same value: once back-references are taken out at the instance, the same number of
		 * calls, each resolving to the same declaration — the same method run on the same object.
		 */
		boolean equal(List<Getter> handler, List<Getter> current) {
			List<Getter> a = reduced(handler), b = reduced(current);
			if (a == null || b == null || a.size() != b.size()) return false;
			for (int i = 0; i < a.size(); i++) {
				String x = resolve(a.get(i)), y = resolve(b.get(i));
				if (x == null || !x.equals(y)) return false;
			}
			return true;
		}

		private List<Getter> reduced(List<Getter> chain) {
			List<Getter> rest = chain;
			while (rest.size() >= 2 && backReference(rest.get(0), rest.get(1))) rest = rest.subList(2, rest.size());
			return rest;
		}

		/** The declaration a call resolves to from its owner up the superclass chain, as {@code owner.name desc}; null when unknown. */
		private String resolve(Getter call) {
			MethodNode found = null;
			String declaring = null;
			for (String at = call.owner(); at != null && found == null; ) {
				ClassNode node = classes.apply(at);
				if (node == null) return null;
				for (MethodNode method : node.methods)
					if (method.name.equals(call.name()) && method.desc.equals(call.desc()) && (method.access & Opcodes.ACC_STATIC) == 0) {
						found = method;
						declaring = node.name;
					}
				at = node.superName;
			}
			return found == null ? null : declaring + "." + call.name() + call.desc();
		}

		/** The method an object of exactly class {@code at} runs for {@code call}, with the class declaring it; null when unknown. */
		private Map.Entry<ClassNode, MethodNode> dispatched(String at, Getter call) {
			while (at != null) {
				ClassNode node = classes.apply(at);
				if (node == null) return null;
				for (MethodNode method : node.methods)
					if (method.name.equals(call.name()) && method.desc.equals(call.desc()) && (method.access & Opcodes.ACC_STATIC) == 0)
						return (method.access & Opcodes.ACC_ABSTRACT) != 0 ? null : Map.entry(node, method);
				at = node.superName;
			}
			return null;
		}

		/** The final field {@code getter}'s body returns, of the class declaring it: {@code return this.f;} and nothing else. */
		private static FieldNode returnedField(ClassNode owner, MethodNode getter) {
			List<AbstractInsnNode> code = new ArrayList<>();
			for (AbstractInsnNode instruction : getter.instructions) if (instruction.getOpcode() >= 0) code.add(instruction);
			if (code.size() != 3 || !(code.get(0) instanceof VarInsnNode self) || self.getOpcode() != Opcodes.ALOAD || self.var != 0
					|| !(code.get(1) instanceof FieldInsnNode read) || read.getOpcode() != Opcodes.GETFIELD || !read.owner.equals(owner.name)
					|| code.get(2).getOpcode() != Opcodes.ARETURN || getter.tryCatchBlocks != null && !getter.tryCatchBlocks.isEmpty()) return null;
			for (FieldNode field : owner.fields)
				if (field.name.equals(read.name) && field.desc.equals(read.desc))
					return (field.access & (Opcodes.ACC_FINAL | Opcodes.ACC_STATIC)) == Opcodes.ACC_FINAL ? field : null;
			return null;
		}

		/**
		 * Whether {@code this.first().second()} is {@code this}: {@code first}, as the target runs it, returns a final field
		 * every constructor of its class assigns exactly once (one that delegates to another, never), always to a
		 * {@code new C(…)} handed {@code this} at one argument position; {@code second}, as {@code C} runs it, returns a final
		 * field of {@code C} that the constructor called there assigns exactly once, from that argument.
		 */
		private boolean backReference(Getter first, Getter second) {
			Map.Entry<ClassNode, MethodNode> outer = dispatched(target.name, first);
			if (outer == null) return false;
			ClassNode holder = outer.getKey();
			FieldNode field = returnedField(holder, outer.getValue());
			if (field == null) return false;
			String created = null, constructor = null;
			int position = -1;
			for (MethodNode init : holder.methods) {
				if (!init.name.equals("<init>")) continue;
				HandlerFlow flow = HandlerFlow.of(holder.name, init);
				if (flow == null) return false;
				boolean delegates = !flow.calls(c -> c.getOpcode() == Opcodes.INVOKESPECIAL && c.name.equals("<init>") && c.owner.equals(holder.name)
						&& HandlerFlow.onlyParameter(flow.argument(c, 0), 0)).isEmpty();
				List<AbstractInsnNode> writes = writes(init, holder.name, field);
				if (delegates) {
					if (!writes.isEmpty()) return false;
					continue;
				}
				if (writes.size() != 1 || !HandlerFlow.onlyParameter(flow.operand(writes.getFirst(), 0, 2), 0)) return false;
				if (!(HandlerFlow.only(flow.operand(writes.getFirst(), 1, 2)) instanceof TypeInsnNode allocation) || allocation.getOpcode() != Opcodes.NEW) return false;
				List<MethodInsnNode> built = flow.calls(c -> c.getOpcode() == Opcodes.INVOKESPECIAL && c.name.equals("<init>") && c.owner.equals(allocation.desc)
						&& HandlerFlow.only(flow.argument(c, 0)) == allocation);
				if (built.size() != 1) return false;
				MethodInsnNode init2 = built.getFirst();
				int at = -1;
				Type[] arguments = Type.getArgumentTypes(init2.desc);
				for (int k = 0; k < arguments.length; k++) {
					if (!HandlerFlow.onlyParameter(flow.argument(init2, k + 1), 0)) continue;
					if (at >= 0) return false;
					at = k;
				}
				if (at < 0 || created != null && (!created.equals(allocation.desc) || !constructor.equals(init2.desc) || position != at)) return false;
				created = allocation.desc;
				constructor = init2.desc;
				position = at;
			}
			if (created == null) return false;
			// The allocation decides the class exactly: what `second` runs is what that class dispatches.
			Map.Entry<ClassNode, MethodNode> inner = dispatched(created, second);
			if (inner == null || !inner.getKey().name.equals(created)) return false;
			ClassNode made = inner.getKey();
			FieldNode back = returnedField(made, inner.getValue());
			if (back == null) return false;
			MethodNode init = null;
			for (MethodNode method : made.methods) if (method.name.equals("<init>") && method.desc.equals(constructor)) init = method;
			HandlerFlow flow = init == null ? null : HandlerFlow.of(made.name, init);
			if (flow == null || !flow.calls(c -> c.getOpcode() == Opcodes.INVOKESPECIAL && c.name.equals("<init>") && c.owner.equals(made.name)
					&& HandlerFlow.onlyParameter(flow.argument(c, 0), 0)).isEmpty()) return false;
			List<AbstractInsnNode> writes = writes(init, made.name, back);
			int slot = 1;
			Type[] arguments = Type.getArgumentTypes(constructor);
			for (int k = 0; k < position; k++) slot += arguments[k].getSize();
			return writes.size() == 1 && HandlerFlow.onlyParameter(flow.operand(writes.getFirst(), 0, 2), 0)
					&& HandlerFlow.onlyParameter(flow.operand(writes.getFirst(), 1, 2), slot);
		}

		private static List<AbstractInsnNode> writes(MethodNode method, String owner, FieldNode field) {
			List<AbstractInsnNode> out = new ArrayList<>();
			for (AbstractInsnNode instruction : method.instructions)
				if (instruction instanceof FieldInsnNode write && write.getOpcode() == Opcodes.PUTFIELD && write.owner.equals(owner)
						&& write.name.equals(field.name) && write.desc.equals(field.desc)) out.add(write);
			return out;
		}
	}
}
