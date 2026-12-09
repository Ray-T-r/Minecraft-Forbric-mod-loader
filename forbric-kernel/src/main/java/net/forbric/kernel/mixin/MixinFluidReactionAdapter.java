/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static net.forbric.kernel.mixin.MixinPlayerWorldCallbackAdapter.*;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;
import net.forbric.api.Ecosystem;
import net.forbric.api.ForeignType;
import net.forbric.kernel.util.ForbricLog;

/**
 * Runs a Fabric mod's fluid callbacks on {@code shouldSpreadLiquid} where vanilla runs them, on a liquid block whose
 * neighbour change asks NeoForge's fluid interaction registry instead ({@link #neighbourChangeOnly}): by asking vanilla's
 * method itself again on the neighbour change ({@link #replay}), so every handler in it runs as compiled — one that
 * captures the method's locals (Better Nether's blue obsidian) as much as a HEAD, TAIL or reaction-point one; with
 * {@link #REPLAY_PROPERTY} off, by a per-handler wrap that runs a copy of one TAIL, reaction-point or HEAD handler
 * (fabric-block-api's flow veto, Create Fly's fluid reaction).
 *
 * <p>Because NeoForge's {@code LiquidBlock.shouldSpreadLiquid} is vanilla's bytecode and does not post
 * {@code BlockEvent.FluidPlaceBlockEvent} (whereas NeoForge's {@code FluidInteractionRegistry} does), {@link #afterMixin}
 * routes {@code shouldSpreadLiquid}'s own {@code Level.setBlockAndUpdate} calls through
 * {@code EventHooks.fireFluidPlaceBlockEvent(level, pos, pos, state)} after Mixin weaving, preserving every injection
 * point and local slot during weaving while ensuring replayed (and placed) vanilla lava reactions still fire NeoForge's
 * event and honour a listener's state override.
 *
 * <p>Known semantic differences when the replay is active (any Fabric mixin binds {@code shouldSpreadLiquid}):
 * <ul>
 *   <li>Vanilla's {@code shouldSpreadLiquid} tests water by {@code FluidTags.WATER}, whereas NeoForge's
 *       {@code FluidInteractionRegistry} tests by {@code FluidType}. A NeoForge mod fluid tagged
 *       {@code #minecraft:water} therefore triggers vanilla's obsidian/cobblestone reaction on a neighbour change too
 *       (matching placement, where NeoForge's base already calls {@code shouldSpreadLiquid}), whereas native NeoForge's
 *       neighbour change does not trigger it.</li>
 *   <li>Vanilla's lava reactions (and Fabric hooks in {@code shouldSpreadLiquid}) decide across all
 *       {@code POSSIBLE_FLOW_DIRECTIONS} before NeoForge's registry runs on a neighbour change (matching placement),
 *       whereas native NeoForge's registry checks every interaction per direction.</li>
 *   <li>A NeoForge mod's own injector on {@code shouldSpreadLiquid}, which native NeoForge runs on placement alone,
 *       also runs on a neighbour change when a Fabric mixin enables the replay.</li>
 * </ul>
 *
 * <p>Two older rewrites served the merged base, whose placement asked MinecraftForge's registry and whose neighbour change
 * asked NeoForge's, so neither host called {@code shouldSpreadLiquid}: a TAIL handler wrapped into both registry calls, and
 * a reaction-point handler moved whole into both registries' {@code canInteract}. Both needed placement to ask a registry;
 * NeoForge's own base asks {@code shouldSpreadLiquid} there, so they never applied and went with the merged base.
 */
