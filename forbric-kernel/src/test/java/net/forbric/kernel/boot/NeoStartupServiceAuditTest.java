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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import net.fabricmc.api.EnvType;
import net.forbric.api.CompatibilityFindings;
import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.api.ModCatalog;
import net.forbric.kernel.discovery.EarlyServiceJars;
import net.forbric.kernel.discovery.MetadataFailures;

/**
 * A NeoForge jar listing a startup service FML runs and Forbric does not (a file locator, a class processor) is named,
 * and its mods are marked DEGRADED: part of the mod did not run. Before this audit such a jar loaded with no word at all.
 */
@ResourceLock("ModCatalog") @ResourceLock("system-properties")
class NeoStartupServiceAuditTest {
	private static final String SERVICES = "META-INF/services/net.neoforged.neoforgespi.";

	@TempDir Path root;

	@BeforeEach @AfterEach void reset() {
		DuplicateModArbiter.reset(); MultiLoaderArbiter.reset(); CompatibilityFindings.reset(); MetadataFailures.reset();
		EarlyServiceJars.reset();
		ModCatalog.publish(List.of());
	}

	@Test void aJarListingAnUnrunStartupServiceIsNamedAndItsModsMarked() throws Exception {
		Path processor = install("processor.jar", jar("processor", Map.of(SERVICES + "transformation.ClassProcessorProvider", "p.Provider\n"), false));
		Path window = install("window.jar", jar("window", Map.of(SERVICES + "earlywindow.GraphicsBootstrapper", "w.Boot\n"), false));
		Path language = install("language.jar", jar("language", Map.of(SERVICES + "language.IModLanguageLoader", "l.Loader\n"), false));
		Path plain = install("plain.jar", jar("plain", Map.of(), false));
		// An early-service wrapper whose locator adds its own mod: the mod it carries is the one marked.
		Path wrapper = install("wrapper.jar", jar("wrapper_dummy", Map.of(SERVICES + "locating.IDependencyLocator", "c.Locator\n"), true));
		DuplicateModArbiter.arbitrate(mods(), EnvType.SERVER);
		publishCatalog();

		List<NeoStartupServiceAudit.Finding> found = NeoStartupServiceAudit.report(List.of(processor, window, language, plain, wrapper),
				jar -> MultiLoaderArbiter.claimOf(jar).ownedBy(Ecosystem.NEOFORGE));

		assertEquals(List.of(processor, wrapper), found.stream().map(NeoStartupServiceAudit.Finding::jar).toList(),
				"a GraphicsBootstrapper runs, a language loader is named where its manifest is read, and a jar listing "
						+ "nothing is not named");
		assertEquals(ModCatalog.Status.DEGRADED, status("processor"));
		assertTrue(detail("processor").contains("ClassProcessorProvider"), detail("processor"));
		assertEquals(ModCatalog.Status.OK, status("language"));
		assertEquals(ModCatalog.Status.OK, status("plain"));
		assertEquals(ModCatalog.Status.DEGRADED, status("inner"), "the wrapper's locator is its carried mod's");
		assertTrue(detail("inner").contains("IDependencyLocator"), detail("inner"));
	}

	/**
	 * An audit that knows a jar only by its file name (the ABI audit, an access directive's source) reaches the mods an
	 * early-service wrapper carries the same way: the wrapper has no row of its own, so marking it by name alone was lost.
	 */
	@Test void aFindingNamingTheWrapperByFileNameLandsOnTheModItCarries() throws Exception {
		install("wrapper.jar", jar("wrapper_dummy", Map.of(SERVICES + "earlywindow.GraphicsBootstrapper", "w.Boot\n"), true));
		install("plain.jar", jar("plain", Map.of(), false));
		DuplicateModArbiter.arbitrate(mods(), EnvType.SERVER);
		publishCatalog();

		KernelModCatalog.markByJar("wrapper.jar", ModCatalog.Status.DEGRADED, "compiled against a different NeoForge");
		KernelModCatalog.markByJar("nowhere.jar", ModCatalog.Status.DEGRADED, "invents nothing");

		assertEquals(ModCatalog.Status.DEGRADED, status("inner"), "the wrapper's own classes are its carried mod's");
		assertTrue(detail("inner").contains("compiled against a different NeoForge"), detail("inner"));
		assertEquals(ModCatalog.Status.OK, status("plain"));
	}

	/** A jar another family owns is not looked at: its NeoForge services would not run on that loader either. */
	@Test void aJarNotOwnedByNeoForgeIsNotLookedAt() throws Exception {
		Path processor = install("processor.jar", jar("processor", Map.of(SERVICES + "transformation.ClassProcessor", "p.P\n"), false));
		assertEquals(List.of(), NeoStartupServiceAudit.report(List.of(processor), jar -> false));
	}

	private void publishCatalog() throws Exception {
		List<DiscoveredMod> mods = new ArrayList<>(PassiveSeeder.arbitratedForgeFamilyMods(mods()));
		mods.addAll(PassiveSeeder.arbitratedNestedForgeFamilyMods(DuplicateModArbiter.currentPlan().nestedFiles(),
				new java.util.HashSet<>()));
		KernelModCatalog.publish(mods, mods());
	}

	private static ModCatalog.Status status(String id) {
		return entry(id).status();
	}

	private static String detail(String id) {
		return entry(id).statusDetail();
	}

	private static ModCatalog.Entry entry(String id) {
		return ModCatalog.everything().stream().filter(e -> e.modId().equals(id)).findFirst()
				.orElseThrow(() -> new AssertionError(id + " not in " + ModCatalog.everything()));
	}

	private Path mods() throws Exception {
		return Files.createDirectories(root.resolve("mods"));
	}

	private Path install(String name, byte[] bytes) throws Exception {
		return Files.write(mods().resolve(name), bytes);
	}

	/** A NeoForge jar declaring {@code id}, listing {@code services}; with {@code inner}, carrying mod {@code inner}. */
	private static byte[] jar(String id, Map<String, String> services, boolean inner) throws Exception {
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("META-INF/neoforge.mods.toml", toml(id).getBytes(StandardCharsets.UTF_8));
		for (var service : services.entrySet()) entries.put(service.getKey(), service.getValue().getBytes(StandardCharsets.UTF_8));
		if (inner) entries.put("META-INF/jarjar/inner.jar", zip(Map.of("META-INF/neoforge.mods.toml", toml("inner").getBytes(StandardCharsets.UTF_8))));
		return zip(entries);
	}

	private static String toml(String id) {
		return "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"" + id + "\"\nversion=\"1.0\"\n";
	}

	private static byte[] zip(Map<String, byte[]> resources) throws Exception {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
			for (var entry : new TreeMap<>(resources).entrySet()) {
				ZipEntry part = new ZipEntry(entry.getKey());
				part.setTime(0);
				zip.putNextEntry(part);
				zip.write(entry.getValue());
				zip.closeEntry();
			}
		}
		return bytes.toByteArray();
	}
}
