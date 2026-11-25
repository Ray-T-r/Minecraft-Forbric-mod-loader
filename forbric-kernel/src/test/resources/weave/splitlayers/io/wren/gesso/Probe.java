package io.wren.gesso;

import org.quill.easel.Canvas;

public class Probe {
	public static void probe() {
		Canvas c = new Canvas();
		for (String g : new String[] { "a", "veto", "bare", "b" }) c.frame(g, g + "!");
		System.out.println("[SplitLayers] log=" + Canvas.LOG);
	}
}
