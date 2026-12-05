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

package net.forbric.kernel.ui;

import java.util.ArrayList;
import java.util.List;

import net.fabricmc.loader.impl.gui.FabricStatusTree;
import net.fabricmc.loader.impl.gui.FabricStatusTree.FabricStatusNode;
import net.fabricmc.loader.impl.gui.FabricStatusTree.FabricStatusTab;
import net.fabricmc.loader.impl.gui.FabricStatusTree.FabricTreeWarningLevel;

/**
 * A mod's {@link FabricStatusTree} as lines of text: one reading for the log and the details of the window that shows
 * it, so the two cannot say different things.
 */
public final class StatusTreeText {
	/** One node, {@code depth} levels under its tab (the tab itself is depth 0), at its own warning level. */
	public record Line(int depth, String text, FabricTreeWarningLevel level) {
		/** Whether the node is a warning or an error, the levels the player has to read. */
		public boolean serious() {
			return level.isAtLeast(FabricTreeWarningLevel.WARN);
		}
	}

	private StatusTreeText() {
	}

	/**
	 * Every node of every tab, depth first, in the order the mod added them; a node's {@code details} as lines under it.
	 * The tab's own filter is not applied: the log and the details are the whole of it.
	 */
	public static List<Line> lines(FabricStatusTree tree) {
		List<Line> lines = new ArrayList<>();
		for (FabricStatusTab tab : tree.tabs) add(tab.node, 0, lines);
		return lines;
	}

	/** The top-level messages of every tab: what the mod put directly under a tab, which is what it says. */
	public static List<Line> messages(FabricStatusTree tree) {
		List<Line> messages = new ArrayList<>();
		for (FabricStatusTab tab : tree.tabs) {
			for (FabricStatusNode node : tab.node.children) messages.add(line(node, 1));
		}
		return messages;
	}

	/** {@link #lines} indented two spaces a level, a warning or error marked with its level. */
	public static String text(FabricStatusTree tree) {
		StringBuilder text = new StringBuilder();
		for (Line line : lines(tree)) {
			text.append("  ".repeat(line.depth())).append(line.text());
			if (line.serious()) text.append("  (").append(line.level().lowerCaseName).append(')');
			text.append('\n');
		}
		return text.toString();
	}

	private static void add(FabricStatusNode node, int depth, List<Line> lines) {
		lines.add(line(node, depth));
		if (node.details != null) {
			for (String detail : node.details.split("\n")) {
				lines.add(new Line(depth + 1, detail, FabricTreeWarningLevel.NONE));
			}
		}
		for (FabricStatusNode child : node.children) add(child, depth + 1, lines);
	}

	private static Line line(FabricStatusNode node, int depth) {
		return new Line(depth, node.name == null ? "" : node.name, node.getMaximumWarningLevel());
	}
}
