package net.neoforged.neoforge.event;

import net.neoforged.bus.api.Event;
import net.neoforged.neoforge.common.tooltip.TooltipAppender;
import net.neoforged.neoforge.common.tooltip.TooltipLocation;

/** Stand-in: NeoForge's tooltip registration event; no mod registers anything here. */
public class RegisterTooltipAppendersEvent extends Event {
	public void registerAppender(TooltipLocation location, TooltipAppender appender) {
		throw new IllegalStateException("no appender is registered in this fixture");
	}
}
