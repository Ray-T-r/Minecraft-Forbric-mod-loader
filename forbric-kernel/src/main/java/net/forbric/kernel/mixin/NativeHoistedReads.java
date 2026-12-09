/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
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

import net.forbric.kernel.util.Caught;

/**
 * The current counterpart of a native occurrence the carrier no longer makes where the native body makes it, because it
 * computes the value earlier, in a static hook of its own, and only reads the hook's result back at the native place.
 *
 * <p>NeoForge's periodic phantom spawner is the shape: once every check passes, the native body computes the group size,
 * {@code 1 + random.nextInt(difficulty.getDifficulty().getId() + 1)}; the carrier posts an event carrying that size before any
 * check ({@code EventHooks.firePlayerSpawnPhantoms}, which makes the same calls), and where the native body computed it reads
 * {@code event.getPhantomsToSpawn()}. An {@code @Inject} written for the moment the size is computed — on the
 * {@code getDifficulty} call inside the expression — finds no such call in the current method; the hook makes it, before the
 * checks, for every player, so running the injector there would run it on every attempt instead of with every spawn.
 *
 * <p>The read of the hook's result is the same step, and an injector that only wants the moment runs there. It is chosen
 * when all of this holds, read from the bytecode alone:
 * <ul>
 * <li>the injector is an {@code @Inject} not in a {@code @Group} (a missing alternative in a callback group is expected while
 * another alternative matches; moving it onto the getter would attach both and break a {@code max=1} group) that captures
 * nothing: its handler takes the target's arguments and the callback, nothing else (no captured locals, no {@code @Local}) — a
 * value modifier or a handler reading a local has nothing to read at the getter;</li>
 * <li>the native occurrence lies in a straight stretch of code no instruction of which the current body still has as the same
 * step, between two that it does ({@link CodeAlignment}); the stretch ends storing a value computed from the occurrence;</li>
 * <li>the current body has, between the counterparts of those two, exactly a read of a local through an argument-less
 * getter, stored the same way; the local holds only the result of a static call the native body never makes (the hook),
 * whose own body (as its jar has it) makes the same call, field access or constant as the native occurrence and writes the
 * field the getter reads on its returned object from a value computed from that occurrence;</li>
 * <li>every branch condition that decides whether the native occurrence runs ({@link NativeCallInlining.Conditions}, the
 * analysis that guards a call put back) also decides whether the read runs, once the carrier's own decisions — the branches
 * that test what its hook returned — are taken one fixed way: a carrier event that allows a spawn past the native checks is
 * its own decision, and the injector runs with the spawn the game then makes; a check the carrier no longer makes before the
 * read is not, and nothing is chosen.</li>
 * </ul>
 * Anything else is null: the point stays as Mixin applies it. No name of a mod, class or member is read.
 */
final class NativeHoistedReads {
	private static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";
	private static final String CALLBACK = "org/spongepowered/asm/mixin/injection/callback/CallbackInfo";
	private static final String RETURNABLE = "org/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable";
	/** More carrier decisions than this between the hook and the read are not tried one by one. */
	private static final int MAX_DECISIONS = 6;
	private static final int MAX_DEPTH = 48;

	/** The read chosen for one native occurrence: the getter call, and the hook whose result it reads. */
	record Read(AbstractInsnNode getter, MethodInsnNode hook) {
	}

	/** Why the last {@link #of} call chose nothing, for the debug line; never shown above debug. */
	static final ThreadLocal<String> DECLINED = new ThreadLocal<>();

	private NativeHoistedReads() {
	}

	/**
	 * The current read standing in for each of {@code wanted} (native occurrences, in the native body's order), or null when one
	 * of them has none. {@code classes} reads a class as its jar has it.
	 */
	static List<Read> of(AnnotationNode injector, MethodNode handler, String nativeOwner, MethodNode nativeMethod, String owner,
			MethodNode method, List<AbstractInsnNode> wanted, Map<AbstractInsnNode, AbstractInsnNode> aligned,
			Function<String, ClassNode> classes) {
		DECLINED.remove();
		if (handler != null && MixinAtWidenedCall.inGroup(handler)) return declined("the injector is one alternative of a @Group");
		if (!callbackOnly(injector, handler, method)) return declined("the injector reads more than its target's arguments");
		Body before = Body.of(nativeOwner, nativeMethod), now = Body.of(owner, method);
		if (before == null || now == null) return declined("a body cannot be analysed");
		NativeCallInlining.Conditions nativeConditions = NativeCallInlining.Conditions.of(nativeOwner, nativeMethod, Integer.MAX_VALUE);
		if (nativeConditions == null) return declined("the native conditions cannot be read");
		List<Read> out = new ArrayList<>();
		for (AbstractInsnNode occurrence : wanted) {
			Read read = read(occurrence, before, now, aligned, classes, nativeConditions);
			if (read == null) return null;
			for (Read other : out) if (other.getter() == read.getter()) return declined("two native occurrences stand on one read");
			out.add(read);
		}
		return out.isEmpty() ? null : out;
	}

