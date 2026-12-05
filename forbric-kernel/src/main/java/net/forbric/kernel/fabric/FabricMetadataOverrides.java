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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.impl.metadata.DependencyOverrides;
import net.fabricmc.loader.impl.metadata.VersionOverrides;

import net.forbric.api.UnifiedDependency;
import net.forbric.kernel.fabric.KernelMetadataSupport.SimpleModDependency;
import net.forbric.kernel.util.ForbricLog;

/**
 * The two override tables Fabric Loader applies to every {@code fabric.mod.json} it parses —
 * {@code config/fabric_loader_dependencies.json} ({@link DependencyOverrides}) and
 * {@code -Dfabric.debug.replaceVersion} ({@link VersionOverrides}) — as this boot applies them.
 *
 * <p>Fabric Loader applies them inside its parser, so everything downstream (the solver, the mod list, a mod's
 * {@code getDependencies()}) only ever sees the overridden metadata. The kernel parses a {@code fabric.mod.json} in
 * many places — duplicate-id arbitration, the nested-candidate plan, discovery, the dependency audit and its launch
 * dialog, entrypoint scans — so the tables are applied where every one of them reads: {@link FabricModMetadataParser#read}
 * and the discovery layer's {@code FabricModJsonReader}. The boot loads them once, before the first of those reads;
 * until it does (and in a unit test that never loads them) nothing is overridden.
 */
public final class FabricMetadataOverrides {
	private static volatile VersionOverrides versions = VersionOverrides.none();
	private static volatile DependencyOverrides dependencies = DependencyOverrides.none();

	private FabricMetadataOverrides() {
	}

	/** Reads both tables for the instance at {@code gameDir} (the file is in its {@code config} directory). */
	public static void load(Path gameDir) {
		VersionOverrides loadedVersions = new VersionOverrides();
		DependencyOverrides loadedDependencies = new DependencyOverrides(gameDir.resolve("config"));
		versions = loadedVersions;
		dependencies = loadedDependencies;

		if (!loadedVersions.isEmpty()) {
			ForbricLog.info("[Forbric/Fabric] -D%s replaces the version of %s", VersionOverrides.PROPERTY,
					String.join(", ", loadedVersions.getAffectedModIds()));
		}
		for (String modId : loadedDependencies.getAffectedModIds()) {
			ForbricLog.info("[Forbric/Fabric] config/%s overrides the dependencies of %s: %s",
					DependencyOverrides.FILE_NAME, modId, loadedDependencies.describe(modId));
		}
	}

	/** Back to overriding nothing, as before {@link #load}. For tests. */
	static void reset() {
		versions = VersionOverrides.none();
		dependencies = DependencyOverrides.none();
	}

	/** {@code metadata} with this boot's tables applied; {@code metadata} itself when they name no such mod. */
	public static KernelModMetadata apply(KernelModMetadata metadata) {
		return apply(metadata, versions, dependencies);
	}

	/** {@code metadata} with the given tables applied (either may be {@code null}: that one overrides nothing). */
	public static KernelModMetadata apply(KernelModMetadata metadata, VersionOverrides versionTable,
			DependencyOverrides dependencyTable) {
		if (metadata == null) return null;
		Version version = versionTable == null ? null : versionTable.replacementFor(metadata.getId());
		Collection<ModDependency> declared = metadata.getDependencies();
		Collection<ModDependency> overridden = dependencyTable == null ? declared
				: dependencyTable.apply(metadata.getId(), declared);
		if (version == null && overridden == declared) return metadata;
		return metadata.withOverrides(version == null ? metadata.getVersion() : version, overridden);
	}

	/** The version string mod {@code modId} is to have: the replacement this boot names, else {@code declared}. */
	public static String version(String modId, String declared) {
		Version replacement = versions.replacementFor(modId);
		return replacement == null ? declared : replacement.getFriendlyString();
	}

	/**
	 * A reader's hard dependencies of {@code modId} ({@code depends}) with this boot's dependency table applied:
	 * {@code declared} itself when the table names no such mod.
	 */
	public static List<UnifiedDependency> hardDependencies(String modId, List<UnifiedDependency> declared) {
		DependencyOverrides table = dependencies;
		if (!table.overrides(modId)) return declared;

		List<ModDependency> asFabric = new ArrayList<>();
		for (UnifiedDependency dependency : declared) {
			String range = dependency.getVersionConstraint();
			asFabric.add(new SimpleModDependency(ModDependency.Kind.DEPENDS, dependency.getModId(),
					range == null ? List.of() : List.of(range)));
		}
		List<UnifiedDependency> out = new ArrayList<>();
		for (ModDependency dependency : table.apply(modId, asFabric)) {
			if (dependency.getKind() != ModDependency.Kind.DEPENDS) continue;
			List<String> ranges = dependency instanceof SimpleModDependency simple ? simple.getConstraints() : List.of();
			out.add(new UnifiedDependency(dependency.getModId(), ranges.isEmpty() ? "*" : String.join(" || ", ranges),
					true));
		}
		return out;
	}
}
