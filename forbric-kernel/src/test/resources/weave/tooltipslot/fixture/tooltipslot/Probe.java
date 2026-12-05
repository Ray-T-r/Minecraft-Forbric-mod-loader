package fixture.tooltipslot;

import net.forbric.kernel.runtime.KernelNeoTooltips;
import net.minecraft.world.item.ItemStack;

/** Builds NeoForge's appenders as the kernel does, then a tooltip the way the merged game does, through the dispatcher. */
public class Probe {
	public String run() {
		KernelNeoTooltips.init();
		ItemStack stack = new ItemStack();
		stack.addDetailsToTooltip(null, null, null, null, line -> { });
		return "stack[" + stack.trace + "]";
	}
}