	private static Read read(AbstractInsnNode occurrence, Body before, Body now, Map<AbstractInsnNode, AbstractInsnNode> aligned,
			Function<String, ClassNode> classes, NativeCallInlining.Conditions nativeConditions) {
		AbstractInsnNode step = step(occurrence);
		if (step == null || aligned.containsKey(step)) return declined("the occurrence is aligned");
		// The two aligned steps around the occurrence, and the stretch each body has between them.
		AbstractInsnNode first = neighbour(step, aligned, false), last = neighbour(step, aligned, true);
		if (first == null || last == null) return declined("no aligned step on both sides of the occurrence");
		List<AbstractInsnNode> nativeStretch = before.straight(first, last), currentStretch = now.straight(aligned.get(first), aligned.get(last));
		if (nativeStretch == null || currentStretch == null || !nativeStretch.contains(step))
			return declined("the stretch around the occurrence is not straight code in both bodies");
		// The carrier's stretch: a local read through an argument-less getter, stored as the native stretch stores its value.
		if (currentStretch.size() != 3 || !(currentStretch.get(0) instanceof VarInsnNode load) || load.getOpcode() != Opcodes.ALOAD
				|| !(currentStretch.get(1) instanceof MethodInsnNode getter) || getter.getOpcode() == Opcodes.INVOKESTATIC
				|| getter.getOpcode() == Opcodes.INVOKESPECIAL || Type.getArgumentTypes(getter.desc).length != 0
				|| Type.getReturnType(getter.desc).getSort() == Type.VOID || !(currentStretch.get(2) instanceof VarInsnNode store)
				|| !isStore(store.getOpcode()))
			return declined("the current stretch is not one read of a getter, stored");
		AbstractInsnNode nativeEnd = nativeStretch.get(nativeStretch.size() - 1);
		if (nativeEnd.getOpcode() != store.getOpcode()) return declined("the native stretch does not store its value as the read is stored");
		Frame<SourceValue> atEnd = before.frame(nativeEnd);
		if (atEnd == null || atEnd.getStackSize() == 0 || !before.derives(atEnd.getStack(atEnd.getStackSize() - 1), step))
			return declined("the value the native stretch stores is not computed from the occurrence");
		// What the getter reads: a local holding only the result of a static call the native body never makes.
		MethodInsnNode hook = now.soleStaticSource(load);
		if (hook == null) return declined("the getter's receiver is not only the result of one static call");
		for (AbstractInsnNode instruction : before.method.instructions)
			if (instruction instanceof MethodInsnNode call && call.owner.equals(hook.owner) && call.name.equals(hook.name) && call.desc.equals(hook.desc))
				return declined("the native body makes the hook's call too");
		String hookIssue = hookComputesRead(classes, hook, getter, step);
		if (hookIssue != null) return declined(hookIssue);
		if (!guarded(nativeConditions.of(step), now, getter, hook)) return declined("the read is not made under the native conditions");
		return new Read(getter, hook);
	}

	/**
	 * An {@code @Inject} that captures nothing: the handler takes the target's arguments and the callback only, and every
	 * local slot it has beyond them is one its own code stores. MixinExtras takes a handler's {@code @Local} and {@code @Share}
	 * parameters off its descriptor while Mixin finds the points, and puts them back afterwards; their slots stay in the
	 * handler's frame, where nothing in its code ever stores them.
	 */
	static boolean callbackOnly(AnnotationNode injector, MethodNode handler, MethodNode target) {
		if (injector == null || handler == null || target == null || !INJECT.equals(injector.desc)) return false;
		Object locals = MixinFit.value(injector, "locals");
		if (locals instanceof String[] value && value.length == 2 && !"NO_CAPTURE".equals(value[1])) return false;
		Type[] handed = Type.getArgumentTypes(handler.desc), arguments = Type.getArgumentTypes(target.desc);
		if (handed.length != arguments.length + 1) return false;
		for (int i = 0; i < arguments.length; i++) if (!handed[i].equals(arguments[i])) return false;
		String callback = handed[arguments.length].getSort() == Type.OBJECT ? handed[arguments.length].getInternalName() : "";
		if (!CALLBACK.equals(callback) && !RETURNABLE.equals(callback)) return false;
		return storesEveryOtherSlot(handler);
	}

