/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.fabricmc.loader.impl.metadata;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.json.JsonFormat;

import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.api.metadata.ModDependency.Kind;

import net.forbric.kernel.fabric.KernelMetadataSupport.SimpleModDependency;
import net.forbric.kernel.util.Caught;

/**
 * Fabric Loader's dependency-override table, {@code config/fabric_loader_dependencies.json}: a player's edits to the
 * dependencies a mod declares, applied to each {@code fabric.mod.json} as it is parsed, before anything reads it.
 *
 * <p>The format and the semantics are fabric-loader 0.19.5's:
 * {@code {"version": 1, "overrides": {"<mod id>": {"<key>": {"<dependency id>": "<range>" | ["<range>", ...]}}}}},
 * where a key is a dependency kind ({@code depends}, {@code recommends}, {@code suggests}, {@code conflicts},
 * {@code breaks}), bare or prefixed. Bare replaces every dependency of that kind, {@code -} removes the named ids (their
 * ranges are read and ignored) and {@code +} adds. A kind with a replacement ignores its {@code -} and {@code +} keys,
 * removal runs before addition, and the order the keys are written in changes nothing.
 *
 * <p>One deliberate difference: Fabric Loader refuses to start on a file it cannot read. The kernel does not refuse a
 * boot over metadata, so such a file is ignored whole, with a warning naming it, and every mod keeps what it declares.
 * The kernel applies the table through {@code FabricMetadataOverrides}, loaded once per boot.
 */
public final class DependencyOverrides {
	/** The file's name in the config directory. */
	public static final String FILE_NAME = "fabric_loader_dependencies.json";

	private static final DependencyOverrides NONE = new DependencyOverrides(Map.of());

	/** Per mod id, the operations to apply, in the order Fabric Loader applies them. */
	private final Map<String, List<Entry>> overrides;

	/** Reads {@code configDir}/{@value #FILE_NAME}; no file is no overrides. */
	public DependencyOverrides(Path configDir) {
		this(read(configDir));
	}

	private DependencyOverrides(Map<String, List<Entry>> overrides) {
		this.overrides = overrides;
	}

	/** A table that overrides nothing. */
	public static DependencyOverrides none() {
		return NONE;
	}

	public boolean isEmpty() {
		return overrides.isEmpty();
	}

	/** The mod ids the table names, whether or not such a mod is installed. */
	public Collection<String> getAffectedModIds() {
		return overrides.keySet();
	}

	/** Whether the table has anything for {@code modId}. */
	public boolean overrides(String modId) {
		return modId != null && overrides.containsKey(modId);
	}

	/**
	 * The dependencies mod {@code modId} has once the table is applied to the ones it declares: {@code declared} itself
	 * when the table names no such mod, otherwise a new list.
	 */
	public Collection<ModDependency> apply(String modId, Collection<ModDependency> declared) {
		List<Entry> entries = modId == null ? null : overrides.get(modId);
		if (entries == null) return declared;

		List<ModDependency> dependencies = new ArrayList<>(declared);
		for (Entry entry : entries) {
			switch (entry.operation) {
				case REPLACE -> {
					dependencies.removeIf(dependency -> dependency.getKind() == entry.kind);
					dependencies.addAll(entry.values);
				}
				case REMOVE -> dependencies.removeIf(dependency -> dependency.getKind() == entry.kind
						&& entry.values.stream().anyMatch(value -> value.getModId().equals(dependency.getModId())));
				case ADD -> dependencies.addAll(entry.values);
			}
		}
		return dependencies;
	}

	/** What the table does to {@code modId}, in the file's own spelling: {@code -depends b, +breaks c}. */
	public String describe(String modId) {
		StringJoiner out = new StringJoiner(", ");
		for (Entry entry : overrides.getOrDefault(modId, List.of())) {
			StringJoiner ids = new StringJoiner(" ", " ", "");
			ids.setEmptyValue(entry.operation == Operation.REPLACE ? " (none)" : "");
			for (ModDependency value : entry.values) ids.add(value.getModId());
			out.add(entry.operation.operator + entry.kind.getKey() + ids);
		}
		return out.toString();
	}

