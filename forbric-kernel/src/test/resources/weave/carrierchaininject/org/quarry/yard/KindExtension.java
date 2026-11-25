package org.quarry.yard;

/**
 * The carrier's extension of the kind, whose inherited implementation makes the vanilla placement on each of two exclusive
 * branches: itself on a remote ground, through the ground's own clear otherwise.
 */
public interface KindExtension {
	default boolean onBroken(Stone stone, Ground ground, Spot spot, Miner miner, boolean drop, Slurry slurry) {
		return ground.isRemote() ? ground.place(spot, slurry.legacy(), 11) : ground.clear(spot, false);
	}
}