	/** Whether every slot of {@code method}'s frame beyond its parameters is one some store of its code writes. */
	private static boolean storesEveryOtherSlot(MethodNode method) {
		int parameters = (Type.getArgumentsAndReturnSizes(method.desc) >> 2) - ((method.access & Opcodes.ACC_STATIC) != 0 ? 1 : 0);
		if (method.maxLocals <= parameters) return true;
		java.util.BitSet written = new java.util.BitSet();
		if (method.instructions != null) for (AbstractInsnNode at : method.instructions) {
			if (!(at instanceof VarInsnNode store) || !isStore(store.getOpcode())) continue;
			written.set(store.var);
			if (store.getOpcode() == Opcodes.LSTORE || store.getOpcode() == Opcodes.DSTORE) written.set(store.var + 1);
		}
		for (int slot = parameters; slot < method.maxLocals; slot++) if (!written.get(slot)) return false;
		return true;
	}

	/**
	 * Null when the hook's own body (as its jar has it) makes what the native occurrence makes (the same call, access or
	 * constant) and writes the field {@code getter} reads on the object the hook returns from a value computed from that
	 * occurrence; otherwise why not.
	 */
	private static String hookComputesRead(Function<String, ClassNode> classes, MethodInsnNode hook, MethodInsnNode getter,
			AbstractInsnNode occurrence) {
		ClassNode hookOwner = classes.apply(hook.owner);
		MethodNode hookBody = hookOwner == null ? null : NativeCallInlining.method(hookOwner, hook.name + hook.desc);
		if (hookBody == null || hookBody.instructions == null) return "the hook does not make the occurrence";
		String wanted = CodeAlignment.token(occurrence);
		List<AbstractInsnNode> matches = new ArrayList<>();
		for (AbstractInsnNode instruction : hookBody.instructions) {
			if (instruction.getOpcode() >= 0 && CodeAlignment.token(instruction).equals(wanted)) matches.add(instruction);
		}
		if (matches.isEmpty()) return "the hook does not make the occurrence";
		FieldInsnNode field = getterField(classes, getter);
		if (field == null) return "the getter does not read a field of its receiver";
		Body body = Body.of(hook.owner, hookBody);
		if (body == null) return "the hook's body cannot be analysed";
		Set<AbstractInsnNode> returned = body.returnedAllocations();
		if (returned.isEmpty()) return "the hook does not return an object it allocates";
		for (AbstractInsnNode instruction : hookBody.instructions) {
			if (instruction instanceof FieldInsnNode put && put.getOpcode() == Opcodes.PUTFIELD && sameField(put, field)) {
				Frame<SourceValue> frame = body.frame(put);
				if (frame == null || frame.getStackSize() < 2) continue;
				if (!derivesAny(body, frame.getStack(frame.getStackSize() - 2), returned)) continue;
				if (derivesAny(body, frame.getStack(frame.getStackSize() - 1), matches)) return null;
			} else if (instruction instanceof MethodInsnNode call && call.getOpcode() != Opcodes.INVOKESTATIC) {
				Type[] args = Type.getArgumentTypes(call.desc);
				Frame<SourceValue> frame = body.frame(call);
				if (frame == null || frame.getStackSize() <= args.length) continue;
				if (!derivesAny(body, frame.getStack(frame.getStackSize() - 1 - args.length), returned)) continue;
				for (int param : parameterIndicesWritingField(classes, call.owner, call.name, call.desc, field, 0)) {
					if (derivesAny(body, frame.getStack(frame.getStackSize() - args.length + param), matches)) return null;
				}
			}
		}
		return "the hook does not compute the getter's field from the occurrence";
	}

	private record OwnerMethod(String owner, MethodNode method) {
	}

	private static OwnerMethod declaredInHierarchy(Function<String, ClassNode> classes, String owner, String name, String desc) {
		Set<String> seen = new HashSet<>();
		for (String current = owner; current != null && seen.add(current) && seen.size() <= 16; ) {
			ClassNode node = classes.apply(current);
			if (node == null) return null;
			MethodNode method = NativeCallInlining.method(node, name + desc);
			if (method != null) return new OwnerMethod(current, method);
			current = node.superName;
		}
		return null;
	}

	/** The single instance field of {@code this} that {@code getter} returns on every return path, or null. */
	private static FieldInsnNode getterField(Function<String, ClassNode> classes, MethodInsnNode getter) {
		OwnerMethod found = declaredInHierarchy(classes, getter.owner, getter.name, getter.desc);
		if (found == null || found.method().instructions == null) return null;
		Body body = Body.of(found.owner(), found.method());
		if (body == null) return null;
		FieldInsnNode field = null;
		for (AbstractInsnNode instruction : found.method().instructions) {
			int opcode = instruction.getOpcode();
			if (opcode < Opcodes.IRETURN || opcode > Opcodes.ARETURN) continue;
			Frame<SourceValue> frame = body.frame(instruction);
			if (frame == null || frame.getStackSize() == 0) return null;
			SourceValue returned = frame.getStack(frame.getStackSize() - 1);
			if (returned.insns.size() != 1 || !(returned.insns.iterator().next() instanceof FieldInsnNode get)
					|| get.getOpcode() != Opcodes.GETFIELD) return null;
			Frame<SourceValue> atGet = body.frame(get);
			if (atGet == null || atGet.getStackSize() == 0 || !body.isThis(atGet.getStack(atGet.getStackSize() - 1))) return null;
			if (field != null && !sameField(field, get)) return null;
			field = get;
		}
		return field;
	}

