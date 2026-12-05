package org.example.shared.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalIntRef;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** A step playback wrap asking for {@code @Share}d state, which a frame opened elsewhere cannot serve: left as written. */
@Mixin(Entity.class)
public abstract class SharedStepMixin {
	@WrapOperation(method = "playStepSound",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;playSound(Lnet/minecraft/sounds/SoundEvent;FF)V"))
	private void shared$step(Entity entity, SoundEvent sound, float volume, float pitch, Operation<Void> original, @Share("steps") LocalIntRef steps) {
		steps.set(steps.get() + 1);
		original.call(entity, sound, volume, pitch);
	}
}
