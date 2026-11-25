package forbric.fluidcapture.mixin;

import com.google.common.collect.UnmodifiableIterator;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.injection.callback.LocalCapture;

/**
 * A Fabric probe in the shape of a nether mod's blue obsidian, only staged in isolated gate worlds: a reaction INSIDE
 * vanilla's LiquidBlock.shouldSpreadLiquid, at its first setBlockAndUpdate, with five of the method's locals captured
 * (CAPTURE_FAILSOFT). Over a gold block, lava that would become obsidian becomes crying obsidian instead. A HEAD hook
 * counts every entry into the method for a lava cell over gold. Both counts go to system properties
 * (forbric.fluidcapture.head, forbric.fluidcapture.capture) for the NeoForge driver to read.
 */
@Mixin(LiquidBlock.class)
public abstract class LiquidBlockCaptureMixin {
	@Inject(method = "shouldSpreadLiquid", at = @At("HEAD"))
	private void forbricfluidcapture$enter(Level level, BlockPos pos, BlockState state, CallbackInfoReturnable<Boolean> cir) {
		if (level.getBlockState(pos.below()).is(Blocks.GOLD_BLOCK)) {
			String key = "forbric.fluidcapture.head";
			System.setProperty(key, Integer.toString(Integer.getInteger(key, 0) + 1));
		}
	}

	@Inject(method = "shouldSpreadLiquid",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;setBlockAndUpdate(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z", ordinal = 0),
			cancellable = true, locals = LocalCapture.CAPTURE_FAILSOFT)
	private void forbricfluidcapture$reaction(Level level, BlockPos pos, BlockState state, CallbackInfoReturnable<Boolean> cir, boolean isOverSoulSoil,
			UnmodifiableIterator<Direction> directions, Direction direction, BlockPos neighbourPos, Block convertToBlock) {
		if (convertToBlock == Blocks.OBSIDIAN && level.getBlockState(pos.below()).is(Blocks.GOLD_BLOCK)) {
			String key = "forbric.fluidcapture.capture";
			System.setProperty(key, Integer.toString(Integer.getInteger(key, 0) + 1));
			level.setBlockAndUpdate(pos, Blocks.CRYING_OBSIDIAN.defaultBlockState());
			cir.setReturnValue(false);
		}
	}
}
