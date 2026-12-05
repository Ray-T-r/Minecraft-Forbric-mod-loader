package io.chisel.split.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import fixture.chainhook.Trace;
import org.quarry.yard.Ground;
import org.quarry.yard.Kind;
import org.quarry.yard.Pick;
import org.quarry.yard.Spot;
import org.quarry.yard.Stone;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.injection.callback.LocalCapture;

/** A guest written against the pick's own vanilla placement. */
@Mixin(Pick.class)
public abstract class PickMixin {
	/** Splits a break: sees the ground, the old stone and its kind right before the placement, and keeps a spot whole. */
	@Inject(method = "breakAt", at = @At(value = "INVOKE", target = "Lorg/quarry/yard/Ground;place(Lorg/quarry/yard/Spot;Lorg/quarry/yard/Stone;I)Z"),
			cancellable = true, locals = LocalCapture.CAPTURE_FAILHARD)
	private void chisel$split(Spot spot, CallbackInfoReturnable<Boolean> cir, Ground ground, Stone old, Kind kind) {
		Trace.add("split " + kind + " of " + old + " on " + (ground.isRemote() ? "remote" : "local") + " at " + spot);
		if (spot.name().startsWith("keep")) cir.setReturnValue(true);
	}

	/** Notes a chip's kind and ground right before the placement, read with MixinExtras; the placement's answer is dropped. */
	@Inject(method = "chip", at = @At(value = "INVOKE", target = "Lorg/quarry/yard/Ground;place(Lorg/quarry/yard/Spot;Lorg/quarry/yard/Stone;I)Z"))
	private void chisel$chip(Spot spot, CallbackInfo ci, @Local Kind kind, @Local Ground ground) {
		Trace.add("chip " + kind + " on " + (ground.isRemote() ? "remote" : "local") + " at " + spot);
	}

	/** Redirects a tap's placement: its chain reaches the placement on two branches, which a redirect cannot follow. */
	@Redirect(method = "tap", at = @At(value = "INVOKE", target = "Lorg/quarry/yard/Ground;place(Lorg/quarry/yard/Spot;Lorg/quarry/yard/Stone;I)Z"))
	private boolean chisel$tap(Ground ground, Spot spot, Stone stone, int flags) {
		Trace.add("tap redirect " + spot);
		return ground.place(spot, stone, flags);
	}
}
