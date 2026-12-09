package org.meadow.rest;

public final class Key {
	public static final Key FACING = new Key("facing");
	private final String name;

	private Key(String name) {
		this.name = name;
	}

	@Override public String toString() {
		return name;
	}
}
