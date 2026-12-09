/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import net.forbric.kernel.ExpectCaught;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;

/**
 * {@link NeoFatalErrorWindow} against stand-ins of the FML classes it drives, built under their real names in a child
 * loader: FML's window holder (whose {@code displayFatalErrorAndExit} hands the report to the provider, as FML's does), the
 * provider SPI, {@code ProgramArgs}, {@code FMLConfig}, NeoForge's {@code ErrorDisplay} (which records the screen it was
 * asked for), a GLFW whose {@code glfwInit} and current context answer what the test says and an OpenGL binding (no real
 * window is ever opened), and the game's {@code Minecraft} with its {@code Window}, whose constructor reports. Each
 * stand-in provider records what it was given and whether FML's config data was set aside while it initialised.
 *
 * <p>The last test holds the stand-ins to the carrier: the shapes the class reaches for reflectively, and what native FML's
 * own early window does with a fatal error, which the in-game provider repeats on the game's window.
 */
@ResourceLock("system-properties")
class NeoFatalErrorWindowTest {
	@TempDir
	Path dir;

	@AfterEach
	void clear() {
		System.clearProperty(NeoFatalErrorWindow.PROPERTY);
		NeoFatalErrorWindow.noteGameArguments(new String[0]);
	}

	private static final String ERROR_DISPLAY = "net.neoforged.fml.earlydisplay.error.ErrorDisplay";
	private static final String HANDLER = "net.neoforged.fml.loading.ImmediateWindowHandler";
	/** The game's window in these tests; 0 is GLFW's "no window". */
	private static final long GAME_WINDOW = 42L;

