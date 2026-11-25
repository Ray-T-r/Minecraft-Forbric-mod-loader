package net.forbric.kernel.runtime;

import net.forbric.kernel.ExpectCaught;
import net.forbric.kernel.TestFixtures;

import static org.junit.jupiter.api.Assertions.*;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;
import net.forbric.kernel.ui.CompatibilityDecision;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

/** Executes the compiled GAME helper against recording game boundaries; no window or save is touched. */
@ResourceLock("ModCatalog") @ResourceLock("system-properties")
class KernelCompatibilityPromptsTest {
	@TempDir Path tmp;
	@BeforeEach @AfterEach void reset() throws Exception {
		CompatibilityFindings.reset(); CompatibilityDecision.reset();
		System.clearProperty(CompatibilityDecision.PROPERTY);
		// The tick now writes the reports; what the last test wrote must not make this one's write look redundant.
		var fresh = net.forbric.kernel.boot.KernelLoadReport.class.getDeclaredMethod("reset");
		fresh.setAccessible(true);
		fresh.invoke(null);
	}

	private static void loseFeature() {
		CompatibilityFindings.record(new CompatibilityFinding("lost", "demo", "Inventory", "test",
				CompatibilityFinding.Confidence.CONFIRMED, true, "item update not delivered", List.of("observed")));
	}

	@Test void continueRestoresTheScreenAndNeverClearsTheGateFailure() throws Exception {
		try (Fixture fixture = fixture()) {
			loseFeature(); fixture.tick();
			assertEquals("KernelCompatibilityScreen", fixture.screen().getClass().getSimpleName());
			fixture.answer(true); fixture.tick();
			assertNull(fixture.screen());
			assertEquals(List.of("screen:KernelCompatibilityScreen", "screen:null"), fixture.events());
			assertEquals(1, CompatibilityFindings.confirmedRequired().size());
		}
	}

	@Test void closingConfirmationSavesBeforeReturningAndAsksAgainInTheNextWorld() throws Exception {
		try (Fixture fixture = fixture()) {
			fixture.enterWorld(); loseFeature(); fixture.tick();
			fixture.loader.loadClass("net.minecraft.client.gui.screens.Screen").getMethod("onClose").invoke(fixture.screen());
			fixture.tick(); fixture.tick();
			assertEquals(List.of("screen:KernelCompatibilityScreen", "save", "screen:TitleScreen"), fixture.events());
			assertEquals(1, fixture.events().stream().filter("screen:KernelCompatibilityScreen"::equals).count(),
					"a declined contract does not reopen its prompt every tick at the title");
			fixture.enterWorld(); fixture.tick();
			// Not a silent bounce back to the title for the rest of the launch: the player is told why and may choose.
			assertEquals("KernelCompatibilityScreen", fixture.screen().getClass().getSimpleName());
			assertEquals(List.of("screen:KernelCompatibilityScreen", "save", "screen:TitleScreen", "screen:KernelCompatibilityScreen"),
					fixture.events());
			fixture.answer(true); fixture.tick();
			assertTrue(CompatibilityDecision.check(false), "an explicit Continue in the new world is consent");
			assertEquals(1, CompatibilityFindings.confirmedRequired().size(), "and it never clears the evidence");
		}
	}

	@Test void strictSavesAndStopsThroughMinecraftInsteadOfExitingTheJvm() throws Exception {
		System.setProperty(CompatibilityDecision.PROPERTY, "strict");
		try (Fixture fixture = fixture()) {
			fixture.enterWorld(); loseFeature(); fixture.tick(); fixture.tick();
			assertEquals(List.of("save", "stop"), fixture.events());
			assertTrue(CompatibilityDecision.launchStopRequested(), "the launcher reports the late strict stop as the policy stop");
		}
	}

	@Test void aDeathOrKickReplacingThePromptIsNeitherConsentNorRefusal() throws Exception {
		try (Fixture fixture = fixture()) {
			fixture.enterWorld(); loseFeature(); fixture.tick();
			fixture.setScreen("DeathScreen");
			fixture.tick();
			assertEquals("KernelCompatibilityScreen", fixture.screen().getClass().getSimpleName(), "asked again");
			assertFalse(fixture.events().contains("save"), "the player was not thrown out of the world");
			fixture.answer(true);
			assertEquals("DeathScreen", fixture.screen().getClass().getSimpleName(), "the answer returns to what replaced it");
			assertTrue(CompatibilityDecision.check(false));
		}
	}

