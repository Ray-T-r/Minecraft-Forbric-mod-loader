package net.neoforged.fml;

import net.neoforged.bus.api.Event;

/** Stand-in: no NeoForge mod is loaded here, so the kernel's delivery has no container to hand the event to. */
public abstract class ModContainer {
	public abstract void acceptEvent(Event event);
}
