package fixture.fluidreplay;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.material.Fluids;

/**
 * Hand-written probe, not game code. Each case is a fresh level with source lava at 0,64,0 over a block, water beside it
 * or not, and one update of the lava cell: a placement or a neighbour change. Per case: the whole trail and the cell's
 * block at the end ("lava" while the fluid is still there).
 */
public class Probe {
	public String probe() {
		List<String> out = new ArrayList<>();
		out.add(run("place gold", Blocks.GOLD_BLOCK, true, false));
		out.add(run("neighbor gold", Blocks.GOLD_BLOCK, true, true));
		out.add(run("place stone", Blocks.STONE, true, false));
		out.add(run("neighbor stone", Blocks.STONE, true, true));
		out.add(run("neighbor open", Blocks.STONE, false, true));
		out.add(run("neighbor sponge", Blocks.SPONGE, true, true));
		return String.join(" | ", out);
	}

	/** Exercises a NeoForge FluidPlaceBlockEvent listener overriding obsidian to basalt on placement and neighbour change. */
	public String probeEventOverride() throws Exception {
		Class<?> hooks = Class.forName("net.neoforged.neoforge.event.EventHooks");
		var field = hooks.getField("override");
		java.util.function.UnaryOperator<net.minecraft.world.level.block.state.BlockState> swap = state -> Blocks.BASALT.defaultBlockState();
		field.set(null, swap);
		try {
			return run("place override", Blocks.STONE, true, false) + " | " + run("neighbor override", Blocks.STONE, true, true);
		} finally {
			field.set(null, null);
		}
	}

	private static String run(String name, Block below, boolean water, boolean neighbour) {
		Level level = new Level();
		LiquidBlock lava = new LiquidBlock(Fluids.LAVA);
		BlockPos pos = new BlockPos(0, 64, 0);
		level.blocks.put(pos.below(), below.defaultBlockState());
		level.fluids.put(pos, Fluids.LAVA.defaultFluidState());
		if (water) level.fluids.put(new BlockPos(1, 64, 0), Fluids.WATER.defaultFluidState());
		if (neighbour) lava.neighborChanged(null, level, pos, Blocks.AIR, false);
		else lava.onPlace(null, level, pos, null, false);
		String block = level.fluids.containsKey(pos) ? "lava" : level.getBlockState(pos).toString();
		return name + ": " + (level.trail.isEmpty() ? "-" : String.join(", ", level.trail)) + "; block=" + block;
	}
}
