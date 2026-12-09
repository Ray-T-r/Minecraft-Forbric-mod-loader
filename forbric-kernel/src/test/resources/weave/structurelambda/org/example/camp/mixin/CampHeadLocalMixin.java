package org.example.camp.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.world.entity.EntityFinisher;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * A non-leading @Inject inside vanilla's lambda taking only CallbackInfo and a MixinExtras @Local reading a
 * getter-derived argument: its shim must place the live lambda's arguments before CallbackInfo, never after.
 */
@Mixin(StructureTemplate.class)
public class CampHeadLocalMixin {
	@Inject(method = "lambda$placeEntities$0", at = @At("HEAD"))
	private static void camp$head(CallbackInfo ci, @Local(argsOnly = true) Rotation rotation) {
		EntityFinisher.HEAD_SEEN.add(rotation);
	}
}