	/** Which 0-based argument indices of instance method/constructor {@code owner.name+desc} flow into a write of {@code field} on {@code this}. */
	private static Set<Integer> parameterIndicesWritingField(Function<String, ClassNode> classes, String owner, String name, String desc,
			FieldInsnNode field, int depth) {
		if (depth > 3) return Set.of();
		OwnerMethod found = declaredInHierarchy(classes, owner, name, desc);
		if (found == null || found.method().instructions == null || (found.method().access & Opcodes.ACC_STATIC) != 0) return Set.of();
		Body body = Body.of(found.owner(), found.method());
		if (body == null) return Set.of();
		Type[] args = Type.getArgumentTypes(desc);
		int[] slots = new int[args.length];
		int slot = 1;
		for (int p = 0; p < args.length; p++) {
			slots[p] = slot;
			slot += args[p].getSize();
		}
		Set<Integer> out = new LinkedHashSet<>();
		for (AbstractInsnNode instruction : found.method().instructions) {
			if (instruction instanceof FieldInsnNode put && put.getOpcode() == Opcodes.PUTFIELD && sameField(put, field)) {
				Frame<SourceValue> frame = body.frame(put);
				if (frame == null || frame.getStackSize() < 2 || !body.isThis(frame.getStack(frame.getStackSize() - 2))) continue;
				SourceValue value = frame.getStack(frame.getStackSize() - 1);
				for (int p = 0; p < args.length; p++) if (body.derivesParameter(value, slots[p])) out.add(p);
			} else if (instruction instanceof MethodInsnNode call && call.getOpcode() != Opcodes.INVOKESTATIC) {
				Type[] innerArgs = Type.getArgumentTypes(call.desc);
				Frame<SourceValue> frame = body.frame(call);
				if (frame == null || frame.getStackSize() <= innerArgs.length
						|| !body.isThis(frame.getStack(frame.getStackSize() - 1 - innerArgs.length))) continue;
				for (int inner : parameterIndicesWritingField(classes, call.owner, call.name, call.desc, field, depth + 1)) {
					SourceValue value = frame.getStack(frame.getStackSize() - innerArgs.length + inner);
					for (int p = 0; p < args.length; p++) if (body.derivesParameter(value, slots[p])) out.add(p);
				}
			}
		}
		return out;
	}

	private static boolean sameField(FieldInsnNode a, FieldInsnNode b) {
		return a.name.equals(b.name) && a.desc.equals(b.desc);
	}

	private static boolean derivesAny(Body body, SourceValue value, Collection<AbstractInsnNode> sources) {
		for (AbstractInsnNode source : sources) if (body.derives(value, source)) return true;
		return false;
	}

	/**
	 * Whether every native condition also decides the read, with the carrier's own decisions — branches the read can follow
	 * whose tested values come from the hook's result — each taken one fixed way, for some choice of ways under which the read
	 * is reached at all. Branches testing the same local the same way are one decision. Each choice is read by
	 * {@link NativeCallInlining.Conditions} over a copy of the body in which those branches go the chosen way unconditionally.
	 */
	private static boolean guarded(Set<String> wanted, Body now, AbstractInsnNode read, MethodInsnNode hook) {
		Map<String, List<JumpInsnNode>> decisions = new LinkedHashMap<>();
		for (AbstractInsnNode instruction : now.method.instructions) {
			if (!(instruction instanceof JumpInsnNode branch) || branch.getOpcode() == Opcodes.GOTO || branch.getOpcode() == Opcodes.JSR) continue;
			if (!now.reachedForward(branch).contains(read)) continue;
			Frame<SourceValue> frame = now.frame(branch);
			if (frame == null) continue;
			int operands = twoOperands(branch.getOpcode()) ? 2 : 1;
			boolean decided = false;
			for (int k = 0; k < operands && k < frame.getStackSize(); k++) decided |= now.derives(frame.getStack(frame.getStackSize() - 1 - k), hook);
			if (decided) decisions.computeIfAbsent(now.decisionKey(branch, frame), key -> new ArrayList<>()).add(branch);
		}
		if (decisions.size() > MAX_DECISIONS) return false;
		List<List<JumpInsnNode>> groups = new ArrayList<>(decisions.values());
		int index = now.method.instructions.indexOf(read);
		for (int choice = 0; choice < 1 << groups.size(); choice++) {
			MethodNode copy = NativeOccurrencePoint.copy(now.method);
			AbstractInsnNode readCopy = copy.instructions.get(index);
			Map<JumpInsnNode, Boolean> taken = new IdentityHashMap<>();
			for (int g = 0; g < groups.size(); g++) {
				boolean value = (choice & 1 << g) != 0;
				for (JumpInsnNode branch : groups.get(g)) {
					boolean positive = branch.getOpcode() == Opcodes.IFNE || branch.getOpcode() == Opcodes.IFNONNULL || groups.get(g).size() == 1;
					taken.put((JumpInsnNode) copy.instructions.get(now.method.instructions.indexOf(branch)), positive == value);
				}
			}
			for (Map.Entry<JumpInsnNode, Boolean> branch : taken.entrySet()) {
				JumpInsnNode jump = branch.getKey();
				copy.instructions.insertBefore(jump, new InsnNode(twoOperands(jump.getOpcode()) ? Opcodes.POP2 : Opcodes.POP));
				if (branch.getValue()) copy.instructions.set(jump, new JumpInsnNode(Opcodes.GOTO, jump.label));
				else copy.instructions.remove(jump);
			}
			if (!reachable(copy, readCopy)) continue;
			NativeCallInlining.Conditions conditions = NativeCallInlining.Conditions.of(now.owner, copy, Integer.MAX_VALUE);
			if (conditions != null && conditions.of(readCopy).containsAll(wanted)) return true;
		}
		return false;
	}