	private static Map<String, List<Entry>> read(Path configDir) {
		if (configDir == null) return Map.of();
		Path file = configDir.resolve(FILE_NAME);
		if (!Files.exists(file)) return Map.of();

		try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
			return parse(JsonFormat.fancyInstance().createParser().parse(reader));
		} catch (IOException | RuntimeException unreadable) {
			Caught.warn(unreadable, "[Forbric/Fabric] could not read %s, which Fabric Loader would refuse to start on; it "
					+ "is ignored whole and every Fabric mod keeps the dependencies it declares", file);
			return Map.of();
		}
	}

	private static Map<String, List<Entry>> parse(UnmodifiableConfig json) {
		Object version = json.get(Collections.singletonList("version"));
		if (!(version instanceof Number number) || number.doubleValue() != 1) {
			throw new IllegalArgumentException(FILE_NAME + ": unsupported \"version\" " + version + ", must be 1");
		}

		Map<String, List<Entry>> result = new LinkedHashMap<>();
		for (UnmodifiableConfig.Entry root : json.entrySet()) {
			if (root.getKey().equals("version")) continue;
			if (!root.getKey().equals("overrides")) {
				throw new IllegalArgumentException(FILE_NAME + ": unsupported root key " + root.getKey());
			}
			if (!(root.getValue() instanceof UnmodifiableConfig mods)) {
				throw new IllegalArgumentException(FILE_NAME + ": \"overrides\" must be an object");
			}
			for (UnmodifiableConfig.Entry mod : mods.entrySet()) {
				result.put(mod.getKey(), entries(mod.getKey(), mod.getValue()));
			}
		}
		return Collections.unmodifiableMap(result);
	}

	/** One mod's keys, grouped per kind and ordered the way fabric-loader 0.19.5's {@code readKeys} orders them. */
	private static List<Entry> entries(String modId, Object keys) {
		if (!(keys instanceof UnmodifiableConfig container)) {
			throw new IllegalArgumentException(FILE_NAME + ": the overrides of " + modId + " must be an object");
		}

		Map<Kind, Map<Operation, List<ModDependency>>> byKind = new EnumMap<>(Kind.class);
		for (UnmodifiableConfig.Entry key : container.entrySet()) {
			Operation operation = Operation.of(key.getKey());
			String kindKey = key.getKey().substring(operation.operator.length());
			Kind kind = Kind.parse(kindKey);
			if (kind == null) {
				throw new IllegalArgumentException(FILE_NAME + ": " + kindKey + " (for " + modId + ") is not an allowed "
						+ "dependency key, must be one of: depends, recommends, suggests, conflicts, breaks");
			}
			List<ModDependency> values = dependencies(modId, kind, key.getValue());
			// An empty replacement clears the kind; an empty removal or addition does nothing, so it is not kept.
			if (!values.isEmpty() || operation == Operation.REPLACE) {
				byKind.computeIfAbsent(kind, k -> new EnumMap<>(Operation.class)).put(operation, values);
			}
		}

		List<Entry> result = new ArrayList<>();
		for (Map.Entry<Kind, Map<Operation, List<ModDependency>>> kind : byKind.entrySet()) {
			Map<Operation, List<ModDependency>> operations = kind.getValue();
			if (operations.containsKey(Operation.REPLACE)) {
				result.add(new Entry(Operation.REPLACE, kind.getKey(), operations.get(Operation.REPLACE)));
				continue;
			}
			if (operations.containsKey(Operation.REMOVE)) {
				result.add(new Entry(Operation.REMOVE, kind.getKey(), operations.get(Operation.REMOVE)));
			}
			if (operations.containsKey(Operation.ADD)) {
				result.add(new Entry(Operation.ADD, kind.getKey(), operations.get(Operation.ADD)));
			}
		}
		return List.copyOf(result);
	}

	private static List<ModDependency> dependencies(String modId, Kind kind, Object value) {
		if (!(value instanceof UnmodifiableConfig container)) {
			throw new IllegalArgumentException(FILE_NAME + ": the " + kind.getKey() + " of " + modId
					+ " must be an object");
		}
		List<ModDependency> out = new ArrayList<>();
		for (UnmodifiableConfig.Entry dependency : container.entrySet()) {
			out.add(new SimpleModDependency(kind, dependency.getKey(), ranges(modId, dependency.getValue())));
		}
		return List.copyOf(out);
	}

	/** A range is a predicate string or an array of them, as in a {@code fabric.mod.json}. */
	private static List<String> ranges(String modId, Object value) {
		if (value instanceof String range) return List.of(range);
		if (value instanceof List<?> list) {
			List<String> out = new ArrayList<>();
			for (Object range : list) {
				if (!(range instanceof String string)) {
					throw new IllegalArgumentException(FILE_NAME + ": a dependency range array of " + modId
							+ " holds something other than strings");
				}
				out.add(string);
			}
			return out;
		}
		throw new IllegalArgumentException(FILE_NAME + ": a dependency range of " + modId
				+ " must be a string or an array of strings");
	}

	private record Entry(Operation operation, Kind kind, List<ModDependency> values) {
	}

	/** In Fabric Loader's order: the bare key's empty operator matches every key, so it is tried last. */
	private enum Operation {
		ADD("+"),
		REMOVE("-"),
		REPLACE("");

		final String operator;

		Operation(String operator) {
			this.operator = operator;
		}

		static Operation of(String key) {
			for (Operation operation : values()) {
				if (key.startsWith(operation.operator)) return operation;
			}
			return REPLACE;
		}
	}
}
