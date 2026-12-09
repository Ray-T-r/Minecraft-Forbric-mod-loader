/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;

import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import net.forbric.kernel.util.ForbricLog;

/**
 * The lambdas a native method creates, followed to the method a carrier replaced it with.
 *
 * <p>When a carrier replaces a vanilla method by one of its own (NeoForge's {@code StructureTemplate.addEntitiesToWorld} in
 * place of vanilla's {@code placeEntities}), the lambdas the vanilla method created went with it: javac names a lambda after
 * the method that creates it, so the base declares {@code lambda$addEntitiesToWorld$0} and no
 * {@code lambda$placeEntities$0} at all. A mod's injector selecting vanilla's lambda bound nothing, and its whole mixin was
 * left out as unfit. Moving the method's own injectors (what the caller of this class does) leaves these behind.
 *
 * <p>Given a replacement already proved by its caller — the one current call of the live method stands where the native
 * caller made its one call of the native method — this pairs each lambda the native method creates with the one the live
 * method creates at the same place, and moves the injectors written for the native lambda onto the live one. Nothing is
 * guessed:
 * <ul>
 * <li>The two methods create the same number of lambdas and method references, in the same order, each pair of one
 * interface, one functional method and one instantiated type ({@link #pairs}). Only a pair whose two implementations are
 * synthetic methods of their own classes is followed, and only when the base declares no method of the native lambda's
 * name and the live lambda is created there alone.
 * <li>The live lambda's body is the native one's with each native parameter read as a live parameter, or as a
 * no-argument getter of one, instruction by instruction, locals renamed one to one, every jump and handler landing where
 * the native one lands ({@link #equivalence}). That derivation is what each native argument is in the live lambda.
 * <li>A getter is accepted only where the native method was handed exactly that getter of what the live method is handed
 * in that place: the native method captured its own parameter, the native caller passed {@code settings.getRotation()}
 * there, and the live method captured the parameter the live caller passes {@code settings} in.
 * </ul>
 * A handler alone at its point ({@link MixinCallbackProofs#alone}) whose every {@code @At} the live lambda has as often as
 * the native one then moves. One that takes none of the native lambda's arguments, or only ones the live lambda holds in a
 * parameter, moves its selector and has its {@code @Local}s pinned as the method's other injectors do
 * ({@link MixinCallbackProofs#land}). One that takes an argument the live lambda reads through a getter is set aside under a
 * new name, and a shim of its name and injector, taking the live lambda's arguments, computes the native ones as the live
 * lambda does and hands them over; a {@code @Local} of a value other than an argument is not read for it, and leaves it as
 * compiled.
 */
final class ReplacedMethodLambdas {
	private static final String METAFACTORY = "java/lang/invoke/LambdaMetafactory";
	private static final String SUGAR = "Lcom/llamalad7/mixinextras/sugar/";
	/** Non-{@code @Inject} injectors that accept the target method's own arguments appended after their operands. */
	private static final Set<String> SHIM_APPEND = Set.of("WrapOperation", "Redirect", "ModifyExpressionValue", "WrapWithCondition");
	/** The suffix a handler's own body is set aside under when a shim hands it the native lambda's arguments. */
	static final String SUFFIX = "$forbriclambda";

	private ReplacedMethodLambdas() {
	}

	/**
	 * A replacement the caller proved: {@code nativeCaller} called {@code nativeBody} once, at {@code nativeCall}, where
	 * {@code liveCaller} — of the same descriptor — calls {@code liveBody}, at {@code liveCall}.
	 */
	record Replacement(ClassNode nativeClass, MethodNode nativeCaller, MethodInsnNode nativeCall, MethodNode nativeBody,
			ClassNode liveClass, MethodNode liveCaller, MethodInsnNode liveCall, MethodNode liveBody) {
	}

	/** A native lambda argument as the live lambda reads it: its parameter {@code parameter}, or that parameter's {@code getter}. */
	record Derivation(int parameter, MethodInsnNode getter) {
		boolean same(Derivation other) {
			return other != null && parameter == other.parameter && (getter == null ? other.getter == null
					: other.getter != null && getter.owner.equals(other.getter.owner) && getter.name.equals(other.getter.name) && getter.desc.equals(other.getter.desc));
		}

		@Override
		public String toString() {
			return "argument " + parameter + (getter == null ? "" : "." + getter.name + "()");
		}
	}

	/** A native lambda, the live lambda created in its place, and each native argument's derivation (null: never read). */
	record Pair(MethodNode nativeLambda, MethodNode liveLambda, Derivation[] derivations) {
		/** Live parameter position to the native argument it is, where one is read as that parameter itself; else -1. */
		IntUnaryOperator nativeParameter() {
			int[] carried = new int[Type.getArgumentTypes(liveLambda.desc).length];
			Arrays.fill(carried, -1);
			for (int p = 0; p < derivations.length; p++)
				if (derivations[p] != null && derivations[p].getter() == null) carried[derivations[p].parameter()] = p;
			return j -> j >= 0 && j < carried.length ? carried[j] : -1;
		}
	}

