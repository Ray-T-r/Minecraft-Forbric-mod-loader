package fixture.stubrebindwrap.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.client.renderer.block.dispatch.ModelState;
import net.minecraft.client.resources.model.ModelBaker;
import net.minecraft.client.resources.model.cuboid.ItemModelGenerator;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.QuadCollection;
import org.spongepowered.asm.mixin.Mixin;

/** A wrap that replaces vanilla's static method outright and never calls its original (Sodium's side-face baking). */
@Mixin(ItemModelGenerator.class)
public abstract class SideFacesWrapMixin {
	@WrapMethod(method = "bakeSideFaces")
	private static void stubrebindwrap$sides(QuadCollection.Builder builder, ModelBaker.Interner interner, ModelState state,
			BakedQuad.MaterialInfo material, Operation<Void> original) {
		builder.trace.append("replaced(").append(material.name()).append(");");
	}
}
