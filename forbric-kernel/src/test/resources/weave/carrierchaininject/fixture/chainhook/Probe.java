package fixture.chainhook;

import org.quarry.carrier.HardKind;
import org.quarry.carrier.LoggedGround;
import org.quarry.yard.Ground;
import org.quarry.yard.Kind;
import org.quarry.yard.Pick;
import org.quarry.yard.Spot;
import org.quarry.yard.Stone;

/** Runs every scenario on a fresh pick and prints what each step did. */
public class Probe {
	public String probe() {
		StringBuilder out = new StringBuilder();
		record(out, "remote plain", () -> breakAt(new Ground(true), "a", new Kind("granite")));
		record(out, "remote keep", () -> breakAt(new Ground(true), "keep", new Kind("basalt")));
		record(out, "local plain", () -> breakAt(new Ground(false), "b", new Kind("slate")));
		record(out, "remote hard", () -> breakAt(new Ground(true), "c", new HardKind()));
		record(out, "logged local", () -> breakAt(new LoggedGround(), "d", new Kind("chalk")));
		record(out, "chip remote", () -> chip(new Ground(true), "f", new Kind("flint")));
		record(out, "chip hard", () -> chip(new Ground(true), "g", new HardKind()));
		record(out, "tap", () -> {
			Ground ground = new Ground(true);
			ground.put(new Spot("e"), new Stone(new Kind("flint")));
			Trace.add("got " + new Pick(ground).tap(new Spot("e")));
		});
		return out.toString();
	}

	private static void breakAt(Ground ground, String spot, Kind kind) {
		ground.put(new Spot(spot), new Stone(kind));
		Trace.add("got " + new Pick(ground).breakAt(new Spot(spot)));
	}

	private static void chip(Ground ground, String spot, Kind kind) {
		ground.put(new Spot(spot), new Stone(kind));
		new Pick(ground).chip(new Spot(spot));
	}

	private static void record(StringBuilder out, String label, Runnable step) {
		Trace.LINES.clear();
		step.run();
		out.append(out.isEmpty() ? "" : " | ").append(label).append(": ").append(String.join(", ", Trace.LINES));
	}
}
