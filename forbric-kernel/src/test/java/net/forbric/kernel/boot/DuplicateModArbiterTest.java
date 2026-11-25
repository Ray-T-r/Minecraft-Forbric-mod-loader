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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.forbric.api.Ecosystem;
import net.forbric.kernel.boot.DuplicateModArbiter.Claim;
import net.forbric.kernel.boot.DuplicateModArbiter.Decision;

/**
 * Covers {@link DuplicateModArbiter}'s decision rules, driven through the pure {@code arbitrate(List<Claim>)} so no
 * filesystem or real jars are involved. The scanning half (which parser reads which manifest, the {@code
 * environment} filter, composing with {@link MultiLoaderArbiter}) is exercised by the real packs, not here.
 */
class DuplicateModArbiterTest {

	@BeforeEach
	@AfterEach
	void clearState() {
		DuplicateModArbiter.reset();
		net.forbric.api.CompatibilityFindings.reset();
		MultiLoaderArbiter.reset();
		System.clearProperty(DuplicateModArbiter.SWITCH);
		System.clearProperty(DuplicateModArbiter.OWNER_OVERRIDE);
		System.clearProperty("forbric.multiLoaderPreference");
		System.clearProperty("forbric.dupeIdPreference");
	}

	@Test
	void theDivergenceReportNamesLoserOnlyClasses(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
		Path fabric = jar(dir.resolve("x-fabric.jar"), "a/Shared", "a/FabricGlue", "a/Extra");
		Path neo = jar(dir.resolve("x-neoforge.jar"), "a/Shared", "a/NeoGlue");
		Decision d = new Decision(java.util.Set.of(fabric.toAbsolutePath()), Map.of("x", neo.toAbsolutePath()), List.of());
		List<Claim> claims = List.of(new Claim(fabric, Ecosystem.FABRIC, List.of("x")), new Claim(neo, Ecosystem.NEOFORGE, List.of("x")));

		List<String> lines = DuplicateModArbiter.divergenceReport(claims, d);
		assertEquals(1, lines.size(), lines.toString());
		assertTrue(lines.get(0).contains("x: the losing FABRIC build (x-fabric.jar) carries 2 class(es) the winning NEOFORGE build does not: a.Extra, a.FabricGlue"), lines.get(0));

		Path same = jar(dir.resolve("y-fabric.jar"), "a/Shared");
		Path sameNeo = jar(dir.resolve("y-neoforge.jar"), "a/Shared");
		Decision agree = new Decision(java.util.Set.of(same.toAbsolutePath()), Map.of("y", sameNeo.toAbsolutePath()), List.of());
		assertTrue(DuplicateModArbiter.divergenceReport(List.of(new Claim(same, Ecosystem.FABRIC, List.of("y")),
				new Claim(sameNeo, Ecosystem.NEOFORGE, List.of("y"))), agree).isEmpty(), "identical class sets: silent");
	}

