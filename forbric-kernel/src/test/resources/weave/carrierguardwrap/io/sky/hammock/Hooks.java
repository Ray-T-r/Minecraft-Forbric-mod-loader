package io.sky.hammock;

public final class Hooks {
	public static int calls;
	public static String lastInitial;
	public static String mode = "";

	public static String modify(int pos, String initial) {
		calls++;
		lastInitial = initial;
		if ("veto".equals(mode)) return null;
		if ("give".equals(mode)) return "EAST";
		return initial == null ? "WEST" : "FLIP_" + initial;
	}
}
