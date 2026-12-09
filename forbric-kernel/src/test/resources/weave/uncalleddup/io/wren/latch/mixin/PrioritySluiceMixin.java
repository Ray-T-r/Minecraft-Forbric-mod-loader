package io.wren.latch.mixin;

import net.minecraft.fixture.weir.Face;
import net.minecraft.fixture.weir.Stone;
import net.minecraft.fixture.weir.Weir;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Lower priority (900) than WeirMixin (default 1000): natively runs BEFORE WeirMixin. */
@Mixin(value = Weir.class, priority = 900)
abstract class PrioritySluiceMixin {
	@Inject(method = "opens(Lnet/minecraft/fixture/weir/Stone;Lnet/minecraft/fixture/weir/Face;)Z", at = @At("HEAD"))
	private static void latch$opens(Stone stone, Face face, CallbackInfoReturnable<Boolean> info) {
		Weir.LOG.add("latchP " + stone + "/" + face);
	}
}
