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
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * What a mod wants to show the player in Fabric Loader's status window: a title, a line of text, tabs of messages
 * arranged as a tree, and buttons. Pure data; {@link FabricGuiEntry#open} is what shows it.
 *
 * <p>Fabric Loader's own class is the de-facto API a Fabric mod uses to put a loader-style error in front of the
 * player, so mods build these directly: Kiwi constructs one as soon as any of its modules declares a dependency on
 * another module, before it knows whether one is missing, and without this class that whole branch of its main
 * entrypoint was a {@code NoClassDefFoundError}. The public surface is Fabric Loader 0.19's, member for member
 * ({@code FabricLoaderApiSurfaceTest}); the stream form ({@link #writeTo}, the stream constructors) is how the tree
 * reaches the separate process that draws it.
 */
public final class FabricStatusTree {
	public static final String ICON_TYPE_DEFAULT = "";
	public static final String ICON_TYPE_FOLDER = "folder";
	public static final String ICON_TYPE_UNKNOWN_FILE = "file";
	public static final String ICON_TYPE_JAR_FILE = "jar";
	public static final String ICON_TYPE_FABRIC_JAR_FILE = "jar+fabric";
	public static final String ICON_TYPE_FABRIC = "fabric";
	public static final String ICON_TYPE_JSON = "json";
	public static final String ICON_TYPE_FABRIC_JSON = "json+fabric";
	public static final String ICON_TYPE_JAVA_CLASS = "java_class";
	public static final String ICON_TYPE_PACKAGE = "package";
	public static final String ICON_TYPE_JAVA_PACKAGE = "java_package";
	public static final String ICON_TYPE_TICK = "tick";
	public static final String ICON_TYPE_LESSER_CROSS = "lesser_cross";

	public final String title;
	public final String mainText;
	public final List<FabricStatusTab> tabs = new ArrayList<>();
	public final List<FabricStatusButton> buttons = new ArrayList<>();

	public FabricStatusTree(String title, String mainText) {
		this.title = Objects.requireNonNull(title, "null title");
		this.mainText = Objects.requireNonNull(mainText, "null mainText");
	}

	public FabricStatusTree(DataInputStream is) throws IOException {
		title = is.readUTF();
		mainText = is.readUTF();
		for (int i = is.readInt(); i > 0; i--) tabs.add(new FabricStatusTab(is));
		for (int i = is.readInt(); i > 0; i--) buttons.add(new FabricStatusButton(is));
	}

	public void writeTo(DataOutputStream os) throws IOException {
		os.writeUTF(title);
		os.writeUTF(mainText);
		os.writeInt(tabs.size());
		for (FabricStatusTab tab : tabs) tab.writeTo(os);
		os.writeInt(buttons.size());
		for (FabricStatusButton button : buttons) button.writeTo(os);
	}

	public FabricStatusTab addTab(String name) {
		FabricStatusTab tab = new FabricStatusTab(name);
		tabs.add(tab);
		return tab;
	}

	public FabricStatusButton addButton(String text, FabricBasicButtonType type) {
		FabricStatusButton button = new FabricStatusButton(text, type);
		buttons.add(button);
		return button;
	}

	/** How serious a node is. Declared most serious first: {@code ERROR} is higher than {@code WARN}. */
	public enum FabricTreeWarningLevel {
		ERROR,
		WARN,
		INFO,
		NONE;

		public final String lowerCaseName = name().toLowerCase(Locale.ROOT);

		public boolean isHigherThan(FabricTreeWarningLevel other) {
			return ordinal() < other.ordinal();
		}

		public boolean isAtLeast(FabricTreeWarningLevel other) {
			return ordinal() <= other.ordinal();
		}

		public static FabricTreeWarningLevel getHighest(FabricTreeWarningLevel a, FabricTreeWarningLevel b) {
			return a.isHigherThan(b) ? a : b;
		}
	}

	public enum FabricBasicButtonType {
		/** Usable once, then disabled. */
		CLICK_ONCE,
		/** Usable any number of times. */
		CLICK_MANY;
	}

	public static final class FabricStatusButton {
		public final String text;
		public final FabricBasicButtonType type;
		/** Copied to the clipboard when the button is used, if set. */
		public String clipboard;
		/** Whether using the button closes the window. */
		public boolean shouldClose;
		/** Whether using the button lets the launch go on. */
		public boolean shouldContinue;

		public FabricStatusButton(String text, FabricBasicButtonType type) {
			this.text = Objects.requireNonNull(text, "null text");
			this.type = Objects.requireNonNull(type, "null type");
		}

		public FabricStatusButton(DataInputStream is) throws IOException {
			text = is.readUTF();
			type = FabricBasicButtonType.valueOf(is.readUTF());
			shouldClose = is.readBoolean();
			shouldContinue = is.readBoolean();
			if (is.readBoolean()) clipboard = is.readUTF();
		}

		public void writeTo(DataOutputStream os) throws IOException {
			os.writeUTF(text);
			os.writeUTF(type.name());
			os.writeBoolean(shouldClose);
			os.writeBoolean(shouldContinue);
			os.writeBoolean(clipboard != null);
			if (clipboard != null) os.writeUTF(clipboard);
		}

		public FabricStatusButton makeClose() {
			shouldClose = true;
			return this;
		}

		public FabricStatusButton makeContinue() {
			shouldContinue = true;
			return this;
		}

		public FabricStatusButton withClipboard(String clipboard) {
			this.clipboard = clipboard;
			return this;
		}
	}

	public static final class FabricStatusTab {
		public final FabricStatusNode node;
		/** The least serious level this tab shows. */
		public FabricTreeWarningLevel filterLevel = FabricTreeWarningLevel.NONE;

		public FabricStatusTab(String name) {
			node = new FabricStatusNode(null, name);
		}

		public FabricStatusTab(DataInputStream is) throws IOException {
			node = new FabricStatusNode(null, is);
			filterLevel = FabricTreeWarningLevel.valueOf(is.readUTF());
		}

		public void writeTo(DataOutputStream os) throws IOException {
			node.writeTo(os);
			os.writeUTF(filterLevel.name());
		}

		public FabricStatusNode addChild(String name) {
			return node.addChild(name);
		}
	}

	public static final class FabricStatusNode {
		private FabricStatusNode parent;
		public String name;
		/** One of the {@code ICON_TYPE_*} names. */
		public String iconType = ICON_TYPE_DEFAULT;
		private FabricTreeWarningLevel warningLevel = FabricTreeWarningLevel.NONE;
		public boolean expandByDefault;
		/** Extra lines of explanation, or null. */
		public String details;
		public final List<FabricStatusNode> children = new ArrayList<>();

		private FabricStatusNode(FabricStatusNode parent, String name) {
			this.parent = parent;
			this.name = Objects.requireNonNull(name, "null name");
		}

		public FabricStatusNode(FabricStatusNode parent, DataInputStream is) throws IOException {
			this.parent = parent;
			name = is.readUTF();
			iconType = is.readUTF();
			warningLevel = FabricTreeWarningLevel.valueOf(is.readUTF());
			expandByDefault = is.readBoolean();
			if (is.readBoolean()) details = is.readUTF();
			for (int i = is.readInt(); i > 0; i--) children.add(new FabricStatusNode(this, is));
		}

		public void writeTo(DataOutputStream os) throws IOException {
			os.writeUTF(name);
			os.writeUTF(iconType);
			os.writeUTF(warningLevel.name());
			os.writeBoolean(expandByDefault);
			os.writeBoolean(details != null);
			if (details != null) os.writeUTF(details);
			os.writeInt(children.size());
			for (FabricStatusNode child : children) child.writeTo(os);
		}

		public void moveTo(FabricStatusNode newParent) {
			if (parent != null) parent.children.remove(this);
			parent = newParent;
			newParent.children.add(this);
		}

		/** The most serious level of this node and everything under it: setting a level raises every parent's too. */
		public FabricTreeWarningLevel getMaximumWarningLevel() {
			return warningLevel;
		}

		/**
		 * Raises this node, and its parents with it, to {@code level}. A level is never lowered: a node already more
		 * serious keeps what it has (Fabric Loader throws an {@code Error} there; nothing is gained by failing the mod).
		 */
		public void setWarningLevel(FabricTreeWarningLevel level) {
			if (level == null || !level.isHigherThan(warningLevel)) return;
			if (parent != null && level.isHigherThan(parent.warningLevel)) parent.setWarningLevel(level);
			warningLevel = level;
			expandByDefault |= level.isAtLeast(FabricTreeWarningLevel.WARN);
		}

		public void setError() {
			setWarningLevel(FabricTreeWarningLevel.ERROR);
		}

		public void setWarning() {
			setWarningLevel(FabricTreeWarningLevel.WARN);
		}

		public void setInfo() {
			setWarningLevel(FabricTreeWarningLevel.INFO);
		}

		/** A child; a name that starts with a tab goes one level further down, under the last child. */
		private FabricStatusNode addChild(String text) {
			if (text.startsWith("\t")) {
				if (children.isEmpty()) children.add(new FabricStatusNode(this, ""));
				FabricStatusNode last = children.get(children.size() - 1);
				last.expandByDefault = true;
				return last.addChild(text.substring(1));
			}
			FabricStatusNode child = new FabricStatusNode(this, bulletless(text));
			children.add(child);
			return child;
		}

		/** A line written as a list item ({@code "- thing"}) is the item: the tree already draws it as one. */
		private static String bulletless(String text) {
			String trimmed = text.trim();
			return trimmed.length() > 1 && trimmed.startsWith("-") ? trimmed.substring(1).trim() : trimmed;
		}

		/**
		 * A message at {@code level}: its first line is the node, each further line a child of it (a tab at the start of
		 * a line nests it under the line before).
		 */
		public FabricStatusNode addMessage(String message, FabricTreeWarningLevel level) {
			String[] lines = message.split("\n");
			FabricStatusNode node = new FabricStatusNode(this, lines[0]);
			children.add(node);
			node.setWarningLevel(level);
			for (int i = 1; i < lines.length; i++) node.addChild(lines[i]);
			return node;
		}

		/** {@code exception} with its stack, its suppressed exceptions and its causes, as an error. */
		public FabricStatusNode addException(Throwable exception) {
			return addException(this, Collections.newSetFromMap(new IdentityHashMap<>()), exception,
					UnaryOperator.identity(), new StackTraceElement[0]);
		}

		/**
		 * {@link #addException}, without the wrappers that only repeat their cause: an exception with no suppressed ones
		 * whose message is its cause's message, or its cause's {@code toString()} (what {@code new RuntimeException(e)}
		 * makes), is shown as that cause.
		 */
		public FabricStatusNode addCleanedException(Throwable exception) {
			return addException(this, Collections.newSetFromMap(new IdentityHashMap<>()), exception, e -> {
				Throwable shown = e;
				for (Throwable cause = shown.getCause(); cause != null; cause = shown.getCause()) {
					if (shown.getSuppressed().length > 0) break;
					String message = shown.getMessage();
					if (message != null && !message.equals(cause.getMessage()) && !message.equals(cause.toString())) break;
					shown = cause;
				}
				return shown;
			}, new StackTraceElement[0]);
		}

		private static FabricStatusNode addException(FabricStatusNode into, Set<Throwable> seen, Throwable exception,
				UnaryOperator<Throwable> filter, StackTraceElement[] enclosing) {
			if (exception == null || !seen.add(exception)) return into;
			Throwable shown = filter.apply(exception);
			seen.add(shown);
			FabricStatusNode node = into.addMessage(String.valueOf(shown), FabricTreeWarningLevel.ERROR);
			StackTraceElement[] trace = shown.getStackTrace();
			// The frames this trace shares with the one it is nested in are that one's; say how many, as Java does.
			int unique = trace.length;
			for (int i = enclosing.length - 1; unique > 0 && i >= 0 && trace[unique - 1].equals(enclosing[i]); i--) unique--;
			for (int i = 0; i < unique; i++) node.addChild("at " + trace[i]).iconType = ICON_TYPE_JAVA_CLASS;
			if (unique < trace.length) node.addChild("... " + (trace.length - unique) + " more");
			for (Throwable suppressed : shown.getSuppressed()) {
				FabricStatusNode child = addException(node, seen, suppressed, filter, trace);
				if (child != node) {
					child.name += " (suppressed)";
					child.expandByDefault = false;
				}
			}
			addException(node, seen, shown.getCause(), filter, trace);
			return node;
		}

		/** Folds a node with exactly one child into it: names joined with {@code join}, the child's children adopted. */
		public void mergeWithSingleChild(String join) {
			if (children.size() != 1) return;
			FabricStatusNode child = children.remove(0);
			name += join + child.name;
			for (FabricStatusNode grandchild : child.children) {
				grandchild.parent = this;
				children.add(grandchild);
			}
			child.children.clear();
		}

		/** Collapses a chain of single folders under this folder into one {@code a/b/c} node, then does each child. */
		public void mergeSingleChildFilePath(String folderType) {
			if (!iconType.equals(folderType)) return;
			while (children.size() == 1 && children.get(0).iconType.equals(folderType)) mergeWithSingleChild("/");
			children.sort((a, b) -> a.name.compareTo(b.name));
			mergeChildFilePaths(folderType);
		}

		public void mergeChildFilePaths(String folderType) {
			for (FabricStatusNode child : children) child.mergeSingleChildFilePath(folderType);
		}

		/** The node for {@code file} (a {@code /}-separated path) under this one, made with its folders if absent. */
		public FabricStatusNode getFileNode(String file, String folderType, String fileType) {
			FabricStatusNode node = this;
			segments:
			for (String segment : file.split("/")) {
				if (segment.isEmpty()) continue;
				for (FabricStatusNode child : node.children) {
					if (child.name.equals(segment)) {
						node = child;
						continue segments;
					}
				}
				if (node.iconType.equals(ICON_TYPE_DEFAULT)) node.iconType = folderType;
				node = node.addChild(segment);
			}
			node.iconType = fileType;
			return node;
		}
	}
}
