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

package net.forbric.kernel.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.api.metadata.ModDependency.Kind;
import net.fabricmc.loader.impl.metadata.DependencyOverrides;
import net.fabricmc.loader.impl.metadata.LoaderModMetadata;
import net.fabricmc.loader.impl.metadata.ModMetadataParser;
import net.fabricmc.loader.impl.metadata.VersionOverrides;

import net.forbric.api.DiscoveredMod;
import net.forbric.api.UnifiedDependency;
import net.forbric.kernel.ExpectCaught;
import net.forbric.kernel.metadata.fabric.FabricModJsonReader;

/**
 * Fabric Loader's two metadata override tables: {@code config/fabric_loader_dependencies.json}, which a player edits to
 * relax, drop or add a mod's dependencies, and {@code -Dfabric.debug.replaceVersion=id:version,...}. Fabric Loader
 * applies both to every {@code fabric.mod.json} it parses, before anything reads the result; the kernel read neither.
 *
 * <p>The semantics are fabric-loader 0.19.5's, read from its bytecode: per mod id and per dependency kind, a key
 * without prefix replaces every dependency of that kind, {@code -kind} removes the named ids (their ranges are
 * ignored) and {@code +kind} adds; a kind that has a replacement ignores its {@code -}/{@code +} keys, and removal runs
 * before addition. Nothing here knows any mod: the override is keyed by whatever id the player wrote.
 */
class FabricDependencyOverridesTest {
	private static final String MOD_A = """
			{
			  "schemaVersion": 1,
			  "id": "a",
			  "version": "1.0.0",
			  "depends": {"b": "*", "fabricloader": ">=0.18"},
			  "recommends": {"r": "*"}
			}
			""";

	@TempDir
	Path gameDir;

	@AfterEach
	void forgetTheBootTables() {
		FabricMetadataOverrides.reset();
	}

	private Path config(String json) throws IOException {
		Path configDir = Files.createDirectories(gameDir.resolve("config"));
		Files.writeString(configDir.resolve("fabric_loader_dependencies.json"), json);
		return configDir;
	}

