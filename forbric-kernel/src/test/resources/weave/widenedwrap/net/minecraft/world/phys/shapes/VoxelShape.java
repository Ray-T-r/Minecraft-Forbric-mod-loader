package net.minecraft.world.phys.shapes;

public record VoxelShape(String name) {
	@Override
	public String toString() {
		return name;
	}
}
