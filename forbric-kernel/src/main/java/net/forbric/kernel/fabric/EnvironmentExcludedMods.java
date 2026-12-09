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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import net.fabricmc.loader.api.metadata.ModEnvironment;

import net.forbric.api.ModIds;

/**
 * Fabric mod candidates that were discovered this boot and excluded solely because their declared
 * {@code environment} ({@code client} or {@code server}) does not match the running physical side.
 *
 * <p>Fabric Loader keeps these in {@code envDisabledMods} so its resolver can distinguish a mod that is installed
 * for the other side from a mod that is not installed at all — in particular, for {@code schemaVersion < 2} Fabric
 * mods, a hard dependency whose target exists only in {@code envDisabledMods} at a matching version is softened to
 * {@code suggests} rather than reported missing. Recording them here lets {@code DependencyAudit} follow that rule
 * without letting environment-excluded jars join the classpath.
 */
public final class EnvironmentExcludedMods {
	/** One Fabric mod candidate skipped because its {@code environment} does not match the running side. */
	public record Excluded(String id, List<String> provides, String version, ModEnvironment environment, Path jar) {
		public Excluded {
			provides = provides == null ? List.of() : List.copyOf(provides);
			version = version == null ? "0" : version;
			environment = environment == null ? ModEnvironment.UNIVERSAL : environment;
			jar = jar == null ? null : jar.toAbsolutePath().normalize();
		}
	}

	private static final Map<String, Excluded> EXCLUDED = new LinkedHashMap<>();

	private EnvironmentExcludedMods() {
	}

	/** Clears the table. Called at the start of each boot and by tests. */
	public static void reset() {
		synchronized (EXCLUDED) {
			EXCLUDED.clear();
		}
	}

	/** Records a Fabric candidate skipped by its {@code environment} declaration. */
	public static void record(KernelModMetadata metadata, Path jar) {
		if (metadata == null || metadata.getId() == null || metadata.getId().isBlank()) return;
		String version = metadata.getVersion() == null ? "0" : metadata.getVersion().getFriendlyString();
		List<String> provides = new ArrayList<>();
		for (String alias : metadata.getProvides()) {
			if (alias != null && !alias.isBlank()) provides.add(alias);
		}
		record(new Excluded(metadata.getId(), provides, version, metadata.getEnvironment(), jar));
	}

	/** Records an explicit environment-excluded entry. Deduplicated by jar path and mod id. */
	public static void record(Excluded entry) {
		if (entry == null || entry.id() == null || entry.id().isBlank()) return;
		String key = (entry.jar() == null ? "" : entry.jar().toString()) + "|" + entry.id().toLowerCase(Locale.ROOT);
		synchronized (EXCLUDED) {
			EXCLUDED.putIfAbsent(key, entry);
		}
	}

	/** Snapshot of every environment-excluded Fabric mod recorded this boot. */
	public static List<Excluded> all() {
		synchronized (EXCLUDED) {
			return List.copyOf(EXCLUDED.values());
		}
	}

	/**
	 * The environment-excluded candidates that answer to {@code wanted}, matching exact {@code id} or
	 * {@code provides} alias first, and falling back to cross-ecosystem punctuation-collapsed spelling when
	 * unambiguous and enabled.
	 */
	public static List<Excluded> matching(String wanted, List<Excluded> candidates) {
		if (wanted == null || wanted.isBlank() || candidates == null || candidates.isEmpty()) return List.of();
		String key = wanted.toLowerCase(Locale.ROOT);
		List<Excluded> exact = new ArrayList<>();
		for (Excluded candidate : candidates) {
			if (matchesExact(candidate, key)) exact.add(candidate);
		}
		if (!exact.isEmpty() || !ModIds.enabled()) return exact;

		String collapsed = ModIds.collapsed(wanted);
		if (collapsed == null || collapsed.isEmpty()) return List.of();
		List<Excluded> respelled = new ArrayList<>();
		Set<String> distinctIds = new LinkedHashSet<>();
		for (Excluded candidate : candidates) {
			if (matchesCollapsed(candidate, collapsed)) {
				respelled.add(candidate);
				distinctIds.add(candidate.id().toLowerCase(Locale.ROOT));
			}
		}
		return distinctIds.size() == 1 ? respelled : List.of();
	}

	private static boolean matchesExact(Excluded candidate, String lowerWanted) {
		if (candidate.id() != null && candidate.id().toLowerCase(Locale.ROOT).equals(lowerWanted)) return true;
		for (String alias : candidate.provides()) {
			if (alias != null && alias.toLowerCase(Locale.ROOT).equals(lowerWanted)) return true;
		}
		return false;
	}

	private static boolean matchesCollapsed(Excluded candidate, String collapsedWanted) {
		if (candidate.id() != null && collapsedWanted.equals(ModIds.collapsed(candidate.id()))) return true;
		for (String alias : candidate.provides()) {
			if (alias != null && collapsedWanted.equals(ModIds.collapsed(alias))) return true;
		}
		return false;
	}
}
