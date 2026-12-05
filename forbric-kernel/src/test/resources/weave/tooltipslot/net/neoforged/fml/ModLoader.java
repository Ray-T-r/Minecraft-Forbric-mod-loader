package net.neoforged.fml;

import net.neoforged.bus.api.Event;

/** Stand-in: NeoForge's post, which the kernel's splice replaces with its own per-mod delivery. */
public final class ModLoader {
	public static void postEvent(Event event) {
		throw new IllegalStateException("NeoForge's own post: the kernel delivers this event itself");
	}
}
