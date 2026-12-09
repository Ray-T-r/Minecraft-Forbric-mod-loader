package org.quill.easel;

/**
 * As merged: the carrier stopped calling {@code paint} and registers its work as layers instead, one after another, between
 * a layer of its own before ({@code prime}) and one after ({@code varnish}). The sketch and the signature are methods of
 * their own; the shading is {@code shade}'s two pieces, each registered through a lambda that only forwards to it ({@code
 * shade} is left a dispatcher nothing runs); the caption calls the overload the carrier widened {@code caption} into, whose
 * old signature is left a stub. {@code paint} itself is the guest's native body, given back the way the vanilla twins give
 * one back: whole, and called by nothing.
 */
public class Canvas {
	public static final java.util.List<String> LOG = new java.util.ArrayList<>();
	private final java.util.List<java.util.function.BiConsumer<String, String>> layers = new java.util.ArrayList<>();

	public Canvas() {
		register();
	}

	private void register() {
		layers.add(this::prime);
		layers.add(this::sketch);
		layers.add((g, d) -> shadeLight(g));
		layers.add((g, d) -> shadeDark(g));
		layers.add(this::maybeCaption);
		layers.add(this::sign);
		layers.add(this::varnish);
	}

	public void frame(String g, String d) {
		for (java.util.function.BiConsumer<String, String> layer : layers) layer.accept(g, d);
	}

	private void paint(String g, String d) {
		Brush.sketch(g);
		shade(g);
		caption(g);
		Brush.sign(d);
	}

	// Package-private (non-private) so javac emits H_INVOKEVIRTUAL method references in register(), matching NeoForge's
	// Hud layer methods and exercising COREMOD's LambdaInvocationThunkInjector before Mixin sees Canvas.
	void prime(String g, String d) {
		LOG.add("prime:" + g);
	}

	void sketch(String g, String d) {
		Brush.sketch(g);
	}

	private void shade(String g) {
		shadeLight(g);
		shadeDark(g);
	}

	private void shadeLight(String g) {
		Brush.light(g);
	}

	private void shadeDark(String g) {
		Brush.dark(g);
	}

	private void caption(String g) {
		caption(g, 0);
	}

	private void caption(String g, int width) {
		Brush.letter(g, width);
	}

	void maybeCaption(String g, String d) {
		caption(g, d.length());
	}

	void sign(String g, String d) {
		Brush.sign(d);
	}

	void varnish(String g, String d) {
		LOG.add("varnish:" + g);
	}
}