public final class MixinFluidReactionAdapter {
	static final String LIQUID = "net/minecraft/world/level/block/LiquidBlock";
	static final String FLUID_STATE = "net/minecraft/world/level/material/FluidState";
	static final String CALLBACK = "org/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable";
	static final String OPERATION = "com/llamalad7/mixinextras/injector/wrapoperation/Operation";
	static final String HANDLER = "(L" + LEVEL + ";" + POS + STATE + CIR + ")V";
	static final String INTERACT = "(L" + LEVEL + ";" + POS + ")Z";
	/**
	 * The native method the fluid callbacks are written for, however their selectors spell it. Its bare name stays a
	 * string of the kernel (joined at class initialisation, not folded into one constant): the uncalled-method census
	 * reads a kernel string naming a method as a repair that may make its callbacks run, and these adapters are that
	 * repair for shouldSpreadLiquid — without it, MixinFit would call the very callbacks they relocate dead.
	 */
	static final String SPREAD = String.join("", "shouldSpreadLiquid", "(L" + LEVEL + ";" + POS + STATE + ")Z");
	/** NeoForge's fluid interaction registry, the one its liquid block's neighbour change asks. */
	static final List<String> REGISTRIES = List.of(ForeignType.FLUID_INTERACTION_REGISTRY.internal(Ecosystem.NEOFORGE));
	/**
	 * Off: no wrap on a neighbour change for a base whose placement asks vanilla's {@code shouldSpreadLiquid} and whose
	 * neighbour change asks a registry ({@link #neighbourChangeOnly}); the handler then runs on placement only.
	 */
	public static final String NEIGHBOUR_PROPERTY = "forbric.fluidReactionNeighbourChange";
	/**
	 * Off, where the per-handler wraps are written ({@link #REPLAY_PROPERTY} off): a HEAD handler gets no wrap on a
	 * neighbour change (the TAIL and reaction-point wraps stay); it then runs on placement only, as NeoForge's base runs it.
	 * The replay runs every handler in vanilla's method, a HEAD one included, and does not read it.
	 */
	public static final String HEAD_PROPERTY = "forbric.fluidReactionNeighbourChange.head";
	/**
	 * Off: the neighbour change gets the per-handler wraps instead of the replay of vanilla's method ({@link #replay}): a copy
	 * of one TAIL, reaction-point or HEAD handler per mixin, and nothing for a handler they cannot carry (one that captures
	 * the method's locals, or sits at any other point), which then runs on placement alone.
	 */
	public static final String REPLAY_PROPERTY = "forbric.fluidReactionNeighbourChange.replay";
	/** The replay's wrap of the neighbour change's registry question, one in each Fabric mixin that binds the method. */
	static final String REPLAY = "forbric$neighbourFluidReplay";
	static final String OVERWRITE = "Lorg/spongepowered/asm/mixin/Overwrite;";
	static final String RUNTIME = "net/forbric/kernel/runtime/KernelFluidReactions";
	/** Makes the outermost of the chained replay wraps the one that asks ({@link #replay}). */
	static final String REPLAYS = "net/forbric/kernel/runtime/KernelFluidReplay";
	static final String REACHES = "(L" + LIQUID + ";L" + LEVEL + ";" + POS + ")Z";
	static final String TICK = "L" + LEVEL + ";scheduleTick(" + POS + "Lnet/minecraft/world/level/material/Fluid;I)V";
	static final String EVENT_HOOKS = "net/neoforged/neoforge/event/EventHooks";
	static final String FIRE_FLUID_PLACE = "fireFluidPlaceBlockEvent";
	static final String LEVEL_ACCESSOR = "net/minecraft/world/level/LevelAccessor";
	static final String FIRE_FLUID_PLACE_DESC = "(L" + LEVEL_ACCESSOR + ";" + POS + POS + STATE + ")" + STATE;
	static final String SET_BLOCK = "setBlockAndUpdate";
	static final String SET_BLOCK_DESC = "(" + POS + STATE + ")Z";
	static final String SET_FLUID_BLOCK = "forbric$setFluidBlock";
	private MixinFluidReactionAdapter() { }

	static boolean neighbourChangeEnabled() {
		return !"off".equalsIgnoreCase(net.forbric.kernel.util.ForbricSwitches.get(NEIGHBOUR_PROPERTY, "on"));
	}

	static boolean headEnabled() {
		return !"off".equalsIgnoreCase(net.forbric.kernel.util.ForbricSwitches.get(HEAD_PROPERTY, "on"));
	}

