/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.ui;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import javax.swing.JOptionPane;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.fabricmc.loader.impl.gui.FabricStatusTree;
import net.fabricmc.loader.impl.gui.FabricStatusTree.FabricTreeWarningLevel;

/**
 * A Fabric mod's status window ({@code FabricGuiEntry.open}) in the kernel's dialog process: the tree reaches the
 * child, the window says what the mod said, and nothing about it can stop the launch.
 */
class StatusWindowTest {
	private static FabricStatusTree tree(int messages) {
		FabricStatusTree tree = new FabricStatusTree("Kiwi error when loading modules",
				"The following modules failed to load because of missing dependencies:");
		FabricStatusTree.FabricStatusTab tab = tree.addTab("Errors");
		for (int i = 0; i < messages; i++) {
			tab.node.addMessage("mod" + i + ": Module mod" + i + ":a requires @kiwi:b", FabricTreeWarningLevel.WARN);
		}
		return tree;
	}

	/** The real child, the real fork: started with no display it reads the tree, cannot draw, and lets the launch go on. */
	@Test
	void forkedWithNoDisplayTheWindowIsReadAndTheLaunchGoesOn(@TempDir Path dir) throws Exception {
		Path caught = dir.resolve("caught.tsv");
		List<String> noDisplay = List.of("-Djava.awt.headless=true", "-Dforbric.caught.file=" + caught);
		assertEquals(DependencyDialogMain.CONTINUE, DependencyDialog.askStatus(tree(40), false, noDisplay));
		assertEquals(DependencyDialogMain.CONTINUE, DependencyDialog.askStatus(tree(1), true, noDisplay));
		assertFalse(Files.exists(caught) && !Files.readString(caught).isBlank(),
				() -> "a child that could not draw reported failures:\n" + caught);
	}

	@Test
	void theWindowSaysWhatTheModSaidAndCapsTheList() {
		List<String> blocks = DependencyDialogMain.statusBlocks(DialogLang.EN, tree(DependencyDialogMain.SUMMARY_BULLETS + 2));
		assertEquals("The following modules failed to load because of missing dependencies:", blocks.get(0));
		assertTrue(blocks.get(1).contains("mod0: Module mod0:a requires @kiwi:b"), blocks.get(1));
		assertFalse(blocks.get(1).contains("mod" + DependencyDialogMain.SUMMARY_BULLETS + ":"), "the rest is in the details");
		assertTrue(blocks.get(1).contains(DialogLang.EN.get("summary.more", 2)), blocks.get(1));
		String details = StatusTreeText.text(tree(DependencyDialogMain.SUMMARY_BULLETS + 2));
		assertTrue(details.contains("mod" + (DependencyDialogMain.SUMMARY_BULLETS + 1) + ": Module"), details);
		assertTrue(details.contains("(warn)"), details);
	}

	/** One button, which closes it: launch, or quit when the game ends after it; a warning looks like one. */
	@Test
	void oneButtonClosesItAndSaysWhatComesNext() {
		for (DialogLang lang : DialogLang.all()) {
			JOptionPane going = DependencyDialogMain.statusPane(lang, tree(1), new javax.swing.JLabel("x"), false);
			assertArrayEquals(new Object[] { lang.get("button.continue") }, going.getOptions(), lang.tag());
			assertEquals(JOptionPane.WARNING_MESSAGE, going.getMessageType());
			JOptionPane ending = DependencyDialogMain.statusPane(lang, tree(1), new javax.swing.JLabel("x"), true);
			assertArrayEquals(new Object[] { lang.get("button.quit") }, ending.getOptions(), lang.tag());
		}
		assertEquals(JOptionPane.INFORMATION_MESSAGE,
				DependencyDialogMain.statusPane(DialogLang.EN, tree(0), new javax.swing.JLabel("x"), false).getMessageType());
	}
}