	/**
	 * Plans the move of every handler of {@code mixin} that {@code movable} accepts and whose selectors bind, in the class
	 * the mod was compiled against, a lambda {@code replacement}'s native method creates; adds one action per move to
	 * {@code moves}, which change nothing until run. Returns how many it planned. {@code report}: a line per move.
	 */
	static int plan(ClassNode mixin, Replacement replacement, Predicate<MethodNode> movable, boolean report, List<Runnable> moves) {
		if (mixin == null || mixin.methods == null || replacement == null || replacement.nativeClass() == null || replacement.nativeBody() == null
				|| replacement.liveBody() == null || replacement.nativeCall() == null || replacement.liveCall() == null) return 0;
		String owner = replacement.liveClass().name;
		Map<String, List<MethodNode>> bound = new LinkedHashMap<>();
		for (MethodNode method : mixin.methods) {
			if (MixinFit.injectorOf(method) == null || !movable.test(method)) continue;
			String member = MixinTargetSelectors.nativeMember(method, replacement.nativeClass(), owner);
			if (member != null && member.startsWith("lambda$")) bound.computeIfAbsent(member, m -> new ArrayList<>()).add(method);
		}
		if (bound.isEmpty()) return 0;
		int planned = 0;
		for (Pair pair : pairs(replacement)) {
			String key = pair.nativeLambda().name + pair.nativeLambda().desc;
			if (!bound.containsKey(key)) continue;
			for (MethodNode handler : MixinCallbackProofs.alone(mixin, m -> pair.nativeLambda(),
					m -> bound.get(key).contains(m))) {
				Runnable move = move(mixin, replacement, pair, handler, report);
				if (move == null) continue;
				moves.add(move);
				planned++;
			}
		}
		return planned;
	}

	// ---- pairing ---------------------------------------------------------------------------------------------------

	/**
	 * The lambdas the replacement's native method creates, each with the live lambda created in its place and how the
	 * live one reads each native argument; empty where the two methods do not create the same functional objects in the
	 * same order.
	 */
	static List<Pair> pairs(Replacement r) {
		List<InvokeDynamicInsnNode> was = functional(r.nativeBody()), now = functional(r.liveBody());
		if (was.size() != now.size()) return List.of();
		List<Pair> out = new ArrayList<>();
		for (int i = 0; i < was.size(); i++) {
			InvokeDynamicInsnNode a = was.get(i), b = now.get(i);
			if (!sameObject(a, b)) return List.of();
			MethodNode nativeLambda = synthetic(r.nativeClass(), (Handle) a.bsmArgs[1]);
			MethodNode liveLambda = synthetic(r.liveClass(), (Handle) b.bsmArgs[1]);
			// A method reference on either side is paired by its place and followed no further.
			if (nativeLambda == null || liveLambda == null || ((Handle) a.bsmArgs[1]).getTag() != ((Handle) b.bsmArgs[1]).getTag()) continue;
			String name = nativeLambda.name;
			if (r.liveClass().methods.stream().anyMatch(m -> m.name.equals(name)) || created(r.liveClass(), liveLambda) != 1) continue;
			Derivation[] derived = equivalence(nativeLambda, liveLambda);
			if (derived == null || !fitsTheirObjects(derived, a, b, nativeLambda, liveLambda) || !handedByTheCalls(r, derived, a, b)) continue;
			out.add(new Pair(nativeLambda, liveLambda, derived));
		}
		return out;
	}

	/** The {@code invokedynamic}s of {@code method} that make a functional object (a lambda or a method reference), in order. */
	private static List<InvokeDynamicInsnNode> functional(MethodNode method) {
		List<InvokeDynamicInsnNode> out = new ArrayList<>();
		if (method.instructions == null) return out;
		for (AbstractInsnNode instruction : method.instructions)
			if (instruction instanceof InvokeDynamicInsnNode indy && METAFACTORY.equals(indy.bsm.getOwner()) && indy.bsmArgs.length >= 3
					&& indy.bsmArgs[1] instanceof Handle) out.add(indy);
		return out;
	}

	/** One interface, functional method, erased and instantiated type, and the same extra metafactory arguments. */
	private static boolean sameObject(InvokeDynamicInsnNode a, InvokeDynamicInsnNode b) {
		if (!a.name.equals(b.name) || !a.bsm.equals(b.bsm) || a.bsmArgs.length != b.bsmArgs.length
				|| !Type.getReturnType(a.desc).equals(Type.getReturnType(b.desc))) return false;
		for (int k = 0; k < a.bsmArgs.length; k++) if (k != 1 && !Objects.equals(a.bsmArgs[k], b.bsmArgs[k])) return false;
		return true;
	}

