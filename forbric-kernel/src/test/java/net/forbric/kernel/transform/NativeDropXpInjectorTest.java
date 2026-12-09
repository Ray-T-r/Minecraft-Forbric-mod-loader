/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.transform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.transform.NativeDropXpInjector.Verdict;

/**
 * What {@link NativeDropXpInjector} reads off a block's own classes, over compiled stand-ins of NeoForge's game (the classes
 * {@link NativeDropXpInjectorExecutionTest} breaks blocks with) and mods' blocks of every shape the verdict tells apart; which
 * ecosystem a class is is decided by its package, and each game's native {@code Block} is a compiled stand-in of its
 * {@code dropResources}. Nothing here knows a mod: the shapes are the structure the verdict reads.
 */
@ResourceLock("system-properties")
@ResourceLock("native-drop-xp")
class NativeDropXpInjectorTest {
	private static final Verdict OWN = new Verdict(true, true), OWN_ONLY = new Verdict(true, false), START_DROPPED = new Verdict(false, false);
	private static final String IMPORTS = "import net.minecraft.core.BlockPos;import net.minecraft.server.level.ServerLevel;import net.minecraft.world.item.ItemStack;"
			+ "import net.minecraft.world.level.block.state.BlockState;import net.minecraft.world.entity.Entity;import net.minecraft.world.level.LevelAccessor;"
			+ "import net.minecraft.world.level.block.entity.BlockEntity;\n";
	private static final String SPAWN = " @Override protected void spawnAfterBreak(BlockState state,ServerLevel level,BlockPos pos,ItemStack tool,boolean dropXp){";
	private static final String EXP = " @Override public int getExpDrop(BlockState state,LevelAccessor level,BlockPos pos,BlockEntity blockEntity,Entity breaker,ItemStack tool){";

	/** Each mod block shape, by the verdict it must get. */
	private static final Map<String, String> SHAPES = Map.ofEntries(
		block("modfabric.Child", "modfabric.OwnXpBlock", SPAWN + "super.spawnAfterBreak(state,level,pos,tool,dropXp);}"),
		block("modfabric.FalseToOre", "net.minecraft.world.level.block.DropExperienceBlock",
				SPAWN + "super.spawnAfterBreak(state,level,pos,tool,false);if(dropXp)popExperience(level,pos,7);}"),
		// Conditional forwarding: javac puts ICONST_0 right before the parent invokespecial (after the false branch's label).
		block("modfabric.CondToOre", "net.minecraft.world.level.block.DropExperienceBlock",
				SPAWN + "super.spawnAfterBreak(state,level,pos,tool,dropXp&&tool!=null);}"),
		block("modfabric.TernaryToOre", "net.minecraft.world.level.block.DropExperienceBlock",
				SPAWN + "super.spawnAfterBreak(state,level,pos,tool,tool!=null?dropXp:false);}"),
		block("modfabric.TrueToOre", "net.minecraft.world.level.block.DropExperienceBlock",
				SPAWN + "super.spawnAfterBreak(state,level,pos,tool,true);}"),
		block("modfabric.AlwaysOverOre", "net.minecraft.world.level.block.DropExperienceBlock", SPAWN + "popExperience(level,pos,5);}"),
		block("modfabric.PlainOre", "net.minecraft.world.level.block.DropExperienceBlock", ""),
		block("modfabric.Plain", "net.minecraft.world.level.block.Block", ""),
		block("modfabric.KeepsInLocal", "net.minecraft.world.level.block.DropExperienceBlock",
				SPAWN + "boolean drop=dropXp;super.spawnAfterBreak(state,level,pos,tool,false);if(drop)popExperience(level,pos,7);}"),
		// Multi-loader code in a Fabric jar: its own getExpDrop, which only NeoForge calls.
		block("modfabric.OwnExpDrop", "net.minecraft.world.level.block.Block",
				SPAWN + "super.spawnAfterBreak(state,level,pos,tool,dropXp);if(dropXp)popExperience(level,pos,7);}\n" + EXP + "return 7;}"),
		block("modfabric.OwnExpDropOverOre", "net.minecraft.world.level.block.DropExperienceBlock",
				SPAWN + "super.spawnAfterBreak(state,level,pos,tool,dropXp);if(dropXp)popExperience(level,pos,7);}\n" + EXP + "return 16;}"),
		block("modfabric.ForwardWithOwnExpDrop", "net.minecraft.world.level.block.Block",
				SPAWN + "super.spawnAfterBreak(state,level,pos,tool,dropXp);}\n" + EXP + "return 7;}"),
		block("modfabric.OwnExpDropOnly", "net.minecraft.world.level.block.Block", EXP + "return 7;}"),
		block("modfabric.OverReadingGame", "net.minecraft.world.level.block.ReadingGameBlock",
				SPAWN + "super.spawnAfterBreak(state,level,pos,tool,dropXp);if(dropXp)popExperience(level,pos,7);}"),
		// A game class that itself reads dropXp: handing it true would change the game, so nothing is handed true over it.
		block("net.minecraft.world.level.block.ReadingGameBlock", "net.minecraft.world.level.block.Block",
				SPAWN + "super.spawnAfterBreak(state,level,pos,tool,dropXp);if(dropXp)popExperience(level,pos,3);}"),
		block("modneo.NeoForward", "modneo.NeoOwnXpBlock", SPAWN + "super.spawnAfterBreak(state,level,pos,tool,dropXp);}"));