	private static LoaderModMetadata parse(String json, VersionOverrides versions, DependencyOverrides dependencies) {
		return ModMetadataParser.parseMetadata(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)), "a.jar",
				List.of(), versions, dependencies, false);
	}

	private static boolean has(LoaderModMetadata metadata, Kind kind, String id) {
		for (ModDependency dependency : metadata.getDependencies()) {
			if (dependency.getKind() == kind && dependency.getModId().equals(id)) return true;
		}
		return false;
	}

	@Test
	void aRemovalAndAnAdditionFromTheFileReachTheParsedMetadata() throws IOException {
		Path configDir = config("""
				{"version": 1, "overrides": {"a": {"-depends": {"b": "*"}, "+breaks": {"c": "*"}}}}
				""");

		LoaderModMetadata a = parse(MOD_A, new VersionOverrides(), new DependencyOverrides(configDir));

		assertFalse(has(a, Kind.DEPENDS, "b"), "the override removed a's dependency on b: " + a.getDependencies());
		assertTrue(has(a, Kind.BREAKS, "c"), "the override added a 'breaks c': " + a.getDependencies());
		assertTrue(has(a, Kind.DEPENDS, "fabricloader"), "a removal names ids, it does not clear the kind");
		assertTrue(has(a, Kind.RECOMMENDS, "r"), "another kind is untouched");
	}

	@Test
	void aKeyWithoutPrefixReplacesTheWholeKindAndWinsOverItsPrefixedKeys() throws IOException {
		Path configDir = config("""
				{"version": 1, "overrides": {"a": {
				  "+depends": {"ignored-add": "*"},
				  "depends": {"x": [">=2", "1.5"]},
				  "-depends": {"x": "*"}
				}}}
				""");

		LoaderModMetadata a = parse(MOD_A, new VersionOverrides(), new DependencyOverrides(configDir));

		List<String> depends = a.getDependencies().stream().filter(d -> d.getKind() == Kind.DEPENDS)
				.map(ModDependency::getModId).toList();
		assertEquals(List.of("x"), depends, "Fabric Loader keeps only the replacement for a kind that has one");
		ModDependency x = a.getDependencies().stream().filter(d -> d.getModId().equals("x")).findFirst().orElseThrow();
		assertEquals(List.of(">=2", "1.5"), ((KernelMetadataSupport.SimpleModDependency) x).getConstraints());
		assertTrue(has(a, Kind.RECOMMENDS, "r"));
	}

	@Test
	void anEmptyReplacementClearsTheKind() throws IOException {
		Path configDir = config("""
				{"version": 1, "overrides": {"a": {"depends": {}}}}
				""");

		LoaderModMetadata a = parse(MOD_A, new VersionOverrides(), new DependencyOverrides(configDir));

		assertTrue(a.getDependencies().stream().noneMatch(d -> d.getKind() == Kind.DEPENDS), a.getDependencies().toString());
		assertTrue(has(a, Kind.RECOMMENDS, "r"));
	}

	@Test
	void anOverrideForAnotherIdChangesNothing() throws IOException {
		Path configDir = config("""
				{"version": 1, "overrides": {"not-a": {"-depends": {"b": "*"}}}}
				""");

		LoaderModMetadata a = parse(MOD_A, new VersionOverrides(), new DependencyOverrides(configDir));

		assertTrue(has(a, Kind.DEPENDS, "b"));
		assertEquals(3, a.getDependencies().size());
	}

	@Test
	void replaceVersionChangesTheVersionOfTheNamedMod() {
		String previous = System.getProperty("fabric.debug.replaceVersion");
		System.setProperty("fabric.debug.replaceVersion", "other:3.0.0,a:9.9.9");
		try {
			LoaderModMetadata a = parse(MOD_A, new VersionOverrides(), new DependencyOverrides(gameDir.resolve("config")));

			assertEquals("9.9.9", a.getVersion().getFriendlyString());
		} finally {
			if (previous == null) System.clearProperty("fabric.debug.replaceVersion");
			else System.setProperty("fabric.debug.replaceVersion", previous);
		}
	}

	@Test
	@ExpectCaught("fabric_loader_dependencies.json")
	void aFileFabricLoaderWouldRejectIsIgnoredWholeAndSaidSo() throws IOException {
		// Fabric Loader refuses to start on this; the kernel loads the mods as they declare themselves, and says why.
		Path configDir = config("""
				{"version": 2, "overrides": {"a": {"-depends": {"b": "*"}}}}
				""");

		LoaderModMetadata a = parse(MOD_A, new VersionOverrides(), new DependencyOverrides(configDir));

		assertTrue(has(a, Kind.DEPENDS, "b"));
	}

	/**
	 * The boot's tables reach both readers every part of the boot goes through: the full one (arbitration, the
	 * nested-candidate plan, discovery, the audit through the registered containers, a mod's getDependencies()) and the
	 * discovery layer's (the nested-requirement rule, the audit's index of nested providers).
	 */
	@Test
	void theTablesTheBootLoadedReachBothReaders() throws IOException {
		config("""
				{"version": 1, "overrides": {"override-probe": {"-depends": {"b": "*"}, "+depends": {"d": ">=2"}, "+breaks": {"c": "*"}}}}
				""");
		String probe = """
				{"schemaVersion": 1, "id": "override-probe", "version": "1.0.0", "depends": {"b": "*", "e": ["1.x", "2.x"]}}
				""";
		String previous = System.getProperty("fabric.debug.replaceVersion");
		System.setProperty("fabric.debug.replaceVersion", "override-probe:7.0.0");
		try {
			FabricMetadataOverrides.load(gameDir);
		} finally {
			if (previous == null) System.clearProperty("fabric.debug.replaceVersion");
			else System.setProperty("fabric.debug.replaceVersion", previous);
		}

		KernelModMetadata full = FabricModMetadataParser.read(new StringReader(probe));
		assertEquals("7.0.0", full.getVersion().getFriendlyString());
		assertFalse(has(full, Kind.DEPENDS, "b"), full.getDependencies().toString());
		assertTrue(has(full, Kind.DEPENDS, "d"));
		assertTrue(has(full, Kind.DEPENDS, "e"));
		assertTrue(has(full, Kind.BREAKS, "c"));

		DiscoveredMod discovered = FabricModJsonReader.read(new StringReader(probe), "probe.jar");
		assertEquals("7.0.0", discovered.getVersion());
		assertEquals(Set.of("e", "d"), discovered.getDependencies().stream().map(UnifiedDependency::getModId)
				.collect(Collectors.toSet()), "the discovery reader carries depends only, overridden the same way");
		UnifiedDependency e = discovered.getDependencies().stream().filter(dep -> dep.getModId().equals("e"))
				.findFirst().orElseThrow();
		assertEquals("1.x || 2.x", e.getVersionConstraint(), "an untouched requirement keeps its declared ranges");

		KernelModMetadata declared = FabricModMetadataParser.readDeclared(new ByteArrayInputStream(
				probe.getBytes(StandardCharsets.UTF_8)));
		assertTrue(has(declared, Kind.DEPENDS, "b"), "readDeclared is what the jar says");
		assertEquals("1.0.0", declared.getVersion().getFriendlyString());

		KernelModMetadata other = FabricModMetadataParser.read(new StringReader(MOD_A));
		assertTrue(has(other, Kind.DEPENDS, "b"), "a mod the tables do not name is read as declared");
		assertEquals("1.0.0", other.getVersion().getFriendlyString());
	}

	@Test
	void beforeTheBootLoadsTheTablesTheReadersOverrideNothing() throws IOException {
		config("""
				{"version": 1, "overrides": {"a": {"-depends": {"b": "*"}}}}
				""");

		assertTrue(has(FabricModMetadataParser.read(new StringReader(MOD_A)), Kind.DEPENDS, "b"));
	}

	@Test
	@ExpectCaught("fabric.debug.replaceVersion")
	void aReplaceVersionFabricLoaderWouldRejectIsIgnoredWholeAndSaidSo() {
		String previous = System.getProperty("fabric.debug.replaceVersion");
		System.setProperty("fabric.debug.replaceVersion", "a:2.0.0,nocolon");
		try {
			LoaderModMetadata a = parse(MOD_A, new VersionOverrides(), DependencyOverrides.none());

			assertEquals("1.0.0", a.getVersion().getFriendlyString());
		} finally {
			if (previous == null) System.clearProperty("fabric.debug.replaceVersion");
			else System.setProperty("fabric.debug.replaceVersion", previous);
		}
	}
}
