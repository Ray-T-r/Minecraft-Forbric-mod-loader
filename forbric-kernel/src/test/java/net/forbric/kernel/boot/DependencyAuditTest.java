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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import net.fabricmc.api.EnvType;
import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;
import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.api.Side;
import net.forbric.api.UnifiedDependency;
import net.forbric.api.UnifiedDependency.Ordering;
import net.forbric.api.UnifiedDependency.SideScope;
import net.forbric.kernel.fabric.FabricModDiscovery;
import net.forbric.kernel.ui.DependencyDialog;

/**
 * Covers the cross-ecosystem dependency audit.
 *
 * <p>Every assertion here is on what the boot log SAYS, because saying it is the entire feature: the audit changes
 * nothing about what loads, so a version of it that computed everything correctly and printed nothing would be
 * indistinguishable from the state before it existed — which was silence while a mod failed inside its own
 * constructor for want of a dependency nobody had checked.
 */
@ResourceLock("ModCatalog")
@ResourceLock("system-properties")
class DependencyAuditTest {
	@BeforeEach
	@AfterEach
	void resetAuditState() {
		CompatibilityFindings.reset();
		DuplicateModArbiter.reset();
		MultiLoaderArbiter.reset();
		DependencyAudit.reset();
		net.forbric.kernel.fabric.EnvironmentExcludedMods.reset();
		net.forbric.kernel.metadata.forge.EcosystemVersions.reset();
		DependencyDialog.hold(List.of(), List.of());
	}
	@Test
	void aMissingHardDependencyIsNamedAlongWithWhoNeedsIt() {
		String log = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.NEOFORGE, "createaddon", "1.0.0", dep("create", ">=6", true))), List.of(), Side.CLIENT));

		assertTrue(log.contains("createaddon"), log);
		assertTrue(log.contains("create >=6"), log);
		assertTrue(log.contains("not installed"), log);
	}

	/**
	 * A dependency names whatever id its author was handed, and on Fabric that is often an ALIAS rather than the
	 * mod id. LibJF is the case that found this: every module is {@code "id":"libjf-base"} with
	 * {@code "provides":["libjf_base"]}, and {@code libjf_base} is what respackopts requires. Indexed by id
	 * alone, the audit told a player that three mods sitting in their mods folder were NOT INSTALLED.
	 */
	@Test
	void aProviderFoundOnlyByItsAliasIsStillFound() {
		String log = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.NEOFORGE, "respackopts", "26.2.2", dep("libjf_base", ">=26.2.2", true)),
				mod(Ecosystem.FABRIC, "libjf-base", "26.2.2").withAliases(List.of("libjf_base"))),
				List.of(), Side.CLIENT));

		assertFalse(log.contains("not installed"),
				"libjf-base provides libjf_base and is right there: " + log);
	}

	/** And the alias must not hide a genuine version mismatch — it resolves the id, it does not excuse the range. */
	@Test
	void anAliasedProviderIsStillVersionChecked() {
		String log = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.NEOFORGE, "respackopts", "26.2.2", dep("libjf_base", ">=26.2.2", true)),
				mod(Ecosystem.FABRIC, "libjf-base", "26.1.0").withAliases(List.of("libjf_base"))),
				List.of(), Side.CLIENT));

		assertTrue(log.contains("26.1.0"), log);
		assertFalse(log.contains("not installed"), log);
	}

	@Test
	void aPresentButOutOfRangeProviderIsNamedWithBothVersions() {
		String log = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.NEOFORGE, "needsnew", "1.0.0", dep("libx", ">=5.2", true)),
				mod(Ecosystem.NEOFORGE, "libx", "4.9.0")), List.of(), Side.CLIENT));

		assertTrue(log.contains("needsnew"), log);
		assertTrue(log.contains(">=5.2"), log);
		assertTrue(log.contains("4.9.0"), log);
		assertFalse(log.contains("not installed"), "it IS installed — just not the version asked for: " + log);
	}

	/**
	 * The Forbric-shaped case: the Forge mod's requirement is met by a FABRIC mod. Neither loader could see this —
	 * Forge's resolver does not know the Fabric mod exists, and Fabric's never hears the question.
	 */
	@Test
	void aRequirementMetByTheOtherEcosystemIsCountedAndSaidOutLoud() {
		String log = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.NEOFORGE, "forgemod", "1.0.0", dep("sodium", ">=0.5", true)),
				mod(Ecosystem.FABRIC, "sodium", "0.6.13")), List.of(), Side.CLIENT));

		assertTrue(log.contains("ACROSS ecosystems"), log);
		assertFalse(log.contains("not installed"), log);
	}

	/**
	 * The platform answers for what it registers or supplies, never for an id only a mod provides: {@code fabric}, the
	 * alias older fabric-api builds provided, is met by an installed mod providing it and is reported missing otherwise,
	 * as native Fabric Loader refuses such a pack. The platform's own ids stay unreported with nothing installed.
	 */
	@Test
	void anIdOnlyAModProvidesIsNotThePlatformsToAnswerFor() {
		String missing = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.FABRIC, "oldaddon", "1.0.0", dep("fabric", "*", true), dep("fabricloader", ">=0.1", true),
						dep("minecraft", "*", true), dep("java", ">=21", true), dep("mixinextras", "*", true))),
				List.of(), Side.CLIENT));
		assertTrue(missing.contains("fabric *") && missing.contains("not installed"), missing);
		for (String platform : List.of("fabricloader", "minecraft ", "java ", "mixinextras"))
			assertFalse(missing.contains(platform), platform + " is the platform's own: " + missing);

		String met = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.FABRIC, "oldaddon", "1.0.0", dep("fabric", "*", true)),
				mod(Ecosystem.FABRIC, "qzxapi", "2.0.0").withAliases(List.of("fabric"))), List.of(), Side.CLIENT));
		assertFalse(met.contains("not installed"), "a mod providing fabric meets it: " + met);
	}

	@Test
	void anOptionalDependencyIsNeverReported() {
		String log = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.NEOFORGE, "polite", "1.0.0", dep("nothere", "*", false))), List.of(), Side.CLIENT));

		assertFalse(log.contains("nothere"), log);
	}

	@Test
	void platformAndLoaderIdsAreNotTreatedAsMissingMods() {
		String log = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.NEOFORGE, "normalmod", "1.0.0",
						dep("minecraft", "*", true), dep("neoforge", ">=21", true), dep("java", ">=21", true))),
				List.of(), Side.CLIENT));

		assertFalse(log.contains("not installed"), "none of these is ever a jar in mods/: " + log);
	}

	@Test
	void aClientOnlyRequirementIsNotReportedOnAServer() {
		UnifiedDependency clientOnly =
				new UnifiedDependency("jei", "*", true, Ordering.NONE, SideScope.CLIENT);
		String onServer = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.NEOFORGE, "servermod", "1.0.0", clientOnly)), List.of(), Side.DEDICATED_SERVER));
		assertFalse(onServer.contains("jei"), onServer);

		String onClient = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.NEOFORGE, "servermod", "1.0.0", clientOnly)), List.of(), Side.CLIENT));
		assertTrue(onClient.contains("jei"), onClient);
	}

	/**
	 * With no known side, a side-scoped requirement is skipped rather than guessed at. Guessing produces a false
	 * accusation half the time, and a boot log that cries wolf is worse than one that says nothing.
	 */
	@Test
	void withNoKnownSideASideScopedRequirementIsNotJudged() {
		String log = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.NEOFORGE, "servermod", "1.0.0",
						new UnifiedDependency("jei", "*", true, Ordering.NONE, SideScope.CLIENT))), List.of(), null));

		assertFalse(log.contains("jei"), log);
	}

	/**
	 * A JarJar-nested provider counts as installed.
	 *
	 * <p>This is the case that made the first version of this audit lie on a real modpack: Journeymap nests
	 * {@code commonnetworking}, the kernel unpacks it and loads it exactly like a top-level mod, but it is not in
	 * {@code mods/} and so not in the presence list. The audit warned that it was not installed four log lines
	 * after the boot said it had extracted it.
	 */
	@Test
	void aDependencyProvidedByANestedJarIsNotReportedMissing(@TempDir Path dir) throws Exception {
		Path nested = neoJar(dir, "common-networking.jar", "commonnetworking", "1.1.0");

		String log = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.NEOFORGE, "journeymap", "6.0.1", dep("commonnetworking", ">=1.0.22", true))),
				List.of(nested), Side.CLIENT));

		assertFalse(log.contains("not installed"), log);
		assertTrue(log.contains("every hard dependency"), log);
	}

	/** And a nested provider is still version-checked, not merely counted as present. */
	@Test
	void aNestedProviderIsStillHeldToTheRange(@TempDir Path dir) throws Exception {
		Path nested = neoJar(dir, "common-networking.jar", "commonnetworking", "0.9.0");

		String log = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.NEOFORGE, "journeymap", "6.0.1", dep("commonnetworking", ">=1.0.22", true))),
				List.of(nested), Side.CLIENT));

		assertTrue(log.contains("0.9.0"), log);
	}

	/**
	 * Before JarJar extraction has run the index cannot be complete, and "not run" must not look like "found
	 * nothing" — every nested provider would read as absent.
	 */
	@Test
	void beforeExtractionHasRunNothingIsReportedMissing() {
		String log = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.NEOFORGE, "journeymap", "6.0.1", dep("commonnetworking", ">=1.0.22", true))),
				null, Side.CLIENT));

		assertFalse(log.contains("not installed"), log);
	}

	// --- helpers -----------------------------------------------------------------------------------------------

	private static Path neoJar(Path dir, String name, String id, String version) throws IOException {
		String toml = "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "[[mods]]\nmodId=\"" + id + "\"\nversion=\"" + version + "\"\n";
		Path jar = dir.resolve(name);
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			zip.putNextEntry(new ZipEntry("META-INF/neoforge.mods.toml"));
			zip.write(toml.getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
		}
		return jar;
	}

	/**
	 * The dialog's one job is to be believed, and this is what it said instead: Custom Player Animations (NeoForge)
	 * "needs cloth_config — NOT INSTALLED", on an instance whose mods folder held Cloth Config. The two ecosystems
	 * spell that library differently — Fabric {@code cloth-config}, NeoForge {@code cloth_config} — and under
	 * Forbric they sit side by side, so an id-keyed lookup accuses the player of a missing mod they installed.
	 */
	@Test
	void aLibrarySpelledTheOtherEcosystemsWayIsNotReportedMissing() {
		String log = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.NEOFORGE, "cpa", "5.9.8", dep("cloth_config", "[1,)", true)),
				mod(Ecosystem.FABRIC, "cloth-config", "26.2.155")), List.of(), Side.CLIENT));

		assertFalse(log.contains("not installed"), log);
		assertTrue(log.contains("cloth_config"), log);
		assertTrue(log.contains("cloth-config"), log);
		assertTrue(log.contains("the same library"), log);
	}

	/** Off, the audit is exactly what it was — including the false accusation. */
	@Test
	void theCrossEcosystemSwitchRestoresTheExactIdAudit() {
		String previous = System.getProperty("forbric.crossEcosystemIds");
		System.setProperty("forbric.crossEcosystemIds", "off");
		try {
			String log = capture(() -> DependencyAudit.report(List.of(
					mod(Ecosystem.NEOFORGE, "cpa", "5.9.8", dep("cloth_config", "[1,)", true)),
					mod(Ecosystem.FABRIC, "cloth-config", "26.2.155")), List.of(), Side.CLIENT));

			assertTrue(log.contains("not installed"), log);
		} finally {
			if (previous == null) System.clearProperty("forbric.crossEcosystemIds");
			else System.setProperty("forbric.crossEcosystemIds", previous);
		}
	}

	@Test
	void anEnvironmentExcludedFabricDependencyIsNotReportedMissingOnServer(@TempDir Path dir) throws Exception {
		Path mods = Files.createDirectories(dir.resolve("mods"));
		fabricJar(mods, "clientlib.jar", """
				{"schemaVersion":1,"id":"clientlib","version":"1.0.0","environment":"client","provides":["clientlib_alias"]}
				""");
		fabricJar(mods, "consumer.jar", """
				{"schemaVersion":1,"id":"consumer","version":"1.0.0","environment":"*","depends":{"clientlib":"*","clientlib_alias":">=1.0.0"}}
				""");

		FabricModDiscovery discovery = new FabricModDiscovery(EnvType.SERVER, dir.resolve("cache"));
		discovery.discover(mods);
		List<DiscoveredMod> present = List.of(
				mod(Ecosystem.FABRIC, "consumer", "1.0.0", dep("clientlib", "*", true), dep("clientlib_alias", ">=1.0.0", true)));

		String log = capture(() -> DependencyAudit.report(present, List.of(), Side.DEDICATED_SERVER));

		assertFalse(log.contains("not installed"), "environment-excluded Fabric target should be softened for schema 1: " + log);
		assertTrue(log.contains("every hard dependency"), log);
		assertTrue(CompatibilityFindings.all().stream().noneMatch(f -> f.id().startsWith("dependency:")),
				() -> "no dependency finding expected: " + CompatibilityFindings.all());
	}

	@Test
	void anEnvironmentExcludedNestedFabricModuleIsNotReportedMissingInPlannedMode(@TempDir Path dir) throws Exception {
		Path mods = Files.createDirectories(dir.resolve("mods"));
		byte[] clientModule = fabricJarBytes("""
				{"schemaVersion":1,"id":"client-render-api","version":"2.0.0","environment":"client"}
				""");
		Path apiJar = mods.resolve("api-bundle.jar");
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(apiJar))) {
			zip.putNextEntry(new ZipEntry("fabric.mod.json"));
			zip.write("""
					{"schemaVersion":1,"id":"api-bundle","version":"1.0.0","environment":"*","jars":[{"file":"META-INF/jars/client-render-api.jar"}]}
					""".getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
			zip.putNextEntry(new ZipEntry("META-INF/jars/client-render-api.jar"));
			zip.write(clientModule);
			zip.closeEntry();
		}
		fabricJar(mods, "wand.jar", """
				{"schemaVersion":1,"id":"wand","version":"1.0.0","environment":"*","depends":{"client-render-api":"*"}}
				""");

		DuplicateModArbiter.arbitrate(mods, EnvType.SERVER, "26.2");
		FabricModDiscovery discovery = new FabricModDiscovery(EnvType.SERVER, dir.resolve("cache"));
		discovery.discover(mods);

		List<DiscoveredMod> present = List.of(
				mod(Ecosystem.FABRIC, "api-bundle", "1.0.0"),
				mod(Ecosystem.FABRIC, "wand", "1.0.0", dep("client-render-api", "*", true)));
		String log = capture(() -> DependencyAudit.report(present, List.of(), Side.DEDICATED_SERVER));

		assertFalse(log.contains("not installed"), "nested client-only module excluded by side should be softened: " + log);
		assertTrue(log.contains("every hard dependency"), log);
		assertTrue(CompatibilityFindings.all().stream().noneMatch(f -> f.id().startsWith("dependency:")),
				() -> "no dependency finding expected: " + CompatibilityFindings.all());
	}

	@Test
	void aMissingHardDependencyRecordsAConfirmedRequiredFinding() {
		capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.FABRIC, "wcopy", "1.8.2", dep("chat_heads", ">=1.2.4", true))), List.of(), Side.CLIENT));

		List<CompatibilityFinding> depFindings = CompatibilityFindings.confirmedRequired().stream()
				.filter(f -> f.modId().equals("wcopy") && f.id().equals("dependency:chat_heads"))
				.toList();
		assertEquals(1, depFindings.size(), () -> "expected dependency:chat_heads finding, got: " + CompatibilityFindings.all());
		assertTrue(depFindings.get(0).detail().contains("chat_heads") && depFindings.get(0).detail().contains(">=1.2.4"),
				depFindings.get(0).detail());
		assertEquals(1, DependencyAudit.unmetOf("wcopy").size());
		assertEquals("chat_heads", DependencyAudit.unmetOf("wcopy").get(0).requiredId());
	}

	@Test
	void anEnvironmentExcludedDependencyOfSchemaTwoOrNeoForgeReportsOtherSideOnly() {
		var excluded = List.of(new net.forbric.kernel.fabric.EnvironmentExcludedMods.Excluded(
				"clientlib", List.of(), "1.0.0", net.fabricmc.loader.api.metadata.ModEnvironment.CLIENT, Path.of("clientlib.jar")));

		String schema2Log = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.FABRIC, "futuremod", "1.0.0", dep("clientlib", "*", true)).withSchemaVersion(2)),
				List.of(), Side.DEDICATED_SERVER, excluded));
		assertTrue(schema2Log.contains("other side only"), schema2Log);
		assertFalse(schema2Log.contains("not installed"), schema2Log);
		assertEquals(1, DependencyAudit.unmetOf("futuremod").size());
		assertTrue(DependencyAudit.unmetOf("futuremod").get(0).otherSideOnly());

		CompatibilityFindings.reset();
		String neoLog = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.NEOFORGE, "neomod", "1.0.0", dep("clientlib", "*", true))),
				List.of(), Side.DEDICATED_SERVER, excluded));
		assertTrue(neoLog.contains("other side only"), neoLog);
		assertFalse(neoLog.contains("not installed"), neoLog);
		assertEquals(1, DependencyAudit.unmetOf("neomod").size());
	}

	@Test
	void anEnvironmentExcludedDependencyWithUnsatisfiedVersionIsStillUnsatisfied() {
		var excluded = List.of(new net.forbric.kernel.fabric.EnvironmentExcludedMods.Excluded(
				"clientlib", List.of(), "1.0.0", net.fabricmc.loader.api.metadata.ModEnvironment.CLIENT, Path.of("clientlib.jar")));

		String log = capture(() -> DependencyAudit.report(List.of(
				mod(Ecosystem.FABRIC, "consumer", "1.0.0", dep("clientlib", ">=2.0.0", true))),
				List.of(), Side.DEDICATED_SERVER, excluded));
		assertTrue(log.contains("1.0.0") && log.contains(">=2.0.0"), log);
		assertFalse(log.contains("every hard dependency"), log);
		assertEquals(1, DependencyAudit.unmetOf("consumer").size());
		assertEquals("1.0.0", DependencyAudit.unmetOf("consumer").get(0).installedVersion());
	}

	private static Path fabricJar(Path dir, String name, String manifestJson) throws IOException {
		Path jar = dir.resolve(name);
		Files.write(jar, fabricJarBytes(manifestJson));
		return jar;
	}

	private static byte[] fabricJarBytes(String manifestJson) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(out)) {
			zip.putNextEntry(new ZipEntry("fabric.mod.json"));
			zip.write(manifestJson.getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
		}
		return out.toByteArray();
	}

	private static UnifiedDependency dep(String id, String constraint, boolean mandatory) {
		return new UnifiedDependency(id, constraint, mandatory);
	}

	private static DiscoveredMod mod(Ecosystem eco, String id, String version, UnifiedDependency... deps) {
		return new DiscoveredMod(eco, id, version, id, List.of(deps), List.of(), null, id + ".jar");
	}

	/**
	 * ForbricLog has no log4j binding under test, so it falls back to the console — and it splits by level:
	 * {@code info} to {@code System.out}, {@code warn}/{@code error} to {@code System.err}. Capturing only one of
	 * them silently loses half the output, which for a test whose whole subject is what got said would mean
	 * asserting on an empty string and calling it a pass.
	 */
	private static String capture(Runnable body) {
		PrintStream originalOut = System.out;
		PrintStream originalErr = System.err;
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		PrintStream sink = new PrintStream(buffer, true, StandardCharsets.UTF_8);
		System.setOut(sink);
		System.setErr(sink);
		try {
			body.run();
		} finally {
			System.setOut(originalOut);
			System.setErr(originalErr);
		}
		return buffer.toString(StandardCharsets.UTF_8);
	}
}
