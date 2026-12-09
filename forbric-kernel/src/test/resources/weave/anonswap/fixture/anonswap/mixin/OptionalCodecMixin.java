package fixture.anonswap.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Written the way a mod compiled against VANILLA writes it: there, {@code ItemStack$1} is the optional codec, so that is
 * the number it targets, and its second call of the captured codec is the one it changes.
 */
@Mixin(targets = "net.minecraft.world.item.ItemStack$1")
public abstract class OptionalCodecMixin {
	@ModifyArg(method = "encode", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/world/item/ItemStack$Codec;encode(Ljava/lang/String;)Ljava/lang/String;", ordinal = 1))
	private String anonswap$markSecondCall(String input) {
		return input + "+guest-arg";
	}

	@Inject(method = "encode", at = @At("RETURN"), cancellable = true)
	private void anonswap$markReturn(String input, CallbackInfoReturnable<String> result) {
		result.setReturnValue(result.getReturnValue() + "+guest-return");
	}
}
