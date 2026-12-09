package net.minecraft.world.level.levelgen.structure.templatesystem;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/** A stand-in: how one placement turns, mirrors and finalizes its entities. */
public class StructurePlaceSettings {
	private final Rotation rotation;
	private final Mirror mirror;
	private final boolean finalizeEntities;

	public StructurePlaceSettings(Rotation rotation, Mirror mirror, boolean finalizeEntities) {
		this.rotation = rotation;
		this.mirror = mirror;
		this.finalizeEntities = finalizeEntities;
	}

	public Rotation getRotation() {
		return rotation;
	}

	public Mirror getMirror() {
		return mirror;
	}

	public BlockPos getRotationPivot() {
		return null;
	}

	public BoundingBox getBoundingBox() {
		return null;
	}

	public boolean shouldFinalizeEntities() {
		return finalizeEntities;
	}
}
