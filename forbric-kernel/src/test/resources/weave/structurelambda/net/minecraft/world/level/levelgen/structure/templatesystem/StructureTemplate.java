package net.minecraft.world.level.levelgen.structure.templatesystem;

import java.util.List;
import java.util.Optional;

import net.minecraft.core.BlockPos;
import net.minecraft.util.ProblemReporter;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntityFinisher;
import net.minecraft.world.level.ServerLevelAccessor;

/**
 * A stand-in for the merged base's StructureTemplate: NeoForge's placeInWorld hands the entities to
 * addEntitiesToWorld(level, pos, settings, reporter), whose per-entity lambda reads the rotation, the mirror and whether
 * to finalize off the settings. Vanilla's placeEntities, and the lambda it created, are not here at all.
 */
public class StructureTemplate {
	private final List<String> entityInfoList;

	public StructureTemplate(List<String> entityInfoList) {
		this.entityInfoList = entityInfoList;
	}

	public boolean placeInWorld(ServerLevelAccessor level, BlockPos pos, BlockPos referencePos, StructurePlaceSettings settings,
			RandomSource random, int flags) {
		addEntitiesToWorld(level, pos, settings, new ProblemReporter());
		return true;
	}

	private void addEntitiesToWorld(ServerLevelAccessor level, BlockPos pos, StructurePlaceSettings settings, ProblemReporter reporter) {
		for (String info : entityInfoList) {
			Optional.of(info).ifPresent(entity -> {
				String placed = entity + "@" + settings.getRotation() + "/" + settings.getMirror();
				if (settings.shouldFinalizeEntities()) placed = EntityFinisher.finish(placed, level);
				level.addFreshEntity(placed);
			});
		}
	}
}
