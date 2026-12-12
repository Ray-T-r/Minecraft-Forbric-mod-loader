/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicVerifier;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

import net.forbric.api.Ecosystem;
import net.forbric.kernel.util.ForbricLog;
import net.forbric.kernel.util.Caught;

/**
 * A redirect of a vanilla call the current method no longer makes, moved onto the carrier's call that makes it for it.
 *
 * <p>A carrier routes some vanilla calls through a method of its own: vanilla's {@code soundBuffers.getStream(path, looping)}
 * becomes {@code sound.getStream(soundBuffers, sound, looping)}, whose inherited implementation (an interface default, a
 * superclass's method) makes the vanilla call — so that a carrier mod can override the method and stream from elsewhere. A
 * mod's {@code @Redirect} of the vanilla call then binds nowhere, although for every receiver that does not override the
 * carrier's method the vanilla call is still made, once, through it.
 *
 * <p>This moves the redirect onto the carrier's call. The new handler, of the carrier's call's shape, asks the runtime
 * ({@code KernelDispatch}) whether the receiver still inherits the implementation that leads to the vanilla call: if it does,
 * it runs that implementation inline — the very instructions, down every level whose own inherited implementation leads on —
 * with the mod's handler, as written, in place of the vanilla call; if the receiver overrides it (a carrier mod's block,
 * sound, item), or is null, it makes the carrier's call untouched, as the game would without the mod.
 *
 * <p>A constant is treated the same way: vanilla's {@code goDownInWater} pushes its sinking step itself; NeoForge calls
 * {@code sinkInFluid}, whose default pushes the same constant (and scales it by its own swim-speed attribute). A
 * {@code @ModifyExpressionValue} of that {@code CONSTANT}, or a {@code @ModifyConstant} of it, becomes a redirect of the
 * carrier's call that runs the default with the mod's modifier handed the constant where the default pushes it.
 *
 * <p>It moves only where all of this is read off the classes, never off a name:
 * <ul>
 *   <li>the redirect has one {@code INVOKE} point (the modifier one constant, nothing else said about it), no slice and no
 *       {@code @Group}; its handler takes the vanilla call's values (or the constant) and, after them, only arguments of the
 *       method it targets, with no parameter annotations;</li>
 *   <li>the native method (the mod's loader's) makes the vanilla call once (or the occurrence the ordinal names), or pushes
 *       the constant once, and the current method never does — for every method the selectors bind, natively and in the current class
 *       alike: a redirect written for several methods (a method and the lambda it hands part of its work to) moves only when
 *       each of them lost the operation to the same carrier call, leading to it through the same implementations, and its
 *       captured arguments lead each method's; the one new handler is then bound to all of them, as written;</li>
 *   <li>the current method makes exactly one virtual call the native method never makes whose selected implementation leads
 *       to the vanilla call: makes it exactly once, or makes exactly one call that leads to it, at most four levels down,
 *       with no loop, handler, lambda or monitor on the way (so it is made at most once per call);</li>
 *   <li>everything else those implementations touch is public, or private to the class that declares them (then inlined
 *       too), so the inlined code means the same in the mixin's target;</li>
 *   <li>the first implementation is not the target class's own: a helper the carrier added to the target class is
 *       {@link NativeCallInlining}'s, which inlines it at its call in the class itself.</li>
 * </ul>
 * The mod's handler keeps its name with {@code $forbricOriginal} appended. {@code -Dforbric.carrierDefaultChains=off} leaves
 * every redirect (and every injector below) as compiled.
 *
 * <p>An {@code @Inject} before the vanilla call moves the same way, onto the carrier's call. Vanilla's
 * {@code MultiPlayerGameMode.destroyBlock} calls {@code level.setBlock(pos, fluid.createLegacyBlock(), 11)}; NeoForge calls
 * {@code oldState.onDestroyedByPlayer(...)} there, whose default asks the block's own default, which places on a client level
 * and, on any other, asks the level to {@code removeBlock}, which places in turn: the vanilla call on two exclusive branches,
 * one a level deeper. An injector does not hand the call's operands to its handler, so the rule is looser than a redirect's:
 * <ul>
 *   <li>one {@code INVOKE} point, at the call or shifted before it by no count, no slice and no {@code @Group}; its selectors
 *       bind one method natively and in the current class, which make the call once (or the ordinal's occurrence) and never;</li>
 *   <li>a level may reach the vanilla call on several ways — at most four levels down, in forward-branching code — when every
 *       way through it from its entry to a return or a throw reaches it exactly once;</li>
 *   <li>before that, each level only reads: what decides its branches and the values its next level reads are loads,
 *       constants, arithmetic that cannot throw, casts, field reads and calls of accessors (loads, field reads, casts and one
 *       return), all of it public or inlined; the vanilla call's own operands are not replayed, and nothing else runs there;</li>
 *   <li>each operand of the carrier's call those decisions read is loaded straight from a local that still holds it at the
 *       call, and each local the handler captures (the old way, or with MixinExtras {@code @Local}s) holds at the carrier's call
 *       the very expression it holds at the native one, in exactly one slot ({@link NativeCallChanges#localsAt}).</li>
 * </ul>
 * The new handler, an {@code @Inject} at the carrier's call with the same selectors, callback and counts, is handed the
 * method's arguments, its callback and a {@code @Local} of each slot it reads; it asks, level by level, whether the receiver
 * still inherits the implementation, replays the decisions on the values it read, and where they reach the vanilla call calls
 * the mod's handler, as written, with the locals it captured natively. A cancel returns before the carrier's call — before
 * anything that call does, as natively before the vanilla call. What runs between the carrier's call and the vanilla one only
 * reads, so the handler sees what it would see at the vanilla call; the vanilla call's own operands are computed after it,
 * not before. A receiver that overrides the carrier's method at any level, or is null, never sees the handler.
 *
 * <p>What this does not see: the implementations are inlined as the base has them, so another mod's mixin applied to
 * one of them (an injector into the interface default itself) does not run on the path the moved redirect takes. A receiver
 * that overrides the carrier's method never sees the mod's handler — the carrier's override decides there, as without the
 * mod; natively no such receiver exists.
 */
public final class CarrierDefaultChains {
	public static final String PROPERTY = "forbric.carrierDefaultChains";
	/** {@code off}: do not move {@code @WrapOperation} or {@code @ModifyExpressionValue(INVOKE)} onto carrier default chains. */
	public static final String WRAP_PROPERTY = "forbric.carrierDefaultChains.wrap";
	/** {@code off}: do not follow {@link MixinStubRebind} forwarding stubs when proving carrier default chains. */
	public static final String VIA_STUB_PROPERTY = "forbric.carrierDefaultChains.viaStub";
	static final String DISPATCH = "net/forbric/kernel/runtime/KernelDispatch";
	private static final String INHERITS = "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Z";
	private static final String REDIRECT = CarrierDecisions.REDIRECT;
	private static final String WRAP_OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
	private static final String OPERATION_INTERNAL = "com/llamalad7/mixinextras/injector/wrapoperation/Operation";
	private static final String OPERATION_DESC = "L" + OPERATION_INTERNAL + ";";
	private static final String LEAF_OP_SUFFIX = "$forbricop";
	private static final int DEPTH = 4;
	private static final int SIZE = 160;

	private CarrierDefaultChains() {
	}

