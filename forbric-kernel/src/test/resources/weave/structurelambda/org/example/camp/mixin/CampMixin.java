package org.example.camp.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * A camp mod's hook on each structure entity's finalization, written against vanilla: a wrap inside the lambda vanilla's
 * placeEntities creates per entity, selected by its bare name, taking the lambda's own arguments after the operation —
 * the rotation, the mirror and the finalize flag vanilla captured, the level, the entity.
 */
@Mixin(StructureTemplate.class)
public class CampMixin {
	@WrapOperation(method = "lambda$placeEntities$0", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/world/entity/EntityFinisher;finish(Ljava/lang/String;Lnet/minecraft/world/level/ServerLevelAccessor;)Ljava/lang/String;"))
	private static String camp$finish(String entity, ServerLevelAccessor level, Operation<String> original, Rotation rotation, Mirror mirror,
			boolean finalizeEntities, ServerLevelAccessor placing, String info) {
		return original.call(entity, level) + "[seen " + rotation + "," + mirror + "," + finalizeEntities + "," + info + "]";
	}
}
