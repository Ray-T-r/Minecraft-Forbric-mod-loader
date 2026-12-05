package org.quarry.yard;

import fixture.chainhook.Trace;

public class Kind implements KindExtension {
	private final String name;

	public Kind(String name) {
		this.name = name;
	}

	public void crumble(Ground ground, Spot spot, Stone stone) {
		Trace.add("crumble " + name + " at " + spot);
	}

	@Override
	public String toString() {
		return name;
	}
}
