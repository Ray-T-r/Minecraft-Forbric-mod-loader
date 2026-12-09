/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.transform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipFile;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;

/**
 * Executes NeoForge's actual {@code CommonHooks.handleBlockDrops} — its drops event, its {@code spawnAfterBreak} call and the
 * experience it pops — as the kernel rewrites it, with the compiled {@code KernelDropExperience} and the verdicts
 * {@link NativeDropXpInjector} reads off the blocks' own classes, against stand-ins for the game classes it asks. Which game
 * hands {@code spawnAfterBreak} a constant true is read from the actual native {@code Block}s: vanilla's 26.2 jar for Fabric,
 * NeoForge's staged base for NeoForge.
 *
 * <p>The stand-in game is NeoForge's: {@code BlockBehaviour.spawnAfterBreak} does nothing, {@code DropExperienceBlock} only
 * forwards it and answers its experience through {@code getExpDrop}, and the drops event starts from {@code getExpDrop}. On
 * Fabric (vanilla) a player's break hands every block's {@code spawnAfterBreak} {@code true}, so a Fabric block whose own
 * override pops 7 on it drops 7; one that does not hand the break on to its parent drops only its own 7.
 */
@ExecutesInjector(NativeDropXpInjector.class)
@ResourceLock("system-properties")
@ResourceLock("native-drop-xp")
class NativeDropXpInjectorExecutionTest {
	private static final String HOOK = "net/neoforged/neoforge/common/CommonHooks";
	static final Map<String, String> GAME = Map.ofEntries(
		Map.entry("net.minecraft.core.BlockPos", "package net.minecraft.core;public class BlockPos{}"),
		Map.entry("net.minecraft.world.item.ItemStack", "package net.minecraft.world.item;public class ItemStack{}"),
		Map.entry("net.minecraft.world.entity.Entity", "package net.minecraft.world.entity;public class Entity{}"),
		Map.entry("net.minecraft.world.entity.item.ItemEntity", "package net.minecraft.world.entity.item;public class ItemEntity extends net.minecraft.world.entity.Entity{}"),
		Map.entry("net.minecraft.world.level.block.entity.BlockEntity", "package net.minecraft.world.level.block.entity;public class BlockEntity{}"),
		Map.entry("net.minecraft.world.level.LevelAccessor", "package net.minecraft.world.level;public interface LevelAccessor{}"),
		Map.entry("net.minecraft.server.level.ServerLevel", """
		 package net.minecraft.server.level;
		 public class ServerLevel implements net.minecraft.world.level.LevelAccessor{public int experience;
		  public boolean addFreshEntity(net.minecraft.world.entity.Entity entity){return true;}}
		 """),
		Map.entry("net.neoforged.neoforge.common.extensions.IBlockExtension", """
		 package net.neoforged.neoforge.common.extensions;
		 import net.minecraft.core.BlockPos;import net.minecraft.world.entity.Entity;import net.minecraft.world.item.ItemStack;
		 import net.minecraft.world.level.LevelAccessor;import net.minecraft.world.level.block.entity.BlockEntity;import net.minecraft.world.level.block.state.BlockState;
		 public interface IBlockExtension{default int getExpDrop(BlockState state,LevelAccessor level,BlockPos pos,BlockEntity blockEntity,Entity breaker,ItemStack tool){return 0;}}
		 """),
		Map.entry("net.minecraft.world.level.block.state.BlockBehaviour", """
		 package net.minecraft.world.level.block.state;
		 import net.minecraft.core.BlockPos;import net.minecraft.server.level.ServerLevel;import net.minecraft.world.item.ItemStack;
		 public abstract class BlockBehaviour{protected void spawnAfterBreak(BlockState state,ServerLevel level,BlockPos pos,ItemStack tool,boolean dropXp){}}
		 """),
		Map.entry("net.minecraft.world.level.block.state.BlockState", """
		 package net.minecraft.world.level.block.state;
		 import net.minecraft.core.BlockPos;import net.minecraft.server.level.ServerLevel;import net.minecraft.world.item.ItemStack;import net.minecraft.world.level.block.Block;
		 public class BlockState{private final Block block;public BlockState(Block block){this.block=block;}public Block getBlock(){return block;}
		  public void spawnAfterBreak(ServerLevel level,BlockPos pos,ItemStack tool,boolean dropXp){block.spawnAfterBreak(this,level,pos,tool,dropXp);}}
		 """),
		Map.entry("net.minecraft.world.level.block.Block", """
		 package net.minecraft.world.level.block;
		 import net.minecraft.core.BlockPos;import net.minecraft.server.level.ServerLevel;
		 public class Block extends net.minecraft.world.level.block.state.BlockBehaviour implements net.neoforged.neoforge.common.extensions.IBlockExtension{
		  public void popExperience(ServerLevel level,BlockPos pos,int amount){level.experience+=amount;}}
		 """),
		// As NeoForge's base has it: spawnAfterBreak only forwards dropXp, getExpDrop answers the experience.
		Map.entry("net.minecraft.world.level.block.DropExperienceBlock", """
		 package net.minecraft.world.level.block;
		 import net.minecraft.core.BlockPos;import net.minecraft.server.level.ServerLevel;import net.minecraft.world.entity.Entity;import net.minecraft.world.item.ItemStack;
		 import net.minecraft.world.level.LevelAccessor;import net.minecraft.world.level.block.entity.BlockEntity;import net.minecraft.world.level.block.state.BlockState;
		 public class DropExperienceBlock extends Block{private final int xp;public DropExperienceBlock(int xp){this.xp=xp;}
		  @Override protected void spawnAfterBreak(BlockState state,ServerLevel level,BlockPos pos,ItemStack tool,boolean dropXp){super.spawnAfterBreak(state,level,pos,tool,dropXp);}
		  @Override public int getExpDrop(BlockState state,LevelAccessor level,BlockPos pos,BlockEntity blockEntity,Entity breaker,ItemStack tool){return xp;}}
		 """),
		Map.entry("net.neoforged.bus.api.Event", "package net.neoforged.bus.api;public class Event{}"),
		Map.entry("net.neoforged.bus.api.IEventBus", "package net.neoforged.bus.api;public interface IEventBus{Event post(Event event);}"),
		Map.entry("net.neoforged.neoforge.event.level.BlockDropsEvent", """
		 package net.neoforged.neoforge.event.level;
		 import java.util.List;import net.minecraft.core.BlockPos;import net.minecraft.server.level.ServerLevel;import net.minecraft.world.entity.Entity;
		 import net.minecraft.world.entity.item.ItemEntity;import net.minecraft.world.item.ItemStack;import net.minecraft.world.level.block.entity.BlockEntity;
		 import net.minecraft.world.level.block.state.BlockState;
		 public class BlockDropsEvent extends net.neoforged.bus.api.Event{private final BlockState state;private final List<ItemEntity> drops;private int experience;private boolean canceled;
		  public BlockDropsEvent(ServerLevel level,BlockPos pos,BlockState state,BlockEntity blockEntity,List<ItemEntity> drops,Entity breaker,ItemStack tool){
		   this.state=state;this.drops=drops;this.experience=state.getBlock().getExpDrop(state,level,pos,blockEntity,breaker,tool);}
		  public BlockState getState(){return state;}public List<ItemEntity> getDrops(){return drops;}
		  public boolean isCanceled(){return canceled;}public void setCanceled(boolean canceled){this.canceled=canceled;}
		  public int getDroppedExperience(){return experience;}public void setDroppedExperience(int experience){this.experience=experience;}}
		 """),
		// The bus: what the first listener sees, and a NeoForge listener's decision when a test sets one.
		Map.entry("net.neoforged.neoforge.common.NeoForge", """
		 package net.neoforged.neoforge.common;import net.neoforged.bus.api.*;import net.neoforged.neoforge.event.level.BlockDropsEvent;
		 public class NeoForge{public static int seen=-1,set=-1;
		  public static final IEventBus EVENT_BUS=event->{BlockDropsEvent drops=(BlockDropsEvent)event;seen=drops.getDroppedExperience();
		   if(set>=0)drops.setDroppedExperience(set);return event;};}
		 """));
	/** The blocks a mod declares: which game's code each is is decided by its package ({@link #ecosystem}). */
	static final Map<String, String> MODS = Map.ofEntries(
		// Vanilla's contract: its own 7, popped where its game hands it dropXp=true.
		Map.entry("modfabric.OwnXpBlock", ownXp("modfabric", "OwnXpBlock", "net.minecraft.world.level.block.Block", "")),
		// The same over an ore of NeoForge's base, handing the break on to it: the ore's experience and its own.
		Map.entry("modfabric.OreXpBlock", ownXp("modfabric", "OreXpBlock", "net.minecraft.world.level.block.DropExperienceBlock", "super(9);")),
		// An override over an ore that does not hand the break on to it: natively only its own 7.
		Map.entry("modfabric.BypassXpBlock", """
		 package modfabric;
		 import net.minecraft.core.BlockPos;import net.minecraft.server.level.ServerLevel;import net.minecraft.world.item.ItemStack;import net.minecraft.world.level.block.state.BlockState;
		 public class BypassXpBlock extends net.minecraft.world.level.block.DropExperienceBlock{public static Boolean handed;public BypassXpBlock(){super(9);}
		  @Override protected void spawnAfterBreak(BlockState state,ServerLevel level,BlockPos pos,ItemStack tool,boolean dropXp){handed=dropXp;if(dropXp)popExperience(level,pos,7);}}
		 """),
		// Only forwards dropXp (BiomesOPlenty's spider egg, pigeonchat's bird cage): the ore's experience, as NeoForge gives it.
		Map.entry("modfabric.ForwardXpBlock", """
		 package modfabric;
		 import net.minecraft.core.BlockPos;import net.minecraft.server.level.ServerLevel;import net.minecraft.world.item.ItemStack;import net.minecraft.world.level.block.state.BlockState;
		 public class ForwardXpBlock extends net.minecraft.world.level.block.DropExperienceBlock{public ForwardXpBlock(){super(4);}
		  @Override protected void spawnAfterBreak(BlockState state,ServerLevel level,BlockPos pos,ItemStack tool,boolean dropXp){super.spawnAfterBreak(state,level,pos,tool,dropXp);}}
		 """),
		// Conditionally forwards dropXp && tool != null to the ore: must keep the ore's experience, not drop it to 0.
		Map.entry("modfabric.CondToOreBlock", """
		 package modfabric;
		 import net.minecraft.core.BlockPos;import net.minecraft.server.level.ServerLevel;import net.minecraft.world.item.ItemStack;import net.minecraft.world.level.block.state.BlockState;
		 public class CondToOreBlock extends net.minecraft.world.level.block.DropExperienceBlock{public static Boolean handed;public CondToOreBlock(){super(9);}
		  @Override protected void spawnAfterBreak(BlockState state,ServerLevel level,BlockPos pos,ItemStack tool,boolean dropXp){handed=dropXp;super.spawnAfterBreak(state,level,pos,tool,dropXp&&tool!=null);}}
		 """),
		// A NeoForge mod's block of the same shape: its own game hands it false, so its branch stays dead.
		Map.entry("modneo.NeoOwnXpBlock", ownXp("modneo", "NeoOwnXpBlock", "net.minecraft.world.level.block.Block", "")));

