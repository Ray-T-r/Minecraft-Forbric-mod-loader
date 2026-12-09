package net.minecraft.world.level.levelgen.structure.templatesystem;

import java.util.List;
import java.util.Optional;

import net.minecraft.core.BlockPos;
import net.minecraft.util.ProblemReporter;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntityFinisher;
import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/**
 * The class the mod was compiled against: vanilla's placeInWorld hands placeEntities what it reads off the settings, and
 * placeEntities' per-entity lambda captures the rotation, the mirror and the finalize flag themselves.
 */
public class StructureTemplate {
	private final List<String> entityInfoList;

	public StructureTemplate(List<String> entityInfoList) {
		this.entityInfoList = entityInfoList;
	}

	public boolean placeInWorld(ServerLevelAccessor level, BlockPos pos, BlockPos referencePos, StructurePlaceSettings settings,
			RandomSource random, int flags) {
		placeEntities(level, pos, settings.getMirror(), settings.getRotation(), settings.getRotationPivot(), settings.getBoundingBox(),
				settings.shouldFinalizeEntities(), new ProblemReporter());
		return true;
	}

	private void placeEntities(ServerLevelAccessor level, BlockPos pos, Mirror mirror, Rotation rotation, BlockPos pivot, BoundingBox box,
			boolean finalizeEntities, ProblemReporter reporter) {
		for (String info : entityInfoList) {
			Optional.of(info).ifPresent(entity -> {
				String placed = entity + "@" + rotation + "/" + mirror;
				if (finalizeEntities) placed = EntityFinisher.finish(placed, level);
				level.addFreshEntity(placed);
			});
		}
	}
}
