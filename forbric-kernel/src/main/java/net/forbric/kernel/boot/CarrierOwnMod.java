/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.metadata.forge.ForgeMetadataMapper;
import net.forbric.kernel.metadata.forge.ForgeModsToml;
import net.forbric.kernel.fabric.KernelFabricLoader;
import net.forbric.kernel.metadata.forge.ModsTomlParser;
import net.forbric.kernel.util.Caught;

/**
 * What a loader's own runtime jar declares about the loader itself: the {@code [[mods]]} entry its own manifest has for
 * its own id, read the way every mod's entry is read.
 *
 * <p>The kernel builds NeoForge's own container ({@code "neoforge"}, the one {@code NeoForgeMod} is constructed with)
 * itself, and described it from discovery, which never lists a runtime jar as a mod -- so the container answered its id as
 * its display name and {@code "0.0"} as its version. Genuine NeoForge reads both out of the {@code neoforge.mods.toml}
 * inside its own jar ({@code displayName="NeoForge"}, its release version, its description and authors), and a mod reading
 * {@code ModList.getModContainerById("neoforge").getModInfo()} -- a version check, a mod list, the kernel's own Mods
 * screen -- reads those. This hands that entry to the container, so it answers what the carrier's manifest says.
 *
 * <p>The {@code "minecraft"} container is the same case with no manifest to read: NeoForge builds its description in
 * code ({@link #minecraft}).
 */
public final class CarrierOwnMod {
	public static final String NEOFORGE_ID = "neoforge";
	public static final String MINECRAFT_ID = "minecraft";
	static final String NEOFORGE_MANIFEST = "META-INF/neoforge.mods.toml";

	private CarrierOwnMod() {
	}

	/**
	 * NeoForge's own entry, from the first of {@code runtimeJars} whose {@code neoforge.mods.toml} declares
	 * {@code neoforge}. When none does, or none can be read, an entry carrying the family's own name and the version
	 * {@code EcosystemVersions} recorded (none, then: it reads the same file), so the container still says what it is.
	 */
	public static DiscoveredMod neoForge(List<Path> runtimeJars) {
		DiscoveredMod declared = declared(runtimeJars, NEOFORGE_ID, Ecosystem.NEOFORGE, NEOFORGE_MANIFEST);
		if (declared != null) return declared;
		return new DiscoveredMod(Ecosystem.NEOFORGE, NEOFORGE_ID,
				net.forbric.kernel.metadata.forge.EcosystemVersions.provided(NEOFORGE_ID), Ecosystem.NEOFORGE.displayName(),
				List.of(), List.of(), null, null);
	}

	/**
	 * Minecraft's own entry, as NeoForge's {@code MinecraftModInfo.buildMinecraftModInfo} writes it ({@code javap},
	 * staged carrier): {@code displayName} and {@code description} "Minecraft", the game's version, and a file whose
	 * {@code license} is "Mojang Studios, All Rights Reserved". The kernel described the container from discovery,
	 * which lists the game as a Fabric built-in only, so it answered its id as its name and {@code "0.0"} as the
	 * version of the game a mod was asking about.
	 *
	 * @param version the running game's version, or null when unknown ({@code "0.0"} is answered then, as before)
	 */
	public static DiscoveredMod minecraft(String version) {
		Map<String, Object> entry = new LinkedHashMap<>();
		entry.put("modId", MINECRAFT_ID);
		if (version != null) entry.put("version", version);
		entry.put("displayName", "Minecraft");
		entry.put("description", "Minecraft");
		Map<String, Object> file = new LinkedHashMap<>();
		file.put("modLoader", MINECRAFT_ID);
		file.put("loaderVersion", "1");
		file.put("license", "Mojang Studios, All Rights Reserved");
		return new DiscoveredMod(Ecosystem.NEOFORGE, MINECRAFT_ID, version, "Minecraft", List.of(), List.of(), null, null)
				.withConfigElements(entry).withFileConfigElements(file);
	}

	/**
	 * {@link #minecraft(String)} at the version the first of {@code gameJars} whose {@code neoforge.mods.toml} declares
	 * {@code minecraft} gives it: NeoForge's patched game jar does ({@code modLoader="minecraft"}, the game's version).
	 * Read from the jar, the version is known before the kernel's Fabric loader has registered its built-in
	 * {@code minecraft}, which is when NeoForge's own containers are put in ModList. Null when no jar declares it.
	 */
	public static DiscoveredMod minecraft(List<Path> gameJars) {
		DiscoveredMod declared = declared(gameJars, MINECRAFT_ID, Ecosystem.NEOFORGE, NEOFORGE_MANIFEST);
		return declared == null ? null : minecraft(declared.getVersion());
	}

	/** The running game's version, as the kernel's Fabric loader registered its built-in {@code minecraft}; or null. */
	public static String gameVersion() {
		KernelFabricLoader fabric = KernelFabricLoader.getInstanceOrNull();
		if (fabric == null) return null;
		return fabric.getModContainer(MINECRAFT_ID)
				.map(container -> container.getMetadata().getVersion().getFriendlyString()).orElse(null);
	}

	/** The entry {@code manifest} in one of {@code runtimeJars} declares for {@code modId}, or null when none does. */
	static DiscoveredMod declared(List<Path> runtimeJars, String modId, Ecosystem family, String manifest) {
		if (runtimeJars == null) return null;
		for (Path jar : runtimeJars) {
			if (jar == null || !Files.isRegularFile(jar)) continue;
			try (JarFile file = new JarFile(jar.toFile())) {
				ZipEntry entry = file.getEntry(manifest);
				if (entry == null) continue;
				ForgeModsToml toml;
				try (InputStream in = file.getInputStream(entry)) {
					toml = ModsTomlParser.parse(in);
				}
				Manifest jarManifest = file.getManifest();
				String jarVersion = jarManifest == null ? null
						: jarManifest.getMainAttributes().getValue("Implementation-Version");
				for (DiscoveredMod mod : ForgeMetadataMapper.toDiscoveredMods(toml, jarVersion, jar.toString(),
						toml.getAccessTransformers(), List.of(), config -> true, family)) {
					if (modId.equals(mod.getId())) return mod;
				}
			} catch (IOException | RuntimeException unreadable) {
				Caught.warn(unreadable, "[Forbric/Lifecycle] could not read %s from %s; %s's own container is described "
						+ "without it", manifest, jar.getFileName(), modId);
			}
		}
		return null;
	}
}
