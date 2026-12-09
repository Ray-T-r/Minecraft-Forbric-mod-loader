/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import net.forbric.api.Ecosystem;
import net.forbric.kernel.transform.VanillaEarlyReturns;
import net.forbric.kernel.util.ForbricLog;

/**
 * Edges a body a carrier split into pieces the game runs one by one: a guest's {@code @Inject} at the start or the
 * end of the method it names lands at the start of the first piece and the end of the last, because one run of the pieces is
 * what one run of the method was.
 *
 * <p>NeoForge turned vanilla's {@code Hud.extractPlayerHealth} into {@code extractHealthLevel; extractArmorLevel;
 * extractFoodLevel; extractAirLevel} ({@link CarrierHelpers} {@code SPLIT}) and draws each piece as a HUD layer of its own;
 * nothing in the game calls {@code extractPlayerHealth} any more ({@link MergedBaseUncalledMethods}). Balm's
 * {@code RENDER_GUI_HEALTH_PRE}/{@code POST} are a cancellable {@code HEAD} and a {@code TAIL} of it: bound there they bind
 * and never run, so every listener of either event heard nothing, frame after frame.
 *
 * <p>Moved, they mean what they meant: the start of the first piece is where the native method started, before any of its
 * work; the end of the last is where it ended, after all of it — the last piece's own early return for a null player is the
 * native method's guard, given back by {@link VanillaEarlyReturns} (keyed against the native method), so a {@code TAIL}
 * there runs only when the native {@code TAIL} would. A cancel at the start returned from the native method and skipped all
 * of its work: so the first piece's handler marks the run ({@code SplitBodyRuns}) when its callback is cancelled, and every
 * later piece is entered by a guard of the same mixin that cancels it at once while its run is marked. The pieces are told
 * apart by order: one run is the first piece, then the later ones in the dispatcher's order.
 *
 * <p>Kept exactly: the method the selector binds is, in the current class, a pure dispatcher to two or more same-shaped pieces
 * ({@link CarrierHelpers#dispatchedHelpers}), and each piece does work the native method (the class the mod was compiled
 * against) did and the dispatcher no longer does — a call or field access the native method makes once, made once in that
 * piece and in no other (the census's own {@code SPLIT} rule, read on the bytes at hand); the game never calls the
 * method ({@link MergedBaseUncalledMethods}); every piece is reached from exactly one other method of the class — through a
 * lambda or thunk that only forwards to it, standing for the place that registers it — the same one for all, in the
 * dispatcher's order (the carrier registers them, one after another, where it used to make the one call), and that place
 * runs; every point is a {@code HEAD}, a {@code TAIL} or an unnumbered {@code RETURN}, unshifted; no slice, group or captured
 * locals; the injector is an {@code @Inject} whose handler takes exactly the method's arguments and its callback, with no
 * sugar; and a {@code TAIL}'s native method returns early only where the last piece's tail was split the same way. Anything
 * else stays where it was written, and MixinFit reports it as never running. {@code -Dforbric.splitBodyEdges=off} leaves
 * every injector as written.
 *
 * <p>Registered, not dispatched: NeoForge also deleted vanilla's {@code Hud.extractHotbarAndDecorations} outright (the vanilla
 * twins give its whole body back, and nothing calls it) and registers its work in {@code registerVanillaLayers} as eleven HUD
 * layers in a row — the hotbar, the health, armour, food, vehicle and air bars, the contextual bar's background, the
 * experience level, the bar itself, the selected item's name, the spectator tooltip — each a method of the native method's
 * shape. Its pieces are then the run of such methods one place registers one after another ({@link #registered}): every method
 * of the class with the native method's descriptor and static-ness that is reached from exactly one other method (through a
 * lambda or thunk that only forwards, as above), grouped by that place; a method of the group carries native work when it
 * makes, exactly once, something the native method makes exactly once and no other method of the group makes — the call or
 * field access itself, or, for a call to a method of the class that the carrier made a pure dispatcher (the health bars) or
 * a stub forwarding to a wider overload (the selected item's name), one of the dispatcher's pieces or the overload. The
 * pieces are the methods of the group from the first that carries native work to the last, every one of them carrying some,
 * at least two; the first carries the first thing the native method does once, and the last the last — so the start of the
 * first piece is before all of the native method's own work and the end of the last after it. Work the carrier moved out of
 * the method altogether (the contextual bar's state, now updated before the layers draw; a guard it made the layer's
 * condition) is no piece's and is not asked for. Then, as above: the native method never runs, the place runs, and a cancel
 * at the start skips the later pieces of that run. {@code -Dforbric.splitBodyEdges.layers=off} leaves such injectors as
 * written.
 *
 * <p>A {@code @WrapMethod} that is a gate moves the same way, to the start of the first piece: its handler takes exactly the
 * method's arguments and the {@code Operation}, changes none of them, calls the operation at most once (once in its body, no
 * loop, no handler around it) with its own arguments in order, and after that call does nothing but return. Such a wrapper
 * decides only whether the method runs: it becomes a cancellable start whose handler runs the guest's with an operation that
 * notes the call ({@code KernelWrapOperations.proceeds}), and cancels — skipping the later pieces of that run — when the guest's
 * did not proceed. minimega's {@code renderHearts} gates {@code Hud.extractPlayerHealth} so, on the dispatcher NeoForge
 * draws as four layers. Any other wrapper stays where it was written. {@code -Dforbric.splitBodyEdges.wrapMethod=off} leaves
 * every wrapper as written.
 */
