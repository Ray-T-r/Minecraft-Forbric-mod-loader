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

import java.util.Collection;
import java.util.Set;

/**
 * The datapack registries NeoForge declares for itself: what its own bus answers {@code DataPackRegistryEvent.NewRegistry}
 * with, before any mod is handed the event ({@code neoforge:biome_modifier} and {@code neoforge:structure_modifier} on
 * 26.2). {@link KernelLifecycle} records them right after that post; nothing is named here.
 *
 * <p>Their data is the platform's own dialect. Native Fabric has no reader for it, so a multi-loader mod's Fabric build
 * that still ships it ({@code data/<ns>/neoforge/biome_modifier/}) adds the same content through fabric-api instead, and
 * on Forbric both used to apply. The game side ({@code KernelEcosystemDataView}) reads these registries without the
 * Fabric mods' packs. A registry a NeoForge mod declares is that mod's, and a Fabric mod may well ship data for it.
 */
public final class NeoPlatformDataRegistries {
	private static volatile Set<String> declared = Set.of();

	private NeoPlatformDataRegistries() {
	}

	/** The registries the platform declared, by id ({@code namespace:path}); once per process. */
	public static void record(Collection<String> registryIds) {
		declared = Set.copyOf(registryIds);
	}

	/** Whether the platform itself declared the datapack registry {@code registryId}. */
	public static boolean declared(String registryId) {
		return registryId != null && declared.contains(registryId);
	}

	/** Every registry the platform declared; empty before the declaration was delivered. */
	public static Set<String> all() {
		return declared;
	}
}