	private static String ownXp(String pkg, String name, String parent, String constructor) {
		return "package " + pkg + ";\n"
				+ "import net.minecraft.core.BlockPos;import net.minecraft.server.level.ServerLevel;import net.minecraft.world.item.ItemStack;"
				+ "import net.minecraft.world.level.block.state.BlockState;\n"
				+ "public class " + name + " extends " + parent + "{public static Boolean handed;public " + name + "(){" + constructor + "}\n"
				+ " @Override protected void spawnAfterBreak(BlockState state,ServerLevel level,BlockPos pos,ItemStack tool,boolean dropXp){\n"
				+ "  handed=dropXp;super.spawnAfterBreak(state,level,pos,tool,dropXp);if(dropXp)popExperience(level,pos,7);}}\n";
	}

	/** Whose code a stand-in class is: a mod's by its package, else the game's. */
	static Ecosystem ecosystem(Class<?> type) {
		String name = type.getName();
		return name.startsWith("modfabric.") ? Ecosystem.FABRIC : name.startsWith("modneo.") ? Ecosystem.NEOFORGE : null;
	}

	@AfterEach void reset() {
		System.clearProperty(NativeDropXpInjector.PROPERTY);
		NativeDropXpInjector.sourcesForTest(null, null, false);
	}

	/** A player's break of a Fabric block whose own spawnAfterBreak pops 7 on dropXp: it is handed true, and its 7 drop. */
	@Test void aFabricBlocksOwnExperienceDropsWhereItsResourcesDrop(@TempDir Path work) throws Throwable {
		Game game = game(work, false);
		assertEquals(new Drop(true, 0, 7), game.breakBlock("modfabric.OwnXpBlock"), "handed true, the event starts from 0, its own 7 drop");
		assertEquals(new Drop(true, 9, 16), game.breakBlock("modfabric.OreXpBlock"),
				"handed true and handing the break on to the ore: the ore's 9 from the event and its own 7, as vanilla drops both");
		assertEquals(new Drop(true, 9, 9), game.breakBlock("modfabric.CondToOreBlock"),
				"conditionally forwarding dropXp && tool != null to the ore: the event keeps the ore's 9 instead of zeroing it");
	}