	static boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"));
	}

	static boolean wrapEnabled() {
		return enabled() && !"off".equalsIgnoreCase(net.forbric.kernel.util.ForbricSwitches.get(WRAP_PROPERTY, "on"));
	}

	static boolean viaStubEnabled() {
		return enabled() && !"off".equalsIgnoreCase(net.forbric.kernel.util.ForbricSwitches.get(VIA_STUB_PROPERTY, "on"));
	}

	/** A method's selected implementation: the class that declares it and the method there. */
	record Body(String declarer, boolean itf, MethodNode method) {
	}

	/**
	 * One level: the call into it, the implementation it selects (guarded: by virtual dispatch, asked at run time), and the
	 * instruction in that implementation the chain goes on at — the next level's call, or the vanilla call itself.
	 */
	record Link(MethodInsnNode call, Body body, boolean guarded, AbstractInsnNode site, Link next) {
	}

	/** Moves every eligible redirect of {@code mixin}; returns how many. {@code code} must return nodes WITH code. */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> code, BiFunction<Ecosystem, String, ClassNode> natives) {
		if (!enabled() || mixin == null || mixin.methods == null) return 0;
		Ecosystem ecosystem = MixinStubRebind.ecosystemOf(mixin.name);
		if (ecosystem == null) return 0;
		Map<String, java.util.Optional<ClassNode>> read = new HashMap<>();
		Function<String, ClassNode> classes = name -> read.computeIfAbsent(name, n -> java.util.Optional.ofNullable(code.apply(n))).orElse(null);
		int moved = 0;
		for (String target : MixinFit.mixinTargets(mixin)) {
			ClassNode original = natives.apply(ecosystem, target), merged = null;
			if (original == null) continue;
			for (MethodNode handler : List.copyOf(mixin.methods)) {
				AnnotationNode injector = MixinFit.injectorOf(handler);
				if (injector == null || annotated(handler, CarrierDecisions.GROUP) || MixinFit.value(injector, "slice") != null) continue;
				if (CarrierDecisions.INJECT.equals(injector.desc)) {
					if (merged == null) merged = classes.apply(target);
					if (merged == null) break;
					MethodNode wrapper = relocateInject(mixin, handler, injector, original, merged, classes);
					if (wrapper == null) continue;
					CurrentBodyOrdinals.mark(wrapper);
					moved++;
					continue;
				}
				Object constant = REDIRECT.equals(injector.desc) || WRAP_OPERATION.equals(injector.desc) ? null : constantOf(injector);
				boolean isWrapOp = WRAP_OPERATION.equals(injector.desc);
				boolean isModifyInvoke = MODIFY_EXPRESSION_VALUE.equals(injector.desc) && constant == null;
				if ((isWrapOp || isModifyInvoke) && !wrapEnabled()) continue;
				if (!REDIRECT.equals(injector.desc) && constant == null && !isWrapOp && !isModifyInvoke) continue;
				List<AnnotationNode> points = MixinFit.atNodes(injector);
				AnnotationNode at = points.size() == 1 ? points.getFirst() : null;
				if (constant == null && (at == null || !"INVOKE".equals(MixinFit.asString(MixinFit.value(at, "value"))))) continue;
				if (merged == null) merged = classes.apply(target);
				if (merged == null) break;
				// Every method the selectors bind, natively and in the current class, paired by name and descriptor: a redirect written for
				// several methods (a method and the lambda it hands part of its work to) moves only when each of them lost the
				// vanilla operation to the very same carrier call, so one new handler serves them all.
				List<MethodNode> natively = MixinTargetSelectors.bound(handler, original), bound = MixinTargetSelectors.bound(handler, merged);
				if (natively == null || bound == null || natively.isEmpty() || natively.size() != bound.size()) continue;
				AbstractInsnNode vanilla = null;
				Link chain = null;
				List<MethodNode> selected = new ArrayList<>();
				boolean movedViaStub = false;
				boolean fits = true;
				for (MethodNode was : natively) {
					MethodNode here = bound.stream().filter(m -> m.name.equals(was.name) && m.desc.equals(was.desc)).findFirst().orElse(null);
					AbstractInsnNode operation = here == null ? null : vanillaOperation(was, here, at, constant);
					Link link = operation == null ? null : standIn(was, here, operation, classes);
					if (link == null && here != null && viaStubEnabled() && MixinStubRebind.enabled()) {
						MixinStubRebind.Delegation delegation = MixinStubRebind.delegation(merged, here);
						if (delegation != null) {
							MixinStubRebind.Row row = MixinStubRebind.carrierStubs().get(
									MixinStubRebind.stubRowKey(merged.name, here, delegation.delegate()));
							if (row != null && row.ranOnCode(ecosystem) && prefixArgsAligned(delegation, here, handler, injector, vanilla)) {
								MethodNode delegate = delegation.delegate();
								AbstractInsnNode stubOp = vanillaOperation(was, delegate, at, constant);
								Link stubLink = stubOp == null ? null : standIn(was, delegate, stubOp, classes);
								if (stubLink != null) {
									here = delegate;
									operation = stubOp;
									link = stubLink;
									movedViaStub = true;
								}
							}
						}
					}
					// A helper the carrier added to the target class itself is NativeCallInlining's (it inlines it at its call, in the
					// class, where every other mixin is checked); only an implementation of another class is inlined here.
					if (link == null || link.body().declarer().equals(merged.name) || chain != null && !sameChain(chain, link)) {
						fits = false;
						break;
					}
					if (chain == null) {
						chain = link;
						vanilla = operation;
					}
					selected.add(here);
				}
				if (!fits || chain == null) continue;
				MethodNode wrapper = relocate(mixin, handler, injector, at, vanilla, chain, selected, movedViaStub, classes);
				if (wrapper == null) continue;
				CurrentBodyOrdinals.mark(wrapper);
				moved++;
				String hosts = String.join(", ", selected.stream().map(m -> m.name).toList());
				String kindWord = isWrapOp ? "wrap" : isModifyInvoke ? "expression modifier"
						: vanilla instanceof MethodInsnNode ? "redirect" : "constant's modifier";
				ForbricLog.info("[Forbric/Mixin] %s.%s: %s in %s; the carrier calls %s there, whose inherited implementation %s%s"
						+ " — the %s moves onto it and runs that implementation with the mod's handler wherever the receiver inherits it",
						mixin.name.replace('/', '.'), wrapper.name, vanilla instanceof MethodInsnNode call ? call.owner.replace('/', '.') + "." + call.name + " is no longer called"
								: "the constant " + constant + " is no longer pushed", target.replace('/', '.') + "." + hosts,
						chain.call().owner.replace('/', '.') + "." + chain.call().name, vanilla instanceof MethodInsnNode ? "makes that call" : "pushes it", path(chain),
						kindWord);
			}
		}
		return moved;
	}

	/**
	 * The vanilla operation the injector names in the native method {@code was}, which the current method {@code selected} no
	 * longer performs: the constant pushed once natively and absent from the current body, or the call (the occurrence the ordinal names, or
	 * the only one) natively made and absent from the current body. Null otherwise.
	 */
	private static AbstractInsnNode vanillaOperation(MethodNode was, MethodNode selected, AnnotationNode at, Object constant) {
		if (constant != null) {
			if (!pushes(selected, constant).isEmpty() || pushes(was, constant).size() != 1) return null;
			return pushes(was, constant).getFirst();
		}
		if (!MixinCallbackShape.calls(at, selected).isEmpty()) return null;
		List<MethodInsnNode> nativeCalls = MixinCallbackShape.calls(at, was);
		int ordinal = MixinFit.value(at, "ordinal") instanceof Number number ? number.intValue() : -1;
		MethodInsnNode call = ordinal >= 0 ? (ordinal < nativeCalls.size() ? nativeCalls.get(ordinal) : null)
				: nativeCalls.size() == 1 ? nativeCalls.getFirst() : null;
		return call == null || call.getOpcode() == Opcodes.INVOKESPECIAL ? null : call;
	}

	/**
	 * Whether two chains found for two bound methods are one: the same carrier call into the same implementations, guarded
	 * alike, going on at the same instruction of each — so the one handler written from either serves both.
	 */
	private static boolean sameChain(Link a, Link b) {
		for (; a != null && b != null; a = a.next(), b = b.next()) {
			if (!member(a.call()).equals(member(b.call())) || a.call().getOpcode() != b.call().getOpcode() || a.guarded() != b.guarded()
					|| !a.body().declarer().equals(b.body().declarer()) || a.body().method() != b.body().method() || a.site() != b.site()) return false;
		}
		return a == null && b == null;
	}

	private static String path(Link chain) {
		StringBuilder out = new StringBuilder();
		for (Link link = chain.next(); link != null; link = link.next()) out.append(out.isEmpty() ? " (through " : ", ").append(link.call().owner.replace('/', '.')).append('.').append(link.call().name);
		return out.isEmpty() ? "" : out.append(')').toString();
	}

	// ---------------------------------------------------------------------------------------------------------------
	// The chain

	/** The one virtual call of {@code selected} the native method never makes whose implementation leads to {@code call}. */
	static Link standIn(MethodNode was, MethodNode selected, AbstractInsnNode call, Function<String, ClassNode> code) {
		Set<String> nativeMembers = new HashSet<>();
		for (AbstractInsnNode instruction : was.instructions) if (instruction instanceof MethodInsnNode other) nativeMembers.add(other.name + other.desc);
		Map<String, Integer> occurrences = new HashMap<>();
		for (AbstractInsnNode instruction : selected.instructions) if (instruction instanceof MethodInsnNode other) occurrences.merge(member(other), 1, Integer::sum);
		Search search = new Search(call, code);
		Link found = null;
		for (AbstractInsnNode instruction : selected.instructions) {
			if (!(instruction instanceof MethodInsnNode candidate) || candidate.getOpcode() != Opcodes.INVOKEVIRTUAL && candidate.getOpcode() != Opcodes.INVOKEINTERFACE
					|| nativeMembers.contains(candidate.name + candidate.desc)) continue;
			Link link = search.link(candidate, true, 0);
			if (search.exhausted) return null;
			if (link == null) continue;
			if (found != null || occurrences.get(member(candidate)) != 1) return null;
			found = link;
		}
		return found;
	}

	/** Finds the levels that lead to one vanilla call, each implementation read once, within a budget. */
	static final class Search {
		private final AbstractInsnNode call;
		private final Function<String, ClassNode> code;
		private final Map<String, Link> known = new HashMap<>();
		private final Set<String> failed = new HashSet<>();
		private int budget = 400;
		boolean exhausted;

		Search(AbstractInsnNode call, Function<String, ClassNode> code) {
			this.call = call;
			this.code = code;
		}

		/**
		 * The level {@code into} opens, when its implementation leads to the vanilla call exactly once: makes it once, or makes
		 * exactly one call that does, and no other call that does; null otherwise.
		 */
		Link link(MethodInsnNode into, boolean guarded, int depth) {
			if (depth > DEPTH) return null;
			String key = member(into) + into.getOpcode() + guarded;
			if (failed.contains(key)) return null;
			Link memo = known.get(key);
			if (memo != null) return new Link(into, memo.body(), guarded, memo.site(), memo.next());
			if (--budget < 0) {
				exhausted = true;
				return null;
			}
			Link found = find(into, guarded, depth);
			if (found == null) failed.add(key);
			else known.put(key, found);
			return found;
		}

		private Link find(MethodInsnNode into, boolean guarded, int depth) {
			Body body = resolve(into, code);
			if (body == null || !simple(body.method())) return null;
			AbstractInsnNode site = null;
			Link next = null;
			int leads = 0;
			for (AbstractInsnNode instruction : body.method().instructions) {
				if (same(instruction, call)) {
					site = instruction;
					leads++;
					continue;
				}
				if (!(instruction instanceof MethodInsnNode made) || made.name.startsWith("<")) continue;
				boolean virtual = (made.getOpcode() == Opcodes.INVOKEVIRTUAL || made.getOpcode() == Opcodes.INVOKEINTERFACE) && !ownPrivate(made, body, code);
				Link deeper = link(made, virtual, depth + 1);
				if (exhausted) return null;
				if (deeper == null) continue;
				site = made;
				next = deeper;
				leads++;
			}
			return leads == 1 ? new Link(into, body, guarded, site, next) : null;
		}
	}

	/**
	 * The implementation {@code call} selects as its owner declares it: the owner's own method or its nearest superclass's,
	 * else the one maximally specific interface default. {@code INVOKESPECIAL} and private calls resolve the same way, from
	 * the owner they name.
	 */
	static Body resolve(MethodInsnNode call, Function<String, ClassNode> code) {
		Set<String> seen = new HashSet<>();
		// The platform's classes (Object at the top of every chain) declare nothing a game call resolves to here.
		for (String owner = call.owner; owner != null && !owner.startsWith("java/") && seen.add(owner);) {
			ClassNode type = code.apply(owner);
			if (type == null) return null;
			MethodNode own = declared(type, call.name, call.desc);
			if (own != null) return (own.access & Opcodes.ACC_ABSTRACT) != 0 && (type.access & Opcodes.ACC_INTERFACE) == 0 ? null
					: (own.access & Opcodes.ACC_ABSTRACT) != 0 ? defaultOf(call, code) : new Body(type.name, (type.access & Opcodes.ACC_INTERFACE) != 0, own);
			if ((type.access & Opcodes.ACC_INTERFACE) != 0) break;
			owner = type.superName;
		}
		return defaultOf(call, code);
	}

	/** The one maximally specific non-abstract interface default for {@code call}, over every interface its owner has. */
	private static Body defaultOf(MethodInsnNode call, Function<String, ClassNode> code) {
		Map<String, ClassNode> interfaces = new HashMap<>();
		List<String> pending = new ArrayList<>();
		Set<String> classes = new HashSet<>();
		for (String owner = call.owner; owner != null && !owner.startsWith("java/") && classes.add(owner);) {
			ClassNode type = code.apply(owner);
			if (type == null) return null;
			if ((type.access & Opcodes.ACC_INTERFACE) != 0) {
				pending.add(type.name);
				break;
			}
			pending.addAll(type.interfaces);
			owner = type.superName;
		}
		while (!pending.isEmpty()) {
			String name = pending.removeFirst();
			if (interfaces.containsKey(name) || name.startsWith("java/")) continue;
			ClassNode type = code.apply(name);
			if (type == null) return null;
			interfaces.put(name, type);
			pending.addAll(type.interfaces);
		}
		Set<String> candidates = new LinkedHashSet<>();
		for (ClassNode type : interfaces.values()) {
			MethodNode own = declared(type, call.name, call.desc);
			if (own != null && (own.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0) candidates.add(type.name);
		}
		candidates.removeIf(candidate -> candidates.stream().anyMatch(other -> !other.equals(candidate) && extendsInterface(other, candidate, interfaces)));
		if (candidates.size() != 1) return null;
		ClassNode type = interfaces.get(candidates.iterator().next());
		MethodNode method = declared(type, call.name, call.desc);
		return (method.access & Opcodes.ACC_ABSTRACT) != 0 ? null : new Body(type.name, true, method);
	}

	private static boolean extendsInterface(String sub, String sup, Map<String, ClassNode> interfaces) {
		ClassNode type = interfaces.get(sub);
		if (type == null) return false;
		for (String parent : type.interfaces) if (parent.equals(sup) || extendsInterface(parent, sup, interfaces)) return true;
		return false;
	}

	/** Straight-line or forward-branching code only: no handler, loop, lambda, monitor or subroutine; small. */
	static boolean simple(MethodNode method) {
		if ((method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE | Opcodes.ACC_SYNCHRONIZED)) != 0) return false;
		if (method.tryCatchBlocks != null && !method.tryCatchBlocks.isEmpty()) return false;
		int real = 0;
		InsnList instructions = method.instructions;
		for (AbstractInsnNode instruction : instructions) {
			if (instruction.getOpcode() < 0) continue;
			if (++real > SIZE) return false;
			int at = instructions.indexOf(instruction);
			switch (instruction) {
				case InvokeDynamicInsnNode dynamic -> { return false; }
				case JumpInsnNode jump -> {
					if (jump.getOpcode() == Opcodes.JSR || instructions.indexOf(jump.label) <= at) return false;
				}
				case TableSwitchInsnNode table -> {
					if (instructions.indexOf(table.dflt) <= at) return false;
					for (LabelNode label : table.labels) if (instructions.indexOf(label) <= at) return false;
				}
				case LookupSwitchInsnNode lookup -> {
					if (instructions.indexOf(lookup.dflt) <= at) return false;
					for (LabelNode label : lookup.labels) if (instructions.indexOf(label) <= at) return false;
				}
				default -> {
					int opcode = instruction.getOpcode();
					if (opcode == Opcodes.MONITORENTER || opcode == Opcodes.MONITOREXIT || opcode == Opcodes.RET) return false;
				}
			}
		}
		return true;
	}

	/** A call of a private method of the class that declares {@code body}: inlined, never dispatched. */
	private static boolean ownPrivate(MethodInsnNode made, Body body, Function<String, ClassNode> code) {
		if (!made.owner.equals(body.declarer())) return false;
		ClassNode owner = code.apply(made.owner);
		MethodNode target = owner == null ? null : declared(owner, made.name, made.desc);
		return target != null && (target.access & Opcodes.ACC_PRIVATE) != 0;
	}

	/** Whether {@code made}, inside an inlined implementation, is itself inlined: a private call or a non-virtual super call. */
	private static boolean inlined(MethodInsnNode made, Body body, Function<String, ClassNode> code) {
		return !made.name.startsWith("<") && (made.getOpcode() == Opcodes.INVOKESPECIAL || ownPrivate(made, body, code));
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Access: the inlined code must mean the same in the mixin's target

	/**
	 * Whether every class and member the chain's implementations name (but those it inlines) is public, and so is every
	 * deeper level's own call, which the new handler makes for a receiver that overrides it.
	 */
	static boolean accessible(Link chain, Function<String, ClassNode> code) {
		for (Link link = chain; link != null; link = link.next()) {
			if (!accessible(link.body(), link.site(), code, 0)) return false;
			if (link != chain && link.guarded() && !publicMember(link.call().owner, link.call().name, link.call().desc, false, code)) return false;
		}
		return true;
	}

	private static boolean accessible(Body body, AbstractInsnNode site, Function<String, ClassNode> code, int depth) {
		if (depth > DEPTH) return false;
		for (AbstractInsnNode instruction : body.method().instructions) {
			if (instruction == site) continue;
			switch (instruction) {
				case MethodInsnNode made -> {
					if (inlined(made, body, code)) {
						Body helper = resolve(made, code);
						if (helper == null || !simple(helper.method()) || !accessible(helper, null, code, depth + 1)) return false;
					} else if (!publicMember(made.owner, made.name, made.desc, false, code)) return false;
				}
				case FieldInsnNode field -> {
					if (!publicMember(field.owner, field.name, field.desc, true, code)) return false;
				}
				case TypeInsnNode type -> {
					if (!publicType(type.desc, code)) return false;
				}
				case MultiANewArrayInsnNode array -> {
					if (!publicType(array.desc, code)) return false;
				}
				case LdcInsnNode ldc -> {
					if (ldc.cst instanceof Type type && !publicType(type.getSort() == Type.OBJECT ? type.getInternalName() : type.getDescriptor(), code)) return false;
				}
				default -> {
				}
			}
		}
		return true;
	}

	static boolean publicType(String name, Function<String, ClassNode> code) {
		if (name.startsWith("[")) {
			Type element = Type.getType(name).getElementType();
			return element.getSort() != Type.OBJECT || publicType(element.getInternalName(), code);
		}
		if (name.startsWith("java/")) {
			try {
				return (Class.forName(name.replace('/', '.'), false, ClassLoader.getPlatformClassLoader()).getModifiers() & java.lang.reflect.Modifier.PUBLIC) != 0;
			} catch (ClassNotFoundException | LinkageError unknown) {
				Caught.expected(unknown);
				return false;
			}
		}
		ClassNode type = code.apply(name);
		return type != null && (type.access & Opcodes.ACC_PUBLIC) != 0;
	}

	static boolean publicMember(String owner, String name, String desc, boolean field, Function<String, ClassNode> code) {
		if (owner.startsWith("[")) return true;
		if (!publicType(owner, code)) return false;
		Set<String> seen = new HashSet<>();
		List<String> pending = new ArrayList<>(List.of(owner));
		while (!pending.isEmpty()) {
			String each = pending.removeFirst();
			if (!seen.add(each)) continue;
			// A member the game's classes do not declare may be the platform's (Object's own methods), read off the platform.
			if (each.startsWith("java/")) {
				if (platformPublic(each, name, desc, field)) return true;
				continue;
			}
			ClassNode type = code.apply(each);
			if (type == null) return false;
			if (field) {
				for (FieldNode declared : type.fields) if (declared.name.equals(name) && declared.desc.equals(desc)) return (declared.access & Opcodes.ACC_PUBLIC) != 0;
			} else {
				MethodNode declared = declared(type, name, desc);
				if (declared != null) return (declared.access & Opcodes.ACC_PUBLIC) != 0;
			}
			if (type.superName != null) pending.add(type.superName);
			pending.addAll(type.interfaces);
		}
		return false;
	}

	/** Whether the platform class {@code owner} has a public member {@code name}/{@code desc}, its own or inherited. */
	private static boolean platformPublic(String owner, String name, String desc, boolean field) {
		try {
			Class<?> type = Class.forName(owner.replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
			if ((type.getModifiers() & java.lang.reflect.Modifier.PUBLIC) == 0) return false;
			if (field) {
				for (java.lang.reflect.Field each : type.getFields()) if (each.getName().equals(name) && Type.getDescriptor(each.getType()).equals(desc)) return true;
				return false;
			}
			for (java.lang.reflect.Method each : type.getMethods()) if (each.getName().equals(name) && Type.getMethodDescriptor(each).equals(desc)) return true;
			if (name.equals("<init>")) for (java.lang.reflect.Constructor<?> each : type.getConstructors()) if (Type.getConstructorDescriptor(each).equals(desc)) return true;
			return false;
		} catch (ClassNotFoundException | LinkageError unknown) {
			Caught.expected(unknown);
			return false;
		}
	}

	// ---------------------------------------------------------------------------------------------------------------
	// The move

	/** Checks that any stub parameters forwarded by {@code delegation} remain in prefix slots. */
	private static boolean prefixArgsAligned(MixinStubRebind.Delegation delegation, MethodNode stub, MethodNode handler,
			AnnotationNode injector, AbstractInsnNode ignored) {
		int[] pos = delegation.positions();
		for (int i = 0; i < pos.length; i++) {
			if (pos[i] != i) return false;
		}
		return true;
	}

	private enum RelocateKind { REDIRECT, CONSTANT, WRAP_OPERATION, MODIFY_EXPRESSION_INVOKE }

	private static MethodNode relocate(ClassNode mixin, MethodNode handler, AnnotationNode injector, AnnotationNode at, AbstractInsnNode vanilla, Link chain,
			List<MethodNode> selected, boolean movedViaStub, Function<String, ClassNode> code) {
		if (!accessible(chain, code)) return null;
		for (List<AnnotationNode>[] table : Arrays.asList(handler.visibleParameterAnnotations, handler.invisibleParameterAnnotations))
			if (table != null) for (List<AnnotationNode> annotations : table) if (annotations != null && !annotations.isEmpty()) return null;
		boolean isStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
		RelocateKind kind = WRAP_OPERATION.equals(injector.desc) ? RelocateKind.WRAP_OPERATION
				: (MODIFY_EXPRESSION_VALUE.equals(injector.desc) && vanilla instanceof MethodInsnNode) ? RelocateKind.MODIFY_EXPRESSION_INVOKE
				: (vanilla instanceof MethodInsnNode) ? RelocateKind.REDIRECT : RelocateKind.CONSTANT;
		Type answer = vanilla instanceof MethodInsnNode call ? Type.getReturnType(call.desc) : constantType(vanilla);
		Type carrierAnswer = Type.getReturnType(chain.call().desc);
		if (answer == null) return null;
		if (kind == RelocateKind.MODIFY_EXPRESSION_INVOKE && answer.getSort() == Type.VOID) return null;
		// What the handler is handed in place of the vanilla value.
		List<Type> nativeOperands = switch (kind) {
			case REDIRECT -> CarrierDecisions.operandTypes((MethodInsnNode) vanilla);
			case CONSTANT -> List.of(constantType(vanilla));
			case WRAP_OPERATION -> {
				List<Type> ops = new ArrayList<>(CarrierDecisions.operandTypes((MethodInsnNode) vanilla));
				ops.add(Type.getObjectType(OPERATION_INTERNAL));
				yield ops;
			}
			case MODIFY_EXPRESSION_INVOKE -> List.of(answer);
		};
		List<Type> carrierOperands = CarrierDecisions.operandTypes(chain.call());
		Type[] parameters = Type.getArgumentTypes(handler.desc);
		if (!Type.getReturnType(handler.desc).equals(answer) || parameters.length < nativeOperands.size()) return null;
		for (int i = 0; i < nativeOperands.size(); i++) if (!parameters[i].equals(nativeOperands.get(i))) return null;
		List<Type> captured = List.of(parameters).subList(nativeOperands.size(), parameters.length);
		// The arguments the handler captures must be the leading arguments of every method it is bound to.
		for (MethodNode each : selected) {
			Type[] targetArguments = Type.getArgumentTypes(each.desc);
			if (captured.size() > targetArguments.length) return null;
			for (int i = 0; i < captured.size(); i++) if (!captured.get(i).equals(targetArguments[i])) return null;
		}
		String name = handler.name;
		String leafOpName = name + LEAF_OP_SUFFIX;
		for (MethodNode other : mixin.methods) {
			if (other.name.equals(name + CarrierDecisions.SUFFIX)) return null;
			if (kind == RelocateKind.WRAP_OPERATION && other.name.equals(leafOpName)) return null;
		}

		boolean emitWrapOp = kind == RelocateKind.WRAP_OPERATION || kind == RelocateKind.MODIFY_EXPRESSION_INVOKE;
		List<Type> wrapperParameters = new ArrayList<>(carrierOperands);
		if (emitWrapOp) wrapperParameters.add(Type.getObjectType(OPERATION_INTERNAL));
		wrapperParameters.addAll(captured);
		MethodNode wrapper = new MethodNode(Opcodes.ACC_PRIVATE | (isStatic ? Opcodes.ACC_STATIC : 0), name,
				Type.getMethodDescriptor(carrierAnswer, wrapperParameters.toArray(Type[]::new)), null, null);
		int[] slots = new int[wrapperParameters.size()];
		int next = isStatic ? 0 : 1;
		for (int i = 0; i < slots.length; i++) {
			slots[i] = next;
			next += wrapperParameters.get(i).getSize();
		}
		int carrierOpSlot = emitWrapOp ? slots[carrierOperands.size()] : -1;
		int capturedStart = carrierOperands.size() + (emitWrapOp ? 1 : 0);
		String original = name + CarrierDecisions.SUFFIX;
		MethodNode leafOpHelper = kind == RelocateKind.WRAP_OPERATION
				? buildLeafOperationHelper(leafOpName, (MethodInsnNode) vanilla) : null;
		Emitter emitter = new Emitter(mixin, isStatic, original, handler.desc, kind, carrierOpSlot, leafOpName, code, next);
		for (int i = 0; i < carrierOperands.size(); i++) emitter.out.add(new VarInsnNode(carrierOperands.get(i).getOpcode(Opcodes.ILOAD), slots[i]));
		for (int i = 0; i < captured.size(); i++) emitter.captured.add(new VarInsnNode(captured.get(i).getOpcode(Opcodes.ILOAD), slots[capturedStart + i]));
		emitter.link(chain, true);
		emitter.out.add(new InsnNode(carrierAnswer.getOpcode(Opcodes.IRETURN)));
		wrapper.instructions = emitter.out;
		wrapper.maxLocals = emitter.next;
		wrapper.maxStack = emitter.stack;
		try {
			new Analyzer<>(new BasicVerifier()).analyze(mixin.name, wrapper);
			if (leafOpHelper != null) new Analyzer<>(new BasicVerifier()).analyze(mixin.name, leafOpHelper);
		} catch (AnalyzerException | RuntimeException unverifiable) {
			Caught.expected(unverifiable);
			return null;
		}
		if (!framed(mixin, wrapper, code)) return null;
		if (leafOpHelper != null && !framed(mixin, leafOpHelper, code)) return null;

		handler.name = original;
		boolean visible = handler.visibleAnnotations != null && handler.visibleAnnotations.remove(injector);
		if (!visible && handler.invisibleAnnotations != null) handler.invisibleAnnotations.remove(injector);
		AnnotationNode moved = injector;
		if (kind == RelocateKind.REDIRECT || kind == RelocateKind.WRAP_OPERATION) {
			set(at, "target", member(chain.call()));
			remove(at, "ordinal");
		} else if (kind == RelocateKind.MODIFY_EXPRESSION_INVOKE) {
			moved = new AnnotationNode(WRAP_OPERATION);
			AnnotationNode point = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
			point.values = new ArrayList<>(List.of("value", "INVOKE", "target", member(chain.call())));
			moved.values = new ArrayList<>(List.of("method", MixinFit.value(injector, "method"), "at", point));
			for (String key : List.of("require", "expect", "allow")) if (MixinFit.value(injector, key) != null) set(moved, key, MixinFit.value(injector, key));
		} else {
			// The constant's modifier becomes a redirect of the carrier's call, with the same selectors and require counts.
			moved = new AnnotationNode(REDIRECT);
			AnnotationNode point = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
			point.values = new ArrayList<>(List.of("value", "INVOKE", "target", member(chain.call())));
			moved.values = new ArrayList<>(List.of("method", MixinFit.value(injector, "method"), "at", point));
			for (String key : List.of("require", "expect", "allow")) if (MixinFit.value(injector, key) != null) set(moved, key, MixinFit.value(injector, key));
		}
		if (movedViaStub) {
			set(moved, "method", new ArrayList<>(selected.stream().map(m -> m.name + m.desc).toList()));
		}
		if (visible) wrapper.visibleAnnotations = new ArrayList<>(List.of(moved));
		else wrapper.invisibleAnnotations = new ArrayList<>(List.of(moved));
		mixin.methods.add(wrapper);
		if (leafOpHelper != null) mixin.methods.add(leafOpHelper);
		return wrapper;
	}

	/**
	 * {@code private static Object <name>(Object[] args)} invoking the vanilla leaf call {@code call}, used as the
	 * {@code LambdaMetafactory} target for a relocated {@code @WrapOperation}'s {@code Operation} parameter.
	 */
	private static MethodNode buildLeafOperationHelper(String name, MethodInsnNode call) {
		MethodNode m = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
				name, "([Ljava/lang/Object;)Ljava/lang/Object;", null, null);
		List<Type> operands = CarrierDecisions.operandTypes(call);
		for (int i = 0; i < operands.size(); i++) {
			m.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
			m.instructions.add(intPush(i));
			m.instructions.add(new InsnNode(Opcodes.AALOAD));
			emitUnboxOrCast(m.instructions, operands.get(i));
		}
		m.instructions.add(new MethodInsnNode(call.getOpcode(), call.owner, call.name, call.desc, call.itf));
		Type ret = Type.getReturnType(call.desc);
		if (ret.getSort() == Type.VOID) {
			m.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		} else {
			emitBoxIfPrimitive(m.instructions, ret);
		}
		m.instructions.add(new InsnNode(Opcodes.ARETURN));
		m.maxLocals = 1;
		m.maxStack = operands.size() * 2 + 4;
		return m;
	}

	private static AbstractInsnNode intPush(int v) {
		if (v >= -1 && v <= 5) return new InsnNode(Opcodes.ICONST_0 + v);
		if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) return new org.objectweb.asm.tree.IntInsnNode(Opcodes.BIPUSH, v);
		return new org.objectweb.asm.tree.IntInsnNode(Opcodes.SIPUSH, v);
	}

	private static void emitBoxIfPrimitive(InsnList out, Type t) {
		switch (t.getSort()) {
			case Type.BOOLEAN -> out.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false));
			case Type.BYTE -> out.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Byte", "valueOf", "(B)Ljava/lang/Byte;", false));
			case Type.CHAR -> out.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Character", "valueOf", "(C)Ljava/lang/Character;", false));
			case Type.SHORT -> out.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Short", "valueOf", "(S)Ljava/lang/Short;", false));
			case Type.INT -> out.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false));
			case Type.FLOAT -> out.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false));
			case Type.LONG -> out.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false));
			case Type.DOUBLE -> out.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false));
			default -> {}
		}
	}

	private static void emitUnboxOrCast(InsnList out, Type t) {
		switch (t.getSort()) {
			case Type.BOOLEAN -> {
				out.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Boolean"));
				out.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false));
			}
			case Type.BYTE -> {
				out.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"));
				out.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "byteValue", "()B", false));
			}
			case Type.CHAR -> {
				out.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Character"));
				out.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Character", "charValue", "()C", false));
			}
			case Type.SHORT -> {
				out.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"));
				out.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "shortValue", "()S", false));
			}
			case Type.INT -> {
				out.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"));
				out.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "intValue", "()I", false));
			}
			case Type.FLOAT -> {
				out.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"));
				out.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "floatValue", "()F", false));
			}
			case Type.LONG -> {
				out.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"));
				out.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "longValue", "()J", false));
			}
			case Type.DOUBLE -> {
				out.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"));
				out.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "doubleValue", "()D", false));
			}
			case Type.OBJECT, Type.ARRAY -> {
				if (!"java/lang/Object".equals(t.getInternalName())) {
					out.add(new TypeInsnNode(Opcodes.CHECKCAST, t.getInternalName()));
				}
			}
			default -> {}
		}
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Constants

	static final String MODIFY_EXPRESSION_VALUE = "Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;";
	static final String MODIFY_CONSTANT = "Lorg/spongepowered/asm/mixin/injection/ModifyConstant;";

	/**
	 * The one constant a {@code @ModifyExpressionValue(at = @At(value = "CONSTANT", args = "<kind>Value=..."))} or a
	 * {@code @ModifyConstant(constant = @Constant(<kind>Value = ...))} modifies, with nothing else said about it (no
	 * ordinal, no zero-condition expansion); null for anything else.
	 */
	static Object constantOf(AnnotationNode injector) {
		if (MODIFY_EXPRESSION_VALUE.equals(injector.desc)) {
			List<AnnotationNode> points = MixinFit.atNodes(injector);
			if (points.size() != 1 || !"CONSTANT".equals(MixinFit.asString(MixinFit.value(points.getFirst(), "value")))) return null;
			AnnotationNode at = points.getFirst();
			for (String key : List.of("ordinal", "opcode", "shift", "by", "target")) if (MixinFit.value(at, key) != null) return null;
			List<String> args = MixinFit.stringList(MixinFit.value(at, "args"));
			if (args.size() != 1) return null;
			int equals = args.getFirst().indexOf('=');
			return equals < 0 ? null : parse(args.getFirst().substring(0, equals).strip(), args.getFirst().substring(equals + 1).strip());
		}
		if (MODIFY_CONSTANT.equals(injector.desc)) {
			Object constants = MixinFit.value(injector, "constant");
			List<?> list = constants instanceof List<?> l ? l : constants == null ? List.of() : List.of(constants);
			if (list.size() != 1 || !(list.getFirst() instanceof AnnotationNode constant) || constant.values == null || constant.values.size() != 2) return null;
			Object value = constant.values.get(1);
			return switch (String.valueOf(constant.values.getFirst())) {
				case "intValue", "floatValue", "longValue", "doubleValue", "stringValue", "classValue" -> value instanceof org.objectweb.asm.Type || value instanceof Number || value instanceof String ? value : null;
				default -> null;
			};
		}
		return null;
	}

	/** A CONSTANT point's {@code <kind>Value=text}, as Mixin reads it; null for a kind it does not have. */
	private static Object parse(String key, String text) {
		try {
			String plain = text.replaceAll("[dDfFlL]$", "");
			return switch (key) {
				case "intValue" -> Integer.parseInt(plain);
				case "floatValue" -> Float.parseFloat(plain);
				case "longValue" -> Long.parseLong(plain);
				case "doubleValue" -> Double.parseDouble(plain);
				case "stringValue" -> text;
				case "classValue" -> Type.getObjectType(text.replace('.', '/'));
				default -> null;
			};
		} catch (NumberFormatException unreadable) {
			Caught.expected(unreadable);
			return null;
		}
	}

	/** The instructions of {@code method} that push {@code constant}. */
	static List<AbstractInsnNode> pushes(MethodNode method, Object constant) {
		List<AbstractInsnNode> out = new ArrayList<>();
		for (AbstractInsnNode instruction : method.instructions) if (constant.equals(pushed(instruction))) out.add(instruction);
		return out;
	}

	/** The constant {@code instruction} pushes; null when it pushes none. */
	static Object pushed(AbstractInsnNode instruction) {
		int opcode = instruction.getOpcode();
		if (instruction instanceof LdcInsnNode ldc) return ldc.cst;
		if (opcode >= Opcodes.ICONST_M1 && opcode <= Opcodes.ICONST_5) return opcode - Opcodes.ICONST_0;
		if (opcode == Opcodes.LCONST_0 || opcode == Opcodes.LCONST_1) return (long) (opcode - Opcodes.LCONST_0);
		if (opcode >= Opcodes.FCONST_0 && opcode <= Opcodes.FCONST_2) return (float) (opcode - Opcodes.FCONST_0);
		if (opcode == Opcodes.DCONST_0 || opcode == Opcodes.DCONST_1) return (double) (opcode - Opcodes.DCONST_0);
		if ((opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH) && instruction instanceof org.objectweb.asm.tree.IntInsnNode number) return number.operand;
		return null;
	}

	private static Type constantType(AbstractInsnNode instruction) {
		return switch (pushed(instruction)) {
			case Integer ignored -> Type.INT_TYPE;
			case Long ignored -> Type.LONG_TYPE;
			case Float ignored -> Type.FLOAT_TYPE;
			case Double ignored -> Type.DOUBLE_TYPE;
			case String ignored -> Type.getType(String.class);
			case Type ignored -> Type.getType(Class.class);
			case null, default -> null;
		};
	}

	/** Whether {@code instruction} is the vanilla operation {@code vanilla} is: the same call, or the same constant pushed. */
	private static boolean same(AbstractInsnNode instruction, AbstractInsnNode vanilla) {
		if (vanilla instanceof MethodInsnNode call)
			return instruction instanceof MethodInsnNode made && made.owner.equals(call.owner) && made.name.equals(call.name) && made.desc.equals(call.desc)
					&& made.getOpcode() == call.getOpcode();
		Object constant = pushed(vanilla);
		return constant != null && constant.equals(pushed(instruction));
	}

	/** Writes the inlined chain: each level's implementation, guarded where it is selected at run time. */
	private static final class Emitter {
		private static final org.objectweb.asm.Handle METAFACTORY = new org.objectweb.asm.Handle(
				Opcodes.H_INVOKESTATIC, "java/lang/invoke/LambdaMetafactory", "metafactory",
				"(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
						+ "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)"
						+ "Ljava/lang/invoke/CallSite;", false);
		final InsnList out = new InsnList(), captured = new InsnList();
		final ClassNode mixin;
		final boolean isStatic;
		final String original, originalDesc, leafOpName;
		final RelocateKind kind;
		final int carrierOpSlot;
		final Function<String, ClassNode> code;
		int next, stack = 8;

		Emitter(ClassNode mixin, boolean isStatic, String original, String originalDesc, RelocateKind kind,
				int carrierOpSlot, String leafOpName, Function<String, ClassNode> code, int next) {
			this.mixin = mixin;
			this.isStatic = isStatic;
			this.original = original;
			this.originalDesc = originalDesc;
			this.kind = kind;
			this.carrierOpSlot = carrierOpSlot;
			this.leafOpName = leafOpName;
			this.code = code;
			this.next = next;
		}

		/** The operands of {@code call} are on the stack: stores them, and returns each one's slot (receiver first). */
		int[] store(MethodInsnNode call) {
			List<Type> operands = CarrierDecisions.operandTypes(call);
			int[] temps = new int[operands.size()];
			for (int i = 0; i < temps.length; i++) {
				temps[i] = next;
				next += operands.get(i).getSize();
			}
			for (int i = temps.length - 1; i >= 0; i--) out.add(new VarInsnNode(operands.get(i).getOpcode(Opcodes.ISTORE), temps[i]));
			stack += temps.length + 2;
			return temps;
		}

		void load(MethodInsnNode call, int[] temps) {
			List<Type> operands = CarrierDecisions.operandTypes(call);
			for (int i = 0; i < temps.length; i++) out.add(new VarInsnNode(operands.get(i).getOpcode(Opcodes.ILOAD), temps[i]));
		}

		/** The level {@code link} opens, its call's operands on the stack; leaves what the call would leave. */
		void link(Link link, boolean outermost) {
			int[] temps = store(link.call());
			LabelNode fallback = new LabelNode(), end = new LabelNode();
			if (link.guarded()) {
				out.add(new VarInsnNode(Opcodes.ALOAD, temps[0]));
				out.add(new JumpInsnNode(Opcodes.IFNULL, fallback));
				out.add(new VarInsnNode(Opcodes.ALOAD, temps[0]));
				out.add(new LdcInsnNode(link.body().declarer().replace('/', '.')));
				out.add(new LdcInsnNode(link.call().name));
				out.add(new LdcInsnNode(link.call().desc));
				out.add(new MethodInsnNode(Opcodes.INVOKESTATIC, DISPATCH, "inherits", INHERITS, false));
				out.add(new JumpInsnNode(Opcodes.IFEQ, fallback));
			}
			inline(link.body(), temps, link);
			if (link.guarded()) {
				out.add(new JumpInsnNode(Opcodes.GOTO, end));
				out.add(fallback);
				if (outermost && carrierOpSlot >= 0) {
					emitCarrierOpCall(link.call(), temps);
				} else {
					load(link.call(), temps);
					MethodInsnNode call = link.call();
					out.add(new MethodInsnNode(call.getOpcode(), call.owner, call.name, call.desc, call.itf));
				}
				out.add(end);
			}
		}

		/** Invokes the outer {@code Operation.call(Object[])} with boxed {@code temps} and unboxes to return type. */
		private void emitCarrierOpCall(MethodInsnNode call, int[] temps) {
			List<Type> operands = CarrierDecisions.operandTypes(call);
			out.add(new VarInsnNode(Opcodes.ALOAD, carrierOpSlot));
			out.add(intPush(operands.size()));
			out.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"));
			for (int i = 0; i < operands.size(); i++) {
				out.add(new InsnNode(Opcodes.DUP));
				out.add(intPush(i));
				out.add(new VarInsnNode(operands.get(i).getOpcode(Opcodes.ILOAD), temps[i]));
				emitBoxIfPrimitive(out, operands.get(i));
				out.add(new InsnNode(Opcodes.AASTORE));
			}
			out.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, OPERATION_INTERNAL, "call",
					"([Ljava/lang/Object;)Ljava/lang/Object;", true));
			Type ret = Type.getReturnType(call.desc);
			if (ret.getSort() == Type.VOID) out.add(new InsnNode(Opcodes.POP));
			else emitUnboxOrCast(out, ret);
			stack += 6;
		}

		/** {@code body}'s instructions, its parameters in {@code temps}; at {@code link}'s site, the next level or the handler. */
		void inline(Body body, int[] temps, Link link) {
			MethodNode method = body.method();
			stack += method.maxStack + 4;
			boolean instance = (method.access & Opcodes.ACC_STATIC) == 0;
			List<Type> parameters = new ArrayList<>();
			if (instance) parameters.add(Type.getObjectType(body.declarer()));
			parameters.addAll(List.of(Type.getArgumentTypes(method.desc)));
			Map<Integer, Integer> slots = new HashMap<>();
			int size = 0;
			for (int i = 0; i < parameters.size(); i++) {
				slots.put(size, temps[i]);
				size += parameters.get(i).getSize();
			}
			int base = next, parameterSize = size;
			next += Math.max(0, method.maxLocals - parameterSize) + 1;
			Map<LabelNode, LabelNode> labels = new HashMap<>();
			for (AbstractInsnNode instruction : method.instructions) if (instruction instanceof LabelNode label) labels.put(label, new LabelNode());
			LabelNode end = new LabelNode();
			Function<Integer, Integer> slot = var -> var < parameterSize ? slots.get(var) : base + var - parameterSize;
			for (AbstractInsnNode instruction : method.instructions) {
				if (instruction instanceof FrameNode || instruction instanceof LineNumberNode) continue;
				if (instruction instanceof LabelNode label) {
					out.add(labels.get(label));
					continue;
				}
				int opcode = instruction.getOpcode();
				if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN) {
					out.add(new JumpInsnNode(Opcodes.GOTO, end));
					continue;
				}
				if (link != null && instruction == link.site()) {
					if (link.next() != null) link(link.next(), false);
					else handler(link.site());
					continue;
				}
				switch (instruction) {
					case VarInsnNode var -> out.add(new VarInsnNode(opcode, slot.apply(var.var)));
					case IincInsnNode iinc -> out.add(new IincInsnNode(slot.apply(iinc.var), iinc.incr));
					case MethodInsnNode made when inlined(made, body, code) -> inline(resolve(made, code), store(made), null);
					default -> out.add(instruction.clone(labels));
				}
			}
			out.add(end);
		}

		/** The vanilla call's operands are on the stack: hands them, and the captured arguments, to the mod's handler. */
		void handler(AbstractInsnNode site) {
			if (kind == RelocateKind.MODIFY_EXPRESSION_INVOKE && site instanceof MethodInsnNode call) {
				out.add(new MethodInsnNode(call.getOpcode(), call.owner, call.name, call.desc, call.itf));
				Type ret = Type.getReturnType(call.desc);
				if (!isStatic) {
					int valSlot = next;
					next += ret.getSize();
					out.add(new VarInsnNode(ret.getOpcode(Opcodes.ISTORE), valSlot));
					out.add(new VarInsnNode(Opcodes.ALOAD, 0));
					out.add(new VarInsnNode(ret.getOpcode(Opcodes.ILOAD), valSlot));
				}
			} else if (site instanceof MethodInsnNode call) {
				int[] temps = store(call);
				if (!isStatic) out.add(new VarInsnNode(Opcodes.ALOAD, 0));
				load(call, temps);
				if (kind == RelocateKind.WRAP_OPERATION) {
					Type sam = Type.getMethodType("([Ljava/lang/Object;)Ljava/lang/Object;");
					org.objectweb.asm.Handle targetHandle = new org.objectweb.asm.Handle(
							Opcodes.H_INVOKESTATIC, mixin.name, leafOpName, "([Ljava/lang/Object;)Ljava/lang/Object;", false);
					out.add(new InvokeDynamicInsnNode("call", "()" + OPERATION_DESC, METAFACTORY, sam, targetHandle, sam));
				}
			} else {
				// The constant: the mod's modifier is handed it, and its answer stands where the constant stood.
				if (!isStatic) out.add(new VarInsnNode(Opcodes.ALOAD, 0));
				out.add(site.clone(Map.of()));
			}
			for (AbstractInsnNode argument : captured) out.add(argument.clone(Map.of()));
			out.add(MixinHandlerShim.callOwn(mixin, isStatic, original, originalDesc));
		}
	}

	/**
	 * Gives {@code wrapper} stack map frames: written alone in a class of the mixin's name, the common supertypes read off the
	 * game's classes. False when that cannot be done (the wrapper is then not used).
	 */
	static boolean framed(ClassNode mixin, MethodNode wrapper, Function<String, ClassNode> code) {
		try {
			ClassNode shell = new ClassNode();
			shell.version = Math.max(mixin.version, Opcodes.V1_8) & 0xFFFF;
			shell.access = Opcodes.ACC_PUBLIC;
			shell.name = mixin.name;
			shell.superName = "java/lang/Object";
			shell.methods.add(wrapper);
			ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
				@Override
				protected String getCommonSuperClass(String a, String b) {
					return common(a, b, code);
				}
			};
			shell.accept(writer);
			ClassNode read = new ClassNode();
			new ClassReader(writer.toByteArray()).accept(read, 0);
			MethodNode framed = read.methods.getFirst();
			wrapper.instructions = framed.instructions;
			wrapper.maxLocals = framed.maxLocals;
			wrapper.maxStack = framed.maxStack;
			wrapper.localVariables = null;
			return true;
		} catch (RuntimeException unframed) {
			Caught.expected(unframed);
			return false;
		}
	}

	/** The nearest common superclass of two classes, read off {@code code}; {@code java/lang/Object} when one is unknown. */
	private static String common(String a, String b, Function<String, ClassNode> code) {
		List<String> ancestors = new ArrayList<>();
		for (String each = a; each != null; each = superOf(each, code)) ancestors.add(each);
		for (String each = b; each != null; each = superOf(each, code)) if (ancestors.contains(each)) return each;
		return "java/lang/Object";
	}

	private static String superOf(String name, Function<String, ClassNode> code) {
		if (name.equals("java/lang/Object")) return null;
		ClassNode type = name.startsWith("java/") ? null : code.apply(name);
		if (type == null || (type.access & Opcodes.ACC_INTERFACE) != 0) return "java/lang/Object";
		return type.superName;
	}

	// ---------------------------------------------------------------------------------------------------------------
	// An @Inject before the vanilla call

	/**
	 * A level of an injector's chain: the call into it, the implementation it selects (guarded: by virtual dispatch, asked at
	 * run time), and every instruction of that implementation that leads on — on each way through it exactly one.
	 */
	record Fork(MethodInsnNode call, Body body, boolean guarded, List<Lead> leads) {
	}

	/** An instruction of a level that leads on: the vanilla call itself ({@code next} null), or the call into the next level. */
	record Lead(AbstractInsnNode site, Fork next) {
	}

	/**
	 * What the replay of one level runs: the instructions before its leads ({@code prefix}), of which it keeps the decisions
	 * and the values the next levels read ({@code kept}); its vanilla calls; each lead's next level and which of that call's
	 * operands it hands on; and the parameters (receiver first) the kept instructions read.
	 */
	record Plan(Fork fork, Set<AbstractInsnNode> prefix, Set<AbstractInsnNode> kept, Set<AbstractInsnNode> vanilla, Map<AbstractInsnNode, Plan> next,
			Map<AbstractInsnNode, boolean[]> handed, Set<Integer> needs) {
	}

	private static final Object NONE = new Object(), IRREGULAR = new Object();

	/**
	 * Moves an {@code @Inject} at the vanilla call onto the carrier's call whose inherited implementation makes it; returns the
	 * new handler, or null where any part of the shape is not proved.
	 */
	private static MethodNode relocateInject(ClassNode mixin, MethodNode handler, AnnotationNode injector, ClassNode original, ClassNode merged,
			Function<String, ClassNode> code) {
		List<AnnotationNode> points = MixinFit.atNodes(injector);
		if (points.size() != 1) return null;
		AnnotationNode at = points.getFirst();
		Object shift = MixinFit.value(at, "shift");
		String shifted = shift instanceof String[] e && e.length == 2 ? e[1] : null;
		if (!"INVOKE".equals(MixinFit.asString(MixinFit.value(at, "value"))) || MixinFit.value(at, "by") != null || MixinFit.value(at, "slice") != null
				|| shift != null && !"NONE".equals(shifted) && !"BEFORE".equals(shifted)) return null;
		MethodNode was = MixinTargetSelectors.one(handler, original), here = MixinTargetSelectors.one(handler, merged);
		if (was == null || here == null || !was.name.equals(here.name) || !was.desc.equals(here.desc)) return null;
		if (!(vanillaOperation(was, here, at, null) instanceof MethodInsnNode vanilla)) return null;
		Fork chain = standInFork(was, here, vanilla, code);
		// A helper the carrier added to the target class itself is NativeCallInlining's.
		if (chain == null || chain.body().declarer().equals(merged.name)) return null;
		Plan plan = plan(chain, code);
		if (plan == null) return null;

		// The handler: the method's arguments or none, its callback, then only the locals it captures, the old way or as @Locals.
		Type[] parameters = Type.getArgumentTypes(handler.desc), arguments = Type.getArgumentTypes(here.desc);
		if (!Type.getReturnType(handler.desc).equals(Type.VOID_TYPE)) return null;
		int callback = -1;
		for (int i = 0; i < parameters.length && callback < 0; i++) if (parameters[i].getSort() == Type.OBJECT
				&& (parameters[i].getInternalName().equals(CarrierHelperResults.CALLBACK) || parameters[i].getInternalName().equals(CarrierHelperResults.RETURNABLE))) callback = i;
		if (callback != 0 && callback != arguments.length) return null;
		for (int i = 0; i < callback; i++) if (!parameters[i].equals(arguments[i])) return null;
		boolean returnable = parameters[callback].getInternalName().equals(CarrierHelperResults.RETURNABLE);
		if (returnable == Type.getReturnType(here.desc).equals(Type.VOID_TYPE)) return null;
		for (int i = 0; i <= callback; i++) if (MixinFit.sugar(handler, i)) return null;
		int extras = parameters.length - callback - 1, sugared = 0;
		for (int i = callback + 1; i < parameters.length; i++) if (MixinFit.sugar(handler, i)) sugared++;
		boolean capturing = MixinFit.value(injector, "locals") != null;
		MethodInsnNode stand = chain.call();
		Map<Integer, Integer> captures;
		if (extras == 0) captures = Map.of();
		else if (sugared == 0 && capturing) captures = MixinCapturedLocals.captured(handler, original.name, was, vanilla, merged.name, here, stand);
		else if (sugared == extras && !capturing) captures = localCaptures(handler, parameters, callback, original.name, was, vanilla, merged.name, here, stand);
		else return null;
		if (captures == null || captures.size() != extras) return null;

		// Each operand of the carrier's call the replay reads: loaded straight from a local the call still finds it in.
		int point = here.instructions.indexOf(stand);
		Flow host = Flow.of(merged.name, here);
		if (host == null) return null;
		List<SourceValue> operands = host.inputs(stand);
		List<Type> operandTypes = CarrierDecisions.operandTypes(stand);
		Map<Integer, Integer> operandSlots = new LinkedHashMap<>();
		for (int position : plan.needs()) {
			if (position >= operands.size() || position >= operandTypes.size()) return null;
			Set<AbstractInsnNode> from = operands.get(position).insns;
			if (from.size() != 1 || !(from.iterator().next() instanceof VarInsnNode load) || load.getOpcode() < Opcodes.ILOAD || load.getOpcode() > Opcodes.ALOAD
					|| !straight(here, here.instructions.indexOf(load), point, load.var)) return null;
			operandSlots.put(position, load.var);
		}

		// The new handler's parameters: the method's arguments, the callback, then one @Local per local it reads.
		String name = handler.name, renamed = name + CarrierDecisions.SUFFIX;
		for (MethodNode other : mixin.methods) if (other.name.equals(renamed)) return null;
		boolean isStatic = (handler.access & Opcodes.ACC_STATIC) != 0, hostStatic = (here.access & Opcodes.ACC_STATIC) != 0;
		int first = (hostStatic ? 0 : 1);
		for (Type argument : arguments) first += argument.getSize();
		List<Type> types = new ArrayList<>(List.of(arguments));
		types.add(parameters[callback]);
		List<Integer> locals = new ArrayList<>();
		Map<String, Integer> byLocal = new HashMap<>();
		// Where each value is read from: a parameter of the new handler, or (-1) the instance itself.
		Map<Integer, Integer> operandSource = new LinkedHashMap<>(), captureSource = new HashMap<>();
		for (Map.Entry<Integer, Integer> operand : operandSlots.entrySet()) {
			int slot = operand.getValue();
			Type type = slot < first ? null : liveType(here, slot, point);
			int source = source(slot, type, hostStatic, isStatic, arguments, first, types, locals, byLocal);
			if (source == Integer.MIN_VALUE) return null;
			operandSource.put(operand.getKey(), source);
		}
		for (Map.Entry<Integer, Integer> capture : captures.entrySet()) {
			int source = source(capture.getValue(), parameters[capture.getKey()], hostStatic, isStatic, arguments, first, types, locals, byLocal);
			if (source == Integer.MIN_VALUE || source >= 0 && !types.get(source).equals(parameters[capture.getKey()])) return null;
			captureSource.put(capture.getKey(), source);
		}
		int[] slots = new int[types.size()];
		int next = isStatic ? 0 : 1;
		for (int i = 0; i < slots.length; i++) {
			slots[i] = next;
			next += types.get(i).getSize();
		}

		// The original handler, called where the replay reaches the vanilla call: as it was written, with what it captured natively.
		InsnList call = new InsnList();
		if (!isStatic) call.add(new VarInsnNode(Opcodes.ALOAD, 0));
		for (int i = 0; i < callback; i++) call.add(new VarInsnNode(types.get(i).getOpcode(Opcodes.ILOAD), slots[i]));
		call.add(new VarInsnNode(Opcodes.ALOAD, slots[arguments.length]));
		for (int i = callback + 1; i < parameters.length; i++) {
			int source = captureSource.get(i);
			call.add(source < 0 ? new VarInsnNode(Opcodes.ALOAD, 0) : new VarInsnNode(types.get(source).getOpcode(Opcodes.ILOAD), slots[source]));
		}
		call.add(MixinHandlerShim.callOwn(mixin, isStatic, renamed, handler.desc));

		Replay replay = new Replay(code, call, next);
		int[] temps = new int[operandTypes.size()];
		Arrays.fill(temps, -1);
		// The first level reads copies: a level that writes a parameter of its own leaves what the handler is handed untouched.
		for (Map.Entry<Integer, Integer> operand : operandSource.entrySet()) {
			int source = operand.getValue();
			Type type = source < 0 ? Type.getObjectType(mixin.name) : types.get(source);
			replay.out.add(new VarInsnNode(type.getOpcode(Opcodes.ILOAD), source < 0 ? 0 : slots[source]));
			temps[operand.getKey()] = replay.next;
			replay.out.add(new VarInsnNode(type.getOpcode(Opcodes.ISTORE), replay.next));
			replay.next += type.getSize();
		}
		replay.level(plan, temps);
		replay.out.add(replay.end);
		replay.out.add(new InsnNode(Opcodes.RETURN));

		MethodNode wrapper = new MethodNode(Opcodes.ACC_PRIVATE | (isStatic ? Opcodes.ACC_STATIC : 0), name,
				Type.getMethodDescriptor(Type.VOID_TYPE, types.toArray(Type[]::new)), null, null);
		wrapper.instructions = replay.out;
		wrapper.maxLocals = replay.next;
		wrapper.maxStack = replay.stack;
		try {
			new Analyzer<>(new BasicVerifier()).analyze(mixin.name, wrapper);
		} catch (AnalyzerException | RuntimeException unverifiable) {
			Caught.expected(unverifiable);
			return null;
		}
		if (!framed(mixin, wrapper, code)) return null;
		@SuppressWarnings("unchecked")
		List<AnnotationNode>[] table = new List[types.size()];
		for (int i = 0; i < locals.size(); i++) {
			AnnotationNode local = new AnnotationNode(CarrierDecisions.LOCAL);
			local.values = new ArrayList<>(List.of("index", locals.get(i)));
			table[arguments.length + 1 + i] = new ArrayList<>(List.of(local));
		}
		wrapper.invisibleParameterAnnotations = table;
		wrapper.invisibleAnnotableParameterCount = table.length;

		handler.name = renamed;
		boolean visible = handler.visibleAnnotations != null && handler.visibleAnnotations.remove(injector);
		if (!visible && handler.invisibleAnnotations != null) handler.invisibleAnnotations.remove(injector);
		handler.visibleParameterAnnotations = null;
		handler.invisibleParameterAnnotations = null;
		handler.visibleAnnotableParameterCount = 0;
		handler.invisibleAnnotableParameterCount = 0;
		set(at, "target", member(stand));
		remove(at, "ordinal");
		remove(injector, "locals");
		if (visible) wrapper.visibleAnnotations = new ArrayList<>(List.of(injector));
		else wrapper.invisibleAnnotations = new ArrayList<>(List.of(injector));
		mixin.methods.add(wrapper);
		ForbricLog.info("[Forbric/Mixin] %s.%s: %s is no longer called in %s; the carrier calls %s there, whose inherited implementation makes that call%s"
				+ " — the injector moves onto it and runs the mod's handler there wherever the receiver inherits that implementation, with %d local(s)"
				+ " read where the current method keeps them", mixin.name.replace('/', '.'), name, vanilla.owner.replace('/', '.') + "." + vanilla.name,
				merged.name.replace('/', '.') + "." + here.name, stand.owner.replace('/', '.') + "." + stand.name, route(chain), captures.size());
		return wrapper;
	}

	/**
	 * Which parameter of the new handler hands over what {@code slot} of the current method holds at the carrier's call: an
	 * argument of the method, -1 for the instance itself, or a {@code @Local(index = slot)} of {@code type} (added once per slot
	 * and type). {@link Integer#MIN_VALUE} when it cannot be read so.
	 */
	private static int source(int slot, Type type, boolean hostStatic, boolean isStatic, Type[] arguments, int first, List<Type> types, List<Integer> locals,
			Map<String, Integer> byLocal) {
		if (slot == 0 && !hostStatic) return isStatic ? Integer.MIN_VALUE : -1;
		if (slot < first) {
			for (int i = 0, at = hostStatic ? 0 : 1; i < arguments.length; at += arguments[i].getSize(), i++) if (at == slot) return i;
			return Integer.MIN_VALUE;
		}
		if (type == null) return Integer.MIN_VALUE;
		return byLocal.computeIfAbsent(slot + ":" + type.getDescriptor(), key -> {
			types.add(type);
			locals.add(slot);
			return types.size() - 1;
		});
	}

	/**
	 * Handler parameter → slot of the current method at the carrier's call, for each MixinExtras {@code @Local} the handler
	 * reads: the local it names at the native call, found where the current method holds the same value (the same expression
	 * over the method's own values, {@link NativeCallChanges#localsAt}) in exactly one slot of its type. Null otherwise.
	 */
	private static Map<Integer, Integer> localCaptures(MethodNode handler, Type[] parameters, int callback, String nativeOwner, MethodNode was,
			AbstractInsnNode vanilla, String currentOwner, MethodNode here, AbstractInsnNode stand) {
		Map<Integer, NativeCallChanges.Expr> nativeValues = NativeCallChanges.localsAt(nativeOwner, was, vanilla), held = NativeCallChanges.localsAt(currentOwner, here, stand);
		if (nativeValues == null || held == null) return null;
		Map<Integer, Integer> out = new LinkedHashMap<>();
		for (int i = callback + 1; i < parameters.length; i++) {
			AnnotationNode local = MixinStubRebind.sugar(handler, i, CarrierDecisions.LOCAL);
			if (local == null || sugarCount(handler, i) != 1 || parameters[i].getSort() == Type.OBJECT
					&& parameters[i].getInternalName().startsWith("com/llamalad7/mixinextras/sugar/ref/")) return null;
			int nativeSlot = MixinLocalOriginProof.slot(local, parameters[i], was, was.instructions.indexOf(vanilla));
			NativeCallChanges.Expr value = nativeSlot < 0 ? null : nativeValues.get(nativeSlot);
			if (value == null) return null;
			List<Integer> same = new ArrayList<>();
			for (int slot : MixinLocalOriginProof.typedSlots(here, here.instructions.indexOf(stand), parameters[i], false))
				if (value.equals(held.get(slot))) same.add(slot);
			if (same.size() != 1) return null;
			out.put(i, same.getFirst());
		}
		return out;
	}

	private static int sugarCount(MethodNode handler, int parameter) {
		int count = 0;
		for (List<AnnotationNode>[] table : Arrays.asList(handler.visibleParameterAnnotations, handler.invisibleParameterAnnotations))
			if (table != null && parameter < table.length && table[parameter] != null) count += table[parameter].size();
		return count;
	}

	/** The one type the local variable table gives {@code slot} at {@code point}; null for none or several. */
	private static Type liveType(MethodNode method, int slot, int point) {
		Type found = null;
		if (method.localVariables != null) for (LocalVariableNode variable : method.localVariables) {
			if (variable.index != slot || method.instructions.indexOf(variable.start) > point || point >= method.instructions.indexOf(variable.end)) continue;
			if (found != null) return null;
			found = Type.getType(variable.desc);
		}
		return found;
	}

	/** Between the load at {@code from} and the call at {@code to} nothing branches, stores to {@code slot}, or increments it. */
	private static boolean straight(MethodNode method, int from, int to, int slot) {
		if (from < 0 || to <= from) return false;
		for (int i = from + 1; i < to; i++) {
			AbstractInsnNode instruction = method.instructions.get(i);
			if (instruction instanceof JumpInsnNode || instruction instanceof TableSwitchInsnNode || instruction instanceof LookupSwitchInsnNode
					|| instruction instanceof VarInsnNode store && store.var == slot && store.getOpcode() >= Opcodes.ISTORE && store.getOpcode() <= Opcodes.ASTORE
					|| instruction instanceof IincInsnNode increment && increment.var == slot) return false;
		}
		return true;
	}

	/** How the chain below {@code fork}'s implementation reaches the vanilla call, for the log: the levels it goes through, and the ways it parts. */
	private static String route(Fork chain) {
		String below = below(chain);
		return below.isEmpty() ? "" : chain.leads().size() > 1 ? " (" + below + ")" : " (through " + below + ")";
	}

	private static String below(Fork fork) {
		if (fork.leads().size() == 1) {
			Fork next = fork.leads().getFirst().next();
			return next == null ? "" : step(next);
		}
		List<String> ways = new ArrayList<>();
		for (Lead lead : fork.leads()) ways.add(lead.next() == null ? "directly" : "through " + step(lead.next()));
		return String.join(" or ", ways);
	}

	private static String step(Fork level) {
		String below = below(level);
		return level.call().owner.replace('/', '.') + "." + level.call().name + (below.isEmpty() ? "" : (level.leads().size() > 1 ? ", then " : ", ") + below);
	}

	/**
	 * The one virtual call of {@code selected} the native method never makes whose implementation reaches {@code call} exactly
	 * once on every way through it — through levels that each may part on branches of their own; null when there is not exactly
	 * one, it is made more than once, or one only reaches the call on some ways.
	 */
	static Fork standInFork(MethodNode was, MethodNode selected, AbstractInsnNode call, Function<String, ClassNode> code) {
		Set<String> nativeMembers = new HashSet<>();
		for (AbstractInsnNode instruction : was.instructions) if (instruction instanceof MethodInsnNode other) nativeMembers.add(other.name + other.desc);
		Map<String, Integer> occurrences = new HashMap<>();
		for (AbstractInsnNode instruction : selected.instructions) if (instruction instanceof MethodInsnNode other) occurrences.merge(member(other), 1, Integer::sum);
		Forks search = new Forks(call, code);
		Fork found = null;
		for (AbstractInsnNode instruction : selected.instructions) {
			if (!(instruction instanceof MethodInsnNode candidate) || candidate.getOpcode() != Opcodes.INVOKEVIRTUAL && candidate.getOpcode() != Opcodes.INVOKEINTERFACE
					|| nativeMembers.contains(candidate.name + candidate.desc)) continue;
			Object level = search.level(candidate, true, 0);
			if (search.exhausted || level == IRREGULAR) return null;
			if (!(level instanceof Fork fork)) continue;
			if (found != null || occurrences.get(member(candidate)) != 1) return null;
			found = fork;
		}
		return found;
	}

	/** {@link Search} for an injector: a level may reach the vanilla call on several exclusive ways, each exactly once. */
	static final class Forks {
		private final AbstractInsnNode call;
		private final Function<String, ClassNode> code;
		private final Map<String, Object> known = new HashMap<>();
		private int budget = 400;
		boolean exhausted;

		Forks(AbstractInsnNode call, Function<String, ClassNode> code) {
			this.call = call;
			this.code = code;
		}

		/**
		 * The level {@code into} opens: a {@link Fork} when every way through its implementation reaches the vanilla call
		 * exactly once, {@code NONE} when no way does (or the implementation is not read), {@code IRREGULAR} otherwise.
		 */
		Object level(MethodInsnNode into, boolean guarded, int depth) {
			if (depth > DEPTH) return NONE;
			String key = member(into) + into.getOpcode() + guarded;
			Object memo = known.get(key);
			if (memo instanceof Fork fork) return new Fork(into, fork.body(), guarded, fork.leads());
			if (memo != null) return memo;
			if (--budget < 0) {
				exhausted = true;
				return IRREGULAR;
			}
			Object found = find(into, guarded, depth);
			known.put(key, found);
			return found;
		}

		private Object find(MethodInsnNode into, boolean guarded, int depth) {
			Body body = resolve(into, code);
			if (body == null || !simple(body.method())) return NONE;
			List<Lead> leads = new ArrayList<>();
			Set<AbstractInsnNode> sites = new HashSet<>();
			for (AbstractInsnNode instruction : body.method().instructions) {
				if (same(instruction, call)) {
					leads.add(new Lead(instruction, null));
					sites.add(instruction);
					continue;
				}
				if (!(instruction instanceof MethodInsnNode made) || made.name.startsWith("<")) continue;
				boolean virtual = (made.getOpcode() == Opcodes.INVOKEVIRTUAL || made.getOpcode() == Opcodes.INVOKEINTERFACE) && !ownPrivate(made, body, code);
				Object deeper = level(made, virtual, depth + 1);
				if (exhausted || deeper == IRREGULAR) return IRREGULAR;
				if (deeper instanceof Fork fork) {
					leads.add(new Lead(made, fork));
					sites.add(made);
				}
			}
			if (leads.isEmpty()) return NONE;
			return prefix(body.method(), sites) == null ? IRREGULAR : new Fork(into, body, guarded, List.copyOf(leads));
		}
	}

	/**
	 * The instructions of {@code method} (forward-branching only, {@link #simple}) that run before any of {@code sites}: null
	 * unless every way from its entry to a return or a throw passes exactly one of them.
	 */
	static Set<AbstractInsnNode> prefix(MethodNode method, Set<AbstractInsnNode> sites) {
		InsnList instructions = method.instructions;
		int size = instructions.size();
		if (size == 0) return null;
		int[] state = new int[size];   // bit 0: reached before a site; bit 1: after one
		state[0] = 1;
		Set<AbstractInsnNode> before = new HashSet<>();
		for (int i = 0; i < size; i++) {
			int reached = state[i];
			if (reached == 0) continue;
			if (reached == 3) return null;
			AbstractInsnNode instruction = instructions.get(i);
			if (reached == 1) before.add(instruction);
			int after = reached;
			if (sites.contains(instruction)) {
				if (reached == 2) return null;
				after = 2;
			}
			int opcode = instruction.getOpcode();
			if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN || opcode == Opcodes.ATHROW) {
				if (after != 2) return null;
				continue;
			}
			switch (instruction) {
				case JumpInsnNode jump -> {
					state[instructions.indexOf(jump.label)] |= after;
					if (opcode == Opcodes.GOTO) continue;
				}
				case TableSwitchInsnNode table -> {
					state[instructions.indexOf(table.dflt)] |= after;
					for (LabelNode label : table.labels) state[instructions.indexOf(label)] |= after;
					continue;
				}
				case LookupSwitchInsnNode lookup -> {
					state[instructions.indexOf(lookup.dflt)] |= after;
					for (LabelNode label : lookup.labels) state[instructions.indexOf(label)] |= after;
					continue;
				}
				default -> {
				}
			}
			if (i + 1 < size) state[i + 1] |= after;
		}
		return before;
	}

	/**
	 * What the replay of {@code fork} keeps, read off its implementation: the branches before its leads and what they test,
	 * and the operands of each lead into a next level that level reads — all of it only reads (loads, constants, arithmetic,
	 * casts, fields read, calls of accessors that only read). The vanilla call's own operands are not run; any other
	 * instruction before a lead must be one that only reads too. Null when that is not so.
	 */
	static Plan plan(Fork fork, Function<String, ClassNode> code) {
		Map<AbstractInsnNode, Plan> next = new HashMap<>();
		Set<AbstractInsnNode> vanilla = new HashSet<>(), sites = new HashSet<>();
		for (Lead lead : fork.leads()) {
			sites.add(lead.site());
			if (lead.next() == null) {
				vanilla.add(lead.site());
				continue;
			}
			Plan deeper = plan(lead.next(), code);
			if (deeper == null) return null;
			next.put(lead.site(), deeper);
		}
		MethodNode method = fork.body().method();
		Set<AbstractInsnNode> prefix = prefix(method, sites);
		Flow flow = prefix == null ? null : Flow.of(fork.body().declarer(), method);
		if (flow == null) return null;
		Set<Integer> needs = new TreeSet<>();
		if (fork.guarded()) needs.add(0);
		Deque<AbstractInsnNode> keep = new ArrayDeque<>(), operandsOfVanilla = new ArrayDeque<>(), unread = new ArrayDeque<>();
		Map<AbstractInsnNode, boolean[]> handed = new HashMap<>();
		for (AbstractInsnNode instruction : method.instructions) {
			int opcode = instruction.getOpcode();
			if (opcode < 0 || !prefix.contains(instruction)) continue;
			// A value used twice, or a local counted in place, is not sliced.
			if (opcode >= Opcodes.DUP && opcode <= Opcodes.SWAP || instruction instanceof IincInsnNode) return null;
			List<SourceValue> inputs = flow.inputs(instruction);
			if (vanilla.contains(instruction)) {
				for (SourceValue value : inputs) operandsOfVanilla.addAll(value.insns);
			} else if (next.containsKey(instruction)) {
				Plan deeper = next.get(instruction);
				if (inputs.size() != CarrierDecisions.operandTypes((MethodInsnNode) instruction).size()) return null;
				boolean[] passed = new boolean[inputs.size()];
				for (int i = 0; i < inputs.size(); i++) {
					passed[i] = deeper.needs().contains(i);
					(passed[i] ? keep : unread).addAll(inputs.get(i).insns);
				}
				handed.put(instruction, passed);
			} else if (instruction instanceof JumpInsnNode || instruction instanceof TableSwitchInsnNode || instruction instanceof LookupSwitchInsnNode) {
				for (SourceValue value : inputs) keep.addAll(value.insns);
			} else if (opcode == Opcodes.POP || opcode == Opcodes.POP2) {
				for (SourceValue value : inputs) unread.addAll(value.insns);
			}
		}
		Set<AbstractInsnNode> kept = flow.closure(keep, needs, Set.of());
		Set<AbstractInsnNode> forVanilla = flow.closure(operandsOfVanilla, null, kept);
		Set<AbstractInsnNode> settled = new HashSet<>(kept);
		settled.addAll(forVanilla);
		Set<AbstractInsnNode> dropped = flow.closure(unread, null, settled);
		for (AbstractInsnNode instruction : method.instructions) {
			if (instruction.getOpcode() <= Opcodes.NOP || !prefix.contains(instruction) || sites.contains(instruction)
					|| instruction instanceof JumpInsnNode || instruction instanceof TableSwitchInsnNode || instruction instanceof LookupSwitchInsnNode) continue;
			if (kept.contains(instruction)) {
				if (!pure(instruction, code) || !visible(instruction, fork.body(), code)) return null;
			} else if (!forVanilla.contains(instruction) && !((dropped.contains(instruction) || instruction.getOpcode() == Opcodes.POP
					|| instruction.getOpcode() == Opcodes.POP2) && pure(instruction, code))) return null;
		}
		return new Plan(fork, prefix, kept, vanilla, next, handed, needs);
	}

	/** Whether {@code instruction} only reads: a load or store, a constant, arithmetic that cannot throw, a cast, a field read, an accessor's call. */
	private static boolean pure(AbstractInsnNode instruction, Function<String, ClassNode> code) {
		int opcode = instruction.getOpcode();
		return switch (instruction) {
			case VarInsnNode var -> opcode != Opcodes.RET;
			case LdcInsnNode ldc -> !(ldc.cst instanceof org.objectweb.asm.ConstantDynamic);
			case org.objectweb.asm.tree.IntInsnNode number -> opcode != Opcodes.NEWARRAY;
			case TypeInsnNode type -> opcode == Opcodes.CHECKCAST || opcode == Opcodes.INSTANCEOF;
			case FieldInsnNode field -> opcode == Opcodes.GETFIELD || opcode == Opcodes.GETSTATIC;
			case MethodInsnNode made -> accessor(made, code);
			case InsnNode plain -> opcode <= Opcodes.DCONST_1 || opcode == Opcodes.POP || opcode == Opcodes.POP2
					|| opcode >= Opcodes.IADD && opcode <= Opcodes.LXOR && opcode != Opcodes.IDIV && opcode != Opcodes.LDIV && opcode != Opcodes.IREM && opcode != Opcodes.LREM
					|| opcode >= Opcodes.I2L && opcode <= Opcodes.DCMPG;
			default -> false;
		};
	}

	/** A call whose selected implementation only hands back what it reads: loads, field reads and casts, then one return of a value. */
	private static boolean accessor(MethodInsnNode made, Function<String, ClassNode> code) {
		if (made.name.startsWith("<")) return false;
		Body body = resolve(made, code);
		if (body == null) return false;
		MethodNode method = body.method();
		if ((method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE | Opcodes.ACC_SYNCHRONIZED)) != 0
				|| method.tryCatchBlocks != null && !method.tryCatchBlocks.isEmpty()) return false;
		int returns = 0;
		for (AbstractInsnNode instruction : method.instructions) {
			int opcode = instruction.getOpcode();
			if (opcode < 0) continue;
			if (returns > 0) return false;
			if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.ARETURN) returns++;
			else if (!(instruction instanceof VarInsnNode && opcode >= Opcodes.ILOAD && opcode <= Opcodes.ALOAD) && opcode != Opcodes.GETFIELD
					&& opcode != Opcodes.CHECKCAST) return false;
		}
		return returns == 1;
	}

	/** Whether a kept instruction means the same in the mixin's target: what it names is public, or it is inlined and its body is. */
	private static boolean visible(AbstractInsnNode instruction, Body body, Function<String, ClassNode> code) {
		return switch (instruction) {
			case MethodInsnNode made when inlined(made, body, code) -> {
				Body helper = resolve(made, code);
				yield helper != null && accessible(helper, null, code, 1);
			}
			case MethodInsnNode made -> publicMember(made.owner, made.name, made.desc, false, code);
			case FieldInsnNode field -> publicMember(field.owner, field.name, field.desc, true, code);
			case TypeInsnNode type -> publicType(type.desc, code);
			case LdcInsnNode ldc -> !(ldc.cst instanceof Type type) || publicType(type.getSort() == Type.OBJECT ? type.getInternalName() : type.getDescriptor(), code);
			default -> true;
		};
	}

	/** Each instruction's inputs as the analyser hands them over (a load's: the local it reads), and which producers are the parameters. */
	static final class Flow {
		private final Map<AbstractInsnNode, List<SourceValue>> inputs = new HashMap<>();
		private final Map<AbstractInsnNode, Integer> parameters = new HashMap<>();

		static Flow of(String owner, MethodNode method) {
			Flow flow = new Flow();
			Map<Integer, Integer> positions = new HashMap<>();
			int slot = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0, position = slot;
			if (slot == 1) positions.put(0, 0);
			for (Type argument : Type.getArgumentTypes(method.desc)) {
				positions.put(slot, position++);
				slot += argument.getSize();
			}
			try {
				Frame<SourceValue>[] frames = new Analyzer<>(new SourceInterpreter(Opcodes.ASM9) {
					@Override
					public SourceValue newParameterValue(boolean isInstanceMethod, int local, Type type) {
						VarInsnNode marker = new VarInsnNode(type.getOpcode(Opcodes.ILOAD), local);
						Integer at = positions.get(local);
						if (at != null) flow.parameters.put(marker, at);
						return new SourceValue(type.getSize(), marker);
					}

					@Override
					public SourceValue copyOperation(AbstractInsnNode insn, SourceValue value) {
						flow.record(insn, List.of(value));
						return super.copyOperation(insn, value);
					}

					@Override
					public SourceValue unaryOperation(AbstractInsnNode insn, SourceValue value) {
						flow.record(insn, List.of(value));
						return super.unaryOperation(insn, value);
					}

					@Override
					public SourceValue binaryOperation(AbstractInsnNode insn, SourceValue value1, SourceValue value2) {
						flow.record(insn, List.of(value1, value2));
						return super.binaryOperation(insn, value1, value2);
					}

					@Override
					public SourceValue ternaryOperation(AbstractInsnNode insn, SourceValue value1, SourceValue value2, SourceValue value3) {
						flow.record(insn, List.of(value1, value2, value3));
						return super.ternaryOperation(insn, value1, value2, value3);
					}

					@Override
					public SourceValue naryOperation(AbstractInsnNode insn, List<? extends SourceValue> values) {
						flow.record(insn, List.copyOf(values));
						return super.naryOperation(insn, values);
					}

					@Override
					public void returnOperation(AbstractInsnNode insn, SourceValue value, SourceValue expected) {
						flow.record(insn, List.of(value));
					}
				}).analyze(owner, method);
				// A pop hands its value to no interpreter call: read off the frame it runs in.
				for (int i = 0; i < frames.length; i++) {
					AbstractInsnNode instruction = method.instructions.get(i);
					if (frames[i] != null && (instruction.getOpcode() == Opcodes.POP || instruction.getOpcode() == Opcodes.POP2))
						flow.record(instruction, List.of(frames[i].getStack(frames[i].getStackSize() - 1)));
				}
			} catch (AnalyzerException | RuntimeException unreadable) {
				Caught.expected(unreadable);
				return null;
			}
			return flow;
		}

		private void record(AbstractInsnNode instruction, List<SourceValue> values) {
			List<SourceValue> known = inputs.get(instruction);
			if (known == null || known.size() != values.size()) {
				inputs.put(instruction, values);
				return;
			}
			List<SourceValue> union = new ArrayList<>();
			for (int i = 0; i < values.size(); i++) {
				Set<AbstractInsnNode> producers = new HashSet<>(known.get(i).insns);
				producers.addAll(values.get(i).insns);
				union.add(new SourceValue(values.get(i).getSize(), producers));
			}
			inputs.put(instruction, union);
		}

		List<SourceValue> inputs(AbstractInsnNode instruction) {
			return inputs.getOrDefault(instruction, List.of());
		}

		/**
		 * Every instruction that produces what {@code roots} do, and what those read, down to the parameters (whose positions
		 * {@code needs}, when given, collects); never into {@code stop}.
		 */
		Set<AbstractInsnNode> closure(Deque<AbstractInsnNode> roots, Set<Integer> needs, Set<AbstractInsnNode> stop) {
			Set<AbstractInsnNode> out = new HashSet<>();
			while (!roots.isEmpty()) {
				AbstractInsnNode instruction = roots.pop();
				Integer parameter = parameters.get(instruction);
				if (parameter != null) {
					if (needs != null) needs.add(parameter);
					continue;
				}
				if (stop.contains(instruction) || !out.add(instruction)) continue;
				for (SourceValue value : inputs(instruction)) roots.addAll(value.insns);
			}
			return out;
		}
	}

	/**
	 * Writes an injector's chain as a replay: at each level, whether the receiver still inherits the implementation, then that
	 * implementation's decisions run on the values they read, down to the vanilla call, where the mod's handler is called.
	 */
	private static final class Replay {
		final InsnList out = new InsnList();
		final LabelNode end = new LabelNode();
		final Function<String, ClassNode> code;
		final InsnList handler;
		int next, stack = 8;

		Replay(Function<String, ClassNode> code, InsnList handler, int next) {
			this.code = code;
			this.handler = handler;
			this.next = next;
			this.stack += handler.size();
		}

		/** The level {@code plan} replays, the values it reads in {@code temps} (by parameter position; -1 for one it does not read). */
		void level(Plan plan, int[] temps) {
			Fork fork = plan.fork();
			Body body = fork.body();
			MethodNode method = body.method();
			stack += method.maxStack + 8;
			if (fork.guarded()) {
				out.add(new VarInsnNode(Opcodes.ALOAD, temps[0]));
				out.add(new JumpInsnNode(Opcodes.IFNULL, end));
				out.add(new VarInsnNode(Opcodes.ALOAD, temps[0]));
				out.add(new LdcInsnNode(body.declarer().replace('/', '.')));
				out.add(new LdcInsnNode(fork.call().name));
				out.add(new LdcInsnNode(fork.call().desc));
				out.add(new MethodInsnNode(Opcodes.INVOKESTATIC, DISPATCH, "inherits", INHERITS, false));
				out.add(new JumpInsnNode(Opcodes.IFEQ, end));
			}
			List<Type> parameters = parameters(body);
			Map<Integer, Integer> positions = new HashMap<>();
			int size = 0;
			for (int i = 0; i < parameters.size(); i++) {
				positions.put(size, i);
				size += parameters.get(i).getSize();
			}
			int base = next, parameterSize = size;
			next += Math.max(0, method.maxLocals - parameterSize) + 1;
			Map<LabelNode, LabelNode> labels = new HashMap<>();
			for (AbstractInsnNode instruction : method.instructions) if (instruction instanceof LabelNode label) labels.put(label, new LabelNode());
			for (AbstractInsnNode instruction : method.instructions) {
				if (instruction instanceof LabelNode label) {
					out.add(labels.get(label));
					continue;
				}
				if (instruction.getOpcode() < 0 || !plan.prefix().contains(instruction)) continue;
				if (plan.vanilla().contains(instruction)) {
					for (AbstractInsnNode each : handler) out.add(each.clone(Map.of()));
					out.add(new JumpInsnNode(Opcodes.GOTO, end));
					continue;
				}
				Plan deeper = plan.next().get(instruction);
				if (deeper != null) {
					// The operands the next level reads are on the stack, in order: each goes to a temporary of its own.
					List<Type> operands = CarrierDecisions.operandTypes((MethodInsnNode) instruction);
					boolean[] passed = plan.handed().get(instruction);
					int[] handed = new int[operands.size()];
					Arrays.fill(handed, -1);
					for (int i = operands.size() - 1; i >= 0; i--) {
						if (!passed[i]) continue;
						handed[i] = next;
						out.add(new VarInsnNode(operands.get(i).getOpcode(Opcodes.ISTORE), next));
						next += operands.get(i).getSize();
					}
					stack += operands.size() + 2;
					level(deeper, handed);
					continue;
				}
				switch (instruction) {
					case JumpInsnNode jump -> out.add(jump.clone(labels));
					case TableSwitchInsnNode table -> out.add(table.clone(labels));
					case LookupSwitchInsnNode lookup -> out.add(lookup.clone(labels));
					default -> {
						if (!plan.kept().contains(instruction)) continue;
						switch (instruction) {
							case VarInsnNode var -> {
								Integer position = var.var < parameterSize ? positions.get(var.var) : null;
								int slot;
								if (position == null) slot = base + var.var - parameterSize;
								else {
									// A parameter the level writes before it reads it gets a temporary of its own.
									if (temps[position] < 0) {
										temps[position] = next;
										next += parameters.get(position).getSize();
									}
									slot = temps[position];
								}
								out.add(new VarInsnNode(var.getOpcode(), slot));
							}
							case MethodInsnNode made when inlined(made, body, code) -> inlineAccessor(made);
							default -> out.add(instruction.clone(labels));
						}
					}
				}
			}
		}

		/** A private accessor the level calls, its operands on the stack: its loads, field reads and casts, inline. */
		private void inlineAccessor(MethodInsnNode made) {
			Body helper = resolve(made, code);
			List<Type> operands = CarrierDecisions.operandTypes(made);
			int[] temps = new int[operands.size()];
			for (int i = 0; i < temps.length; i++) {
				temps[i] = next;
				next += operands.get(i).getSize();
			}
			for (int i = temps.length - 1; i >= 0; i--) out.add(new VarInsnNode(operands.get(i).getOpcode(Opcodes.ISTORE), temps[i]));
			Map<Integer, Integer> slots = new HashMap<>();
			int size = 0;
			for (int i = 0; i < operands.size(); i++) {
				slots.put(size, temps[i]);
				size += operands.get(i).getSize();
			}
			stack += helper.method().maxStack + 2;
			for (AbstractInsnNode instruction : helper.method().instructions) {
				int opcode = instruction.getOpcode();
				if (opcode < 0 || opcode >= Opcodes.IRETURN && opcode <= Opcodes.ARETURN) continue;
				if (instruction instanceof VarInsnNode var) out.add(new VarInsnNode(opcode, slots.get(var.var)));
				else out.add(instruction.clone(Map.of()));
			}
		}

		private static List<Type> parameters(Body body) {
			List<Type> parameters = new ArrayList<>();
			if ((body.method().access & Opcodes.ACC_STATIC) == 0) parameters.add(Type.getObjectType(body.declarer()));
			parameters.addAll(List.of(Type.getArgumentTypes(body.method().desc)));
			return parameters;
		}
	}

	// ---------------------------------------------------------------------------------------------------------------

	private static MethodNode declared(ClassNode type, String name, String desc) {
		for (MethodNode method : type.methods) if (method.name.equals(name) && method.desc.equals(desc)) return method;
		return null;
	}

	private static String member(MethodInsnNode call) {
		return "L" + call.owner + ";" + call.name + call.desc;
	}

	private static boolean annotated(MethodNode method, String desc) {
		for (List<AnnotationNode> list : Arrays.asList(method.visibleAnnotations, method.invisibleAnnotations))
			if (list != null) for (AnnotationNode annotation : list) if (annotation.desc.equals(desc)) return true;
		return false;
	}

	private static void set(AnnotationNode annotation, String key, Object value) {
		if (annotation.values == null) annotation.values = new ArrayList<>();
		for (int i = 0; i + 1 < annotation.values.size(); i += 2) if (key.equals(annotation.values.get(i))) {
			annotation.values.set(i + 1, value);
			return;
		}
		annotation.values.add(key);
		annotation.values.add(value);
	}

	private static void remove(AnnotationNode annotation, String key) {
		if (annotation.values == null) return;
		for (int i = 0; i + 1 < annotation.values.size(); i += 2) if (key.equals(annotation.values.get(i))) {
			annotation.values.remove(i + 1);
			annotation.values.remove(i);
			return;
		}
	}
}
