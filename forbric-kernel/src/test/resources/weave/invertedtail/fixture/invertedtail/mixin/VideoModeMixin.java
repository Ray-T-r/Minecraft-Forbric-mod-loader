package fixture.invertedtail.mixin;

import com.mojang.blaze3d.platform.VideoMode;
import fixture.invertedtail.Seen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(VideoMode.class)
public abstract class VideoModeMixin {
	/** At the end of equals: on vanilla, after the fields were compared — never where the null / other-class guard returned. */
	@Inject(method = "equals", at = @At("TAIL"))
	private void invertedtail$afterTheComparison(Object other, CallbackInfoReturnable<Boolean> answer) {
		Seen.tail(other, answer.getReturnValue());
	}
}