	@Test void aRefusalOutsideAWorldKeepsTheScreenThatWasThere() throws Exception {
		try (Fixture fixture = fixture()) {
			fixture.setScreen("DisconnectedScreen");
			loseFeature(); fixture.tick();
			fixture.answer(false);
			assertEquals("DisconnectedScreen", fixture.screen().getClass().getSimpleName(), "a kick reason is not overwritten");
			assertFalse(fixture.events().contains("save"));
			assertFalse(CompatibilityDecision.check(false), "not consent");
		}
	}

	@Test void aContinueCoversOnlyTheFindingsItsScreenListed() throws Exception {
		try (Fixture fixture = fixture()) {
			fixture.enterWorld();
			for (int i = 0; i < 6; i++) {
				CompatibilityFindings.record(new CompatibilityFinding("lost" + i, "demo", "Feature " + i, "test",
						CompatibilityFinding.Confidence.CONFIRMED, true, "not delivered", List.of("observed")));
			}
			fixture.tick();
			String first = fixture.message();
			for (int i = 0; i < 4; i++) assertTrue(first.contains("Feature " + i), first);
			assertFalse(first.contains("Feature 4") || first.contains("Feature 5"), first);
			assertTrue(first.contains(net.forbric.kernel.ui.DialogLang.ofSystem().get("compat.more", 2)), "says more follow: " + first);
			fixture.answer(true);
			assertFalse(CompatibilityDecision.check(false), "two losses were never shown, so they were not accepted");
			fixture.tick();
			String second = fixture.message();
			assertTrue(second.contains("Feature 4") && second.contains("Feature 5"), second);
			assertFalse(second.contains(net.forbric.kernel.ui.DialogLang.ofSystem().get("compat.more", 2)), second);
			fixture.answer(true);
			assertTrue(CompatibilityDecision.check(false));
		}
	}

	@ExpectCaught("confirmation could not be displayed")
	@Test void failedScreenPresentationCannotBeMistakenForConsent() throws Exception {
		try (Fixture fixture = fixture()) {
			fixture.enterWorld(); fixture.gui.getClass().getField("fail").setBoolean(fixture.gui, true);
			loseFeature(); fixture.tick();
			assertEquals(List.of("save", "stop"), fixture.events());
			CompatibilityDecision.queue();
			assertEquals(1, CompatibilityDecision.drain().size(), "not acknowledged on UI failure");
		}
	}

	@Test void aReplacingModCannotDismissTheWarningAndLeaveThePlayerInTheWorld() throws Exception {
		try (Fixture fixture = fixture()) {
			fixture.enterWorld(); loseFeature(); fixture.tick();
			fixture.gui.getClass().getField("current").set(fixture.gui, null);
			fixture.tick();
			assertEquals(List.of("screen:KernelCompatibilityScreen", "screen:KernelCompatibilityScreen"), fixture.events(),
					"the warning comes straight back");
			assertFalse(CompatibilityDecision.check(false), "and being replaced was not consent");
		}
	}

	/** A spawner's call site the upgrade could not prove, recorded on the integrated server thread during play. */
	private static void loseSpawnerInput() {
		CompatibilityFindings.record(new CompatibilityFinding("spawner-finalize-input", "forbric", "Spawner finalization",
				"KernelSpawnerFinalize", CompatibilityFinding.Confidence.CONFIRMED, true,
				"The spawner call site did not supply its ValueInput; Forge finalization was not dispatched.",
				List.of("BaseSpawner.serverTick")));
	}