	/** An override over an ore that does not hand the break on to it: the ore's getExpDrop never drops natively, its own 7 do. */
	@Test void anOverrideThatSkipsItsGamesExperienceDropsOnlyItsOwn(@TempDir Path work) throws Throwable {
		Game game = game(work, false);
		assertEquals(new Drop(true, 0, 7), game.breakBlock("modfabric.BypassXpBlock"), "the event starts from 0 (not the ore's 9): 7, not 16");
	}

	/** What NeoForge decides stays NeoForge's: the game's ore, a forwarding Fabric override, a NeoForge mod's block. */
	@Test void whatNeoForgeDecidesStaysAsItWas(@TempDir Path work) throws Throwable {
		Game game = game(work, false);
		assertEquals(new Drop(null, 9, 9), game.breakBlock("net.minecraft.world.level.block.DropExperienceBlock"), "the game's ore: its getExpDrop");
		assertEquals(new Drop(null, 4, 4), game.breakBlock("modfabric.ForwardXpBlock"), "a Fabric override that only forwards dropXp: the ore's 4");
		assertEquals(new Drop(false, 0, 0), game.breakBlock("modneo.NeoOwnXpBlock"), "a NeoForge mod's block: its own game hands false");
	}

	/** A NeoForge listener still decides the event's experience; the Fabric block's own experience drops beside it. */
	@Test void aNeoForgeListenerStillDecidesTheEvent(@TempDir Path work) throws Throwable {
		Game game = game(work, false);
		game.listenerSets(50);
		assertEquals(new Drop(true, 0, 57), game.breakBlock("modfabric.OwnXpBlock"), "the listener's 50 and the block's own 7");
		assertEquals(new Drop(true, 0, 57), game.breakBlock("modfabric.BypassXpBlock"), "the listener reads 0 and sets 50; the block's own 7");
	}

