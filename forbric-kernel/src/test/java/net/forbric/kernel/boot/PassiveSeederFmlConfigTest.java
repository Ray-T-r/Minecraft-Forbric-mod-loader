/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import net.forbric.kernel.ExpectCaught;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import net.forbric.kernel.transform.InjectorExecution;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * NeoForge's own {@code config/fml.toml}, read by the carrier's own {@code FMLConfig} through the kernel's path seeding,
 * as genuine FML's launch reads it right after {@code FMLPaths.loadAbsolutePaths}.
 *
 * <p>The kernel replaces {@code FMLLoader}, the only caller of {@code FMLConfig.load()}, so every option of that file
 * (the carrier's {@code ConfigTracker} reads {@code disableConfigWatcher} and {@code defaultConfigPath} from it) answered
 * the enum's default whatever the player wrote there. The client's {@code earlyWindowControl=false} stays what it was: a
 * value in memory, never written into the player's file.
 */
class PassiveSeederFmlConfigTest {
	private static final Path NEO_RUNTIME = TestFixtures.stagedRoot().resolve(TestFixtures.NEO_CARRIER_JAR)
			.toAbsolutePath().normalize();

	@TempDir
	Path work;

	@Test
	void thePlayersFmlTomlIsWhatNeoForgesConfigAnswers() throws Exception {
		ClassLoader cl = carrier();
		Path game = work.resolve("game");
		Path toml = Files.createDirectories(game.resolve("config")).resolve("fml.toml");
		Files.writeString(toml, "disableConfigWatcher = true\ndefaultConfigPath = \"serverdefaults\"\nmaxThreads = 3\n");

		PassiveSeeder.seedNeoForgePaths(cl, game);

		assertEquals(Boolean.TRUE, bool(cl, "DISABLE_CONFIG_WATCHER"), "the file's disableConfigWatcher, not the default");
		assertEquals("serverdefaults", cl.loadClass(PassiveSeeder.NEO_FML_CONFIG).getMethod("defaultConfigPath").invoke(null));
		assertEquals(3, cl.loadClass(PassiveSeeder.NEO_FML_CONFIG).getMethod("getIntConfigValue", value(cl))
				.invoke(null, constant(cl, "MAX_THREADS")));
		assertEquals(Boolean.TRUE, bool(cl, "EARLY_WINDOW_CONTROL"), "a server reads the file's value, as natively");
		assertTrue(Files.isDirectory(game.resolve("serverdefaults")), "FMLConfig.load creates the default-config dir");

		PassiveSeeder.seedNeoForgePaths(cl, game);
		assertEquals(Boolean.TRUE, bool(cl, "DISABLE_CONFIG_WATCHER"), "seeding the paths again keeps what was loaded");
	}

	@Test
	void theClientStillHearsNoEarlyWindowAndThePlayersFileNeverDoes() throws Exception {
		ClassLoader cl = carrier();
		Path game = work.resolve("game");
		Path toml = Files.createDirectories(game.resolve("config")).resolve("fml.toml");
		Files.writeString(toml, "disableConfigWatcher = true\nearlyWindowControl = true\n");

		PassiveSeeder.seedNeoForgePaths(cl, game);
		String written = Files.readString(toml);
		PassiveSeeder.seedNeoForgeNoEarlyWindow(cl);

		assertEquals(Boolean.FALSE, bool(cl, "EARLY_WINDOW_CONTROL"), "the kernel opens no early window");
		assertEquals(Boolean.TRUE, bool(cl, "DISABLE_CONFIG_WATCHER"), "and every other entry is still the file's");
		assertEquals(written, Files.readString(toml), "the in-memory answer is not written back");
		assertTrue(written.contains("earlyWindowControl = true"), written);

		PassiveSeeder.seedNeoForgeNoEarlyWindow(cl);
		assertEquals(Boolean.FALSE, bool(cl, "EARLY_WINDOW_CONTROL"), "a second seed leaves it as it is");
		assertEquals(written, Files.readString(toml));
	}

	@Test
	void anAbsentFileIsCreatedWithNeoForgesDefaults() throws Exception {
		ClassLoader cl = carrier();
		Path game = work.resolve("game");

		PassiveSeeder.seedNeoForgePaths(cl, game);

		Path toml = game.resolve("config").resolve("fml.toml");
		assertTrue(Files.isRegularFile(toml), "FMLConfig.load writes the file it did not find, as natively");
		assertTrue(Files.readString(toml).contains("disableConfigWatcher = false"), Files.readString(toml));
		assertEquals(Boolean.FALSE, bool(cl, "DISABLE_CONFIG_WATCHER"));
	}

	@Test
	@ExpectCaught("NeoForge's FML config")
	void anUnreadableFileLeavesEveryValueAtItsDefault() throws Exception {
		ClassLoader cl = carrier();
		Path game = work.resolve("game");
		Path toml = Files.createDirectories(game.resolve("config")).resolve("fml.toml");
		String broken = "disableConfigWatcher = = true\n[[\n";
		Files.writeString(toml, broken);

		PassiveSeeder.seedNeoForgePaths(cl, game);

		assertEquals(Boolean.FALSE, bool(cl, "DISABLE_CONFIG_WATCHER"), "the default, as before the file was read");
		assertEquals(broken, Files.readString(toml), "the player's file is left as it was");
		PassiveSeeder.seedNeoForgeNoEarlyWindow(cl);
		assertEquals(Boolean.FALSE, bool(cl, "EARLY_WINDOW_CONTROL"));
		assertEquals(broken, Files.readString(toml));
	}

	private static Object bool(ClassLoader cl, String name) throws Exception {
		Method get = cl.loadClass(PassiveSeeder.NEO_FML_CONFIG).getMethod("getBoolConfigValue", value(cl));
		return get.invoke(null, constant(cl, name));
	}

	private static Class<?> value(ClassLoader cl) throws ClassNotFoundException {
		return cl.loadClass(PassiveSeeder.NEO_FML_CONFIG + "$ConfigValue");
	}

	private static Object constant(ClassLoader cl, String name) throws Exception {
		return value(cl).getField(name).get(null);
	}

	/**
	 * The carrier's FML loading classes over the kernel's own night-config (core and toml: the one the game links), with
	 * a do-nothing slf4j in place of the game's logging, which is on the Minecraft library tree and not here.
	 */
	private ClassLoader carrier() throws Exception {
		TestFixtures.requireFile(Fixture.STAGED, NEO_RUNTIME, "staged neoforge-runtime.jar absent");
		TestFixtures.require(Fixture.JAVA_25, Runtime.version().feature() >= 25,
				"the carrier's classes are class-file 69, which only Java 25 links");
		Map<String, byte[]> classes = InjectorExecution.compile(work.resolve("src"), Map.of(
				"org.slf4j.Marker", "package org.slf4j; public interface Marker {}",
				"org.slf4j.MarkerFactory", """
						package org.slf4j;
						public final class MarkerFactory {
							public static Marker getMarker(String name) { return new Marker() {}; }
						}
						""",
				"org.slf4j.Logger", """
						package org.slf4j;
						/** Every Logger method FMLPaths and FMLConfig call, doing nothing. */
						public interface Logger {
							default boolean isTraceEnabled(Marker m) { return false; }
							default boolean isDebugEnabled(Marker m) { return false; }
							default void trace(Marker m, String s, Object a) {}
							default void trace(Marker m, String s, Object a, Object b) {}
							default void debug(Marker m, String s, Object a, Object b) {}
							default void warn(String s) {}
							default void warn(String s, Object a, Object b) {}
							default void warn(Marker m, String s, Object a) {}
							default void warn(Marker m, String s, Object... a) {}
							default void error(String s, Object a) {}
							default void error(String s, Object a, Object b) {}
						}
						""",
				"com.mojang.logging.LogUtils", """
						package com.mojang.logging;
						public final class LogUtils {
							public static org.slf4j.Logger getLogger() { return new org.slf4j.Logger() {}; }
						}
						"""));
		Path stubs = work.resolve("stubs");
		for (var e : classes.entrySet()) {
			Path out = stubs.resolve(e.getKey() + ".class");
			Files.createDirectories(out.getParent());
			Files.write(out, e.getValue());
		}
		return new URLClassLoader(new URL[] {stubs.toUri().toURL(), NEO_RUNTIME.toUri().toURL(),
				codeSource(com.electronwill.nightconfig.core.Config.class),
				codeSource(com.electronwill.nightconfig.toml.TomlParser.class)}, ClassLoader.getPlatformClassLoader());
	}

	private static URL codeSource(Class<?> type) throws Exception {
		return type.getProtectionDomain().getCodeSource().getLocation();
	}
}
