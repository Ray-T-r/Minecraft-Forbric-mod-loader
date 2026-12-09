package net.minecraft.world.entity;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.block.Rotation;

/** A stand-in for the spawn finalization a placed structure entity goes through: it marks the entity finished. */
public final class EntityFinisher {
	public static final List<Rotation> HEAD_SEEN = new ArrayList<>();

	private EntityFinisher() {
	}

	public static String finish(String entity, ServerLevelAccessor level) {
		return entity + "+final";
	}
}
