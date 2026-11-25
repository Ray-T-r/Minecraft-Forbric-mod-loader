/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.transform;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.fabricmc.api.EnvType;

/**
 * The guard {@link CompatibilityPromptTickInjector} puts at the head of the game's quick play, run.
 *
 * <p>A launcher's {@code --quickPlaySingleplayer} / {@code --quickPlayMultiplayer} / {@code --quickPlayRealms} reaches
 * the game as one static call, {@code QuickPlay.connect(Minecraft, QuickPlayVariant, RealmsClient)}, made as soon as the
 * game has loaded -- before the first tick the compatibility prompt hangs on. The edited method first hands its three
 * arguments to {@code KernelCompatibilityPrompts.connectWhenAnswered}; when that takes the connection over, the game's
 * own body does not run now. The hook is a recording stand-in under its game-side name, defined child-first.
 */
@ExecutesInjector(CompatibilityPromptTickInjector.class)
class QuickPlayHoldExecutionTest {
	private static final String QUICK_PLAY = "net.minecraft.client.quickplay.QuickPlay";

	private static final Map<String, String> STAND_INS = Map.of(
			"fixture.Trace", """
					package fixture;
					public final class Trace {
						public static final java.util.List<String> events = new java.util.ArrayList<>();
					}
					""",
			"net.minecraft.client.Minecraft", """
					package net.minecraft.client;
					public class Minecraft { }
					""",
			"net.minecraft.client.main.GameConfig", """
					package net.minecraft.client.main;
					public class GameConfig {
						public interface QuickPlayVariant { }
						public record QuickPlayMultiplayerData(String serverAddress) implements QuickPlayVariant { }
					}
					""",
			"com.mojang.realmsclient.client.RealmsClient", """
					package com.mojang.realmsclient.client;
					public class RealmsClient { }
					""",
			QUICK_PLAY, """
					package net.minecraft.client.quickplay;

					import fixture.Trace;
					import net.minecraft.client.Minecraft;
					import net.minecraft.client.main.GameConfig;

					public class QuickPlay {
						public static void connect(Minecraft minecraft, GameConfig.QuickPlayVariant variant,
								com.mojang.realmsclient.client.RealmsClient realms) {
							if (variant == null) {
								Trace.events.add("quick play disabled");
								return;
							}
							Trace.events.add("game connects to " + variant);
						}

						/** Same name, another shape: not the launcher's entry, and not guarded. */
						public static void connect(Minecraft minecraft, String address) {
							Trace.events.add("game connects directly to " + address);
						}
					}
					""",
			"net.forbric.kernel.runtime.KernelCompatibilityPrompts", """
					package net.forbric.kernel.runtime;

					import fixture.Trace;
					import net.minecraft.client.Minecraft;
					import net.minecraft.client.main.GameConfig;

					public final class KernelCompatibilityPrompts {
						public static boolean hold;

						public static boolean connectWhenAnswered(Minecraft minecraft, GameConfig.QuickPlayVariant variant,
								com.mojang.realmsclient.client.RealmsClient realms) {
							Trace.events.add((hold ? "held " : "let through ") + variant + " for " + minecraft.getClass().getSimpleName()
									+ " with " + realms);
							return hold;
						}
					}
					""");

	@Test void theLaunchersQuickPlayAsksFirstAndDoesNotRunWhileItIsHeld(@TempDir Path work) throws Throwable {
		Map<String, byte[]> original = InjectorExecution.compile(work, STAND_INS);
		String internal = QUICK_PLAY.replace('.', '/');
		byte[] bytes = original.get(internal);
		CompatibilityPromptTickInjector injector = new CompatibilityPromptTickInjector();
		byte[] out = InjectorExecution.transform(injector, QUICK_PLAY, bytes, EnvType.CLIENT);
		assertNotSame(bytes, out, "the quick play entry was found");
		assertSame(out, InjectorExecution.transform(injector, QUICK_PLAY, out, EnvType.CLIENT), "and is guarded once");

		Map<String, byte[]> classes = new HashMap<>(original);
		classes.put(internal, out);
		ClassLoader loader = InjectorExecution.load(classes);
		assertEquals("", InjectorExecution.verify(out, loader));

		Class<?> quickPlay = loader.loadClass(QUICK_PLAY);
		Class<?> hook = loader.loadClass("net.forbric.kernel.runtime.KernelCompatibilityPrompts");
		Object minecraft = InjectorExecution.construct(loader.loadClass("net.minecraft.client.Minecraft"));
		Object realms = InjectorExecution.construct(loader.loadClass("com.mojang.realmsclient.client.RealmsClient"));
		Object server = InjectorExecution.construct(loader.loadClass("net.minecraft.client.main.GameConfig$QuickPlayMultiplayerData"), "localhost");

		InjectorExecution.invokeStatic(quickPlay, "connect", minecraft, server, realms);
		hook.getField("hold").setBoolean(null, true);
		InjectorExecution.invokeStatic(quickPlay, "connect", minecraft, server, realms);
		InjectorExecution.invokeStatic(quickPlay, "connect", minecraft, "example.org");
		String sent = "QuickPlayMultiplayerData[serverAddress=localhost] for Minecraft with " + realms;
		assertEquals(List.of("let through " + sent, "game connects to QuickPlayMultiplayerData[serverAddress=localhost]",
				"held " + sent, "game connects directly to example.org"), trace(loader),
				"asked with the launcher's own three arguments; held, the game's body does not run; the other shape is untouched");

		ClassLoader stock = InjectorExecution.load(original);
		InjectorExecution.invokeStatic(stock.loadClass(QUICK_PLAY), "connect",
				InjectorExecution.construct(stock.loadClass("net.minecraft.client.Minecraft")),
				InjectorExecution.construct(stock.loadClass("net.minecraft.client.main.GameConfig$QuickPlayMultiplayerData"), "localhost"),
				InjectorExecution.construct(stock.loadClass("com.mojang.realmsclient.client.RealmsClient")));
		assertEquals(List.of("game connects to QuickPlayMultiplayerData[serverAddress=localhost]"), trace(stock),
				"premise: as the game ships it, nothing is asked");
	}

	@Test void aClassWithoutTheEntryIsNotTouched(@TempDir Path work) throws Exception {
		Map<String, byte[]> original = InjectorExecution.compile(work, STAND_INS);
		byte[] other = original.get("net/minecraft/client/main/GameConfig");
		assertSame(other, InjectorExecution.transform(new CompatibilityPromptTickInjector(), "net.minecraft.client.main.GameConfig",
				other, EnvType.CLIENT));
	}

	private static List<?> trace(ClassLoader loader) throws ReflectiveOperationException {
		return (List<?>) InjectorExecution.getStatic(loader.loadClass("fixture.Trace"), "events");
	}
}
