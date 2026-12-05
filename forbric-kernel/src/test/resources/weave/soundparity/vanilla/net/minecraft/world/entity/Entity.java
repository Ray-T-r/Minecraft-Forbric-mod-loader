package net.minecraft.world.entity;

import net.minecraft.core.BlockPos;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;

/**
 * A stand-in for vanilla's Entity step sounds: each of the three methods asks the state for its sound group and plays its
 * step sound on the entity itself ({@code this.playSound}). The muffled and combination steps never call playStepSound.
 */
public class Entity {
	private final Level level;
	private double x, y, z;

	public Entity(Level level) {
		this.level = level;
	}

	public Level level() {
		return level;
	}

	public double getX() {
		return x;
	}

	public double getY() {
		return y;
	}

	public double getZ() {
		return z;
	}

	public void setPos(double x, double y, double z) {
		this.x = x;
		this.y = y;
		this.z = z;
	}

	/** Plays a sound at the entity: the level records it with its volume. */
	public void playSound(SoundEvent sound, float volume, float pitch) {
		level.sounds.add(sound.name() + " " + volume);
	}

	protected void playStepSound(BlockPos pos, BlockState state) {
		SoundType sound = state.getSoundType();
		this.playSound(sound.getStepSound(), sound.getVolume() * 0.15F, sound.getPitch());
	}

	protected void playCombinationStepSounds(BlockState primary, BlockState secondary) {
		SoundType sound = primary.getSoundType();
		this.playSound(sound.getStepSound(), sound.getVolume() * 0.15F, sound.getPitch());
		this.playMuffledStepSound(secondary);
	}

	protected void playMuffledStepSound(BlockState state) {
		SoundType sound = state.getSoundType();
		this.playSound(sound.getStepSound(), sound.getVolume() * 0.05F, sound.getPitch() * 0.8F);
	}

	/** A sound the platform did not move: both shapes ask the state here themselves. */
	protected void playPlaceSound(BlockState state) {
		this.level().playSound(this, null, state.getSoundType(), 1.0F, 1.0F);
	}

	/** A sound the entity plays on itself on both shapes: the platform moved nothing here. */
	protected void playAmbientSound() {
		this.playSound(new SoundEvent("ambient"), 1.0F, 1.0F);
	}

	/** One step onto {@code state}, as movement makes it. */
	public void stepOn(BlockPos pos, BlockState state) {
		playStepSound(pos, state);
	}

	/** One step onto {@code primary} with {@code secondary} sounding under it. */
	public void stepOnCombination(BlockState primary, BlockState secondary, BlockPos pos) {
		playCombinationStepSounds(primary, secondary);
	}
}