	/** The synthetic method of {@code owner} {@code handle} implements a lambda with; null for anything else. */
	private static MethodNode synthetic(ClassNode owner, Handle handle) {
		if (!handle.getOwner().equals(owner.name)) return null;
		for (MethodNode method : owner.methods)
			if (method.name.equals(handle.getName()) && method.desc.equals(handle.getDesc()))
				return (method.access & Opcodes.ACC_SYNTHETIC) != 0 && method.instructions != null && method.instructions.size() > 0 ? method : null;
		return null;
	}

	/** How many functional objects {@code owner}'s methods make with {@code lambda} as their implementation. */
	private static int created(ClassNode owner, MethodNode lambda) {
		int count = 0;
		for (MethodNode method : owner.methods) if (method.instructions != null) for (AbstractInsnNode instruction : method.instructions)
			if (instruction instanceof InvokeDynamicInsnNode indy) for (Object argument : indy.bsmArgs)
				if (argument instanceof Handle handle && handle.getOwner().equals(owner.name) && handle.getName().equals(lambda.name)
						&& handle.getDesc().equals(lambda.desc)) count++;
		return count;
	}

	/** How many of a lambda's parameters its functional object's creation captures: the receiver of an instance one is no parameter. */
	private static int captured(InvokeDynamicInsnNode indy) {
		int arguments = Type.getArgumentTypes(indy.desc).length;
		return ((Handle) indy.bsmArgs[1]).getTag() == Opcodes.H_INVOKESTATIC ? arguments : arguments - 1;
	}

	/**
	 * Whether each derivation keeps what the argument is to its object: a captured value is read off a captured value, a
	 * functional argument is the same functional argument, read as itself; and no two native arguments are read alike.
	 */
	private static boolean fitsTheirObjects(Derivation[] derived, InvokeDynamicInsnNode a, InvokeDynamicInsnNode b, MethodNode nativeLambda, MethodNode liveLambda) {
		int was = captured(a), now = captured(b);
		if (Type.getArgumentTypes(nativeLambda.desc).length - was != Type.getArgumentTypes(liveLambda.desc).length - now) return false;
		for (int p = 0; p < derived.length; p++) {
			Derivation d = derived[p];
			if (d == null) continue;
			if (p < was ? d.parameter() >= now : d.getter() != null || d.parameter() - now != p - was) return false;
			for (int q = 0; q < p; q++) if (d.same(derived[q])) return false;
		}
		return true;
	}

	/**
	 * Whether every derived capture matches what the callers handed the two methods:
	 * <ul>
	 * <li>for a getter derivation, native argument {@code p} is captured from the native method's own parameter {@code m},
	 * live parameter {@code q} from the live method's own parameter {@code n}, and the native caller passes as {@code m}
	 * exactly the getter applied to what the live caller passes as {@code n};
	 * <li>for a direct capture ({@code getter == null}), a capture may be a body local computed inside the enclosing method
	 * (such as the loop's entity position), which the identical lambda body already ties together; wherever both sides
	 * capture a parameter of the enclosing method, the callers must pass the same expression there as well.
	 * </ul>
	 */
	private static boolean handedByTheCalls(Replacement r, Derivation[] derived, InvokeDynamicInsnNode a, InvokeDynamicInsnNode b) {
		int capturedNative = captured(a);
		boolean anyCapture = false;
		for (int p = 0; p < capturedNative && p < derived.length; p++) if (derived[p] != null) { anyCapture = true; break; }
		if (!anyCapture) return true;
		if (!r.nativeCaller().desc.equals(r.liveCaller().desc) || ((r.nativeCaller().access ^ r.liveCaller().access) & Opcodes.ACC_STATIC) != 0) return false;
		int was = Type.getArgumentTypes(a.desc).length, now = Type.getArgumentTypes(b.desc).length;
		int skipA = was - capturedNative, skipB = now - captured(b);
		String[] nativeCaptures = MixinCallbackProofs.spelledOperands(r.nativeClass().name, r.nativeBody(), a, was);
		String[] liveCaptures = MixinCallbackProofs.spelledOperands(r.liveClass().name, r.liveBody(), b, now);
		int nativeArguments = Type.getArgumentTypes(r.nativeCall().desc).length, liveArguments = Type.getArgumentTypes(r.liveCall().desc).length;
		String[] nativeHanded = MixinCallbackProofs.spelledOperands(r.nativeClass().name, r.nativeCaller(), r.nativeCall(), nativeArguments);
		String[] liveHanded = MixinCallbackProofs.spelledOperands(r.liveClass().name, r.liveCaller(), r.liveCall(), liveArguments);
		if (nativeCaptures == null || liveCaptures == null || nativeHanded == null || liveHanded == null) return false;
		for (int p = 0; p < capturedNative && p < derived.length; p++) {
			Derivation d = derived[p];
			if (d == null) continue;
			int m = parameterOf(nativeCaptures[skipA + p], nativeArguments), n = parameterOf(liveCaptures[skipB + d.parameter()], liveArguments);
			if (d.getter() != null) {
				if (m < 0 || n < 0 || nativeHanded[m] == null || !nativeHanded[m].equals(MixinCallbackProofs.spelledCall(d.getter(), liveHanded[n]))) return false;
			} else if (m >= 0 && n >= 0) {
				if (nativeHanded[m] == null || !nativeHanded[m].equals(liveHanded[n])) return false;
			}
		}
		return true;
	}