	@Test void aLossRecordedDuringPlayIsInTheReportsThePromptAndTheModsScreenPointAt() throws Exception {
		Path report = tmp.resolve(".forbric-kernel").resolve("load-report.txt");
		Path machine = report.resolveSibling("compatibility-report.json");
		net.forbric.kernel.boot.KernelLoadReport.setRunDir(tmp);
		try (Fixture fixture = fixture()) {
			fixture.enterWorld(); fixture.tick();
			assertFalse(Files.exists(report), "nothing has failed yet");
			// No catalogue row is "forbric", so the Mods screen can only count this and point at load-report.txt; on
			// a singleplayer client nothing else rewrites that file until the JVM exits.
			loseSpawnerInput(); fixture.tick();
			assertEquals("KernelCompatibilityScreen", fixture.screen().getClass().getSimpleName());
			assertTrue(Files.exists(report), "the file the Mods screen points at exists by the time the prompt is up");
			assertTrue(Files.readString(report).contains("spawner-finalize-input"), Files.readString(report));
			assertTrue(Files.readString(machine).contains("\"confirmedRequired\":1"), Files.readString(machine));
		} finally {
			net.forbric.kernel.boot.KernelLoadReport.setRunDir(null);
		}
	}

	@Test void theSameObservationOnEverySpawnDoesNotRewriteTheReportsEveryTick() throws Exception {
		Path machine = tmp.resolve(".forbric-kernel").resolve("compatibility-report.json");
		net.forbric.kernel.boot.KernelLoadReport.setRunDir(tmp);
		try (Fixture fixture = fixture()) {
			fixture.enterWorld(); loseSpawnerInput(); fixture.tick();
			fixture.answer(true); fixture.tick();
			assertTrue(Files.exists(machine));
			Files.delete(machine);
			for (int spawn = 0; spawn < 3; spawn++) { loseSpawnerInput(); fixture.tick(); }
			assertFalse(Files.exists(machine), "nothing changed, so nothing is written on the render thread");
			CompatibilityFindings.record(new CompatibilityFinding("transfer-component", "forbric", "Item and fluid transfer",
					"KernelTransferInterop", CompatibilityFinding.Confidence.CONFIRMED, false, "a component was skipped",
					List.of("observed")));
			fixture.tick();
			assertTrue(Files.exists(machine), "a real change is written");
		} finally {
			net.forbric.kernel.boot.KernelLoadReport.setRunDir(null);
		}
	}

	@Test void anActiveLoadingOverlayDefersThePromptWithoutLosingIt() throws Exception {
		try (Fixture fixture = fixture()) {
			fixture.gui.getClass().getField("loading").setBoolean(fixture.gui, true);
			loseFeature(); fixture.tick(); assertNull(fixture.screen());
			fixture.gui.getClass().getField("loading").setBoolean(fixture.gui, false);
			fixture.tick(); assertEquals("KernelCompatibilityScreen", fixture.screen().getClass().getSimpleName());
		}
	}

	/**
	 * The launch's decision on a client whose confirmation window could not be shown (issue #57: FCL cannot start its
	 * process): the open losses are handed to this prompt, not accepted.
	 */
	private static void launchCouldNotAsk() throws Exception {
		Class<?> windows = Class.forName("net.forbric.kernel.ui.CompatibilityDecision$Windows");
		Object unshown = java.lang.reflect.Proxy.newProxyInstance(windows.getClassLoader(), new Class<?>[] {windows},
				(proxy, method, args) -> switch (method.getName()) {
					case "confirm" -> net.forbric.kernel.ui.DependencyDialogMain.UNSHOWN;
					case "notice" -> true;
					default -> null;
				});
		var decide = CompatibilityDecision.class.getDeclaredMethod("decide", List.class, CompatibilityDecision.Policy.class,
				boolean.class, boolean.class, net.forbric.kernel.ui.DependencyDialog.Notice.class, windows);
		decide.setAccessible(true);
		assertEquals(true, decide.invoke(null, CompatibilityFindings.confirmedRequired(), CompatibilityDecision.Policy.ASK,
				true, true, net.forbric.kernel.ui.DependencyDialog.Notice.EMPTY, unshown), "the launch carries on to ask here");
	}

