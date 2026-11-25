package org.example.sluice.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Hand-written stand-in, not any mod's code: another Fabric mod's cancellable HEAD hook on vanilla's shouldSpreadLiquid
 * (the shape of a flow veto): over a sponge the fluid neither spreads nor reacts. It writes "head@pos" on every entry, so
 * the trail counts how often the method is entered.
 */
@Mixin(LiquidBlock.class)
abstract class SluiceGateMixin {
	@Inject(method = "shouldSpreadLiquid", at = @At("HEAD"), cancellable = true)
	private void sluice$closed(Level level, BlockPos pos, BlockState state, CallbackInfoReturnable<Boolean> cir) {
		level.trail.add("head@" + pos);
		if (level.getBlockState(pos.below()).is(Blocks.SPONGE)) cir.setReturnValue(false);
	}
}
