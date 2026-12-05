package net.neoforged.neoforge.common.extensions;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;

/**
 * A stand-in for NeoForge's native block sounds: each asks the state for its context-aware sound group, then plays its
 * sound on the entity handed in ({@code entity.playSound}), as vanilla's entity played it on itself.
 */
public interface IBlockExtension {
	default void playStepSound(BlockState state, Level level, BlockPos pos, Entity entity, float volume, float pitch) {
		SoundType sound = state.getSoundType(level, pos, entity);
		entity.playSound(sound.getStepSound(), sound.getVolume() * volume, sound.getPitch() * pitch);
	}

	default void playFallSound(BlockState state, Level level, BlockPos pos, LivingEntity entity) {
		SoundType sound = state.getSoundType(level, pos, entity);
		entity.playSound(sound.getFallSound(), sound.getVolume() * 0.5F, sound.getPitch() * 0.75F);
	}
}