	private static boolean twoOperands(int opcode) {
		return opcode >= Opcodes.IF_ICMPEQ && opcode <= Opcodes.IF_ACMPNE;
	}

	private static boolean isStore(int opcode) {
		return opcode >= Opcodes.ISTORE && opcode <= Opcodes.ASTORE;
	}

	/** Whether any path from the entry of {@code method} reaches {@code target}, exception edges included. */
	private static boolean reachable(MethodNode method, AbstractInsnNode target) {
		Map<AbstractInsnNode, List<AbstractInsnNode>> successors = successors(method);
		Set<AbstractInsnNode> seen = Collections.newSetFromMap(new IdentityHashMap<>());
		Deque<AbstractInsnNode> pending = new ArrayDeque<>();
		if (method.instructions.getFirst() != null) pending.push(method.instructions.getFirst());
		while (!pending.isEmpty()) {
			AbstractInsnNode at = pending.pop();
			if (at == target) return true;
			if (seen.add(at)) pending.addAll(successors.getOrDefault(at, List.of()));
		}
		return false;
	}

	/** Every node's successors (labels and other pseudo-instructions included), exception edges included. */
	private static Map<AbstractInsnNode, List<AbstractInsnNode>> successors(MethodNode method) {
		Map<AbstractInsnNode, List<AbstractInsnNode>> out = new IdentityHashMap<>();
		for (AbstractInsnNode at = method.instructions.getFirst(); at != null; at = at.getNext()) {
			List<AbstractInsnNode> next = new ArrayList<>(2);
			int opcode = at.getOpcode();
			if (at instanceof JumpInsnNode jump) {
				next.add(jump.label);
				if (opcode != Opcodes.GOTO && opcode != Opcodes.JSR && at.getNext() != null) next.add(at.getNext());
			} else if (at instanceof TableSwitchInsnNode table) {
				next.add(table.dflt);
				next.addAll(table.labels);
			} else if (at instanceof LookupSwitchInsnNode lookup) {
				next.add(lookup.dflt);
				next.addAll(lookup.labels);
			} else if (!ends(opcode) && at.getNext() != null) {
				next.add(at.getNext());
			}
			out.put(at, next);
		}
		if (method.tryCatchBlocks != null) for (TryCatchBlockNode block : method.tryCatchBlocks) {
			for (AbstractInsnNode at = block.start; at != null && at != block.end; at = at.getNext()) out.get(at).add(block.handler);
		}
		return out;
	}

	private static boolean ends(int opcode) {
		return opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN || opcode == Opcodes.ATHROW || opcode == Opcodes.RET;
	}

	/** The nearest real instruction before ({@code after} false) or after the occurrence that the alignment pairs. */
	private static AbstractInsnNode neighbour(AbstractInsnNode step, Map<AbstractInsnNode, AbstractInsnNode> aligned, boolean after) {
		for (AbstractInsnNode at = after ? step.getNext() : step.getPrevious(); at != null; at = after ? at.getNext() : at.getPrevious()) {
			if (at.getOpcode() >= 0 && aligned.containsKey(at)) return at;
		}
		return null;
	}

	private static AbstractInsnNode step(AbstractInsnNode node) {
		AbstractInsnNode step = node;
		while (step != null && step.getOpcode() < 0) step = step.getPrevious();
		return step;
	}

	private static <T> T declined(String why) {
		DECLINED.set(why);
		return null;
	}

