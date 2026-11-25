package net.minecraft.world.level.block;

import net.minecraft.sounds.SoundEvent;

/** A stand-in: a sound group's name, the step and landing sounds it plays, and its volume and pitch. */
public record SoundType(String name) {
	public SoundEvent getStepSound() {
		return new SoundEvent(name);
	}

	public SoundEvent getFallSound() {
		return new SoundEvent(name);
	}

	public float getVolume() {
		return 1.0F;
	}

	public float getPitch() {
		return 1.0F;
	}
}
