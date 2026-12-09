package io.wren.flare.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.fixture.overload.Beacon;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Beacon.class)
abstract class BeaconMixin {
	@WrapOperation(method = "signal", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/fixture/overload/Beacon;ping(Ljava/lang/String;)Ljava/lang/String;"))
	private String flare$wrapPing(Beacon instance, String color, Operation<String> original) {
		Beacon.LOG.add("wrap:" + color);
		return original.call(instance, color) + "+wrapped";
	}

	/** Sponge Mixin @ModifyArg: default quantifier binds only the first overload, losing ping(). */
	@ModifyArg(method = "signal", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/fixture/overload/Beacon;ping(Ljava/lang/String;)Ljava/lang/String;"), index = 0)
	private String flare$tintColor(String color) {
		Beacon.LOG.add("modifyArg:" + color);
		return color + "!";
	}

	/** No target arguments captured: binds the carrier overload by descriptor, yet its @At anchor only lives in vanilla's. */
	@Inject(method = "signal", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/fixture/overload/Beacon;ping(Ljava/lang/String;)Ljava/lang/String;"))
	private void flare$beforePing(CallbackInfoReturnable<String> cir) {
		Beacon.LOG.add("inject");
	}
}
