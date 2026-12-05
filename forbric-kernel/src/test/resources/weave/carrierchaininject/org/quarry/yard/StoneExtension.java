package org.quarry.yard;

/** The carrier's extension of the stone: asks the stone's kind, through a private accessor. */
public interface StoneExtension {
	private Stone self() {
		return (Stone) this;
	}

	default boolean onBroken(Ground ground, Spot spot, Miner miner, boolean drop, Slurry slurry) {
		return self().kind().onBroken(self(), ground, spot, miner, drop, slurry);
	}
}
