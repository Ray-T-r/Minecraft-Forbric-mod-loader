package net.minecraft.world.item;

import java.util.function.Consumer;

import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.component.TooltipDisplay;
import net.neoforged.neoforge.common.tooltip.ItemTooltipHandler;

/**
 * Hand-written stand-in with the shape of NeoForge's tooltip on the merged base, no game code: addDetailsToTooltip is the
 * dispatcher, which hands this stack and its own arguments to ItemTooltipHandler (whose appenders draw the component
 * lines), and vanilla 26.2's body is the private addDetailsToTooltipComponents, which makes vanilla's component calls in
 * vanilla's order (25 addToTooltip, the attribute lines, two unit components) and which nothing calls: the
 * carrier-renames.txt pair {@code addDetailsToTooltip -> addDetailsToTooltipComponents | PIECE | FABRIC | UNCALLED}.
 */
public final class ItemStack {
	public static final Component INTANGIBLE_TOOLTIP = new Component() { };
	public static final Component UNBREAKABLE_TOOLTIP = new Component() { };
	public final StringBuilder trace = new StringBuilder();

	public void addDetailsToTooltip(Item.TooltipContext context, TooltipDisplay display, Player player, TooltipFlag flag,
			Consumer<Component> out) {
		ItemTooltipHandler.addDetailsToTooltipMiddle(this, context, display, player, flag, out);
	}

	private void addDetailsToTooltipComponents(Item.TooltipContext context, TooltipDisplay display, Player player,
			TooltipFlag flag, Consumer<Component> out) {
		addToTooltip(DataComponents.TROPICAL_FISH_PATTERN, context, display, out, flag);
		addToTooltip(DataComponents.INSTRUMENT, context, display, out, flag);
		addToTooltip(DataComponents.MAP_ID, context, display, out, flag);
		addToTooltip(DataComponents.BEES, context, display, out, flag);
		addToTooltip(DataComponents.CONTAINER_LOOT, context, display, out, flag);
		addToTooltip(DataComponents.CONTAINER, context, display, out, flag);
		addToTooltip(DataComponents.BANNER_PATTERNS, context, display, out, flag);
		addToTooltip(DataComponents.POT_DECORATIONS, context, display, out, flag);
		addToTooltip(DataComponents.WRITTEN_BOOK_CONTENT, context, display, out, flag);
		addToTooltip(DataComponents.CHARGED_PROJECTILES, context, display, out, flag);
		addToTooltip(DataComponents.FIREWORKS, context, display, out, flag);
		addToTooltip(DataComponents.FIREWORK_EXPLOSION, context, display, out, flag);
		addToTooltip(DataComponents.POTION_CONTENTS, context, display, out, flag);
		addToTooltip(DataComponents.JUKEBOX_PLAYABLE, context, display, out, flag);
		addToTooltip(DataComponents.TRIM, context, display, out, flag);
		addToTooltip(DataComponents.STORED_ENCHANTMENTS, context, display, out, flag);
		addToTooltip(DataComponents.ENCHANTMENTS, context, display, out, flag);
		addToTooltip(DataComponents.DYED_COLOR, context, display, out, flag);
		addToTooltip(DataComponents.PROFILE, context, display, out, flag);
		addToTooltip(DataComponents.LORE, context, display, out, flag);
		addToTooltip(DataComponents.SULFUR_CUBE_CONTENT, context, display, out, flag);
		addAttributeTooltips(out, display, player);
		addUnitComponentToTooltip(DataComponents.INTANGIBLE_PROJECTILE, INTANGIBLE_TOOLTIP, display, out);
		addUnitComponentToTooltip(DataComponents.UNBREAKABLE, UNBREAKABLE_TOOLTIP, display, out);
		addToTooltip(DataComponents.OMINOUS_BOTTLE_AMPLIFIER, context, display, out, flag);
		addToTooltip(DataComponents.SUSPICIOUS_STEW_EFFECTS, context, display, out, flag);
		addToTooltip(DataComponents.BLOCK_STATE, context, display, out, flag);
		addToTooltip(DataComponents.ENTITY_DATA, context, display, out, flag);
	}

	public void addToTooltip(DataComponentType<?> type, Item.TooltipContext context, TooltipDisplay display, Consumer<Component> out,
			TooltipFlag flag) {
		trace.append(type.id).append(';');
	}

	private void addAttributeTooltips(Consumer<Component> out, TooltipDisplay display, Player player) {
		trace.append("attributes;");
	}

	private void addUnitComponentToTooltip(DataComponentType<?> type, Component line, TooltipDisplay display, Consumer<Component> out) {
		trace.append(type.id).append(';');
	}
}
