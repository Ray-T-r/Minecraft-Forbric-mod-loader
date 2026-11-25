package org.quarry.carrier;

import fixture.chainhook.Trace;
import org.quarry.yard.Ground;
import org.quarry.yard.Kind;
import org.quarry.yard.Miner;
import org.quarry.yard.Slurry;
import org.quarry.yard.Spot;
import org.quarry.yard.Stone;

/** A carrier mod's kind: breaks its own way, never through the placement. */
public class HardKind extends Kind {
	public HardKind() {
		super("hard");
	}

	@Override
	public boolean onBroken(Stone stone, Ground ground, Spot spot, Miner miner, boolean drop, Slurry slurry) {
		Trace.add("hard holds at " + spot);
		return false;
	}
}