	/** The parameter a value spelled {@code "parameter k"} is, when {@code k} is one of {@code count}; else -1. */
	private static int parameterOf(String spelled, int count) {
		if (spelled == null || !spelled.startsWith("parameter ")) return -1;
		try {
			int k = Integer.parseInt(spelled.substring("parameter ".length()));
			return k >= 0 && k < count ? k : -1;
		} catch (NumberFormatException notOne) {
			net.forbric.kernel.util.Caught.expected(notOne);
			return -1;
		}
	}

	// ---- the bodies ------------------------------------------------------------------------------------------------

	/**
	 * Whether {@code now} is {@code was} with each of its parameters read as one of {@code now}'s or as a no-argument getter
	 * of one: instruction by instruction (labels, lines and frames aside), the other locals renamed one to one, every jump,
	 * switch and exception handler landing on the instruction the native one lands on; no parameter of either written.
	 * What each native parameter is read as (null for one never read); null when the bodies are not so.
	 */
	static Derivation[] equivalence(MethodNode was, MethodNode now) {
		if (((was.access ^ now.access) & Opcodes.ACC_STATIC) != 0 || was.instructions == null || now.instructions == null
				|| !Type.getReturnType(was.desc).equals(Type.getReturnType(now.desc))) return null;
		Type[] wasTypes = Type.getArgumentTypes(was.desc), nowTypes = Type.getArgumentTypes(now.desc);
		int[] wasSlots = MixinCallbackProofs.slots(was), nowSlots = MixinCallbackProofs.slots(now);
		boolean instance = (was.access & Opcodes.ACC_STATIC) == 0;
		int wasEnd = end(wasSlots, wasTypes, instance), nowEnd = end(nowSlots, nowTypes, instance);
		List<AbstractInsnNode> a = real(was), b = real(now);
		Derivation[] derived = new Derivation[wasTypes.length];
		Map<Integer, Integer> locals = new HashMap<>(), back = new HashMap<>();
		List<LabelNode[]> landings = new ArrayList<>();
		int[] aligned = new int[a.size() + 1];
		int j = 0;
		for (int i = 0; i < a.size(); i++) {
			if (j >= b.size()) return null;
			aligned[i] = j;
			AbstractInsnNode x = a.get(i), y = b.get(j);
			int p = x instanceof VarInsnNode load && load.getOpcode() >= Opcodes.ILOAD && load.getOpcode() <= Opcodes.ALOAD ? position(wasSlots, load.var) : -1;
			if (p >= 0) {
				Derivation d = read((VarInsnNode) x, wasTypes[p], y, j + 1 < b.size() ? b.get(j + 1) : null, nowSlots, nowTypes);
				if (d == null || derived[p] != null && !derived[p].same(d)) return null;
				derived[p] = d;
				j += d.getter() == null ? 1 : 2;
				continue;
			}
			if (!same(x, y, instance, wasEnd, nowEnd, locals, back, landings)) return null;
			j++;
		}
		if (j != b.size()) return null;
		aligned[a.size()] = b.size();
		Map<LabelNode, Integer> wasAt = landings(was), nowAt = landings(now);
		if (was.tryCatchBlocks.size() != now.tryCatchBlocks.size()) return null;
		for (int k = 0; k < was.tryCatchBlocks.size(); k++) {
			TryCatchBlockNode x = was.tryCatchBlocks.get(k), y = now.tryCatchBlocks.get(k);
			if (!Objects.equals(x.type, y.type)) return null;
			landings.add(new LabelNode[]{x.start, y.start});
			landings.add(new LabelNode[]{x.end, y.end});
			landings.add(new LabelNode[]{x.handler, y.handler});
		}
		for (LabelNode[] pair : landings) {
			Integer from = wasAt.get(pair[0]), to = nowAt.get(pair[1]);
			if (from == null || to == null || aligned[from] != to) return null;
		}
		return derived;
	}