	@Test void theLaunchsQuestionIsAskedOnTheTitleInItsOwnWordsAndQuitStopsTheGame() throws Exception {
		try (Fixture fixture = fixture()) {
			fixture.setScreen("TitleScreen");
			loseFeature(); launchCouldNotAsk(); fixture.tick();
			assertEquals("KernelCompatibilityScreen", fixture.screen().getClass().getSimpleName());
			var lang = net.forbric.kernel.ui.DialogLang.ofSystem();
			assertEquals(List.of(lang.get("button.continue"), lang.get("button.quit")), fixture.buttons(),
					"the window's own choice: launch anyway, or quit");
			assertTrue(fixture.message().contains(lang.get("compat.note")), fixture.message());
			fixture.answer(false);
			assertEquals(List.of("screen:KernelCompatibilityScreen", "stop"), fixture.events(),
					"Quit in the window stopped the launch; here it stops the game, and there is no world to save");
			assertTrue(CompatibilityDecision.launchStopRequested(), "reported at the launcher boundary as the policy stop");
		}
	}

	@Test void closingTheLaunchsQuestionIsNotConsent() throws Exception {
		try (Fixture fixture = fixture()) {
			loseFeature(); launchCouldNotAsk(); fixture.tick();
			fixture.loader.loadClass("net.minecraft.client.gui.screens.Screen").getMethod("onClose").invoke(fixture.screen());
			assertTrue(fixture.events().contains("stop"), fixture.events().toString());
			assertFalse(CompatibilityDecision.check(false));
		}
	}

	@Test void continuingAtTheLaunchsQuestionIsTheConsentTheWindowWouldHaveGiven() throws Exception {
		try (Fixture fixture = fixture()) {
			fixture.setScreen("TitleScreen");
			loseFeature(); launchCouldNotAsk(); fixture.tick();
			fixture.answer(true); fixture.tick();
			assertEquals("TitleScreen", fixture.screen().getClass().getSimpleName());
			assertFalse(fixture.events().contains("stop"));
			assertTrue(CompatibilityDecision.check(false), "accepted");
			// A loss found later in play is the ordinary late question again: refusing it returns to the title.
			fixture.enterWorld();
			CompatibilityFindings.record(new CompatibilityFinding("later", "demo", "Trading", "test",
					CompatibilityFinding.Confidence.CONFIRMED, true, "not delivered", List.of("observed")));
			fixture.tick();
			var lang = net.forbric.kernel.ui.DialogLang.ofSystem();
			assertEquals(List.of(lang.get("compat.continuePlaying"), lang.get("compat.returnTitle")), fixture.buttons());
			fixture.answer(false);
			assertFalse(fixture.events().contains("stop"), fixture.events().toString());
			assertTrue(fixture.events().contains("save"));
		}
	}

	/**
	 * A launcher's quick play (a world, a server or a realm opened as soon as the game has loaded) runs before the first
	 * tick the prompt hangs on. While the launch's own question is open it is held -- the player is on the title, where
	 * the question is asked -- and Continue makes exactly that connection, once, after the title is back.
	 */
	@Test void aQuickPlayWaitsForTheLaunchsQuestionAndContinueMakesItsConnectionOnce() throws Exception {
		try (Fixture fixture = fixture()) {
			loseFeature(); launchCouldNotAsk();
			assertTrue(fixture.quickPlay(), "held: the launch's question is open");
			assertEquals(List.of("screen:TitleScreen"), fixture.events(), "the title, and no connection yet");
			fixture.tick();
			assertEquals("KernelCompatibilityScreen", fixture.screen().getClass().getSimpleName());
			fixture.answer(true);
			assertEquals(List.of("screen:TitleScreen", "screen:KernelCompatibilityScreen", "screen:TitleScreen", "connect"),
					fixture.events(), "the title comes back, then the launcher's connection is made");
			fixture.tick(); fixture.tick();
			assertEquals(1, fixture.events().stream().filter("connect"::equals).count(), "once");
			assertTrue(CompatibilityDecision.check(false), "and the Continue was the consent");
		}
	}

	@Test void quittingTheLaunchsQuestionStopsTheGameAndNeverMakesTheHeldConnection() throws Exception {
		try (Fixture fixture = fixture()) {
			loseFeature(); launchCouldNotAsk();
			assertTrue(fixture.quickPlay());
			fixture.tick(); fixture.answer(false); fixture.tick();
			assertEquals(List.of("screen:TitleScreen", "screen:KernelCompatibilityScreen", "stop"), fixture.events(),
					"no world was opened, so there is nothing to save");
			assertTrue(CompatibilityDecision.launchStopRequested());
		}
	}