	/**
	 * The two ways this measurement over-reported, both of which put a wrong line on the Mods screen before they
	 * were found, and both asserted here on the shapes that produced them.
	 *
	 * <p>NESTING: the winning build carries the shared half inside {@code META-INF/jars/} (sodium's NeoForge
	 * build does exactly this). A top-level-only comparison calls every one of those classes Fabric-only.
	 *
	 * <p>THIRD-PARTY BUNDLING: the LOSING build ships a class that belongs to another mod entirely, and that
	 * other mod loaded (sodium's Fabric build ships fabric-api's {@code ExtendedBlockModelSubmit}). The class is
	 * genuinely absent from the winning build and genuinely present in the game, so it must be reported by
	 * neither — a mixin against it applies perfectly well.
	 */
	@Test
	void onlyClassesNoLoadedJarSuppliesAreRecordedAsArbitratedAway(@org.junit.jupiter.api.io.TempDir Path dir)
			throws Exception {
		ArbitratedAwayClasses.reset();
		// A class the game's own libraries/ supplies whatever this mod does. glitchcore's Fabric build shades all
		// 189 of com.electronwill.nightconfig.core into itself, and without this they WERE the whole recorded set
		// for that mod on the live 28-mod instance.
		String shadedLibrary = "org/objectweb/asm/ClassReader";
		// ASM is on the test classpath, which Gradle hands the system loader.
		assertNotNull(ClassLoader.getSystemResource(shadedLibrary + ".class"),
				"this check needs a class the system loader serves");
		Path fabric = nestingJar(dir.resolve("s-fabric.jar"),
				new String[] { "s/Shared", "s/OnlyFabric", "other/FromAnotherMod", shadedLibrary }, null);
		// The winner has the shared class only INSIDE a bundled jar.
		Path neo = nestingJar(dir.resolve("s-neoforge.jar"), new String[] { "s/NeoGlue" }, new String[] { "s/Shared" });
		Path otherMod = jar(dir.resolve("other-mod.jar"), "other/FromAnotherMod");
		Decision d = new Decision(java.util.Set.of(fabric.toAbsolutePath()),
				Map.of("s", neo.toAbsolutePath(), "other", otherMod.toAbsolutePath()), List.of());
		List<Claim> claims = List.of(new Claim(fabric, Ecosystem.FABRIC, List.of("s")),
				new Claim(neo, Ecosystem.NEOFORGE, List.of("s")),
				new Claim(otherMod, Ecosystem.FABRIC, List.of("other")));

		DuplicateModArbiter.divergenceReport(claims, d);

		assertNull(ArbitratedAwayClasses.lost("s.Shared"),
				"the winner has it inside a bundled jar — it never left this instance");
		assertNull(ArbitratedAwayClasses.lost("other.FromAnotherMod"),
				"the loser bundled another mod's class and that mod loaded; a mixin on it applies fine");
		assertNull(ArbitratedAwayClasses.lost(shadedLibrary.replace('/', '.')),
				"the loser shaded a library the launch classpath already serves");
		assertNotNull(ArbitratedAwayClasses.lost("s.OnlyFabric"), "nothing that loaded supplies this one");
		assertEquals(1, ArbitratedAwayClasses.size(), "exactly the one class this instance really lost");
		ArbitratedAwayClasses.reset();
	}

	/** A jar with {@code classes} at top level and, when {@code nested} is non-null, a bundled jar holding those. */
	private static Path nestingJar(Path file, String[] classes, String[] nested) throws Exception {
		try (java.io.OutputStream out = java.nio.file.Files.newOutputStream(file);
				java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(out)) {
			for (String c : classes) {
				zip.putNextEntry(new java.util.zip.ZipEntry(c + ".class"));
				zip.write(new byte[] { (byte) 0xCA, (byte) 0xFE });
				zip.closeEntry();
			}
			if (nested != null) {
				java.io.ByteArrayOutputStream inner = new java.io.ByteArrayOutputStream();
				try (java.util.zip.ZipOutputStream innerZip = new java.util.zip.ZipOutputStream(inner)) {
					for (String c : nested) {
						innerZip.putNextEntry(new java.util.zip.ZipEntry(c + ".class"));
						innerZip.write(new byte[] { (byte) 0xCA, (byte) 0xFE });
						innerZip.closeEntry();
					}
				}
				zip.putNextEntry(new java.util.zip.ZipEntry("META-INF/jars/bundled.jar"));
				zip.write(inner.toByteArray());
				zip.closeEntry();
			}
		}
		return file;
	}

	private static Path jar(Path file, String... classes) throws Exception {
		try (java.io.OutputStream out = java.nio.file.Files.newOutputStream(file);
				java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(out)) {
			for (String c : classes) {
				zip.putNextEntry(new java.util.zip.ZipEntry(c + ".class"));
				zip.write(new byte[] { (byte) 0xCA, (byte) 0xFE });
				zip.closeEntry();
			}
		}
		return file;
	}

