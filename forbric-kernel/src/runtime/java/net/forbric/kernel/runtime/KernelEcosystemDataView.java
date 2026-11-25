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

package net.forbric.kernel.runtime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;

import net.forbric.kernel.boot.NeoPlatformDataRegistries;
import net.forbric.kernel.util.ForbricLog;

/**
 * The resource manager NeoForge's own data readers read through: the same manager without the packs Fabric's resource
 * loader serves for Fabric mods.
 *
 * <p>A multi-loader mod's Fabric build often still ships the data its NeoForge build needs —
 * {@code data/<ns>/neoforge/biome_modifier/}, {@code data/<ns>/loot_modifiers/} — and adds the same content through
 * fabric-api ({@code BiomeModifications}, {@code LootTableEvents}). Native Fabric has no reader for those directories, so
 * there the files are inert; on Forbric NeoForge's readers shared one manager with every pack and applied them on top:
 * andonium's ore feature landed in its biomes' step twice and world creation stopped on "Feature order cycle found", and a
 * modifier whose serializer only the NeoForge build registers was reported on every reload.
 *
 * <p>Which readers: the datapack registries NeoForge declares for itself ({@link NeoPlatformDataRegistries}, recorded off
 * its own bus; the base's {@code ResourceManagerRegistryLoadTask} hands its manager to {@link #forRegistry}), and
 * NeoForge's loot-modifier manager ({@link KernelLootModifiers}). Each reads only its own directories, so hiding the Fabric
 * mods' packs from its manager hides exactly their files in those directories. A registry a NeoForge mod declares is not
 * one of them: a Fabric mod may ship data for it on purpose. Data maps are not either: a duplicate is harmless there, and
 * where a Fabric registration path is dead on NeoForge's base the NeoForge data map is the copy that still works.
 *
 * <p>A file a Fabric mod's pack ships over another pack's is not dropped: the topmost copy outside the Fabric mods' packs
 * answers, as it would with those packs absent. Which pack is a Fabric mod's is {@link KernelConditionSources}' question.
 *
 * <p>{@code -Dforbric.ecosystemDataView=off}, read per call: the original manager is handed back.
 */
public final class KernelEcosystemDataView {
	public static final String PROPERTY = "forbric.ecosystemDataView";

	static final String LOOT_MODIFIERS = "NeoForge's loot-modifier manager";

	private KernelEcosystemDataView() {
	}