public final class MixinSplitBodyEdges {
	public static final String PROPERTY = "forbric.splitBodyEdges";
	/** {@code off}: an edge of a body the carrier registers as layers, rather than dispatches, stays where it was written. */
	public static final String LAYERS_PROPERTY = "forbric.splitBodyEdges.layers";
	/** {@code off}: a {@code @WrapMethod} gate stays where it was written. */
	public static final String WRAP_METHOD_PROPERTY = "forbric.splitBodyEdges.wrapMethod";
	private static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";
	private static final String WRAP_METHOD = "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;";
	private static final String OPERATION = "com/llamalad7/mixinextras/injector/wrapoperation/Operation";
	private static final String CALLBACK_INFO = "org/spongepowered/asm/mixin/injection/callback/CallbackInfo";
	private static final String RUNS = "net/forbric/kernel/interop/SplitBodyRuns";
	private static final String GATE_RUNTIME = "net/forbric/kernel/runtime/KernelWrapOperations";
	static final String INNER_SUFFIX = "$forbricsplit";
	static final String GUARD_SUFFIX = "$forbricsplit$";

	private MixinSplitBodyEdges() {
	}

	/** Moves every eligible edge injector of {@code mixin} onto the pieces; returns how many it moved. */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		return adapt(mixin, targets, VanillaEarlyReturns::splitOf, NativeGameReferences::reference);
	}

	/** Splits recorded for {@code owner#name+desc}, as {@link VanillaEarlyReturns#splitOf}. */
	interface Splits {
		VanillaEarlyReturns.Split of(String owner, String name, String desc);
	}

	static int adapt(ClassNode mixin, Function<String, ClassNode> targets, Splits splits,
			java.util.function.BiFunction<Ecosystem, String, ClassNode> references) {
		if (!enabled() || mixin == null || mixin.methods == null || targets == null) return 0;
		Ecosystem ecosystem = MixinStubRebind.ecosystemOf(mixin.name);
		List<String> owners = MixinOverloadPin.targetsOf(mixin);
		if (ecosystem == null || owners.size() != 1) return 0;
		ClassNode target = null;
		int moved = 0;
		for (MethodNode handler : new ArrayList<>(mixin.methods)) {
			if (handler.name.endsWith(INNER_SUFFIX) || handler.name.contains(GUARD_SUFFIX)) continue;
			AnnotationNode injector = MixinFit.injectorOf(handler);
			if (shape(handler, injector) == null) continue;
			if (target == null) {
				target = targets.apply(owners.getFirst());
				if (target == null) return moved;
			}
			Move move = move(mixin, handler, injector, target, ecosystem, splits, references, true);
			if (move == null) continue;
			MethodNode piece = move.piece();
			boolean gate = WRAP_METHOD.equals(injector.desc);
			boolean cancels = gate || move.head() && Boolean.TRUE.equals(MixinFit.value(injector, "cancellable"));
			String written = handler.name;
			String guarded = gate ? callbackDesc(move.named()) : handler.desc;
			if (cancels) {
				String key = mixin.name.replace('/', '.') + "#" + written;
				String inner = gate ? gateAside(mixin, handler, injector, move.named(), piece, key) : aside(mixin, handler, injector, key);
				for (int i = 1; i < move.pieces().size(); i++) {
					mixin.methods.add(guard(mixin, handler, written, guarded, injector, move.pieces().get(i), i, key));
				}
				ForbricLog.debug("[Forbric/Mixin] %s: %s moved aside to %s; its cancel skips the later pieces", mixin.name, written, inner);
			}
			if (!gate) MixinPlayerWorldCallbackAdapter.set(injector, "method", new ArrayList<>(List.of(piece.name + piece.desc)));
			moved++;
			String how = move.registered() ? "a carrier registers that body's work as " : "a carrier split that body into ";
			if (gate) {
				ForbricLog.info("[Forbric/Mixin] %s: %s's gate around %s.%s%s moves to the start of %s%s, as a start that cancels when the gate "
						+ "does not proceed and then skips the later pieces of that run — %s%s, which the game runs one by one and never "
						+ "through the method", mixin.name.replace('/', '.'), written, target.name.replace('/', '.'), move.named().name,
						move.named().desc, piece.name, piece.desc, how, move.pieces().stream().map(p -> p.name).toList());
			} else {
				ForbricLog.info("[Forbric/Mixin] %s: %s's %s of %s.%s%s moves to the %s of %s%s — %s%s, which the game runs one by one and "
						+ "never through the method%s", mixin.name.replace('/', '.'), written,
						move.head() ? "start" : "end", target.name.replace('/', '.'), move.named().name, move.named().desc,
						move.head() ? "start" : "end", piece.name, piece.desc, how, move.pieces().stream().map(p -> p.name).toList(),
						cancels ? "; a cancel there skips the later pieces of that run" : "");
			}
		}
		return moved;
	}

	static boolean enabled() {
		return !"off".equalsIgnoreCase(net.forbric.kernel.util.ForbricSwitches.get(PROPERTY, "on"));
	}

	private static boolean layersEnabled() {
		return !"off".equalsIgnoreCase(net.forbric.kernel.util.ForbricSwitches.get(LAYERS_PROPERTY, "on"));
	}

	private static boolean wrapMethodEnabled() {
		return !"off".equalsIgnoreCase(net.forbric.kernel.util.ForbricSwitches.get(WRAP_METHOD_PROPERTY, "on"));
	}

	/** Where the injector of {@code handler} lands, as MixinFit judges it: the piece, or null when it stays. */
	static MethodNode destination(ClassNode mixin, MethodNode handler, ClassNode target,
			java.util.function.BiFunction<Ecosystem, String, ClassNode> references) {
		if (!enabled() || mixin == null || target == null || MixinOverloadPin.targetsOf(mixin).size() != 1) return null;
		Ecosystem ecosystem = MixinStubRebind.ecosystemOf(mixin.name);
		AnnotationNode injector = MixinFit.injectorOf(handler);
		if (ecosystem == null || shape(handler, injector) == null) return null;
		// Judged before the class is defined, so the early returns it will be given back are read off the shipped rows.
		Move move = move(mixin, handler, injector, target, ecosystem,
				(owner, name, desc) -> VanillaEarlyReturns.restores(owner, name, desc) ? new VanillaEarlyReturns.Split(0, 1) : null, references, false);
		return move == null ? null : move.piece();
	}

	/**
	 * Which end an eligible injector names ({@code true} the start), or null when its shape is not one this rule moves. A
	 * {@code @WrapMethod} stands at the start; whether it is a gate is asked of the method it binds ({@link #gates}).
	 */
	private static Boolean shape(MethodNode handler, AnnotationNode injector) {
		if (injector != null && WRAP_METHOD.equals(injector.desc)) {
			if (!wrapMethodEnabled() || MixinFit.groupOf(handler) != null
					|| MixinFit.stringList(MixinFit.value(injector, "method")).size() != 1) return null;
			return Boolean.TRUE;
		}
		if (injector == null || !INJECT.equals(injector.desc) || MixinFit.value(injector, "slice") != null
				|| MixinFit.value(injector, "locals") != null || MixinFit.groupOf(handler) != null) return null;
		List<AnnotationNode> points = MixinFit.atNodes(injector);
		if (points.isEmpty() || !points.stream().allMatch(MixinSplitBodyEdges::edge)) return null;
		boolean head = points.stream().allMatch(at -> "HEAD".equals(MixinFit.asString(MixinFit.value(at, "value"))));
		boolean end = points.stream().noneMatch(at -> "HEAD".equals(MixinFit.asString(MixinFit.value(at, "value"))));
		if (!head && !end) return null;    // both ends in one injector: no single piece carries them
		if (MixinFit.stringList(MixinFit.value(injector, "method")).size() != 1) return null;
		return head;
	}

	/** @param registered whether the pieces are a run the carrier registers ({@link #registered}) rather than a dispatcher's calls */
	private record Move(MethodNode named, List<MethodNode> pieces, MethodNode piece, boolean head, boolean registered) {
	}

	private static Move move(ClassNode mixin, MethodNode handler, AnnotationNode injector, ClassNode target, Ecosystem ecosystem,
			Splits splits, java.util.function.BiFunction<Ecosystem, String, ClassNode> references, boolean report) {
		boolean head = shape(handler, injector);
		MethodNode named = MixinTargetSelectors.one(handler, target);
		if (named == null || !Type.getReturnType(named.desc).equals(Type.VOID_TYPE)) return null;
		boolean gate = WRAP_METHOD.equals(injector.desc);
		if (gate ? !gates(handler, named) : !takesExactly(handler, named)) return null;
		List<MethodNode> pieces = pieces(target, named, ecosystem, references);
		if (pieces == null) return null;
		MethodNode last = pieces.getLast();
		if (!head && MixinFit.atNodes(injector).stream().anyMatch(at -> "TAIL".equals(MixinFit.asString(MixinFit.value(at, "value"))))
				&& !tailMatches(target, named, last, ecosystem, splits, references)) {
			if (report) ForbricLog.warn("[Forbric/Mixin] %s: %s's end of %s.%s%s is not moved to %s%s, the last piece the carrier split "
					+ "that body into: its native method returns early, and that piece's tail was not given the same early return",
					mixin.name.replace('/', '.'), handler.name, target.name.replace('/', '.'), named.name, named.desc, last.name, last.desc);
			return null;
		}
		return new Move(named, pieces, head ? pieces.getFirst() : last, head, CarrierHelpers.dispatchedHelpers(target, named) == null);
	}

	private static boolean edge(AnnotationNode at) {
		String value = MixinFit.asString(MixinFit.value(at, "value"));
		return value != null && Set.of("HEAD", "TAIL", "RETURN").contains(value) && MixinFit.value(at, "slice") == null
				&& MixinFit.value(at, "shift") == null && MixinFit.value(at, "by") == null
				&& (!"RETURN".equals(value) || !(MixinFit.value(at, "ordinal") instanceof Integer ordinal) || ordinal < 0);
	}

	/**
	 * The pieces of {@code named}, in its order, when it is a census-proven split nothing in the game calls and the
	 * game reaches every piece from one other method of the class, the same for all, in that order; else null.
	 */
	static List<MethodNode> pieces(ClassNode target, MethodNode named, Ecosystem ecosystem,
			java.util.function.BiFunction<Ecosystem, String, ClassNode> references) {
		List<MethodInsnNode> calls = CarrierHelpers.dispatchedHelpers(target, named);
		if (calls == null) return layersEnabled() ? registered(target, named, ecosystem, references) : null;
		if (calls.size() < 2) return null;
		ClassNode reference = references == null ? null : references.apply(ecosystem, target.name);
		MethodNode original = reference == null ? null : CarrierHelpers.declared(reference, named.name, named.desc);
		if (original == null || original.instructions == null) return null;
		List<MethodNode> pieces = new ArrayList<>();
		for (MethodInsnNode call : calls) {
			MethodNode piece = CarrierHelpers.declared(target, call.name, call.desc);
			if (piece == null || pieces.contains(piece)) return null;
			pieces.add(piece);
		}
		for (MethodNode piece : pieces) if (!carriesNativeWork(original, named, piece, pieces)) return null;
		if (MergedBaseUncalledMethods.neverRuns(target, named, ecosystem) == null) return null;
		MethodNode site = null;
		int previous = -1;
		for (MethodNode piece : pieces) {
			List<Reference> refs = references(target, piece, named);
			if (refs.size() != 1) return null;
			Reference ref = refs.getFirst();
			if (site != null && ref.method() != site) return null;
			site = ref.method();
			if (ref.index() <= previous) return null;
			previous = ref.index();
		}
		// …and that one place runs.
		if (site == null || MergedBaseUncalledMethods.neverRuns(target, site, ecosystem) != null) return null;
		return pieces;
	}

	/**
	 * Whether {@code piece} does work the native method did and its current dispatcher no longer does: some call or field
	 * access the native method makes exactly once, made exactly once in this piece and in no other piece or the dispatcher
	 * (the census's own rule for a {@code SPLIT} piece, carrier-helpers.txt, read here on the bytes at hand).
	 */
	private static boolean carriesNativeWork(MethodNode original, MethodNode dispatcher, MethodNode piece, List<MethodNode> pieces) {
		for (AbstractInsnNode insn : piece.instructions) {
			String member = CarrierHelpers.member(insn);
			if (member == null || CarrierHelpers.occurrences(piece, member) != 1 || CarrierHelpers.occurrences(original, member) != 1
					|| CarrierHelpers.occurrences(dispatcher, member) != 0) continue;
			boolean elsewhere = false;
			for (MethodNode other : pieces) if (other != piece && CarrierHelpers.occurrences(other, member) > 0) elsewhere = true;
			if (!elsewhere) return true;
		}
		return false;
	}

	/**
	 * The pieces of {@code named} when nothing in the game calls it, it is no dispatcher, and one place that runs registers
	 * its work, one after another, as methods of its shape (see the class comment); else null. The native method is the
	 * reference's, and the method in the class (a vanilla twin, say) is never read for work: it is the one that never runs.
	 */
	static List<MethodNode> registered(ClassNode target, MethodNode named, Ecosystem ecosystem,
			java.util.function.BiFunction<Ecosystem, String, ClassNode> references) {
		// First, as it is the cheap question and the answer for nearly every method an edge names: does it run?
		if (MergedBaseUncalledMethods.neverRuns(target, named, ecosystem) == null) return null;
		ClassNode reference = references == null ? null : references.apply(ecosystem, target.name);
		MethodNode original = reference == null ? null : CarrierHelpers.declared(reference, named.name, named.desc);
		if (original == null || original.instructions == null) return null;
		List<Work> work = work(target, original);
		if (work.size() < 2) return null;
		boolean isStatic = (named.access & Opcodes.ACC_STATIC) != 0;
		// Every other method of the native method's shape the class reaches from exactly one place, by that place.
		java.util.Map<MethodNode, List<Reference>> bySite = new java.util.LinkedHashMap<>();
		for (MethodNode method : target.methods) {
			if (method == named || !method.desc.equals(named.desc) || ((method.access & Opcodes.ACC_STATIC) != 0) != isStatic
					|| method.instructions == null || method.instructions.size() == 0) continue;
			List<Reference> refs = references(target, method, named);
			if (refs.size() != 1) continue;
			bySite.computeIfAbsent(refs.getFirst().method(), k -> new ArrayList<>()).add(new Reference(method, refs.getFirst().index()));
		}
		List<MethodNode> found = null;
		MethodNode site = null;
		for (java.util.Map.Entry<MethodNode, List<Reference>> registrations : bySite.entrySet()) {
			List<Reference> group = registrations.getValue();
			// A method that only forwards to another candidate of the same place (such as a COREMOD lambda invocation
			// thunk) stands for that candidate's reference (references() already walked through it), not a second layer.
			List<Reference> order = new ArrayList<>();
			for (Reference candidate : group) {
				boolean wrapper = false;
				for (Reference other : group) {
					if (other.method() != candidate.method() && forwards(target, candidate.method(), other.method())) {
						wrapper = true;
						break;
					}
				}
				if (!wrapper) order.add(candidate);
			}
			order.sort(java.util.Comparator.comparingInt(Reference::index));
			List<MethodNode> run = run(order, work);
			if (run == null) continue;
			if (found != null) return null;    // two places each register a run of its work: which one stands for it is a guess
			found = run;
			site = registrations.getKey();
		}
		// …and that one place runs.
		if (found == null || MergedBaseUncalledMethods.neverRuns(target, site, ecosystem) != null) return null;
		return found;
	}

	/**
	 * One thing the native method does exactly once: where in its body ({@code at}), and every member that does it in the
	 * current class — the call or field access itself; for a call to a method of the class that is now a pure dispatcher,
	 * also each of its pieces; for one to a stub forwarding to a wider overload, also that overload.
	 */
	private record Work(int at, List<String> members) {
	}

	private static List<Work> work(ClassNode target, MethodNode original) {
		List<Work> out = new ArrayList<>();
		int at = 0;
		for (AbstractInsnNode insn : original.instructions) {
			at++;
			String member = CarrierHelpers.member(insn);
			if (member == null || CarrierHelpers.occurrences(original, member) != 1) continue;
			List<String> members = new ArrayList<>(List.of(member));
			MethodNode here = insn instanceof MethodInsnNode call && call.owner.equals(target.name)
					? CarrierHelpers.declared(target, call.name, call.desc) : null;
			if (here != null) {
				List<MethodInsnNode> helpers = CarrierHelpers.dispatchedHelpers(target, here);
				if (helpers != null && helpers.size() >= 2) {
					for (MethodInsnNode helper : helpers) members.add(CarrierHelpers.member(helper));
				} else {
					MixinStubRebind.Delegation forward = MixinStubRebind.delegation(target, here);
					if (forward != null) members.add("L" + target.name + ";" + forward.delegate().name + forward.delegate().desc);
				}
			}
			out.add(new Work(at, List.copyOf(members)));
		}
		return out;
	}

	/**
	 * The pieces among {@code order}, the methods one place registers in the order it registers them: from the first that
	 * carries native work to the last, every one carrying some, at least two, the first carrying the native method's first
	 * {@link Work} and the last its last; else null.
	 */
	private static List<MethodNode> run(List<Reference> order, List<Work> work) {
		List<java.util.Set<Integer>> carried = new ArrayList<>();
		for (Reference registered : order) {
			java.util.Set<Integer> mine = new java.util.HashSet<>();
			for (Work w : work) {
				for (String member : w.members()) {
					if (CarrierHelpers.occurrences(registered.method(), member) != 1) continue;
					boolean elsewhere = false;
					for (Reference other : order) {
						if (other != registered && CarrierHelpers.occurrences(other.method(), member) > 0) elsewhere = true;
					}
					if (!elsewhere) mine.add(w.at());
				}
			}
			carried.add(mine);
		}
		int first = -1, last = -1;
		for (int i = 0; i < carried.size(); i++) {
			if (carried.get(i).isEmpty()) continue;
			if (first < 0) first = i;
			last = i;
		}
		if (first < 0 || last == first) return null;
		List<MethodNode> pieces = new ArrayList<>();
		for (int i = first; i <= last; i++) {
			if (carried.get(i).isEmpty()) return null;    // a method of the carrier's own between: where the body ends is a guess
			pieces.add(order.get(i).method());
		}
		if (!carried.get(first).contains(work.getFirst().at()) || !carried.get(last).contains(work.getLast().at())) return null;
		return pieces;
	}

	private record Reference(MethodNode method, int index) {
	}

	/** Every call of {@code piece}, or handle to it, in a method of {@code target} other than the piece and {@code skip}. */
	private static List<Reference> references(ClassNode target, MethodNode piece, MethodNode skip) {
		return references(target, piece, skip, new java.util.HashSet<>());
	}

	private static List<Reference> references(ClassNode target, MethodNode piece, MethodNode skip, java.util.Set<MethodNode> seen) {
		seen.add(piece);
		List<Reference> out = new ArrayList<>();
		for (MethodNode method : target.methods) {
			if (method == piece || method == skip || method.instructions == null) continue;
			int index = 0;
			for (AbstractInsnNode insn : method.instructions) {
				index++;
				if (insn instanceof MethodInsnNode call && call.owner.equals(target.name) && call.name.equals(piece.name)
						&& call.desc.equals(piece.desc)) out.add(new Reference(method, index));
				else if (insn instanceof InvokeDynamicInsnNode indy) {
					for (Object argument : indy.bsmArgs) {
						if (argument instanceof Handle h && h.getOwner().equals(target.name) && h.getName().equals(piece.name)
								&& h.getDesc().equals(piece.desc)) out.add(new Reference(method, index));
					}
				} else if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Handle h && h.getOwner().equals(target.name)
						&& h.getName().equals(piece.name) && h.getDesc().equals(piece.desc)) out.add(new Reference(method, index));
			}
		}
		// A method that does nothing but hand its own values to the piece — a lambda the carrier registers in its place, or a
		// thunk the kernel gave a method reference — stands for the place that references it, not for a second place.
		List<Reference> outer = new ArrayList<>();
		for (Reference ref : out) {
			if (!seen.contains(ref.method()) && forwards(target, ref.method(), piece)) {
				List<Reference> through = references(target, ref.method(), skip, seen);
				if (through.size() != 1) return out;
				outer.add(through.getFirst());
			} else {
				outer.add(ref);
			}
		}
		return outer;
	}

	/** Whether {@code method}'s whole body is loads of its own locals, the one call to {@code piece}, and a return. */
	private static boolean forwards(ClassNode target, MethodNode method, MethodNode piece) {
		if (method.instructions == null || (method.tryCatchBlocks != null && !method.tryCatchBlocks.isEmpty())) return false;
		boolean called = false;
		for (AbstractInsnNode insn : method.instructions) {
			int op = insn.getOpcode();
			if (op < 0) continue;
			if (called) return op >= Opcodes.IRETURN && op <= Opcodes.RETURN && nextReal(insn) == null;
			if (insn instanceof VarInsnNode load && op >= Opcodes.ILOAD && op <= Opcodes.ALOAD) continue;
			if (insn instanceof MethodInsnNode call && call.owner.equals(target.name) && call.name.equals(piece.name)
					&& call.desc.equals(piece.desc)) { called = true; continue; }
			return false;
		}
		return false;
	}

	private static AbstractInsnNode nextReal(AbstractInsnNode insn) {
		for (AbstractInsnNode next = insn.getNext(); next != null; next = next.getNext()) if (next.getOpcode() >= 0) return next;
		return null;
	}

	/**
	 * Whether a {@code TAIL} at the end of {@code last} runs exactly when one at the end of {@code named} runs natively:
	 * the native method has no early return, or {@code last}'s tail was split the way vanilla's was.
	 */
	private static boolean tailMatches(ClassNode target, MethodNode named, MethodNode last, Ecosystem ecosystem, Splits splits,
			java.util.function.BiFunction<Ecosystem, String, ClassNode> references) {
		ClassNode reference = references == null ? null : references.apply(ecosystem, target.name);
		MethodNode original = reference == null ? null : CarrierHelpers.declared(reference, named.name, named.desc);
		if (original == null) return false;
		int returns = 0;
		for (AbstractInsnNode insn : original.instructions) {
			int op = insn.getOpcode();
			if (op >= Opcodes.IRETURN && op <= Opcodes.RETURN) returns++;
		}
		if (returns <= 1) return true;
		return splits != null && splits.of(target.name, last.name, last.desc) != null;
	}

	/** The handler takes the method's arguments, then its {@code CallbackInfo}, and nothing else; no sugar. */
	static boolean takesExactly(MethodNode handler, MethodNode named) {
		Type[] wanted = Type.getArgumentTypes(handler.desc), arguments = Type.getArgumentTypes(named.desc);
		if (wanted.length != arguments.length + 1 || Type.getReturnType(handler.desc).getSort() != Type.VOID) return false;
		for (int i = 0; i < arguments.length; i++) if (!wanted[i].equals(arguments[i])) return false;
		if (!wanted[arguments.length].getDescriptor().equals("L" + CALLBACK_INFO + ";")) return false;
		if (((handler.access & Opcodes.ACC_STATIC) != 0) != ((named.access & Opcodes.ACC_STATIC) != 0)) return false;
		return withoutSugar(handler);
	}

	private static boolean withoutSugar(MethodNode handler) {
		for (List<AnnotationNode>[] all : List.of(handler.visibleParameterAnnotations == null ? new List[0] : handler.visibleParameterAnnotations,
				handler.invisibleParameterAnnotations == null ? new List[0] : handler.invisibleParameterAnnotations)) {
			for (List<AnnotationNode> sugar : all) if (sugar != null && !sugar.isEmpty()) return false;
		}
		return true;
	}

	/**
	 * Whether a {@code @WrapMethod} handler only decides whether {@code named} runs: it takes exactly the method's arguments
	 * and the {@code Operation}, no sugar, and returns nothing; it never writes a parameter; nothing in it jumps back and no
	 * handler covers anything; it loads the operation once, to call it with its own arguments in order; and after that call
	 * it drops the result and returns. The method's work then runs, or does not, after the handler returned, which nothing
	 * the handler does can tell apart from running inside the call.
	 */
	static boolean gates(MethodNode handler, MethodNode named) {
		Type[] wanted = Type.getArgumentTypes(handler.desc), arguments = Type.getArgumentTypes(named.desc);
		if (wanted.length != arguments.length + 1 || Type.getReturnType(handler.desc).getSort() != Type.VOID
				|| Type.getReturnType(named.desc).getSort() != Type.VOID) return false;
		for (int i = 0; i < arguments.length; i++) if (!wanted[i].equals(arguments[i])) return false;
		if (wanted[arguments.length].getSort() != Type.OBJECT || !wanted[arguments.length].getInternalName().equals(OPERATION)) return false;
		boolean isStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
		if (isStatic != ((named.access & Opcodes.ACC_STATIC) != 0) || !withoutSugar(handler)) return false;
		if (handler.instructions == null || handler.instructions.size() == 0
				|| handler.tryCatchBlocks != null && !handler.tryCatchBlocks.isEmpty()) return false;
		int[] slots = new int[arguments.length];
		int slot = isStatic ? 0 : 1;
		for (int i = 0; i < arguments.length; i++) { slots[i] = slot; slot += arguments[i].getSize(); }
		int operation = slot;
		AbstractInsnNode[] insns = handler.instructions.toArray();
		java.util.Map<LabelNode, Integer> positions = new java.util.HashMap<>();
		for (int i = 0; i < insns.length; i++) if (insns[i] instanceof LabelNode label) positions.put(label, i);
		VarInsnNode load = null;
		for (int i = 0; i < insns.length; i++) {
			AbstractInsnNode insn = insns[i];
			int op = insn.getOpcode();
			if (insn instanceof VarInsnNode var && op >= Opcodes.ISTORE && op <= Opcodes.ASTORE && var.var <= operation) return false;
			if (insn instanceof org.objectweb.asm.tree.IincInsnNode inc && inc.var <= operation) return false;
			if (op == Opcodes.RET) return false;
			for (LabelNode to : landings(insn)) if (positions.getOrDefault(to, -1) <= i) return false;    // a loop
			if (insn instanceof VarInsnNode var && op == Opcodes.ALOAD && var.var == operation) {
				if (load != null) return false;
				load = var;
			}
		}
		if (load == null) return false;
		// aload operation; push n; anewarray Object; then, for each argument i: dup; push i; load it (boxed); aastore; call
		AbstractInsnNode at = nextReal(load);
		if (constant(at) != arguments.length) return false;
		at = nextReal(at);
		if (!(at instanceof org.objectweb.asm.tree.TypeInsnNode array) || at.getOpcode() != Opcodes.ANEWARRAY || !array.desc.equals("java/lang/Object")) return false;
		for (int i = 0; i < arguments.length; i++) {
			at = nextReal(at);
			if (at == null || at.getOpcode() != Opcodes.DUP) return false;
			at = nextReal(at);
			if (constant(at) != i) return false;
			at = nextReal(at);
			if (!(at instanceof VarInsnNode value) || value.var != slots[i] || value.getOpcode() != arguments[i].getOpcode(Opcodes.ILOAD)) return false;
			if (arguments[i].getSort() != Type.OBJECT && arguments[i].getSort() != Type.ARRAY) {
				at = nextReal(at);
				if (!(at instanceof MethodInsnNode box) || box.getOpcode() != Opcodes.INVOKESTATIC || !box.name.equals("valueOf")
						|| !box.desc.equals("(" + arguments[i].getDescriptor() + ")L" + box.owner + ";")) return false;
			}
			at = nextReal(at);
			if (at == null || at.getOpcode() != Opcodes.AASTORE) return false;
		}
		at = nextReal(at);
		if (!(at instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKEINTERFACE || !call.owner.equals(OPERATION)
				|| !call.name.equals("call") || !call.desc.equals("([Ljava/lang/Object;)Ljava/lang/Object;")) return false;
		for (AbstractInsnNode insn : handler.instructions) {
			if (insn != call && insn instanceof MethodInsnNode other && other.owner.equals(OPERATION)) return false;
		}
		// …and after it, the result dropped and nothing but a way to the return.
		at = nextReal(call);
		if (at == null || at.getOpcode() != Opcodes.POP) return false;
		for (int steps = 0; steps < insns.length; steps++) {
			at = nextReal(at);
			if (at == null) return false;
			if (at.getOpcode() == Opcodes.RETURN) return true;
			if (at.getOpcode() != Opcodes.GOTO) return false;
			at = ((JumpInsnNode) at).label;
		}
		return false;
	}

	/** The int constant {@code insn} pushes, or -1. */
	private static int constant(AbstractInsnNode insn) {
		if (insn == null) return -1;
		int op = insn.getOpcode();
		if (op >= Opcodes.ICONST_0 && op <= Opcodes.ICONST_5) return op - Opcodes.ICONST_0;
		if (insn instanceof org.objectweb.asm.tree.IntInsnNode push && (op == Opcodes.BIPUSH || op == Opcodes.SIPUSH)) return push.operand;
		if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Integer value) return value;
		return -1;
	}

	/** Where {@code insn} can go besides the next instruction: a jump's or a switch's labels. */
	private static List<LabelNode> landings(AbstractInsnNode insn) {
		if (insn instanceof JumpInsnNode jump) return List.of(jump.label);
		if (insn instanceof org.objectweb.asm.tree.TableSwitchInsnNode table) {
			List<LabelNode> out = new ArrayList<>(table.labels);
			out.add(table.dflt);
			return out;
		}
		if (insn instanceof org.objectweb.asm.tree.LookupSwitchInsnNode lookup) {
			List<LabelNode> out = new ArrayList<>(lookup.labels);
			out.add(lookup.dflt);
			return out;
		}
		return List.of();
	}

	/** The descriptor of an {@code @Inject} handler of {@code named}: its arguments, then a {@code CallbackInfo}. */
	private static String callbackDesc(MethodNode named) {
		StringBuilder desc = new StringBuilder("(");
		for (Type argument : Type.getArgumentTypes(named.desc)) desc.append(argument.getDescriptor());
		return desc.append("L").append(CALLBACK_INFO).append(";)V").toString();
	}

	/**
	 * Moves the guest's handler body aside under a plain name, and puts a wrapper of the handler's name, with its annotation,
	 * in its place: it starts the run, calls the guest's body with the same values, and marks the run when the callback came
	 * back cancelled.
	 */
	private static String aside(ClassNode mixin, MethodNode handler, AnnotationNode injector, String key) {
		String inner = MixinHandlerShim.asideName(mixin.name, handler.name, INNER_SUFFIX);
		boolean isStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
		MethodNode outer = new MethodNode(Opcodes.ASM9, handler.access, handler.name, handler.desc, handler.signature,
				handler.exceptions == null ? null : handler.exceptions.toArray(String[]::new));
		outer.visibleAnnotations = handler.visibleAnnotations;
		outer.invisibleAnnotations = handler.invisibleAnnotations;
		Type[] arguments = Type.getArgumentTypes(handler.desc);
		outer.instructions.add(new LdcInsnNode(key));
		outer.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RUNS, "started", "(Ljava/lang/String;)V", false));
		int slot = isStatic ? 0 : 1;
		if (!isStatic) outer.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		int callback = -1;
		for (Type argument : arguments) {
			outer.instructions.add(new VarInsnNode(argument.getOpcode(Opcodes.ILOAD), slot));
			callback = slot;
			slot += argument.getSize();
		}
		outer.instructions.add(MixinHandlerShim.callOwn(mixin, isStatic, inner, handler.desc));
		LabelNode done = new LabelNode();
		outer.instructions.add(new VarInsnNode(Opcodes.ALOAD, callback));
		outer.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, CALLBACK_INFO, "isCancelled", "()Z", false));
		outer.instructions.add(new JumpInsnNode(Opcodes.IFEQ, done));
		outer.instructions.add(new LdcInsnNode(key));
		outer.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RUNS, "cancelled", "(Ljava/lang/String;)V", false));
		outer.instructions.add(done);
		outer.instructions.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
		outer.instructions.add(new InsnNode(Opcodes.RETURN));
		outer.maxStack = Math.max(slot, 1);
		outer.maxLocals = slot;
		handler.name = inner;
		handler.visibleAnnotations = without(handler.visibleAnnotations, injector);
		handler.invisibleAnnotations = without(handler.invisibleAnnotations, injector);
		handler.access = (handler.access & ~(Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PRIVATE;
		mixin.methods.add(mixin.methods.indexOf(handler), outer);
		return inner;
	}

	/**
	 * Moves a gate's handler body aside under a plain name, and puts in its place, under the handler's name, a cancellable
	 * {@code @Inject} at the start of {@code piece} taking the method's arguments and its callback: it starts the run, calls
	 * the guest's body with the same values and an operation that only notes that it was called, and when it was not, cancels
	 * the callback and marks the run.
	 */
	private static String gateAside(ClassNode mixin, MethodNode handler, AnnotationNode injector, MethodNode named, MethodNode piece,
			String key) {
		String inner = MixinHandlerShim.asideName(mixin.name, handler.name, INNER_SUFFIX);
		boolean isStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
		AnnotationNode inject = new AnnotationNode(INJECT);
		inject.values = new ArrayList<>();
		inject.values.add("method");
		inject.values.add(new ArrayList<>(List.of(piece.name + piece.desc)));
		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new ArrayList<>(List.of("value", "HEAD"));
		inject.values.add("at");
		inject.values.add(new ArrayList<>(List.of(at)));
		inject.values.add("cancellable");
		inject.values.add(Boolean.TRUE);
		Object require = MixinFit.value(injector, "require");
		if (require != null) { inject.values.add("require"); inject.values.add(require); }
		MethodNode outer = new MethodNode(Opcodes.ASM9, handler.access, handler.name, callbackDesc(named), null,
				handler.exceptions == null ? null : handler.exceptions.toArray(String[]::new));
		List<AnnotationNode> visible = new ArrayList<>(List.of(inject));
		List<AnnotationNode> others = without(handler.visibleAnnotations, injector);
		if (others != null) visible.addAll(others);
		outer.visibleAnnotations = visible;
		outer.invisibleAnnotations = without(handler.invisibleAnnotations, injector);
		Type[] arguments = Type.getArgumentTypes(named.desc);
		int slot = isStatic ? 0 : 1;
		for (Type argument : arguments) slot += argument.getSize();
		int callback = slot++;
		int proceeded = slot++;
		outer.instructions.add(new LdcInsnNode(key));
		outer.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RUNS, "started", "(Ljava/lang/String;)V", false));
		outer.instructions.add(new InsnNode(Opcodes.ICONST_1));
		outer.instructions.add(new org.objectweb.asm.tree.IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_BOOLEAN));
		outer.instructions.add(new VarInsnNode(Opcodes.ASTORE, proceeded));
		int loaded = isStatic ? 0 : 1;
		if (!isStatic) outer.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		for (Type argument : arguments) {
			outer.instructions.add(new VarInsnNode(argument.getOpcode(Opcodes.ILOAD), loaded));
			loaded += argument.getSize();
		}
		outer.instructions.add(new VarInsnNode(Opcodes.ALOAD, proceeded));
		outer.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, GATE_RUNTIME, "proceeds", "([Z)L" + OPERATION + ";", false));
		outer.instructions.add(MixinHandlerShim.callOwn(mixin, isStatic, inner, handler.desc));
		LabelNode done = new LabelNode();
		outer.instructions.add(new VarInsnNode(Opcodes.ALOAD, proceeded));
		outer.instructions.add(new InsnNode(Opcodes.ICONST_0));
		outer.instructions.add(new InsnNode(Opcodes.BALOAD));
		outer.instructions.add(new JumpInsnNode(Opcodes.IFNE, done));
		outer.instructions.add(new VarInsnNode(Opcodes.ALOAD, callback));
		outer.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, CALLBACK_INFO, "cancel", "()V", false));
		outer.instructions.add(new LdcInsnNode(key));
		outer.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RUNS, "cancelled", "(Ljava/lang/String;)V", false));
		outer.instructions.add(done);
		outer.instructions.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
		outer.instructions.add(new InsnNode(Opcodes.RETURN));
		outer.maxStack = Math.max(loaded + 1, 3);
		outer.maxLocals = slot;
		handler.name = inner;
		handler.visibleAnnotations = without(handler.visibleAnnotations, injector);
		handler.invisibleAnnotations = without(handler.invisibleAnnotations, injector);
		handler.access = (handler.access & ~(Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PRIVATE;
		mixin.methods.add(mixin.methods.indexOf(handler), outer);
		return inner;
	}

	private static List<AnnotationNode> without(List<AnnotationNode> annotations, AnnotationNode injector) {
		if (annotations == null) return null;
		List<AnnotationNode> kept = new ArrayList<>(annotations);
		kept.remove(injector);
		return kept;
	}

	/**
	 * A cancellable {@code @Inject} at the start of the later piece {@code index}, which cancels it while the run it belongs
	 * to was cancelled at its start. Takes the piece's arguments and callback ({@code desc}), as the guest's own handler does, or
	 * as the start a gate became does.
	 */
	private static MethodNode guard(ClassNode mixin, MethodNode handler, String written, String desc, AnnotationNode injector,
			MethodNode piece, int index, String key) {
		boolean isStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
		AnnotationNode inject = new AnnotationNode(INJECT);
		inject.values = new ArrayList<>();
		inject.values.add("method");
		inject.values.add(new ArrayList<>(List.of(piece.name + piece.desc)));
		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new ArrayList<>(List.of("value", "HEAD"));
		inject.values.add("at");
		inject.values.add(new ArrayList<>(List.of(at)));
		inject.values.add("cancellable");
		inject.values.add(Boolean.TRUE);
		Object require = MixinFit.value(injector, "require");
		if (require != null) { inject.values.add("require"); inject.values.add(require); }
		MethodNode guard = new MethodNode(Opcodes.ASM9, Opcodes.ACC_PRIVATE | (isStatic ? Opcodes.ACC_STATIC : 0),
				written + GUARD_SUFFIX + index, desc, null, null);
		guard.visibleAnnotations = new ArrayList<>(List.of(inject));
		int slot = isStatic ? 0 : 1;
		int callback = -1;
		for (Type argument : Type.getArgumentTypes(desc)) { callback = slot; slot += argument.getSize(); }
		LabelNode done = new LabelNode();
		guard.instructions.add(new LdcInsnNode(key));
		guard.instructions.add(new LdcInsnNode(index));
		guard.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RUNS, "skips", "(Ljava/lang/String;I)Z", false));
		guard.instructions.add(new JumpInsnNode(Opcodes.IFEQ, done));
		guard.instructions.add(new VarInsnNode(Opcodes.ALOAD, callback));
		guard.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, CALLBACK_INFO, "cancel", "()V", false));
		guard.instructions.add(done);
		guard.instructions.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
		guard.instructions.add(new InsnNode(Opcodes.RETURN));
		guard.maxStack = 2;
		guard.maxLocals = slot;
		return guard;
	}
}