	private static Claim claim(String jar, Ecosystem eco, String... ids) {
		return new Claim(Path.of(jar), eco, List.of(ids));
	}

	@Test
	void distinctIdsAreNeverSuppressed() {
		// THE pass-through assertion: no existing gate stages the same mod id twice, so if this holds the whole
		// arbitration is a provable no-op on all of them.
		Decision d = DuplicateModArbiter.arbitrate(List.of(
				claim("/mods/a.jar", Ecosystem.FABRIC, "alpha"),
				claim("/mods/b.jar", Ecosystem.NEOFORGE, "beta"),
				claim("/mods/c.jar", Ecosystem.FABRIC, "gamma")));

		assertTrue(d.suppressedJars().isEmpty());
		assertTrue(d.ownerByModId().isEmpty());
	}

	@Test
	void aFabricNeoforgePairResolvesByTheGlobalPreference() {
		System.setProperty("forbric.multiLoaderPreference", "fabric,neoforge,minecraftforge");

		Decision d = DuplicateModArbiter.arbitrate(List.of(
				claim("/mods/sodium-fabric.jar", Ecosystem.FABRIC, "sodium"),
				claim("/mods/sodium-neoforge.jar", Ecosystem.NEOFORGE, "sodium")));

		assertTrue(d.suppressed(Path.of("/mods/sodium-neoforge.jar")), "the NeoForge copy must lose");
		assertFalse(d.suppressed(Path.of("/mods/sodium-fabric.jar")));
		assertEquals(Path.of("/mods/sodium-fabric.jar").toAbsolutePath(), d.ownerByModId().get("sodium"));
	}

	@Test
	void flippingThePreferenceFlipsTheWinner() {
		System.setProperty("forbric.multiLoaderPreference", "neoforge,minecraftforge,fabric");

		Decision d = DuplicateModArbiter.arbitrate(List.of(
				claim("/mods/sodium-fabric.jar", Ecosystem.FABRIC, "sodium"),
				claim("/mods/sodium-neoforge.jar", Ecosystem.NEOFORGE, "sodium")));

		assertTrue(d.suppressed(Path.of("/mods/sodium-fabric.jar")));
	}

	@Test
	void aPerModOverrideBeatsThePreference() {
		System.setProperty("forbric.multiLoaderPreference", "fabric,neoforge,minecraftforge");
		System.setProperty(DuplicateModArbiter.OWNER_OVERRIDE, "lithostitched=neoforge");

		Decision d = DuplicateModArbiter.arbitrate(List.of(
				claim("/mods/litho-fabric.jar", Ecosystem.FABRIC, "lithostitched"),
				claim("/mods/litho-neoforge.jar", Ecosystem.NEOFORGE, "lithostitched"),
				claim("/mods/sodium-fabric.jar", Ecosystem.FABRIC, "sodium"),
				claim("/mods/sodium-neoforge.jar", Ecosystem.NEOFORGE, "sodium")));

		assertTrue(d.suppressed(Path.of("/mods/litho-fabric.jar")), "the override must win for lithostitched");
		assertTrue(d.suppressed(Path.of("/mods/sodium-neoforge.jar")), "sodium still follows the preference");
	}

	@Test
	void anOverrideNamingAnEcosystemWithNoClaimFallsBackRatherThanUnloadingTheMod() {
		System.setProperty("forbric.multiLoaderPreference", "fabric,neoforge,minecraftforge");
		System.setProperty(DuplicateModArbiter.OWNER_OVERRIDE, "sodium=minecraftforge");

		Decision d = DuplicateModArbiter.arbitrate(List.of(
				claim("/mods/sodium-fabric.jar", Ecosystem.FABRIC, "sodium"),
				claim("/mods/sodium-neoforge.jar", Ecosystem.NEOFORGE, "sodium")));

		// A typo must never leave the mod loaded by nobody: exactly one jar survives, chosen by preference.
		assertEquals(1, d.suppressedJars().size());
		assertTrue(d.suppressed(Path.of("/mods/sodium-neoforge.jar")));
	}