	public static boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"));
	}

	/**
	 * Called by the base's {@code ResourceManagerRegistryLoadTask} constructor with the manager it is about to keep: the
	 * view for a registry NeoForge declared for itself, the manager itself for every other.
	 */
	public static ResourceManager forRegistry(ResourceManager manager, RegistryDataLoader.RegistryData<?> data) {
		if (!enabled() || manager == null || data == null || manager instanceof WithoutFabricModPacks) return manager;
		String registry = String.valueOf(data.key().identifier());
		if (!NeoPlatformDataRegistries.declared(registry)) return manager;
		return new WithoutFabricModPacks(manager, "NeoForge's " + registry + " registry");
	}

	/** The view for one of NeoForge's own reload listeners, {@code reader} naming it in the log. */
	public static ResourceManager forPlatformReader(ResourceManager manager, String reader) {
		if (!enabled() || manager == null || manager instanceof WithoutFabricModPacks) return manager;
		return new WithoutFabricModPacks(manager, reader);
	}

	static boolean fromFabricMod(Resource resource) {
		return resource != null && KernelConditionSources.isFabricModPack(resource.source());
	}

	/** {@code stack} (lowest pack first, as the manager gives it) without what the Fabric mods' packs hold. */
	static List<Resource> outsideFabricMods(List<Resource> stack) {
		List<Resource> kept = null;
		for (int i = 0; i < stack.size(); i++) {
			Resource each = stack.get(i);
			if (fromFabricMod(each)) {
				if (kept == null) kept = new ArrayList<>(stack.subList(0, i));
			} else if (kept != null) {
				kept.add(each);
			}
		}
		return kept == null ? stack : kept;
	}

	/** Delegates everything; what a Fabric mod's pack holds is not there, and the reads that met some say so. */
	record WithoutFabricModPacks(ResourceManager delegate, String reader) implements ResourceManager {
		@Override
		public Set<String> getNamespaces() {
			return delegate.getNamespaces();
		}

		@Override
		public Optional<Resource> getResource(Identifier id) {
			Optional<Resource> top = delegate.getResource(id);
			if (top.isEmpty() || !fromFabricMod(top.get())) return top;
			List<Resource> outside = outsideFabricMods(delegate.getResourceStack(id));
			report(List.of(hidden(id, top.get())));
			return outside.isEmpty() ? Optional.empty() : Optional.of(outside.get(outside.size() - 1));
		}

		@Override
		public List<Resource> getResourceStack(Identifier id) {
			List<Resource> stack = delegate.getResourceStack(id);
			List<Resource> outside = outsideFabricMods(stack);
			if (outside != stack) report(hiddenIn(id, stack));
			return outside;
		}

		@Override
		public Map<Identifier, Resource> listResources(String prefix, Predicate<Identifier> filter) {
			Map<Identifier, Resource> found = delegate.listResources(prefix, filter);
			Map<Identifier, Resource> kept = null;
			List<String> hidden = new ArrayList<>();
			for (Map.Entry<Identifier, Resource> entry : found.entrySet()) {
				if (!fromFabricMod(entry.getValue())) continue;
				if (kept == null) kept = new LinkedHashMap<>(found);
				List<Resource> stack = delegate.getResourceStack(entry.getKey());
				hidden.addAll(hiddenIn(entry.getKey(), stack));
				List<Resource> outside = outsideFabricMods(stack);
				if (outside.isEmpty()) kept.remove(entry.getKey());
				else kept.put(entry.getKey(), outside.get(outside.size() - 1));
			}
			if (kept == null) return found;
			report(hidden);
			return kept;
		}

		@Override
		public Map<Identifier, List<Resource>> listResourceStacks(String prefix, Predicate<Identifier> filter) {
			Map<Identifier, List<Resource>> found = delegate.listResourceStacks(prefix, filter);
			Map<Identifier, List<Resource>> kept = null;
			List<String> hidden = new ArrayList<>();
			for (Map.Entry<Identifier, List<Resource>> entry : found.entrySet()) {
				List<Resource> outside = outsideFabricMods(entry.getValue());
				if (outside == entry.getValue()) continue;
				if (kept == null) kept = new LinkedHashMap<>(found);
				hidden.addAll(hiddenIn(entry.getKey(), entry.getValue()));
				if (outside.isEmpty()) kept.remove(entry.getKey());
				else kept.put(entry.getKey(), outside);
			}
			if (kept == null) return found;
			report(hidden);
			return kept;
		}

		@Override
		public Stream<PackResources> listPacks() {
			return delegate.listPacks().filter(pack -> !KernelConditionSources.isFabricModPack(pack));
		}

		private static List<String> hiddenIn(Identifier id, List<Resource> stack) {
			List<String> hidden = new ArrayList<>();
			for (Resource each : stack) if (fromFabricMod(each)) hidden.add(hidden(id, each));
			return hidden;
		}

		private static String hidden(Identifier id, Resource resource) {
			return id + " (" + resource.sourcePackId() + ")";
		}

		private void report(List<String> hidden) {
			if (hidden.isEmpty()) return;
			ForbricLog.info("[Forbric/EcoData] hid %d NeoForge-only data file(s) carried by Fabric mods' packs from %s: %s — "
					+ "native Fabric never reads them; a multi-loader mod's Fabric side adds its content through fabric-api",
					hidden.size(), reader, hidden);
		}
	}
}
