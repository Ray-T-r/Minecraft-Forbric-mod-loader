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

package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;
import net.forbric.api.Ecosystem;
import net.forbric.api.ModCatalog;
import net.forbric.kernel.ExpectCaught;
import net.forbric.kernel.util.Caught;

/** Dangling Forge-family references: found, resolved against the carrier / the jar itself, scoped, suspected, and marked once observed. */
@org.junit.jupiter.api.parallel.ResourceLock("ModCatalog")
class AbiLinkAuditTest {
	private static final String GONE = "net/neoforged/neoforge/event/Gone";
	private static final String PRESENT = "net/neoforged/neoforge/event/Present";
	private static final String LOADING = "net/neoforged/fml/loading/moddiscovery/ModsFolderLocator";
	private static final String CONFIG_SPEC = "net/minecraftforge/common/ForgeConfigSpec";
	private List<ModCatalog.Entry> previous;

	@AfterEach
	void forget() {
		AbiLinkAudit.reset();
		CompatibilityFindings.reset();
		System.clearProperty(AbiLinkAudit.SWITCH);
		if (previous != null) ModCatalog.publish(previous);
	}

	/** Two mods from mod.jar and one from another jar. */
	private void publishRowsOfModJar() {
		previous = ModCatalog.everything();
		ModCatalog.publish(List.of(
				new ModCatalog.Entry(Ecosystem.NEOFORGE, "one", "One", "1", "", List.of(), "mod.jar", "", ""),
				new ModCatalog.Entry(Ecosystem.NEOFORGE, "two", "Two", "1", "", List.of(), "mod.jar", "", ""),
				new ModCatalog.Entry(Ecosystem.FABRIC, "other", "Other", "1", "", List.of(), "other.jar", "", "")));
	}

	@Test
	void aClassNamingAForgeFamilyClassNoJarCarriesIsAFinding(@TempDir Path dir) throws Exception {
		Path mod = jar(dir.resolve("mod.jar"), "a/b/Uses", caller("a/b/Uses", GONE));
		Path carrier = jar(dir.resolve("carrier.jar"), PRESENT, empty(PRESENT));
		List<AbiLinkAudit.Finding> findings = AbiLinkAudit.audit(List.of(mod), AbiLinkAudit.classesOf(List.of(carrier, mod)));
		assertEquals(1, findings.size());
		assertEquals("mod.jar", findings.get(0).jar());
		assertEquals("NeoForge", findings.get(0).family());
		assertEquals(List.of(GONE), findings.get(0).missing());
	}

	@Test
	void aClassTheCarrierHasIsNotAFinding(@TempDir Path dir) throws Exception {
		Path mod = jar(dir.resolve("mod.jar"), "a/b/Uses", caller("a/b/Uses", PRESENT));
		Path carrier = jar(dir.resolve("carrier.jar"), PRESENT, empty(PRESENT));
		assertTrue(AbiLinkAudit.audit(List.of(mod), AbiLinkAudit.classesOf(List.of(carrier, mod))).isEmpty());
	}

	@Test
	void aClassTheJarShipsItselfIsNotAFinding(@TempDir Path dir) throws Exception {
		Path mod = dir.resolve("port.jar");
		try (OutputStream out = Files.newOutputStream(mod); ZipOutputStream zip = new ZipOutputStream(out)) {
			put(zip, "a/b/Uses", caller("a/b/Uses", "net/minecraftforge/common/ForgeConfigSpec"));
			put(zip, "net/minecraftforge/common/ForgeConfigSpec", empty("net/minecraftforge/common/ForgeConfigSpec"));
		}
		assertTrue(AbiLinkAudit.audit(List.of(mod), AbiLinkAudit.classesOf(List.of(mod))).isEmpty(),
				"a Fabric port of a Forge library ships the classes its dependants name");
	}

