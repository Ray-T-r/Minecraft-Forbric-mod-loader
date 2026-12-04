/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.fabric;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import net.fabricmc.loader.impl.gui.FabricGuiEntry;
import net.fabricmc.loader.impl.gui.FabricStatusTree;
import net.fabricmc.loader.impl.gui.FabricStatusTree.FabricStatusNode;
import net.fabricmc.loader.impl.gui.FabricStatusTree.FabricTreeWarningLevel;
import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;
import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.classloading.DelegationPolicy;
import net.forbric.kernel.classloading.ForbricClassLoader;
import net.forbric.kernel.ui.StatusTreeText;

/**
 * Fabric Loader's status window, as a mod opens it: Kiwi builds a {@link FabricStatusTree} as soon as one of its modules
 * declares a dependency on another module, and opens it when one is missing. The class did not exist, so that whole
 * branch of Kiwi's main entrypoint was a {@code NoClassDefFoundError} — whether or not anything was missing.
 *
 * <p>Here the tree reaches the player through the log, the calling mod's row and (on a client with a display) the
 * kernel's dialog, and then {@code open} returns as Fabric Loader's does once its window is closed. These tests run with
 * {@code -Dforbric.dependencyDialog=off}, which is what every gate passes: no window, the log only.
 */
@ResourceLock("system-properties")
class FabricStatusReportTest {
	private static final String TITLE = "Kiwi error when loading modules";
	private static final String MAIN = "The following modules failed to load because of missing dependencies:";

	private IntConsumer exitBefore;

	@BeforeEach
	void quiet() {
		System.setProperty("forbric.dependencyDialog", "off");
		CompatibilityFindings.reset();
		exitBefore = FabricStatusReport.exit;
	}

	@AfterEach
	void restore() {
		System.clearProperty("forbric.dependencyDialog");
		CompatibilityFindings.reset();
		FabricStatusReport.exit = exitBefore;
	}

	/** What Kiwi.preInit does from offset 484: the tree, one WARN message per module, then open. */
	private static FabricStatusTree kiwiShaped() {
		FabricStatusTree tree = new FabricStatusTree(TITLE, MAIN);
		FabricStatusTree.FabricStatusTab tab = tree.addTab("Errors");
		tab.node.addMessage("statusmod: Module statusmod:a requires the following modules to be enabled: @kiwi:b",
				FabricTreeWarningLevel.WARN);
		tab.node.addMessage("statusmod: Module statusmod:c requires the following modules to be enabled: @kiwi:d",
				FabricTreeWarningLevel.WARN);
		return tree;
	}

	@Test
	void openReportsTheTreeAndReturnsWithNoWindow() throws Exception {
		FabricGuiEntry.open(kiwiShaped());
		// Returned: no exception, nothing blocked. The test class is no mod the kernel loaded, so nothing is marked.
		assertEquals(List.of(), CompatibilityFindings.all());
	}

	@Test
	void everyMessageReachesTheLogAtItsOwnLevel() {
		List<FabricStatusReport.LogLine> lines = FabricStatusReport.logLines(kiwiShaped(), "mod 'statusmod' (Caller)");

		assertEquals(FabricTreeWarningLevel.WARN, lines.get(0).level(), "the header is as serious as the tree");
		assertTrue(lines.get(0).text().contains("mod 'statusmod'") && lines.get(0).text().contains(TITLE)
				&& lines.get(0).text().contains(MAIN), lines.get(0).text());
		List<String> warned = lines.stream().filter(l -> l.level() == FabricTreeWarningLevel.WARN).map(FabricStatusReport.LogLine::text).toList();
		assertTrue(warned.stream().anyMatch(t -> t.endsWith("Module statusmod:a requires the following modules to be enabled: @kiwi:b")), warned.toString());
		assertTrue(warned.stream().anyMatch(t -> t.endsWith("Module statusmod:c requires the following modules to be enabled: @kiwi:d")), warned.toString());
		assertTrue(lines.stream().allMatch(l -> l.text().startsWith("[Forbric/Fabric]")));
	}

