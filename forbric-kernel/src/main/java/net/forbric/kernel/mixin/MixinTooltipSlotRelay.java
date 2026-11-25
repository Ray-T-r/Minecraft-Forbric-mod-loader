/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

import net.forbric.kernel.boot.KernelLifecycle;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * A hook in vanilla's item tooltip body runs where NeoForge now draws that part of the tooltip.
 *
 * <p>NeoForge keeps vanilla's {@code ItemStack.addDetailsToTooltip} body as the private
 * {@code addDetailsToTooltipComponents}, which nothing calls, and draws a tooltip's component lines from its own
 * appenders instead: {@code addDetailsToTooltip} hands its arguments to {@code ItemTooltipHandler}, which runs one appender
 * per vanilla component, in vanilla's order. R3 ({@link MixinRetarget}) binds a hook written at one of the body's calls in
 * that renamed body, where it never runs. malilib's last tooltip hook ({@code @Inject} after the body's 24th
 * {@code addToTooltip}, {@code BLOCK_STATE}'s) is such a hook: what Litematica, MiniHUD and Tweakeroo add to a tooltip
 * was never drawn.
 *
 * <p>The point of such a hook is a place between two components' lines, and NeoForge has that place: the kernel already
 * wraps each vanilla component's appender ({@code KernelNeoTooltips.around}). So the injector leaves the mixin and the
 * handler becomes a plain method of it, called by a public bridge of the method's own descriptor that Mixin merges into
 * the class with it; the bridge hands the handler the arguments and a callback that cannot be cancelled, as Mixin's own
 * injection would. The kernel's wrap runs the bridge before or after that component's appender, on the appender's stack
 * and arguments, which are the ones the method handed {@code ItemTooltipHandler}.
 *
 * <p>Where the hook runs is read off the body the injector would bind in, at the point Mixin would choose there (its
 * ordinal, or every match): a call that draws one component's lines — a call on {@code this} that returns nothing and is
 * handed the method's {@code Consumer} and exactly one {@code DataComponentType} constant (vanilla's {@code addToTooltip}
 * and {@code addUnitComponentToTooltip}) — is that component's slot, before or after as the point is shifted. Any other
 * call is placed by the component call next to it, when nothing but loads of constants, {@code this} and the method's
 * arguments separates the two, and no branch lands in between: before trinkets' {@code addAttributeTooltips} is after
 * {@code SULFUR_CUBE_CONTENT}'s lines, which is before NeoForge's attribute appender. Anything else stays as R3 binds
 * it, and never runs, as before.
 *
 * <p>Only an {@code @Inject} that cannot cancel, captures no locals and carries no slice or sugar, with one plain
 * {@code INVOKE} point (shifted {@code BEFORE} or {@code AFTER} at most), whose handler takes the method's arguments and
 * its callback or the callback alone; only a mixin of one target; only a method that hands {@code this} and its own
 * arguments, in order, to {@code ItemTooltipHandler}; and only while NeoForge's appenders are built. Nothing here knows a
 * mod. {@code -Dforbric.tooltipSlotRelay=off} relays nothing: the hook is bound in the renamed body and never runs.
 */
public final class MixinTooltipSlotRelay {
	public static final String PROPERTY = "forbric.tooltipSlotRelay";
	/** The handler, renamed aside for its mixin ({@link MixinHandlerShim#asideName}). */
	static final String SUFFIX = "$forbricSlotted";
	/** The public bridge the kernel's appender wrap calls. */
	static final String BRIDGE_SUFFIX = "$forbricSlot";
	static final String HANDLER_CLASS = "net/neoforged/neoforge/common/tooltip/ItemTooltipHandler";
	static final String COMPONENT_TYPE = "Lnet/minecraft/core/component/DataComponentType;";
	private static final String CONSUMER = "Ljava/util/function/Consumer;";
	private static final String CALLBACK_INFO = "org/spongepowered/asm/mixin/injection/callback/CallbackInfo";
	private static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";
	static final String AFTER = "after";
	static final String BEFORE = "before";