	@Test void aQuickPlayWaitsUntilEveryPageOfTheLaunchsQuestionIsAnswered() throws Exception {
		try (Fixture fixture = fixture()) {
			// Six: one page of four (KernelCompatibilityPrompts.PAGE), then two.
			for (int i = 0; i < 6; i++) {
				CompatibilityFindings.record(new CompatibilityFinding("lost" + i, "demo", "Feature " + i, "test",
						CompatibilityFinding.Confidence.CONFIRMED, true, "not delivered", List.of("observed")));
			}
			launchCouldNotAsk();
			assertTrue(fixture.quickPlay());
			fixture.tick(); fixture.answer(true);
			assertFalse(fixture.events().contains("connect"), "two of the launch's losses are still unanswered");
			fixture.tick();
			assertEquals("KernelCompatibilityScreen", fixture.screen().getClass().getSimpleName());
			fixture.answer(true);
			assertEquals("connect", fixture.events().getLast());
		}
	}

	/** Nothing the launch asks about: the game's own quick play runs untouched, and a later loss is asked in the world. */
	@Test void aQuickPlayIsNotHeldWithoutAnOpenLaunchQuestion() throws Exception {
		try (Fixture fixture = fixture()) {
			assertFalse(fixture.quickPlay());
			loseFeature();
			assertFalse(fixture.quickPlay(), "a loss nobody handed to the game is not the launch's question");
			assertEquals(List.of(), fixture.events());
		}
	}

	/**
	 * The screen takes its words from {@code DialogLang.ofSystem()}: with no {@code -Dforbric.dialogLanguage}, the
	 * system language decides its title, its message and both buttons. Chinese routine runs are gone (D88b), so this is
	 * where the in-game screen's Chinese is held -- literally, not through the table it is read from, so a zh table
	 * that says English, or a lookup that ignores the locale, turns it red.
	 */
	@Test void theScreenSpeaksTheSystemLanguage() throws Exception {
		String before = System.getProperty(net.forbric.kernel.ui.DialogLang.SWITCH);
		java.util.Locale locale = java.util.Locale.getDefault();
		try {
			System.clearProperty(net.forbric.kernel.ui.DialogLang.SWITCH);
			java.util.Locale.setDefault(java.util.Locale.SIMPLIFIED_CHINESE);
			List<String> zh = shownInAWorld();
			reset();
			java.util.Locale.setDefault(java.util.Locale.ENGLISH);
			List<String> en = shownInAWorld();
			assertEquals(List.of("部分 mod 的必要功能无法运行", "继续游戏", "返回标题界面"), zh.subList(0, 3));
			assertTrue(zh.get(3).startsWith("Forbric 已确认以下必要功能在当前实例中无法运行：")
					&& zh.get(3).contains("Inventory") && zh.get(3).endsWith("详细原因见 Mods 界面和兼容性报告。"), zh.get(3));
			assertEquals(List.of("Required mod features are unavailable", "Continue playing", "Return to title"), en.subList(0, 3));
			assertTrue(en.get(3).startsWith("Forbric confirmed that these required features cannot work in this instance:")
					&& en.get(3).endsWith("Details are available on the Mods screen and in the compatibility report."), en.get(3));
		} finally {
			java.util.Locale.setDefault(locale);
			if (before == null) System.clearProperty(net.forbric.kernel.ui.DialogLang.SWITCH);
			else System.setProperty(net.forbric.kernel.ui.DialogLang.SWITCH, before);
		}
	}

	/** Title, yes, no and message of the screen a confirmed loss puts up in a world. */
	private List<String> shownInAWorld() throws Exception {
		try (Fixture fixture = fixture()) {
			fixture.enterWorld();
			loseFeature(); fixture.tick();
			assertEquals("KernelCompatibilityScreen", fixture.screen().getClass().getSimpleName());
			return List.of(fixture.title(), fixture.buttons().get(0), fixture.buttons().get(1), fixture.message());
		}
	}

