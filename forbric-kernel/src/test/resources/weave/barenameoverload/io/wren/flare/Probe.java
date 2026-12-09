package io.wren.flare;

import net.minecraft.fixture.overload.Beacon;

public class Probe {
	public static void probe() {
		Beacon.LOG.clear();
		Beacon beacon = new Beacon();
		String result = beacon.signal("amber", "carrier", 3);
		System.out.println("[BareOverload] " + result + " " + Beacon.LOG);
	}
}
