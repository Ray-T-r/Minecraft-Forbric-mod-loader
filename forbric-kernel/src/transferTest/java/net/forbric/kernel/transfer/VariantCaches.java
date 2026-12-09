package net.forbric.kernel.transfer;

import java.util.IdentityHashMap;
import java.util.Map;

import net.fabricmc.fabric.impl.transfer.fluid.FluidVariantImpl;
import net.fabricmc.fabric.impl.transfer.item.ItemVariantImpl;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.material.Fluid;

/** What Fabric API's Item and Fluid mixins cache, for GameStandIns: one blank-component variant per object. */
public final class VariantCaches {
	private VariantCaches() { }
	private static final Map<Object, Object> VARIANTS = new IdentityHashMap<>();
	public static synchronized Object item(Object item) {
		return VARIANTS.computeIfAbsent(item, key -> new ItemVariantImpl((Item) key, DataComponentPatch.EMPTY));
	}
	public static synchronized Object fluid(Object fluid) {
		return VARIANTS.computeIfAbsent(fluid, key -> new FluidVariantImpl((Fluid) key, DataComponentPatch.EMPTY));
	}
}
