package org.example.glow.mixin;

import java.util.Iterator;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.injection.callback.LocalCapture;

/**
 * Hand-written stand-in, not any mod's code: a Fabric mod's reaction written INSIDE vanilla's shouldSpreadLiquid, at its
 * first setBlockAndUpdate, with the method's locals captured (the shape of a nether mod's blue obsidian): lava that would
 * become obsidian over a gold block becomes crying obsidian instead. Natively it runs on placement and on a neighbour
 * change; the values it reads exist only inside that method.
 */
@Mixin(LiquidBlock.class)
public abstract class GlowingObsidianMixin {
	@Inject(method = "shouldSpreadLiquid",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;setBlockAndUpdate(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z", ordinal = 0),
			cancellable = true, locals = LocalCapture.CAPTURE_FAILSOFT)
	private void glow$overGold(Level level, BlockPos pos, BlockState state, CallbackInfoReturnable<Boolean> cir, boolean isOverSoulSoil,
			Iterator<Direction> directions, Direction direction, BlockPos neighbourPos, Block convertToBlock) {
		level.trail.add("glow " + convertToBlock + "@" + pos);
		if (convertToBlock == Blocks.OBSIDIAN && level.getBlockState(pos.below()).is(Blocks.GOLD_BLOCK)) {
			level.setBlockAndUpdate(pos, Blocks.CRYING_OBSIDIAN.defaultBlockState());
			cir.setReturnValue(false);
		}
	}
}