	@Test
	void theCallingModIsMarkedWithWhatItSaid() throws Exception {
		FabricStatusReport.show(kiwiShaped(), "mod 'statusmod' (Caller)", "statusmod", false, true);

		CompatibilityFinding finding = CompatibilityFindings.all().getFirst();
		assertEquals("statusmod", finding.modId());
		assertEquals(CompatibilityFinding.Confidence.CONFIRMED, finding.confidence(), "the mod said so itself");
		assertFalse(finding.required(), "a mod's own report degrades it; it is not a loss the launch must approve");
		assertTrue(finding.detail().startsWith(TITLE + ": " + MAIN), finding.detail());
		assertTrue(finding.detail().contains("statusmod:a requires"), finding.detail());
		assertEquals(List.of(), CompatibilityFindings.confirmedRequired());
	}

	@Test
	void informationAloneMarksNothing() throws Exception {
		FabricStatusTree tree = new FabricStatusTree("Welcome", "Thanks for installing");
		tree.addTab("Info").node.addMessage("Nothing is wrong", FabricTreeWarningLevel.INFO);
		FabricStatusReport.show(tree, "mod 'statusmod' (Caller)", "statusmod", false, true);
		assertEquals(List.of(), CompatibilityFindings.all());
	}

	/** The caller is found on the stack and attributed as the game's loader attributes its classes: by its jar. */
	@Test
	void theCallerIsTheModWhoseJarDefinedIt(@TempDir Path dir) throws Exception {
		Path jar = dir.resolve("statusmod.jar");
		try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
			out.putNextEntry(new JarEntry("statusprobe/Caller.class"));
			out.write(callerOfOpen());
			out.closeEntry();
		}
		try (ForbricClassLoader loader = new ForbricClassLoader(new URL[] { jar.toUri().toURL() }, getClass().getClassLoader())) {
			loader.setModOrigins(List.of(new DiscoveredMod(Ecosystem.FABRIC, "statusmod", "1", "statusmod", List.of(),
					List.of(), null, jar.toString())));
			Class<?> caller = loader.loadClass("statusprobe.Caller");
			assertSame(loader, caller.getClassLoader());
			Method run = caller.getMethod("run", FabricStatusTree.class);
			run.invoke(null, kiwiShaped());
		}
		CompatibilityFinding finding = CompatibilityFindings.all().getFirst();
		assertEquals("statusmod", finding.modId());
		assertTrue(finding.evidence().contains("caller=mod 'statusmod' (statusprobe.Caller)"), finding.evidence().toString());
	}

	/**
	 * A mod that reaches {@code open} through code no mod owns (here a relay class in a jar no selected mod is) is still
	 * the mod marked: the first frame a mod's jar holds answers, not the first frame past the kernel.
	 */
	@Test
	void theCallerIsTheModEvenThroughCodeNoModOwns(@TempDir Path dir) throws Exception {
		Path modJar = dir.resolve("statusmod.jar");
		try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(modJar))) {
			out.putNextEntry(new JarEntry("statusprobe/Caller.class"));
			out.write(callerThrough("statusprobe/Caller", "statuslib/Relay"));
			out.closeEntry();
		}
		Path libJar = dir.resolve("library.jar");
		try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(libJar))) {
			out.putNextEntry(new JarEntry("statuslib/Relay.class"));
			out.write(callerThrough("statuslib/Relay", "net/fabricmc/loader/impl/gui/FabricGuiEntry"));
			out.closeEntry();
		}
		try (ForbricClassLoader loader = new ForbricClassLoader(new URL[] { modJar.toUri().toURL(), libJar.toUri().toURL() },
				getClass().getClassLoader())) {
			loader.setModOrigins(List.of(new DiscoveredMod(Ecosystem.FABRIC, "statusmod", "1", "statusmod", List.of(),
					List.of(), null, modJar.toString())));
			loader.loadClass("statusprobe.Caller").getMethod("run", FabricStatusTree.class).invoke(null, kiwiShaped());
		}
		CompatibilityFinding finding = CompatibilityFindings.all().getFirst();
		assertEquals("statusmod", finding.modId());
		assertTrue(finding.evidence().contains("caller=mod 'statusmod' (statusprobe.Caller)"), finding.evidence().toString());
	}

	/** Fabric Loader adds its Exit button before the caller's customiser runs, so the caller's buttons come after it. */
	@Test
	void displayErrorPutsExitBeforeTheCallersButtons() {
		FabricStatusReport.exit = code -> { };
		List<String> seenByCustomiser = new ArrayList<>();
		FabricStatusTree[] built = new FabricStatusTree[1];
		FabricGuiEntry.displayError("Something broke", null, tree -> {
			tree.buttons.forEach(b -> seenByCustomiser.add(b.text));
			tree.addButton("Copy", FabricStatusTree.FabricBasicButtonType.CLICK_MANY);
			built[0] = tree;
		}, false);
		assertEquals(List.of("Exit"), seenByCustomiser);
		assertEquals(List.of("Exit", "Copy"), built[0].buttons.stream().map(b -> b.text).toList());
	}

	@Test
	void displayErrorWithExitAfterEndsTheGameAsFabricDoes() {
		List<Integer> exits = new ArrayList<>();
		FabricStatusReport.exit = exits::add;
		FabricGuiEntry.displayError("Something broke", new IllegalStateException("boom"), true);
		assertEquals(List.of(1), exits);
		FabricGuiEntry.displayError("Something else broke", null, false);
		assertEquals(List.of(1), exits, "without exitAfter the game goes on");
	}

	@Test
	void theTreeSurvivesTheStreamToTheWindowsProcess() throws Exception {
		FabricStatusTree tree = kiwiShaped();
		tree.tabs.getFirst().node.children.getFirst().details = "line one\nline two";
		tree.addButton("Copy", FabricStatusTree.FabricBasicButtonType.CLICK_MANY).withClipboard("copied").makeClose();
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		tree.writeTo(new DataOutputStream(bytes));

		FabricStatusTree read = new FabricStatusTree(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));

		assertEquals(StatusTreeText.text(tree), StatusTreeText.text(read));
		assertEquals(TITLE, read.title);
		assertEquals("copied", read.buttons.getFirst().clipboard);
		assertTrue(read.buttons.getFirst().shouldClose);
		assertEquals(FabricTreeWarningLevel.WARN, read.tabs.getFirst().node.getMaximumWarningLevel());
	}

	@Test
	void aLevelRaisesEveryParentAndIsNeverLowered() {
		FabricStatusTree tree = new FabricStatusTree("t", "m");
		FabricStatusNode child = tree.addTab("tab").addChild("child");
		FabricStatusNode leaf = child.addMessage("leaf", FabricTreeWarningLevel.INFO);
		leaf.setError();
		assertEquals(FabricTreeWarningLevel.ERROR, tree.tabs.getFirst().node.getMaximumWarningLevel());
		assertEquals(FabricTreeWarningLevel.ERROR, child.getMaximumWarningLevel());
		assertTrue(child.expandByDefault, "a parent of an error opens by default");
		leaf.setInfo();
		assertEquals(FabricTreeWarningLevel.ERROR, leaf.getMaximumWarningLevel());
		assertTrue(FabricTreeWarningLevel.ERROR.isHigherThan(FabricTreeWarningLevel.WARN));
		assertTrue(FabricTreeWarningLevel.WARN.isAtLeast(FabricTreeWarningLevel.WARN));
		assertEquals(FabricTreeWarningLevel.ERROR, FabricTreeWarningLevel.getHighest(FabricTreeWarningLevel.INFO, FabricTreeWarningLevel.ERROR));
	}

	@Test
	void aMessageOfSeveralLinesIsANodeWithTheRestUnderIt() {
		FabricStatusTree tree = new FabricStatusTree("t", "m");
		FabricStatusNode message = tree.addTab("tab").node.addMessage("first\n- second\n\tnested", FabricTreeWarningLevel.WARN);
		assertEquals("first", message.name);
		assertEquals("second", message.children.getFirst().name);
		assertEquals("nested", message.children.getFirst().children.getFirst().name);
	}

	@Test
	void aCleanedExceptionDropsTheWrapperThatOnlyRepeatsItsCause() {
		IllegalStateException cause = new IllegalStateException("the real problem");
		RuntimeException wrapper = new RuntimeException(cause);
		FabricStatusTree tree = new FabricStatusTree("t", "m");
		FabricStatusNode cleaned = tree.addTab("tab").node.addCleanedException(wrapper);
		assertEquals(cause.toString(), cleaned.name);
		assertEquals(FabricTreeWarningLevel.ERROR, cleaned.getMaximumWarningLevel());
		FabricStatusNode whole = tree.addTab("raw").node.addException(wrapper);
		assertEquals(wrapper.toString(), whole.name);
		assertTrue(whole.children.stream().anyMatch(n -> n.name.equals(cause.toString())), "the cause under it");
	}

	@Test
	void theWindowIsPinnedAndWithheldWithTheOtherInternals() {
		for (Class<?> type : List.of(FabricGuiEntry.class, FabricStatusTree.class, FabricStatusTree.FabricStatusTab.class,
				FabricStatusNode.class, FabricTreeWarningLevel.class, FabricStatusTree.FabricStatusButton.class,
				FabricStatusTree.FabricBasicButtonType.class)) {
			assertTrue(DelegationPolicy.alwaysParent(type.getName()), type.getName());
		}
	}

	/** {@code owner.run(FabricStatusTree)}: {@code target.open(tree)} (target is FabricGuiEntry or another {@code run}). */
	private static byte[] callerThrough(String owner, String target) {
		boolean gui = target.equals("net/fabricmc/loader/impl/gui/FabricGuiEntry");
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, owner, null, "java/lang/Object", null);
		MethodVisitor run = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run",
				"(Lnet/fabricmc/loader/impl/gui/FabricStatusTree;)V", null, new String[] { "java/lang/Exception" });
		run.visitCode();
		run.visitVarInsn(Opcodes.ALOAD, 0);
		run.visitMethodInsn(Opcodes.INVOKESTATIC, target, gui ? "open" : "run",
				"(Lnet/fabricmc/loader/impl/gui/FabricStatusTree;)V", false);
		run.visitInsn(Opcodes.RETURN);
		run.visitMaxs(0, 0);
		run.visitEnd();
		writer.visitEnd();
		return writer.toByteArray();
	}

	/** {@code statusprobe.Caller.run(FabricStatusTree)}: {@code FabricGuiEntry.open(tree)}, as a mod's code calls it. */
	private static byte[] callerOfOpen() {
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "statusprobe/Caller", null, "java/lang/Object", null);
		MethodVisitor run = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run",
				"(Lnet/fabricmc/loader/impl/gui/FabricStatusTree;)V", null, new String[] { "java/lang/Exception" });
		run.visitCode();
		run.visitVarInsn(Opcodes.ALOAD, 0);
		run.visitMethodInsn(Opcodes.INVOKESTATIC, "net/fabricmc/loader/impl/gui/FabricGuiEntry", "open",
				"(Lnet/fabricmc/loader/impl/gui/FabricStatusTree;)V", false);
		run.visitInsn(Opcodes.RETURN);
		run.visitMaxs(0, 0);
		run.visitEnd();
		writer.visitEnd();
		return writer.toByteArray();
	}
}