	private static Map.Entry<String, String> block(String name, String parent, String body) {
		int dot = name.lastIndexOf('.');
		String constructor = parent.endsWith("DropExperienceBlock") ? "super(9);" : "";
		return Map.entry(name, "package " + name.substring(0, dot) + ";\n" + IMPORTS + "public class " + name.substring(dot + 1) + " extends " + parent
				+ "{public " + name.substring(dot + 1) + "(){" + constructor + "}\n" + body + "}\n");
	}

	/** A game's native Block: vanilla's hands true from every dropResources; NeoForge's calls a hook instead. */
	private static final Map<String, String> NATIVE_BLOCKS = Map.ofEntries(
		Map.entry("nativeref.Vanilla", """
		 package nativeref;import net.minecraft.core.BlockPos;import net.minecraft.server.level.ServerLevel;import net.minecraft.world.item.ItemStack;
		 import net.minecraft.world.level.block.state.BlockState;
		 public class Vanilla{
		  public static void dropResources(BlockState state,ServerLevel level,BlockPos pos){state.spawnAfterBreak(level,pos,new ItemStack(),true);}
		  public static void dropResources(BlockState state,ServerLevel level,BlockPos pos,ItemStack tool){state.spawnAfterBreak(level,pos,tool,true);}}
		 """),
		Map.entry("nativeref.Hooked", """
		 package nativeref;import net.minecraft.core.BlockPos;import net.minecraft.server.level.ServerLevel;import net.minecraft.world.level.block.state.BlockState;
		 public class Hooked{public static void dropResources(BlockState state,ServerLevel level,BlockPos pos){hook(state,level,pos);}
		  static void hook(BlockState state,ServerLevel level,BlockPos pos){}}
		 """),
		Map.entry("nativeref.Mixed", """
		 package nativeref;import net.minecraft.core.BlockPos;import net.minecraft.server.level.ServerLevel;import net.minecraft.world.item.ItemStack;
		 import net.minecraft.world.level.block.state.BlockState;
		 public class Mixed{
		  public static void dropResources(BlockState state,ServerLevel level,BlockPos pos){state.spawnAfterBreak(level,pos,new ItemStack(),true);}
		  public static void dropResources(BlockState state,ServerLevel level,BlockPos pos,ItemStack tool){state.spawnAfterBreak(level,pos,tool,false);}}
		 """),
		Map.entry("nativeref.Conditional", """
		 package nativeref;import net.minecraft.core.BlockPos;import net.minecraft.server.level.ServerLevel;import net.minecraft.world.item.ItemStack;
		 import net.minecraft.world.level.block.state.BlockState;
		 public class Conditional{
		  public static void dropResources(BlockState state,ServerLevel level,BlockPos pos,ItemStack tool){state.spawnAfterBreak(level,pos,tool,tool==null?false:true);}}
		 """));

	private Map<String, byte[]> compiled;

	@AfterEach void reset() {
		NativeDropXpInjector.sourcesForTest(null, null, false);
		System.clearProperty(NativeDropXpInjector.PROPERTY);
	}