	/**
	 * What the live instructions starting at {@code y} read where the native one {@code x} loads its parameter of
	 * {@code type}: the live parameter of that type loaded the same way, or a reference parameter loaded and asked for its
	 * value of that type by a no-argument getter of its own type ({@code y}, {@code next}). Null for anything else.
	 */
	private static Derivation read(VarInsnNode x, Type type, AbstractInsnNode y, AbstractInsnNode next, int[] nowSlots, Type[] nowTypes) {
		if (!(y instanceof VarInsnNode load) || load.getOpcode() < Opcodes.ILOAD || load.getOpcode() > Opcodes.ALOAD) return null;
		int q = position(nowSlots, load.var);
		if (q < 0) return null;
		if (load.getOpcode() == x.getOpcode() && nowTypes[q].equals(type)) return new Derivation(q, null);
		if (load.getOpcode() != Opcodes.ALOAD || nowTypes[q].getSort() != Type.OBJECT || !(next instanceof MethodInsnNode call)
				|| call.getOpcode() != Opcodes.INVOKEVIRTUAL && call.getOpcode() != Opcodes.INVOKEINTERFACE
				|| !call.owner.equals(nowTypes[q].getInternalName()) || !call.desc.equals("()" + type.getDescriptor())) return null;
		return new Derivation(q, new MethodInsnNode(call.getOpcode(), call.owner, call.name, call.desc, call.itf));
	}

	/**
	 * Whether {@code x} and {@code y} are the same instruction, a local of the body standing for the one it was renamed to
	 * ({@code locals}, {@code back}); the labels each jump or switch lands on are added to {@code landings}, to be proved
	 * once both bodies are read. A parameter written, or read anywhere a parameter load is not expected, is not.
	 */
	private static boolean same(AbstractInsnNode x, AbstractInsnNode y, boolean instance, int wasEnd, int nowEnd,
			Map<Integer, Integer> locals, Map<Integer, Integer> back, List<LabelNode[]> landings) {
		if (x.getOpcode() != y.getOpcode() || x.getClass() != y.getClass()) return false;
		return switch (x) {
			case VarInsnNode v -> local(v.var, ((VarInsnNode) y).var, instance, wasEnd, nowEnd, locals, back);
			case IincInsnNode v -> v.incr == ((IincInsnNode) y).incr && local(v.var, ((IincInsnNode) y).var, instance, wasEnd, nowEnd, locals, back);
			case MethodInsnNode c -> c.owner.equals(((MethodInsnNode) y).owner) && c.name.equals(((MethodInsnNode) y).name)
					&& c.desc.equals(((MethodInsnNode) y).desc) && c.itf == ((MethodInsnNode) y).itf;
			case FieldInsnNode f -> f.owner.equals(((FieldInsnNode) y).owner) && f.name.equals(((FieldInsnNode) y).name) && f.desc.equals(((FieldInsnNode) y).desc);
			case TypeInsnNode t -> t.desc.equals(((TypeInsnNode) y).desc);
			case LdcInsnNode c -> Objects.equals(c.cst, ((LdcInsnNode) y).cst);
			case IntInsnNode c -> c.operand == ((IntInsnNode) y).operand;
			case InsnNode ignored -> true;
			case JumpInsnNode jump -> landings.add(new LabelNode[]{jump.label, ((JumpInsnNode) y).label});
			case TableSwitchInsnNode t -> {
				TableSwitchInsnNode u = (TableSwitchInsnNode) y;
				if (t.min != u.min || t.max != u.max || t.labels.size() != u.labels.size()) yield false;
				landings.add(new LabelNode[]{t.dflt, u.dflt});
				for (int k = 0; k < t.labels.size(); k++) landings.add(new LabelNode[]{t.labels.get(k), u.labels.get(k)});
				yield true;
			}
			case LookupSwitchInsnNode t -> {
				LookupSwitchInsnNode u = (LookupSwitchInsnNode) y;
				if (!t.keys.equals(u.keys) || t.labels.size() != u.labels.size()) yield false;
				landings.add(new LabelNode[]{t.dflt, u.dflt});
				for (int k = 0; k < t.labels.size(); k++) landings.add(new LabelNode[]{t.labels.get(k), u.labels.get(k)});
				yield true;
			}
			case InvokeDynamicInsnNode d -> d.name.equals(((InvokeDynamicInsnNode) y).name) && d.desc.equals(((InvokeDynamicInsnNode) y).desc)
					&& d.bsm.equals(((InvokeDynamicInsnNode) y).bsm) && Arrays.equals(d.bsmArgs, ((InvokeDynamicInsnNode) y).bsmArgs);
			case MultiANewArrayInsnNode m -> m.desc.equals(((MultiANewArrayInsnNode) y).desc) && m.dims == ((MultiANewArrayInsnNode) y).dims;
			default -> false;
		};
	}

