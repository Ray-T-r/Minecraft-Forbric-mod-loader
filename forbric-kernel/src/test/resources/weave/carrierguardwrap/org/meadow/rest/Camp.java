package org.meadow.rest;

/** Merged class: carrier added an early-return guard before getProp(FACING). */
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
		if (!this.spotAt(pos).hasProp(Key.FACING)) {
			return "OK";
		}
		String dir = this.spotAt(pos).getProp(Key.FACING);
		if (daytime) return "DAY_PROBLEM:" + dir;
		return "SLEPT:" + dir;
	}
}