	/**
	 * A universal jar's MinecraftForge half is set aside, so its {@code net.minecraftforge.*} references never link and
	 * are not judged (collective, doubledoors and nutritiousmilk read DEGRADED without this). Its NeoForge references
	 * still are, and a jar without a MinecraftForge half is still judged for the MinecraftForge root where a port layer
	 * here provides the package.
	 */
	@Test
	void aSetAsideMinecraftForgeHalfIsNotJudgedForMinecraftForgeReferences(@TempDir Path dir) throws Exception {
		String forge = "net/minecraftforge/common/MinecraftForge";
		Path universal = dir.resolve("universal.jar");
		try (OutputStream out = Files.newOutputStream(universal); ZipOutputStream zip = new ZipOutputStream(out)) {
			put(zip, "a/b/ForgeHalf", caller("a/b/ForgeHalf", forge));
			put(zip, "a/b/NeoHalf", caller("a/b/NeoHalf", GONE));
		}
		Path single = jar(dir.resolve("single.jar"), "c/d/Uses", caller("c/d/Uses", forge));
		Path port = jar(dir.resolve("port.jar"), CONFIG_SPEC, empty(CONFIG_SPEC));
		Set<String> present = AbiLinkAudit.classesOf(List.of(universal, single, port));

		List<AbiLinkAudit.Finding> findings = AbiLinkAudit.audit(List.of(universal, single), present,
				jar -> jar.equals(universal));
		assertEquals(2, findings.size(), findings.toString());
		assertEquals("universal.jar", findings.get(0).jar());
		assertEquals(List.of(GONE), findings.get(0).missing(), "the NeoForge half is still judged");
		assertEquals("single.jar", findings.get(1).jar());
		assertEquals(List.of(forge), findings.get(1).missing(), "a jar with no MinecraftForge half still is");
	}

	/**
	 * MinecraftForge is not carried here at all, so a {@code net.minecraftforge.*} name whose package nothing in this
	 * instance provides is a platform that is absent, not a version that is wrong: a multi-platform library's Forge
	 * branch (mixinconstraints' {@code ForgeAbstractionsImpl}, reached only behind a class-exists check) and a mod's
	 * dead MinecraftForge branch (CrashAssistant's {@code ExitVMBypass}) are not findings.
	 */
	@Test
	void aMinecraftForgeNameWhosePackageNothingHereProvidesIsNotAFinding(@TempDir Path dir) throws Exception {
		Path library = jar(dir.resolve("library.jar"), "c/d/ForgeAbstractionsImpl",
				caller("c/d/ForgeAbstractionsImpl", "net/minecraftforge/forgespi/language/IModFileInfo"));
		Path carrier = jar(dir.resolve("carrier.jar"), PRESENT, empty(PRESENT));
		assertEquals(List.of(), AbiLinkAudit.audit(List.of(library), AbiLinkAudit.classesOf(List.of(carrier, library))));
	}

	/** A port layer that ships part of a MinecraftForge package and lacks a class its dependant names is still dangling. */
	@Test
	void aPortLayerMissingAClassOfAPackageItShipsIsStillAFinding(@TempDir Path dir) throws Exception {
		String lacking = "net/minecraftforge/common/ForgeHooks";
		Path port = jar(dir.resolve("port.jar"), CONFIG_SPEC, empty(CONFIG_SPEC));
		Path mod = jar(dir.resolve("mod.jar"), "a/b/Uses", caller("a/b/Uses", lacking));
		List<AbiLinkAudit.Finding> findings = AbiLinkAudit.audit(List.of(port, mod), AbiLinkAudit.classesOf(List.of(port, mod)));
		assertEquals(1, findings.size(), findings.toString());
		assertEquals("mod.jar", findings.get(0).jar());
		assertEquals(List.of(lacking), findings.get(0).missing());
	}

	@Test
	void theLoadingLayerTheKernelReplacesIsOutOfScope(@TempDir Path dir) throws Exception {
		Path mod = jar(dir.resolve("mod.jar"), "a/b/Uses", caller("a/b/Uses", LOADING));
		assertTrue(AbiLinkAudit.audit(List.of(mod), AbiLinkAudit.classesOf(List.of(mod))).isEmpty(),
				"CustomSkinLoader's fml/loading references are not a wrong-Forge compile");
		assertTrue(AbiLinkAudit.inScope("net/neoforged/neoforge/common/NeoForge"));
		assertTrue(AbiLinkAudit.inScope("net/minecraftforge/fml/common/Mod"));
		assertTrue(!AbiLinkAudit.inScope("net/minecraftforge/fml/relauncher/Side"));
		assertTrue(!AbiLinkAudit.inScope("net/minecraft/world/level/Level"), "vanilla is not judged");
	}

	@Test
	void anArrayOfAForgeFamilyClassIsResolvedToItsElement() throws Exception {
		Set<String> named = AbiLinkAudit.namedClasses(arrayUser("a/b/Arrays", GONE));
		assertTrue(named.contains(GONE), named.toString());
	}