	@Test
	void anUnknownEcosystemInTheOverrideIsIgnored() {
		System.setProperty("forbric.multiLoaderPreference", "fabric,neoforge,minecraftforge");
		System.setProperty(DuplicateModArbiter.OWNER_OVERRIDE, "sodium=quilt");

		Decision d = DuplicateModArbiter.arbitrate(List.of(
				claim("/mods/sodium-fabric.jar", Ecosystem.FABRIC, "sodium"),
				claim("/mods/sodium-neoforge.jar", Ecosystem.NEOFORGE, "sodium")));

		assertTrue(d.suppressed(Path.of("/mods/sodium-neoforge.jar")));
	}

	@Test
	void partialOverlapKeepsTheWholeBundleAndRemovesTheOtherCopy() {
		// The bundling jar declares foo AND foo_compat; only foo collides. Suppressing it would delete foo_compat,
		// which nothing else provides.
		System.setProperty("forbric.multiLoaderPreference", "fabric,neoforge,minecraftforge");

		Decision d = DuplicateModArbiter.arbitrate(List.of(
				claim("/mods/foo-fabric.jar", Ecosystem.FABRIC, "foo"),
				claim("/mods/foo-bundle-neoforge.jar", Ecosystem.NEOFORGE, "foo", "foo_compat")));

		assertTrue(d.suppressed(Path.of("/mods/foo-fabric.jar")), "foo must not initialise twice");
		assertFalse(d.suppressed(Path.of("/mods/foo-bundle-neoforge.jar")), "foo_compat must survive");
		assertEquals(Path.of("/mods/foo-bundle-neoforge.jar").toAbsolutePath(), d.ownerByModId().get("foo"));
	}

	@Test
	void aFullySubsumedBundleIsSuppressed() {
		// The mirror of the case above: every id the bundle declares is also claimed by winners, so nothing is
		// orphaned and it can go.
		System.setProperty("forbric.multiLoaderPreference", "fabric,neoforge,minecraftforge");

		Decision d = DuplicateModArbiter.arbitrate(List.of(
				claim("/mods/foo-fabric.jar", Ecosystem.FABRIC, "foo"),
				claim("/mods/compat-fabric.jar", Ecosystem.FABRIC, "foo_compat"),
				claim("/mods/foo-bundle-neoforge.jar", Ecosystem.NEOFORGE, "foo", "foo_compat")));

		assertTrue(d.suppressed(Path.of("/mods/foo-bundle-neoforge.jar")));
		assertEquals(1, d.suppressedJars().size());
	}

	@Test
	void twoJarsOfTheSameEcosystemKeepTheFirstByPath() {
		Decision d = DuplicateModArbiter.arbitrate(List.of(
				claim("/mods/architectury-21.0.2.jar", Ecosystem.NEOFORGE, "architectury"),
				claim("/mods/architectury-21.0.6.jar", Ecosystem.NEOFORGE, "architectury")));

		// Deterministic, not version-aware — the documented behaviour, and -Dforbric.modOwner cannot break a
		// same-ecosystem tie either. Version-picking is out of scope; the log names both.
		assertTrue(d.suppressed(Path.of("/mods/architectury-21.0.6.jar")));
		assertFalse(d.suppressed(Path.of("/mods/architectury-21.0.2.jar")));
	}

	@Test
	void aContestUnderAMinecraftForgeLedOrderLeavesExactlyOneSurvivor() {
		// "minecraftforge" leads the order and is ignored (Forbric no longer loads MinecraftForge mods, and no claim can
		// be MinecraftForge's: it is no ecosystem), so the order read is fabric, neoforge.
		System.setProperty("forbric.multiLoaderPreference", "minecraftforge,fabric,neoforge");

		Decision d = DuplicateModArbiter.arbitrate(List.of(
				claim("/mods/x-fabric.jar", Ecosystem.FABRIC, "x"),
				claim("/mods/x-neoforge.jar", Ecosystem.NEOFORGE, "x")));

		assertEquals(1, d.suppressedJars().size());
		assertFalse(d.suppressed(Path.of("/mods/x-fabric.jar")));
		assertTrue(d.suppressed(Path.of("/mods/x-neoforge.jar")));
	}

