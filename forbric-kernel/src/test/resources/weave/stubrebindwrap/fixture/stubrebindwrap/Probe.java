package fixture.stubrebindwrap;

import net.minecraft.client.resources.model.cuboid.ItemModelGenerator;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.QuadCollection;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.client.model.ExtraFaceData;

/**
 * Calls each body the way the merged game does — with the stub's constant, with an equal value, and with a value of the
 * carrier's own — and each stub the way only old callers do; returns every trace.
 */
public class Probe {
	public String run() {
		LivingEntity body = new LivingEntity();
		body.randomTeleport(1, 2, 3, true, ItemStack.EMPTY);
		LivingEntity item = new LivingEntity();
		item.randomTeleport(7, 8, 9, true, new ItemStack());
		LivingEntity stub = new LivingEntity();
		stub.randomTeleport(4, 5, 6, false);
		return "teleport body[" + body.trace + "] item[" + item.trace + "] stub[" + stub.trace + "] sides default["
				+ sides("a", ExtraFaceData.DEFAULT) + "] equal[" + sides("b", new ExtraFaceData(-1)) + "] other["
				+ sides("c", new ExtraFaceData(7)) + "] stub[" + sides("d", null) + "]";
	}

	private static String sides(String material, ExtraFaceData data) {
		QuadCollection.Builder builder = new QuadCollection.Builder();
		if (data == null) ItemModelGenerator.bakeSideFaces(builder, null, null, new BakedQuad.MaterialInfo(material));
		else ItemModelGenerator.bakeSideFaces(builder, null, null, new BakedQuad.MaterialInfo(material), data);
		return builder.trace.toString();
	}
}