	/**
	 * A name in the constant pool is not a call that failed: the class is absent on native NeoForge too, and the code
	 * naming it may be a branch for another game version that never runs (CrashAssistant's), or datagen. The report
	 * marks no row; it records one suspicion per row of the jar, which the load report shows as a note.
	 */
	@Test
	void aStaticReferenceAloneMarksNoModAndIsOnlySuspected(@TempDir Path dir) throws Exception {
		publishRowsOfModJar();
		Path mod = jar(dir.resolve("mod.jar"), "a/b/Uses", caller("a/b/Uses", GONE));
		AbiLinkAudit.scan(List.of(mod), List.of());
		AbiLinkAudit.report();
		assertEquals(List.of(), ModCatalog.failures(), "nothing has failed yet");
		List<CompatibilityFinding> suspected = CompatibilityFindings.suspected();
		assertEquals(List.of("one", "two"), suspected.stream().map(CompatibilityFinding::modId).toList(), suspected.toString());
		for (CompatibilityFinding f : suspected) {
			assertEquals("abi-link:mod.jar", f.id());
			assertFalse(f.required());
			assertTrue(f.detail().contains("net.neoforged.neoforge.event.Gone"), f.detail());
			assertTrue(f.evidence().stream().anyMatch(e -> e.contains("a.b.Uses#run")), f.evidence().toString());
		}
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
	}

	/**
	 * The observation: a linkage error naming the class (a deferred task's {@code NoClassDefFoundError}, as
	 * {@code DeferredWorkQueue.runTasks} hands it back — suppressed on its own exception, inside a CompletionException)
	 * marks every row of the jar DEGRADED with the reason the audit always gave, and confirms the finding. Not required:
	 * the mod is still there.
	 */
	@Test
	void anObservedLinkageErrorNamingTheClassDegradesTheJarAndConfirmsTheFinding(@TempDir Path dir) throws Exception {
		publishRowsOfModJar();
		Path mod = jar(dir.resolve("mod.jar"), "a/b/Uses", caller("a/b/Uses", GONE));
		AbiLinkAudit.scan(List.of(mod), List.of());
		AbiLinkAudit.report();
		RuntimeException drained = new RuntimeException();
		drained.addSuppressed(new java.util.concurrent.CompletionException(new NoClassDefFoundError(GONE)));

		AbiLinkAudit.observed(drained);

		assertEquals(List.of("one", "two"), ModCatalog.failures().stream().map(ModCatalog.Entry::modId).toList());
		for (ModCatalog.Entry e : ModCatalog.failures()) {
			assertEquals(ModCatalog.Status.DEGRADED, e.status());
			assertEquals("compiled against a different NeoForge — net.neoforged.neoforge.event.Gone is not in this instance",
					e.statusDetail());
		}
		List<CompatibilityFinding> confirmed = CompatibilityFindings.all().stream()
				.filter(f -> f.confidence() == CompatibilityFinding.Confidence.CONFIRMED).toList();
		assertEquals(List.of("one", "two"), confirmed.stream().map(CompatibilityFinding::modId).toList());
		assertTrue(confirmed.stream().allMatch(f -> f.id().equals("abi-link:mod.jar") && !f.required()), confirmed.toString());
		assertTrue(CompatibilityFindings.suspected().isEmpty(), "the suspicion became the finding");
	}

	@Test
	void aClassNotFoundInDottedFormIsTheSameObservation(@TempDir Path dir) throws Exception {
		publishRowsOfModJar();
		AbiLinkAudit.scan(List.of(jar(dir.resolve("mod.jar"), "a/b/Uses", caller("a/b/Uses", GONE))), List.of());
		AbiLinkAudit.report();
		AbiLinkAudit.observed(new IllegalStateException("wrapped", new ClassNotFoundException(GONE.replace('/', '.'))));
		assertEquals(2, ModCatalog.failures().size());
	}

	@Test
	void aLinkageErrorNamingAnotherClassMarksNothing(@TempDir Path dir) throws Exception {
		publishRowsOfModJar();
		AbiLinkAudit.scan(List.of(jar(dir.resolve("mod.jar"), "a/b/Uses", caller("a/b/Uses", GONE))), List.of());
		AbiLinkAudit.report();
		AbiLinkAudit.observed(new NoClassDefFoundError("net/neoforged/neoforge/event/SomethingElse"));
		AbiLinkAudit.observed(new IllegalStateException(GONE + " is named here, but nothing failed to link"));
		assertEquals(List.of(), ModCatalog.failures());
	}

