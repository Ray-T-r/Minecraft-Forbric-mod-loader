package org.example.snow.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.SoundType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** A step-sound mod that modifies the queried group's VALUE rather than wrapping the query, with the step's position captured. */
@Mixin(Entity.class)
public abstract class StepSnowMixin {
	@ModifyExpressionValue(method = "playStepSound",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/block/state/BlockState;getSoundType()Lnet/minecraft/world/level/block/SoundType;"))
	private SoundType snow$step(SoundType original, @Local(argsOnly = true) BlockPos pos) {
		return new SoundType(original.name() + "+snow" + pos.y());
	}
}
