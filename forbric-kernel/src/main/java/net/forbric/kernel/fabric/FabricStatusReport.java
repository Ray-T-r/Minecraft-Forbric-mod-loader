/*
 * Copyright 2026 The Forbric Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.forbric.kernel.fabric;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.impl.gui.FabricStatusTree;
import net.fabricmc.loader.impl.gui.FabricStatusTree.FabricStatusTab;
import net.fabricmc.loader.impl.gui.FabricStatusTree.FabricTreeWarningLevel;
import net.fabricmc.loader.impl.launch.FabricLauncher;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;

import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;
import net.forbric.kernel.classloading.ForbricClassLoader;
import net.forbric.kernel.ui.DependencyDialog;
import net.forbric.kernel.ui.StatusTreeText;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Where a Fabric mod's status window goes ({@code FabricGuiEntry.open} / {@code displayError}): the kernel's own
 * channels for telling the player something, instead of Fabric Loader's Swing window.
 *
 * <ol>
 *   <li>The log: a header naming the mod, then every node of the tree at its own level, so a warning the mod raised is a
 *       WARN line and an error an ERROR line, whatever else happens.</li>
 *   <li>The compatibility report and the Mods screen: when the tree holds a warning or an error, the calling mod gets a
 *       confirmed, non-required finding carrying what it said, so its row reads as degraded with the mod's own words
 *       (the mod has just said it is not all there — Kiwi, for one, returns without loading any of its modules). A tree
 *       of information only marks nothing.</li>
 *   <li>A window, where one can be shown: the kernel's dialog process, under the same three guards as every dialog —
 *       the client only, {@code -Dforbric.dependencyDialog=off} keeps it in the log, no display keeps it in the log
 *       ({@link DependencyDialog#noWindow}). The launch waits for it to be closed, as Fabric Loader's does.</li>
 * </ol>
 *
 * <p>Then it returns, as Fabric Loader's window does when it is closed. Nothing here throws to the mod.
 */
public final class FabricStatusReport {
	/** Ends the game for {@code displayError(..., exitAfter=true)}. A test seam; the game's is {@code System.exit}. */
	static volatile IntConsumer exit = System::exit;

	private static final StackWalker FRAMES = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

	private FabricStatusReport() {
	}

	/** One line of the log the report writes: its level and its text. */
	record LogLine(FabricTreeWarningLevel level, String text) {
	}

	/**
	 * The class that opened the window, as far as the stack can say. Past Fabric Loader's window, the kernel and the JDK,
	 * the first frame whose class a selected mod's jar holds ({@link #modOf}) answers: a mod that reaches
	 * {@code open} through code no mod owns — a library on the game's classpath, a lambda the JDK runs, a handler
	 * Mixin merged into a game class (that class is the game's, not the mod's) — is still the mod marked, not the
	 * library or nobody. With no owned frame at all, the first frame past those three answers, so the log can still
	 * name it; it then marks no mod. A mod that calls through another mod's own API is that other mod's frame first,
	 * and that mod is the one marked: the stack cannot tell an API call made on a mod's behalf from one made on its own.
	 */
	public static Class<?> caller() {
		return FRAMES.walk(frames -> {
			Class<?> first = null;
			for (Class<?> type : (Iterable<Class<?>>) frames.<Class<?>>map(StackWalker.StackFrame::getDeclaringClass)
					.filter(FabricStatusReport::outsideTheWindow)::iterator) {
				if (modOf(type) != null) return type;
				if (first == null) first = type;
			}
			return first;
		});
	}

	private static boolean outsideTheWindow(Class<?> type) {
		String name = type.getName();
		return !name.startsWith("net.fabricmc.loader.impl.gui.") && !name.startsWith("net.forbric.kernel.")
				&& !name.startsWith("java.") && !name.startsWith("jdk.") && !name.startsWith("sun.");
	}

	/**
	 * Reports {@code tree}, opened by {@code caller}, and shows it where a window can be shown.
	 *
	 * @param last whether the game ends right after it ({@code displayError} with {@code exitAfter}): the window then
	 *             offers to quit rather than to launch
	 */
	public static void show(FabricStatusTree tree, Class<?> caller, boolean last) {
		try {
			String modId = modOf(caller);
			show(tree, who(caller, modId), modId, last, client());
		} catch (VirtualMachineError fatal) {
			throw fatal;
		} catch (Throwable failed) {
			// The mod asked to tell the player something; failing at that must not fail the mod.
			Caught.warn(failed, "[Forbric/Fabric] could not report a mod's status window; going on as when it is closed");
		}
	}