	/** One body, analysed once: where each value comes from, and which code follows which without going back. */
	private static final class Body {
		final String owner;
		final MethodNode method;
		private final Frame<SourceValue>[] frames;
		private final Map<AbstractInsnNode, Integer> index = new IdentityHashMap<>();
		private final Map<AbstractInsnNode, List<AbstractInsnNode>> forward = new IdentityHashMap<>();
		private final Set<LabelNode> entered = Collections.newSetFromMap(new IdentityHashMap<>());
		private final Map<AbstractInsnNode, Set<AbstractInsnNode>> reached = new IdentityHashMap<>();

		private Body(String owner, MethodNode method, Frame<SourceValue>[] frames) {
			this.owner = owner;
			this.method = method;
			this.frames = frames;
			int i = 0;
			for (AbstractInsnNode at : method.instructions) index.put(at, i++);
			// Forward edges only: a branch back to a loop's head reaches the same code again in the next iteration, which is
			// another execution of it, not this one.
			for (Map.Entry<AbstractInsnNode, List<AbstractInsnNode>> edges : successors(method).entrySet()) {
				int from = index.get(edges.getKey());
				List<AbstractInsnNode> ahead = new ArrayList<>(edges.getValue().size());
				for (AbstractInsnNode to : edges.getValue()) if (index.get(to) > from) ahead.add(to);
				forward.put(edges.getKey(), ahead);
			}
			for (AbstractInsnNode at : method.instructions) {
				if (at instanceof JumpInsnNode jump) entered.add(jump.label);
				else if (at instanceof TableSwitchInsnNode table) { entered.add(table.dflt); entered.addAll(table.labels); }
				else if (at instanceof LookupSwitchInsnNode lookup) { entered.add(lookup.dflt); entered.addAll(lookup.labels); }
			}
			if (method.tryCatchBlocks != null) for (TryCatchBlockNode block : method.tryCatchBlocks) {
				entered.add(block.start);
				entered.add(block.end);
				entered.add(block.handler);
			}
		}

		static Body of(String owner, MethodNode method) {
			try {
				return new Body(owner, method, new Analyzer<>(new SourceInterpreter()).analyze(owner, method));
			} catch (AnalyzerException | RuntimeException unreadable) {
				Caught.expected(unreadable);
				return null;
			}
		}

		Frame<SourceValue> frame(AbstractInsnNode at) {
			Integer i = index.get(at);
			return i == null ? null : frames[i];
		}

		/**
		 * The real instructions strictly between {@code from} and {@code to}, when control can only fall into them from
		 * {@code from} and through them to {@code to}: {@code from} falls through, nothing between them branches, ends or is
		 * a label anything jumps to. Null otherwise.
		 */
		List<AbstractInsnNode> straight(AbstractInsnNode from, AbstractInsnNode to) {
			Integer a = from == null ? null : index.get(from), b = to == null ? null : index.get(to);
			if (a == null || b == null || a >= b || branches(from)) return null;
			List<AbstractInsnNode> out = new ArrayList<>();
			for (AbstractInsnNode at = from.getNext(); at != to; at = at.getNext()) {
				if (at instanceof LabelNode label && entered.contains(label)) return null;
				if (at.getOpcode() < 0) continue;
				if (branches(at)) return null;
				out.add(at);
			}
			return out;
		}

		private static boolean branches(AbstractInsnNode at) {
			return at instanceof JumpInsnNode || at instanceof TableSwitchInsnNode || at instanceof LookupSwitchInsnNode || ends(at.getOpcode());
		}

		/** Every node some path from {@code from} reaches without going back, {@code from} included. */
		Set<AbstractInsnNode> reachedForward(AbstractInsnNode from) {
			Set<AbstractInsnNode> known = reached.get(from);
			if (known != null) return known;
			Set<AbstractInsnNode> seen = Collections.newSetFromMap(new IdentityHashMap<>());
			Deque<AbstractInsnNode> pending = new ArrayDeque<>();
			pending.push(from);
			while (!pending.isEmpty()) {
				AbstractInsnNode at = pending.pop();
				if (seen.add(at)) pending.addAll(forward.getOrDefault(at, List.of()));
			}
			reached.put(from, seen);
			return seen;
		}

		/** The static call whose result is the only value the local {@code load} reads ever holds; null otherwise. */
		MethodInsnNode soleStaticSource(VarInsnNode load) {
			Frame<SourceValue> frame = frame(load);
			if (frame == null || load.var >= frame.getLocals()) return null;
			SourceValue local = frame.getLocal(load.var);
			if (local.insns.size() != 1 || !(local.insns.iterator().next() instanceof VarInsnNode store) || store.getOpcode() != Opcodes.ASTORE) return null;
			Frame<SourceValue> at = frame(store);
			if (at == null || at.getStackSize() == 0) return null;
			SourceValue stored = at.getStack(at.getStackSize() - 1);
			return stored.insns.size() == 1 && stored.insns.iterator().next() instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
					? call : null;
		}

