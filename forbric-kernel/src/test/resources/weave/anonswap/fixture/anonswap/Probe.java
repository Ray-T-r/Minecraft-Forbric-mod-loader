package fixture.anonswap;

import net.minecraft.world.item.ItemStack;

/** Calls both anonymous codecs, so the probe line shows which one the guest mixin landed on. */
public class Probe {
	public String run() {
		return ItemStack.STREAM_CODEC.encode("x") + "|" + ItemStack.OPTIONAL_STREAM_CODEC.encode("x");
	}
}
