package fixture.invertedtail;

import com.mojang.blaze3d.platform.VideoMode;

/** Takes equals' guard twice (null, another class), then its comparison twice (equal, different), and reports. */
public class Probe {
	public String probe() {
		VideoMode mode = new VideoMode(1920, 1080, 8, 8, 8, 60);
		boolean none = mode.equals(null);
		boolean string = mode.equals("1920x1080");
		boolean same = mode.equals(new VideoMode(1920, 1080, 8, 8, 8, 60));
		boolean differs = mode.equals(new VideoMode(1280, 720, 8, 8, 8, 60));
		return "null=" + none + " string=" + string + " same=" + same + " differs=" + differs + " tail saw " + Seen.all();
	}
}
