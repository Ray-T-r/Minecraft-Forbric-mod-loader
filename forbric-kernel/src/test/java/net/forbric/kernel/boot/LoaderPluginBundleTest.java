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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;
import net.forbric.api.ModCatalog;
import net.forbric.kernel.discovery.MetadataFailures;
import net.forbric.kernel.ui.DialogLang;

/**
 * A NeoForge loader plug-in — a jar with no mod manifest of its own whose services extend FML's discovery or transform
 * classes (Sinytra Connector's shape), holding its mod in its JarJar — is refused, not loaded as a library bundle.
 *
 * <p>Taken as a bundle, its JarJar mod was constructed without the plug-in: the root's classes never reach the class path
 * (it is not a mod jar) and its services never run, so the mod died on {@code NoClassDefFoundError} for a class of the
 * root, and the boot went down naming only the mod inside. Genuine FML runs the plug-in first; Forbric does not run
 * loader plug-ins, so the honest answer is the refusal path a MinecraftForge build takes: a Lost row and a confirmed,
 * required finding that names the services. A runtime bundle listing a language loader alone (kotlinforforge's shape)
 * is not a plug-in and still loads.
 */
@ResourceLock("ModCatalog") @ResourceLock("system-properties")
class LoaderPluginBundleTest {
	@TempDir Path root;

	@BeforeEach @AfterEach void reset() {
		DuplicateModArbiter.reset(); MultiLoaderArbiter.reset(); CompatibilityFindings.reset(); MetadataFailures.reset();
		ModCatalog.publish(List.of());
		System.clearProperty(DialogLang.SWITCH);
	}

	/** RED before the fix: the bundle was taken as a library bundle and its mod planned for loading. */
	@Test void aLoaderPluginBundleIsRefusedAndItsModIsNotLoaded() throws Exception {
		Path plugin = install("plugin-bundle.jar", bundle(Map.of(
				"net.neoforged.neoforgespi.locating.IModFileCandidateLocator", "lil.Locator",
				"net.neoforged.neoforgespi.language.IModLanguageLoader", "lil.Locator")));
		decide();
		NestedCandidatePlan plan = DuplicateModArbiter.currentPlan();
		assertTrue(plan == null || !plan.selected().contains(plugin.toAbsolutePath()), "the plug-in is no candidate");
		assertEquals(List.of(), plan == null ? List.of() : plan.nestedFiles(), "nor is the mod that needs it");

		System.setProperty(DialogLang.SWITCH, "en");
		MetadataFailures.recordFindings(path -> null, List.of(), mods(), path -> false);
		assertEquals(1, MetadataFailures.lost().size(), "a Lost row, as any installed jar that does not load");
		List<CompatibilityFinding> required = CompatibilityFindings.confirmedRequired();
		assertEquals(1, required.size(), "a confirmed, required finding: " + required);
		assertTrue(required.get(0).detail().contains("IModFileCandidateLocator"), required.get(0).detail());
	}

	/** Twin: a runtime bundle whose only service is a language loader (kotlinforforge's shape) loads as before. */
	@Test void aLanguageBundleIsStillALibraryBundle() throws Exception {
		Path bundle = install("language-bundle.jar", bundle(Map.of(
				"net.neoforged.neoforgespi.language.IModLanguageLoader", "lil.Language")));
		decide();
		NestedCandidatePlan plan = DuplicateModArbiter.currentPlan();
		assertNotNull(plan);
		assertTrue(plan.selected().contains(bundle.toAbsolutePath()));
		assertEquals(1, plan.nestedFiles().size(), "its mod loads");
		MetadataFailures.recordFindings(path -> null, List.of(), mods(), path -> false);
		assertEquals(List.of(), MetadataFailures.lost());
		assertEquals(List.of(), CompatibilityFindings.confirmedRequired());
	}

	/**
	 * Twin: a bundle listing only ModLauncher services of older NeoForge builds. 26.2 has neither SPI and ignores the
	 * listing, so on NeoForge its JarJar mod loads as any bundle's does — and here too.
	 */
	@Test void aBundleListingOnlyRetiredModLauncherServicesIsStillABundle() throws Exception {
		Path bundle = install("legacy-bundle.jar", bundle(Map.of(
				"cpw.mods.modlauncher.api.ITransformationService", "lil.Old",
				"cpw.mods.modlauncher.serviceapi.ILaunchPluginService", "lil.Old")));
		decide();
		NestedCandidatePlan plan = DuplicateModArbiter.currentPlan();
		assertNotNull(plan);
		assertTrue(plan.selected().contains(bundle.toAbsolutePath()));
		assertEquals(1, plan.nestedFiles().size(), "its mod loads");
		MetadataFailures.recordFindings(path -> null, List.of(), mods(), path -> false);
		assertEquals(List.of(), MetadataFailures.lost());
	}

	/** Twin: with a mod manifest of its own the jar is a mod, whatever services it lists — never refused here. */
	@Test void aJarWithItsOwnManifestIsNotRefused() throws Exception {
		Map<String, byte[]> entries = new LinkedHashMap<>(entries(Map.of(
				"net.neoforged.neoforgespi.locating.IDependencyLocator", "lil.Locator")));
		entries.put("META-INF/neoforge.mods.toml", toml("plugged").getBytes(StandardCharsets.UTF_8));
		install("own-manifest.jar", zip(entries));
		decide();
		MetadataFailures.recordFindings(path -> null, List.of(), mods(), path -> false);
		assertEquals(List.of(), MetadataFailures.lost());
		assertFalse(CompatibilityFindings.confirmedRequired().stream().anyMatch(f -> f.detail().contains("IDependencyLocator")));
	}

	private Path mods() throws Exception {
		return Files.createDirectories(root.resolve("mods"));
	}

	private Path install(String name, byte[] bytes) throws Exception {
		return Files.write(mods().resolve(name), bytes);
	}

	private DuplicateModArbiter.Decision decide() throws Exception {
		return DuplicateModArbiter.arbitrate(mods(), EnvType.SERVER);
	}

	/** No root manifest; {@code services} (SPI -> provider); a JarJar mod {@code plugmod} declared in metadata.json. */
	private static byte[] bundle(Map<String, String> services) throws Exception {
		return zip(entries(services));
	}

	private static Map<String, byte[]> entries(Map<String, String> services) throws Exception {
		Map<String, byte[]> outer = new LinkedHashMap<>();
		for (var service : services.entrySet()) {
			outer.put("META-INF/services/" + service.getKey(), (service.getValue() + "\n").getBytes(StandardCharsets.UTF_8));
		}
		outer.put("lil/Shared.class", type("lil/Shared"));
		outer.put("META-INF/jarjar/plugmod.jar", zip(Map.of("META-INF/neoforge.mods.toml",
				toml("plugmod").getBytes(StandardCharsets.UTF_8), "lil/mod/PlugMod.class", type("lil/mod/PlugMod"))));
		outer.put("META-INF/jarjar/metadata.json", ("{\"jars\":[{\"path\":\"META-INF/jarjar/plugmod.jar\",\"identifier\":"
				+ "{\"group\":\"lil\",\"artifact\":\"plugmod\"},\"version\":{\"range\":\"[1,)\",\"artifactVersion\":\"1.0\"}}]}")
				.getBytes(StandardCharsets.UTF_8));
		return outer;
	}

	private static String toml(String id) {
		return "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"" + id + "\"\nversion=\"1.0\"\n";
	}

	private static byte[] type(String name) {
		org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(0);
		writer.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
		writer.visitEnd();
		return writer.toByteArray();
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
