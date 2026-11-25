package net.neoforged.neoforge.fluids;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.material.FluidState;

/**
 * Fixture stand-in with the registry's own canInteract walk (per flow direction, the first interaction that holds runs
 * and the cell is handled) and vanilla's lava-meets-water rule registered, as NeoForge registers it. It writes
 * "registry@pos" each time it is asked.
 */
public final class FluidInteractionRegistry {
	private FluidInteractionRegistry() {
	}

	public static boolean canInteract(Level level, BlockPos pos) {
		level.trail.add("registry@" + pos);
		FluidState state = level.getFluidState(pos);
		if (!state.is(FluidTags.LAVA)) return false;
		for (Direction direction : LiquidBlock.POSSIBLE_FLOW_DIRECTIONS) {
			BlockPos relativePos = pos.relative(direction.getOpposite());
			if (level.getFluidState(relativePos).is(FluidTags.WATER)) {
				level.setBlockAndUpdate(pos, (state.isSource() ? Blocks.OBSIDIAN : Blocks.COBBLESTONE).defaultBlockState());
				level.levelEvent(1501, pos, 0);
				return true;
			}
		}
		return false;
	}
}
