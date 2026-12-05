package org.quarry.yard;

/** The carrier's break event: never cancelled here. */
public final class Hooks {
	private Hooks() {
	}

	public static Verdict fireBreak(Ground ground, Spot spot) {
		return new Verdict(false);
	}

	public record Verdict(boolean cancelled) {
	}
}