	private Fixture fixture() throws Exception {
		Map<String, String> sources = Map.ofEntries(
				Map.entry("net/minecraft/client/Minecraft.java", """
					package net.minecraft.client;
					public class Minecraft {
					 public final net.minecraft.client.gui.Gui gui = new net.minecraft.client.gui.Gui();
					 public net.minecraft.client.multiplayer.ClientLevel level;
					 public static final java.util.List<String> events = new java.util.ArrayList<>();
					 public boolean running = true;
					 public boolean isRunning() { return running; }
					 public void disconnectWithSavingScreen() { events.add("save"); level = null; }
					 public void stop() { events.add("stop"); running = false; }
					}
					"""),
				Map.entry("net/minecraft/client/gui/Gui.java", """
					package net.minecraft.client.gui;
					import net.minecraft.client.gui.screens.*;
					public class Gui {
					 public Screen current; public boolean loading; public boolean fail;
					 public Screen screen() { return current; }
					 public Overlay overlay() { return loading ? new Overlay() : null; }
					 public void setScreen(Screen screen) {
					  if (fail) throw new IllegalStateException("cannot draw");
					  current = screen; net.minecraft.client.Minecraft.events.add("screen:" + (screen == null ? "null" : screen.getClass().getSimpleName()));
					 }
					}
					"""),
				Map.entry("net/minecraft/client/gui/screens/Screen.java", """
					package net.minecraft.client.gui.screens;
					public class Screen {
					 public void onClose() {} protected void init() {}
					 protected void setInitialFocus(net.minecraft.client.gui.components.events.GuiEventListener item) {}
					}
					"""),
				Map.entry("net/minecraft/client/gui/screens/ConfirmScreen.java", """
					package net.minecraft.client.gui.screens;
					import net.minecraft.network.chat.Component;
					import it.unimi.dsi.fastutil.booleans.BooleanConsumer;
					public class ConfirmScreen extends Screen {
					 protected net.minecraft.client.gui.components.Button noButton;
					 private final BooleanConsumer answer;
					 public final Component title, message, yes, no;
					 public ConfirmScreen(BooleanConsumer a, Component title, Component message, Component yes, Component no) { answer=a; this.title=title; this.message=message; this.yes=yes; this.no=no; }
					 public void respond(boolean yes) { answer.accept(yes); }
					}
					"""),
				Map.entry("net/minecraft/client/gui/screens/TitleScreen.java", "package net.minecraft.client.gui.screens; public class TitleScreen extends Screen {}"),
				Map.entry("net/minecraft/client/gui/screens/Overlay.java", "package net.minecraft.client.gui.screens; public class Overlay {}"),
				Map.entry("net/minecraft/client/multiplayer/ClientLevel.java", "package net.minecraft.client.multiplayer; public class ClientLevel {}"),
				Map.entry("net/minecraft/client/gui/components/events/GuiEventListener.java", "package net.minecraft.client.gui.components.events; public interface GuiEventListener {}"),
				Map.entry("net/minecraft/client/gui/components/Button.java", "package net.minecraft.client.gui.components; public class Button implements net.minecraft.client.gui.components.events.GuiEventListener {}"),
				Map.entry("net/minecraft/network/chat/Component.java", "package net.minecraft.network.chat; public interface Component { static MutableComponent literal(String value) { return new MutableComponent(value); } }"),
				Map.entry("net/minecraft/network/chat/MutableComponent.java", "package net.minecraft.network.chat; public class MutableComponent implements Component { public final String text; public MutableComponent(String text) { this.text = text; } }"),
				Map.entry("net/minecraft/client/gui/screens/DeathScreen.java", "package net.minecraft.client.gui.screens; public class DeathScreen extends Screen {}"),
				Map.entry("net/minecraft/client/gui/screens/DisconnectedScreen.java", "package net.minecraft.client.gui.screens; public class DisconnectedScreen extends Screen {}"),
				Map.entry("net/minecraft/client/main/GameConfig.java", """
					package net.minecraft.client.main;
					public class GameConfig {
					 public interface QuickPlayVariant { }
					 public record QuickPlayMultiplayerData(String serverAddress) implements QuickPlayVariant { }
					}
					"""),
				Map.entry("com/mojang/realmsclient/client/RealmsClient.java", "package com.mojang.realmsclient.client; public class RealmsClient {}"),
				Map.entry("net/minecraft/client/quickplay/QuickPlay.java", """
					package net.minecraft.client.quickplay;
					public class QuickPlay {
					 public static void connect(net.minecraft.client.Minecraft minecraft, net.minecraft.client.main.GameConfig.QuickPlayVariant variant,
					   com.mojang.realmsclient.client.RealmsClient realms) {
					  net.minecraft.client.Minecraft.events.add("connect");
					 }
					}
					"""),
				Map.entry("it/unimi/dsi/fastutil/booleans/BooleanConsumer.java", "package it.unimi.dsi.fastutil.booleans; public interface BooleanConsumer { void accept(boolean yes); }"));
		Path classes = tmp.resolve("classes"); Files.createDirectories(classes);
		List<String> args = new ArrayList<>(List.of("-d", classes.toString()));
		for (var entry : sources.entrySet()) {
			Path source = tmp.resolve("src").resolve(entry.getKey());
			Files.createDirectories(source.getParent()); Files.writeString(source, entry.getValue()); args.add(source.toString());
		}
		assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
		Path runtime = Path.of("build/classes/java/runtime").toAbsolutePath();
		TestFixtures.requireFiles(TestFixtures.Fixture.GAME_SIDE, "compiled game side", runtime.resolve("net/forbric/kernel/runtime/KernelCompatibilityPrompts.class"));
		return new Fixture(new URLClassLoader(new URL[] {classes.toUri().toURL(), runtime.toUri().toURL()}, getClass().getClassLoader()));
	}

