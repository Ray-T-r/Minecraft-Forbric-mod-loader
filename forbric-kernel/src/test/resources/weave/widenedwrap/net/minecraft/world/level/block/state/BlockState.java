package net.minecraft.world.level.block.state;

public record BlockState(String name) {
	@Override
	public String toString() {
		return name;
	}
}
