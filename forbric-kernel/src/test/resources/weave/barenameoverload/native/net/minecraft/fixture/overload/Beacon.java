package net.minecraft.fixture.overload;

/** Vanilla reference: only declares the one-argument overload. */
public class Beacon {
	public static final java.util.List<String> LOG = new java.util.ArrayList<>();

	public String signal(String color) {
		return ping(color);
	}

	public String ping(String color) {
		LOG.add("ping:" + color);
		return "lit:" + color;
	}
}
