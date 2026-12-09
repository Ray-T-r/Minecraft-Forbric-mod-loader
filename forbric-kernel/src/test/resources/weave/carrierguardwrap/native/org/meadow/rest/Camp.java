package org.meadow.rest;

/** Vanilla reference: calls getProp(FACING) directly with no guard ahead of it. */
public class Camp {
	private Spot spot;
	private boolean daytime;

	public void place(Spot spot, boolean daytime) {
		this.spot = spot;
		this.daytime = daytime;
	}

	public Spot spotAt(int pos) {
		return spot;
	}

	public String rest(int pos) {
		String dir = this.spotAt(pos).getProp(Key.FACING);
		if (daytime) return "DAY_PROBLEM:" + dir;
		return "SLEPT:" + dir;
	}
}