	/** NeoForge's mod-loading error holds a setup listener's throw in an issue, not as its cause; it is read there. */
	@Test
	void aCauseHeldInAnIssueIsRead(@TempDir Path dir) throws Exception {
		publishRowsOfModJar();
		AbiLinkAudit.scan(List.of(jar(dir.resolve("mod.jar"), "a/b/Uses", caller("a/b/Uses", GONE))), List.of());
		AbiLinkAudit.report();
		AbiLinkAudit.observed(new IssuesException(List.of(new Issue(new NoClassDefFoundError(GONE)))));
		assertEquals(2, ModCatalog.failures().size());
	}

	/** The shape of NeoForge's {@code ModLoadingException}: issues, each with a cause, and no cause of its own. */
	static final class IssuesException extends RuntimeException {
		private static final long serialVersionUID = 1L;
		private final List<Issue> issues;

		IssuesException(List<Issue> issues) {
			this.issues = issues;
		}

		public List<Issue> getIssues() {
			return issues;
		}
	}

	record Issue(Throwable cause) {
	}

	/** A failure seen before the report (no row to mark yet) is held, and the report applies it. */
	@Test
	void aFailureSeenBeforeTheReportIsAppliedByIt(@TempDir Path dir) throws Exception {
		publishRowsOfModJar();
		AbiLinkAudit.scan(List.of(jar(dir.resolve("mod.jar"), "a/b/Uses", caller("a/b/Uses", GONE))), List.of());
		AbiLinkAudit.observed(new NoClassDefFoundError(GONE));
		assertEquals(List.of(), ModCatalog.failures(), "not before the report");
		AbiLinkAudit.report();
		assertEquals(2, ModCatalog.failures().size());
		assertTrue(CompatibilityFindings.suspected().isEmpty());
	}

	/** Every failure the kernel carries on from reaches the audit through Caught, without its catch knowing of it. */
	@Test
	@ExpectCaught("Gone")
	void aFailureCaughtAnywhereIsObserved(@TempDir Path dir) throws Exception {
		publishRowsOfModJar();
		AbiLinkAudit.scan(List.of(jar(dir.resolve("mod.jar"), "a/b/Uses", caller("a/b/Uses", GONE))), List.of());
		AbiLinkAudit.report();
		Caught.warn(new NoClassDefFoundError(GONE), "a listener of the test failed");
		assertEquals(2, ModCatalog.failures().size());
	}

	/** Two jars naming one missing class: the failure goes to the jar whose naming code is among its frames. */
	@Test
	void aClassTwoJarsNameGoesToTheJarWhoseCodeFailed(@TempDir Path dir) throws Exception {
		twoJarsNamingGone(dir);
		NoClassDefFoundError thrown = new NoClassDefFoundError(GONE);
		thrown.setStackTrace(new StackTraceElement[] { new StackTraceElement("c.d.Second", "run", "Second.java", 3) });
		AbiLinkAudit.observed(thrown);
		assertEquals(List.of("second"), ModCatalog.failures().stream().map(ModCatalog.Entry::modId).toList());
	}

	/** With no frame of either (a class whose superclass is the missing one, loaded by the kernel), both: either may be it. */
	@Test
	void aClassTwoJarsNameWithNoFrameOfEitherGoesToBoth(@TempDir Path dir) throws Exception {
		twoJarsNamingGone(dir);
		NoClassDefFoundError thrown = new NoClassDefFoundError(GONE);
		thrown.setStackTrace(new StackTraceElement[] { new StackTraceElement("net.forbric.kernel.X", "load", "X.java", 1) });
		AbiLinkAudit.observed(thrown);
		assertEquals(List.of("first", "second"), ModCatalog.failures().stream().map(ModCatalog.Entry::modId).toList());
	}

	private void twoJarsNamingGone(Path dir) throws Exception {
		previous = ModCatalog.everything();
		ModCatalog.publish(List.of(
				new ModCatalog.Entry(Ecosystem.NEOFORGE, "first", "First", "1", "", List.of(), "first.jar", "", ""),
				new ModCatalog.Entry(Ecosystem.NEOFORGE, "second", "Second", "1", "", List.of(), "second.jar", "", "")));
		AbiLinkAudit.scan(List.of(jar(dir.resolve("first.jar"), "a/b/First", caller("a/b/First", GONE)),
				jar(dir.resolve("second.jar"), "c/d/Second", caller("c/d/Second", GONE))), List.of());
		AbiLinkAudit.report();
	}

