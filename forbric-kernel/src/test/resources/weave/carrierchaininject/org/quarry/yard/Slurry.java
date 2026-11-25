package org.quarry.yard;

/** What is left where a stone was: the stone it leaves behind is made fresh each time it is asked. */
public class Slurry {
	private final String kind;

	public Slurry(String kind) {
		this.kind = kind;
	}

	public Stone legacy() {
		return new Stone(new Kind(kind));
	}
}
