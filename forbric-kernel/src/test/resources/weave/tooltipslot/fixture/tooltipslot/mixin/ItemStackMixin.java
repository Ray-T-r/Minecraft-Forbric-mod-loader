package fixture.tooltipslot.mixin;

import java.util.function.Consumer;

import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.TooltipDisplay;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * malilib's MixinItemStack, cut down, with trinkets' hook beside it: a HEAD hook, which binds in the dispatcher; malilib's
 * last hook after vanilla's 24th addToTooltip (BLOCK_STATE's); and a hook before the attribute lines, written as
 * trinkets' fabric ItemStackMixin is. Both of the last two are written into vanilla's tooltip body, whose only copy here is
 * the renamed body nothing calls. The mixin is required, as malilib's is.
 */
@Mixin(ItemStack.class)
public abstract class ItemStackMixin {
	@Shadow @Final public StringBuilder trace;

	@Inject(method = "addDetailsToTooltip", at = @At("HEAD"))
	private void tooltipslot$first(Item.TooltipContext context, TooltipDisplay display, Player player, TooltipFlag flag,
			Consumer<Component> out, CallbackInfo ci) {
		trace.append("first;");
	}

	@Inject(method = "addDetailsToTooltip", at = @At(value = "INVOKE", ordinal = 23, shift = At.Shift.AFTER,
			target = "Lnet/minecraft/world/item/ItemStack;addToTooltip(Lnet/minecraft/core/component/DataComponentType;Lnet/minecraft/world/item/Item$TooltipContext;Lnet/minecraft/world/item/component/TooltipDisplay;Ljava/util/function/Consumer;Lnet/minecraft/world/item/TooltipFlag;)V"))
	private void tooltipslot$last(Item.TooltipContext context, TooltipDisplay display, Player player, TooltipFlag flag,
			Consumer<Component> out, CallbackInfo ci) {
		trace.append("last(").append(ci.getId()).append(");");
	}

	@Inject(method = "addDetailsToTooltip", at = @At(value = "INVOKE", shift = At.Shift.BEFORE,
			target = "Lnet/minecraft/world/item/ItemStack;addAttributeTooltips(Ljava/util/function/Consumer;Lnet/minecraft/world/item/component/TooltipDisplay;Lnet/minecraft/world/entity/player/Player;)V"))
	private void tooltipslot$attributes(Item.TooltipContext context, TooltipDisplay display, Player player, TooltipFlag flag,
			Consumer<Component> out, CallbackInfo ci) {
		trace.append("attributes-hook;");
	}
}
