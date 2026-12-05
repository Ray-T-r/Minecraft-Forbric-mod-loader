package net.neoforged.neoforge.common.tooltip;

import java.util.function.Consumer;

import net.minecraft.core.component.DataComponentType;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.TooltipDisplay;

/** Stand-in with NeoForge 26.2.0.93's shape: one appender per component, drawing that component's lines. */
public interface TooltipAppender {
	void append(ItemStack stack, Item.TooltipContext context, TooltipDisplay display, Player player, TooltipFlag flag,
			Consumer<Component> out);

	static TooltipAppender createComponentAppender(DataComponentType<?> type) {
		return (stack, context, display, player, flag, out) -> stack.addToTooltip(type, context, display, out, flag);
	}
}
