/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

import net.fabricmc.api.EnvType;
import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;
import net.forbric.api.Ecosystem;
import net.forbric.api.ModCatalog;
import net.forbric.kernel.transform.TransformContext;

/**
 * Which class tweakers get merged is decided by the namespace the game runs in, never by which file came first.
 *
 * <p>Native Fabric reads every file against its runtime namespace and refuses one written for another. The merge used
 * to take the first file's header as the namespace and skip every file that disagreed with it, so one mod whose id
 * sorts first and whose widener was written for {@code intermediary} (a 1.21.x build) turned off every
 * {@code official} widener behind it — fabric-api's among them — and the game died in Bootstrap on an access error
 * that named fabric-api.
 */
@ResourceLock("ModCatalog")
class ClassTweakerNamespaceTest {
	private static final TransformContext CTX = new TransformContext(EnvType.SERVER, false, "official");
	private static final String REGISTRIES = "net/minecraft/core/registries/BuiltInRegistries";
	private static final String INTERMEDIARY = "accessWidener v2 intermediary\naccessible class net/minecraft/class_1937\n";
	private static final String OFFICIAL = "accessWidener v2 official\naccessible method " + REGISTRIES
			+ " createContents ()V\n";

	private List<ModCatalog.Entry> previous;

	@BeforeEach
	void fresh() {
		previous = ModCatalog.everything();
		CompatibilityFindings.reset();
		AccessCensus.reset();
	}

	@AfterEach
	void restore() {
		CompatibilityFindings.reset();
		AccessCensus.reset();
		ModCatalog.publish(previous);
	}

	@Test
	void aFileInAnotherNamespaceAheadOfTheRuntimeOnesDoesNotTurnThemOff() {
		ClassTweakerTransformer tweaker = ClassTweakerTransformer.createFrom(List.of(
				new ClassTweakerTransformer.File("a.jar", bytes(INTERMEDIARY)),
				new ClassTweakerTransformer.File("b.jar", bytes(OFFICIAL))), (n, b) -> { });
		assertNotNull(tweaker, "the official file is the one the game runs with");
		assertTrue(tweaker.targets().contains(REGISTRIES), "the official file is merged: " + tweaker.targets());
		assertFalse(tweaker.targets().contains("net/minecraft/class_1937"),
				"the intermediary file is the one left out: " + tweaker.targets());
		assertTrue(createContentsIsPublic(tweaker), "and its widening reaches the class");
	}

	@Test
	void theOutcomeDoesNotDependOnFileOrder() {
		ClassTweakerTransformer tweaker = ClassTweakerTransformer.createFrom(List.of(
				new ClassTweakerTransformer.File("b.jar", bytes(OFFICIAL)),
				new ClassTweakerTransformer.File("a.jar", bytes(INTERMEDIARY))), (n, b) -> { });
		assertNotNull(tweaker);
		assertEquals(java.util.Set.of(REGISTRIES), tweaker.targets());
		assertTrue(createContentsIsPublic(tweaker));
	}

	@Test
	void aLoneFileInAnotherNamespaceIsNotApplied() {
		// Alone it used to become the namespace of the merge: Yarn's names widened in a game that runs Mojang's.
		assertNull(ClassTweakerTransformer.createFrom(List.of(new ClassTweakerTransformer.File("c.jar",
				bytes("accessWidener v2 named\naccessible class net/minecraft/world/World\n"))), (n, b) -> { }));
	}

	@Test
	void theNamespaceIsTheOneTheGameRunsInAndNothingElse() {
		List<ClassTweakerTransformer.File> files = List.of(
				new ClassTweakerTransformer.File("a.jar", bytes(INTERMEDIARY)),
				new ClassTweakerTransformer.File("b.jar", bytes(OFFICIAL)));
		ClassTweakerTransformer intermediary = ClassTweakerTransformer.createFrom(files, (n, b) -> { }, "intermediary");
		assertNotNull(intermediary);
		assertEquals(java.util.Set.of("net/minecraft/class_1937"), intermediary.targets(),
				"a game running in intermediary keeps the intermediary file and leaves out the official one");
		assertEquals("official", net.forbric.kernel.fabric.KernelMappingResolver.RUNTIME_NAMESPACE,
				"premise: this kernel runs Mojang's names");
		assertEquals(java.util.Set.of(REGISTRIES), ClassTweakerTransformer.createFrom(files, (n, b) -> { }).targets(),
				"the two-argument form reads against the runtime namespace");
	}

	@Test
	void theFileLeftOutIsHeldAgainstItsOwnModAndNoOtherOne() {
		ModCatalog.publish(List.of(
				new ModCatalog.Entry(Ecosystem.FABRIC, "early", "Early", "1", "", List.of(), "early.jar", "", ""),
				new ModCatalog.Entry(Ecosystem.FABRIC, "late", "Late", "1", "", List.of(), "late.jar", "", "")));
		ClassTweakerTransformer tweaker = ClassTweakerTransformer.createFrom(List.of(
				new ClassTweakerTransformer.File("early.jar", "early", bytes(INTERMEDIARY)),
				new ClassTweakerTransformer.File("late.jar", "late", bytes(OFFICIAL))), (n, b) -> { });
		assertEquals(java.util.Set.of(REGISTRIES), tweaker.targets());

		List<CompatibilityFinding> findings = CompatibilityFindings.all();
		assertEquals(1, findings.size(), findings.toString());
		CompatibilityFinding finding = findings.getFirst();
		assertEquals("early", finding.modId());
		assertEquals(ClassTweakerTransformer.FOREIGN_NAMESPACE_FINDING, finding.id());
		assertEquals(CompatibilityFinding.Confidence.CONFIRMED, finding.confidence(), "none of the file applies");
		assertFalse(finding.required(), "the rest of the pack runs; the player is not asked to quit over it");
		assertTrue(finding.detail().contains("'intermediary'") && finding.detail().contains("'official'"), finding.detail());
		assertTrue(finding.evidence().contains("jar=early.jar"), finding.evidence().toString());
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());

		List<ModCatalog.Entry> marked = ModCatalog.failures();
		assertEquals(1, marked.size(), marked.toString());
		assertEquals("early", marked.getFirst().modId());
		assertEquals(ModCatalog.Status.DEGRADED, marked.getFirst().status());
	}

	@Test
	void filesInTheRuntimeNamespaceLeaveNoFinding() {
		ClassTweakerTransformer tweaker = ClassTweakerTransformer.createFrom(List.of(
				new ClassTweakerTransformer.File("late.jar", "late", bytes(OFFICIAL)),
				new ClassTweakerTransformer.File("other.jar", "other",
						bytes("classTweaker v1 official\naccessible class net/minecraft/world/level/Level\n"))), (n, b) -> { });
		assertEquals(java.util.Set.of(REGISTRIES, "net/minecraft/world/level/Level"), tweaker.targets());
		assertTrue(CompatibilityFindings.all().isEmpty(), CompatibilityFindings.all().toString());
	}

	private static boolean createContentsIsPublic(ClassTweakerTransformer tweaker) {
		ClassNode node = new ClassNode();
		new ClassReader(tweaker.transform(REGISTRIES.replace('/', '.'), registries(), CTX)).accept(node, 0);
		return node.methods.stream().anyMatch(m -> m.name.equals("createContents") && (m.access & Opcodes.ACC_PUBLIC) != 0);
	}

	private static byte[] registries() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, REGISTRIES, null, "java/lang/Object", null);
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "createContents", "()V", null, null);
		mv.visitCode();
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] bytes(String text) {
		return text.getBytes(StandardCharsets.UTF_8);
	}
}