	private static final class Fixture implements AutoCloseable {
		final URLClassLoader loader; final Class<?> type; final Object minecraft; final Object gui;
		Fixture(URLClassLoader loader) throws Exception {
			this.loader = loader; type = loader.loadClass("net.minecraft.client.Minecraft");
			minecraft = type.getConstructor().newInstance(); gui = type.getField("gui").get(minecraft);
		}
		void tick() throws Exception { loader.loadClass("net.forbric.kernel.runtime.KernelCompatibilityPrompts").getMethod("tick", type).invoke(null, minecraft); }
		/**
		 * What the guard at the head of {@code QuickPlay.connect} asks, for a launcher's {@code --quickPlayMultiplayer}:
		 * true when it took the connection over, so the game's own body does not run now.
		 */
		boolean quickPlay() throws Exception {
			Class<?> variant = loader.loadClass("net.minecraft.client.main.GameConfig$QuickPlayVariant");
			Class<?> realms = loader.loadClass("com.mojang.realmsclient.client.RealmsClient");
			Object multiplayer = loader.loadClass("net.minecraft.client.main.GameConfig$QuickPlayMultiplayerData")
					.getConstructor(String.class).newInstance("localhost");
			return (boolean) loader.loadClass("net.forbric.kernel.runtime.KernelCompatibilityPrompts")
					.getMethod("connectWhenAnswered", type, variant, realms).invoke(null, minecraft, multiplayer, null);
		}
		Object screen() throws Exception { return gui.getClass().getMethod("screen").invoke(gui); }
		void answer(boolean yes) throws Exception { loader.loadClass("net.minecraft.client.gui.screens.ConfirmScreen").getMethod("respond", boolean.class).invoke(screen(), yes); }
		void setScreen(String simpleName) throws Exception {
			gui.getClass().getField("current").set(gui, loader.loadClass("net.minecraft.client.gui.screens." + simpleName).getConstructor().newInstance());
		}
		String message() throws Exception {
			return text("message");
		}
		String title() throws Exception {
			return text("title");
		}
		/** The two buttons' labels, yes then no. */
		List<String> buttons() throws Exception {
			return List.of(text("yes"), text("no"));
		}
		private String text(String field) throws Exception {
			Object component = loader.loadClass("net.minecraft.client.gui.screens.ConfirmScreen").getField(field).get(screen());
			return (String) component.getClass().getField("text").get(component);
		}
		void enterWorld() throws Exception { type.getField("level").set(minecraft, loader.loadClass("net.minecraft.client.multiplayer.ClientLevel").getConstructor().newInstance()); }
		@SuppressWarnings("unchecked") List<String> events() throws Exception { return (List<String>) type.getField("events").get(null); }
		@Override public void close() throws Exception { loader.close(); }
	}
}