	@Test
	void theOffSwitchDisablesArbitrationEntirely() {
		System.setProperty(DuplicateModArbiter.SWITCH, "off");

		// The off switch is checked in the scanning entry point, which is what a boot calls.
		Decision d = DuplicateModArbiter.arbitrate(Path.of("/nonexistent/mods"), null);

		assertTrue(d.suppressedJars().isEmpty());
	}

	@Test
	void aDedicatedDupePreferenceOverridesTheSharedOne() {
		// The two arbitrations answer different questions and must be separable: the shared knob still governs
		// per-jar multiloader ownership while cross-jar ties resolve the other way. Merging the two real packs is
		// exactly this case — Fabric wins duplicate ids, but the NeoForge pack's universal jars stay NeoForge.
		System.setProperty("forbric.multiLoaderPreference", "neoforge,minecraftforge,fabric");
		System.setProperty("forbric.dupeIdPreference", "fabric,neoforge,minecraftforge");

		Decision d = DuplicateModArbiter.arbitrate(List.of(
				claim("/mods/sodium-fabric.jar", Ecosystem.FABRIC, "sodium"),
				claim("/mods/sodium-neoforge.jar", Ecosystem.NEOFORGE, "sodium")));

		assertTrue(d.suppressed(Path.of("/mods/sodium-neoforge.jar")), "the dedicated knob must win");
	}

	@Test
	void theDupePreferenceFallsBackToTheSharedOneWhenUnset() {
		System.setProperty("forbric.multiLoaderPreference", "fabric,neoforge,minecraftforge");

		Decision d = DuplicateModArbiter.arbitrate(List.of(
				claim("/mods/sodium-fabric.jar", Ecosystem.FABRIC, "sodium"),
				claim("/mods/sodium-neoforge.jar", Ecosystem.NEOFORGE, "sodium")));

		assertTrue(d.suppressed(Path.of("/mods/sodium-neoforge.jar")));
	}

	@Test
	void theLosingEcosystemGetsAPresenceAlias() {
		// The A/B/C case: C ships a Fabric jar and a NeoForge jar, A is Fabric-only and B is NeoForge-only, both
		// depend on C. Only one C jar survives — but the two builds are 98–100% the same classes, so B still links.
		// What B loses is C's IDENTITY on its side, and that is what the alias restores.
		System.setProperty("forbric.dupeIdPreference", "fabric,neoforge,minecraftforge");

		Decision d = DuplicateModArbiter.arbitrate(List.of(
				new Claim(Path.of("/mods/c-fabric.jar"), Ecosystem.FABRIC, List.of("c"), Map.of("c", "1.2.3")),
				new Claim(Path.of("/mods/c-neoforge.jar"), Ecosystem.NEOFORGE, List.of("c"), Map.of("c", "1.2.3"))));

		assertEquals(1, d.aliases().size());
		assertEquals(new DuplicateModArbiter.Alias("c", Ecosystem.NEOFORGE, "1.2.3"), d.aliases().get(0));
		assertEquals(1, d.aliasesFor(Ecosystem.NEOFORGE).size());
		assertTrue(d.aliasesFor(Ecosystem.FABRIC).isEmpty(), "the winning side needs no alias");
	}

	@Test
	void anAliasCarriesTheWinnersVersionNotTheLosers() {
		// A dependency range is checked against whatever the alias reports, so it must describe the jar actually
		// present — reporting the suppressed jar's version would answer for code that is not there.
		System.setProperty("forbric.dupeIdPreference", "fabric,neoforge,minecraftforge");

		Decision d = DuplicateModArbiter.arbitrate(List.of(
				new Claim(Path.of("/mods/c-fabric.jar"), Ecosystem.FABRIC, List.of("c"), Map.of("c", "2.0.0")),
				new Claim(Path.of("/mods/c-neoforge.jar"), Ecosystem.NEOFORGE, List.of("c"), Map.of("c", "1.0.0"))));

		assertEquals("2.0.0", d.aliases().get(0).version());
	}

