package net.minecraft.core;

/** Fixture stand-in. A class, not a record: a replay is told apart by the position object a neighbour change hands on. */
public final class BlockPos {
	private final int x, y, z;

	public BlockPos(int x, int y, int z) {
		this.x = x;
		this.y = y;
		this.z = z;
	}

	public BlockPos below() {
		return new BlockPos(x, y - 1, z);
	}

	public BlockPos relative(Direction direction) {
		return new BlockPos(x + direction.dx, y + direction.dy, z + direction.dz);
	}

	@Override
	public boolean equals(Object other) {
		return other instanceof BlockPos pos && pos.x == x && pos.y == y && pos.z == z;
	}

	@Override
	public int hashCode() {
		return (x * 31 + y) * 31 + z;
	}

	@Override
	public String toString() {
		return x + "," + y + "," + z;
	}
}