	private ClassLoader game(Path work) throws Exception {
		Map<String, String> sources = new HashMap<>(NativeDropXpInjectorExecutionTest.GAME);
		sources.putAll(NativeDropXpInjectorExecutionTest.MODS);
		sources.putAll(SHAPES);
		sources.putAll(NATIVE_BLOCKS);
		compiled = InjectorExecution.compile(work, sources);
		return InjectorExecution.load(compiled);
	}

	private ClassNode node(String internal) {
		ClassNode node = new ClassNode();
		new ClassReader(compiled.get(internal)).accept(node, ClassReader.SKIP_FRAMES);
		return node;
	}

	/** Fabric's game is vanilla (hands true); NeoForge's hands its hook everything. */
	private void natives(String fabric) {
		ClassNode vanilla = node(fabric), neo = node("nativeref/Hooked");
		NativeDropXpInjector.sourcesForTest(NativeDropXpInjectorExecutionTest::ecosystem, e -> e == Ecosystem.FABRIC ? vanilla : neo, true);
	}

	private static Verdict judge(ClassLoader loader, String block) throws ClassNotFoundException {
		return NativeDropXpInjector.judge(loader.loadClass(block));
	}

	@Test void aFabricOverrideThatReadsDropXpIsHandedTrue(@TempDir Path work) throws Exception {
		ClassLoader loader = game(work);
		natives("nativeref/Vanilla");
		assertEquals(OWN, judge(loader, "modfabric.OwnXpBlock"), "its own branch, over Block: the event's 0 stands");
		assertEquals(OWN, judge(loader, "modfabric.OreXpBlock"), "its own branch, handing the break on to the ore: the ore's experience stands");
		assertEquals(OWN, judge(loader, "modfabric.Child"), "a Fabric override that forwards to a Fabric parent that reads it");
		assertEquals(OWN, judge(loader, "modfabric.CondToOre"),
				"conditionally forwards dropXp&&cond to the ore: ICONST_0 sits before invokespecial, but dropXp can reach the ore so its experience stands");
		assertEquals(OWN, judge(loader, "modfabric.TernaryToOre"),
				"ternary tool!=null?dropXp:false over the ore: dropXp can reach the ore so its experience stands");
		assertEquals(OWN_ONLY, judge(loader, "modfabric.BypassXpBlock"), "skips the ore: the ore's experience is dropped from the event");
		assertEquals(OWN_ONLY, judge(loader, "modfabric.FalseToOre"), "hands the ore false: natively the ore drops nothing");
		assertEquals(OWN_ONLY, judge(loader, "modfabric.KeepsInLocal"), "reads dropXp through a local and hands the ore false");
		assertEquals(START_DROPPED, judge(loader, "modfabric.AlwaysOverOre"),
				"pops its own whatever dropXp says and skips the ore: the ore's experience is dropped, dropXp stays false");
		assertEquals(OWN_ONLY, judge(loader, "modfabric.OwnExpDrop"), "its own getExpDrop is never called natively: the event starts from 0");
	}

	@Test void whatOnlyForwardsOrIsNotAFabricOverrideKeepsNeoForgesContract(@TempDir Path work) throws Exception {
		ClassLoader loader = game(work);
		natives("nativeref/Vanilla");
		Verdict carrier = NativeDropXpInjector.CARRIER;
		assertEquals(carrier, judge(loader, "modfabric.ForwardXpBlock"), "only forwards dropXp to the ore");
		assertEquals(carrier, judge(loader, "modfabric.TrueToOre"), "hands the ore true: the ore's experience, which the event holds");
		assertEquals(carrier, judge(loader, "modfabric.PlainOre"), "no override: the game's own runs");
		assertEquals(carrier, judge(loader, "modfabric.Plain"), "no override over Block");
		assertEquals(carrier, judge(loader, "net.minecraft.world.level.block.DropExperienceBlock"), "the game's ore");
		assertEquals(carrier, judge(loader, "modneo.NeoOwnXpBlock"), "a NeoForge mod's override: its game hands false");
		assertEquals(carrier, judge(loader, "modneo.NeoForward"), "a NeoForge mod's forwarding override");
		assertEquals(carrier, judge(loader, "modfabric.OverReadingGame"), "over a game class that reads dropXp itself");
		assertEquals(carrier, judge(loader, "modfabric.OwnExpDropOverOre"),
				"its own getExpDrop over the ore's, and it hands the break on to the ore: which experience is the ore's cannot be told");
		assertEquals(carrier, judge(loader, "modfabric.ForwardWithOwnExpDrop"),
				"its own getExpDrop with an unrelated forwarding spawnAfterBreak that does not read dropXp: keeps NeoForge's contract, consistent with no override");
		assertEquals(carrier, judge(loader, "modfabric.OwnExpDropOnly"),
				"its own getExpDrop with no spawnAfterBreak override: keeps NeoForge's contract");
	}