	@Test
	void aContestUnderAMinecraftForgeLedOrderAliasesTheLosingEcosystem() {
		// minecraftforge in the knob is warned about and read as if it were not there (it is no ecosystem), so Fabric
		// wins and the other claim is aliased.
		System.setProperty("forbric.dupeIdPreference", "minecraftforge,fabric,neoforge");

		Decision d = DuplicateModArbiter.arbitrate(List.of(
				claim("/mods/x-fabric.jar", Ecosystem.FABRIC, "x"),
				claim("/mods/x-neoforge.jar", Ecosystem.NEOFORGE, "x")));

		assertEquals(1, d.aliases().size());
		assertEquals(0, d.aliasesFor(Ecosystem.FABRIC).size());
		assertEquals(1, d.aliasesFor(Ecosystem.NEOFORGE).size());
	}

	/**
	 * A knob naming nothing but MinecraftForge ranks no claim a boot can have, so the claims tie and the first by path
	 * wins, as it did while the entry still parsed to FORGE. Falling back to the default order would make NeoForge win.
	 */
	@Test
	void aPreferenceNamingOnlyMinecraftForgeLeavesTheClaimsTied() {
		System.setProperty("forbric.dupeIdPreference", "minecraftforge");

		Decision d = DuplicateModArbiter.arbitrate(List.of(
				claim("/mods/x-fabric.jar", Ecosystem.FABRIC, "x"),
				claim("/mods/x-neoforge.jar", Ecosystem.NEOFORGE, "x")));

		assertFalse(d.suppressed(Path.of("/mods/x-fabric.jar")));
		assertTrue(d.suppressed(Path.of("/mods/x-neoforge.jar")));
	}

	@Test
	void aSameEcosystemTieNeedsNoAlias() {
		// Both jars are NeoForge, so nothing lost its identity — the surviving jar already provides it.
		Decision d = DuplicateModArbiter.arbitrate(List.of(
				claim("/mods/architectury-21.0.2.jar", Ecosystem.NEOFORGE, "architectury"),
				claim("/mods/architectury-21.0.6.jar", Ecosystem.NEOFORGE, "architectury")));

		assertTrue(d.aliases().isEmpty());
	}

	@Test
	void aMissingModsDirectoryIsNotAnError() {
		Decision d = DuplicateModArbiter.arbitrate(Path.of("/nonexistent/mods"), null);

		assertTrue(d.suppressedJars().isEmpty());
		assertFalse(d.suppressed(Path.of("/nonexistent/mods/anything.jar")));
	}

	// ---------------------------------------------------------------- universal jars

	@Test
	void aUniversalJarHandsItsLosingIdentityBackEvenWithNoDuplicatesAtAll() {
		// The common case: nothing is contested, so the cross-jar pass has nothing to say — but the file still
		// declared two loaders and is loaded as one, and the other side has to be able to answer isModLoaded.
		Decision decision = DuplicateModArbiter.arbitrate(
				List.of(new Claim(Path.of("iris-neoforge.jar"), Ecosystem.NEOFORGE, List.of("iris"))),
				List.of(new DuplicateModArbiter.Alias("iris", Ecosystem.FABRIC, "1.11.2")));

		assertTrue(decision.suppressedJars().isEmpty(), "a universal jar is never suppressed — it is one file");
		assertEquals(List.of("iris"), aliasIds(decision, Ecosystem.FABRIC));
	}

