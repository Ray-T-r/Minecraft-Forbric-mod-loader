package org.example.ambient.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** The same playback wrap, in a method the platform did not move: it binds as written and is left alone. */
@Mixin(Entity.class)
public abstract class AmbientMixin {
	@WrapOperation(method = "playAmbientSound",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;playSound(Lnet/minecraft/sounds/SoundEvent;FF)V"))
	private void ambient$play(Entity entity, SoundEvent sound, float volume, float pitch, Operation<Void> original) {
		original.call(entity, sound, volume / 2, pitch);
	}
}
