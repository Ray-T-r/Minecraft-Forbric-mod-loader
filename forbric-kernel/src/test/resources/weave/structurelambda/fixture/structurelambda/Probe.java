package fixture.structurelambda;

import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntityFinisher;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

/** Places a template holding a pig and a cow, turned a quarter clockwise and mirrored: what the level was given. */
public class Probe {
	public String probe() {
		EntityFinisher.HEAD_SEEN.clear();
		StructureTemplate template = new StructureTemplate(List.of("pig", "cow"));
		Level level = new Level();
		template.placeInWorld(level, new BlockPos(), new BlockPos(), new StructurePlaceSettings(Rotation.CLOCKWISE_90, Mirror.FRONT_BACK, true),
				new RandomSource(), 2);
		return "placed " + String.join(", ", level.entities) + " | head " + EntityFinisher.HEAD_SEEN;
	}
}
