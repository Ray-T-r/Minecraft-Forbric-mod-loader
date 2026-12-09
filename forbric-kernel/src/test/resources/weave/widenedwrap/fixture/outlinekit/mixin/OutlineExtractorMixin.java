package fixture.outlinekit.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import fixture.outlinekit.Probe;
import net.minecraft.client.renderer.OutlineExtractor;
import net.minecraft.client.renderer.state.OutlineState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Written against the native body: wraps the construction of the plain outline (vanilla's short form), changes one
 * argument it was handed, and puts a highlight read off the block state it captures on what was built.
 */
@Mixin(OutlineExtractor.class)
public abstract class OutlineExtractorMixin {
	@WrapOperation(method = "extractOutline", at = @At(value = "NEW",
			target = "(Lnet/minecraft/core/BlockPos;ZLnet/minecraft/world/phys/shapes/VoxelShape;)Lnet/minecraft/client/renderer/state/OutlineState;"))
	private OutlineState outlinekit$extractOutline(BlockPos pos, boolean translucent, VoxelShape shape,
			Operation<OutlineState> original, @Local(ordinal = 0) BlockState state) {
		Probe.wraps++;
		OutlineState built = original.call(pos.above(), translucent, shape);
		built.highlight = String.valueOf(state);
		return built;
	}
}
