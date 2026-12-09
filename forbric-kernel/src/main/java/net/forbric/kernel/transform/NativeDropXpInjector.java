/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.transform;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

import net.forbric.api.Ecosystem;
import net.forbric.kernel.classloading.ForbricClassLoader;
import net.forbric.kernel.mixin.NativeGameReferences;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;
import net.forbric.kernel.util.ForbricSwitches;

/**
 * A block's own {@code spawnAfterBreak} is handed the {@code dropXp} its own game hands it where a block's resources drop.
 *
 * <p>Vanilla's {@code Block.dropResources} (all three overloads) ends with {@code state.spawnAfterBreak(level, pos, tool, true)},
 * and a block's experience is what its {@code spawnAfterBreak} pops on that {@code true}: vanilla's ores through
 * {@code tryDropExperience}, a Fabric mod's block through whatever its override does on its {@code dropXp} branch. NeoForge
 * split that contract: its {@code dropResources} hands everything to {@code CommonHooks.handleBlockDrops}, which takes the
 * experience from {@code BlockDropsEvent} — {@code processBlockExperience} over the block's {@code getExpDrop}, an extension
 * method NeoForge's own copies of those ores override — and calls {@code spawnAfterBreak(…, false)}. In NeoForge's game the
 * parameter is dead (every game override only forwards it); a Fabric block's override that pops its experience on it pops
 * nothing, and the block, which knows nothing of {@code getExpDrop}, has no experience at all.
 *
 * <p>So {@code handleBlockDrops}'s constant {@code false} becomes the block's own answer
 * ({@code KernelDropExperience.dropXp(state)}): {@code true} exactly when the body a break runs — the first class from the
 * block's up declaring {@code spawnAfterBreak} — is the code of an ecosystem whose native {@code Block.dropResources} hands it a
 * constant {@code true} (read from that game's native {@code Block}: vanilla's, so Fabric's; NeoForge's does not), and that body,
 * or one of the same ecosystem it forwards {@code dropXp} to, reads {@code dropXp} for anything but handing it on. The game's
 * own overrides it forwards to must not read it either, so handing {@code true} changes nothing but what the mod's code sees.
 * The drops event's starting experience ({@code KernelDropExperience.startingExperience(event)}, right after the event is
 * constructed and before any listener runs) stands only for what the native game drops besides the mod's own code: a game
 * class's {@code getExpDrop} stands for that class's own {@code spawnAfterBreak} experience, so it is kept where the mod's
 * override hands the break on to it (calls its parent's with {@code dropXp}, or {@code true}) and dropped where the override
 * does not — natively that experience never drops, and here it would drop on top of the mod's own. A {@code getExpDrop} the mod's
 * own class declares (multi-loader code compiled into a Fabric jar) is never called natively, so where the override reads
 * {@code dropXp} it is dropped to avoid double-dropping (or, if it overrides a game class's that the break is handed on to, the
 * two cannot be told apart and the block keeps NeoForge's contract); where the override does not read {@code dropXp} the block
 * keeps NeoForge's contract, consistent with a block declaring {@code getExpDrop} without overriding {@code spawnAfterBreak}.
 * The relay of {@code tryDropExperience} ({@code KernelServerDuties}) is skipped for a block whose starting
 * experience is dropped: natively its game's {@code tryDropExperience} is never reached.
 *
 * <p>Everything else stays NeoForge's: a block of the game, of NeoForge's ecosystem, or whose override does not read
 * {@code dropXp} is handed {@code false}, and every NeoForge listener still decides the event's experience from where it starts.
 * Nothing here knows a mod. The seams are found by shape: the one {@code BlockDropsEvent} {@code handleBlockDrops} constructs
 * and keeps in a local, and its one {@code BlockState.spawnAfterBreak} call on its own state parameter with a constant
 * {@code false}; anything else declines with a warning and leaves the hook as it is. {@code -Dforbric.nativeDropXp=off} keeps
 * NeoForge's contract.
 */
