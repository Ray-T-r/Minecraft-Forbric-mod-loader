package forbric.fluidheadprobe;

import java.nio.file.*;
import java.util.*;
import com.google.gson.GsonBuilder;
import net.fabricmc.fabric.api.block.v1.FluidFlowEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/**
 * Exercises the released HEAD handlers of LiquidBlock.shouldSpreadLiquid — fabric-block-api's FluidFlowEvents veto and,
 * in a separate Create Fly world, Create Fly's lava + honey reaction — plus the gate's own Fabric capture probe
 * (forbricfluidcapture: a reaction at the method's first setBlockAndUpdate that captures its locals, and a HEAD hook
 * that counts entries) and NeoForge's BlockEvent.FluidPlaceBlockEvent, on placement and on a neighbour change, in a real
 * server; only staged in isolated gate worlds.
 *
 * <p>Create Fly's LiquidBlockMixin injects at HEAD and runs its own FluidInteractionRegistry (which includes lava + water
 * -> obsidian/cobblestone) before fabric-block-api's HEAD veto and before vanilla's setBlockAndUpdate (verified on native
 * Fabric 0.19.5 + MC 26.2 with fabric-api 0.161.0 and create-fly.jar: both place.veto.reaction and neighbor.veto.reaction
 * become minecraft:obsidian). Therefore the vanilla-reaction cases (fabric-block-api's veto over lava+water, NeoForge's
 * FluidPlaceBlockEvent count/override, and the capture probe) run in a world without Create Fly, while Create Fly's
 * honey reaction and native HEAD ordering run in a separate world with Create Fly.
 *
 * <p>Neighbours are set with flags 19 (neighbour updates, no shape updates: a shape update schedules a fluid tick of its
 * own, which no handler is asked about).
 */
@Mod("forbricfluidheadprobe")
public final class FluidHeadProbe {
	private static final int NEIGHBOURS = 1 | 2 | 16;
	private static MinecraftServer server;
	private static int ticks;
	private static final Set<BlockPos> DENIED = new HashSet<>();
	private static final List<String> FLUID_PLACE_EVENTS = new ArrayList<>();
	private static BlockPos overridePos;
	private static final List<Map<String, Object>> cases = new ArrayList<>();

