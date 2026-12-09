package io.wren.gesso.mixin;

import org.quill.easel.Canvas;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

/**
 * A guest written against the native shape: a vetoing start and an end of {@code paint}, and a gate around {@code shade}
 * that lets it run except for a bare canvas.
 */
@Mixin(Canvas.class)
public class CanvasMixin {
	@Inject(method = "paint", at = @At("HEAD"), cancellable = true)
	private void gesso$before(String g, String d, CallbackInfo ci) {
		Canvas.LOG.add("before:" + g);
		if ("veto".equals(g)) ci.cancel();
	}

	@Inject(method = "paint", at = @At("TAIL"))
	private void gesso$after(String g, String d, CallbackInfo ci) {
		Canvas.LOG.add("after:" + g);
	}

	@WrapMethod(method = "shade")
	private void gesso$shade(String g, Operation<Void> original) {
		Canvas.LOG.add("shade:" + g);
		if (!"bare".equals(g)) original.call(g);
	}
}
