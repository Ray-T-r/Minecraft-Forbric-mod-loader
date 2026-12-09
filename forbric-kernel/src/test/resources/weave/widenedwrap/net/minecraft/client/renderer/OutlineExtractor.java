package net.minecraft.client.renderer;

import java.util.List;

import net.minecraft.client.renderer.state.OutlineState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Fixture stand-in for the surviving carrier's body: both constructions are made in the carrier's widened forms, with the
 * custom renderers its event collected appended, so a wrap written against vanilla's short form names a construction this
 * body never makes.
 */
public class OutlineExtractor {
	private final List<String> collected = List.of("glow");

	public OutlineState extractOutline(BlockPos pos, boolean detailed) {
		BlockState state = new BlockState("stone");
		VoxelShape shape = new VoxelShape("cube");
		if (detailed) return new OutlineState(pos, false, shape, new VoxelShape("slab"), collected);
		return new OutlineState(pos, false, shape, collected);
	}
}