	public FluidHeadProbe(IEventBus bus) {
		NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, e -> { server = e.getServer(); server.overworld().setChunkForced(0, 0, true); });
		NeoForge.EVENT_BUS.addListener(BlockEvent.FluidPlaceBlockEvent.class, e -> {
			Block block = e.getNewState().getBlock();
			FLUID_PLACE_EVENTS.add(e.getPos().getX() + "," + e.getPos().getZ() + ":" + BuiltInRegistries.BLOCK.getKey(block).getPath());
			if (overridePos != null && overridePos.equals(e.getPos())) {
				e.setNewState(Blocks.NETHERITE_BLOCK.defaultBlockState());
			}
		});
		NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, e -> {
			if (e.getServer() != server || ++ticks != 30) return;
			try { run(); } catch (Throwable t) { test("infrastructure", () -> { throw t; }); } finally { finish(); }
		});
	}

	interface Case { void run() throws Throwable; }

	private static void test(String name, Case body) {
		String error = "";
		DENIED.clear();
		FLUID_PLACE_EVENTS.clear();
		overridePos = null;
		try { body.run(); } catch (Throwable t) { error = t.toString(); t.printStackTrace(); }
		DENIED.clear();
		FLUID_PLACE_EVENTS.clear();
		overridePos = null;
		cases.add(Map.of("name", name, "pass", error.isEmpty(), "detail", error));
		System.out.println("[FluidHeadProbe] " + name + " " + (error.isEmpty() ? "PASS" : error));
	}

	private static void require(boolean ok, String message) { if (!ok) throw new AssertionError(message); }

	private static BlockPos cell(ServerLevel w, int x) {
		return cell(w, x, 10);
	}

	private static BlockPos cell(ServerLevel w, int x, int z) {
		BlockPos p = new BlockPos(x, 80, z);
		for (BlockPos q : BlockPos.betweenClosed(p.offset(-1, -1, -1), p.offset(1, 1, 1))) w.setBlock(q, Blocks.AIR.defaultBlockState(), 18);
		w.setBlock(p.below(), Blocks.STONE.defaultBlockState(), 18);
		return p;
	}

	private static boolean ticked(ServerLevel w, BlockPos p) { return w.getFluidTicks().hasScheduledTick(p, Fluids.LAVA); }

	/** What the capture probe counted so far: entries into shouldSpreadLiquid for lava over gold, or its reactions. */
	private static int counted(String what) { return Integer.getInteger("forbric.fluidcapture." + what, 0); }

	private static void run() {
		ServerLevel world = server.overworld();
		FluidFlowEvents.ALLOW.register((fluid, level, pos) -> !DENIED.contains(pos.immutable()));
		BlockState lava = Blocks.LAVA.defaultBlockState(), flowingLava = lava.setValue(LiquidBlock.LEVEL, 1);
		Fluid honey = BuiltInRegistries.FLUID.getValue(Identifier.fromNamespaceAndPath("create", "honey"));
		boolean hasCreate = honey != null && honey != Fluids.EMPTY;

		// Placement: NeoForge's onPlace asks vanilla's shouldSpreadLiquid, so the veto holds there with or without the kernel.
		test("place.veto", () -> {
			BlockPos p = cell(world, 2); DENIED.add(p);
			world.setBlock(p, lava, 3);
			require(!ticked(world, p), "a vetoed lava placement scheduled a fluid tick");
		});
		// A neighbour change: vanilla asks shouldSpreadLiquid again, so the veto holds; NeoForge asks its registry instead.
		test("neighbor.veto", () -> {
			BlockPos p = cell(world, 6); DENIED.add(p);
			world.setBlock(p, lava, 3);
			require(!ticked(world, p), "premise: the placement was vetoed");
			world.setBlock(p.east(), Blocks.STONE.defaultBlockState(), NEIGHBOURS);
			require(!ticked(world, p), "a vetoed lava cell scheduled a fluid tick on a neighbour change");
		});
		// Not vetoed: lava beside water becomes obsidian; without Create Fly's HEAD registry, NeoForge's FluidPlaceBlockEvent fires once.
		test("neighbor.allow.reaction", () -> {
			BlockPos p = cell(world, 14);
			world.setBlock(p, lava, 3);
			FLUID_PLACE_EVENTS.clear();
			world.setBlock(p.east(), Blocks.WATER.defaultBlockState(), NEIGHBOURS);
			require(world.getBlockState(p).is(Blocks.OBSIDIAN), "result=" + world.getBlockState(p));
			if (!hasCreate) {
				require(FLUID_PLACE_EVENTS.equals(List.of("14,10:obsidian")), "fluidPlaceEvents=" + FLUID_PLACE_EVENTS);
			}
		});

		if (!hasCreate) {
			test("neighbor.veto.reaction", () -> {
				BlockPos p = cell(world, 10); DENIED.add(p);
				world.setBlock(p, lava, 3);
				FLUID_PLACE_EVENTS.clear();
				world.setBlock(p.east(), Blocks.WATER.defaultBlockState(), NEIGHBOURS);
				require(world.getBlockState(p).is(Blocks.LAVA), "a vetoed lava cell reacted with water on a neighbour change: " + world.getBlockState(p));
				require(FLUID_PLACE_EVENTS.isEmpty(), "vetoed cell fired FluidPlaceBlockEvent: " + FLUID_PLACE_EVENTS);
			});
			// NeoForge FluidPlaceBlockEvent listener changing the resulting block state on a neighbour change must keep working
			// whether NeoForge's registry (off/replay-off) or replayed shouldSpreadLiquid (fixed) handled the reaction.
			test("neighbor.allow.event", () -> {
				BlockPos p = cell(world, 18);
				world.setBlock(p, lava, 3);
				FLUID_PLACE_EVENTS.clear();
				overridePos = p;
				world.setBlock(p.east(), Blocks.WATER.defaultBlockState(), NEIGHBOURS);
				require(world.getBlockState(p).is(Blocks.NETHERITE_BLOCK), "result=" + world.getBlockState(p));
				require(FLUID_PLACE_EVENTS.equals(List.of("18,10:obsidian")), "fluidPlaceEvents=" + FLUID_PLACE_EVENTS);
			});
			// The capture probe's reaction, written inside vanilla's method with its locals captured: over gold, lava beside
			// water becomes crying obsidian. Placement asks vanilla's method on NeoForge's base, so it holds there.
			test("place.capture.reaction", () -> {
				BlockPos p = cell(world, 2, 4); world.setBlock(p.below(), Blocks.GOLD_BLOCK.defaultBlockState(), 18);
				world.setBlock(p.east(), Blocks.WATER.defaultBlockState(), 18);
				int captured = counted("capture");
				FLUID_PLACE_EVENTS.clear();
				world.setBlock(p, lava, 3);
				require(world.getBlockState(p).is(Blocks.CRYING_OBSIDIAN), "result=" + world.getBlockState(p));
				require(counted("capture") - captured == 1, "the capture handler ran " + (counted("capture") - captured) + " times");
				require(FLUID_PLACE_EVENTS.isEmpty(), "cancelled capture reaction fired spurious FluidPlaceBlockEvent: " + FLUID_PLACE_EVENTS);
			});
			// A neighbour change: vanilla asks the method again, so the captured reaction runs there too, once.
			test("neighbor.capture.reaction", () -> {
				BlockPos p = cell(world, 6, 4); world.setBlock(p.below(), Blocks.GOLD_BLOCK.defaultBlockState(), 18);
				world.setBlock(p, lava, 3);
				require(world.getBlockState(p).is(Blocks.LAVA), "premise: lava over gold alone stays lava: " + world.getBlockState(p));
				int entered = counted("head"), captured = counted("capture");
				FLUID_PLACE_EVENTS.clear();
				world.setBlock(p.east(), Blocks.WATER.defaultBlockState(), NEIGHBOURS);
				require(world.getBlockState(p).is(Blocks.CRYING_OBSIDIAN), "result=" + world.getBlockState(p));
				require(counted("capture") - captured == 1, "the capture handler ran " + (counted("capture") - captured) + " times");
				require(counted("head") - entered == 1, "shouldSpreadLiquid was entered " + (counted("head") - entered) + " times");
				require(FLUID_PLACE_EVENTS.isEmpty(), "cancelled capture reaction fired spurious FluidPlaceBlockEvent: " + FLUID_PLACE_EVENTS);
			});
			// A neighbour change with nothing to react with: the method is entered exactly once, however many mixins wrap the
			// registry question, and the lava still ticks.
			test("neighbor.capture.open", () -> {
				BlockPos p = cell(world, 10, 4); world.setBlock(p.below(), Blocks.GOLD_BLOCK.defaultBlockState(), 18);
				world.setBlock(p, lava, 3);
				int entered = counted("head");
				world.setBlock(p.east(), Blocks.STONE.defaultBlockState(), NEIGHBOURS);
				require(counted("head") - entered == 1, "shouldSpreadLiquid was entered " + (counted("head") - entered) + " times");
				require(world.getBlockState(p).is(Blocks.LAVA) && ticked(world, p), "result=" + world.getBlockState(p) + " ticked=" + ticked(world, p));
			});
			return;
		}

		BlockState honeyBlock = honey.defaultFluidState().createLegacyBlock();
		// Create Fly's HEAD reaction: flowing lava beside honey becomes limestone (its own registry, not NeoForge's).
		test("create.place.reaction", () -> {
			BlockPos p = cell(world, 18);
			world.setBlock(p.east(), honeyBlock, 18);
			world.setBlock(p, flowingLava, 3);
			require(world.getBlockState(p).is(BuiltInRegistries.BLOCK.getValue(Identifier.fromNamespaceAndPath("create", "limestone"))), "result=" + world.getBlockState(p));
		});
		test("create.neighbor.reaction", () -> {
			BlockPos p = cell(world, 22);
			world.setBlock(p, flowingLava, 3);
			require(world.getBlockState(p).is(Blocks.LAVA), "premise: flowing lava alone stays lava: " + world.getBlockState(p));
			world.setBlock(p.east(), honeyBlock, NEIGHBOURS);
			require(world.getBlockState(p).is(BuiltInRegistries.BLOCK.getValue(Identifier.fromNamespaceAndPath("create", "limestone"))), "result=" + world.getBlockState(p));
		});
		// Native Fabric 0.19.5 oracle with fabric-api 0.161.0 + Create Fly: Create Fly's HEAD runs before fabric-block-api's
		// HEAD veto on both placement and neighbour change, turning vetoed lava beside water into obsidian on both paths.
		test("create.veto.order", () -> {
			BlockPos placed = cell(world, 26); DENIED.add(placed);
			world.setBlock(placed.east(), Blocks.WATER.defaultBlockState(), 18);
			world.setBlock(placed, lava, 3);
			require(world.getBlockState(placed).is(Blocks.OBSIDIAN), "place result=" + world.getBlockState(placed));
			BlockPos changed = cell(world, 30); DENIED.add(changed);
			world.setBlock(changed, lava, 3);
			world.setBlock(changed.east(), Blocks.WATER.defaultBlockState(), NEIGHBOURS);
			require(world.getBlockState(changed).is(Blocks.OBSIDIAN), "neighbor result=" + world.getBlockState(changed));
		});
	}

	private static void finish() {
		try { Files.writeString(Path.of("fluid-head-probe.json"), new GsonBuilder().setPrettyPrinting().create().toJson(Map.of("cases", cases))); }
		catch (Exception e) { e.printStackTrace(); }
		server.halt(false);
	}
}
