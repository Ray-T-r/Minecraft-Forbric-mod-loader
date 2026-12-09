package fixture.anonswap.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Written the way a NeoForge mod writes it: compiled against NeoForge's game, where {@code ItemStack$1} IS the wrapper.
 * The number is right as it stands, and moving it to vanilla's {@code $1} would put it on the optional codec.
 */
@Mixin(targets = "net.minecraft.world.item.ItemStack$1")
public abstract class WrapperCodecMixin {
	@Inject(method = "encode", at = @At("RETURN"), cancellable = true)
	private void anonswap$markWrapper(String input, CallbackInfoReturnable<String> result) {
		result.setReturnValue(result.getReturnValue() + "+neo-return");
	}
}
