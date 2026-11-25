package net.minecraft.client.resources.model.cuboid;

import net.minecraft.client.renderer.block.dispatch.ModelState;
import net.minecraft.client.resources.model.ModelBaker;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.QuadCollection;
import net.neoforged.neoforge.client.model.ExtraFaceData;

/**
 * Hand-written stand-in with the SHAPE of the carrier-stubs.txt row bakeSideFaces(Builder, Interner, ModelState,
 * MaterialInfo)V -> (…, ExtraFaceData)V: a static stub, declared first, passing a static constant for the added
 * argument; the body records the material and the face data it was handed.
 */
public class ItemModelGenerator {
	public static void bakeSideFaces(QuadCollection.Builder builder, ModelBaker.Interner interner, ModelState state,
			BakedQuad.MaterialInfo material) {
		bakeSideFaces(builder, interner, state, material, ExtraFaceData.DEFAULT);
	}

	public static void bakeSideFaces(QuadCollection.Builder builder, ModelBaker.Interner interner, ModelState state,
			BakedQuad.MaterialInfo material, ExtraFaceData data) {
		builder.trace.append("sides(").append(material.name()).append(',').append(data.color()).append(");");
	}
}