	/**
	 * One relayed hook in one place of NeoForge's tooltip: the bridge {@code bridge(desc)} Mixin merges into {@code target},
	 * run before or {@code after} the appender of the component {@code owner.field}.
	 */
	public record Slot(String target, String bridge, String desc, String owner, String field, boolean after, String mixin,
			String handler) {
		/** {@code after DataComponents.BLOCK_STATE}, for a log line. */
		public String place() {
			return (after ? AFTER : BEFORE) + " " + owner.substring(owner.lastIndexOf('/') + 1) + "." + field;
		}

		/** {@code fi.dy.masa.malilib.mixin.item.MixinItemStack.onGetTooltipComponentsLast}, for a log line. */
		public String hook() {
			return mixin.replace('/', '.') + "." + handler;
		}
	}

	private static final Set<Slot> SLOTS = java.util.Collections.synchronizedSet(new LinkedHashSet<>());
	private static volatile boolean closed;

	private MixinTooltipSlotRelay() {
	}

	/** On, and NeoForge's appenders are built: the kernel's wrap of them is where a relayed hook runs. */
	public static boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))
				&& !"off".equalsIgnoreCase(System.getProperty(KernelLifecycle.NEO_TOOLTIP_APPENDERS, "on"));
	}

	// ---------------------------------------------------------------------------------------------------------------
	// The plan

	/**
	 * The relay of {@code handler}'s injector, which R3 binds in {@code renamed}, a body a carrier renamed out of
	 * {@code selected} and nothing calls; null when the injector or the place is not one this relays.
	 */
	static MixinRetarget.Rewrite plan(ClassNode mixin, boolean oneTarget, MethodNode handler, AnnotationNode injector,
			ClassNode target, MethodNode selected, MethodNode renamed) {
		if (!enabled() || !oneTarget || !INJECT.equals(injector.desc) || !renamed.desc.equals(selected.desc)) return null;
		if (!plainHandler(handler, injector, selected)) return null;
		if (!handsToAppenders(target, selected)) return null;
		List<String> slots = slots(target, renamed, MixinFit.atNodes(injector).get(0));
		if (slots == null) return null;
		List<String> places = new ArrayList<>();
		for (String slot : slots) places.add(slot.replace(":", " ").replaceFirst(" .*/", " "));
		String why = "a carrier renamed the vanilla body to " + renamed.name + ", which nothing in the game calls; NeoForge draws "
				+ "its lines from one tooltip appender per component, and the hook runs in the kernel's slot " + String.join(", ", places)
				+ " (carrier-renames.txt)";
		return new MixinRetarget.Rewrite(handler.name + handler.desc, MixinRetarget.Element.SLOT, handler.name + handler.desc,
				selected.name + selected.desc + " " + String.join(" ", slots), why);
	}

	/**
	 * An {@code @Inject} of one method selector that cannot cancel, at one plain {@code INVOKE}, with no locals, slice or
	 * group, on an instance method; its handler returns nothing and takes {@code selected}'s arguments and a
	 * {@code CallbackInfo}, or the callback alone, without sugar or Mixin's parameter annotations. One selector: the relay
	 * takes the whole injector away, and a second method it names would lose the hook.
	 */
	static boolean plainHandler(MethodNode handler, AnnotationNode injector, MethodNode selected) {
		if (Boolean.TRUE.equals(MixinFit.value(injector, "cancellable")) || MixinFit.value(injector, "locals") != null
				|| MixinFit.value(injector, "slice") != null || MixinFit.value(injector, "target") != null
				|| MixinFit.stringList(MixinFit.value(injector, "method")).size() != 1) return false;
		for (List<AnnotationNode> annotations : java.util.Arrays.asList(handler.visibleAnnotations, handler.invisibleAnnotations)) {
			if (annotations != null && annotations.stream().anyMatch(a -> MixinRetarget.GROUP.equals(a.desc))) return false;
		}
		List<AnnotationNode> ats = MixinFit.atNodes(injector);
		if (ats.size() != 1) return false;
		AnnotationNode at = ats.get(0);
		if (!"INVOKE".equals(MixinFit.asString(MixinFit.value(at, "value"))) || MixinFit.value(at, "target") == null
				|| MixinFit.value(at, "by") != null || MixinFit.value(at, "slice") != null) return false;
		String shift = MixinFit.asString(MixinFit.value(at, "shift"));
		if (MixinFit.value(at, "shift") != null && !"BEFORE".equals(shift) && !"AFTER".equals(shift) && !"NONE".equals(shift)) return false;
		if ((handler.access & Opcodes.ACC_STATIC) != 0 || (selected.access & Opcodes.ACC_STATIC) != 0
				|| !Type.getReturnType(handler.desc).equals(Type.VOID_TYPE) || !Type.getReturnType(selected.desc).equals(Type.VOID_TYPE)) {
			return false;
		}
		Type[] params = Type.getArgumentTypes(handler.desc);
		Type[] args = Type.getArgumentTypes(selected.desc);
		if (params.length == 0 || !params[params.length - 1].getInternalName().equals(CALLBACK_INFO)) return false;
		if (params.length != 1) {
			if (params.length != args.length + 1) return false;
			for (int i = 0; i < args.length; i++) if (!params[i].equals(args[i])) return false;
		}
		for (List<AnnotationNode>[] table : java.util.Arrays.asList(handler.visibleParameterAnnotations, handler.invisibleParameterAnnotations)) {
			if (table == null) continue;
			for (List<AnnotationNode> parameter : table) {
				if (parameter == null) continue;
				for (AnnotationNode a : parameter) {
					if (a.desc.startsWith("Lcom/llamalad7/mixinextras/") || a.desc.startsWith("Lorg/spongepowered/")) return false;
				}
			}
		}
		return true;
	}

	/**
	 * Whether {@code method} hands {@code this} and each of its own arguments, in order, to a static method of NeoForge's
	 * {@code ItemTooltipHandler}: its appenders then run on the very values the method was given, which is what lets a hook
	 * written for the method's arguments run in one of them.
	 */
	static boolean handsToAppenders(ClassNode owner, MethodNode method) {
		if (method.instructions == null) return false;
		Type[] args = Type.getArgumentTypes(method.desc);
		for (AbstractInsnNode insn : method.instructions) {
			if (!(insn instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKESTATIC || !call.owner.equals(HANDLER_CLASS)) continue;
			Type[] handed = Type.getArgumentTypes(call.desc);
			if (handed.length != args.length + 1 || !handed[0].getDescriptor().equals("L" + owner.name + ";")) continue;
			boolean own = true;
			for (int i = 0; i < args.length && own; i++) own = handed[i + 1].equals(args[i]);
			AbstractInsnNode load = call;
			int slot = 1;
			int[] slots = new int[args.length];
			for (int i = 0; i < args.length; i++) {
				slots[i] = slot;
				slot += args[i].getSize();
			}
			for (int i = args.length; i >= 0 && own; i--) {
				load = previousReal(load);
				int want = i == 0 ? 0 : slots[i - 1];
				int opcode = i == 0 ? Opcodes.ALOAD : args[i - 1].getOpcode(Opcodes.ILOAD);
				own = load instanceof VarInsnNode var && var.getOpcode() == opcode && var.var == want;
			}
			if (own) return true;
		}
		return false;
	}

	/**
	 * The slots of {@code at}'s point in {@code renamed}, as Mixin would choose its matches there (the ordinal's one, or
	 * every one): {@code after:owner.FIELD} or {@code before:owner.FIELD} each; null when one has none, or two the same.
	 */
	static List<String> slots(ClassNode target, MethodNode renamed, AnnotationNode at) {
		boolean after = "AFTER".equals(MixinFit.asString(MixinFit.value(at, "shift")));
		MixinFit.Member want = MixinFit.parseMember(MixinFit.asString(MixinFit.value(at, "target")));
		int ordinal = MixinFit.value(at, "ordinal") instanceof Integer n ? n : -1;
		if (want == null || renamed.instructions == null) return null;
		List<MethodInsnNode> matches = new ArrayList<>();
		for (AbstractInsnNode insn : renamed.instructions) {
			if (insn instanceof MethodInsnNode call && CarrierHelpers.matches(want, new MixinFit.Member(call.owner, call.name, call.desc))) {
				matches.add(call);
			}
		}
		if (ordinal >= 0) matches = ordinal < matches.size() ? List.of(matches.get(ordinal)) : List.of();
		if (matches.isEmpty()) return null;
		Frame<SourceValue>[] frames = frames(target, renamed);
		if (frames == null) return null;
		List<String> slots = new ArrayList<>();
		for (MethodInsnNode call : matches) {
			String slot = slot(target, renamed, frames, call, after);
			if (slot == null || slots.contains(slot)) return null;
			slots.add(slot);
		}
		return slots;
	}

	/** {@code renamed}'s frames, each operand traced to the instructions that pushed it; null when unreadable. */
	private static Frame<SourceValue>[] frames(ClassNode owner, MethodNode renamed) {
		try {
			return new Analyzer<>(new SourceInterpreter()).analyze(owner.name, renamed);
		} catch (AnalyzerException unreadable) {
			Caught.expected(unreadable);
			return null;
		}
	}

	/**
	 * The slot of {@code call}, a match of the point in {@code renamed}: {@code after:owner.FIELD} or
	 * {@code before:owner.FIELD}; null when it is no component's call and none is next to it.
	 */
	static String slot(ClassNode owner, MethodNode renamed, Frame<SourceValue>[] frames, MethodInsnNode call, boolean after) {
		FieldInsnNode own = component(owner, renamed, frames, call);
		if (own != null) return (after ? AFTER : BEFORE) + ":" + own.owner + "." + own.name;
		Set<LabelNode> landings = landings(renamed);
		if (after) {
			// Past the call: nothing but loads, then the next component's call — the hook runs before that component's lines.
			for (AbstractInsnNode next = call.getNext(); next != null; next = next.getNext()) {
				if (next instanceof LabelNode label && landings.contains(label)) return null;
				if (next.getOpcode() < 0 || pureLoad(next)) continue;
				FieldInsnNode component = next instanceof MethodInsnNode later ? component(owner, renamed, frames, later) : null;
				return component == null ? null : BEFORE + ":" + component.owner + "." + component.name;
			}
			return null;
		}
		// Before the call: back over its loads to the previous component's call — the hook runs after that component's lines.
		for (AbstractInsnNode previous = call.getPrevious(); previous != null; previous = previous.getPrevious()) {
			if (previous instanceof LabelNode label && landings.contains(label)) return null;
			if (previous.getOpcode() < 0 || pureLoad(previous)) continue;
			FieldInsnNode component = previous instanceof MethodInsnNode earlier ? component(owner, renamed, frames, earlier) : null;
			return component == null ? null : AFTER + ":" + component.owner + "." + component.name;
		}
		return null;
	}

	/**
	 * The component constant of {@code call} when it draws one component's lines: a call on {@code this} that returns
	 * nothing, handed the method's one {@code Consumer} parameter and exactly one {@code DataComponentType} read from a
	 * static field; null otherwise.
	 */
	static FieldInsnNode component(ClassNode owner, MethodNode renamed, Frame<SourceValue>[] frames, MethodInsnNode call) {
		if (call.getOpcode() == Opcodes.INVOKESTATIC || !call.owner.equals(owner.name)
				|| !Type.getReturnType(call.desc).equals(Type.VOID_TYPE)) return null;
		int index = renamed.instructions.indexOf(call);
		Frame<SourceValue> frame = index < 0 || index >= frames.length ? null : frames[index];
		if (frame == null) return null;
		int consumer = consumerSlot(renamed);
		if (consumer < 0) return null;
		Type[] args = Type.getArgumentTypes(call.desc);
		int base = frame.getStackSize() - args.length;
		if (base < 1 || !(single(frame.getStack(base - 1)) instanceof VarInsnNode self) || self.getOpcode() != Opcodes.ALOAD
				|| self.var != 0) return null;
		FieldInsnNode found = null;
		boolean out = false;
		for (int i = 0; i < args.length; i++) {
			AbstractInsnNode source = single(frame.getStack(base + i));
			if (source instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETSTATIC && field.desc.equals(COMPONENT_TYPE)) {
				if (found != null) return null;
				found = field;
			} else if (source instanceof VarInsnNode load && load.getOpcode() == Opcodes.ALOAD && load.var == consumer) {
				out = true;
			}
		}
		return out ? found : null;
	}

	/** The local slot of the method's one {@code Consumer} parameter (the tooltip's lines); -1 when it has none or several. */
	private static int consumerSlot(MethodNode method) {
		int slot = (method.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1, found = -1;
		for (Type arg : Type.getArgumentTypes(method.desc)) {
			if (arg.getDescriptor().equals(CONSUMER)) {
				if (found >= 0) return -1;
				found = slot;
			}
			slot += arg.getSize();
		}
		return found;
	}

	private static AbstractInsnNode single(SourceValue value) {
		return value != null && value.insns.size() == 1 ? value.insns.iterator().next() : null;
	}

	/** A push with no effect: a local, a static field or a constant. */
	private static boolean pureLoad(AbstractInsnNode insn) {
		int op = insn.getOpcode();
		return op >= Opcodes.ILOAD && op <= Opcodes.ALOAD || op == Opcodes.GETSTATIC || insn instanceof LdcInsnNode
				|| op >= Opcodes.ACONST_NULL && op <= Opcodes.DCONST_1 || op == Opcodes.BIPUSH || op == Opcodes.SIPUSH;
	}

	/** Every label a branch, a switch or an exception handler lands on, or a protected range starts or ends at. */
	private static Set<LabelNode> landings(MethodNode method) {
		Set<LabelNode> out = new HashSet<>();
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof JumpInsnNode jump) out.add(jump.label);
			else if (insn instanceof TableSwitchInsnNode table) {
				out.add(table.dflt);
				out.addAll(table.labels);
			} else if (insn instanceof LookupSwitchInsnNode lookup) {
				out.add(lookup.dflt);
				out.addAll(lookup.labels);
			}
		}
		if (method.tryCatchBlocks != null) {
			for (TryCatchBlockNode block : method.tryCatchBlocks) {
				out.add(block.start);
				out.add(block.end);
				out.add(block.handler);
			}
		}
		return out;
	}

	private static AbstractInsnNode previousReal(AbstractInsnNode insn) {
		AbstractInsnNode at = insn.getPrevious();
		while (at != null && at.getOpcode() < 0) at = at.getPrevious();
		return at;
	}

	// ---------------------------------------------------------------------------------------------------------------
	// The rewrite

	/**
	 * The handler {@code rewrite.from()} names loses its injector and is renamed aside; a public bridge of the method's
	 * descriptor hands it the method's arguments, when it takes them, and a {@code CallbackInfo} that cannot be cancelled,
	 * named after the method as Mixin names it. False, changing nothing, when the handler is not there or already relayed.
	 */
	static boolean apply(ClassNode mixin, MixinRetarget.Rewrite rewrite) {
		MethodNode handler = null;
		for (MethodNode m : mixin.methods) {
			if ((m.name + m.desc).equals(rewrite.from()) && MixinFit.injectorOf(m) != null) handler = m;
		}
		String[] to = rewrite.to().split(" ");
		if (handler == null || to.length < 2) return false;
		String selector = to[0];
		int paren = selector.indexOf('(');
		if (paren <= 0) return false;
		String method = selector.substring(0, paren), desc = selector.substring(paren);
		String bridge = MixinHandlerShim.asideName(mixin.name, handler.name, BRIDGE_SUFFIX);
		String aside = MixinHandlerShim.asideName(mixin.name, handler.name, SUFFIX);
		for (MethodNode m : mixin.methods) {
			if (m.name.equals(bridge) && m.desc.equals(desc) || m.name.equals(aside) && m.desc.equals(handler.desc)) return false;
		}
		AnnotationNode injector = MixinFit.injectorOf(handler);
		if (handler.visibleAnnotations == null || !handler.visibleAnnotations.remove(injector)) {
			if (handler.invisibleAnnotations != null) handler.invisibleAnnotations.remove(injector);
		}
		String was = handler.name;
		handler.name = aside;
		handler.access = handler.access & ~(Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED) | Opcodes.ACC_PRIVATE;
		renameCalls(mixin, was, handler.desc, aside);

		MethodNode outer = new MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC, bridge, desc, null, null);
		InsnList code = outer.instructions;
		code.add(new VarInsnNode(Opcodes.ALOAD, 0));
		int slot = 1;
		Type[] args = Type.getArgumentTypes(desc);
		boolean handed = Type.getArgumentTypes(handler.desc).length > 1;
		for (Type arg : args) {
			if (handed) code.add(new VarInsnNode(arg.getOpcode(Opcodes.ILOAD), slot));
			slot += arg.getSize();
		}
		code.add(new TypeInsnNode(Opcodes.NEW, CALLBACK_INFO));
		code.add(new InsnNode(Opcodes.DUP));
		code.add(new LdcInsnNode(method));
		code.add(new InsnNode(Opcodes.ICONST_0));
		code.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, CALLBACK_INFO, "<init>", "(Ljava/lang/String;Z)V", false));
		code.add(MixinHandlerShim.callOwn(mixin, false, aside, handler.desc));
		code.add(new InsnNode(Opcodes.RETURN));
		outer.maxLocals = slot;
		outer.maxStack = (handed ? slot : 1) + 4;
		mixin.methods.add(outer);
		return true;
	}

	/** Points the mixin's own calls and method handles of {@code name(desc)} at {@code to}. */
	private static void renameCalls(ClassNode mixin, String name, String desc, String to) {
		for (MethodNode m : mixin.methods) {
			if (m.instructions == null) continue;
			for (AbstractInsnNode insn : m.instructions) {
				if (insn instanceof MethodInsnNode call && call.owner.equals(mixin.name) && call.name.equals(name) && call.desc.equals(desc)) {
					call.name = to;
				} else if (insn instanceof InvokeDynamicInsnNode indy) {
					for (int i = 0; i < indy.bsmArgs.length; i++) {
						if (indy.bsmArgs[i] instanceof Handle h && h.getOwner().equals(mixin.name) && h.getName().equals(name) && h.getDesc().equals(desc)) {
							indy.bsmArgs[i] = new Handle(h.getTag(), h.getOwner(), to, h.getDesc(), h.isInterface());
						}
					}
				}
			}
		}
	}

	// ---------------------------------------------------------------------------------------------------------------
	// The slots the game runs

	/**
	 * Records the slots of {@code plan}'s relays that took on {@code mixin}, the node Mixin receives: its bridge is there,
	 * and the mixin has the one target the plan was made for.
	 */
	static void register(ClassNode mixin, MixinRetarget.Plan plan) {
		List<String> targets = MixinFit.mixinTargets(mixin);
		if (targets.size() != 1) return;
		for (MixinRetarget.Rewrite rewrite : plan.rewrites()) {
			if (rewrite.element() != MixinRetarget.Element.SLOT) continue;
			String[] to = rewrite.to().split(" ");
			String handler = rewrite.from().substring(0, rewrite.from().indexOf('('));
			String bridge = MixinHandlerShim.asideName(mixin.name, handler, BRIDGE_SUFFIX);
			String desc = to[0].substring(to[0].indexOf('('));
			if (mixin.methods.stream().noneMatch(m -> m.name.equals(bridge) && m.desc.equals(desc))) continue;
			for (int i = 1; i < to.length; i++) {
				int colon = to[i].indexOf(':'), dot = to[i].lastIndexOf('.');
				if (colon < 0 || dot < colon) continue;
				Slot slot = new Slot(targets.get(0), bridge, desc, to[i].substring(colon + 1, dot), to[i].substring(dot + 1),
						AFTER.equals(to[i].substring(0, colon)), mixin.name, handler);
				if (!SLOTS.add(slot)) continue;
				if (closed) {
					ForbricLog.warn("[Forbric/Tooltips] %s was relayed to NeoForge's tooltip %s after NeoForge built its appenders — it is "
							+ "not drawn", slot.hook(), slot.place());
				} else {
					ForbricLog.debug("[Forbric/Tooltips] %s runs in NeoForge's tooltip %s", slot.hook(), slot.place());
				}
			}
		}
	}

	/** Every slot a relayed hook was recorded for, in the order they were. */
	public static List<Slot> slots() {
		synchronized (SLOTS) {
			return List.copyOf(SLOTS);
		}
	}

	/** NeoForge built its appenders: a slot recorded from now on is drawn nowhere, and says so. */
	public static void close() {
		closed = true;
	}

	/** Test seam. */
	static void reset() {
		SLOTS.clear();
		closed = false;
	}
}
