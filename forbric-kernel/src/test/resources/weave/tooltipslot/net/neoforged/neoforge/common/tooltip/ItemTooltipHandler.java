package net.neoforged.neoforge.common.tooltip;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.SequencedMap;
import java.util.function.Consumer;

import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.TooltipDisplay;
import net.neoforged.fml.ModLoader;
import net.neoforged.neoforge.event.RegisterTooltipAppendersEvent;

/**
 * Stand-in with the two shapes the kernel's splice keys on, as NeoForge 26.2.0.93 has them: {@code init} posting the
 * registration event it just built to {@code ModLoader.postEvent}, and {@code addDataComponentAppenders} adding each vanilla
 * appender, cast from its map, to {@code MIDDLE_APPENDERS}. Its vanilla order is four of NeoForge's, around the two places
 * the fixture's hooks were written: {@code SULFUR_CUBE_CONTENT}, NeoForge's own attribute appender, {@code BLOCK_STATE},
 * {@code ENTITY_DATA}. {@code -Dtooltipslot.unlisted=<field>} leaves one out, as a NeoForge that lists no appender of it.
 */
public final class ItemTooltipHandler {
	private static final List<DataComponentType<?>> VANILLA_APPENDER_ORDER = new ArrayList<>();
	private static final List<TooltipAppender> MIDDLE_APPENDERS = new ArrayList<>();

	public static void addDetailsToTooltipMiddle(ItemStack stack, Item.TooltipContext context, TooltipDisplay display, Player player,
			TooltipFlag flag, Consumer<Component> out) {
		for (TooltipAppender appender : MIDDLE_APPENDERS) appender.append(stack, context, display, player, flag, out);
	}

	public static void init() {
		SequencedMap<DataComponentType<?>, TooltipAppender> appenders = new LinkedHashMap<>();
		String unlisted = System.getProperty("tooltipslot.unlisted", "");
		for (DataComponentType<?> type : List.of(DataComponents.SULFUR_CUBE_CONTENT, DataComponents.ATTRIBUTE_MODIFIERS,
				DataComponents.BLOCK_STATE, DataComponents.ENTITY_DATA)) {
			if (type.id.equals(unlisted)) continue;
			appenders.put(type, type == DataComponents.ATTRIBUTE_MODIFIERS
					? (stack, context, display, player, flag, out) -> stack.trace.append("ATTRIBUTE_MODIFIERS;")
					: TooltipAppender.createComponentAppender(type));
		}
		VANILLA_APPENDER_ORDER.addAll(appenders.sequencedKeySet());
		ModLoader.postEvent(new RegisterTooltipAppendersEvent());
		addDataComponentAppenders(appenders);
	}

	private static void addDataComponentAppenders(SequencedMap<DataComponentType<?>, TooltipAppender> appenders) {
		for (DataComponentType<?> type : appenders.sequencedKeySet()) {
			MIDDLE_APPENDERS.add((TooltipAppender) appenders.get(type));
		}
	}

	public static List<DataComponentType<?>> getVanillaAppenderOrder() {
		return VANILLA_APPENDER_ORDER;
	}
}
