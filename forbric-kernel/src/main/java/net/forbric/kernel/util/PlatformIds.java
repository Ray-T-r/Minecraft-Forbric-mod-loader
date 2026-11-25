/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.util;

import java.util.Locale;
import java.util.Set;

/**
 * The mod ids the platform itself answers for: what the kernel registers or supplies, and what a carrier declares —
 * never an id only some installed mod provides.
 *
 * <ul>
 *   <li>{@code minecraft}, {@code java}, {@code fabricloader}: the builtin mods the kernel registers for the Fabric
 *       family ({@code KernelFabricEcosystem.build});</li>
 *   <li>{@code mixinextras}: the MixinExtras the kernel bundles and initialises for every family;</li>
 *   <li>{@code neoforge}: the ecosystem id the runtime carrier declares in its own mods.toml, and {@code fml}, its
 *       loader's;</li>
 *   <li>{@code forge}: declared by no carrier since Forbric stopped loading MinecraftForge, and kept on purpose (Stage 4
 *       decision D26) so that a requirement on it reads as met as it always has, instead of every mod naming it turning
 *       up as a new unmet dependency.</li>
 * </ul>
 *
 * <p>{@code fabric} is not one of them. It was fabric-api's own {@code provides} alias in older releases; neither Fabric
 * Loader nor the kernel provides it, and a current fabric-api does not either. Listing it here made a requirement on it
 * read as met by the platform whether or not a mod providing it was installed — a nested mod depending on it was never
 * left out, and an unmet one was never reported, where native Fabric Loader refuses the pack.
 */
public final class PlatformIds {
	private static final Set<String> IDS = Set.of("minecraft", "java", "fabricloader", "mixinextras", "forge", "neoforge", "fml");

	private PlatformIds() {
	}

	/** Whether {@code id} (any case) names the platform rather than a mod that may or may not be installed. */
	public static boolean provides(String id) {
		return id != null && IDS.contains(id.toLowerCase(Locale.ROOT));
	}

	/**
	 * The platform ids that are a RUNNING mod in this instance, for a question that asks whether a mod is present
	 * rather than whether a requirement is met: NeoForge's own {@code LoadingModList} holds {@code minecraft} and
	 * {@code neoforge} as mod files, and the kernel runs {@code fabricloader}, {@code java} and {@code mixinextras} for
	 * every family.
	 *
	 * <p>Not {@code forge}: it is in {@link #provides} only so that a requirement on it reads as met (D26). MinecraftForge
	 * is not loaded, so whatever is switched on by its presence targets MinecraftForge's classes. Not {@code fml}
	 * either: neither loader lists FML itself as a mod file.
	 */
	private static final Set<String> PRESENT_AS_MOD = Set.of("minecraft", "neoforge", "fabricloader", "java", "mixinextras");

	/**
	 * Whether {@code id} (any case) is one of the platform's own mods, present in every instance: what a native
	 * {@code LoadingModList.getModFileById} answers for {@code minecraft} and {@code neoforge}, and what the kernel
	 * supplies besides. Asked where "is this mod here" must not answer no for the platform itself, which no mod list the
	 * kernel publishes carries.
	 */
	public static boolean presentAsMod(String id) {
		return id != null && PRESENT_AS_MOD.contains(id.toLowerCase(Locale.ROOT));
	}
}