	@Test
	void aUniversalJarsAliasUsesTheLosingManifestsOwnId() {
		// JourneyMap declares journeymap to NeoForge and journeymap-wrongloader to Fabric, the latter a deliberate
		// marker so stock Fabric ignores the file. Aliasing the WINNER's id into Fabric would answer a question
		// nobody asked and leave the real one unanswered.
		Decision decision = DuplicateModArbiter.arbitrate(
				List.of(new Claim(Path.of("journeymap-neoforge.jar"), Ecosystem.NEOFORGE, List.of("journeymap"))),
				List.of(new DuplicateModArbiter.Alias("journeymap-wrongloader", Ecosystem.FABRIC, "6.0.1")));

		assertEquals(List.of("journeymap-wrongloader"), aliasIds(decision, Ecosystem.FABRIC));
	}

	@Test
	void universalAliasesSurviveAlongsideCrossJarOnes() {
		Decision decision = DuplicateModArbiter.arbitrate(
				List.of(new Claim(Path.of("sodium-fabric.jar"), Ecosystem.FABRIC, List.of("sodium")),
						new Claim(Path.of("sodium-neoforge.jar"), Ecosystem.NEOFORGE, List.of("sodium"))),
				List.of(new DuplicateModArbiter.Alias("iris", Ecosystem.FABRIC, "1.11.2")));

		// Two aliases in total: iris from the universal jar, and sodium handed back to whichever side lost it.
		assertEquals(2, decision.aliases().size());
		assertTrue(aliasIds(decision, Ecosystem.FABRIC).contains("iris"),
				"the universal alias must not be lost when a cross-jar duplicate also exists");
		assertEquals(1, aliasIds(decision, Ecosystem.FABRIC).size() + aliasIds(decision, Ecosystem.NEOFORGE).size()
				- 1, "exactly one side loses sodium");
	}

