package org.quarry.yard;

/** As merged: the carrier fires its event first, then routes the placement through the stone's own method. */
public class Pick {
	public final Ground ground;
	public final Miner miner = new Miner("delver");

	public Pick(Ground ground) {
		this.ground = ground;
	}

	public boolean breakAt(Spot spot) {
		Hooks.Verdict verdict = Hooks.fireBreak(this.ground, spot);
		if (verdict.cancelled()) return false;
		Ground ground = this.ground;
		Stone old = ground.stoneAt(spot);
		Kind kind = old.kind();
		Slurry slurry = ground.slurryAt(spot);
		boolean changed = old.onBroken(ground, spot, this.miner, false, slurry);
		if (changed) kind.crumble(ground, spot, old);
		return changed;
	}

	public void chip(Spot spot) {
		Hooks.Verdict verdict = Hooks.fireBreak(this.ground, spot);
		if (verdict.cancelled()) return;
		Ground ground = this.ground;
		Stone old = ground.stoneAt(spot);
		Kind kind = old.kind();
		Slurry slurry = ground.slurryAt(spot);
		old.onBroken(ground, spot, this.miner, false, slurry);
		kind.crumble(ground, spot, old);
	}

	public boolean tap(Spot spot) {
		Ground ground = this.ground;
		Stone old = ground.stoneAt(spot);
		Slurry slurry = ground.slurryAt(spot);
		return old.onBroken(ground, spot, this.miner, false, slurry);
	}
}