	private static final Map<String, String> FML = new LinkedHashMap<>();
	static {
		FML.put("net/neoforged/fml/loading/ImmediateWindowHandler.java", """
				package net.neoforged.fml.loading;
				public class ImmediateWindowHandler {
					static net.neoforged.neoforgespi.earlywindow.ImmediateWindowProvider provider;
					public static void displayFatalErrorAndExit(java.util.List<?> issues, java.nio.file.Path mods,
							java.nio.file.Path log, java.nio.file.Path crash) {
						if (provider != null) provider.displayFatalErrorAndExit(issues, mods, log, crash);
					}
				}""");
		FML.put("net/neoforged/neoforgespi/earlywindow/ImmediateWindowProvider.java", """
				package net.neoforged.neoforgespi.earlywindow;
				public interface ImmediateWindowProvider {
					String name();
					void initialize(net.neoforged.fml.loading.ProgramArgs args);
					void displayFatalErrorAndExit(java.util.List<?> issues, java.nio.file.Path mods, java.nio.file.Path log,
							java.nio.file.Path crash);
					long takeOverGlfwWindow();
					void updateProgress(String label);
				}""");
		FML.put("net/neoforged/fml/loading/ProgramArgs.java", """
				package net.neoforged.fml.loading;
				public final class ProgramArgs {
					public final String[] args;
					private ProgramArgs(String[] args) { this.args = args; }
					public static ProgramArgs from(String... args) { return new ProgramArgs(args); }
					public String get(String key) {
						for (int i = 0; i + 1 < args.length; i++) if (args[i].equals("--" + key)) return args[i + 1];
						return null;
					}
				}""");
		FML.put("net/neoforged/fml/loading/FMLConfig.java", """
				package net.neoforged.fml.loading;
				public final class FMLConfig {
					public enum ConfigValue { EARLY_WINDOW_CONTROL, EARLY_WINDOW_PROVIDER }
					static final FMLConfig INSTANCE = new FMLConfig();
					Object configData = "kernel-in-memory";
					public static String provider = "fmlearlywindow";
					public static String getConfigValue(ConfigValue v) { return provider; }
					public static Object data() { return INSTANCE.configData; }
				}""");
		FML.put("net/neoforged/fml/earlydisplay/error/ErrorDisplay.java", """
				package net.neoforged.fml.earlydisplay.error;
				public final class ErrorDisplay {
					public static class FatalLoadingError extends RuntimeException {}
					public static Object[] shown;
					public static RuntimeException fails;
					public static void fatal(long window, String assetsDir, String assetIndex, java.util.List<?> issues,
							java.nio.file.Path mods, java.nio.file.Path log, java.nio.file.Path crash) {
						shown = new Object[] {window, assetsDir, assetIndex, issues, mods, log, crash};
						if (fails != null) throw fails;
					}
				}""");
		FML.put("org/lwjgl/glfw/GLFW.java", """
				package org.lwjgl.glfw;
				public final class GLFW {
					public static boolean starts = true;
					public static long current;
					public static long madeCurrent;
					public static boolean glfwInit() { return starts; }
					public static long glfwGetCurrentContext() { return current; }
					public static void glfwMakeContextCurrent(long window) { madeCurrent = window; }
				}""");
		FML.put("org/lwjgl/opengl/GL.java", """
				package org.lwjgl.opengl;
				public final class GL {
					public static int capabilities;
					public static Object createCapabilities() { capabilities++; return null; }
				}""");
		FML.put("test/Recorded.java", """
				package test;
				public final class Recorded {
					public static String name; public static String[] args; public static Object configDuringInit = "unset";
				}""");
		FML.put("test/EarlyWindow.java", """
				package test;
				public class EarlyWindow implements net.neoforged.neoforgespi.earlywindow.ImmediateWindowProvider {
					public String name() { return "fmlearlywindow"; }
					public void initialize(net.neoforged.fml.loading.ProgramArgs a) {
						Recorded.name = name(); Recorded.args = a.args;
						Recorded.configDuringInit = net.neoforged.fml.loading.FMLConfig.data();
					}
					public void displayFatalErrorAndExit(java.util.List<?> i, java.nio.file.Path m, java.nio.file.Path l,
							java.nio.file.Path c) {}
					public long takeOverGlfwWindow() { return 0; }
					public void updateProgress(String label) {}
				}""");
		FML.put("com/mojang/blaze3d/platform/Window.java", """
				package com.mojang.blaze3d.platform;
				public final class Window {
					private final long handle;
					public Window(long handle) { this.handle = handle; }
					public long handle() { return handle; }
				}""");
		FML.put("net/minecraft/client/Minecraft.java", """
				package net.minecraft.client;
				public class Minecraft {
					private static Minecraft instance;
					public static Object outcome;
					private final com.mojang.blaze3d.platform.Window window;
					public Minecraft(long window, java.util.function.Supplier<Object> report) {
						instance = this;
						this.window = window == 0 ? null : new com.mojang.blaze3d.platform.Window(window);
						outcome = report.get();
					}
					public static Minecraft getInstance() { return instance; }
					public com.mojang.blaze3d.platform.Window getWindow() { return window; }
				}""");
		FML.put("test/OtherWindow.java", """
				package test;
				public class OtherWindow implements net.neoforged.neoforgespi.earlywindow.ImmediateWindowProvider {
					public String name() { return "other"; }
					public void initialize(net.neoforged.fml.loading.ProgramArgs a) { Recorded.name = name(); }
					public void displayFatalErrorAndExit(java.util.List<?> i, java.nio.file.Path m, java.nio.file.Path l,
							java.nio.file.Path c) {}
					public long takeOverGlfwWindow() { return 0; }
					public void updateProgress(String label) {}
				}""");
	}

	private ClassLoader fml() throws IOException {
		Path src = dir.resolve("src");
		Path out = dir.resolve("classes");
		List<String> files = new ArrayList<>(List.of("-d", out.toString()));
		for (Map.Entry<String, String> e : FML.entrySet()) {
			Path file = src.resolve(e.getKey());
			Files.createDirectories(file.getParent());
			Files.writeString(file, e.getValue());
			files.add(file.toString());
		}
		JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
		assertEquals(0, javac.run(null, null, null, files.toArray(new String[0])), "stand-ins compile");
		Path services = out.resolve("META-INF/services/net.neoforged.neoforgespi.earlywindow.ImmediateWindowProvider");
		Files.createDirectories(services.getParent());
		Files.writeString(services, "test.OtherWindow\ntest.EarlyWindow\n");
		return new ChildFirst(out.toUri().toURL(), getClass().getClassLoader());
	}

	private static Object field(ClassLoader loader, String owner, String name) throws Exception {
		Field f = Class.forName(owner, true, loader).getDeclaredField(name);
		f.setAccessible(true);
		return f.get(null);
	}

	private static void set(ClassLoader loader, String owner, String name, Object value) throws Exception {
		Class.forName(owner, true, loader).getField(name).set(null, value);
	}

	/** The stand-ins win over anything of the same name the test class path carries (the real carrier may be on it). */
	private static final class ChildFirst extends URLClassLoader {
		ChildFirst(URL classes, ClassLoader parent) {
			super(new URL[] {classes}, parent);
		}