	/**
	 * Whether native slot {@code x} and live slot {@code y} are one local: the receiver in both, or two body locals renamed
	 * one to one. A parameter slot is neither — its loads are read as {@link #read}s, and a parameter written is refused.
	 */
	private static boolean local(int x, int y, boolean instance, int wasEnd, int nowEnd, Map<Integer, Integer> locals, Map<Integer, Integer> back) {
		if (instance && (x == 0 || y == 0)) return x == 0 && y == 0;
		if (x < wasEnd || y < nowEnd) return false;
		return locals.computeIfAbsent(x, k -> y) == y && back.computeIfAbsent(y, k -> x) == x;
	}

	/** The first slot past the parameters (and the receiver). */
	private static int end(int[] slots, Type[] types, boolean instance) {
		return slots.length == 0 ? (instance ? 1 : 0) : slots[slots.length - 1] + types[types.length - 1].getSize();
	}

	/** The position of the parameter held in {@code slot}; -1 for the receiver or a body local. */
	private static int position(int[] slots, int slot) {
		for (int i = 0; i < slots.length; i++) if (slots[i] == slot) return i;
		return -1;
	}

	private static List<AbstractInsnNode> real(MethodNode method) {
		List<AbstractInsnNode> out = new ArrayList<>();
		for (AbstractInsnNode instruction : method.instructions) if (instruction.getOpcode() >= 0) out.add(instruction);
		return out;
	}

	/** Each label of {@code method}: the position, among its real instructions, of the first one at or after it. */
	private static Map<LabelNode, Integer> landings(MethodNode method) {
		Map<LabelNode, Integer> at = new IdentityHashMap<>();
		List<LabelNode> pending = new ArrayList<>();
		int index = 0;
		for (AbstractInsnNode instruction : method.instructions) {
			if (instruction instanceof LabelNode label) pending.add(label);
			else if (instruction.getOpcode() >= 0) {
				for (LabelNode label : pending) at.put(label, index);
				pending.clear();
				index++;
			}
		}
		for (LabelNode label : pending) at.put(label, index);
		return at;
	}

	// ---- the move --------------------------------------------------------------------------------------------------

	/** How one parameter of a handler is produced in its shim: a shim parameter passed on, or a native argument derived. */
	private record Source(int shimParameter, int nativeArgument) {
	}

	/** A shim decided: where each handler parameter comes from, the shim's parameter types, and where the live arguments start. */
	private record Layout(Source[] sources, Type[] parameters, int liveFrom) {
	}

	/** The move of one handler, or null when it is not proved. */
	private static Runnable move(ClassNode mixin, Replacement r, Pair pair, MethodNode handler, boolean report) {
		MethodNode was = pair.nativeLambda(), now = pair.liveLambda();
		AnnotationNode injector = MixinFit.injectorOf(handler);
		List<AnnotationNode> ats = MixinFit.atNodes(injector);
		if (ats.isEmpty() || !ats.stream().allMatch(at -> MixinCallbackProofs.found(was, now, at))) return null;
		MixinHandlerShape shape = MixinHandlerShape.of(handler, was.desc, was);
		if (shape == null) return null;
		String callback = Type.getReturnType(was.desc).equals(Type.VOID_TYPE) ? MixinHandlerShape.CALLBACK : MixinHandlerShape.RETURNABLE;
		boolean inject = shape.kind().equals("Inject");
		// An @Inject takes all of the method's arguments before its callback, or none.
		boolean leading = inject && Type.getArgumentTypes(was.desc).length > 0
				&& shape.operands("(" + was.desc.substring(1, was.desc.indexOf(')')) + callback + ")V");
		if (inject && !leading && !shape.operands("(" + callback + ")V")) return null;
		String selector = now.name + now.desc;
		if (!leading) {
			MixinCallbackProofs.Landing landing = MixinCallbackProofs.land(handler, r.nativeClass().name, was, r.liveClass().name, now,
					pair.nativeParameter(), was.desc);
			if (landing != null) return () -> {
				MixinPlayerWorldCallbackAdapter.set(injector, "method", new ArrayList<>(List.of(selector)));
				landing.pin(handler, now);
				if (report) reported(mixin, handler, was, now, r, "");
			};
		}
		Layout layout = layout(handler, shape, pair, inject, ats);
		if (layout == null) return null;
		return () -> {
			MethodNode shim = shim(mixin, handler, injector, pair, layout);
			MixinPlayerWorldCallbackAdapter.set(injector, "method", new ArrayList<>(List.of(selector)));
			mixin.methods.add(shim);
			if (report) reported(mixin, shim, was, now, r, "; its body, set aside, is handed " + described(layout.sources(), pair));
		};
	}

