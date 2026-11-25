/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;
import java.util.function.Function;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import net.forbric.kernel.util.ForbricLog;

/**
 * Wraps an eligible {@code @WrapOperation} handler whose call the surviving carrier reordered or widened.
 *
 * <p>{@link MixinAtWidenedCall} moves an injection point onto a carrier's longer call only for injectors whose handler
 * does not mirror the call's arguments; this one does, and Mixin rejects it outright on any other shape. NeoForge's
 * {@code ServerGamePacketListenerImpl.handlePickItemFromBlock} calls
 * {@code BlockState.getCloneItemStack(BlockPos, LevelReader, boolean, Player)} where vanilla calls
 * {@code getCloneItemStack(LevelReader, BlockPos, boolean)} — the same operation, NeoForge's form carrying the player to
 * its block hook — so fabric-api's pick-block wrap ({@code PlayerPickItemEvents.BLOCK}) matched nothing and the event
 * never fired.
 *
 * <p>The handler is renamed aside and a new one takes the current call's shape: it carries the annotation with the
 * {@code @At} moved to the current call, and hands the original exactly the arguments it was written for, with an
 * {@code Operation} of the old shape ({@code KernelWrapOperations.reordered}): what it passes goes to the current call in
 * the current order, the extra arguments as the current call had them. Arguments it changes are changed; the call it skips
 * is skipped; the carrier's own call, with whatever its extra arguments feed, still runs whenever the handler calls it.
 *
 * <p>Not {@code @Redirect}. A redirect REPLACES the call, and on the base that call is the carrier's extended
 * one: fabric-renderer-api's {@code hasMaterialFlag} redirects would have replaced NeoForge's context-aware
 * {@code hasMaterialFlag(BlockAndTintGetter, BlockPos, BlockState, int)} — and every NeoForge model's override of it —
 * with Fabric's own lookup. On vanilla that redirect replaces a vanilla call; here it would silently take a feature
 * from the other ecosystem's mods, so it is left unbound, as it was.
 *
 * <h2>When</h2>
 *
 * <p>The decision is structural for every guest: no mod, mixin or handler name is an admission key. The original
 * handler and the original operation remain in the chain, and every carrier-only argument retains its call-site
 * value. A handler can change the arguments it owns or skip the call, exactly as it could on its own platform.
 * This does not make independently registered callbacks commute; combined-runtime behaviour is tested separately.
 *
 * <p>And then only on evidence the injection is dead and the operation is there: the named call is in none of the bodies the
 * injector selects; exactly one other descriptor of the same owner and name, with the same return type, is; and each
 * argument the mod named has exactly one argument of the same type in that call, no two sharing one. A repeated type
 * would make the mapping a guess, and a guess here hands a handler the wrong object silently; it is refused, like a
 * {@code @Group}, a slice, an ordinal, a static-ness the handler does not match, or a handler whose parameters are not
 * (receiver, arguments, Operation, trailing captures). {@code -Dforbric.wrapOperationShim=off} wraps nothing.
 *
 * <p>A wrap of a construction the carrier widened is decided by {@link MixinAtWidenedCall}, which moves its
 * {@code @At(NEW)} and asks {@link #wrapWidenedConstruction} for the same wrapper with no receiver
 * ({@code -Dforbric.mixinAtWidenWrap=off} there).
 */
public final class MixinWrapOperationShim {
	public static final String PROPERTY = "forbric.wrapOperationShim";
	static final String RUNTIME = "net/forbric/kernel/runtime/KernelWrapOperations";
	static final String WRAP_OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
	static final String OPERATION = "com/llamalad7/mixinextras/injector/wrapoperation/Operation";
	private static final String GROUP = "Lorg/spongepowered/asm/mixin/injection/Group;";


	private MixinWrapOperationShim() {
	}