	static boolean replayEnabled() {
		return !"off".equalsIgnoreCase(net.forbric.kernel.util.ForbricSwitches.get(REPLAY_PROPERTY, "on"));
	}

	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		return adapt(mixin, targets, natives(mixin));
	}

	/** {@code natives} gives the class the mod was compiled against ({@link NativeGameReferences}), or null where there is none. */
	static int adapt(ClassNode mixin, Function<String, ClassNode> targets, Function<String, ClassNode> natives) {
		int changed = repair(mixin, targets, natives);
		if (changed > 0) ForbricLog.info("[Forbric/Mixin] fluid reaction callbacks now follow the native interaction sites");
		return changed;
	}

	/** The rewrite alone; {@link MixinPlayerWorldCallbackAdapter#asLoaded} also runs it for the preflight census. */
	static int repair(ClassNode mixin, Function<String, ClassNode> targets) {
		return repair(mixin, targets, natives(mixin));
	}

	private static int repair(ClassNode mixin, Function<String, ClassNode> targets, Function<String, ClassNode> natives) {
		if (!MixinPlayerWorldCallbackAdapter.enabled() || mixin.methods.stream().anyMatch(m -> m.name.endsWith("$forbricOriginal")
				|| m.name.equals(REPLAY))) return 0;
        if (!MixinCallbackShape.targets(mixin, LIQUID)) return 0;
        return neighbourChangeOnly(mixin, targets, natives);
	}

	private static Function<String, ClassNode> natives(ClassNode mixin) {
		return owner -> NativeGameReferences.reference(MixinStubRebind.ecosystemOf(mixin.name), owner);
	}

	/**
	 * The registry's answer decides the fluid tick: true (handled) jumps past the host's one scheduleTick. A wrap answers
	 * true for a cell a callback converted, so it must keep meaning "handled" there.
	 */
	private static boolean handledSkipsTick(MethodNode host, MethodInsnNode call) {
		return count(host,TICK)==1&&next(call) instanceof JumpInsnNode skip&&skip.getOpcode()==Opcodes.IFNE
				&&index(host,skip)<=index(host,first(host,TICK))&&index(host,first(host,TICK))<=index(host,skip.label);
	}

	/**
	 * {@code @WrapOperation} of the registry's {@code call} in {@code host}: the registry first; where it answers "not
	 * handled", the TAIL handler {@code callee} runs as at the end of {@code shouldSpreadLiquid}, with a callback holding the
	 * {@code true} it was about to return, and its answer, negated, is the registry's.
	 */
	private static MethodNode unhandledWrap(ClassNode mixin, String name, MethodNode host, MethodInsnNode call, MethodNode callee) {
		MethodNode wrap = new MethodNode(Opcodes.ACC_PRIVATE, name, "(L"+LEVEL+";"+POS+"L"+OPERATION+";)Z",null,null);
		wrap.visibleAnnotations = new ArrayList<>(List.of(wrapOperation(host.name+host.desc,at("L"+call.owner+";"+call.name+call.desc))));
		InsnList code=wrap.instructions;
		askRegistry(code);
		LabelNode handled=new LabelNode();code.add(new JumpInsnNode(Opcodes.IFNE,handled));
		callback(code,4);
		code.add(new VarInsnNode(Opcodes.ALOAD,0));code.add(new VarInsnNode(Opcodes.ALOAD,1));code.add(new VarInsnNode(Opcodes.ALOAD,2));
		state(code,1,2);code.add(new VarInsnNode(Opcodes.ALOAD,4));
		code.add(new MethodInsnNode(Opcodes.INVOKESPECIAL,mixin.name,callee.name,callee.desc,false));
		code.add(new VarInsnNode(Opcodes.ALOAD,4));code.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,CALLBACK,"getReturnValueZ","()Z",false));
		code.add(new InsnNode(Opcodes.ICONST_1));code.add(new InsnNode(Opcodes.IXOR));code.add(new InsnNode(Opcodes.IRETURN));
		code.add(handled);code.add(new FrameNode(Opcodes.F_SAME,0,null,0,null));code.add(new InsnNode(Opcodes.ICONST_1));code.add(new InsnNode(Opcodes.IRETURN));
		wrap.maxStack=6;wrap.maxLocals=5;
		return wrap;
	}

	/** {@code operation.call(level, pos)} as a boolean on the stack: the registry's own answer, its interaction made. */
	private static void askRegistry(InsnList code) {
		code.add(new VarInsnNode(Opcodes.ALOAD,3)); code.add(new InsnNode(Opcodes.ICONST_2));code.add(new TypeInsnNode(Opcodes.ANEWARRAY,"java/lang/Object"));
		for(int n=0;n<2;n++){code.add(new InsnNode(Opcodes.DUP));code.add(new InsnNode(Opcodes.ICONST_0+n));code.add(new VarInsnNode(Opcodes.ALOAD,n+1));code.add(new InsnNode(Opcodes.AASTORE));}
		code.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE,OPERATION,"call","([Ljava/lang/Object;)Ljava/lang/Object;",true));
		code.add(new TypeInsnNode(Opcodes.CHECKCAST,"java/lang/Boolean"));code.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,"java/lang/Boolean","booleanValue","()Z",false));
	}

	/**
	 * A base that asks vanilla's {@code shouldSpreadLiquid} on placement and a registry on a neighbour change: NeoForge
	 * 26.2.0.93's {@code LiquidBlock} (javap: {@code onPlace} calls {@code shouldSpreadLiquid} at offset 4, {@code neighborChanged}
	 * calls {@code FluidInteractionRegistry.canInteract} at offset 2 and never {@code shouldSpreadLiquid}). Vanilla asks
	 * {@code shouldSpreadLiquid} in both, so a Fabric handler in it runs on placement and on a neighbour change; here it binds
	 * as compiled and runs on placement alone. Carpet's renewable blackstone (a TAIL hook) and renewable deepslate (a hook
	 * before {@code FluidState.isSource}, vanilla's lava-meets-water reaction) left lava under blue ice as lava, and flowing
	 * lava below zero beside water as cobblestone, whenever the block beside it was the one that changed.
	 *
	 * <p>By default the neighbour change asks vanilla's method itself again ({@link #replay}), which runs every handler in it
	 * as compiled. With {@link #REPLAY_PROPERTY} off, one handler per mixin is carried instead: the handler keeps its
	 * injector, and a copy of it ({@code $forbricOriginal}, {@code @Unique}) runs from a new
	 * {@code @WrapOperation} of the neighbour change's registry call, where vanilla would have run it: a TAIL handler where
	 * the registry answers "not handled" ({@link #unhandledWrap}); the reaction-point handler before the registry, when
	 * vanilla's walk reaches the point for this cell ({@code KernelFluidReactions.reachesWaterReaction}), with a fresh
	 * callback as Mixin's own at an INVOKE point; a HEAD handler before the registry every time, as vanilla enters
	 * {@code shouldSpreadLiquid} on every neighbour change, with a fresh callback as Mixin's own at HEAD. If the reaction-point
	 * or HEAD handler cancels, its answer, negated, is the registry's and the registry's interaction does not run (a HEAD
	 * cancel with false: no tick and no reaction, as natively), else the registry runs as written. One such handler per
	 * mixin (a TAIL or reaction-point handler first, a HEAD handler only where the mixin has neither), an instance
	 * {@code @Inject} that Mixin binds to {@code shouldSpreadLiquid} alone, no slice or group; only a mixin known to be a
	 * Fabric mod's (on NeoForge a NeoForge mod's runs on placement alone too, and
	 * a mixin whose family is not known — a config two families claim — is left alone, as {@link MixinShearsRelay} and
	 * {@link FabricItemDamageMixinAdapter} leave it). Placement and the neighbour change
	 * must each make their one call, and the registry's answer must skip the tick. {@link #NEIGHBOUR_PROPERTY} off leaves the
	 * handler as compiled; {@link #HEAD_PROPERTY} off leaves a HEAD handler alone where the per-handler wraps are written.
	 *
	 * <p>On the merged base {@code NativeEntryRelay} served a HEAD handler instead: nothing there called
	 * {@code shouldSpreadLiquid}, so it asked the method again in both hosts. NeoForge's base calls it on placement, so that
	 * relay plans nothing here, and this HEAD wrap carries the neighbour change.
	 */
	private static int neighbourChangeOnly(ClassNode mixin, Function<String, ClassNode> targets, Function<String, ClassNode> natives) {
		if (!neighbourChangeEnabled() || MixinStubRebind.ecosystemOf(mixin.name) != Ecosystem.FABRIC) return 0;
		ClassNode liquid = targets.apply(LIQUID);
		if (liquid == null) return 0;
		MethodNode onPlace = named(liquid, "onPlace"), changed = named(liquid, "neighborChanged");
		if (onPlace == null || changed == null || spreadCalls(onPlace) != 1 || !registryCalls(onPlace).isEmpty()) return 0;
		List<MethodInsnNode> asked = registryCalls(changed);
		if (asked.size() != 1 || spreadCalls(changed) != 0 || !handledSkipsTick(changed, asked.getFirst())) return 0;
		if (replayEnabled()) return replay(mixin, liquid, changed, asked.getFirst(), natives);
		Predicate<MethodNode> callback = m -> MixinCallbackShape.shape(m, HANDLER) && MixinCallbackShape.instance(m)
				&& MixinCallbackShape.kind(m, "Inject") && MixinCallbackShape.binds(m, liquid, SPREAD);
		MethodNode handler = MixinCallbackShape.unique(mixin, m -> callback.test(m) && (MixinCallbackShape.plainPoint(m, "TAIL", null) || reactionPoint(m)));
		if (handler == null && headEnabled()) handler = MixinCallbackShape.unique(mixin, m -> callback.test(m) && MixinCallbackShape.plainPoint(m, "HEAD", null));
		if (handler == null || !HANDLER.equals(handler.desc)) return 0;
		boolean tail = MixinCallbackShape.plainPoint(handler, "TAIL", null), head = MixinCallbackShape.plainPoint(handler, "HEAD", null);
		MethodNode copy = MixinShearsRelay.copyOf(handler, handler.name + "$forbricOriginal");
		copy.access = (handler.access & ~(Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PRIVATE;
		copy.visibleAnnotations = new ArrayList<>(List.of(new AnnotationNode("Lorg/spongepowered/asm/mixin/Unique;")));
		mixin.methods.add(copy);
		MethodInsnNode call = asked.getFirst();
		String name = "forbric$neighbourFluidReaction";
		mixin.methods.add(tail ? unhandledWrap(mixin, name, changed, call, copy) : reactionWrap(mixin, name, changed, call, copy, !head));
		ForbricLog.info("[Forbric/Mixin] %s: %s now also runs on a neighbour change, at %s's canInteract in %s — the base's "
				+ "placement asks vanilla's shouldSpreadLiquid, where it binds as compiled, and its neighbour change asks the registry",
				mixin.name.replace('/', '.'), handler.name, call.owner.substring(call.owner.lastIndexOf('/') + 1), changed.name);
		return 1;
	}

	/**
	 * The neighbour change asks vanilla's {@code shouldSpreadLiquid} itself again, ahead of the registry question, as vanilla's
	 * neighbour change asks it: every handler a mixin binds in it then runs as compiled, at its own point, handed what it
	 * captures there — {@code @Local}s and {@code locals = CAPTURE_*} included, which exist only inside vanilla's method and
	 * which no handler moved to the registry question could be handed (Better Nether's blue obsidian: an {@code @Inject} at
	 * the method's first {@code setBlockAndUpdate} capturing five of its locals; lava over soul soil whose neighbour became
	 * water turned into the registry's obsidian). The method's own answer decides as vanilla's does: false (it reacted, or a
	 * handler vetoed) is "handled", so neither the registry's interactions nor the tick run; true lets the registry decide
	 * as written, so a NeoForge mod's interaction still runs and an unhandled cell still ticks. NeoForge registers vanilla's
	 * reactions in its registry under vanilla's conditions, so a cell vanilla's method left alone is one they leave alone too.
	 *
	 * <p>Every Fabric mixin of the block with a member Mixin binds to the method (any injector, or an {@code @Overwrite})
	 * carries the same {@code @WrapOperation} ({@link #REPLAY}), and the per-handler wraps are not written: the replay
	 * already runs those handlers, and both would run them twice. The wraps chain on the one call; the outermost asks and
	 * marks the {@code (level, pos)} pair it let through ({@code KernelFluidReplay}, matched by level identity and
	 * {@code Objects.equals} on {@code pos} so an intervening wrap passing {@code pos.immutable()} still hands on), so the
	 * others hand the question on unasked and no mixin that fails to apply takes the replay with it. Where the class the mod
	 * was compiled against is at hand, its neighbour change must ask the method, once: that is what makes the replay native.
	 * Known semantic differences vs native NeoForge on a neighbour change when replay is active: (1) vanilla's method tests
	 * water by {@code FluidTags.WATER} while NeoForge's registry tests by {@code FluidType}, so a NeoForge mod fluid tagged
	 * {@code #minecraft:water} reacts to obsidian/cobblestone on a neighbour change too (as on placement); (2) vanilla's
	 * lava rules and Fabric hooks decide across all flow directions before NeoForge's registry runs; (3) a NeoForge mod's
	 * own injector in {@code shouldSpreadLiquid} also runs on a neighbour change. NeoForge's
	 * {@code BlockEvent.FluidPlaceBlockEvent} is preserved by {@link #afterMixin}.
	 */
	private static int replay(ClassNode mixin, ClassNode liquid, MethodNode changed, MethodInsnNode call, Function<String, ClassNode> natives) {
		if (liquid.methods.stream().noneMatch(m -> (m.name + m.desc).equals(SPREAD) && (m.access & Opcodes.ACC_STATIC) == 0)) return 0;
		if (!bindsSpread(mixin, liquid)) return 0;
		ClassNode nativeLiquid = natives == null ? null : natives.apply(LIQUID);
		if (nativeLiquid != null) {
			MethodNode nativeChanged = named(nativeLiquid, "neighborChanged");
			if (nativeChanged == null || spreadCalls(nativeChanged) != 1) return 0;
		}
		mixin.methods.add(replayWrap(mixin, changed, call));
		ForbricLog.info("[Forbric/Mixin] %s: shouldSpreadLiquid now also runs on a neighbour change, with this mixin's handlers in it: "
				+ "%s's canInteract in %s asks vanilla's shouldSpreadLiquid first, as vanilla's neighbour change does",
				mixin.name.replace('/', '.'), call.owner.substring(call.owner.lastIndexOf('/') + 1), changed.name);
		return 1;
	}

	/** Whether Mixin binds a member of {@code mixin} to the block's {@code shouldSpreadLiquid}: an injector, or an overwrite. */
	private static boolean bindsSpread(ClassNode mixin, ClassNode liquid) {
		for (MethodNode m : mixin.methods) {
			if (MixinFit.injectorOf(m) != null) {
				List<MethodNode> bound = MixinTargetSelectors.bound(m, liquid);
				if (bound != null && bound.stream().anyMatch(b -> (b.name + b.desc).equals(SPREAD))) return true;
			} else if ((m.name + m.desc).equals(SPREAD) && (annotated(m.visibleAnnotations) || annotated(m.invisibleAnnotations))) {
				return true;
			}
		}
		return false;
	}

	private static boolean annotated(List<AnnotationNode> annotations) {
		return annotations != null && annotations.stream().anyMatch(a -> a.desc.equals(OVERWRITE));
	}

	/**
	 * {@code @WrapOperation} of the registry's {@code call} in {@code host}: unless an outer copy already asked for this
	 * position, vanilla's {@code shouldSpreadLiquid(level, pos, level.getBlockState(pos))} on the block itself; false is
	 * "handled" (true to the host, which then skips the registry and the tick); true asks the registry, with the position
	 * marked asked while it runs.
	 */
	private static MethodNode replayWrap(ClassNode mixin, MethodNode host, MethodInsnNode call) {
		MethodNode wrap = new MethodNode(Opcodes.ACC_PRIVATE, REPLAY, "(L"+LEVEL+";"+POS+"L"+OPERATION+";)Z",null,null);
		wrap.visibleAnnotations = new ArrayList<>(List.of(wrapOperation(host.name+host.desc,at("L"+call.owner+";"+call.name+call.desc))));
		InsnList code=wrap.instructions;
		LabelNode handOn=new LabelNode(),ask=new LabelNode(),start=new LabelNode(),end=new LabelNode(),thrown=new LabelNode();
		// An outer copy of this wrap, in another mixin, asked vanilla's method for this (level, pos) already: hand it on.
		code.add(new VarInsnNode(Opcodes.ALOAD,1));code.add(new VarInsnNode(Opcodes.ALOAD,2));
		code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,REPLAYS,"replayed","(Ljava/lang/Object;Ljava/lang/Object;)Z",false));
		code.add(new JumpInsnNode(Opcodes.IFNE,handOn));
		code.add(new VarInsnNode(Opcodes.ALOAD,0));code.add(new TypeInsnNode(Opcodes.CHECKCAST,LIQUID));
		code.add(new VarInsnNode(Opcodes.ALOAD,1));code.add(new VarInsnNode(Opcodes.ALOAD,2));state(code,1,2);
		code.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,LIQUID,"shouldSpreadLiquid",SPREAD.substring(SPREAD.indexOf('(')),false));
		code.add(new JumpInsnNode(Opcodes.IFNE,ask));
		// Vanilla's method answered "do not spread": it reacted, or a handler vetoed. Handled: no registry, no tick.
		code.add(new InsnNode(Opcodes.ICONST_1));code.add(new InsnNode(Opcodes.IRETURN));
		code.add(handOn);code.add(new FrameNode(Opcodes.F_SAME,0,null,0,null));
		askRegistry(code);code.add(new InsnNode(Opcodes.IRETURN));
		code.add(ask);code.add(new FrameNode(Opcodes.F_SAME,0,null,0,null));
		code.add(new VarInsnNode(Opcodes.ALOAD,1));code.add(new VarInsnNode(Opcodes.ALOAD,2));
		code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,REPLAYS,"replaying","(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",false));
		code.add(new VarInsnNode(Opcodes.ASTORE,4));
		code.add(start);
		askRegistry(code);
		code.add(new VarInsnNode(Opcodes.ALOAD,4));code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,REPLAYS,"replayDone","(Ljava/lang/Object;)V",false));
		code.add(new InsnNode(Opcodes.IRETURN));
		code.add(end);
		code.add(thrown);code.add(new FrameNode(Opcodes.F_FULL,5,new Object[]{mixin.name,LEVEL,POS.substring(1,POS.length()-1),OPERATION,"java/lang/Object"},
				1,new Object[]{"java/lang/Throwable"}));
		code.add(new VarInsnNode(Opcodes.ALOAD,4));code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,REPLAYS,"replayDone","(Ljava/lang/Object;)V",false));
		code.add(new InsnNode(Opcodes.ATHROW));
		wrap.tryCatchBlocks=new ArrayList<>(List.of(new TryCatchBlockNode(start,end,thrown,null)));
		wrap.maxStack=6;wrap.maxLocals=5;
		return wrap;
	}

	/**
	 * {@code @WrapOperation} of the registry's {@code call} in {@code host} for a handler at vanilla's reaction point
	 * ({@code reached}: only when vanilla's walk reaches the point for this cell) or at HEAD (every time): {@code callee}
	 * runs with a fresh callback; cancelled, its answer negated is the registry's and the registry's interaction does not
	 * run; otherwise (and when the walk does not reach the point) the registry runs as written.
	 */
	private static MethodNode reactionWrap(ClassNode mixin, String name, MethodNode host, MethodInsnNode call, MethodNode callee, boolean reached) {
		MethodNode wrap = new MethodNode(Opcodes.ACC_PRIVATE, name, "(L"+LEVEL+";"+POS+"L"+OPERATION+";)Z",null,null);
		wrap.visibleAnnotations = new ArrayList<>(List.of(wrapOperation(host.name+host.desc,at("L"+call.owner+";"+call.name+call.desc))));
		InsnList code=wrap.instructions;LabelNode registry=new LabelNode();
		if (reached) {
			code.add(new VarInsnNode(Opcodes.ALOAD,0));code.add(new TypeInsnNode(Opcodes.CHECKCAST,LIQUID));
			code.add(new VarInsnNode(Opcodes.ALOAD,1));code.add(new VarInsnNode(Opcodes.ALOAD,2));
			code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,RUNTIME,"reachesWaterReaction",REACHES,false));code.add(new JumpInsnNode(Opcodes.IFEQ,registry));
		}
		// A callback at HEAD or an INVOKE point starts without a return value, as Mixin's own does there.
		code.add(new TypeInsnNode(Opcodes.NEW,CALLBACK));code.add(new InsnNode(Opcodes.DUP));code.add(new LdcInsnNode("forbricFluidReaction"));code.add(new InsnNode(Opcodes.ICONST_1));
		code.add(new MethodInsnNode(Opcodes.INVOKESPECIAL,CALLBACK,"<init>","(Ljava/lang/String;Z)V",false));code.add(new VarInsnNode(Opcodes.ASTORE,4));
		code.add(new VarInsnNode(Opcodes.ALOAD,0));code.add(new VarInsnNode(Opcodes.ALOAD,1));code.add(new VarInsnNode(Opcodes.ALOAD,2));
		state(code,1,2);code.add(new VarInsnNode(Opcodes.ALOAD,4));
		code.add(new MethodInsnNode(Opcodes.INVOKESPECIAL,mixin.name,callee.name,callee.desc,false));
		code.add(new VarInsnNode(Opcodes.ALOAD,4));code.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,CALLBACK,"isCancelled","()Z",false));code.add(new JumpInsnNode(Opcodes.IFEQ,registry));
		code.add(new VarInsnNode(Opcodes.ALOAD,4));code.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,CALLBACK,"getReturnValueZ","()Z",false));
		code.add(new InsnNode(Opcodes.ICONST_1));code.add(new InsnNode(Opcodes.IXOR));code.add(new InsnNode(Opcodes.IRETURN));
		code.add(registry);code.add(new FrameNode(Opcodes.F_SAME,0,null,0,null));
		askRegistry(code);code.add(new InsnNode(Opcodes.IRETURN));
		wrap.maxStack=6;wrap.maxLocals=5;
		return wrap;
	}

	/** Calls of vanilla's {@code shouldSpreadLiquid} on the liquid block in {@code host}. */
	private static int spreadCalls(MethodNode host) {
		int n=0;
		for(var i:host.instructions)if(i instanceof MethodInsnNode c&&c.owner.equals(LIQUID)&&(c.name+c.desc).equals(SPREAD)
				&&(c.getOpcode()==Opcodes.INVOKEVIRTUAL||c.getOpcode()==Opcodes.INVOKESPECIAL))n++;
		return n;
	}

	/** The static {@code canInteract(Level, BlockPos)} calls of a fluid interaction registry in {@code host}. */
	private static List<MethodInsnNode> registryCalls(MethodNode host) {
		List<MethodInsnNode> found=new ArrayList<>();
		for(var i:host.instructions)if(i instanceof MethodInsnNode c&&REGISTRIES.contains(c.owner)
				&&c.name.equals("canInteract")&&c.desc.equals(INTERACT)&&c.getOpcode()==Opcodes.INVOKESTATIC)found.add(c);
		return found;
	}

	/** The reaction point: before {@code FluidState.isSource}, the one call of it vanilla's shouldSpreadLiquid makes. */
	private static boolean reactionPoint(MethodNode m) {
		if(!MixinCallbackShape.beforePoint(m,"INVOKE","L"+FLUID_STATE+";isSource()Z"))return false;
		Object ordinal=MixinFit.value(MixinFit.atNodes(MixinFit.injectorOf(m)).getFirst(),"ordinal");
		return ordinal==null||Integer.valueOf(-1).equals(ordinal)||Integer.valueOf(0).equals(ordinal);
	}

	/**
	 * Post-Mixin repair for {@code LiquidBlock.shouldSpreadLiquid}: routes its reaction {@code Level.setBlockAndUpdate}
	 * calls through NeoForge's {@code EventHooks.fireFluidPlaceBlockEvent(level, pos, pos, state)}, matching what
	 * NeoForge's {@code FluidInteractionRegistry} does when it handles a neighbour change.
	 *
	 * <p>Runs after Mixin weaving so every guest injector anchored on {@code INVOKE Level.setBlockAndUpdate} (including
	 * {@code LocalCapture} handlers such as Better Nether's blue obsidian) binds against vanilla's untouched bytecode and
	 * runs before the event; a handler that cancels and places its own block does not emit a spurious event for the
	 * cancelled vanilla block. Only applies structurally when {@code onPlace} calls {@code shouldSpreadLiquid}, the class
	 * calls NeoForge's {@code FluidInteractionRegistry.canInteract}, {@code shouldSpreadLiquid} does not already call
	 * {@code fireFluidPlaceBlockEvent}, and {@code EventHooks.fireFluidPlaceBlockEvent} is present on the classpath.
	 */
	static byte[] afterMixin(String internalName, byte[] bytes, Function<String, byte[]> classBytes) {
		if (bytes == null || !LIQUID.equals(internalName)) return bytes;
		if (!MixinPlayerWorldCallbackAdapter.enabled() || !neighbourChangeEnabled() || !replayEnabled()) return bytes;
		ClassNode liquid = new ClassNode();
		new ClassReader(bytes).accept(liquid, 0);
		if (liquid.methods.stream().anyMatch(m -> m.name.equals(SET_FLUID_BLOCK))) return bytes;
		MethodNode spread = liquid.methods.stream()
				.filter(m -> (m.name + m.desc).equals(SPREAD) && (m.access & Opcodes.ACC_STATIC) == 0).findFirst().orElse(null);
		MethodNode onPlace = named(liquid, "onPlace"), changed = named(liquid, "neighborChanged");
		if (spread == null || onPlace == null || changed == null || spreadCalls(onPlace) != 1 || !registryCalls(onPlace).isEmpty()) return bytes;
		// After MixinExtras wraps neighborChanged's canInteract, the INVOKESTATIC moves into a synthetic bridge method of LiquidBlock.
		if (liquid.methods.stream().allMatch(m -> registryCalls(m).isEmpty())) return bytes;
		for (var insn : spread.instructions) {
			if (insn instanceof MethodInsnNode c && c.owner.equals(EVENT_HOOKS) && c.name.equals(FIRE_FLUID_PLACE)) return bytes;
		}
		if (!hasFluidPlaceEventHook(classBytes)) return bytes;
		int replaced = 0;
		for (var insn : spread.instructions) {
			if (insn instanceof MethodInsnNode c && c.getOpcode() == Opcodes.INVOKEVIRTUAL
					&& c.owner.equals(LEVEL) && c.name.equals(SET_BLOCK) && c.desc.equals(SET_BLOCK_DESC)) {
				c.setOpcode(Opcodes.INVOKESTATIC);
				c.owner = LIQUID;
				c.name = SET_FLUID_BLOCK;
				c.desc = "(L" + LEVEL + ";" + POS + STATE + ")Z";
				c.itf = false;
				replaced++;
			}
		}
		if (replaced == 0) return bytes;
		MethodNode helper = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
				SET_FLUID_BLOCK, "(L" + LEVEL + ";" + POS + STATE + ")Z", null, null);
		InsnList code = helper.instructions;
		code.add(new VarInsnNode(Opcodes.ALOAD, 0));
		code.add(new VarInsnNode(Opcodes.ALOAD, 1));
		code.add(new VarInsnNode(Opcodes.ALOAD, 0));
		code.add(new VarInsnNode(Opcodes.ALOAD, 1));
		code.add(new VarInsnNode(Opcodes.ALOAD, 1));
		code.add(new VarInsnNode(Opcodes.ALOAD, 2));
		code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, EVENT_HOOKS, FIRE_FLUID_PLACE, FIRE_FLUID_PLACE_DESC, false));
		code.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, LEVEL, SET_BLOCK, SET_BLOCK_DESC, false));
		code.add(new InsnNode(Opcodes.IRETURN));
		helper.maxStack = 6;
		helper.maxLocals = 3;
		liquid.methods.add(helper);
		ClassWriter writer = new ClassWriter(0);
		liquid.accept(writer);
		ForbricLog.info("[Forbric/Mixin] %s.shouldSpreadLiquid now fires EventHooks.fireFluidPlaceBlockEvent at its %d reaction placement(s)",
				LIQUID.replace('/', '.'), replaced);
		return writer.toByteArray();
	}

	private static boolean hasFluidPlaceEventHook(Function<String, byte[]> classBytes) {
		byte[] hooksBytes = classBytes == null ? null : classBytes.apply(EVENT_HOOKS);
		if (hooksBytes == null) return false;
		ClassNode hooks = new ClassNode();
		new ClassReader(hooksBytes).accept(hooks, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		return hooks.methods.stream().anyMatch(m -> m.name.equals(FIRE_FLUID_PLACE) && m.desc.equals(FIRE_FLUID_PLACE_DESC)
				&& (m.access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC)) == (Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC));
	}

	private static void callback(InsnList c,int slot) {
		c.add(new TypeInsnNode(Opcodes.NEW,CALLBACK));c.add(new InsnNode(Opcodes.DUP));c.add(new LdcInsnNode("forbricFluidReaction"));c.add(new InsnNode(Opcodes.ICONST_1));
		c.add(new FieldInsnNode(Opcodes.GETSTATIC,"java/lang/Boolean","TRUE","Ljava/lang/Boolean;"));
		c.add(new MethodInsnNode(Opcodes.INVOKESPECIAL,CALLBACK,"<init>","(Ljava/lang/String;ZLjava/lang/Object;)V",false));c.add(new VarInsnNode(Opcodes.ASTORE,slot));
	}
	private static void state(InsnList c,int level,int pos){c.add(new VarInsnNode(Opcodes.ALOAD,level));c.add(new VarInsnNode(Opcodes.ALOAD,pos));c.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,LEVEL,"getBlockState","("+POS+")"+STATE,false));}
	private static AnnotationNode at(String target){AnnotationNode a=new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");a.values=new ArrayList<>(List.of("value","INVOKE","target",target));return a;}
	private static AnnotationNode wrapOperation(String method,AnnotationNode at){
		AnnotationNode a=new AnnotationNode("Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;");
		a.values=new ArrayList<>(List.of("method",List.of(method),"at",at,"require",1));
		return a;
	}
}
