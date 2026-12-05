package fixture.invertedtail;

import java.util.ArrayList;
import java.util.List;

/** What the TAIL handler saw, in call order: the argument's kind and the answer. */
public final class Seen {
	private static final List<String> CALLS = new ArrayList<>();

	private Seen() {
	}

	public static void tail(Object other, boolean answer) {
		CALLS.add((other == null ? "null" : other.getClass().getSimpleName()) + "=" + answer);
	}

	public static String all() {
		return CALLS.toString();
	}
}
