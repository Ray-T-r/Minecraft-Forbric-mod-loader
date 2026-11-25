package org.quarry.carrier;

import fixture.chainhook.Trace;
import org.quarry.yard.Ground;
import org.quarry.yard.Spot;

/** A carrier mod's ground: clears its own way (and only then places). */
public class LoggedGround extends Ground {
	public LoggedGround() {
		super(false);
	}

	@Override
	public boolean clear(Spot spot, boolean moving) {
		Trace.add("logged clear " + spot);
		return super.clear(spot, moving);
	}
}
