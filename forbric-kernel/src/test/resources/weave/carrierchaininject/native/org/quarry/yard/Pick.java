package org.quarry.yard;

/** As the guest's loader has it: the placement made here. */
public class Pick {
	public final Ground ground;
	public final Miner miner = new Miner("delver");

	public Pick(Ground ground) {
		this.ground = ground;
	}

	public boolean breakAt(Spot spot) {
		Ground ground = this.ground;
		Stone old = ground.stoneAt(spot);
		Kind kind = old.kind();
		Slurry slurry = ground.slurryAt(spot);
		boolean changed = ground.place(spot, slurry.legacy(), 11);
		if (changed) kind.crumble(ground, spot, old);
		return changed;
	}

	public void chip(Spot spot) {
		Ground ground = this.ground;
		Stone old = ground.stoneAt(spot);
		Kind kind = old.kind();
		Slurry slurry = ground.slurryAt(spot);
		ground.place(spot, slurry.legacy(), 11);
		kind.crumble(ground, spot, old);
	}

	public boolean tap(Spot spot) {
		Ground ground = this.ground;
		Stone old = ground.stoneAt(spot);
		Slurry slurry = ground.slurryAt(spot);
		return ground.place(spot, slurry.legacy(), 11);
	}
}