public final class NativeDropXpInjector implements ClassTransformer {
	public static final String PROPERTY = "forbric.nativeDropXp";
	public static final String RUNTIME = "net/forbric/kernel/runtime/KernelDropExperience";
	/** {@code (Object state)Z}: the dropXp a block's own spawnAfterBreak is handed. */
	public static final String DROP_XP = "dropXp";
	public static final String DROP_XP_DESC = "(Ljava/lang/Object;)Z";
	/** {@code (Object event)V}: the drops event starts from no experience where the block's own override stands for it. */
	public static final String STARTING = "startingExperience";
	public static final String STARTING_DESC = "(Ljava/lang/Object;)V";
	private static final String TARGET = "net.neoforged.neoforge.common.CommonHooks";
	private static final String HOOK = "handleBlockDrops";
	private static final String HOOK_DESC = "(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;"
			+ "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/block/entity/BlockEntity;Ljava/util/List;"
			+ "Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/item/ItemStack;)V";
	private static final String EVENT = "net/neoforged/neoforge/event/level/BlockDropsEvent";
	static final String BLOCK = "net/minecraft/world/level/block/Block";
	static final String SPAWN = "spawnAfterBreak";
	/** {@code BlockState.spawnAfterBreak}: what a game's {@code dropResources} calls. */
	static final String STATE_SPAWN_DESC = "(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;"
			+ "Lnet/minecraft/world/item/ItemStack;Z)V";
	/** A block's own {@code spawnAfterBreak}, which the state's calls. */
	static final String BLOCK_SPAWN_DESC = "(Lnet/minecraft/world/level/block/state/BlockState;" + STATE_SPAWN_DESC.substring(1);
	static final String EXP_DROP = "getExpDrop";
	static final String EXP_DROP_DESC = "(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/LevelAccessor;"
			+ "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/entity/BlockEntity;Lnet/minecraft/world/entity/Entity;"
			+ "Lnet/minecraft/world/item/ItemStack;)I";

	/** Set once the hook was rewritten: until then the game hands every block NeoForge's false and nothing here applies. */
	private static volatile boolean applied;

	public static boolean enabled() {
		return !"off".equalsIgnoreCase(ForbricSwitches.get(PROPERTY, "on"));
	}

	@Override public String name() {
		return "forbric-native-drop-xp";
	}

	@Override public AnchorSet anchors() {
		return enabled() ? AnchorSet.of(new AnchorSet.Anchor(TARGET, AnchorSet.Severity.REQUIRED,
				"a Fabric block's own spawnAfterBreak is handed dropXp=true where a block's resources drop, so the experience it pops itself drops"))
				: AnchorSet.scanned("native dropXp switched off (-D" + PROPERTY + "=off)");
	}

