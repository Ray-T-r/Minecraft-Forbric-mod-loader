/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceValue;

import net.forbric.api.Ecosystem;
import net.forbric.kernel.classloading.DelegationPolicy;
import net.forbric.kernel.util.Caught;

/**
 * Diagnostic-only structural evidence for a {@code @WrapOperation} attached solely to an uncalled vanilla twin method
 * whose guarded guest-interface answer is already dispatched natively through a virtual hook on a live sibling method's
 * identical branch.
 *
 * <p>Never alters weaving and never promotes a finding to {@code RESOLVED}: it only appends evidence explaining which
 * native virtual override covers the guarded answer and what parts of the handler are not carried.
 */
final class NativeHookOverrides {
	private static final String WRAP_OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
	private static final String OPERATION_DESC = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";
	private static final String OPERATION_OWNER = "com/llamalad7/mixinextras/injector/wrapoperation/Operation";

	private record Remembered(String mixinInternal, MethodNode handler) { }

	private static final Map<String, Remembered> REMEMBERED = new ConcurrentHashMap<>();
	private static volatile Function<String, byte[]> testResolver;
	private static volatile Predicate<String> testGameClass;

	private NativeHookOverrides() { }

	static void reset() {
		REMEMBERED.clear();
	}

	/** Test seam for {@link FinalMixinApplications#observe} when no loader service is bound. */
	static void classResolverForTest(Function<String, byte[]> resolver, Predicate<String> gameClass) {
		testResolver = resolver;
		testGameClass = gameClass;
	}

	/** Snapshots every {@code @WrapOperation} handler of {@code mixin} before Mixin strips its injector annotations. */
	static void remember(ClassNode mixin) {
		if (mixin == null || mixin.methods == null) return;
		String prefix = mixin.name.replace('/', '.') + "#";
		REMEMBERED.keySet().removeIf(k -> k.startsWith(prefix));
		for (MethodNode m : mixin.methods) {
			AnnotationNode injector = MixinFit.injectorOf(m);
			if (injector == null || !WRAP_OPERATION.equals(injector.desc)) continue;
			MethodNode copy = new MethodNode(Opcodes.ASM9, m.access, m.name, m.desc, m.signature,
					m.exceptions == null ? null : m.exceptions.toArray(String[]::new));
			m.accept(copy);
			REMEMBERED.put(prefix + m.name + m.desc, new Remembered(mixin.name, copy));
		}
	}

	/** Preflight entry point for {@link MixinFit}: evaluates directly from the mixin and pre-Mixin target bytes. */
	static String evidence(ClassNode mixin, MethodNode handler, ClassNode target, MethodNode deadHost,
			Ecosystem ecosystem, Function<String, byte[]> resolver, Predicate<String> isGameClass) {
		if (mixin == null || handler == null || target == null || deadHost == null || ecosystem == null
				|| resolver == null || isGameClass == null) return null;
		return evaluate(mixin.name, handler, target, deadHost, null, ecosystem, resolver, isGameClass);
	}

	/** Final-class entry point for {@link FinalMixinApplications}: uses remembered handler and pre-Mixin target when available. */
	static String evidence(String dottedMixin, String handlerName, String handlerDesc, ClassNode finalTarget,
			MethodNode deadHost, MethodNode mergedHandler, Ecosystem ecosystem) {
		if (dottedMixin == null || handlerName == null || handlerDesc == null || finalTarget == null
				|| deadHost == null || ecosystem == null) return null;
		Remembered remembered = REMEMBERED.get(dottedMixin.replace('/', '.') + "#" + handlerName + handlerDesc);
		if (remembered == null) return null;
		Function<String, byte[]> resolver = testResolver != null ? testResolver : ForbricMixinService.adapterResource();
		Predicate<String> isGame = testGameClass != null ? testGameClass : DelegationPolicy::alwaysGame;
		if (resolver == null) return null;

		ClassNode preMixin = NativeGameReferences.current(finalTarget.name);
		ClassNode target = preMixin != null ? preMixin : finalTarget;
		MethodNode host = findDeclared(target, deadHost.name, deadHost.desc);
		if (host == null) {
			target = finalTarget;
			host = deadHost;
		}
		return evaluate(remembered.mixinInternal(), remembered.handler(), target, host,
				target == finalTarget ? mergedHandler : null, ecosystem, resolver, isGame);
	}