		/**
		 * The decision a branch makes: branches that test, against zero or null, a load of the same local holding the same
		 * stores share one; any other branch is its own.
		 */
		String decisionKey(JumpInsnNode branch, Frame<SourceValue> frame) {
			int opcode = branch.getOpcode();
			boolean againstZero = opcode == Opcodes.IFEQ || opcode == Opcodes.IFNE || opcode == Opcodes.IFNULL || opcode == Opcodes.IFNONNULL;
			SourceValue tested = frame.getStackSize() == 0 ? null : frame.getStack(frame.getStackSize() - 1);
			if (againstZero && tested != null && tested.insns.size() == 1 && tested.insns.iterator().next() instanceof VarInsnNode load
					&& load.getOpcode() >= Opcodes.ILOAD && load.getOpcode() <= Opcodes.ALOAD) {
				Frame<SourceValue> at = frame(load);
				if (at != null && load.var < at.getLocals() && !at.getLocal(load.var).insns.isEmpty()) {
					Set<Integer> stores = new TreeSet<>();
					for (AbstractInsnNode store : at.getLocal(load.var).insns) stores.add(index.get(store));
					return (opcode == Opcodes.IFNULL || opcode == Opcodes.IFNONNULL ? "null " : "zero ") + load.var + " " + stores;
				}
			}
			return "branch " + index.get(branch);
		}

		/** Whether {@code value} is solely a load of slot 0 ({@code this}) with no store to slot 0 reaching it. */
		boolean isThis(SourceValue value) {
			if (value == null || value.insns.size() != 1) return false;
			AbstractInsnNode producer = value.insns.iterator().next();
			if (!(producer instanceof VarInsnNode load) || load.getOpcode() != Opcodes.ALOAD || load.var != 0) return false;
			Frame<SourceValue> frame = frame(load);
			return frame != null && frame.getLocals() > 0 && frame.getLocal(0).insns.isEmpty();
		}

		/** Every {@code NEW} allocation that produces a value returned by this method, following locals, copies and casts. */
		Set<AbstractInsnNode> returnedAllocations() {
			Set<AbstractInsnNode> out = Collections.newSetFromMap(new IdentityHashMap<>());
			Set<AbstractInsnNode> seen = Collections.newSetFromMap(new IdentityHashMap<>());
			Deque<SourceValue> pending = new ArrayDeque<>();
			for (AbstractInsnNode instruction : method.instructions) {
				if (instruction.getOpcode() != Opcodes.ARETURN) continue;
				Frame<SourceValue> frame = frame(instruction);
				if (frame != null && frame.getStackSize() > 0) pending.push(frame.getStack(frame.getStackSize() - 1));
			}
			while (!pending.isEmpty()) {
				SourceValue value = pending.pop();
				if (value == null) continue;
				for (AbstractInsnNode producer : value.insns) {
					if (!seen.add(producer)) continue;
					int opcode = producer.getOpcode();
					if (producer instanceof TypeInsnNode created && opcode == Opcodes.NEW) {
						out.add(created);
						continue;
					}
					Frame<SourceValue> frame = frame(producer);
					if (frame == null) continue;
					if (producer instanceof VarInsnNode load && opcode == Opcodes.ALOAD && load.var < frame.getLocals()) {
						for (AbstractInsnNode store : frame.getLocal(load.var).insns) {
							Frame<SourceValue> at = frame(store);
							if (store instanceof VarInsnNode && store.getOpcode() == Opcodes.ASTORE && at != null && at.getStackSize() > 0) {
								pending.push(at.getStack(at.getStackSize() - 1));
							}
						}
					} else if ((opcode >= Opcodes.DUP && opcode <= Opcodes.SWAP || opcode == Opcodes.CHECKCAST) && frame.getStackSize() > 0) {
						pending.push(frame.getStack(frame.getStackSize() - 1));
					}
				}
			}
			return out;
		}

		/**
		 * Whether {@code value} is computed from what {@code source} produces: through the operands of each instruction that
		 * produced it, the stores of each local it was loaded from, and — where several producers meet — the branches that
		 * choose between them.
		 */
		boolean derives(SourceValue value, AbstractInsnNode source) {
			return derives(value, source, -1, Collections.newSetFromMap(new IdentityHashMap<>()), 0);
		}

		/** Whether {@code value} is computed from the initial value of parameter slot {@code paramSlot}. */
		boolean derivesParameter(SourceValue value, int paramSlot) {
			return derives(value, null, paramSlot, Collections.newSetFromMap(new IdentityHashMap<>()), 0);
		}