	/** Which game hands true is read off its native Block, not assumed for an ecosystem. */
	@Test void aGameThatDoesNotHandTrueEverywhereKeepsNeoForgesContract(@TempDir Path work) throws Exception {
		ClassLoader loader = game(work);
		assertTrue(NativeDropXpInjector.handsTrue(node("nativeref/Vanilla")));
		assertFalse(NativeDropXpInjector.handsTrue(node("nativeref/Hooked")), "no spawnAfterBreak call at all");
		assertFalse(NativeDropXpInjector.handsTrue(node("nativeref/Mixed")), "one dropResources hands false");
		assertFalse(NativeDropXpInjector.handsTrue(node("nativeref/Conditional")),
				"conditional dropResources whose last branch pushes true does not hand a constant true");
		natives("nativeref/Mixed");
		assertEquals(NativeDropXpInjector.CARRIER, judge(loader, "modfabric.OwnXpBlock"));
		NativeDropXpInjector.sourcesForTest(NativeDropXpInjectorExecutionTest::ecosystem, e -> null, true);
		assertEquals(NativeDropXpInjector.CARRIER, judge(loader, "modfabric.OwnXpBlock"), "no native Block to read: nothing is assumed");
	}

	/** Until the hook is rewritten, and switched off, every block keeps NeoForge's contract. */
	@Test void theVerdictAppliesOnlyWhereTheHookWasRewritten(@TempDir Path work) throws Exception {
		ClassLoader loader = game(work);
		ClassNode vanilla = node("nativeref/Vanilla"), neo = node("nativeref/Hooked");
		NativeDropXpInjector.sourcesForTest(NativeDropXpInjectorExecutionTest::ecosystem, e -> e == Ecosystem.FABRIC ? vanilla : neo, false);
		Class<?> own = loader.loadClass("modfabric.OwnXpBlock");
		assertEquals(NativeDropXpInjector.CARRIER, NativeDropXpInjector.verdict(own), "not rewritten");
		NativeDropXpInjector.sourcesForTest(NativeDropXpInjectorExecutionTest::ecosystem, e -> e == Ecosystem.FABRIC ? vanilla : neo, true);
		assertEquals(OWN, NativeDropXpInjector.verdict(own));
		System.setProperty(NativeDropXpInjector.PROPERTY, "off");
		assertEquals(NativeDropXpInjector.CARRIER, NativeDropXpInjector.verdict(own), "switched off");
		assertEquals(NativeDropXpInjector.CARRIER, NativeDropXpInjector.verdict(null));
	}

