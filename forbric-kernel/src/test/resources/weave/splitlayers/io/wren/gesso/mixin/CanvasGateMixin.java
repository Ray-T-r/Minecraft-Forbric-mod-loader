package io.wren.gesso.mixin;

import org.quill.easel.Canvas;
import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

/** A guest's gate around the whole of {@code paint}: it lets it run except for a bare canvas. */
@Mixin(Canvas.class)
public class CanvasGateMixin {
	@WrapMethod(method = "paint")
	private void gesso$gate(String g, String d, Operation<Void> original) {
		Canvas.LOG.add("gate:" + g);
		if (!"bare".equals(g)) original.call(g, d);
	}
}
