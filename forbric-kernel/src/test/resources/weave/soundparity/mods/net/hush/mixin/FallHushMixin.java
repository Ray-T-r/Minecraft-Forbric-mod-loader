package net.hush.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import fixture.soundparity.Felt;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** The same mod's landing-sound playback wrap, capturing the landing state as a plain {@code @Local}: the one state local. */
@Mixin(LivingEntity.class)
public abstract class FallHushMixin {
	@WrapOperation(method = "playBlockFallSound",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/LivingEntity;playSound(Lnet/minecraft/sounds/SoundEvent;FF)V"))
	private void hush$fall(LivingEntity entity, SoundEvent sound, float volume, float pitch, Operation<Void> original, @Local BlockState state) {
		original.call(entity, new SoundEvent(sound.name() + "~" + (state.getBlock() instanceof Felt ? "felt" : "plain")), volume, pitch);
	}
}