	/** A crash report is read the same way: the missing class on a missing-class line, the frames on its at lines. */
	@Test
	void aCrashReportsMissingClassIsTheSameObservation(@TempDir Path dir) throws Exception {
		publishRowsOfModJar();
		AbiLinkAudit.scan(List.of(jar(dir.resolve("mod.jar"), "a/b/Uses", caller("a/b/Uses", GONE))), List.of());
		AbiLinkAudit.report();
		String trace = "java.lang.RuntimeException: boom\n"
				+ "\tat forbric/net.minecraft.client.Minecraft.tick(Minecraft.java:1) ~[patched.jar:?] {}\n"
				+ "Caused by: java.lang.NoClassDefFoundError: " + GONE + "\n"
				+ "\tat a.b.Uses.run(Uses.java:7) ~[mod.jar:?] {}\n";
		assertEquals(java.util.Map.of("mod.jar", "net.neoforged.neoforge.event.Gone"),
				AbiLinkAudit.jarsMissingNamedIn("Caused by: java.lang.NoClassDefFoundError: " + GONE));
		assertTrue(AbiLinkAudit.observedInText(trace));
		assertEquals(2, ModCatalog.failures().size());
		assertFalse(AbiLinkAudit.observedInText(trace), "once");
	}

	/** The evidence says which code names each missing class, the method for an instruction, the class for its header. */
	@Test
	void aFindingSaysWhichCodeNamesEachMissingClass(@TempDir Path dir) throws Exception {
		Path mod = dir.resolve("mod.jar");
		try (OutputStream out = Files.newOutputStream(mod); ZipOutputStream zip = new ZipOutputStream(out)) {
			put(zip, "a/b/Uses", caller("a/b/Uses", GONE));
			put(zip, "a/b/Sub", subclassOf("a/b/Sub", "net/neoforged/neoforge/event/GoneBase"));
		}
		List<AbiLinkAudit.Finding> findings = AbiLinkAudit.audit(List.of(mod), AbiLinkAudit.classesOf(List.of(mod)));
		assertEquals(1, findings.size(), findings.toString());
		assertEquals(List.of("a.b.Uses#run"), findings.get(0).namedBy().get(GONE));
		assertEquals(List.of("a.b.Sub"), findings.get(0).namedBy().get("net/neoforged/neoforge/event/GoneBase"));
	}

	@Test
	void switchedOffNothingIsScannedOrMarked(@TempDir Path dir) throws Exception {
		previous = ModCatalog.everything();
		System.setProperty(AbiLinkAudit.SWITCH, "off");
		ModCatalog.publish(List.of(new ModCatalog.Entry(Ecosystem.NEOFORGE, "one", "One", "1", "", List.of(), "mod.jar", "", "")));
		Path mod = jar(dir.resolve("mod.jar"), "a/b/Uses", caller("a/b/Uses", GONE));
		AbiLinkAudit.scan(List.of(mod), List.of());
		AbiLinkAudit.report();
		assertTrue(ModCatalog.failures().isEmpty());
	}

	private static Path jar(Path file, String internal, byte[] bytes) throws Exception {
		try (OutputStream out = Files.newOutputStream(file); ZipOutputStream zip = new ZipOutputStream(out)) {
			put(zip, internal, bytes);
		}
		return file;
	}

	private static void put(ZipOutputStream zip, String internal, byte[] bytes) throws Exception {
		zip.putNextEntry(new ZipEntry(internal + ".class"));
		zip.write(bytes);
		zip.closeEntry();
	}

	/** A class whose one method calls a static on {@code target}. */
	private static byte[] caller(String internal, String target) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internal, null, "java/lang/Object", null);
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "()V", null, null);
		mv.visitCode();
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, target, "touch", "()V", false);
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** A class whose one method allocates an array of {@code element}. */
	private static byte[] arrayUser(String internal, String element) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internal, null, "java/lang/Object", null);
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "()[[L" + element + ";", null, null);
		mv.visitCode();
		mv.visitInsn(Opcodes.ICONST_1);
		mv.visitTypeInsn(Opcodes.ANEWARRAY, "[L" + element + ";");
		mv.visitInsn(Opcodes.ARETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] subclassOf(String internal, String superName) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internal, null, superName, null);
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] empty(String internal) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internal, null, "java/lang/Object", null);
		cw.visitEnd();
		return cw.toByteArray();
	}
}
