/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.runtime;
import net.minecraft.sounds.SoundEvent;import net.minecraft.world.entity.Entity;
import net.forbric.kernel.interop.BlockSoundCallbackScope;

/**
 * The sound NeoForge's block plays on the entity it is handed, where vanilla's entity played it on itself: through the guest
 * wraps of that playback opened for this entity, composed, the innermost handed the native {@code playSound}.
 */
public final class KernelBlockSoundPlayback {
	private KernelBlockSoundPlayback() { }
	public static void play(Entity entity,SoundEvent sound,float volume,float pitch){
		if(!BlockSoundCallbackScope.playing(entity)){entity.playSound(sound,volume,pitch);return;}
		BlockSoundCallbackScope.play(new Object[]{entity,sound,volume,pitch},KernelBlockSoundPlayback::played);
	}
	/** The native playback of {@code [entity, sound, volume, pitch]}, as the innermost handler passed them on. */
	private static Object played(Object[] args){((Entity)args[0]).playSound((SoundEvent)args[1],((Number)args[2]).floatValue(),((Number)args[3]).floatValue());return null;}
}
