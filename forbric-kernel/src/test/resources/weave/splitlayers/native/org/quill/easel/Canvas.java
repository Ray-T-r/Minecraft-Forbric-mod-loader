package org.quill.easel;

/** As the guest's own loader has it: {@code frame} paints between its own priming and varnishing, in one method. */
public class Canvas {
	public static final java.util.List<String> LOG = new java.util.ArrayList<>();

	public Canvas() {
	}

	public void frame(String g, String d) {
		prime(g, d);
		paint(g, d);
		varnish(g, d);
	}

	private void paint(String g, String d) {
		Brush.sketch(g);
		shade(g);
		caption(g);
		Brush.sign(d);
	}

	private void prime(String g, String d) {
		LOG.add("prime:" + g);
	}

	private void shade(String g) {
		Brush.light(g);
		Brush.dark(g);
	}

	private void caption(String g) {
		Brush.letter(g, 0);
	}

	private void varnish(String g, String d) {
		LOG.add("varnish:" + g);
	}
}
