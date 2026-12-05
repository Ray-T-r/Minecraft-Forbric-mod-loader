package org.example.source.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** The same mod's landing redirect, capturing the block's y coordinate ({@code @Local(ordinal = 1) int}). */
@Mixin(LivingEntity.class)
public abstract class FallSourceMixin {
	@Redirect(method = "playBlockFallSound",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/block/state/BlockState;getSoundType()Lnet/minecraft/world/level/block/SoundType;"))
	private SoundType source$fall(BlockState state, @Local(ordinal = 1) int y) {
		return new SoundType(state.getBlock().soundType().name() + "+source@" + y);
	}
}
