package com.mojang.blaze3d.platform;

/**
 * A stand-in written for the weave test, named after the game class whose row in {@code vanilla-early-returns.txt} it has
 * to match. Only the SHAPE of {@code equals} matters, and it is the one NeoForge's recompiled base has: turned inside out,
 * so the {@code false} of the null / other-class guard is the method's LAST return and the field comparison returns
 * inline. On vanilla the comparison is the last return, and a Fabric mod's TAIL there runs after it.
 */
public final class VideoMode {
	private final int width;
	private final int height;
	private final int redBits;
	private final int greenBits;
	private final int blueBits;
	private final int refreshRate;

	public VideoMode(int width, int height, int redBits, int greenBits, int blueBits, int refreshRate) {
		this.width = width;
		this.height = height;
		this.redBits = redBits;
		this.greenBits = greenBits;
		this.blueBits = blueBits;
		this.refreshRate = refreshRate;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		} else if (o != null && this.getClass() == o.getClass()) {
			VideoMode that = (VideoMode) o;
			return this.width == that.width && this.height == that.height && this.redBits == that.redBits
					&& this.greenBits == that.greenBits && this.blueBits == that.blueBits && this.refreshRate == that.refreshRate;
		} else {
			return false;
		}
	}

	@Override
	public int hashCode() {
		return width * 31 + height;
	}
}
