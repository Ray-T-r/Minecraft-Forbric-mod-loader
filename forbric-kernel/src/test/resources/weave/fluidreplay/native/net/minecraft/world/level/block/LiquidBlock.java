package net.minecraft.world.level.block;

import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FlowingFluid;

/**
 * Hand-written stand-in, not game code: the liquid block as the guests' own loader has it (vanilla 26.2). Placing and a
 * neighbour change both ask {@code shouldSpreadLiquid} and schedule a fluid tick when it answers true.
 */
public class LiquidBlock extends Block {
	public static final List<Direction> POSSIBLE_FLOW_DIRECTIONS = List.of(Direction.DOWN, Direction.SOUTH, Direction.NORTH,
			Direction.EAST, Direction.WEST);
	public final FlowingFluid fluid;

	public LiquidBlock(FlowingFluid fluid) {
		super("lava");
		this.fluid = fluid;
	}

	public void onPlace(BlockState state, Level level, BlockPos pos, BlockState oldState, boolean movedByPiston) {
		if (this.shouldSpreadLiquid(level, pos, state)) {
			level.scheduleTick(pos, fluid, 30);
		}
	}

	public void neighborChanged(BlockState state, Level level, BlockPos pos, Block neighborBlock, boolean movedByPiston) {
		if (this.shouldSpreadLiquid(level, pos, state)) {
			level.scheduleTick(pos, fluid, 30);
		}
	}

	private boolean shouldSpreadLiquid(Level level, BlockPos pos, BlockState state) {
		if (this.fluid.is(FluidTags.LAVA)) {
			boolean isOverSoulSoil = level.getBlockState(pos.below()).is(Blocks.SOUL_SOIL);
			for (Direction direction : POSSIBLE_FLOW_DIRECTIONS) {
				BlockPos neighbourPos = pos.relative(direction.getOpposite());
				if (level.getFluidState(neighbourPos).is(FluidTags.WATER)) {
					Block convertToBlock = level.getFluidState(pos).isSource() ? Blocks.OBSIDIAN : Blocks.COBBLESTONE;
					level.setBlockAndUpdate(pos, convertToBlock.defaultBlockState());
					this.fizz(level, pos);
					return false;
				}
				if (isOverSoulSoil && level.getBlockState(neighbourPos).is(Blocks.BLUE_ICE)) {
					level.setBlockAndUpdate(pos, Blocks.BASALT.defaultBlockState());
					this.fizz(level, pos);
					return false;
				}
			}
		}
		return true;
	}

	private void fizz(LevelAccessor level, BlockPos pos) {
		level.levelEvent(1501, pos, 0);
	}
}
