package net.minecraft.client.renderer.state;

import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Fixture stand-in for a render state whose constructors the surviving carrier widened: vanilla's short and long forms
 * are still declared, and each has a twin with the carrier's list of custom renderers appended. The long twin also
 * starts with the short form's parameters, so by prefix alone both twins look like the short form widened.
 */
public final class OutlineState {
	public final BlockPos pos;
	public final boolean translucent;
	public final VoxelShape shape;
	public final VoxelShape collision;
	public final List<String> renderers;
	/** What a mod puts on the state after it is built; "none" until then. */
	public String highlight = "none";

	public OutlineState(BlockPos pos, boolean translucent, VoxelShape shape) {
		this(pos, translucent, shape, shape, List.of());
	}

	public OutlineState(BlockPos pos, boolean translucent, VoxelShape shape, VoxelShape collision) {
		this(pos, translucent, shape, collision, List.of());
	}

	public OutlineState(BlockPos pos, boolean translucent, VoxelShape shape, List<String> renderers) {
		this(pos, translucent, shape, shape, renderers);
	}

	public OutlineState(BlockPos pos, boolean translucent, VoxelShape shape, VoxelShape collision, List<String> renderers) {
		this.pos = pos;
		this.translucent = translucent;
		this.shape = shape;
		this.collision = collision;
		this.renderers = renderers;
	}

	@Override
	public String toString() {
		return "[pos=" + pos + " shape=" + shape + " collision=" + collision + " renderers=" + renderers + " highlight=" + highlight + "]";
	}
}
