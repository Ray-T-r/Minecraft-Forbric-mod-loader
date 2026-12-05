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

package net.fabricmc.loader.impl.gui;

import java.io.DataInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.function.Consumer;

import net.fabricmc.loader.impl.gui.FabricStatusTree.FabricBasicButtonType;
import net.fabricmc.loader.impl.gui.FabricStatusTree.FabricStatusTab;
import net.fabricmc.loader.impl.gui.FabricStatusTree.FabricTreeWarningLevel;

import net.forbric.kernel.fabric.FabricStatusReport;
import net.forbric.kernel.ui.DependencyDialogMain;
import net.forbric.kernel.util.ForbricBranding;
import net.forbric.kernel.util.ForbricLog;

/**
 * Fabric Loader's status window, as a mod opens it: {@link #open} a {@link FabricStatusTree} the mod built, or
 * {@link #displayError} an exception.
 *
 * <p>Under Fabric this draws Fabric Loader's own Swing window and returns when the player closes it. Here the tree goes
 * where the kernel puts everything a player has to be told ({@link FabricStatusReport}): every message into the log at
 * its own level, the calling mod marked on the Mods screen and in the compatibility report with what it said, and —
 * on a client that can show one, unless {@code -Dforbric.dependencyDialog=off} — the kernel's dialog window, in a
 * process of its own like every other. Then it returns, as Fabric Loader's does once the window is closed. It never
 * throws: telling the player about a problem must not become a second one. That is a deliberate difference: on a
 * server, or with no display, Fabric Loader's forked window fails and {@code open} throws an {@code IOException}
 * (Kiwi then stops the launch); here the tree is logged, the mod is marked, and the launch goes on.
 *
 * <p>The mod marked is the first class on the stack, past this window, the kernel and the JDK, that a selected mod's
 * jar holds ({@link FabricStatusReport#caller}).
 */
public final class FabricGuiEntry {
	public FabricGuiEntry() {
	}

	/** Shows {@code tree} and returns once it has been shown (closed, on a client with a window). */
	public static void open(FabricStatusTree tree) throws Exception {
		FabricStatusReport.show(tree, FabricStatusReport.caller(), false);
	}

	/** The window's own process, as Fabric Loader starts it: the tree on standard input. Exits when it is closed. */
	public static void main(String[] args) throws Exception {
		FabricStatusTree tree;
		try (DataInputStream in = new DataInputStream(System.in)) {
			tree = new FabricStatusTree(in);
		}
		DependencyDialogMain.showStatusAndExit(tree, false);
	}

	/** Logs {@code exception} as a critical error, then {@link #displayError} it. */
	public static void displayCriticalError(Throwable exception, boolean exitAfter) {
		ForbricLog.error("[Forbric/Fabric] A critical error occurred", exception);
		displayError("Failed to launch!", exception, exitAfter);
	}

	/** {@link #displayError(String, Throwable, Consumer, boolean)} with a button that copies the error. */
	public static void displayError(String mainText, Throwable exception, boolean exitAfter) {
		displayError(mainText, exception, tree -> {
			StringWriter error = new StringWriter().append(mainText);
			if (exception != null) {
				error.append(System.lineSeparator());
				exception.printStackTrace(new PrintWriter(error));
			}
			tree.addButton("Copy error", FabricBasicButtonType.CLICK_MANY).withClipboard(error.toString());
		}, exitAfter);
	}

	/**
	 * Shows {@code mainText} and {@code exception} in a status window, after {@code treeCustomiser} has added what the
	 * caller wants to it; with {@code exitAfter}, the game then exits with status 1, as under Fabric.
	 */
	public static void displayError(String mainText, Throwable exception, Consumer<FabricStatusTree> treeCustomiser,
			boolean exitAfter) {
		String version = ForbricBranding.version();
		FabricStatusTree tree = new FabricStatusTree(version == null ? "Forbric" : "Forbric " + version, mainText);
		FabricStatusTab crash = tree.addTab("Crash");
		if (exception != null) {
			crash.node.addCleanedException(exception);
		} else {
			crash.node.addMessage("No further details available", FabricTreeWarningLevel.NONE);
		}
		// Fabric Loader's order: its Exit button first, then whatever the caller adds.
		tree.addButton("Exit", FabricBasicButtonType.CLICK_ONCE).makeClose();
		treeCustomiser.accept(tree);
		FabricStatusReport.show(tree, FabricStatusReport.caller(), exitAfter);
		if (exitAfter) FabricStatusReport.exit(1);
	}
}
