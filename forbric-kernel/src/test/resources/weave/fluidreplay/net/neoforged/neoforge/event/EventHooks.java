package net.neoforged.neoforge.event;

import java.util.function.UnaryOperator;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Fixture stand-in for NeoForge's {@code EventHooks.fireFluidPlaceBlockEvent}: records each event on the level's trail
 * and lets a test listener override the resulting {@link BlockState}, as {@code BlockEvent.FluidPlaceBlockEvent} does.
 */
public final class EventHooks {
	public static UnaryOperator<BlockState> override;

	private EventHooks() {
	}

	public static BlockState fireFluidPlaceBlockEvent(LevelAccessor level, BlockPos pos, BlockPos liquidPos, BlockState state) {
		if (level instanceof Level l) l.trail.add("fluidPlaceEvent " + state + "@" + pos);
		return override != null ? override.apply(state) : state;
	}
}