		private boolean derives(SourceValue value, AbstractInsnNode source, int paramSlot, Set<AbstractInsnNode> seen, int depth) {
			if (value == null || depth > MAX_DEPTH) return false;
			if (value.insns.size() > 1 && chosen(value.insns, source, paramSlot, seen, depth)) return true;
			for (AbstractInsnNode producer : value.insns) {
				if (source != null && producer == source) return true;
				if (!seen.add(producer)) continue;
				Frame<SourceValue> frame = frame(producer);
				if (frame == null) continue;
				if (producer instanceof VarInsnNode load && load.getOpcode() >= Opcodes.ILOAD && load.getOpcode() <= Opcodes.ALOAD) {
					if (load.var >= frame.getLocals()) continue;
					SourceValue local = frame.getLocal(load.var);
					if (paramSlot >= 0 && load.var == paramSlot && local.insns.isEmpty()) return true;
					if (local.insns.size() > 1 && chosen(local.insns, source, paramSlot, seen, depth)) return true;
					for (AbstractInsnNode store : local.insns) {
						Frame<SourceValue> at = frame(store);
						if (at == null) continue;
						if (store instanceof VarInsnNode && at.getStackSize() > 0
								&& derives(at.getStack(at.getStackSize() - 1), source, paramSlot, seen, depth + 1)) return true;
						if (store instanceof IincInsnNode increment && increment.var < at.getLocals()
								&& derives(at.getLocal(increment.var), source, paramSlot, seen, depth + 1)) return true;
					}
					continue;
				}
				int consumed = consumed(producer);
				for (int k = 0; k < consumed && k < frame.getStackSize(); k++)
					if (derives(frame.getStack(frame.getStackSize() - 1 - k), source, paramSlot, seen, depth + 1)) return true;
			}
			return false;
		}

		/** Whether a branch that sends control to some of {@code producers} and not the others tests a value from {@code source}. */
		private boolean chosen(Set<AbstractInsnNode> producers, AbstractInsnNode source, int paramSlot, Set<AbstractInsnNode> seen, int depth) {
			for (AbstractInsnNode at : method.instructions) {
				if (!(at instanceof JumpInsnNode branch) || branch.getOpcode() == Opcodes.GOTO || branch.getOpcode() == Opcodes.JSR || seen.contains(branch)) continue;
				// A branch back to a loop's head chooses nothing for this execution: it starts the next one.
				Set<AbstractInsnNode> taken = index.get(branch.label) > index.get(branch) ? reachedForward(branch.label) : Set.of();
				Set<AbstractInsnNode> fallen = branch.getNext() == null ? Set.of() : reachedForward(branch.getNext());
				Set<AbstractInsnNode> one = Collections.newSetFromMap(new IdentityHashMap<>()), other = Collections.newSetFromMap(new IdentityHashMap<>());
				for (AbstractInsnNode producer : producers) {
					if (taken.contains(producer)) one.add(producer);
					if (fallen.contains(producer)) other.add(producer);
				}
				if (one.isEmpty() || other.isEmpty() || one.equals(other)) continue;
				seen.add(branch);
				Frame<SourceValue> frame = frame(branch);
				if (frame == null) continue;
				int operands = twoOperands(branch.getOpcode()) ? 2 : 1;
				for (int k = 0; k < operands && k < frame.getStackSize(); k++)
					if (derives(frame.getStack(frame.getStackSize() - 1 - k), source, paramSlot, seen, depth + 1)) return true;
			}
			return false;
		}

		/** How many operand-stack values {@code at} reads to produce its value. */
		private static int consumed(AbstractInsnNode at) {
			int opcode = at.getOpcode();
			if (at instanceof MethodInsnNode call) return Type.getArgumentTypes(call.desc).length + (opcode == Opcodes.INVOKESTATIC ? 0 : 1);
			if (at instanceof org.objectweb.asm.tree.InvokeDynamicInsnNode indy) return Type.getArgumentTypes(indy.desc).length;
			if (at instanceof org.objectweb.asm.tree.FieldInsnNode) return opcode == Opcodes.GETFIELD ? 1 : 0;
			if (at instanceof org.objectweb.asm.tree.MultiANewArrayInsnNode array) return array.dims;
			if (opcode >= Opcodes.IALOAD && opcode <= Opcodes.SALOAD) return 2;
			if (opcode >= Opcodes.IADD && opcode <= Opcodes.LXOR && !(opcode >= Opcodes.INEG && opcode <= Opcodes.DNEG)) return 2;
			if (opcode >= Opcodes.INEG && opcode <= Opcodes.DNEG || opcode >= Opcodes.I2L && opcode <= Opcodes.I2S) return 1;
			if (opcode >= Opcodes.LCMP && opcode <= Opcodes.DCMPG) return 2;
			if (opcode == Opcodes.CHECKCAST || opcode == Opcodes.INSTANCEOF || opcode == Opcodes.ARRAYLENGTH || opcode == Opcodes.NEWARRAY
					|| opcode == Opcodes.ANEWARRAY) return 1;
			// A copy of a stack value (DUP and its kin) is the value it copies.
			if (opcode >= Opcodes.DUP && opcode <= Opcodes.SWAP) return 1;
			return 0;
		}
	}
}
