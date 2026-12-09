package org.meadow.rest;

public class Spot {
	protected final Object owner;
	private final String facing;

	public Spot(Object owner, String facing) {
		this.owner = owner;
		this.facing = facing;
	}

	public boolean hasProp(Key key) {
		return key == Key.FACING && facing != null;
	}

	public String getProp(Key key) {
		if (!hasProp(key)) throw new IllegalArgumentException("missing " + key);
		return facing;
	}
}
