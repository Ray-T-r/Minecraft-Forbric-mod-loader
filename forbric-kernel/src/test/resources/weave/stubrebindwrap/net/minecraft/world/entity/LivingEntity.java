package net.minecraft.world.entity;

import net.minecraft.world.item.ItemStack;

/**
 * Hand-written stand-in with the SHAPE of the carrier-stubs.txt row randomTeleport(DDDZ)Z -> (DDDZLItemStack;)Z: vanilla's
 * signature, declared first, only forwards to the widened overload, which carries the body. The body records the x it
 * was handed and whether its stack is the stub's constant, so a wrap's original is seen reaching it with both.
 */
public class LivingEntity {
	public final StringBuilder trace = new StringBuilder();

	public boolean randomTeleport(double x, double y, double z, boolean broadcast) {
		return randomTeleport(x, y, z, broadcast, ItemStack.EMPTY);
	}

	public boolean randomTeleport(double x, double y, double z, boolean broadcast, ItemStack item) {
		trace.append("body(").append(x).append(',').append(item == ItemStack.EMPTY ? "empty" : "item").append(");");
		return land(x, y, z);
	}

	public boolean land(double x, double y, double z) {
		trace.append("land;");
		return y > 0;
	}
}
