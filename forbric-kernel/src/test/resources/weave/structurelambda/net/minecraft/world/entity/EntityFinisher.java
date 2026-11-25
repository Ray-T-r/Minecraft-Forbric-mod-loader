package net.minecraft.world.entity;

import net.minecraft.world.level.ServerLevelAccessor;

/** A stand-in for the spawn finalization a placed structure entity goes through: it marks the entity finished. */
public final class EntityFinisher {
	private EntityFinisher() {
	}

	public static String finish(String entity, ServerLevelAccessor level) {
		return entity + "+final";
	}
}