	/**
	 * How each parameter of {@code handler} is produced in a shim taking the live lambda's arguments: an operand of the
	 * injector, or a sugar the shim takes on ({@code @Share}, {@code @Cancellable}), passed on from the shim's own
	 * parameter; a native argument — a leading argument of an {@code @Inject}, a target argument a wrap appends, a
	 * {@code @Local} MixinExtras reads off an argument's slot at every point — derived. An {@code @Inject} shim always
	 * places the live lambda's arguments before its callback ({@code (live..., CallbackInfo, sugar...)}), whether the
	 * original handler took leading arguments or only a callback plus a derived {@code @Local}; the other injectors in
	 * {@link #SHIM_APPEND} place them after their operands. Any injector kind that cannot take target arguments (such as
	 * {@code @ModifyArg}) returns null here. Null too when a parameter is anything else, or reads a native argument the
	 * live lambda never reads.
	 */
	private static Layout layout(MethodNode handler, MixinHandlerShape shape, Pair pair, boolean inject, List<AnnotationNode> ats) {
		if (!inject && !SHIM_APPEND.contains(shape.kind())) return null;
		MethodNode was = pair.nativeLambda();
		Type[] parameters = Type.getArgumentTypes(handler.desc), live = Type.getArgumentTypes(pair.liveLambda().desc);
		Type[] nativeArguments = Type.getArgumentTypes(was.desc);
		int[] nativeSlots = MixinCallbackProofs.slots(was);
		int operands = shape.operands().size(), liveFrom = inject ? 0 : operands;
		Source[] sources = new Source[parameters.length];
		int next;
		if (inject) {
			for (int i = 0; i < operands - 1; i++) sources[i] = new Source(-1, i);
			sources[operands - 1] = new Source(live.length, -1);
			next = live.length + 1;
		} else {
			for (int i = 0; i < operands; i++) sources[i] = new Source(i, -1);
			next = operands + live.length;
		}
		for (MixinHandlerShape.Extra extra : shape.extras()) {
			switch (extra.role()) {
				case SHARE, CANCELLABLE -> sources[extra.parameter()] = new Source(next++, -1);
				case LOCAL -> {
					int slot = -1;
					for (AnnotationNode at : ats) {
						List<AbstractInsnNode> points = MixinCallbackProofs.points(was, at);
						if (points == null) return null;
						for (AbstractInsnNode point : points) {
							int one = MixinLocalOriginProof.slot(extra.sugar(), extra.type(), was, was.instructions.indexOf(point));
							if (one < 0 || slot >= 0 && slot != one) return null;
							slot = one;
						}
					}
					int argument = position(nativeSlots, slot);
					if (argument < 0) return null;   // a body local, which a shim does not read
					sources[extra.parameter()] = new Source(-1, argument);
				}
				default -> {
					return null;
				}
			}
		}
		Type[] shimParameters = new Type[next];
		for (int k = 0; k < live.length; k++) shimParameters[liveFrom + k] = live[k];
		for (int i = 0; i < sources.length; i++) {
			if (sources[i] == null) return null;
			int argument = sources[i].nativeArgument();
			if (argument >= 0 && (pair.derivations()[argument] == null || !nativeArguments[argument].equals(parameters[i]))) return null;
			if (sources[i].shimParameter() >= 0) shimParameters[sources[i].shimParameter()] = parameters[i];
		}
		for (Type type : shimParameters) if (type == null) return null;
		return new Layout(sources, shimParameters, liveFrom);
	}

