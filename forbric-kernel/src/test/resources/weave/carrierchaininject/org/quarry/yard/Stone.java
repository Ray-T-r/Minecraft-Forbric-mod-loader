package org.quarry.yard;

public class Stone implements StoneExtension {
	private final Object owner;

	public Stone(Kind kind) {
		this.owner = kind;
	}

	public Kind kind() {
		return (Kind) this.owner;
	}

	@Override
	public String toString() {
		return "stone(" + kind() + ")";
	}
}
