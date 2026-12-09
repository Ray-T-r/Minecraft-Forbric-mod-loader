package net.minecraft.fixture.overload;

/** Merged class: carrier wrapper overload declared FIRST, delegating to vanilla's overload declared SECOND. */
public class Beacon {
	public static final java.util.List<String> LOG = new java.util.ArrayList<>();

	public String signal(String color, String extra, int power) {
		LOG.add("carrier:" + color + ":" + extra + ":" + power);
		return signal(color);
	}

	public String signal(String color) {
		return ping(color);
	}

	public String ping(String color) {
		LOG.add("ping:" + color);
		return "lit:" + color;
	}
}
