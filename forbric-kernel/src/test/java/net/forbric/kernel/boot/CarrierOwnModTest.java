/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.LoggingStandIns;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import net.forbric.kernel.metadata.forge.ForgeModEntry;
import net.forbric.kernel.metadata.forge.ModsTomlParser;

/**
 * NeoForge's own container ({@code "neoforge"}) is described by the entry NeoForge's own manifest declares for itself,
 * as genuine NeoForge's is: the name a mod reading {@code getModInfo().getDisplayName()} sees is {@code NeoForge}, not
 * the id, and the version is the carrier's, not {@code 0.0}.
 */
class CarrierOwnModTest {
	@TempDir
	Path tmp;

	@Test
	void theCarriersOwnEntryIsReadFromItsOwnManifest() throws Exception {
		Path forge = jar("forge-carrier.jar", "META-INF/mods.toml", toml("forge", "Forge", "1.0", ""));
		Path neo = jar("neo-carrier.jar", CarrierOwnMod.NEOFORGE_MANIFEST,
				toml("neoforge", "NeoForge", "26.2.0.99", "A loader."));
		DiscoveredMod own = CarrierOwnMod.neoForge(List.of(forge, neo));
		assertEquals("neoforge", own.getId());
		assertEquals(Ecosystem.NEOFORGE, own.getEcosystem());
		assertEquals("NeoForge", own.getDisplayName());
		assertEquals("26.2.0.99", own.getVersion());
		assertEquals("A loader.", own.getConfigElements().get("description"));
	}

	@Test
	void withNoCarrierDeclaringItTheFamilysOwnNameStands() throws Exception {
		Path forge = jar("forge-carrier.jar", "META-INF/mods.toml", toml("forge", "Forge", "1.0", ""));
		Path other = jar("other.jar", CarrierOwnMod.NEOFORGE_MANIFEST, toml("somethingelse", "Something", "2.0", ""));
		for (List<Path> jars : List.of(List.of(forge, other), List.<Path>of(), List.of(tmp.resolve("missing.jar")))) {
			DiscoveredMod own = CarrierOwnMod.neoForge(jars);
			assertEquals("neoforge", own.getId());
			assertEquals(Ecosystem.NEOFORGE.displayName(), own.getDisplayName(), "never the bare id: " + jars);
		}
	}

	/**
	 * The container itself, built by the kernel's own {@code KernelModInfo} from the staged NeoForge carrier: what its
	 * manifest says, field for field.
	 */
	@Test
	void neoForgesOwnContainerAnswersWhatTheStagedCarriersManifestSays() throws Exception {
		Path carrier = TestFixtures.stagedRoot().resolve(TestFixtures.NEO_CARRIER_JAR).normalize();
		Path compiled = Path.of(System.getProperty("forbric.testRuntimeClasses", "build/classes/java/runtime"));
		TestFixtures.requireFile(Fixture.STAGED, carrier, "staged carrier absent");
		TestFixtures.require(Fixture.GAME_SIDE, Files.isDirectory(compiled), "staged runtime classes absent");
		ForgeModEntry manifest;
		try (ZipFile zip = new ZipFile(carrier.toFile())) {
			manifest = ModsTomlParser.parse(zip.getInputStream(zip.getEntry(CarrierOwnMod.NEOFORGE_MANIFEST))).getMods()
					.stream().filter(m -> m.getModId().equals("neoforge")).findFirst().orElseThrow();
		}
		assertEquals("NeoForge", manifest.getDisplayName(), "the fixture is NeoForge's own manifest");

		DiscoveredMod own = CarrierOwnMod.neoForge(List.of(carrier));
		try (URLClassLoader runtime = new URLClassLoader(new URL[] {compiled.toUri().toURL(), carrier.toUri().toURL()},
				LoggingStandIns.over(CarrierOwnModTest.class.getClassLoader()))) {
			Object info = Class.forName("net.forbric.kernel.runtime.KernelModInfo", true, runtime)
					.getMethod("of", String.class, Path.class, DiscoveredMod.class).invoke(null, "neoforge", null, own);
			assertEquals("NeoForge", info.getClass().getMethod("getDisplayName").invoke(info));
			assertEquals(manifest.getVersion(), info.getClass().getMethod("getVersion").invoke(info).toString());
			assertFalse(manifest.getVersion().isBlank());
			String description = (String) info.getClass().getMethod("getDescription").invoke(info);
			assertEquals(manifest.getDescription().replace("\r\n", "\n"), description);
			assertTrue(!description.isEmpty(), "NeoForge's manifest describes it");
		}
	}

