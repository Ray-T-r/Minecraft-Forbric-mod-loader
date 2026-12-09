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

package net.forbric.kernel.metadata.forge;

import java.net.MalformedURLException;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.electronwill.nightconfig.core.UnmodifiableConfig;

import net.forbric.kernel.util.Caught;

/**
 * What NeoForge's {@code ModInfo} and {@code ModFileInfo} constructors make of the keys a {@code neoforge.mods.toml}
 * declares, for the descriptors the kernel builds in their place: the seeded {@code LoadingModList}'s and
 * {@code KernelModInfo}.
 *
 * <p>Those constructors never run for a kernel-built descriptor, and the typed accessors that read their results —
 * {@code getLogoFile}, {@code getLogoBlur}, {@code getUpdateURL}, {@code getModURL}, {@code getLicense},
 * {@code getIssueURL}, {@code getDependencies}, {@code getForgeFeatures} — answered "declares nothing" for every mod,
 * while the same mod's {@code getConfigElement} answered the very keys they are made from. A mod listing other mods'
 * logos, home pages, licenses or issue trackers (architectury, Puzzles Lib, CatoAPI, a Mod Menu port) read nothing.
 *
 * <p>Every rule here is the carrier's ({@code javap} on {@code ModInfo}, {@code ModFileInfo} and
 * {@code StringUtils} in the staged {@code neoforge-runtime.jar}, 26.2.0.93), read off a mod's {@code [[mods]]} entry
 * ({@code entry}) and its file's top level ({@code file}), each a table as {@link FmlConfigElements} walks it. Where
 * NeoForge would refuse the whole file — a malformed URL, a non-string feature bound — the kernel has already loaded
 * the mod, so the one value is answered as absent instead.
 */
public final class FmlDeclaredValues {
	private FmlDeclaredValues() {
	}

	/** {@code logoFile}: the entry's, else the file's; empty when neither names a string. */
	public static Optional<String> logoFile(Map<String, ?> entry, Map<String, ?> file) {
		Object declared = firstDeclared(entry, file, "logoFile");
		return declared instanceof String name ? Optional.of(name) : Optional.empty();
	}

	/** {@code logoBlur}: the entry's, else the file's, else true — NeoForge's default, not the JVM's. */
	public static boolean logoBlur(Map<String, ?> entry, Map<String, ?> file) {
		return !(firstDeclared(entry, file, "logoBlur") instanceof Boolean blur) || blur;
	}

	/** The file's {@code license}, or {@code ""} (NeoForge refuses a file without one; the kernel answers it empty). */
	public static String license(Map<String, ?> file) {
		return FmlConfigElements.at(file, "license") instanceof String license ? license : "";
	}

	/**
	 * {@code StringUtils.toURL}, which every URL key goes through: nothing for a missing, blank or placeholder value
	 * ({@code myurl.me} and {@code example.invalid} are the MDK's), else {@code new URL(declared)}. NeoForge throws on a
	 * malformed one, refusing the file; here that one value is absent.
	 */
	@SuppressWarnings("deprecation") // new URL(String) is what NeoForge calls; URI's stricter parse would refuse more
	public static Optional<URL> url(Object declared) {
		if (!(declared instanceof String text) || text.trim().isEmpty()
				|| text.contains("myurl.me") || text.contains("example.invalid")) {
			return Optional.empty();
		}
		try {
			return Optional.of(new URL(text));
		} catch (MalformedURLException notAUrl) {
			// The mod's own manifest says it: NeoForge would refuse the file over it, the kernel answers no URL.
			Caught.expected(notAUrl);
			return Optional.empty();
		}
	}

	/** The value at {@code key} of {@code table} as {@link #url}; e.g. the entry's {@code modUrl}. */
	public static Optional<URL> url(Map<String, ?> table, String key) {
		return url(FmlConfigElements.at(table, key));
	}

	/**
	 * The file's {@code [[dependencies.<modId>]]} tables, each as its own entries, in file order — what
	 * {@code ModInfo} reads with {@code owningFile.getConfigList("dependencies", modId)} and builds one
	 * {@code ModVersion} from apiece. A table is a night-config {@code Config}, or a {@code Map} with
	 * {@code -Dforbric.nightConfigTables=off}; anything else in the list is no table and is skipped.
	 */
	public static List<Map<String, Object>> dependencies(Map<String, ?> file, String modId) {
		if (!(FmlConfigElements.at(file, "dependencies", modId) instanceof List<?> declared)) return List.of();
		List<Map<String, Object>> tables = new ArrayList<>(declared.size());
		for (Object table : declared) {
			Map<String, Object> entries = entries(table);
			if (entries != null) tables.add(entries);
		}
		return List.copyOf(tables);
	}

	/**
	 * The file's {@code [features.<modId>]} table as feature name to bound, in file order — what {@code ModInfo} binds
	 * one {@code ForgeFeature.Bound} from apiece. NeoForge refuses a file whose bound is not a string; that one feature
	 * is left out here.
	 */
	public static Map<String, String> features(Map<String, ?> file, String modId) {
		Map<String, Object> table = entries(FmlConfigElements.at(file, "features", modId));
		if (table == null) return Map.of();
		Map<String, String> bounds = new LinkedHashMap<>();
		table.forEach((name, bound) -> {
			if (bound instanceof String text) bounds.put(name, text);
		});
		return bounds;
	}

	/** A table's own entries, shallow; null for anything that is no table. */
	@SuppressWarnings("unchecked")
	private static Map<String, Object> entries(Object table) {
		if (table instanceof UnmodifiableConfig config) return new LinkedHashMap<>(config.valueMap());
		if (table instanceof Map<?, ?> map) return new LinkedHashMap<>((Map<String, Object>) map);
		return null;
	}

	private static Object firstDeclared(Map<String, ?> entry, Map<String, ?> file, String key) {
		Object declared = FmlConfigElements.at(entry, key);
		return declared != null ? declared : FmlConfigElements.at(file, key);
	}
}
