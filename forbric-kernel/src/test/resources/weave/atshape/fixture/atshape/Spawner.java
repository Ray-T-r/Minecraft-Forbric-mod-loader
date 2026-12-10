package fixture.atshape;

/**
 * MixinAtShape's target: answers "limit=8" unless the guest @Redirect on its limit() call was woven and runs; pair()
 * and sliced() are the two- and slice-shaped counterparts.
 */
public class Spawner {
	public String spawn() {
		return "limit=" + limit();
	}

	public int limit() {
		return 8;
	}

	/** Two different calls, redirected by ONE handler through a two-element {@code at}: "pair=1,2" unwoven. */
	public String pair() {
		return "pair=" + left() + "," + right();
	}

	public int left() {
		return 1;
	}

	public int right() {
		return 2;
	}

	/** limit() before and after marker(): a redirect sliced from marker() changes only the second: "s=8,8" unwoven. */
	public String sliced() {
		String before = "s=" + limit();
		marker();
		return before + "," + limit();
	}

	public void marker() {
	}
}
