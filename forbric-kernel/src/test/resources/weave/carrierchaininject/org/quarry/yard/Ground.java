package org.quarry.yard;

import java.util.HashMap;
import java.util.Map;

import fixture.chainhook.Trace;

/** The vanilla operation every break ends in: a placement. */
public class Ground {
	private final boolean remote;
	private final Map<String, Stone> stones = new HashMap<>();

	public Ground(boolean remote) {
		this.remote = remote;
	}

	public boolean isRemote() {
		return this.remote;
	}

	public void put(Spot spot, Stone stone) {
		stones.put(spot.name(), stone);
	}

	public Stone stoneAt(Spot spot) {
		Stone stone = stones.get(spot.name());
		return stone != null ? stone : new Stone(new Kind("air"));
	}

	public Slurry slurryAt(Spot spot) {
		return new Slurry("air");
	}

	public boolean place(Spot spot, Stone stone, int flags) {
		Trace.add("place " + spot + " " + stone + " flags " + flags);
		stones.put(spot.name(), stone);
		return true;
	}

	public boolean clear(Spot spot, boolean moving) {
		Slurry slurry = this.slurryAt(spot);
		return this.place(spot, slurry.legacy(), 3 | (moving ? 64 : 0));
	}
}