	/**
	 * The {@code "minecraft"} container, as NeoForge's {@code MinecraftModInfo} describes the game: its name, its version,
	 * Mojang's license on the file. It answered "minecraft", {@code 0.0} and no license.
	 */
	@Test
	void theMinecraftContainerDescribesTheGameAsNeoForgeDoes() throws Exception {
		DiscoveredMod game = CarrierOwnMod.minecraft("26.2");
		assertEquals("minecraft", game.getId());
		assertEquals("Minecraft", game.getDisplayName());
		assertEquals("26.2", game.getVersion());

		Path carrier = TestFixtures.stagedRoot().resolve(TestFixtures.NEO_CARRIER_JAR).normalize();
		Path compiled = Path.of(System.getProperty("forbric.testRuntimeClasses", "build/classes/java/runtime"));
		TestFixtures.requireFile(Fixture.STAGED, carrier, "staged carrier absent");
		TestFixtures.require(Fixture.GAME_SIDE, Files.isDirectory(compiled), "staged runtime classes absent");
		try (URLClassLoader runtime = new URLClassLoader(new URL[] {compiled.toUri().toURL(), carrier.toUri().toURL()},
				LoggingStandIns.over(CarrierOwnModTest.class.getClassLoader()))) {
			Object info = Class.forName("net.forbric.kernel.runtime.KernelModInfo", true, runtime)
					.getMethod("of", String.class, Path.class, DiscoveredMod.class).invoke(null, "minecraft", null, game);
			assertEquals("Minecraft", info.getClass().getMethod("getDisplayName").invoke(info));
			assertEquals("Minecraft", info.getClass().getMethod("getDescription").invoke(info));
			assertEquals("26.2", info.getClass().getMethod("getVersion").invoke(info).toString());
			Object file = info.getClass().getMethod("getOwningFile").invoke(info);
			assertEquals("Mojang Studios, All Rights Reserved", file.getClass().getMethod("getLicense").invoke(file));

			Object unknown = Class.forName("net.forbric.kernel.runtime.KernelModInfo", true, runtime)
					.getMethod("of", String.class, Path.class, DiscoveredMod.class)
					.invoke(null, "minecraft", null, CarrierOwnMod.minecraft((String) null));
			assertEquals("0.0", unknown.getClass().getMethod("getVersion").invoke(unknown).toString(),
					"no game version known: the placeholder, as before");
		}
	}

	/**
	 * The game's own container ({@code "minecraft"}) is described by the entry the patched game jar's manifest declares
	 * for it, as genuine NeoForge's {@code MinecraftModContainer} is: "Minecraft" and the game's version, not the id and
	 * {@code 0.0}.
	 */
	@Test
	void theGamesOwnEntryIsReadFromThePatchedGameJar() throws Exception {
		Path base = TestFixtures.stagedBase().normalize();
		TestFixtures.requireFile(Fixture.STAGED, base, "staged base absent");
		ForgeModEntry manifest;
		try (ZipFile zip = new ZipFile(base.toFile())) {
			manifest = ModsTomlParser.parse(zip.getInputStream(zip.getEntry(CarrierOwnMod.NEOFORGE_MANIFEST))).getMods()
					.stream().filter(m -> m.getModId().equals("minecraft")).findFirst().orElseThrow();
		}
		DiscoveredMod own = CarrierOwnMod.minecraft(List.of(tmp.resolve("missing.jar"), base));
		assertEquals(CarrierOwnMod.MINECRAFT_ID, own.getId());
		assertEquals("Minecraft", own.getDisplayName());
		assertEquals(manifest.getVersion(), own.getVersion());
		assertFalse(own.getVersion().isBlank() || own.getVersion().equals("0.0"), own.getVersion());
	}

	@Test
	void withNoGameJarDeclaringItTheGameHasNoEntry() throws Exception {
		Path other = jar("other.jar", CarrierOwnMod.NEOFORGE_MANIFEST, toml("somethingelse", "Something", "2.0", ""));
		assertEquals(null, CarrierOwnMod.minecraft(List.of(other)));
		assertEquals(null, CarrierOwnMod.minecraft(List.of()));
	}

	private static String toml(String id, String name, String version, String description) {
		return "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"LGPL\"\n\n[[mods]]\nmodId=\"" + id + "\"\nversion=\""
				+ version + "\"\ndisplayName=\"" + name + "\"\n"
				+ (description.isEmpty() ? "" : "description=\"" + description + "\"\n");
	}

	private Path jar(String name, String entry, String content) throws IOException {
		Path jar = tmp.resolve(name);
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			zip.putNextEntry(new ZipEntry(entry));
			zip.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
			zip.closeEntry();
		}
		return jar;
	}
}
