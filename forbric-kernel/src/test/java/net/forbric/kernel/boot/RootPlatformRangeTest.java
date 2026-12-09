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
import net.forbric.api.ModCatalog;
import net.forbric.kernel.discovery.MetadataFailures;
import net.forbric.kernel.metadata.forge.EcosystemVersions;
import net.forbric.kernel.ui.DialogLang;

/**
 * Root mods whose declared platform version range ({@code minecraft}, {@code java}, or {@code neoforge}) excludes the
 * running instance are refused with a {@link MetadataFailures.Lost} row and a confirmed required finding, rather than
 * silently loaded into a later crash.
 */
@ResourceLock("ModCatalog")
@ResourceLock("system-properties")
class RootPlatformRangeTest {
	@TempDir Path root;

	@BeforeEach
	@AfterEach
	void reset() {
		DuplicateModArbiter.reset();
		MultiLoaderArbiter.reset();
		MetadataFailures.reset();
		CompatibilityFindings.reset();
		EcosystemVersions.reset();
		DependencyAudit.reset();
		ModCatalog.publish(List.of());
		System.clearProperty(DialogLang.SWITCH);
		System.clearProperty(EcosystemVersions.ROOT_PLATFORM_RANGE_SWITCH);
	}

	@Test
	void aFabricRootModForAnotherMinecraftVersionIsRefusedWithLostRowAndFinding() throws Exception {
		Path mods = Files.createDirectories(root.resolve("mods"));
		Path oldFabric = writeJar(mods.resolve("old-fabric.jar"), "fabric.mod.json", """
				{"schemaVersion":1,"id":"oldfabric","version":"1.0.0","name":"Old Fabric Mod","environment":"*",
				 "depends":{"fabricloader":">=0.15.0","minecraft":"1.21.1"}}
				""");

		DuplicateModArbiter.Decision decision = DuplicateModArbiter.arbitrate(mods, EnvType.SERVER, "26.2");
		assertTrue(decision.suppressed(oldFabric), "wrong-MC root Fabric mod should not be loaded");
		NestedCandidatePlan plan = DuplicateModArbiter.currentPlan();
		assertTrue(plan == null || !plan.selected().contains(oldFabric.toAbsolutePath()), "must not be selected");

		System.setProperty(DialogLang.SWITCH, "en");
		MetadataFailures.recordFindings(path -> null, List.of(), mods, path -> false, DuplicateModArbiter::loadedClaimant);
		assertEquals(1, MetadataFailures.lost().size(), () -> "expected a Lost row: " + MetadataFailures.lost());
		List<CompatibilityFinding> required = CompatibilityFindings.confirmedRequired();
		assertEquals(1, required.size(), () -> "expected a confirmed required finding: " + CompatibilityFindings.all());
		assertTrue(required.get(0).detail().contains("1.21.1") && required.get(0).detail().contains("26.2"),
				required.get(0).detail());
	}

	@Test
	void aNeoForgeRootModForAnotherMinecraftVersionIsRefusedWithLostRowAndFinding() throws Exception {
		Path mods = Files.createDirectories(root.resolve("mods"));
		Path carrier = writeJar(root.resolve("neoforge-runtime.jar"), "META-INF/neoforge.mods.toml", """
				modLoader="javafml"
				loaderVersion="[1,)"
				license="LGPL"
				[[mods]]
				modId="neoforge"
				version="26.2.0.93"
				""");
		EcosystemVersions.record(List.of(carrier));
		Path oldNeo = writeJar(mods.resolve("old-neo.jar"), "META-INF/neoforge.mods.toml", """
				modLoader="lowcodefml"
				loaderVersion="[1,)"
				license="CC0"
				[[mods]]
				modId="oldneo"
				version="1.0.0"
				displayName="Old Neo Mod"
				[[dependencies.oldneo]]
				modId="minecraft"
				type="required"
				versionRange="[1.21.1,1.21.2)"
				ordering="NONE"
				side="BOTH"
				[[dependencies.oldneo]]
				modId="neoforge"
				type="required"
				versionRange="[21.1,21.2)"
				ordering="NONE"
				side="BOTH"
				""");

		DuplicateModArbiter.Decision decision = DuplicateModArbiter.arbitrate(mods, EnvType.SERVER, "26.2");
		assertTrue(decision.suppressed(oldNeo), "wrong-MC/NeoForge root mod should not be loaded");
		NestedCandidatePlan plan = DuplicateModArbiter.currentPlan();
		assertTrue(plan == null || !plan.selected().contains(oldNeo.toAbsolutePath()), "must not be selected");

		System.setProperty(DialogLang.SWITCH, "en");
		MetadataFailures.recordFindings(path -> null, List.of(), mods, path -> false, DuplicateModArbiter::loadedClaimant);
		assertEquals(1, MetadataFailures.lost().size(), () -> "expected a Lost row: " + MetadataFailures.lost());
		List<CompatibilityFinding> required = CompatibilityFindings.confirmedRequired();
		assertEquals(1, required.size(), () -> "expected a confirmed required finding: " + CompatibilityFindings.all());
		assertEquals("oldneo", required.get(0).modId());
	}

