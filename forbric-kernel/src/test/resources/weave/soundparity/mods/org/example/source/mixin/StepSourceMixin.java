package org.example.source.mixin;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** A mod that REDIRECTS the query in the combination and muffled steps: it answers from the state itself, the query never made. */
@Mixin(Entity.class)
public abstract class StepSourceMixin {
	@Redirect(method = {"playCombinationStepSounds", "playMuffledStepSound"},
			at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/block/state/BlockState;getSoundType()Lnet/minecraft/world/level/block/SoundType;"))
	private SoundType source$step(BlockState state) {
		return new SoundType(state.getBlock().soundType().name() + "+source");
	}
}
