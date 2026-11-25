package net.hush.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import fixture.soundparity.Felt;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * A step-sound mod that wraps the PLAYBACK, not the query: vanilla's {@code this.playSound(...)} in playStepSound, with the
 * step's state as an argument capture. It marks the sound by the block stepped on and doubles its volume, passing both to
 * its original.
 */
@Mixin(Entity.class)
public abstract class StepHushMixin {
	@WrapOperation(method = "playStepSound",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;playSound(Lnet/minecraft/sounds/SoundEvent;FF)V"))
	private void hush$step(Entity entity, SoundEvent sound, float volume, float pitch, Operation<Void> original, @Local(argsOnly = true) BlockState state) {
		original.call(entity, new SoundEvent(sound.name() + "~" + (state.getBlock() instanceof Felt ? "felt" : "plain")), volume * 2, pitch);
	}
}