	/** A call rename reviewed by a specific adapter; the old argument contract is still checked here. */
	static int adaptExplicit(ClassNode mixin, MethodNode handler, MethodInsnNode live) {
		AnnotationNode injector=MixinFit.injectorOf(handler);
		if(injector==null||!WRAP_OPERATION.equals(injector.desc)||MixinFit.atNodes(injector).size()!=1)return 0;
		AnnotationNode at=MixinFit.atNodes(injector).getFirst();
		MixinAtWidenedCall.Member old=named(at);
		if(old==null||!old.owner().equals(live.owner)||!Type.getReturnType(old.descriptor()).equals(Type.getReturnType(live.desc)))return 0;
		if(old.name().equals(live.name)&&old.descriptor().equals(live.desc))return 0;
		Type[] wanted=Type.getArgumentTypes(old.descriptor()), available=Type.getArgumentTypes(live.desc);
		if(Arrays.equals(wanted,available)){MixinPlayerWorldCallbackAdapter.set(at,"target","L"+live.owner+";"+live.name+live.desc);return 1;}
		int[] mapping=argumentMapping(wanted,available);if(mapping==null)return 0;
		Type[] params=Type.getArgumentTypes(handler.desc);int receiver=live.getOpcode()==Opcodes.INVOKESTATIC?0:1;
		if(params.length<receiver+wanted.length+1||!params[receiver+wanted.length].equals(Type.getObjectType(OPERATION)))return 0;
		for(int i=0;i<wanted.length;i++)if(!params[receiver+i].equals(wanted[i]))return 0;
		var renamed=new MixinAtWidenedCall.Member(live.owner,live.name,old.descriptor());
		mixin.methods.add(wrap(mixin,handler,new Plan(injector,at,renamed,live.desc,mapping,receiver==0,null,null)));return 1;
	}