	@Test
	void aRootModForThisGameVersionLoadsNormally() throws Exception {
		Path mods = Files.createDirectories(root.resolve("mods"));
		Path carrier = writeJar(root.resolve("neoforge-runtime.jar"), "META-INF/neoforge.mods.toml", """
				modLoader="javafml"
				loaderVersion="[1,)"
				license="LGPL"
				[[mods]]
				modId="neoforge"
				version="26.2.0.93"
				""");
		EcosystemVersions.record(List.of(carrier), "26.2");
		Path okFabric = writeJar(mods.resolve("ok-fabric.jar"), "fabric.mod.json", """
				{"schemaVersion":1,"id":"okfabric","version":"1.0.0","environment":"*","depends":{"minecraft":">=26.2"}}
				""");
		Path okNeo = writeJar(mods.resolve("ok-neo.jar"), "META-INF/neoforge.mods.toml", """
				modLoader="lowcodefml"
				loaderVersion="[1,)"
				license="CC0"
				[[mods]]
				modId="okneo"
				version="1.0.0"
				[[dependencies.okneo]]
				modId="minecraft"
				type="required"
				versionRange="[26.2,26.3)"
				ordering="NONE"
				side="BOTH"
				[[dependencies.okneo]]
				modId="neoforge"
				type="required"
				versionRange="[26.2.0.1,)"
				ordering="NONE"
				side="BOTH"
				""");

		DuplicateModArbiter.Decision decision = DuplicateModArbiter.arbitrate(mods, EnvType.SERVER, "26.2");
		assertFalse(decision.suppressed(okFabric));
		assertFalse(decision.suppressed(okNeo));
		MetadataFailures.recordFindings(path -> null, List.of(), mods, path -> false, DuplicateModArbiter::loadedClaimant);
		assertTrue(MetadataFailures.lost().isEmpty());
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
	}

	@Test
	void aWrongGameDuplicateSupersededByACurrentBuildIsOnlyNoted() throws Exception {
		Path mods = Files.createDirectories(root.resolve("mods"));
		Path oldBuild = writeJar(mods.resolve("demo-121.jar"), "fabric.mod.json", """
				{"schemaVersion":1,"id":"demo","version":"1.0.0","name":"Demo","environment":"*","depends":{"minecraft":"1.21.1"}}
				""");
		Path currentBuild = writeJar(mods.resolve("demo-262.jar"), "META-INF/neoforge.mods.toml", """
				modLoader="lowcodefml"
				loaderVersion="[1,)"
				license="CC0"
				[[mods]]
				modId="demo"
				version="2.0.0"
				[[dependencies.demo]]
				modId="minecraft"
				type="required"
				versionRange="[26.2,26.3)"
				ordering="NONE"
				side="BOTH"
				""");

		DuplicateModArbiter.Decision decision = DuplicateModArbiter.arbitrate(mods, EnvType.SERVER, "26.2");
		assertTrue(decision.suppressed(oldBuild));
		assertFalse(decision.suppressed(currentBuild));

		System.setProperty(DialogLang.SWITCH, "en");
		MetadataFailures.recordFindings(path -> null, List.of(), mods,
				jar -> decision.suppressed(jar) && !MetadataFailures.wrongGame(jar), DuplicateModArbiter::loadedClaimant);
		assertTrue(MetadataFailures.lost().isEmpty(), "superseded wrong-game duplicate should not be Lost");
		assertTrue(CompatibilityFindings.confirmedRequired().isEmpty(), "superseded wrong-game duplicate should not stop boot");
		assertEquals(1, CompatibilityFindings.suspected().size());
	}

	@Test
	void theLoadOverrideKeepsTheWrongGameModAndMakesTheAuditSummaryHonest() throws Exception {
		System.setProperty(EcosystemVersions.ROOT_PLATFORM_RANGE_SWITCH, "load");
		Path mods = Files.createDirectories(root.resolve("mods"));
		Path oldFabric = writeJar(mods.resolve("old-fabric.jar"), "fabric.mod.json", """
				{"schemaVersion":1,"id":"oldfabric","version":"1.0.0","environment":"*","depends":{"minecraft":"1.21.1"}}
				""");

		DuplicateModArbiter.Decision decision = DuplicateModArbiter.arbitrate(mods, EnvType.SERVER, "26.2");
		assertFalse(decision.suppressed(oldFabric));
		assertTrue(EcosystemVersions.hasMismatches());

		String log = KernelLoadReportTest.capture(() -> DependencyAudit.report(List.of(
				new net.forbric.api.DiscoveredMod(net.forbric.api.Ecosystem.FABRIC, "oldfabric", "1.0.0", "Old Fabric",
						List.of(new net.forbric.api.UnifiedDependency("minecraft", "1.21.1", true)),
						List.of(), null, oldFabric.toString())), List.of(), net.forbric.api.Side.DEDICATED_SERVER));
		assertTrue(log.contains("platform version mismatches were reported separately"), log);
		assertFalse(log.contains("every hard dependency of 1 mod(s) is present and in range."), log);
	}

	@Test
	void aRefusedOnlyPackStillPublishesItsLostRowsToModCatalog() throws Exception {
		Path mods = Files.createDirectories(root.resolve("mods"));
		writeJar(mods.resolve("old-fabric.jar"), "fabric.mod.json", """
				{"schemaVersion":1,"id":"oldfabric","version":"1.0.0","name":"Old Fabric","environment":"*","depends":{"minecraft":"1.21.1"}}
				""");
		DuplicateModArbiter.Decision decision = DuplicateModArbiter.arbitrate(mods, EnvType.SERVER, "26.2");
		System.setProperty(DialogLang.SWITCH, "en");
		MetadataFailures.recordFindings(path -> null, List.of(), mods,
				jar -> decision.suppressed(jar) && !MetadataFailures.wrongGame(jar), DuplicateModArbiter::loadedClaimant);

		KernelModCatalog.publish(List.of(), mods);
		assertEquals(1, ModCatalog.everything().size(), () -> "expected refused row in ModCatalog: " + ModCatalog.everything());
		assertTrue(ModCatalog.everything().get(0).refused());
		assertEquals("oldfabric", ModCatalog.everything().get(0).modId());
	}

	private static Path writeJar(Path jar, String entry, String content) throws Exception {
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			zip.putNextEntry(new ZipEntry(entry));
			zip.write(content.getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
		}
		return jar;
	}
}