	/** Switched off, the hook is NeoForge's: every block is handed false and the event keeps its experience. */
	@Test void switchedOffTheHookIsNeoForges(@TempDir Path work) throws Throwable {
		Game game = game(work, true);
		assertEquals(new Drop(false, 0, 0), game.breakBlock("modfabric.OwnXpBlock"), "NeoForge's contract: false, nothing");
		assertEquals(new Drop(false, 9, 9), game.breakBlock("modfabric.BypassXpBlock"), "NeoForge's contract: the ore's 9");
	}

	/** Which games hand a block's spawnAfterBreak a constant true where its resources drop, read off the actual native Blocks. */
	@Test void vanillaHandsTrueAndNeoForgeHandsNone() throws Exception {
		assertTrue(NativeDropXpInjector.handsTrue(vanillaBlock()), "vanilla's Block.dropResources: spawnAfterBreak(…, true), three times");
		assertFalse(NativeDropXpInjector.handsTrue(neoForgeBlock()), "NeoForge's Block.dropResources hands everything to handleBlockDrops");
		assertFalse(NativeDropXpInjector.handsTrue((ClassNode) null), "no native Block: nothing is known");
	}

	/** The staged hook hands spawnAfterBreak a constant false (the premise), and a hook of another shape is left as it is. */
	@Test void aHookOfAnotherShapeIsLeftAsItIs() throws Exception {
		byte[] original = staged(HOOK);
		ClassNode premise = new ClassNode();
		new ClassReader(original).accept(premise, 0);
		MethodInsnNode spawn = spawnCall(premise);
		assertEquals(Opcodes.ICONST_0, previous(spawn).getOpcode(), "premise: NeoForge hands spawnAfterBreak a constant false");
		for (String change : java.util.List.of("constant true", "two calls", "event not kept", "state replaced")) {
			ClassNode node = new ClassNode();
			new ClassReader(original).accept(node, 0);
			MethodNode hook = hook(node);
			MethodInsnNode call = spawnCall(node);
			switch (change) {
				case "constant true" -> hook.instructions.set(previous(call), new InsnNode(Opcodes.ICONST_1));
				case "two calls" -> {
					var again = new org.objectweb.asm.tree.InsnList();
					again.add(new VarInsnNode(Opcodes.ALOAD, 2)); again.add(new VarInsnNode(Opcodes.ALOAD, 0)); again.add(new VarInsnNode(Opcodes.ALOAD, 1));
					again.add(new VarInsnNode(Opcodes.ALOAD, 6)); again.add(new InsnNode(Opcodes.ICONST_0));
					again.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, call.owner, call.name, call.desc, false));
					hook.instructions.insert(call, again);
				}
				case "event not kept" -> {
					for (AbstractInsnNode insn : hook.instructions)
						if (insn instanceof MethodInsnNode init && init.name.equals("<init>") && init.owner.endsWith("BlockDropsEvent")) {
							hook.instructions.insert(init, new InsnNode(Opcodes.DUP));
							hook.instructions.insert(init.getNext(), new InsnNode(Opcodes.POP));
							break;
						}
				}
				case "state replaced" -> {
					var replaced = new org.objectweb.asm.tree.InsnList();
					replaced.add(new InsnNode(Opcodes.ACONST_NULL)); replaced.add(new VarInsnNode(Opcodes.ASTORE, 2));
					hook.instructions.insertBefore(hook.instructions.getLast(), replaced);
				}
				default -> { }
			}
			ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
			node.accept(writer);
			byte[] changed = writer.toByteArray();
			assertSame(changed, InjectorExecution.transform(new NativeDropXpInjector(), HOOK.replace('/', '.'), changed, EnvType.SERVER), change);
		}
	}

	// ------------------------------------------------------------------------------------------------------------

	/** One break: what the block's own spawnAfterBreak was handed (null: it has none of its own), the first listener's experience, what dropped. */
	record Drop(Boolean handed, int seen, int dropped) {
	}

	/** The stand-in game with the kernel's hook, ready to break blocks. */
	record Game(ClassLoader loader) {
		Drop breakBlock(String block) throws Throwable {
			Class<?> type = loader.loadClass(block);
			java.lang.reflect.Field handed = null;
			try {
				handed = type.getDeclaredField("handed");
				handed.set(null, null);
			} catch (NoSuchFieldException none) {
				handed = null;
			}
			Object instance = type.getName().equals("net.minecraft.world.level.block.DropExperienceBlock")
					? InjectorExecution.construct(type, 9) : InjectorExecution.construct(type);
			Object level = InjectorExecution.construct(loader.loadClass("net.minecraft.server.level.ServerLevel"));
			Object state = InjectorExecution.construct(loader.loadClass("net.minecraft.world.level.block.state.BlockState"), instance);
			InjectorExecution.invokeStatic(loader.loadClass(HOOK.replace('/', '.')), "handleBlockDrops", level,
					InjectorExecution.construct(loader.loadClass("net.minecraft.core.BlockPos")), state, null, new ArrayList<>(), null,
					InjectorExecution.construct(loader.loadClass("net.minecraft.world.item.ItemStack")));
			return new Drop(handed == null ? null : (Boolean) handed.get(null), loader.loadClass("net.neoforged.neoforge.common.NeoForge").getField("seen").getInt(null),
					level.getClass().getField("experience").getInt(level));
		}

		void listenerSets(int experience) throws ReflectiveOperationException {
			loader.loadClass("net.neoforged.neoforge.common.NeoForge").getField("set").setInt(null, experience);
		}
	}

	private static Game game(Path work, boolean off) throws Exception {
		Files.createDirectories(work);
		Map<String, String> sources = new HashMap<>(GAME);
		sources.putAll(MODS);
		Map<String, byte[]> classes = new HashMap<>(InjectorExecution.compile(work, sources));
		byte[] original = staged(HOOK);
		if (off) System.setProperty(NativeDropXpInjector.PROPERTY, "off");
		ClassNode vanilla = vanillaBlock(), neoForge = neoForgeBlock();
		NativeDropXpInjector.sourcesForTest(NativeDropXpInjectorExecutionTest::ecosystem, e -> e == Ecosystem.FABRIC ? vanilla : neoForge, false);
		byte[] transformed = InjectorExecution.transform(new NativeDropXpInjector(), HOOK.replace('/', '.'), original, EnvType.SERVER);
		if (off) assertSame(original, transformed, "switched off, the hook is left as it is");
		else assertNotSame(original, transformed, "the hook is rewritten");
		classes.put(HOOK, handleBlockDropsOnly(transformed));
		Path runtime = Path.of(System.getProperty("user.dir"), "build/classes/java/runtime");
		Path file = runtime.resolve(NativeDropXpInjector.RUNTIME + ".class");
		TestFixtures.require(Fixture.GAME_SIDE, Files.isRegularFile(file), "compiled KernelDropExperience required");
		classes.put(NativeDropXpInjector.RUNTIME, Files.readAllBytes(file));
		ClassLoader loader = InjectorExecution.load(classes);
		assertEquals("", InjectorExecution.verify(classes.get(HOOK), loader));
		assertEquals("", InjectorExecution.verify(classes.get(NativeDropXpInjector.RUNTIME), loader));
		return new Game(loader);
	}

	private static ClassNode vanillaBlock() throws Exception {
		return node(TestFixtures.requireEntry(Fixture.MC_LIBRARIES, TestFixtures.vanillaJar(), NativeDropXpInjector.BLOCK + ".class"));
	}

	private static ClassNode neoForgeBlock() throws Exception {
		return node(TestFixtures.requireEntry(Fixture.STAGED, TestFixtures.stagedBase(), NativeDropXpInjector.BLOCK + ".class"));
	}

	private static ClassNode node(byte[] bytes) {
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, ClassReader.SKIP_FRAMES);
		return node;
	}

	private static byte[] staged(String entry) throws Exception {
		Path jar = TestFixtures.stagedRoot().resolve(TestFixtures.NEO_CARRIER_JAR);
		TestFixtures.requireFile(Fixture.STAGED, jar, "actual NeoForge CommonHooks required");
		try (ZipFile z = new ZipFile(jar.toFile())) { return z.getInputStream(z.getEntry(entry + ".class")).readAllBytes(); }
	}

	private static MethodNode hook(ClassNode node) {
		return node.methods.stream().filter(m -> m.name.equals("handleBlockDrops")).findFirst().orElseThrow();
	}

	private static MethodInsnNode spawnCall(ClassNode node) {
		for (AbstractInsnNode insn : hook(node).instructions)
			if (insn instanceof MethodInsnNode call && call.name.equals(NativeDropXpInjector.SPAWN)) return call;
		throw new AssertionError("premise: handleBlockDrops calls spawnAfterBreak");
	}

	private static AbstractInsnNode previous(AbstractInsnNode insn) {
		AbstractInsnNode i = insn.getPrevious();
		while (i.getOpcode() < 0) i = i.getPrevious();
		return i;
	}

	/** CommonHooks with handleBlockDrops alone, as the kernel hands it on. */
	private static byte[] handleBlockDropsOnly(byte[] bytes) {
		ClassNode source = new ClassNode();
		new ClassReader(bytes).accept(source, ClassReader.EXPAND_FRAMES);
		ClassNode out = new ClassNode();
		out.version = source.version; out.access = Opcodes.ACC_PUBLIC; out.name = source.name; out.superName = "java/lang/Object";
		MethodNode hook = hook(source);
		hook.localVariables = null; hook.visibleLocalVariableAnnotations = null; hook.invisibleLocalVariableAnnotations = null;
		out.methods.add(hook);
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		out.accept(writer);
		return writer.toByteArray();
	}
}
