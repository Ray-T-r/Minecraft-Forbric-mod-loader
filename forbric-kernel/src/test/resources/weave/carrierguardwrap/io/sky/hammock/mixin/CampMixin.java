package io.sky.hammock.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Cancellable;
import io.sky.hammock.Hooks;
import org.meadow.rest.Camp;
import org.meadow.rest.Key;
import org.meadow.rest.Spot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Camp.class)
abstract class CampMixin {
	@WrapOperation(method = "rest", at = @At(value = "INVOKE",
			target = "Lorg/meadow/rest/Spot;getProp(Lorg/meadow/rest/Key;)Ljava/lang/String;"))
	private String hammock$wrapFacing(Spot spot, Key key, Operation<String> original, int pos,
			@Cancellable CallbackInfoReturnable<String> cir) {
		String initial = spot.hasProp(key) ? original.call(spot, key) : null;
		String dir = Hooks.modify(pos, initial);
		if (dir == null) cir.setReturnValue("VETO");
		return dir;
	}
}