	/**
	 * Sets {@code handler} aside under a name of its own, without its injector or sugar, and returns the shim that takes
	 * its name and injector: it takes {@code layout}'s parameters and hands the handler each of its own as the layout says,
	 * a native argument computed as the live lambda computes it.
	 */
	private static MethodNode shim(ClassNode mixin, MethodNode handler, AnnotationNode injector, Pair pair, Layout layout) {
		Type[] parameters = Type.getArgumentTypes(handler.desc), shimParameters = layout.parameters();
		Type returns = Type.getReturnType(handler.desc);
		boolean isStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
		MethodNode shim = new MethodNode(Opcodes.ASM9, handler.access & ~(Opcodes.ACC_VARARGS | Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE),
				handler.name, Type.getMethodDescriptor(returns, shimParameters), null, null);
		int[] slots = new int[shimParameters.length];
		int slot = isStatic ? 0 : 1;
		for (int k = 0; k < shimParameters.length; k++) {
			slots[k] = slot;
			slot += shimParameters[k].getSize();
		}
		int stack = isStatic ? 0 : 1, peak = stack;
		if (!isStatic) shim.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		for (int i = 0; i < parameters.length; i++) {
			Source source = layout.sources()[i];
			if (source.shimParameter() >= 0) {
				shim.instructions.add(new VarInsnNode(shimParameters[source.shimParameter()].getOpcode(Opcodes.ILOAD), slots[source.shimParameter()]));
			} else {
				Derivation d = pair.derivations()[source.nativeArgument()];
				int k = layout.liveFrom() + d.parameter();
				shim.instructions.add(new VarInsnNode(shimParameters[k].getOpcode(Opcodes.ILOAD), slots[k]));
				peak = Math.max(peak, stack + shimParameters[k].getSize());
				if (d.getter() != null)
					shim.instructions.add(new MethodInsnNode(d.getter().getOpcode(), d.getter().owner, d.getter().name, d.getter().desc, d.getter().itf));
			}
			stack += parameters[i].getSize();
			peak = Math.max(peak, stack);
		}
		String oldName = handler.name;
		String aside = MixinHandlerShim.asideName(mixin.name, oldName, SUFFIX);
		shim.instructions.add(MixinHandlerShim.callOwn(mixin, isStatic, aside, handler.desc));
		shim.instructions.add(new InsnNode(returns.getOpcode(Opcodes.IRETURN)));
		shim.maxStack = Math.max(peak, returns.getSize());
		shim.maxLocals = slot;
		// The injector, and the parameter annotations of every value passed on (a @Coerce of an operand, the sugar), go with
		// the shim; the body set aside keeps nothing MixinExtras reads.
		if (handler.visibleAnnotations != null && handler.visibleAnnotations.remove(injector)) shim.visibleAnnotations = new ArrayList<>(List.of(injector));
		else if (handler.invisibleAnnotations != null && handler.invisibleAnnotations.remove(injector)) shim.invisibleAnnotations = new ArrayList<>(List.of(injector));
		shim.visibleParameterAnnotations = moved(handler.visibleParameterAnnotations, layout.sources(), shimParameters.length);
		shim.invisibleParameterAnnotations = moved(handler.invisibleParameterAnnotations, layout.sources(), shimParameters.length);
		withoutSugar(handler.visibleParameterAnnotations);
		withoutSugar(handler.invisibleParameterAnnotations);
		retargetReferences(mixin, oldName, handler.desc, aside);
		handler.name = aside;
		return shim;
	}

	/** Points any call or method handle in {@code mixin} targeting {@code oldName + desc} at the set-aside {@code aside}. */
	private static void retargetReferences(ClassNode mixin, String oldName, String desc, String aside) {
		for (MethodNode method : mixin.methods) {
			if (method.instructions == null) continue;
			for (AbstractInsnNode instruction : method.instructions) {
				if (instruction instanceof MethodInsnNode call && call.owner.equals(mixin.name) && call.name.equals(oldName) && call.desc.equals(desc)) {
					call.name = aside;
				} else if (instruction instanceof InvokeDynamicInsnNode indy) {
					for (int i = 0; i < indy.bsmArgs.length; i++)
						if (indy.bsmArgs[i] instanceof Handle h && h.getOwner().equals(mixin.name) && h.getName().equals(oldName) && h.getDesc().equals(desc))
							indy.bsmArgs[i] = new Handle(h.getTag(), h.getOwner(), aside, h.getDesc(), h.isInterface());
				} else if (instruction instanceof LdcInsnNode ldc && ldc.cst instanceof Handle h
						&& h.getOwner().equals(mixin.name) && h.getName().equals(oldName) && h.getDesc().equals(desc)) {
					ldc.cst = new Handle(h.getTag(), h.getOwner(), aside, h.getDesc(), h.isInterface());
				}
			}
		}
	}

	/** The parameter annotations of each handler parameter the shim passes on, at the shim's position for it; null for none. */
	@SuppressWarnings("unchecked")
	private static List<AnnotationNode>[] moved(List<AnnotationNode>[] table, Source[] sources, int count) {
		if (table == null) return null;
		List<AnnotationNode>[] out = new List[count];
		boolean any = false;
		for (int i = 0; i < sources.length && i < table.length; i++) {
			if (sources[i].shimParameter() < 0 || table[i] == null || table[i].isEmpty()) continue;
			out[sources[i].shimParameter()] = new ArrayList<>(table[i]);
			any = true;
		}
		return any ? out : null;
	}

	private static void withoutSugar(List<AnnotationNode>[] table) {
		if (table != null) for (List<AnnotationNode> annotations : table) if (annotations != null) annotations.removeIf(annotation -> annotation.desc.startsWith(SUGAR));
	}

	private static String described(Source[] sources, Pair pair) {
		List<String> out = new ArrayList<>();
		for (Source source : sources) {
			int argument = source.nativeArgument();
			if (argument >= 0) out.add("argument " + argument + " as the live lambda's " + pair.derivations()[argument]);
		}
		return String.join(", ", out);
	}

	private static void reported(ClassNode mixin, MethodNode handler, MethodNode was, MethodNode now, Replacement r, String handed) {
		ForbricLog.info("[Forbric/Mixin] %s.%s moves from %s to %s%s, the lambda %s.%s creates where vanilla's %s created it "
				+ "(the same body, vanilla's arguments read as the live lambda reads them)%s", mixin.name, handler.name, was.name, now.name,
				now.desc, r.liveClass().name, r.liveBody().name, r.nativeBody().name, handed);
	}
}