	/**
	 * Create Fly (Fabric, com.zurrtum.create) and Create: Adapted (NeoForge, com.simibubi.create) both declare the id
	 * {@code create} and share no class: two different mods, not two builds of one. Rescue exists for the second
	 * shape, where a mod on the losing side links a handful of platform classes the winner lacks. Offered here, the
	 * whole losing port became loadable class by class, its static initialisers running against a game the other port
	 * had already set up. Measured by class names only, with a pair that does share its common half as the control.
	 */
	@Test
	void twoIndependentImplementationsOfOneIdNeverLendEachOtherClasses(@org.junit.jupiter.api.io.TempDir Path dir)
			throws Exception {
		ArbitratedAwayClasses.reset();
		Path mods = java.nio.file.Files.createDirectories(dir.resolve("independent").resolve("mods"));
		// Both ports also carry a library another loaded mod serves, and one the launch classpath serves (ASM is on the
		// test classpath): classes both happen to bundle are not a shared half, and must not make them "one mod".
		String library = "org/thirdparty/Util", launch = "org/objectweb/asm/ClassReader";
		modJar(mods.resolve("thirdparty.jar"), Ecosystem.FABRIC, "thirdparty", library);
		Path fly = modJar(mods.resolve("portx-fabric.jar"), Ecosystem.FABRIC, "portx", "com/flyport/portx/AllBlocks", "com/flyport/portx/Api", library, launch);
		Path adapted = modJar(mods.resolve("portx-neoforge.jar"), Ecosystem.NEOFORGE, "portx", "com/adaptedport/portx/AllBlocks", library, launch);
		Decision decision = DuplicateModArbiter.arbitrate(mods, net.fabricmc.api.EnvType.SERVER);
		assertFalse(decision.suppressed(adapted));
		assertTrue(decision.suppressed(fly), "one id, one jar");
		assertFalse(decision.rescueJars().contains(fly.toAbsolutePath()),
				"a port that shares no class with the one that loaded is not its other build: " + decision.rescueJars());
		assertEquals(Map.of(fly.toAbsolutePath().normalize(), adapted.toAbsolutePath().normalize()), decision.independent());
		assertEquals(ArbitratedAwayClasses.Kind.INDEPENDENT, ArbitratedAwayClasses.lost("com.flyport.portx.Api").kind(),
				"a mixin on the other port's class is named as written for a different mod");
		assertTrue(net.forbric.api.CompatibilityFindings.all().stream().anyMatch(f -> f.id().equals("arbitration:independent:portx")
				&& f.confidence() == net.forbric.api.CompatibilityFinding.Confidence.SUSPECTED),
				"the pair is said once, as a note that marks nothing: " + net.forbric.api.CompatibilityFindings.all());
		assertTrue(net.forbric.api.CompatibilityFindings.confirmedRequired().isEmpty());

		DuplicateModArbiter.reset();
		ArbitratedAwayClasses.reset();
		Path shared = java.nio.file.Files.createDirectories(dir.resolve("builds").resolve("mods"));
		Path fabricBuild = modJar(shared.resolve("lib-fabric.jar"), Ecosystem.FABRIC, "lib", "com/lib/Common", "com/lib/fabric/Glue");
		modJar(shared.resolve("lib-neoforge.jar"), Ecosystem.NEOFORGE, "lib", "com/lib/Common", "com/lib/neoforge/Glue");
		Decision builds = DuplicateModArbiter.arbitrate(shared, net.fabricmc.api.EnvType.SERVER);
		assertTrue(builds.suppressed(fabricBuild));
		assertTrue(builds.rescueJars().contains(fabricBuild.toAbsolutePath()),
				"two builds of one mod still lend their platform glue: " + builds.rescueJars());
		assertTrue(builds.independent().isEmpty());
		assertEquals(ArbitratedAwayClasses.Kind.BUILD, ArbitratedAwayClasses.lost("com.lib.fabric.Glue").kind());

		// Thin platform wrappers of one mod can share no class at all, but they share the author's namespace.
		DuplicateModArbiter.reset();
		Path wrappers = java.nio.file.Files.createDirectories(dir.resolve("wrappers").resolve("mods"));
		Path fabricWrapper = modJar(wrappers.resolve("wrap-fabric.jar"), Ecosystem.FABRIC, "wrap", "io/wrap/fabric/Init");
		modJar(wrappers.resolve("wrap-neoforge.jar"), Ecosystem.NEOFORGE, "wrap", "io/wrap/neoforge/Init");
		Decision thin = DuplicateModArbiter.arbitrate(wrappers, net.fabricmc.api.EnvType.SERVER);
		assertTrue(thin.suppressed(fabricWrapper));
		assertTrue(thin.independent().isEmpty(), "one namespace is one mod's: " + thin.independent());
		assertTrue(thin.rescueJars().contains(fabricWrapper.toAbsolutePath()), thin.rescueJars().toString());
		ArbitratedAwayClasses.reset();
	}

	/** A mod jar of {@code ecosystem} declaring {@code id}, with real (empty) classes so the contract scan can read them. */
	private static Path modJar(Path file, Ecosystem ecosystem, String id, String... classes) throws Exception {
		try (java.io.OutputStream out = java.nio.file.Files.newOutputStream(file);
				java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(out)) {
			zip.putNextEntry(new java.util.zip.ZipEntry(ecosystem == Ecosystem.FABRIC ? "fabric.mod.json" : "META-INF/neoforge.mods.toml"));
			zip.write((ecosystem == Ecosystem.FABRIC ? "{\"schemaVersion\":1,\"id\":\"" + id + "\",\"version\":\"1\"}"
					: "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"" + id + "\"\nversion=\"1\"\n")
					.getBytes(java.nio.charset.StandardCharsets.UTF_8));
			zip.closeEntry();
			for (String c : classes) {
				org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(0);
				writer.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC, c, null, "java/lang/Object", null);
				writer.visitEnd();
				zip.putNextEntry(new java.util.zip.ZipEntry(c + ".class"));
				zip.write(writer.toByteArray());
				zip.closeEntry();
			}
		}
		return file;
	}

	private static List<String> aliasIds(Decision decision, Ecosystem ecosystem) {
		return decision.aliasesFor(ecosystem).stream().map(DuplicateModArbiter.Alias::modId).sorted().toList();
	}
}
