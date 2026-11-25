/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.fabricmc.loader.impl.metadata;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;

import net.forbric.kernel.fabric.KernelVersion;
import net.forbric.kernel.util.Caught;

/**
 * Fabric Loader's version-override table, {@code -Dfabric.debug.replaceVersion=<mod id>:<version>,...}: the version a
 * mod is treated as having in place of the one its {@code fabric.mod.json} declares, applied as the metadata is parsed.
 *
 * <p>Fabric Loader refuses to start on an entry it cannot read; the kernel ignores the whole property instead, with a
 * warning naming it, and every mod keeps the version it declares. The kernel applies the table through
 * {@code FabricMetadataOverrides}, loaded once per boot.
 */
public final class VersionOverrides {
	/** The system property Fabric Loader reads ({@code SystemProperties.DEBUG_REPLACE_VERSION}). */
	public static final String PROPERTY = "fabric.debug.replaceVersion";

	private static final VersionOverrides NONE = new VersionOverrides(Map.of());

	private final Map<String, Version> replacements;

	/** Reads {@value #PROPERTY}; unset is no overrides. */
	public VersionOverrides() {
		this(read(System.getProperty(PROPERTY)));
	}

	private VersionOverrides(Map<String, Version> replacements) {
		this.replacements = replacements;
	}

	/** A table that overrides nothing. */
	public static VersionOverrides none() {
		return NONE;
	}

	public boolean isEmpty() {
		return replacements.isEmpty();
	}

	/** The mod ids the table names, whether or not such a mod is installed. */
	public Collection<String> getAffectedModIds() {
		return replacements.keySet();
	}

	/** The version {@code modId} is to have instead of its declared one, or {@code null} to keep that. */
	public Version replacementFor(String modId) {
		return modId == null ? null : replacements.get(modId);
	}

	private static Map<String, Version> read(String property) {
		if (property == null) return Map.of();

		Map<String, Version> replacements = new LinkedHashMap<>();
		try {
			for (String entry : property.split(",")) {
				int colon = entry.indexOf(':');
				if (colon <= 0 || colon >= entry.length() - 1) {
					throw new IllegalArgumentException("invalid version replacement entry: " + entry);
				}
				replacements.put(entry.substring(0, colon), KernelVersion.parse(entry.substring(colon + 1)));
			}
		} catch (IllegalArgumentException | VersionParsingException unreadable) {
			Caught.warn(unreadable, "[Forbric/Fabric] could not read -D%s=%s, which Fabric Loader would refuse to start "
					+ "on; it is ignored whole and every Fabric mod keeps the version it declares", PROPERTY, property);
			return Map.of();
		}
		return Collections.unmodifiableMap(replacements);
	}
}