	private static String evaluate(String mixinInternal, MethodNode handler, ClassNode target, MethodNode deadHost,
			MethodNode mergedFallback, Ecosystem ecosystem, Function<String, byte[]> resolver, Predicate<String> isGameClass) {
		// Condition (1): deadHost is an uncalled method with at least one live sibling S called by its native callers.
		MergedBaseUncalledMethods.Row row = MergedBaseUncalledMethods.find(target.name, deadHost.name + deadHost.desc, ecosystem);
		if (row == null) return null;
		List<MethodNode> liveSiblings = liveSiblings(target, deadHost, ecosystem, row.callers(), resolver);
		if (liveSiblings.isEmpty()) return null;

		// Condition (2) & (3): handler is a @WrapOperation with single @At(INVOKE), returning original everywhere outside
		// an `instanceof G` guard on getter(receiver), where G is a non-game interface and guarded calls are abstract on G.
		GuardedHandler parsed = analyzeHandler(mixinInternal, handler, resolver, isGameClass);
		if (parsed == null) return null;

		// Condition (4): deadHost's wrapped call decides a branch whose decided block matches a branch in a live sibling S
		// decided by calling T.m (directly or through a single-forwarding wrapper), where T is non-final, T.m is non-final,
		// and G declares an abstract method with the same name and descriptor as T.m.
		List<List<AbstractInsnNode>> deadBlocks = decidedBlocksOfWrappedCall(target.name, deadHost, parsed.wrapped(), mergedFallback);
		if (deadBlocks.isEmpty()) return null;

		ClassNode tNode = loadClass(parsed.getterReturnType(), resolver);
		if (tNode == null || (tNode.access & Opcodes.ACC_FINAL) != 0) return null;

		for (MethodNode sibling : liveSiblings) {
			MethodInsnNode matched = findMatchingHookCall(target.name, sibling, deadBlocks, parsed.getter(),
					parsed.getterReturnType(), resolver);
			if (matched == null) continue;
			if (!isOverridableOn(tNode, matched.name, matched.desc, resolver)) continue;
			if (!parsed.guardedCalls().contains(matched.name + matched.desc)) continue;

			String g = parsed.guestInterface();
			String t = parsed.getterReturnType();
			String sig = matched.name + matched.desc;
			List<String> notCarried = new ArrayList<>();
			for (String called : parsed.guardedCalls()) {
				if (called.equals(sig)) continue;
				String nameOnly = called.substring(0, called.indexOf('('));
				if (!notCarried.contains(nameOnly)) notCarried.add(nameOnly);
			}
			notCarried.add("the original value");
			return "its guarded answer " + g + "#" + sig + " is asked natively: every " + g + " that is a " + t
					+ " overrides " + t + "#" + sig + " (same name and descriptor); not carried: "
					+ String.join(", ", notCarried);
		}
		return null;
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Condition (1): live sibling methods called by native callers

	private static List<MethodNode> liveSiblings(ClassNode target, MethodNode deadHost, Ecosystem ecosystem,
			List<String> nativeCallers, Function<String, byte[]> resolver) {
		if (target.methods == null) return List.of();
		Type expectedRet = Type.getReturnType(deadHost.desc);
		int expectedStatic = deadHost.access & Opcodes.ACC_STATIC;
		List<MethodNode> candidates = new ArrayList<>();
		for (MethodNode m : target.methods) {
			if (m == deadHost || !m.name.equals(deadHost.name) || m.desc.equals(deadHost.desc)) continue;
			if ((m.access & Opcodes.ACC_STATIC) != expectedStatic) continue;
			if (!Type.getReturnType(m.desc).equals(expectedRet)) continue;
			if (m.instructions == null || m.instructions.size() == 0) continue;
			if (MergedBaseUncalledMethods.neverRuns(target, m, ecosystem) != null) continue;
			if (calledByNativeCallers(target, deadHost, m, nativeCallers, resolver)) candidates.add(m);
		}
		return candidates;
	}

	private static boolean calledByNativeCallers(ClassNode target, MethodNode deadHost, MethodNode sibling, List<String> callers,
			Function<String, byte[]> resolver) {
		boolean isStatic = (sibling.access & Opcodes.ACC_STATIC) != 0;
		Set<String> checkedOwners = new HashSet<>();
		for (String caller : callers) {
			int hash = caller.indexOf('#');
			if (hash <= 0) continue;
			String callerOwner = caller.substring(0, hash);
			if (!checkedOwners.add(callerOwner)) continue;
			ClassNode ownerNode = callerOwner.equals(target.name) ? target : loadClass(callerOwner, resolver);
			if (ownerNode == null || ownerNode.methods == null) continue;
			for (MethodNode m : ownerNode.methods) {
				if (m == sibling || m == deadHost || m.instructions == null) continue;
				for (AbstractInsnNode insn : m.instructions) {
					if (insn instanceof MethodInsnNode call
							&& call.name.equals(sibling.name) && call.desc.equals(sibling.desc)
							&& (call.getOpcode() == Opcodes.INVOKESTATIC) == isStatic
							&& ownerMatchesTarget(call.owner, target.name, resolver)) {
						return true;
					}
				}
			}
		}
		return false;
	}

	private static boolean ownerMatchesTarget(String callOwner, String targetOwner, Function<String, byte[]> resolver) {
		if (targetOwner.equals(callOwner)) return true;
		Set<String> seen = new HashSet<>();
		ArrayDeque<String> queue = new ArrayDeque<>();
		queue.add(callOwner);
		while (!queue.isEmpty()) {
			String cur = queue.pop();
			if (cur == null || !seen.add(cur)) continue;
			ClassNode node = loadClass(cur, resolver);
			if (node == null) continue;
			if (targetOwner.equals(node.superName)) return true;
			if (node.superName != null && !"java/lang/Object".equals(node.superName)) queue.add(node.superName);
			if (node.interfaces != null) {
				for (String itf : node.interfaces) {
					if (targetOwner.equals(itf)) return true;
					queue.add(itf);
				}
			}
		}
		return false;
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Conditions (2) & (3): handler flow and guest interface guard analysis

	private record GuardedHandler(MixinFit.Member wrapped, MethodInsnNode getter, String getterReturnType,
			String guestInterface, Set<String> guardedCalls) { }

	private static GuardedHandler analyzeHandler(String mixinInternal, MethodNode handler,
			Function<String, byte[]> resolver, Predicate<String> isGameClass) {
		AnnotationNode injector = MixinFit.injectorOf(handler);
		if (injector == null || !WRAP_OPERATION.equals(injector.desc) || MixinFit.value(injector, "slice") != null) return null;
		List<AnnotationNode> ats = MixinFit.atNodes(injector);
		if (ats.size() != 1) return null;
		AnnotationNode at = ats.getFirst();
		if (!"INVOKE".equals(MixinFit.asString(MixinFit.value(at, "value"))) || MixinFit.value(at, "slice") != null) return null;
		MixinFit.Member wrapped = MixinFit.parseMember(MixinFit.asString(MixinFit.value(at, "target")));
		if (wrapped == null || wrapped.owner() == null || wrapped.desc() == null || !wrapped.desc().startsWith("(")) return null;

		Type[] params = Type.getArgumentTypes(handler.desc);
		int opIndex = -1;
		for (int i = 0; i < params.length; i++) {
			if (OPERATION_DESC.equals(params[i].getDescriptor())) { opIndex = i; break; }
		}
		if (opIndex <= 0) return null; // need at least a receiver parameter before Operation
		if (params[0].getSort() != Type.OBJECT) return null;

		int receiverSlot = (handler.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
		int opSlot = receiverSlot;
		for (int i = 0; i < opIndex; i++) opSlot += params[i].getSize();

		if (handler.tryCatchBlocks != null && !handler.tryCatchBlocks.isEmpty()) return null;
		HandlerFlow flow = HandlerFlow.of(mixinInternal, handler);
		if (flow == null || !flow.acyclic() || !flow.returnsAValue()) return null;

		// Refuse side-effecting writes / throws / monitors anywhere in the handler.
		for (AbstractInsnNode insn : handler.instructions) {
			int op = insn.getOpcode();
			if (op == Opcodes.PUTFIELD || op == Opcodes.PUTSTATIC || op == Opcodes.ATHROW
					|| op == Opcodes.MONITORENTER || op == Opcodes.MONITOREXIT
					|| (op >= Opcodes.IASTORE && op <= Opcodes.SASTORE && op != Opcodes.AASTORE)) {
				return null;
			}
		}

		// Single Operation.call([Ljava/lang/Object;)Ljava/lang/Object; on opSlot.
		List<MethodInsnNode> opCalls = flow.calls(c -> c.owner.equals(OPERATION_OWNER) && c.name.equals("call")
				&& c.desc.equals("([Ljava/lang/Object;)Ljava/lang/Object;"));
		if (opCalls.size() != 1) return null;
		MethodInsnNode opCall = opCalls.getFirst();
		if (!HandlerFlow.onlyParameter(flow.argument(opCall, 0), opSlot)) return null;

		// Find `instanceof G` on getter(receiver) where G is a non-game interface.
		for (int i = 0; i < handler.instructions.size(); i++) {
			AbstractInsnNode insn = handler.instructions.get(i);
			if (!(insn instanceof TypeInsnNode check) || check.getOpcode() != Opcodes.INSTANCEOF) continue;
			String guest = check.desc;
			if (isGameClass.test(guest.replace('/', '.'))) continue;
			ClassNode guestNode = loadClass(guest, resolver);
			if (guestNode == null || (guestNode.access & Opcodes.ACC_INTERFACE) == 0) continue;

			AbstractInsnNode origin = HandlerFlow.only(flow.operand(check, 0, 1));
			if (!(origin instanceof MethodInsnNode getter) || getter.getOpcode() == Opcodes.INVOKESTATIC) continue;
			if (Type.getArgumentTypes(getter.desc).length != 0) continue;
			Type getterRet = Type.getReturnType(getter.desc);
			if (getterRet.getSort() != Type.OBJECT) continue;
			if (!HandlerFlow.onlyParameter(flow.argument(getter, 0), receiverSlot)) continue;

			JumpInsnNode guardBranch = branchTesting(handler, flow, check);
			if (guardBranch == null) continue;
			int branchIndex = handler.instructions.indexOf(guardBranch);
			int labelIndex = handler.instructions.indexOf(guardBranch.label);
			int guardedStart = guardBranch.getOpcode() == Opcodes.IFEQ ? branchIndex + 1 : labelIndex;
			if (guardedStart < 0 || guardedStart >= handler.instructions.size()) continue;

			// Every return reachable without taking guardedStart must return ONLY opCall.
			if (!unguardedReturnsOnlyOriginal(flow, guardedStart, opCall)) continue;

			// Every interface call on G on the guarded path must have receiver = getter and be abstract on G.
			Set<String> guardedCalls = guardedAbstractCalls(flow, guardedStart, guest, guestNode, getter);
			if (guardedCalls == null || guardedCalls.isEmpty()) continue;

			return new GuardedHandler(wrapped, getter, getterRet.getInternalName(), guest, guardedCalls);
		}
		return null;
	}

	private static JumpInsnNode branchTesting(MethodNode method, HandlerFlow flow, TypeInsnNode check) {
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof JumpInsnNode jump
					&& (jump.getOpcode() == Opcodes.IFEQ || jump.getOpcode() == Opcodes.IFNE)
					&& HandlerFlow.only(flow.operand(jump, 0, 1)) == check) {
				return jump;
			}
		}
		return null;
	}

	private static boolean unguardedReturnsOnlyOriginal(HandlerFlow flow, int guardedStart, MethodInsnNode opCall) {
		boolean[] visited = new boolean[flow.method.instructions.size()];
		ArrayDeque<Integer> work = new ArrayDeque<>();
		work.add(0);
		boolean sawUnguardedReturn = false;
		while (!work.isEmpty()) {
			int i = work.pop();
			if (i < 0 || i >= visited.length || i == guardedStart || visited[i]) continue;
			visited[i] = true;
			AbstractInsnNode insn = flow.method.instructions.get(i);
			int op = insn.getOpcode();
			if (op >= Opcodes.IRETURN && op <= Opcodes.ARETURN) {
				Frame<SourceValue> frame = flow.frames[i];
				if (frame == null || frame.getStackSize() < 1) return false;
				Set<AbstractInsnNode> origins = flow.origins(frame.getStack(frame.getStackSize() - 1));
				if (origins.size() != 1 || origins.iterator().next() != opCall) return false;
				sawUnguardedReturn = true;
			} else {
				work.addAll(flow.successors(i));
			}
		}
		return sawUnguardedReturn;
	}

	private static Set<String> guardedAbstractCalls(HandlerFlow flow, int guardedStart, String guest,
			ClassNode guestNode, MethodInsnNode getter) {
		Set<AbstractInsnNode> unguardedReachable = reachable(flow, 0, guardedStart);
		Set<AbstractInsnNode> guardedReachable = reachable(flow, guardedStart, -1);
		Set<String> calls = new LinkedHashSet<>();
		for (AbstractInsnNode insn : flow.method.instructions) {
			if (!(insn instanceof MethodInsnNode call) || !call.owner.equals(guest)) continue;
			if (!guardedReachable.contains(call) || unguardedReachable.contains(call)) return null;
			if (call.getOpcode() != Opcodes.INVOKEINTERFACE) return null;
			if (HandlerFlow.only(flow.argument(call, 0)) != getter) return null;
			MethodNode declared = findDeclared(guestNode, call.name, call.desc);
			if (declared == null || (declared.access & Opcodes.ACC_ABSTRACT) == 0) return null;
			calls.add(call.name + call.desc);
		}
		return calls;
	}

	private static Set<AbstractInsnNode> reachable(HandlerFlow flow, int start, int avoidIndex) {
		Set<AbstractInsnNode> out = Collections.newSetFromMap(new IdentityHashMap<>());
		boolean[] seen = new boolean[flow.method.instructions.size()];
		ArrayDeque<Integer> work = new ArrayDeque<>();
		work.add(start);
		while (!work.isEmpty()) {
			int i = work.pop();
			if (i < 0 || i >= seen.length || i == avoidIndex || seen[i]) continue;
			seen[i] = true;
			out.add(flow.method.instructions.get(i));
			work.addAll(flow.successors(i));
		}
		return out;
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Condition (4): matching decided branch and single-forwarding hook resolution

	private static List<List<AbstractInsnNode>> decidedBlocksOfWrappedCall(String owner, MethodNode deadHost,
			MixinFit.Member wrapped, MethodNode mergedFallback) {
		HandlerFlow flow = HandlerFlow.of(owner, deadHost);
		if (flow == null) return List.of();
		List<MethodInsnNode> sites = new ArrayList<>();
		for (AbstractInsnNode insn : deadHost.instructions) {
			if (insn instanceof MethodInsnNode call) {
				boolean direct = call.owner.equals(wrapped.owner()) && call.name.equals(wrapped.name()) && call.desc.equals(wrapped.desc());
				boolean merged = mergedFallback != null && call.owner.equals(owner)
						&& call.name.equals(mergedFallback.name) && call.desc.equals(mergedFallback.desc);
				if (direct || merged) sites.add(call);
			}
		}
		if (sites.size() != 1) return List.of();
		MethodInsnNode site = sites.getFirst();

		// Follow data flow through unboxing/conversion calls (e.g., Integer.intValue()) to the conditional branch.
		Set<AbstractInsnNode> derived = Collections.newSetFromMap(new IdentityHashMap<>());
		derived.add(site);
		boolean changed = true;
		while (changed) {
			changed = false;
			for (AbstractInsnNode insn : deadHost.instructions) {
				if (insn instanceof MethodInsnNode call && !derived.contains(call)
						&& isPureUnboxing(call) && derived.contains(HandlerFlow.only(flow.argument(call, 0)))) {
					derived.add(call);
					changed = true;
				}
			}
		}
		List<List<AbstractInsnNode>> blocks = new ArrayList<>();
		for (AbstractInsnNode insn : deadHost.instructions) {
			if (!(insn instanceof JumpInsnNode jump) || jump.getOpcode() == Opcodes.GOTO) continue;
			int operands = branchOperands(jump.getOpcode());
			boolean usesDerived = false;
			for (int k = 0; k < operands; k++) {
				for (AbstractInsnNode orig : flow.operand(jump, k, operands)) {
					if (derived.contains(orig)) { usesDerived = true; break; }
				}
			}
			if (usesDerived) blocks.addAll(decidedBlocks(deadHost, jump));
		}
		return blocks;
	}

	private static MethodInsnNode findMatchingHookCall(String owner, MethodNode sibling,
			List<List<AbstractInsnNode>> deadBlocks, MethodInsnNode getter, String tOwner,
			Function<String, byte[]> resolver) {
		HandlerFlow flow = HandlerFlow.of(owner, sibling);
		if (flow == null) return null;
		for (AbstractInsnNode insn : sibling.instructions) {
			if (!(insn instanceof JumpInsnNode jump) || jump.getOpcode() == Opcodes.GOTO) continue;
			int operands = branchOperands(jump.getOpcode());
			if (operands != 1) continue;
			List<List<AbstractInsnNode>> siblingBlocks = decidedBlocks(sibling, jump);
			if (!anyBlockMatches(deadBlocks, siblingBlocks)) continue;
			AbstractInsnNode cond = HandlerFlow.only(flow.operand(jump, 0, 1));
			if (!(cond instanceof MethodInsnNode call)) continue;
			MethodInsnNode resolved = resolveToTargetTypeMethod(call, getter, tOwner, resolver);
			if (resolved != null) return resolved;
		}
		return null;
	}

	/**
	 * Resolves {@code call} to an instance invocation on {@code tOwner}: either directly, or through a single-forwarding
	 * method (such as an extension interface default like {@code IBlockStateExtension.isFertile} → {@code Block.isFertile})
	 * that obtains the {@code tOwner} receiver via {@code getter} and returns that call's answer directly.
	 */
	private static MethodInsnNode resolveToTargetTypeMethod(MethodInsnNode call, MethodInsnNode getter,
			String tOwner, Function<String, byte[]> resolver) {
		if (call.getOpcode() == Opcodes.INVOKESTATIC) return null;
		if (call.owner.equals(tOwner)) return call;
		ClassNode ownerNode = loadClass(call.owner, resolver);
		if (ownerNode == null) return null;
		MethodOwner impl = findMethodWithCode(ownerNode, call.name, call.desc, resolver);
		if (impl == null || (impl.method().access & Opcodes.ACC_STATIC) != 0) return null;
		MethodNode body = impl.method();
		if (body.tryCatchBlocks != null && !body.tryCatchBlocks.isEmpty()) return null;
		HandlerFlow flow = HandlerFlow.of(impl.owner().name, body);
		if (flow == null || !flow.acyclic()) return null;

		// Single returned call targeting tOwner, with no side effects and no branches.
		for (AbstractInsnNode insn : body.instructions) {
			int op = insn.getOpcode();
			if (insn instanceof JumpInsnNode || op == Opcodes.PUTFIELD || op == Opcodes.PUTSTATIC || op == Opcodes.ATHROW) {
				return null;
			}
		}
		Set<AbstractInsnNode> returned = flow.returned();
		if (returned.size() != 1) return null;
		AbstractInsnNode ret = returned.iterator().next();
		if (!(ret instanceof MethodInsnNode forwarded) || forwarded.getOpcode() == Opcodes.INVOKESTATIC) return null;
		if (!forwarded.owner.equals(tOwner)) return null;

		// The receiver of `forwarded` must come from `getter` invoked on `this` (or via a 0-arg `self()` on `this`).
		AbstractInsnNode recvOrigin = HandlerFlow.only(flow.argument(forwarded, 0));
		if (!(recvOrigin instanceof MethodInsnNode recvCall) || !recvCall.name.equals(getter.name) || !recvCall.desc.equals(getter.desc)) {
			return null;
		}
		AbstractInsnNode getterRecv = HandlerFlow.only(flow.argument(recvCall, 0));
		if (HandlerFlow.isParameter(getterRecv, 0)) return forwarded;
		if (getterRecv instanceof MethodInsnNode selfCall && selfCall.getOpcode() != Opcodes.INVOKESTATIC
				&& Type.getArgumentTypes(selfCall.desc).length == 0
				&& HandlerFlow.onlyParameter(flow.argument(selfCall, 0), 0)) {
			return forwarded;
		}
		return null;
	}

	/** Whether {@code tNode} (or a supertype/interface) declares {@code name+desc} non-final, non-static, non-private. */
	private static boolean isOverridableOn(ClassNode tNode, String name, String desc, Function<String, byte[]> resolver) {
		MethodOwner found = findMethodInHierarchy(tNode, name, desc, resolver, new HashSet<>());
		if (found == null) return false;
		return (found.method().access & (Opcodes.ACC_FINAL | Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0;
	}

	private record MethodOwner(ClassNode owner, MethodNode method) { }

	private static MethodOwner findMethodWithCode(ClassNode start, String name, String desc, Function<String, byte[]> resolver) {
		MethodOwner found = findMethodInHierarchy(start, name, desc, resolver, new HashSet<>());
		return found != null && found.method().instructions != null && found.method().instructions.size() > 0 ? found : null;
	}

	private static MethodOwner findMethodInHierarchy(ClassNode node, String name, String desc,
			Function<String, byte[]> resolver, Set<String> seen) {
		if (node == null || !seen.add(node.name)) return null;
		MethodNode declared = findDeclared(node, name, desc);
		if (declared != null && (declared.access & Opcodes.ACC_ABSTRACT) == 0) return new MethodOwner(node, declared);
		if (node.superName != null && !"java/lang/Object".equals(node.superName)) {
			MethodOwner sup = findMethodInHierarchy(loadClass(node.superName, resolver), name, desc, resolver, seen);
			if (sup != null) return sup;
		}
		if (node.interfaces != null) {
			for (String itf : node.interfaces) {
				MethodOwner fromItf = findMethodInHierarchy(loadClass(itf, resolver), name, desc, resolver, seen);
				if (fromItf != null) return fromItf;
			}
		}
		return declared != null ? new MethodOwner(node, declared) : null;
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Basic-block extraction and structural equality (up to bijective local-slot renaming)

	private static List<List<AbstractInsnNode>> decidedBlocks(MethodNode method, JumpInsnNode branch) {
		List<List<AbstractInsnNode>> out = new ArrayList<>();
		List<AbstractInsnNode> fall = straightBlock(branch.getNext(), branch.label);
		if (!fall.isEmpty()) out.add(fall);
		// If the branch does not merely skip fallthrough (e.g., if-else), also consider the taken block.
		AbstractInsnNode lastFall = fall.isEmpty() ? null : fall.getLast();
		if (lastFall != null && HandlerFlow.ends(lastFall)) {
			List<AbstractInsnNode> taken = straightBlock(branch.label.getNext(), null);
			if (!taken.isEmpty()) out.add(taken);
		}
		return out;
	}

	private static List<AbstractInsnNode> straightBlock(AbstractInsnNode start, LabelNode stopAt) {
		List<AbstractInsnNode> out = new ArrayList<>();
		for (AbstractInsnNode cur = start; cur != null && cur != stopAt; cur = cur.getNext()) {
			if (cur.getOpcode() < 0) continue;
			if (cur instanceof JumpInsnNode) break;
			out.add(cur);
			int op = cur.getOpcode();
			if ((op >= Opcodes.IRETURN && op <= Opcodes.RETURN) || op == Opcodes.ATHROW) break;
		}
		return out;
	}

	private static boolean anyBlockMatches(List<List<AbstractInsnNode>> lefts, List<List<AbstractInsnNode>> rights) {
		for (List<AbstractInsnNode> l : lefts) {
			for (List<AbstractInsnNode> r : rights) {
				if (sameBlock(l, r)) return true;
			}
		}
		return false;
	}

	/** Instruction-for-instruction equality of two straight blocks, allowing a consistent 1-to-1 local-slot shift. */
	private static boolean sameBlock(List<AbstractInsnNode> a, List<AbstractInsnNode> b) {
		if (a.isEmpty() || a.size() != b.size()) return false;
		Map<Integer, Integer> aToB = new HashMap<>();
		Map<Integer, Integer> bToA = new HashMap<>();
		for (int i = 0; i < a.size(); i++) {
			AbstractInsnNode x = a.get(i), y = b.get(i);
			if (x.getOpcode() != y.getOpcode() || x.getType() != y.getType()) return false;
			if (x instanceof VarInsnNode p && y instanceof VarInsnNode q) {
				if (!bindSlot(aToB, bToA, p.var, q.var)) return false;
			} else if (x instanceof IincInsnNode p && y instanceof IincInsnNode q) {
				if (p.incr != q.incr || !bindSlot(aToB, bToA, p.var, q.var)) return false;
			} else if (x instanceof IntInsnNode p && y instanceof IntInsnNode q) {
				if (p.operand != q.operand) return false;
			} else if (x instanceof LdcInsnNode p && y instanceof LdcInsnNode q) {
				if (!Objects.equals(p.cst, q.cst)) return false;
			} else if (x instanceof MethodInsnNode p && y instanceof MethodInsnNode q) {
				if (!p.owner.equals(q.owner) || !p.name.equals(q.name) || !p.desc.equals(q.desc) || p.itf != q.itf) return false;
			} else if (x instanceof FieldInsnNode p && y instanceof FieldInsnNode q) {
				if (!p.owner.equals(q.owner) || !p.name.equals(q.name) || !p.desc.equals(q.desc)) return false;
			} else if (x instanceof TypeInsnNode p && y instanceof TypeInsnNode q) {
				if (!p.desc.equals(q.desc)) return false;
			} else if (x instanceof InvokeDynamicInsnNode p && y instanceof InvokeDynamicInsnNode q) {
				if (!p.name.equals(q.name) || !p.desc.equals(q.desc) || !Objects.equals(p.bsm, q.bsm)
						|| !java.util.Arrays.equals(p.bsmArgs, q.bsmArgs)) return false;
			} else if (x instanceof MultiANewArrayInsnNode p && y instanceof MultiANewArrayInsnNode q) {
				if (!p.desc.equals(q.desc) || p.dims != q.dims) return false;
			} else if (!(x instanceof InsnNode)) {
				return false;
			}
		}
		return true;
	}

	private static boolean bindSlot(Map<Integer, Integer> aToB, Map<Integer, Integer> bToA, int aSlot, int bSlot) {
		Integer prevB = aToB.putIfAbsent(aSlot, bSlot);
		if (prevB != null && prevB != bSlot) return false;
		Integer prevA = bToA.putIfAbsent(bSlot, aSlot);
		return prevA == null || prevA == aSlot;
	}

	private static boolean isPureUnboxing(MethodInsnNode call) {
		return (call.owner.equals("java/lang/Integer") && call.name.equals("intValue") && call.desc.equals("()I"))
				|| (call.owner.equals("java/lang/Boolean") && call.name.equals("booleanValue") && call.desc.equals("()Z"))
				|| (call.owner.equals("java/lang/Long") && call.name.equals("longValue") && call.desc.equals("()J"))
				|| (call.owner.equals("java/lang/Double") && call.name.equals("doubleValue") && call.desc.equals("()D"))
				|| (call.owner.equals("java/lang/Float") && call.name.equals("floatValue") && call.desc.equals("()F"))
				|| (call.owner.equals("java/lang/Number") && call.name.equals("intValue") && call.desc.equals("()I"));
	}

	private static int branchOperands(int opcode) {
		return switch (opcode) {
			case Opcodes.IFEQ, Opcodes.IFNE, Opcodes.IFLT, Opcodes.IFGE, Opcodes.IFGT, Opcodes.IFLE,
					Opcodes.IFNULL, Opcodes.IFNONNULL -> 1;
			case Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT, Opcodes.IF_ICMPGE,
					Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE, Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE -> 2;
			default -> 0;
		};
	}

	private static MethodNode findDeclared(ClassNode owner, String name, String desc) {
		if (owner == null || owner.methods == null) return null;
		for (MethodNode m : owner.methods) if (m.name.equals(name) && m.desc.equals(desc)) return m;
		return null;
	}

	private static ClassNode loadClass(String internalName, Function<String, byte[]> resolver) {
		if (internalName == null || resolver == null) return null;
		byte[] bytes = resolver.apply(internalName + ".class");
		if (bytes == null) return null;
		try {
			ClassNode node = new ClassNode();
			new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
			return node;
		} catch (RuntimeException unreadable) {
			Caught.expected(unreadable);
			return null;
		}
	}
}