	/** Ends the game with {@code status}, as {@code displayError(..., exitAfter=true)} asks. */
	public static void exit(int status) {
		ForbricLog.warn("[Forbric/Fabric] a mod's error window asked the game to stop (exit status %d)", status);
		exit.accept(status);
	}

	static void show(FabricStatusTree tree, String who, String modId, boolean last, boolean client) throws Exception {
		for (LogLine line : logLines(tree, who)) emit(line);
		CompatibilityFinding finding = finding(tree, who, modId);
		if (finding != null) CompatibilityFindings.record(finding);
		String noWindow = DependencyDialog.noWindow(client);
		if (noWindow != null) {
			ForbricLog.info("[Forbric/Fabric] %s — the status window \"%s\" is reported in the log only", noWindow, tree.title);
			return;
		}
		DependencyDialog.showStatus(tree, last);
	}

	/** What the log says: a header at the tree's most serious level, then each node at its own. */
	static List<LogLine> logLines(FabricStatusTree tree, String who) {
		List<LogLine> lines = new ArrayList<>();
		lines.add(new LogLine(highest(tree), String.format("[Forbric/Fabric] %s opened Fabric Loader's status window \"%s\": %s",
				who, tree.title, tree.mainText)));
		for (StatusTreeText.Line line : StatusTreeText.lines(tree)) {
			lines.add(new LogLine(line.level(), "[Forbric/Fabric]   " + "  ".repeat(line.depth()) + line.text()));
		}
		return lines;
	}

	/**
	 * The calling mod's finding, or null: none for a caller that is no mod the kernel loaded, and none for a tree that
	 * says nothing worse than information.
	 */
	static CompatibilityFinding finding(FabricStatusTree tree, String who, String modId) {
		FabricTreeWarningLevel level = highest(tree);
		if (modId == null || !level.isAtLeast(FabricTreeWarningLevel.WARN)) return null;
		List<StatusTreeText.Line> messages = StatusTreeText.messages(tree);
		StringBuilder detail = new StringBuilder(tree.title);
		if (!tree.mainText.isBlank()) detail.append(": ").append(tree.mainText.strip());
		int shown = Math.min(messages.size(), 3);
		for (int i = 0; i < shown; i++) detail.append(i == 0 ? " " : " | ").append(messages.get(i).text());
		if (messages.size() > shown) detail.append(" | ...");
		List<String> evidence = new ArrayList<>(List.of("FabricGuiEntry", "caller=" + who, "level=" + level.name()));
		for (StatusTreeText.Line message : messages) evidence.add(message.text());
		return new CompatibilityFinding("fabric-status-window:" + tree.title, modId, "Mod's own error report",
				"FabricGuiEntry", CompatibilityFinding.Confidence.CONFIRMED, false, detail.toString(), evidence);
	}

	/** The most serious level anywhere in the tree: a tab's node carries the highest of everything under it. */
	static FabricTreeWarningLevel highest(FabricStatusTree tree) {
		FabricTreeWarningLevel level = FabricTreeWarningLevel.NONE;
		for (FabricStatusTab tab : tree.tabs) {
			level = FabricTreeWarningLevel.getHighest(level, tab.node.getMaximumWarningLevel());
		}
		return level;
	}

	/** The selected mod whose jar defined {@code caller}, as the game's loader attributes its classes; null if none. */
	static String modOf(Class<?> caller) {
		if (caller == null || !(caller.getClassLoader() instanceof ForbricClassLoader loader)) return null;
		ForbricClassLoader.ModOrigin origin = loader.originOfResource(caller.getName());
		return origin == null ? null : origin.modId();
	}

	private static String who(Class<?> caller, String modId) {
		if (caller == null) return "an unknown caller";
		return modId == null ? caller.getName() : "mod '" + modId + "' (" + caller.getName() + ")";
	}

	private static boolean client() {
		FabricLauncher launcher = FabricLauncherBase.getLauncher();
		return launcher != null && launcher.getEnvironmentType() == EnvType.CLIENT;
	}

	private static void emit(LogLine line) {
		if (line.level() == FabricTreeWarningLevel.ERROR) {
			ForbricLog.error(line.text());
		} else if (line.level() == FabricTreeWarningLevel.WARN) {
			ForbricLog.warn(line.text());
		} else {
			ForbricLog.info(line.text());
		}
	}
}