	@Override public byte[] transform(String name, byte[] bytes, TransformContext context) {
		if (!enabled() || !TARGET.equals(name) || bytes == null || bytes.length == 0) return bytes;
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, 0);
		if (!repair(node)) return bytes;
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		node.accept(writer);
		applied = true;
		ForbricLog.info("[Forbric/Experience] a block's own spawnAfterBreak is handed the dropXp its own game hands it where its resources "
				+ "drop, and the drops event starts from the experience the native game drops besides it");
		return writer.toByteArray();
	}

	static boolean repair(ClassNode node) {
		MethodNode hook = null;
		for (MethodNode method : node.methods)
			if (method.name.equals(HOOK) && method.desc.equals(HOOK_DESC) && (method.access & Opcodes.ACC_STATIC) != 0) hook = method;
		if (hook == null) return declined("its (ServerLevel, BlockPos, BlockState, BlockEntity, List, Entity, ItemStack) signature is absent");
		for (AbstractInsnNode insn : hook.instructions)
			if (insn instanceof MethodInsnNode call && call.owner.equals(RUNTIME)) return false;
		// The state the hook is handed: its third parameter, never stored to.
		Type[] parameters = Type.getArgumentTypes(hook.desc);
		int state = parameters[0].getSize() + parameters[1].getSize();
		for (AbstractInsnNode insn : hook.instructions)
			if (insn instanceof VarInsnNode store && store.getOpcode() == Opcodes.ASTORE && store.var == state)
				return declined("it stores another value over its block state");
		// The one spawnAfterBreak call, on that state, with a constant false.
		List<MethodInsnNode> spawns = new ArrayList<>();
		for (AbstractInsnNode insn : hook.instructions)
			if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKEVIRTUAL && call.name.equals(SPAWN)
					&& call.desc.equals(STATE_SPAWN_DESC)) spawns.add(call);
		if (spawns.size() != 1) return declined("it calls the state's spawnAfterBreak " + spawns.size() + " times, not once");
		MethodInsnNode spawn = spawns.getFirst();
		AbstractInsnNode constant = previous(spawn);
		if (constant == null || constant.getOpcode() != Opcodes.ICONST_0) return declined("it does not hand spawnAfterBreak a constant false");
		Frame<SourceValue>[] frames;
		try {
			frames = new Analyzer<>(new SourceInterpreter()).analyze(node.name, hook);
		} catch (AnalyzerException unreadable) {
			Caught.warn(unreadable, "[Forbric/Experience] could not follow NeoForge's block-drops hook; a block's own spawnAfterBreak keeps "
					+ "NeoForge's dropXp=false");
			return false;
		}
		Frame<SourceValue> atSpawn = frames[hook.instructions.indexOf(spawn)];
		SourceValue receiver = atSpawn == null ? null : atSpawn.getStack(atSpawn.getStackSize() - 5);
		if (receiver == null || receiver.insns.isEmpty() || !receiver.insns.stream()
				.allMatch(insn -> insn instanceof VarInsnNode load && load.getOpcode() == Opcodes.ALOAD && load.var == state))
			return declined("its spawnAfterBreak call is not made on the block state it is handed");
		SourceValue dropXpArg = atSpawn.getStack(atSpawn.getStackSize() - 1);
		if (dropXpArg == null || dropXpArg.insns.size() != 1 || !dropXpArg.insns.contains(constant))
			return declined("its spawnAfterBreak false argument does not come solely from that constant");
		// The one drops event, kept in a local right where it is constructed: its experience is what the hook pops.
		List<MethodInsnNode> events = new ArrayList<>();
		for (AbstractInsnNode insn : hook.instructions)
			if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESPECIAL && call.owner.equals(EVENT) && call.name.equals("<init>"))
				events.add(call);
		if (events.size() != 1) return declined("it constructs " + events.size() + " drops events, not one");
		AbstractInsnNode kept = next(events.getFirst());
		if (!(kept instanceof VarInsnNode event && event.getOpcode() == Opcodes.ASTORE))
			return declined("its drops event is not kept in a local right where it is constructed");
		if (hook.instructions.indexOf(kept) > hook.instructions.indexOf(spawn)) return declined("its drops event is constructed after spawnAfterBreak");

		InsnList own = new InsnList();
		own.add(new VarInsnNode(Opcodes.ALOAD, state));
		own.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RUNTIME, DROP_XP, DROP_XP_DESC, false));
		hook.instructions.insertBefore(constant, own);
		hook.instructions.remove(constant);
		InsnList starting = new InsnList();
		starting.add(new VarInsnNode(Opcodes.ALOAD, event.var));
		starting.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RUNTIME, STARTING, STARTING_DESC, false));
		hook.instructions.insert(kept, starting);
		return true;
	}

	private static AbstractInsnNode previous(AbstractInsnNode insn) {
		for (AbstractInsnNode i = insn == null ? null : insn.getPrevious(); i != null; i = i.getPrevious()) if (i.getOpcode() >= 0) return i;
		return null;
	}

	private static AbstractInsnNode next(AbstractInsnNode insn) {
		for (AbstractInsnNode i = insn == null ? null : insn.getNext(); i != null; i = i.getNext()) if (i.getOpcode() >= 0) return i;
		return null;
	}

	private static boolean declined(String reason) {
		ForbricLog.warn("[Forbric/Experience] NeoForge's block-drops hook keeps handing every block's spawnAfterBreak dropXp=false, so a "
				+ "Fabric block's own experience does not drop: %s", reason);
		return false;
	}

	// ---------------------------------------------------------------------------------------------------------------
	// While the game runs: what one block class is handed

	/**
	 * What {@code handleBlockDrops} does for a block class: the {@code dropXp} its own {@code spawnAfterBreak} is handed, and
	 * whether the drops event keeps the experience it starts from.
	 */
	public record Verdict(boolean dropXp, boolean keepsStart) {
	}

	/** NeoForge's contract: dropXp=false, and the event's experience as NeoForge computes it. */
	public static final Verdict CARRIER = new Verdict(false, true);

	/** The verdict for {@code block}'s class; NeoForge's contract until the hook is rewritten, and for anything not a block. */
	public static Verdict verdict(Class<?> block) {
		if (block == null || !applied || !enabled()) return CARRIER;
		return verdicts.get(block);
	}

	private static volatile ClassValue<Verdict> verdicts = newVerdicts();

	private static ClassValue<Verdict> newVerdicts() {
		return new ClassValue<>() {
			@Override protected Verdict computeValue(Class<?> type) {
				try {
					Verdict verdict = judge(type);
					if (!verdict.equals(CARRIER)) ForbricLog.info("[Forbric/Experience] %s: its own spawnAfterBreak is handed dropXp=%s, and the "
							+ "drops event %s", type.getName(), verdict.dropXp(), verdict.keepsStart() ? "keeps the experience it starts from"
									: "starts from none (natively the game's own experience for it is never reached)");
					return verdict;
				} catch (LinkageError | RuntimeException unreadable) {
					Caught.warn(unreadable, "[Forbric/Experience] could not read how %s's spawnAfterBreak takes dropXp; it keeps NeoForge's dropXp=false",
							type.getName());
					return CARRIER;
				}
			}
		};
	}

	/** Test seam: whose code a class is, in place of the kernel's loader; null puts it back. */
	private static volatile Function<Class<?>, Ecosystem> ecosystemsForTest;
	/** Test seam: each ecosystem's native {@code Block}, in place of the native references; null puts them back. */
	private static volatile Function<Ecosystem, ClassNode> nativeBlocksForTest;

	/**
	 * Test seam: {@code ecosystems} and {@code nativeBlocks} answer in place of the kernel's loader and the native references,
	 * and the hook counts as rewritten when {@code applied}; nulls (and false) put all three back. Verdicts already given are
	 * forgotten either way.
	 */
	static void sourcesForTest(Function<Class<?>, Ecosystem> ecosystems, Function<Ecosystem, ClassNode> nativeBlocks, boolean applied) {
		ecosystemsForTest = ecosystems;
		nativeBlocksForTest = nativeBlocks;
		NativeDropXpInjector.applied = applied;
		HANDS.clear();
		verdicts = newVerdicts();
	}

	/**
	 * The verdict for {@code type}, read off its classes' own bytes (served by their loaders, before mixin weaving).
	 *
	 * <p>A class of the game or of a library has only such classes above it: the game's own {@code spawnAfterBreak} runs,
	 * which is NeoForge's contract. Otherwise the body a break runs is the first class from {@code type} up declaring it; when
	 * that is the code of an ecosystem whose native game hands it {@code true}, the chain is followed from it through every class
	 * of such an ecosystem it hands {@code dropXp} (or {@code true}) on to, and the rest — the game's — must not read it.
	 */
	static Verdict judge(Class<?> type) {
		if (ecosystemOf(type) == null) return CARRIER;
		Map<Class<?>, ClassNode> read = new HashMap<>();
		Class<?> at = type;
		MethodNode body = null;
		for (; at != null; at = at.getSuperclass()) {
			if (ecosystemOf(at) == null) return CARRIER;
			body = declared(at, SPAWN, BLOCK_SPAWN_DESC, read);
			if (body != null) break;
		}
		if (at == null || !handsTrue(ecosystemOf(at))) return CARRIER;
		boolean reads = false, reachesGame = false;
		for (int guard = 0; guard < 64; guard++) {
			Shape shape = shape(at, body);
			reads |= shape.reads();
			if (!shape.handsOn()) break;
			Class<?> up = at.getSuperclass();
			MethodNode next = null;
			for (; up != null; up = up.getSuperclass()) if ((next = declared(up, SPAWN, BLOCK_SPAWN_DESC, read)) != null) break;
			if (up == null) break;
			Ecosystem ecosystem = ecosystemOf(up);
			if (ecosystem != null && handsTrue(ecosystem)) {
				at = up;
				body = next;
				continue;
			}
			// The game's own (or code of a game that hands false): handing it true must change nothing.
			if (!inert(up, next, read)) return CARRIER;
			reachesGame = true;
			break;
		}
		// The event starts from the block's getExpDrop: the mod's own (never called natively), or the game's, which stands for
		// the game's own spawnAfterBreak experience.
		Class<?> own = null, game = null;
		for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
			if (declared(c, EXP_DROP, EXP_DROP_DESC, read) == null) continue;
			Ecosystem ecosystem = ecosystemOf(c);
			if (ecosystem != null && handsTrue(ecosystem)) {
				if (own == null) own = c;
			} else {
				game = c;
				break;
			}
		}
		boolean keepsStart;
		if (own == null) keepsStart = game == null || reachesGame;
		else if (!reads || (game != null && reachesGame)) return CARRIER;
		else keepsStart = false;
		return new Verdict(reads, keepsStart);
	}

	/** What one class's {@code spawnAfterBreak} does with {@code dropXp}: reads it for anything but handing it on, and asks its parent's. */
	record Shape(boolean reads, boolean handsOn) {
	}

	static Shape shape(Class<?> owner, MethodNode method) {
		String self = owner.getName().replace('.', '/');
		int slot = (method.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
		Type[] parameters = Type.getArgumentTypes(method.desc);
		for (int i = 0; i < parameters.length - 1; i++) slot += parameters[i].getSize();
		boolean reads = false, handsOn = false;
		Frame<SourceValue>[] frames = null;
		int index = 0;
		for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext(), index++) {
			if (insn instanceof VarInsnNode local && local.var == slot) {
				if (local.getOpcode() != Opcodes.ILOAD || !parentCall(next(insn), self)) reads = true;
			} else if (insn instanceof IincInsnNode increment && increment.var == slot) {
				reads = true;
			} else if (parentCall(insn, self)) {
				if (frames == null) frames = analyze(self, method);
				Frame<SourceValue> frame = frames[index];
				if (frame != null && !constantTop(frame, Opcodes.ICONST_0)) handsOn = true;
			}
		}
		return new Shape(reads, handsOn);
	}

	private static Frame<SourceValue>[] analyze(String owner, MethodNode method) {
		try {
			return new Analyzer<>(new SourceInterpreter()).analyze(owner, method);
		} catch (AnalyzerException unreadable) {
			throw new IllegalStateException("could not follow " + owner + "." + method.name + method.desc, unreadable);
		}
	}

	/** Whether the top-of-stack value at {@code frame} comes solely from instructions with {@code opcode}. */
	private static boolean constantTop(Frame<SourceValue> frame, int opcode) {
		if (frame == null || frame.getStackSize() < 1) return false;
		SourceValue argument = frame.getStack(frame.getStackSize() - 1);
		return argument != null && !argument.insns.isEmpty()
				&& argument.insns.stream().allMatch(src -> src.getOpcode() == opcode);
	}

	private static boolean parentCall(AbstractInsnNode insn, String self) {
		return insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESPECIAL && call.name.equals(SPAWN)
				&& call.desc.equals(BLOCK_SPAWN_DESC) && !call.owner.equals(self);
	}

	/** Whether the chain from {@code at} (the game's) never reads dropXp for anything but handing it on. */
	private static boolean inert(Class<?> at, MethodNode body, Map<Class<?>, ClassNode> read) {
		for (int guard = 0; guard < 64 && at != null; guard++) {
			Shape shape = shape(at, body);
			if (shape.reads()) return false;
			if (!shape.handsOn()) return true;
			Class<?> up = at.getSuperclass();
			MethodNode next = null;
			for (; up != null; up = up.getSuperclass()) if ((next = declared(up, SPAWN, BLOCK_SPAWN_DESC, read)) != null) break;
			at = up;
			body = next;
		}
		return true;
	}

	/** {@code type}'s own {@code name(desc)} with a body, read from the bytes its loader serves for it; null when it declares none. */
	private static MethodNode declared(Class<?> type, String name, String desc, Map<Class<?>, ClassNode> read) {
		ClassNode node = read.computeIfAbsent(type, NativeDropXpInjector::node);
		if (node == null) throw new IllegalStateException("the class file of " + type.getName() + " cannot be read");
		for (MethodNode method : node.methods)
			if (method.name.equals(name) && method.desc.equals(desc) && method.instructions != null && method.instructions.size() > 0) return method;
		return null;
	}

	private static ClassNode node(Class<?> type) {
		String path = type.getName().replace('.', '/') + ".class";
		ClassLoader loader = type.getClassLoader();
		try (InputStream in = loader == null ? ClassLoader.getSystemResourceAsStream(path) : loader.getResourceAsStream(path)) {
			if (in == null) return null;
			ClassNode node = new ClassNode();
			new ClassReader(in.readAllBytes()).accept(node, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
			return node;
		} catch (IOException unreadable) {
			Caught.expected(unreadable);
			return null;
		}
	}

	/** Whose code {@code type} is, as the kernel's loader recorded the jar it came from; null for the game, a library or the JDK. */
	private static Ecosystem ecosystemOf(Class<?> type) {
		Function<Class<?>, Ecosystem> seam = ecosystemsForTest;
		if (seam != null) return seam.apply(type);
		return type.getClassLoader() instanceof ForbricClassLoader loader ? loader.ecosystemOfClass(type) : null;
	}

	private static final Map<Ecosystem, Boolean> HANDS = new ConcurrentHashMap<>();

	/** Whether {@code ecosystem}'s native game hands a block's spawnAfterBreak a constant true where its resources drop. */
	private static boolean handsTrue(Ecosystem ecosystem) {
		return ecosystem != null && HANDS.computeIfAbsent(ecosystem, e -> {
			Function<Ecosystem, ClassNode> seam = nativeBlocksForTest;
			ClassNode block = seam != null ? seam.apply(e) : NativeGameReferences.reference(e, BLOCK);
			if (block == null) ForbricLog.warn("[Forbric/Experience] there is no native Block of %s to read what its game hands a block's "
					+ "spawnAfterBreak; its blocks keep NeoForge's dropXp=false", e.displayName());
			return handsTrue(block);
		});
	}

	/**
	 * Whether a game's native {@code Block} hands a block's {@code spawnAfterBreak} a constant true wherever its
	 * {@code dropResources} drops a block's resources (vanilla's: all three overloads; NeoForge's calls it from none).
	 */
	static boolean handsTrue(ClassNode nativeBlock) {
		if (nativeBlock == null) return false;
		int calls = 0;
		for (MethodNode method : nativeBlock.methods) {
			if (!method.name.equals("dropResources") || (method.access & Opcodes.ACC_STATIC) == 0 || method.instructions == null) continue;
			Frame<SourceValue>[] frames = null;
			int index = 0;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext(), index++) {
				if (!(insn instanceof MethodInsnNode call) || !call.name.equals(SPAWN) || !call.desc.equals(STATE_SPAWN_DESC)) continue;
				if (frames == null) {
					try {
						frames = new Analyzer<>(new SourceInterpreter()).analyze(nativeBlock.name, method);
					} catch (AnalyzerException unreadable) {
						Caught.warn(unreadable, "[Forbric/Experience] could not follow %s.%s%s; its blocks keep NeoForge's dropXp=false",
								nativeBlock.name, method.name, method.desc);
						return false;
					}
				}
				Frame<SourceValue> frame = frames[index];
				if (frame == null) continue;
				if (!constantTop(frame, Opcodes.ICONST_1)) return false;
				calls++;
			}
		}
		return calls > 0;
	}
}
