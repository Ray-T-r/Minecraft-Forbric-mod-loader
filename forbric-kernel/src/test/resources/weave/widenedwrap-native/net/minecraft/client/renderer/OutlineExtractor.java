package net.minecraft.client.renderer;

import net.minecraft.client.renderer.state.OutlineState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;

/** The body the guest was written for: both constructions in vanilla's own forms, nothing appended. */
public class OutlineExtractor {
	public OutlineState extractOutline(BlockPos pos, boolean detailed) {
		BlockState state = new BlockState("stone");
		VoxelShape shape = new VoxelShape("cube");
		if (detailed) return new OutlineState(pos, false, shape, new VoxelShape("slab"));
		return new OutlineState(pos, false, shape);
	}
}