	static boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"));
	}

	/** Wraps every eligible handler in {@code mixin}; returns how many. {@code targets} must return nodes WITH code. */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if (!enabled() || mixin == null || mixin.methods == null || targets == null) return 0;
		List<ClassNode> targetNodes = new ArrayList<>();
		for (String targetName : MixinOverloadPin.targetsOf(mixin)) {
			ClassNode target = targets.apply(targetName);
			if (target != null && target.methods != null && !target.methods.isEmpty()) targetNodes.add(target);
		}
		if (targetNodes.isEmpty()) return 0;
		int wrapped = 0;
		for (MethodNode handler : new ArrayList<>(mixin.methods)) {
			Plan plan = plan(mixin.name, handler, targetNodes, targetNodes.size() == 1 ? targetNodes.getFirst() : null);
			if (plan == null) continue;
			mixin.methods.add(wrap(mixin, handler, plan));
			wrapped++;
		}
		return wrapped;
	}

	/**
	 * The current call {@link #adapt} will point this handler's {@code @At} at, as an {@code @At} target, or null when it
	 * wraps nothing — the same decision, nothing changed. {@link MixinFit} asks this so a reviewed wrap's anchor reads as
	 * resolved exactly when the wrap will make it so. {@code declared}: the target's methods WITH instructions.
	 */
	public static String wouldWrap(String mixinName, MethodNode handler, List<MethodNode> declared) {
		if (!enabled() || mixinName == null || handler == null || declared == null) return null;
		// No class to bind against: the methods alone, under no owner, so a selector naming an owner binds none of them.
		ClassNode view = new ClassNode();
		view.methods = new ArrayList<>(declared);
		Plan plan = plan(mixinName, handler, List.of(view), null);
		return plan == null ? null : plan.point();
	}

	public static String wouldWrap(ClassNode mixin, MethodNode handler, ClassNode target) {
		if (!enabled()) return null;
		Plan plan = plan(mixin.name, handler, List.of(target), target);
		return plan == null ? null : plan.point();
	}

	/**
	 * One wrap, decided: the injector and its point, the call it named, the current call, and the argument mapping.
	 * {@code construction} is the {@code @At(NEW)} target the point now names when the wrapped operation is a
	 * construction, null for a call.
	 */
	private record Plan(AnnotationNode injector, AnnotationNode at, MixinAtWidenedCall.Member named, String merged,
			int[] mapping, boolean staticCall, Integer ordinal, String construction) {
		/** The {@code @At} target of the current operation. */
		String point() {
			return construction != null ? construction : "L" + named.owner() + ";" + named.name() + merged;
		}
	}

	/**
	 * The wrapper for a {@code @WrapOperation} of a construction {@link MixinAtWidenedCall} moved from {@code named} to
	 * {@code moved} (both {@code @At(NEW)} constructor targets, the second the first with the carrier's arguments
	 * appended): built as a call's wrapper is, with no receiver — the handler is set aside under its own arguments and an
	 * {@code Operation} that hands the construction the call site's appended ones. MixinAtWidenedCall decided the shape.
	 */
	static MethodNode wrapWidenedConstruction(ClassNode mixin, MethodNode handler, AnnotationNode injector, String named,
			String moved) {
		Type type = Type.getReturnType(named);
		Type[] wanted = Type.getArgumentTypes(named);
		String merged = Type.getMethodDescriptor(Type.VOID_TYPE, Type.getArgumentTypes(moved));
		int[] mapping = argumentMapping(wanted, Type.getArgumentTypes(merged));
		MixinAtWidenedCall.Member constructor = new MixinAtWidenedCall.Member(type.getInternalName(), "<init>",
				Type.getMethodDescriptor(Type.VOID_TYPE, wanted));
		return wrap(mixin, handler, new Plan(injector, MixinFit.atNodes(injector).getFirst(), constructor, merged, mapping, true,
				null, moved));
	}

	private static Plan plan(String mixinName, MethodNode handler, List<ClassNode> classes, ClassNode target) {
		if (handler.name.contains(MixinHandlerShim.INNER_SUFFIX)) return null;
		List<AnnotationNode> annotations = new ArrayList<>();
		if (handler.visibleAnnotations != null) annotations.addAll(handler.visibleAnnotations);
		if (handler.invisibleAnnotations != null) annotations.addAll(handler.invisibleAnnotations);
		if (annotations.stream().anyMatch(a -> GROUP.equals(a.desc))) return null;
		AnnotationNode injector = MixinFit.injectorOf(handler);
		if (injector == null || !WRAP_OPERATION.equals(injector.desc)) return null;
		if (MixinFit.value(injector, "slice") != null || MixinFit.value(injector, "target") != null) return null;
		List<AnnotationNode> points = MixinFit.atNodes(injector);
		if (points.size() != 1) return null;
		AnnotationNode at = points.getFirst();
		if (!"INVOKE".equals(MixinFit.asString(MixinFit.value(at, "value")))
				|| MixinFit.value(at, "slice") != null) return null;
		MixinAtWidenedCall.Member named = named(at);
		if (named == null) return null;

		List<MethodNode> bodies = selected(handler, classes);
		if (bodies.isEmpty()) return null;
		Set<String> candidates = new LinkedHashSet<>();
		Boolean staticCall = null;
		for (MethodNode body : bodies) {
			if (body.instructions == null) return null;
			for (AbstractInsnNode insn : body.instructions) {
				if (!(insn instanceof MethodInsnNode call) || !call.owner.equals(named.owner()) || !call.name.equals(named.name())) continue;
				if (call.desc.equals(named.descriptor())) return null;   // the named call is here: it binds as written
				if (!Type.getReturnType(call.desc).equals(Type.getReturnType(named.descriptor()))) continue;
				boolean isStatic = call.getOpcode() == Opcodes.INVOKESTATIC;
				if (staticCall != null && staticCall != isStatic) return null;
				staticCall = isStatic;
				candidates.add(call.desc);
			}
		}
		if (candidates.size() != 1) return null;
		String merged = candidates.iterator().next();
		Type[] wanted = Type.getArgumentTypes(named.descriptor());
		Type[] available = Type.getArgumentTypes(merged);
		int[] mapping = argumentMapping(wanted, available);
		if (mapping == null) return null;
		Integer ordinal = null;
		if (MixinFit.value(at, "ordinal") instanceof Number n && n.intValue() >= 0) {
			// The correspondence reads the ordinal as a native count; one already counted over the current body is not.
			if (target == null || bodies.size() != 1 || CurrentBodyOrdinals.counted(handler)) return null;
			ordinal = InvocationOrdinals.correspondence(mixinName, target, bodies.getFirst(), named, merged, n.intValue());
			if (ordinal == null) return null;
		}

		// The handler must be (receiver?, the named arguments, Operation, trailing captures) and return the call's type.
		Type[] params = Type.getArgumentTypes(handler.desc);
		int receiver = staticCall ? 0 : 1;
		int head = receiver + wanted.length + 1;
		if (params.length < head || !Type.getReturnType(handler.desc).equals(Type.getReturnType(named.descriptor()))) return null;
		if (receiver == 1 && !params[0].equals(Type.getObjectType(named.owner()))) return null;
		for (int i = 0; i < wanted.length; i++) if (!params[receiver + i].equals(wanted[i])) return null;
		if (!params[receiver + wanted.length].equals(Type.getObjectType(OPERATION))) return null;
		for (int i = 0; i < head; i++) if (annotated(handler, i)) return null;   // sugar only after the call's shape
		boolean handlerStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
		for (MethodNode body : bodies) {
			if (handlerStatic != ((body.access & Opcodes.ACC_STATIC) != 0)) return null;
		}
		return new Plan(injector, at, named, merged, mapping, staticCall, ordinal, null);
	}

	/** Builds the outer handler along {@code plan} and turns {@code handler} into its inner one. */
	private static MethodNode wrap(ClassNode mixin, MethodNode handler, Plan plan) {
		AnnotationNode injector = plan.injector();
		AnnotationNode at = plan.at();
		MixinAtWidenedCall.Member named = plan.named();
		String merged = plan.merged();
		int[] mapping = plan.mapping();
		Type[] wanted = Type.getArgumentTypes(named.descriptor());
		Type[] available = Type.getArgumentTypes(merged);
		Type[] params = Type.getArgumentTypes(handler.desc);
		int receiver = plan.staticCall() ? 0 : 1;
		int head = receiver + wanted.length + 1;
		boolean handlerStatic = (handler.access & Opcodes.ACC_STATIC) != 0;

		// The new handler: (receiver?, current arguments, Operation, trailing) → the original.
		List<Type> outerParams = new ArrayList<>();
		if (receiver == 1) outerParams.add(params[0]);
		outerParams.addAll(Arrays.asList(available));
		outerParams.addAll(Arrays.asList(params).subList(receiver + wanted.length, params.length));
		MethodNode outer = new MethodNode(Opcodes.ASM9, handler.access, handler.name,
				Type.getMethodDescriptor(Type.getReturnType(handler.desc), outerParams.toArray(Type[]::new)), null, null);
		outer.visibleAnnotations = handler.visibleAnnotations == null ? null : new ArrayList<>(handler.visibleAnnotations);
		outer.invisibleAnnotations = handler.invisibleAnnotations == null ? null : new ArrayList<>(handler.invisibleAnnotations);
		int shift = available.length - wanted.length;
		outer.visibleParameterAnnotations = shifted(handler.visibleParameterAnnotations, params.length, shift, head, outerParams.size());
		outer.invisibleParameterAnnotations = shifted(handler.invisibleParameterAnnotations, params.length, shift, head, outerParams.size());

		int[] slots = new int[outerParams.size()];
		int slot = handlerStatic ? 0 : 1;
		for (int i = 0; i < outerParams.size(); i++) {
			slots[i] = slot;
			slot += outerParams.get(i).getSize();
		}
		if (!handlerStatic) outer.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		if (receiver == 1) outer.instructions.add(new VarInsnNode(Opcodes.ALOAD, slots[0]));
		for (int i = 0; i < wanted.length; i++) {
			int position = receiver + mapping[i];
			outer.instructions.add(new VarInsnNode(outerParams.get(position).getOpcode(Opcodes.ILOAD), slots[position]));
		}
		int trailingFrom = receiver + available.length;
		// KernelWrapOperations.reordered(original, receiver, "i→j,…", extras in current order)
		outer.instructions.add(new VarInsnNode(Opcodes.ALOAD, slots[trailingFrom]));
		outer.instructions.add(new InsnNode(receiver == 1 ? Opcodes.ICONST_1 : Opcodes.ICONST_0));
		StringJoiner map = new StringJoiner(",");
		for (int position : mapping) map.add(Integer.toString(position));
		outer.instructions.add(new LdcInsnNode(map.toString()));
		pushInt(outer, available.length);
		outer.instructions.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"));
		for (int j = 0; j < available.length; j++) {
			if (mapped(mapping, j)) continue;
			outer.instructions.add(new InsnNode(Opcodes.DUP));
			pushInt(outer, j);
			outer.instructions.add(new VarInsnNode(available[j].getOpcode(Opcodes.ILOAD), slots[receiver + j]));
			box(outer, available[j]);
			outer.instructions.add(new InsnNode(Opcodes.AASTORE));
		}
		outer.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RUNTIME, "reordered", "(L" + OPERATION
				+ ";ZLjava/lang/String;[Ljava/lang/Object;)L" + OPERATION + ";", false));
		trailingFrom++;
		for (int i = trailingFrom; i < outerParams.size(); i++) {
			outer.instructions.add(new VarInsnNode(outerParams.get(i).getOpcode(Opcodes.ILOAD), slots[i]));
		}
		// The body aside under a name of this mixin's own, as every shim sets one aside: one name per target and handler name
		// would be one method for two mixins.
		String inner = MixinHandlerShim.asideName(mixin.name, handler.name, MixinHandlerShim.INNER_SUFFIX);
		outer.instructions.add(MixinHandlerShim.callOwn(mixin, handlerStatic, inner,
				handler.desc));
		outer.instructions.add(new InsnNode(Type.getReturnType(handler.desc).getOpcode(Opcodes.IRETURN)));
		outer.maxLocals = slot;
		outer.maxStack = 8 + slot * 2;

		for (int i = 0; i + 1 < at.values.size(); i += 2) {
			if ("target".equals(at.values.get(i))) at.values.set(i + 1, plan.point());
			if ("ordinal".equals(at.values.get(i)) && plan.ordinal() != null) at.values.set(i + 1, plan.ordinal());
		}
		if (plan.ordinal() != null) CurrentBodyOrdinals.mark(outer);
		String originalName = handler.name;
		handler.name = inner;
		// Ordinary helpers may call the injector directly too. They keep its original argument contract.
		for (MethodNode caller : mixin.methods) for (AbstractInsnNode instruction : caller.instructions) {
			if (instruction instanceof MethodInsnNode call && call.owner.equals(mixin.name)
					&& call.name.equals(originalName) && call.desc.equals(handler.desc)) call.name = handler.name;
		}
		handler.visibleAnnotations = without(handler.visibleAnnotations, injector.desc);
		handler.invisibleAnnotations = without(handler.invisibleAnnotations, injector.desc);
		handler.visibleParameterAnnotations = null;
		handler.invisibleParameterAnnotations = null;
		if (plan.construction() != null) {
			ForbricLog.info("[Forbric/Mixin] %s: %s wraps NEW %s%s — the surviving carrier's form of the construction it was "
					+ "written for (%s), with the arguments the carrier appended; the handler is handed the arguments it was "
					+ "written for, and the construction it asks for gets the appended ones as the call site had them",
					mixin.name.replace('/', '.'), outer.name, named.owner().replace('/', '.'), merged, named.descriptor());
		} else {
			ForbricLog.info("[Forbric/Mixin] %s: %s now wraps %s%s — the surviving carrier's form of the call it was written for "
					+ "(%s), and hands the handler its own argument order", mixin.name.replace('/', '.'), outer.name,
					named.name(), merged, named.descriptor());
		}
		return outer;
	}

	/** Appended arguments have an exact positional contract, even when their types repeat. */
	static int[] argumentMapping(Type[] wanted, Type[] available) {
		if (available.length > wanted.length && Arrays.equals(wanted, Arrays.copyOf(available, wanted.length))) {
			int[] mapping = new int[wanted.length];
			for (int i = 0; i < mapping.length; i++) mapping[i] = i;
			return mapping;
		}
		return embedding(wanted, available);
	}

	/** For each wanted argument, the one available argument of the same type; null when any is absent or shared. */
	static int[] embedding(Type[] wanted, Type[] available) {
		if (available.length <= wanted.length && Arrays.equals(wanted, available)) return null;
		int[] mapping = new int[wanted.length];
		boolean[] used = new boolean[available.length];
		for (int i = 0; i < wanted.length; i++) {
			int found = -1;
			for (int j = 0; j < available.length; j++) {
				if (!available[j].equals(wanted[i])) continue;
				if (found >= 0) return null;
				found = j;
			}
			if (found < 0 || used[found]) return null;
			used[found] = true;
			mapping[i] = found;
		}
		return mapping;
	}

	private static boolean mapped(int[] mapping, int position) {
		for (int value : mapping) if (value == position) return true;
		return false;
	}

	private static void pushInt(MethodNode method, int value) {
		if (value >= -1 && value <= 5) method.instructions.add(new InsnNode(Opcodes.ICONST_0 + value));
		else if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) method.instructions.add(new IntInsnNode(Opcodes.BIPUSH, value));
		else method.instructions.add(new IntInsnNode(Opcodes.SIPUSH, value));
	}

	private static void box(MethodNode method, Type type) {
		String wrapper = switch (type.getSort()) {
			case Type.BOOLEAN -> "java/lang/Boolean";
			case Type.BYTE -> "java/lang/Byte";
			case Type.CHAR -> "java/lang/Character";
			case Type.SHORT -> "java/lang/Short";
			case Type.INT -> "java/lang/Integer";
			case Type.LONG -> "java/lang/Long";
			case Type.FLOAT -> "java/lang/Float";
			case Type.DOUBLE -> "java/lang/Double";
			default -> null;
		};
		if (wrapper == null) return;
		method.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, wrapper, "valueOf",
				"(" + type.getDescriptor() + ")L" + wrapper + ";", false));
	}

	private static boolean annotated(MethodNode handler, int parameter) {
		for (List<AnnotationNode>[] all : List.of(nonNull(handler.visibleParameterAnnotations), nonNull(handler.invisibleParameterAnnotations))) {
			if (parameter < all.length && all[parameter] != null && !all[parameter].isEmpty()) return true;
		}
		return false;
	}

	@SuppressWarnings("unchecked")
	private static List<AnnotationNode>[] nonNull(List<AnnotationNode>[] annotations) {
		return annotations == null ? new List[0] : annotations;
	}

	/** The handler's parameter annotations moved to the outer's positions: the call's shape is unannotated, trailing ones shift. */
	@SuppressWarnings("unchecked")
	static List<AnnotationNode>[] shifted(List<AnnotationNode>[] original, int handlerParams, int shift, int head, int outerParams) {
		if (original == null) return null;
		List<AnnotationNode>[] moved = new List[outerParams];
		for (int i = head; i < Math.min(original.length, handlerParams); i++) {
			if (original[i] != null) moved[i + shift] = new ArrayList<>(original[i]);
		}
		return moved;
	}

	/**
	 * The target methods the handler's injector binds, in each target class as Mixin binds it
	 * ({@link MixinTargetSelectors}): owner-qualified, dotted, spaced or bare — a bare name binding the first method of
	 * that name the class declares. A class where Mixin would refuse the selectors contributes none.
	 */
	private static List<MethodNode> selected(MethodNode handler, List<ClassNode> classes) {
		List<MethodNode> bodies = new ArrayList<>();
		for (ClassNode target : classes) {
			List<MethodNode> bound = MixinTargetSelectors.bound(handler, target);
			if (bound != null) bodies.addAll(bound);
		}
		return bodies;
	}

	/**
	 * The call the {@code @At} names, read as Mixin reads a target ({@link MixinFit#parseMember}: whitespace dropped, a
	 * dotted owner the class): only a target that spells its owner and a method descriptor, since this shim decides on
	 * the current bodies alone, where a shorter target already matches the carrier's other form of the call.
	 */
	private static MixinAtWidenedCall.Member named(AnnotationNode at) {
		MixinFit.Member member = MixinFit.parseMember(MixinFit.asString(MixinFit.value(at, "target")));
		if (member == null || member.owner() == null || member.owner().isEmpty() || member.desc() == null
				|| !member.desc().startsWith("(")) return null;
		return new MixinAtWidenedCall.Member(member.owner(), member.name(), member.desc());
	}

	private static List<AnnotationNode> without(List<AnnotationNode> annotations, String desc) {
		if (annotations == null) return null;
		List<AnnotationNode> kept = new ArrayList<>();
		for (AnnotationNode annotation : annotations) if (!desc.equals(annotation.desc)) kept.add(annotation);
		return kept;
	}
}
