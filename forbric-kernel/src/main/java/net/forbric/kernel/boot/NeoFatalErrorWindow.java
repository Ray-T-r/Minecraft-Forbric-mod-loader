/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.ServiceLoader;

import net.forbric.api.Ecosystem;
import net.forbric.api.ForeignType;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Gives NeoForge's fatal-error report on a client the early window it shows the error in natively.
 *
 * <p><b>Native.</b> A NeoForge 26.2.0.93 client opens FML's early window ({@code ImmediateWindowHandler.load}, provider
 * {@code fmlearlywindow}) before it loads any mod. When loading fails, {@code ClientModLoader.reportFatalError} hands the
 * error to {@code FatalErrorReporting}, whose first step is {@code ImmediateWindowHandler.displayFatalErrorAndExit}: that
 * window turns into NeoForge's error screen — "Error loading mods", the mod and the cause, and the buttons Open Mods Folder,
 * Open Log File, Open Crash Report, Quit Game. Only without a provider does NeoForge fall back to a message box: Swing when
 * AWT is not headless, else tinyfd with its quotes replaced.
 *
 * <p><b>Under the kernel.</b> The early window is never opened (the game creates its own window in
 * {@code Minecraft.<init>}, see {@code PassiveSeeder.seedNeoForgeNoEarlyWindow}), so the provider is null and NeoForge
 * took its fallback. On macOS neither fallback shows the error: the game JVM is AWT-headless on purpose
 * ({@link MacAwtBootstrap}), and tinyfd refused NeoForge's text, so the player read "INVALID MESSAGE WITH QUOTES"; and the
 * Swing box cannot show at all on a JVM started with {@code -XstartOnFirstThread}, which every macOS launch is — measured
 * on native NeoForge with {@code earlyWindowControl=false}: the main thread waits in {@code JOptionPane.showMessageDialog}
 * and no window ever appears.
 *
 * <p><b>Here.</b> Called first thing in {@code ClientModLoader.reportFatalError} (FatalErrorWindowInjector): when no
 * provider exists, this opens the one native NeoForge would have opened at startup — chosen by name from FML's config the
 * way {@code ImmediateWindowHandler.load} chooses it, initialised with the game's arguments, on the calling thread (the
 * main thread, which GLFW needs on macOS) — and installs it as the handler's provider. NeoForge's own report then runs
 * unchanged and shows its own screen, with its own text. Nothing of Forbric's is drawn.
 *
 * <p><b>Inside the game, on the game's window.</b> Natively the early window exists from startup and the game takes it over
 * in {@code Minecraft.<init>} ({@code Window.createGlfwWindow} asks the provider for {@code takeOverGlfwWindow}), so a
 * report made later (ClientModLoader's {@code finish}, inside {@code Minecraft.<init>}) draws the error screen on the game's
 * own window: {@code DisplayWindow.displayFatalErrorAndExit} takes the window over again, creates OpenGL capabilities and
 * hands it to {@code ErrorDisplay.fatal}. Under the kernel the game's window is the game's own, not a provider's, and
 * opening the provider then would put a second GLFW window, with its own render thread, beside the game's. So for a report
 * made from inside the game ({@code net.minecraft.client.Minecraft} on the calling thread's stack: its constructor or
 * anything it runs) the kernel installs a provider whose window IS the game's: its {@code displayFatalErrorAndExit} does
 * what FML's does with its own window — makes the window's context current, creates OpenGL capabilities, and hands the
 * window, the game's assets (for the font, read from the game's arguments as FML's window reads them) and NeoForge's report
 * to {@code ErrorDisplay.fatal}. NeoForge's issues, text, buttons and exit are its own. That needs the game to have made its
 * window and the window's OpenGL context to be current on the reporting thread (the thread the game draws on; a window
 * without an OpenGL context, a Vulkan backend's, has none); otherwise NeoForge keeps its message-box fallback, as before,
 * and no window is opened. Under the kernel two callers are live: {@code Main.main}'s handler, before
 * {@code new Minecraft} (a stop in construction or the registry phase: the early window), and {@code KernelNeoClientStop},
 * which does what the neutered {@code ClientModLoader.finish} handler does for a stop in a later phase, inside
 * {@code Minecraft.<init>} after the game has shown its window (lane STOP): the game's window.
 *
 * <p>It never makes the report worse: when GLFW cannot start (no display), or anything here fails, the provider stays null
 * and NeoForge's fallback runs as before; when the screen cannot be drawn on the game's window, the in-game provider returns
 * and NeoForge goes on to that same fallback. The provider's initialisation writes the window size into FML's config, which
 * would save {@code config/fml.toml}; the kernel's config is an in-memory one ({@code earlyWindowControl=false}), so it is
 * set aside for the call (every value reads its default meanwhile, the same answers but that one) and nothing is written.
 * {@code -Dforbric.fatalErrorWindow=off} leaves NeoForge's fallback as it was.
 */
public final class NeoFatalErrorWindow {
	public static final String PROPERTY = "forbric.fatalErrorWindow";
	/** The provider FML picks when its config names none: its own early window. */
	static final String DEFAULT_PROVIDER = "fmlearlywindow";

	private static volatile String[] gameArguments = new String[0];

	private NeoFatalErrorWindow() {
	}

	static boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"));
	}

	/** The arguments the game's {@code Main} receives, which native FML hands its window provider. */
	static void noteGameArguments(String[] args) {
		gameArguments = args == null ? new String[0] : args.clone();
	}

	/** What {@link #open} did; for the log and the tests. */
	enum Outcome {
		/** A provider was already there (natively always): NeoForge shows its screen with it. */
		PRESENT,
		/** The kernel opened NeoForge's early window; NeoForge's report draws its error screen on it. */
		OPENED,
		/**
		 * Reported from inside the game, whose window is up and whose OpenGL context is this thread's: the kernel installed a
		 * provider whose window is the game's, and NeoForge's report draws its error screen there, as natively.
		 */
		GAME_WINDOW,
		/** Switched off, or no window could be opened: NeoForge's message-box fallback runs as before. */
		FALLBACK,
		/**
		 * Reported from inside the game, whose window cannot carry NeoForge's screen from here (the game has none yet, or its
		 * OpenGL context is not this thread's): NeoForge's fallback, no second window.
		 */
		IN_GAME
	}

	/** The game's class whose constructor creates the game's window and whose loop runs the game. */
	static final String GAME_CLASS = "net.minecraft.client.Minecraft";
	/** The name the in-game provider answers {@code name()} with; FML never chooses it by config. */
	static final String GAME_WINDOW_PROVIDER = "forbric-game-window";
	private static final String GLFW = "org.lwjgl.glfw.GLFW";

	/**
	 * Makes sure NeoForge's window provider exists before NeoForge's fatal-error report asks it for the error screen.
	 * Never throws.
	 */
	public static Outcome open(ClassLoader gameLoader) {
		if (!enabled()) {
			ForbricLog.warn("[Forbric/FatalError] -D%s=off — NeoForge reports this error without its early window "
					+ "(its message-box fallback)", PROPERTY);
			return Outcome.FALLBACK;
		}
		boolean inGame = reportedFromInsideTheGame();
		try {
			Class<?> handler = Class.forName(ForeignType.IMMEDIATE_WINDOW_HANDLER.binary(Ecosystem.NEOFORGE), true,
					gameLoader);
			Field providerField = handler.getDeclaredField("provider");
			providerField.setAccessible(true);
			if (providerField.get(null) != null) return Outcome.PRESENT;

			Class<?> providerType = Class.forName(ForeignType.IMMEDIATE_WINDOW_PROVIDER.binary(Ecosystem.NEOFORGE), true,
					gameLoader);
			if (inGame) return onTheGamesWindow(gameLoader, providerField, providerType);
			String wanted = configuredProvider(gameLoader);
			Object provider = null;
			for (Object candidate : ServiceLoader.load(providerType, gameLoader)) {
				if (wanted.equals(providerType.getMethod("name").invoke(candidate))) {
					provider = candidate;
					break;
				}
			}
			if (provider == null) {
				ForbricLog.warn("[Forbric/FatalError] NeoForge has no early-window provider named '%s' — it reports this "
						+ "error with its message-box fallback", wanted);
				return Outcome.FALLBACK;
			}
			if (!graphicsStart(gameLoader)) {
				ForbricLog.warn("[Forbric/FatalError] GLFW could not start (no display?) — NeoForge reports this error "
						+ "with its message-box fallback");
				return Outcome.FALLBACK;
			}
			Class<?> programArgs = Class.forName(ForeignType.PROGRAM_ARGS.binary(Ecosystem.NEOFORGE), true, gameLoader);
			Object arguments = programArguments(programArgs);
			Method initialize = providerType.getMethod("initialize", programArgs);
			Object chosen = provider;
			withoutKernelConfig(gameLoader, () -> initialize.invoke(chosen, arguments));
			providerField.set(null, provider);
			ForbricLog.info("[Forbric/FatalError] opened NeoForge's early window ('%s') for its fatal-error report — the "
					+ "error shows on NeoForge's own screen, as natively", wanted);
			return Outcome.OPENED;
		} catch (ClassNotFoundException absent) {
			// No NeoForge carrier on this game loader: nothing of NeoForge's to report with.
			Caught.expected(absent);
			return Outcome.FALLBACK;
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/FatalError] could not give NeoForge's fatal-error report a window (%s) — NeoForge "
					+ "falls back to its message box", inGame ? "the game's own" : "its early window");
			return Outcome.FALLBACK;
		}
	}

	/**
	 * Gives NeoForge's report, made from inside the game, a provider whose window is the game's — when the game has made
	 * its window and that window's OpenGL context is current on this thread, the thread the game draws on (FML's
	 * {@code ErrorDisplay.fatal} renders on the window and runs its event loop on the calling thread). Otherwise nothing is
	 * installed and NeoForge keeps its fallback.
	 */
	private static Outcome onTheGamesWindow(ClassLoader gameLoader, Field providerField, Class<?> providerType)
			throws ReflectiveOperationException {
		long window = gamesWindow(gameLoader);
		if (window == 0L) {
			ForbricLog.warn("[Forbric/FatalError] the error is reported from inside the game before the game has a window — "
					+ "NeoForge reports it with its message-box fallback; no second window is opened");
			return Outcome.IN_GAME;
		}
		long current = (Long) Class.forName(GLFW, true, gameLoader).getMethod("glfwGetCurrentContext").invoke(null);
		if (current != window) {
			ForbricLog.warn("[Forbric/FatalError] the error is reported from inside the game, whose window is not this "
					+ "thread's OpenGL context (it has none, or another thread draws on it) — NeoForge reports it with its "
					+ "message-box fallback; no second window is opened");
			return Outcome.IN_GAME;
		}
		Class<?> programArgs = Class.forName(ForeignType.PROGRAM_ARGS.binary(Ecosystem.NEOFORGE), true, gameLoader);
		Object arguments = programArguments(programArgs);
		Method get = programArgs.getMethod("get", String.class);
		GameWindowScreen screen = new GameWindowScreen(gameLoader, window, (String) get.invoke(arguments, "assetsDir"),
				(String) get.invoke(arguments, "assetIndex"));
		providerField.set(null, Proxy.newProxyInstance(gameLoader, new Class<?>[] {providerType}, screen));
		ForbricLog.info("[Forbric/FatalError] the error is reported from inside the game — NeoForge's error screen goes on "
				+ "the game's own window, as natively (where that window is FML's early window taken over); no second window "
				+ "is opened");
		return Outcome.GAME_WINDOW;
	}

	/**
	 * The game's GLFW window ({@code Minecraft.getInstance().getWindow().handle()}), or 0 when the game has none yet: no
	 * instance, or its constructor has not reached its window.
	 */
	static long gamesWindow(ClassLoader gameLoader) throws ReflectiveOperationException {
		Class<?> game = Class.forName(GAME_CLASS, true, gameLoader);
		Object minecraft = game.getMethod("getInstance").invoke(null);
		if (minecraft == null) return 0L;
		Method getWindow = game.getMethod("getWindow");
		Object window = getWindow.invoke(minecraft);
		return window == null ? 0L : (Long) getWindow.getReturnType().getMethod("handle").invoke(window);
	}

	/** FML's view of the game's arguments, as native FML builds it for its early window. */
	private static Object programArguments(Class<?> programArgs) throws ReflectiveOperationException {
		return programArgs.getMethod("from", String[].class).invoke(null, (Object) gameArguments.clone());
	}

	/**
	 * NeoForge's {@code ImmediateWindowProvider} for a report made from inside the game: its window is the game's. Its
	 * {@code displayFatalErrorAndExit} is FML's early window's with the game's window in place of the early one
	 * (javap of 26.2.0.93's {@code DisplayWindow}: {@code takeOverGlfwWindow}, {@code GL.createCapabilities}, its own
	 * {@code close}, {@code ErrorDisplay.fatal(window, assetsDir, assetIndex, issues, mods, log, crashReport)}); the takeover
	 * ends with the window's context made current, and there is no early-window renderer to close. Anything else FML could
	 * ask it is answered without touching the window: the provider exists for that one report.
	 */
	private record GameWindowScreen(ClassLoader gameLoader, long window, String assetsDir, String assetIndex)
			implements InvocationHandler {
		@Override
		public Object invoke(Object proxy, Method method, Object[] args) {
			switch (method.getName()) {
				case "displayFatalErrorAndExit":
					if (args != null && args.length == 4) {
						draw(args);
						return null;
					}
					break;
				case "takeOverGlfwWindow":
					if (method.getReturnType() == long.class) return window;
					break;
				case "name":
					if (method.getReturnType() == String.class) return GAME_WINDOW_PROVIDER;
					break;
				case "toString":
					if (args == null) return "NeoForge's error screen on the game's window " + window;
					break;
				case "hashCode":
					if (args == null) return System.identityHashCode(proxy);
					break;
				case "equals":
					if (args != null && args.length == 1) return proxy == args[0];
					break;
				default:
					break;
			}
			Class<?> type = method.getReturnType();
			return type == void.class || !type.isPrimitive() ? null : Array.get(Array.newInstance(type, 1), 0);
		}

		/**
		 * Draws NeoForge's report on the game's window and, as {@code ErrorDisplay.fatal} does, never returns: it exits when
		 * the player closes the screen. Returns only when the screen could not be drawn, which lets NeoForge go on to its
		 * message-box fallback; {@code ErrorDisplay}'s own exit signal (its nested exception, under
		 * {@code fml.loadingErrorThrowOnExit}) leaves as it is.
		 */
		private void draw(Object[] report) {
			Class<?> errorDisplay = null;
			try {
				Class.forName(GLFW, true, gameLoader).getMethod("glfwMakeContextCurrent", long.class).invoke(null, window);
				Class.forName("org.lwjgl.opengl.GL", true, gameLoader).getMethod("createCapabilities").invoke(null);
				errorDisplay = Class.forName(ForeignType.ERROR_DISPLAY.binary(Ecosystem.NEOFORGE), true, gameLoader);
				errorDisplay.getMethod("fatal", long.class, String.class, String.class, List.class, Path.class, Path.class,
						Path.class).invoke(null, window, assetsDir, assetIndex, report[0], report[1], report[2], report[3]);
			} catch (InvocationTargetException thrown) {
				Throwable cause = thrown.getCause() == null ? thrown : thrown.getCause();
				if (cause instanceof RuntimeException exit && errorDisplay != null
						&& exit.getClass().getDeclaringClass() == errorDisplay) {
					throw exit;
				}
				Caught.warn(cause, "[Forbric/FatalError] could not draw NeoForge's error screen on the game's window — "
						+ "NeoForge falls back to its message box");
			} catch (ReflectiveOperationException | LinkageError | RuntimeException failed) {
				Caught.warn(failed, "[Forbric/FatalError] could not draw NeoForge's error screen on the game's window — "
						+ "NeoForge falls back to its message box");
			}
		}
	}

	/**
	 * Whether {@link #GAME_CLASS} is on the calling thread's stack: the report comes from the game's constructor (after it
	 * has created its window, or on the way to it) or from anything the game runs. By class name, so a stand-in under the
	 * game's name counts in the tests.
	 */
	static boolean reportedFromInsideTheGame() {
		return StackWalker.getInstance().walk(frames -> frames.anyMatch(f -> GAME_CLASS.equals(f.getClassName())));
	}

	/** {@code earlyWindowProvider} from FML's config, as {@code ImmediateWindowHandler.load} reads it. */
	static String configuredProvider(ClassLoader gameLoader) throws ReflectiveOperationException {
		String config = ForeignType.FML_CONFIG.binary(Ecosystem.NEOFORGE);
		Class<?> configType = Class.forName(config, true, gameLoader);
		Class<?> valueType = Class.forName(config + "$ConfigValue", true, gameLoader);
		Object key = null;
		for (Object constant : valueType.getEnumConstants()) {
			if (((Enum<?>) constant).name().equals("EARLY_WINDOW_PROVIDER")) key = constant;
		}
		if (key == null) return DEFAULT_PROVIDER;
		Object value = configType.getMethod("getConfigValue", valueType).invoke(null, key);
		return value == null || value.toString().isBlank() ? DEFAULT_PROVIDER : value.toString();
	}

	/**
	 * Whether GLFW starts on this machine. {@code glfwInit} is idempotent, and the provider calls it again; asking first
	 * keeps a machine without a display on NeoForge's message box instead of the provider's own "unable to initialize the
	 * graphics system" box, which would replace the real error.
	 */
	private static boolean graphicsStart(ClassLoader gameLoader) throws ReflectiveOperationException {
		Class<?> glfw = Class.forName(GLFW, true, gameLoader);
		return (Boolean) glfw.getMethod("glfwInit").invoke(null);
	}

	private interface Call {
		void run() throws Exception;
	}

	/**
	 * Runs {@code call} with FML's config data set aside. On a client the config FML holds carries the kernel's in-memory
	 * {@code earlyWindowControl=false} ({@code PassiveSeeder.seedNeoForgeNoEarlyWindow}); the provider's
	 * {@code FMLConfig.updateConfig} would save it to {@code config/fml.toml}, which the next launch of the same folder,
	 * Forbric's or native NeoForge's, then reads.
	 */
	private static void withoutKernelConfig(ClassLoader gameLoader, Call call) throws Exception {
		Class<?> configType = Class.forName(ForeignType.FML_CONFIG.binary(Ecosystem.NEOFORGE), true, gameLoader);
		Field instanceField = configType.getDeclaredField("INSTANCE");
		instanceField.setAccessible(true);
		Object instance = instanceField.get(null);
		Field data = configType.getDeclaredField("configData");
		data.setAccessible(true);
		Object kept = data.get(instance);
		data.set(instance, null);
		try {
			call.run();
		} finally {
			data.set(instance, kept);
		}
	}
}