	/** The hook as javac compiles NeoForge's source: rewritten, and the event starts from the block's verdict before it is posted. */
	@Test void theHookAsJavacCompilesItIsRewritten(@TempDir Path work) throws Throwable {
		Map<String, String> sources = new HashMap<>(NativeDropXpInjectorExecutionTest.GAME);
		sources.put("net.neoforged.neoforge.common.CommonHooks", COMMON_HOOKS.formatted("false"));
		sources.put("net.forbric.kernel.runtime.KernelDropExperience", """
		 package net.forbric.kernel.runtime;import net.neoforged.neoforge.event.level.BlockDropsEvent;
		 public final class KernelDropExperience{public static final java.util.List<String> calls=new java.util.ArrayList<>();
		  public static boolean dropXp(Object state){calls.add("dropXp");return true;}
		  public static void startingExperience(Object event){calls.add("starting:"+((BlockDropsEvent)event).getDroppedExperience()+"/"+net.neoforged.neoforge.common.NeoForge.seen);
		   ((BlockDropsEvent)event).setDroppedExperience(0);}}
		 """);
		sources.putAll(NativeDropXpInjectorExecutionTest.MODS);
		Map<String, byte[]> classes = new HashMap<>(InjectorExecution.compile(work, sources));
		String hooks = "net/neoforged/neoforge/common/CommonHooks";
		byte[] original = classes.get(hooks);
		byte[] rewritten = InjectorExecution.transform(new NativeDropXpInjector(), hooks.replace('/', '.'), original, EnvType.SERVER);
		assertNotSame(original, rewritten);
		assertSame(rewritten, InjectorExecution.transform(new NativeDropXpInjector(), hooks.replace('/', '.'), rewritten, EnvType.SERVER),
				"a rewritten hook is left as it is");
		classes.put(hooks, rewritten);
		ClassLoader loader = InjectorExecution.load(classes);
		assertEquals("", InjectorExecution.verify(rewritten, loader));
		Class<?> block = loader.loadClass("modfabric.BypassXpBlock");
		Object level = InjectorExecution.construct(loader.loadClass("net.minecraft.server.level.ServerLevel"));
		Object state = InjectorExecution.construct(loader.loadClass("net.minecraft.world.level.block.state.BlockState"), InjectorExecution.construct(block));
		InjectorExecution.invokeStatic(loader.loadClass(hooks.replace('/', '.')), "handleBlockDrops", level,
				InjectorExecution.construct(loader.loadClass("net.minecraft.core.BlockPos")), state, null, new ArrayList<>(), null,
				InjectorExecution.construct(loader.loadClass("net.minecraft.world.item.ItemStack")));
		assertEquals(java.util.List.of("starting:9/-1", "dropXp"), loader.loadClass("net.forbric.kernel.runtime.KernelDropExperience").getField("calls").get(null),
				"the starting experience is decided right after the event is built (from the ore's 9), before it is posted; then dropXp");
		assertEquals(0, loader.loadClass("net.neoforged.neoforge.common.NeoForge").getField("seen").getInt(null), "the listener sees 0");
		assertEquals(7, level.getClass().getField("experience").getInt(level), "the block's own 7, handed true");

		Map<String, String> other = new HashMap<>(NativeDropXpInjectorExecutionTest.GAME);
		other.put("net.neoforged.neoforge.common.CommonHooks", COMMON_HOOKS.formatted("true"));
		byte[] constantTrue = InjectorExecution.compile(work.resolve("other"), other).get(hooks);
		assertSame(constantTrue, InjectorExecution.transform(new NativeDropXpInjector(), hooks.replace('/', '.'), constantTrue, EnvType.SERVER),
				"a hook that does not hand a constant false is left as it is");
	}

	/** NeoForge 26.2.0.93's handleBlockDrops, as its source reads; %s is the constant it hands spawnAfterBreak. */
	private static final String COMMON_HOOKS = """
	 package net.neoforged.neoforge.common;
	 import java.util.List;import net.minecraft.core.BlockPos;import net.minecraft.server.level.ServerLevel;import net.minecraft.world.entity.Entity;
	 import net.minecraft.world.entity.item.ItemEntity;import net.minecraft.world.item.ItemStack;import net.minecraft.world.level.block.entity.BlockEntity;
	 import net.minecraft.world.level.block.state.BlockState;import net.neoforged.neoforge.event.level.BlockDropsEvent;
	 public class CommonHooks{
	  public static void handleBlockDrops(ServerLevel level,BlockPos pos,BlockState state,BlockEntity blockEntity,List<ItemEntity> drops,Entity breaker,ItemStack tool){
	   BlockDropsEvent event=new BlockDropsEvent(level,pos,state,blockEntity,drops,breaker,tool);
	   NeoForge.EVENT_BUS.post(event);
	   if(!event.isCanceled()){
	    for(ItemEntity entity:event.getDrops())level.addFreshEntity(entity);
	    state.spawnAfterBreak(level,pos,tool,%s);
	    if(event.getDroppedExperience()>0)state.getBlock().popExperience(level,pos,event.getDroppedExperience());
	   }}}
	 """;
}
