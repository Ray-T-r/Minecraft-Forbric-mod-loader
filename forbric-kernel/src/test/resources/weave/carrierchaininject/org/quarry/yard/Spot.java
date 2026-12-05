package org.quarry.yard;

public class Spot {
	private final String name;

	public Spot(String name) {
		this.name = name;
	}

	public String name() {
		return name;
	}

	@Override
	public String toString() {
		return name;
	}
}