		@Override
		protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
			if (!name.startsWith("net.neoforged.") && !name.startsWith("org.lwjgl.") && !name.startsWith("test.")
					&& !name.startsWith("com.mojang.") && !name.equals("net.minecraft.client.Minecraft")) {
				return super.loadClass(name, resolve);
			}
			synchronized (getClassLoadingLock(name)) {
				Class<?> c = findLoadedClass(name);
				if (c == null) c = findClass(name);
				if (resolve) resolveClass(c);
				return c;
			}
		}

		@Override
		public java.util.Enumeration<URL> getResources(String name) throws IOException {
			return findResources(name);
		}
	}

	private static Object provider(ClassLoader loader) throws Exception {
		return field(loader, HANDLER, "provider");
	}

	private static Object recorded(ClassLoader loader, String name) throws Exception {
		return field(loader, "test.Recorded", name);
	}

	private static Object configData(ClassLoader loader) throws Exception {
		Class<?> config = Class.forName("net.neoforged.fml.loading.FMLConfig", true, loader);
		Field instance = config.getDeclaredField("INSTANCE");
		instance.setAccessible(true);
		Field data = config.getDeclaredField("configData");
		data.setAccessible(true);
		return data.get(instance.get(null));
	}

	/**
	 * The game's constructor (a stand-in under its name) reports, as {@code ClientModLoader.finish} does natively and
	 * {@code KernelNeoClientStop} does under the kernel: after it has made {@code window} its window (0: before it has one).
	 */
	private static Object reportFromInsideTheGame(ClassLoader loader, long window) throws Exception {
		Class<?> game = Class.forName("net.minecraft.client.Minecraft", true, loader);
		java.util.function.Supplier<Object> report = () -> NeoFatalErrorWindow.open(loader);
		game.getConstructor(long.class, java.util.function.Supplier.class).newInstance(window, report);
		return game.getField("outcome").get(null);
	}

	/** What NeoForge's {@code FatalErrorReporting} does once the kernel's hook returned: hands FML's holder its report. */
	private static void neoForgeReports(ClassLoader loader, List<?> issues, Path mods, Path log, Path crash)
			throws Exception {
		Method display = Class.forName(HANDLER, true, loader)
				.getMethod("displayFatalErrorAndExit", List.class, Path.class, Path.class, Path.class);
		display.invoke(null, issues, mods, log, crash);
	}

	@Test
	void withNoProviderTheOneFmlNamesIsOpenedWithTheGameArgumentsAndInstalled() throws Exception {
		ClassLoader loader = fml();
		NeoFatalErrorWindow.noteGameArguments(new String[] {"--assetsDir", "/a", "--assetIndex", "32"});
		assertEquals(NeoFatalErrorWindow.Outcome.OPENED, NeoFatalErrorWindow.open(loader));
		Object installed = provider(loader);
		assertNotNull(installed, "the opened provider is NeoForge's provider from now on");
		assertEquals("test.EarlyWindow", installed.getClass().getName(), "chosen by FML's configured name");
		assertEquals("fmlearlywindow", recorded(loader, "name"));
		assertEquals(List.of("--assetsDir", "/a", "--assetIndex", "32"), List.of((String[]) recorded(loader, "args")));
		assertNull(recorded(loader, "configDuringInit"), "the kernel's config is set aside while the window sets up, so "
				+ "FML's updateConfig cannot save it to config/fml.toml");
		assertEquals("kernel-in-memory", configData(loader), "and it is put back afterwards");
	}

	@Test
	void aReportFromInsideTheGameDrawsNeoForgesScreenOnTheGamesOwnWindow() throws Exception {
		ClassLoader loader = fml();
		NeoFatalErrorWindow.noteGameArguments(new String[] {"--assetsDir", "/a", "--assetIndex", "32"});
		// The game draws on its window from the reporting thread: its OpenGL context is current here.
		set(loader, "org.lwjgl.glfw.GLFW", "current", GAME_WINDOW);
		Object outcome = reportFromInsideTheGame(loader, GAME_WINDOW);
		Object installed = provider(loader);
		assertNotNull(installed, "a report from inside the game, whose window is up, gets NeoForge a provider that draws its "
				+ "error screen on that window, as natively (where it is the early window taken over) — got " + outcome);
		assertEquals(NeoFatalErrorWindow.Outcome.GAME_WINDOW, outcome);
		assertNull(recorded(loader, "name"), "no early window initialised beside the game's");
		assertEquals(GAME_WINDOW, Class.forName(installed.getClass().getInterfaces()[0].getName(), true, loader)
				.getMethod("takeOverGlfwWindow").invoke(installed), "the provider's window is the game's");

		// NeoForge's FatalErrorReporting then hands FML its issues, the mods folder, the log and the crash report.
		List<String> issues = List.of("fml.modloadingissue.failedtoloadmod", "fml.modloadingissue.technical_error");
		Path mods = dir.resolve("mods");
		Path log = dir.resolve("logs/latest.log");
		Path crash = dir.resolve("crash-reports/crash-client.txt");
		neoForgeReports(loader, issues, mods, log, crash);
		Object[] shown = (Object[]) field(loader, ERROR_DISPLAY, "shown");
		assertNotNull(shown, "NeoForge's own error screen (ErrorDisplay.fatal) was drawn");
		assertEquals(GAME_WINDOW, shown[0], "on the game's own window");
		assertEquals("/a", shown[1], "with the game's assets for its font, as FML's early window reads them");
		assertEquals("32", shown[2]);
		assertSame(issues, shown[3], "NeoForge's own issues, one for one, nothing of Forbric's");
		assertSame(mods, shown[4]);
		assertSame(log, shown[5]);
		assertSame(crash, shown[6]);
		assertEquals(GAME_WINDOW, field(loader, "org.lwjgl.glfw.GLFW", "madeCurrent"),
				"its context made current, as FML's takeOverGlfwWindow does");
		assertEquals(1, field(loader, "org.lwjgl.opengl.GL", "capabilities"), "and its OpenGL capabilities created, as "
				+ "FML's displayFatalErrorAndExit does before ErrorDisplay.fatal");
	}

	@Test
	void aReportFromInsideTheGameBeforeItHasAWindowOpensNoSecondWindow() throws Exception {
		ClassLoader loader = fml();
		NeoFatalErrorWindow.noteGameArguments(new String[] {"--assetsDir", "/a"});
		Object outcome = reportFromInsideTheGame(loader, 0L);
		assertEquals(NeoFatalErrorWindow.Outcome.IN_GAME, outcome);
		assertNull(provider(loader), "no provider installed: there is no window to draw on yet");
		assertNull(recorded(loader, "name"), "no early window initialised inside the game");
		// The same report outside the game opens it, so the stand-ins above would have let it open.
		assertEquals(NeoFatalErrorWindow.Outcome.OPENED, NeoFatalErrorWindow.open(loader));
	}

	@Test
	void aGameWindowThatIsNotThisThreadsOpenGlContextOpensNoSecondWindow() throws Exception {
		// A window the game drives from another thread, or one with no OpenGL context at all (a Vulkan backend): GLFW
		// reports no current context here, and NeoForge's screen cannot be drawn on it from this thread.
		ClassLoader loader = fml();
		Object outcome = reportFromInsideTheGame(loader, GAME_WINDOW);
		assertEquals(NeoFatalErrorWindow.Outcome.IN_GAME, outcome);
		assertNull(provider(loader), "NeoForge keeps its message-box fallback");
		assertNull(recorded(loader, "name"), "no early window initialised beside the game's");
		assertEquals(0L, field(loader, "org.lwjgl.glfw.GLFW", "madeCurrent"), "the game's context was not touched");
	}

	@Test
	@ExpectCaught("shaders did not link")
	void aScreenThatCannotBeDrawnOnTheGamesWindowLeavesNeoForgesFallback() throws Exception {
		ClassLoader loader = fml();
		set(loader, "org.lwjgl.glfw.GLFW", "current", GAME_WINDOW);
		set(loader, ERROR_DISPLAY, "fails", new IllegalStateException("shaders did not link"));
		assertEquals(NeoFatalErrorWindow.Outcome.GAME_WINDOW, reportFromInsideTheGame(loader, GAME_WINDOW));
		// Returning is what lets NeoForge's FatalErrorReporting go on to its message box, which then exits.
		neoForgeReports(loader, List.of(), null, null, null);
		assertNotNull(field(loader, ERROR_DISPLAY, "shown"), "it was tried");
	}

	@Test
	void neoForgesOwnExitFromItsScreenIsNotSwallowed() throws Exception {
		// ErrorDisplay.fatal ends the game itself; under fml.loadingErrorThrowOnExit it throws its FatalLoadingError instead.
		ClassLoader loader = fml();
		set(loader, "org.lwjgl.glfw.GLFW", "current", GAME_WINDOW);
		Object exit = Class.forName(ERROR_DISPLAY + "$FatalLoadingError", true, loader).getConstructor().newInstance();
		set(loader, ERROR_DISPLAY, "fails", exit);
		reportFromInsideTheGame(loader, GAME_WINDOW);
		InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
				() -> neoForgeReports(loader, List.of(), null, null, null));
		assertSame(exit, thrown.getCause());
	}

	@Test
	void aProviderAlreadyThereIsLeftAlone() throws Exception {
		ClassLoader loader = fml();
		Object running = Class.forName("test.OtherWindow", true, loader).getConstructor().newInstance();
		Field f = Class.forName(HANDLER, true, loader).getDeclaredField("provider");
		f.setAccessible(true);
		f.set(null, running);
		assertEquals(NeoFatalErrorWindow.Outcome.PRESENT, NeoFatalErrorWindow.open(loader));
		assertSame(running, provider(loader));
		assertNull(recorded(loader, "name"), "nothing was initialised");
		set(loader, "org.lwjgl.glfw.GLFW", "current", GAME_WINDOW);
		assertEquals(NeoFatalErrorWindow.Outcome.PRESENT, reportFromInsideTheGame(loader, GAME_WINDOW),
				"inside the game too");
		assertSame(running, provider(loader));
	}

	@Test
	void withoutADisplayNeoForgesFallbackStays() throws Exception {
		ClassLoader loader = fml();
		set(loader, "org.lwjgl.glfw.GLFW", "starts", false);
		assertEquals(NeoFatalErrorWindow.Outcome.FALLBACK, NeoFatalErrorWindow.open(loader));
		assertNull(provider(loader));
		assertNull(recorded(loader, "name"));
	}

	@Test
	void anUnknownProviderNameLeavesNeoForgesFallback() throws Exception {
		ClassLoader loader = fml();
		set(loader, "net.neoforged.fml.loading.FMLConfig", "provider", "nosuchwindow");
		assertEquals(NeoFatalErrorWindow.Outcome.FALLBACK, NeoFatalErrorWindow.open(loader));
		assertNull(provider(loader));
	}

	@Test
	void theSwitchLeavesNeoForgesFallback() throws Exception {
		ClassLoader loader = fml();
		System.setProperty(NeoFatalErrorWindow.PROPERTY, "off");
		assertEquals(NeoFatalErrorWindow.Outcome.FALLBACK, NeoFatalErrorWindow.open(loader));
		assertNull(provider(loader));
		set(loader, "org.lwjgl.glfw.GLFW", "current", GAME_WINDOW);
		assertEquals(NeoFatalErrorWindow.Outcome.FALLBACK, reportFromInsideTheGame(loader, GAME_WINDOW), "inside the game too");
		assertNull(provider(loader));
	}

	@Test
	void withoutTheCarrierThereIsNothingToOpen() {
		assertEquals(NeoFatalErrorWindow.Outcome.FALLBACK,
				NeoFatalErrorWindow.open(new URLClassLoader(new URL[0], ClassLoader.getPlatformClassLoader())));
	}

	/**
	 * The stand-ins above are the carrier's shapes: FML's early window draws a fatal error by taking its GLFW window over,
	 * creating OpenGL capabilities and handing the window to {@code ErrorDisplay.fatal} (what the in-game provider repeats
	 * on the game's window), FML's holder hands the report to its provider, and the game makes its window, shows it and
	 * only then reaches {@code ClientModLoader.finish} — where the kernel's in-game report is made.
	 */
	@Test
	void theStandInsHaveTheCarriersShapes() throws Exception {
		Path carrier = TestFixtures.neoCarrier();
		String fatal = "(JLjava/lang/String;Ljava/lang/String;Ljava/util/List;Ljava/nio/file/Path;Ljava/nio/file/Path;"
				+ "Ljava/nio/file/Path;)V";
		String report = "(Ljava/util/List;Ljava/nio/file/Path;Ljava/nio/file/Path;Ljava/nio/file/Path;)V";

		ClassNode errorDisplay = parse(carrier, "net/neoforged/fml/earlydisplay/error/ErrorDisplay.class");
		MethodNode screen = method(errorDisplay, "fatal", fatal);
		assertNotNull(screen, "ErrorDisplay.fatal" + fatal + " is gone");
		assertTrue((screen.access & Opcodes.ACC_STATIC) != 0 && (screen.access & Opcodes.ACC_PUBLIC) != 0);
		ClassNode exit = parse(carrier, "net/neoforged/fml/earlydisplay/error/ErrorDisplay$FatalLoadingError.class");
		assertEquals("java/lang/RuntimeException", exit.superName, "its exit signal (fml.loadingErrorThrowOnExit) is its "
				+ "own nested RuntimeException");

		List<String> early = calls(method(parse(carrier, "net/neoforged/fml/earlydisplay/DisplayWindow.class"),
				"displayFatalErrorAndExit", report));
		assertEquals(List.of("net/neoforged/fml/earlydisplay/DisplayWindow.takeOverGlfwWindow()J",
				"org/lwjgl/opengl/GL.createCapabilities()Lorg/lwjgl/opengl/GLCapabilities;",
				"net/neoforged/fml/earlydisplay/DisplayWindow.close()V",
				"net/neoforged/fml/earlydisplay/error/ErrorDisplay.fatal" + fatal), early,
				"what FML's early window does with a fatal error");
		assertTrue(calls(method(parse(carrier, "net/neoforged/fml/loading/ImmediateWindowHandler.class"),
				"displayFatalErrorAndExit", report)).contains(
				"net/neoforged/neoforgespi/earlywindow/ImmediateWindowProvider.displayFatalErrorAndExit" + report),
				"FML's holder hands the report to its provider");
		assertNotNull(method(parse(carrier, "net/neoforged/fml/loading/ProgramArgs.class"), "get",
				"(Ljava/lang/String;)Ljava/lang/String;"), "ProgramArgs.get(String)");

		Path base = TestFixtures.stagedBase();
		ClassNode game = parse(base, "net/minecraft/client/Minecraft.class");
		assertNotNull(method(game, "getInstance", "()Lnet/minecraft/client/Minecraft;"));
		assertNotNull(method(game, "getWindow", "()Lcom/mojang/blaze3d/platform/Window;"));
		assertNotNull(method(parse(base, "com/mojang/blaze3d/platform/Window.class"), "handle", "()J"));
		List<String> init = calls(method(game, "<init>", "(Lnet/minecraft/client/main/GameConfig;)V"));
		int shown = init.indexOf("org/lwjgl/glfw/GLFW.glfwShowWindow(J)V");
		int finish = init.indexOf("net/neoforged/neoforge/client/loading/ClientModLoader.finish()V");
		assertTrue(shown >= 0 && finish > shown, "the game shows its window before ClientModLoader.finish ("
				+ shown + ", " + finish + ")");
	}

	private static ClassNode parse(Path jar, String entry) {
		ClassNode node = new ClassNode();
		new ClassReader(TestFixtures.requireEntry(Fixture.STAGED, jar, entry)).accept(node, ClassReader.SKIP_FRAMES);
		return node;
	}

	private static MethodNode method(ClassNode node, String name, String desc) {
		for (MethodNode m : node.methods) if (m.name.equals(name) && m.desc.equals(desc)) return m;
		return null;
	}

	private static List<String> calls(MethodNode m) {
		assertNotNull(m, "method absent");
		List<String> calls = new ArrayList<>();
		for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn instanceof MethodInsnNode call) calls.add(call.owner + "." + call.name + call.desc);
		}
		return calls;
	}

	@Test
	void theInGameProviderIsAnImmediateWindowProvider() throws Exception {
		ClassLoader loader = fml();
		set(loader, "org.lwjgl.glfw.GLFW", "current", GAME_WINDOW);
		reportFromInsideTheGame(loader, GAME_WINDOW);
		Object installed = provider(loader);
		assertNotNull(installed);
		assertInstanceOf(Class.forName("net.neoforged.neoforgespi.earlywindow.ImmediateWindowProvider", true, loader),
				installed);
		// Anything else FML might ask it while the report runs is answered without touching the game's window.
		Class.forName("net.neoforged.neoforgespi.earlywindow.ImmediateWindowProvider", true, loader)
				.getMethod("updateProgress", String.class).invoke(installed, "anything");
		assertNull(field(loader, ERROR_DISPLAY, "shown"));
	}
}
