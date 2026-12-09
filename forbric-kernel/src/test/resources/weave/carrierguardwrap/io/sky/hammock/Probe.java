package io.sky.hammock;

import org.meadow.rest.Camp;
import org.meadow.rest.Spot;

public class Probe {
	public static void probe() {
		Camp camp = new Camp();
		StringBuilder out = new StringBuilder();

		Hooks.calls = 0; Hooks.lastInitial = "UNSET"; Hooks.mode = "flip";
		camp.place(new Spot(new Object(), "NORTH"), false);
		out.append("bed=").append(camp.rest(1)).append("/").append(Hooks.calls).append("/").append(Hooks.lastInitial);

		Hooks.calls = 0; Hooks.lastInitial = "UNSET"; Hooks.mode = "veto";
		camp.place(new Spot(new Object(), null), false);
		out.append(" | veto=").append(camp.rest(2)).append("/").append(Hooks.calls).append("/").append(Hooks.lastInitial);

		Hooks.calls = 0; Hooks.lastInitial = "UNSET"; Hooks.mode = "give";
		camp.place(new Spot(new Object(), null), true);
		out.append(" | day=").append(camp.rest(3)).append("/").append(Hooks.calls).append("/").append(Hooks.lastInitial);

		System.out.println("[GuardedWrap] " + out);
	}
}
