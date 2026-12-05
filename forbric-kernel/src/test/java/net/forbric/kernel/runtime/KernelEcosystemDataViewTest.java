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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import net.forbric.kernel.transform.ExecutesInjector;
import net.forbric.kernel.transform.NeoPlatformRegistryViewInjector;

/**
 * A Fabric mod's jar that carries data only NeoForge's own readers consume — a multi-loader mod's
 * {@code data/<ns>/neoforge/biome_modifier/} or {@code data/<ns>/loot_modifiers/} — is read on Forbric by NeoForge's
 * readers too, while the mod's Fabric entrypoint adds the same content through fabric-api: andonium's ore feature twice in
 * one step ("Feature order cycle found", the server never reaches Done). Real game classes from the staged base: the real
 * {@code MultiPackResourceManager} over two packs, one a Fabric mod's (it implements fabric-resource-loader's mod-pack
 * contract) and one not, and the real {@code ResourceManagerRegistryLoadTask} NeoForge's registries are read through.
 */
@org.junit.jupiter.api.parallel.ResourceLock("system-properties")
@ExecutesInjector(NeoPlatformRegistryViewInjector.class)
class KernelEcosystemDataViewTest {
	static final String TASK = "net.minecraft.resources.ResourceManagerRegistryLoadTask";
	static final String FABRIC_MOD_PACK = "net.fabricmc.fabric.api.resource.v1.pack.ModPackResources";
	/** {@code KernelEcosystemDataView.PROPERTY}, the game side's, which the injector shares. */
	static final String VIEW = NeoPlatformRegistryViewInjector.PROPERTY;

	private Game game;

	@BeforeEach
	void open() throws Exception {
		game = new Game();
	}

	@AfterEach
	void close() throws Exception {
		System.clearProperty("forbric.lootModifierIndex");
		System.clearProperty(VIEW);
		if (game != null) game.loader.close();
	}

	@Test
	void neoForgesOwnRegistryReadsNothingAFabricModsPackCarries() throws Exception {
		Object neo = game.pack("mod_data", false, "x:neoforge/biome_modifier/shared.json",
				"x:neoforge/biome_modifier/neo_only.json");
		Object fabric = game.pack("fabric-andonium", true, "x:neoforge/biome_modifier/shared.json",
				"andonium:neoforge/biome_modifier/add_andonium_ore.json", "andonium:tags/neoforge/biome_modifier/ores.json");
		Object manager = game.manager(neo, fabric);
		game.platformDeclares("neoforge:biome_modifier", "neoforge:structure_modifier");

		Object read = game.registryTaskManager("neoforge:biome_modifier", manager);

		assertNotSame(manager, read, "the task keeps NeoForge's own view");
		assertEquals(Set.of("x:neoforge/biome_modifier/shared.json", "x:neoforge/biome_modifier/neo_only.json"),
				game.listed(read, "neoforge/biome_modifier"), "the registry's directory as native NeoForge reads it");
		assertSame(neo, game.source(game.top(read, "x:neoforge/biome_modifier/shared.json")),
				"a file the Fabric mod's pack ships over another pack's is that pack's copy, as with the Fabric pack absent");
		assertEquals(Map.of(), game.stacks(read, "tags/neoforge/biome_modifier"), "its tags are read without it too");
		assertTrue(game.top(read, "andonium:neoforge/biome_modifier/add_andonium_ore.json").isEmpty());
		assertEquals(List.of(neo), game.sources(read, "x:neoforge/biome_modifier/shared.json"));
		assertEquals(List.of(neo), game.packs(read));
		// The manager underneath still has everything: only NeoForge's own reader is handed the view.
		assertEquals(3, game.listed(manager, "neoforge/biome_modifier").size());
	}

	@Test
	void aRegistryNeoForgeDidNotDeclareReadsEveryPack() throws Exception {
		Object neo = game.pack("mod_data", false, "examplemod:examplemod/thing/a.json");
		Object fabric = game.pack("fabric-addon", true, "examplemod:examplemod/thing/b.json",
				"andonium:neoforge/biome_modifier/add_andonium_ore.json");
		Object manager = game.manager(neo, fabric);
		game.platformDeclares("neoforge:biome_modifier", "neoforge:structure_modifier");

		// A NeoForge mod's own registry: a Fabric mod may ship data for it on purpose.
		assertSame(manager, game.registryTaskManager("examplemod:thing", manager));
		// Vanilla's, which native Fabric reads from every pack.
		assertSame(manager, game.registryTaskManager("minecraft:worldgen/placed_feature", manager));
	}

	@Test
	void beforeNeoForgeDeclaredAnythingEveryRegistryReadsEveryPack() throws Exception {
		Object fabric = game.pack("fabric-andonium", true, "andonium:neoforge/biome_modifier/add_andonium_ore.json");
		Object manager = game.manager(fabric);

		assertSame(manager, game.registryTaskManager("neoforge:biome_modifier", manager));
	}

	@Test
	void switchedOffNeoForgesOwnRegistryReadsEveryPack() throws Exception {
		Object fabric = game.pack("fabric-andonium", true, "andonium:neoforge/biome_modifier/add_andonium_ore.json");
		Object manager = game.manager(fabric);
		game.platformDeclares("neoforge:biome_modifier");
		System.setProperty(VIEW, "off");

		assertSame(manager, game.registryTaskManager("neoforge:biome_modifier", manager));
		assertEquals(Set.of("andonium:neoforge/biome_modifier/add_andonium_ore.json"),
				game.listed(game.registryTaskManager("neoforge:biome_modifier", manager), "neoforge/biome_modifier"));
	}

	@Test
	void aFabricModsPackWithOverlaysIsStillAFabricModsPack() throws Exception {
		Object fabric = game.pack("fabric-andonium", true, "andonium:neoforge/biome_modifier/add_andonium_ore.json");
		Object overlay = game.pack("fabric-andonium/overlay", false, "andonium:neoforge/biome_modifier/overlaid.json");
		Object composite = Class.forName("net.minecraft.server.packs.CompositePackResources", true, game.loader)
				.getConstructor(game.packResources, List.class).newInstance(fabric, List.of(overlay));
		Object neo = game.pack("mod_data", false, "x:neoforge/biome_modifier/neo_only.json");
		Object manager = game.manager(neo, composite);
		game.platformDeclares("neoforge:biome_modifier");

		assertEquals(Set.of("x:neoforge/biome_modifier/neo_only.json"),
				game.listed(game.registryTaskManager("neoforge:biome_modifier", manager), "neoforge/biome_modifier"));
	}

	@Test
	void neoForgesLootModifierScanSkipsWhatAFabricModsPackCarries() throws Exception {
		Object neo = game.pack("mod_data", false, "usefulfood:loot_modifiers/glow_squid.json",
				"neoforge:loot_modifiers/global_loot_modifiers.json");
		Object fabric = game.pack("fabric-pillager_deterrent", true, "pillager_deterrent:loot_modifiers/add_ring.json",
				"neoforge:loot_modifiers/global_loot_modifiers.json");
		Object manager = game.manager(neo, fabric);

		Object scanned = game.lootModifierView(manager);

		assertEquals(Set.of("usefulfood:loot_modifiers/glow_squid.json"), game.listed(scanned, "loot_modifiers"),
				"NeoForge's manager scans only what a NeoForge-side pack ships, and still not the legacy index");
		assertSame(scanned, game.lootModifierView(scanned), "a second wrap changes nothing");
	}

	@Test
	void eachLootModifierSwitchTurnsOffOnlyItsOwnHalf() throws Exception {
		Object neo = game.pack("mod_data", false, "usefulfood:loot_modifiers/glow_squid.json",
				"neoforge:loot_modifiers/global_loot_modifiers.json");
		Object fabric = game.pack("fabric-pillager_deterrent", true, "pillager_deterrent:loot_modifiers/add_ring.json");
		Object manager = game.manager(neo, fabric);

		System.setProperty(VIEW, "off");
		assertEquals(Set.of("usefulfood:loot_modifiers/glow_squid.json", "pillager_deterrent:loot_modifiers/add_ring.json"),
				game.listed(game.lootModifierView(manager), "loot_modifiers"), "the Fabric mod's pack is back");

		System.clearProperty(VIEW);
		System.setProperty("forbric.lootModifierIndex", "off");
		Set<String> listed = game.listed(game.lootModifierView(manager), "loot_modifiers");
		assertTrue(listed.contains("neoforge:loot_modifiers/global_loot_modifiers.json"), "the legacy index is back");
		assertFalse(listed.contains("pillager_deterrent:loot_modifiers/add_ring.json"));

		System.setProperty(VIEW, "off");
		assertSame(manager, game.lootModifierView(manager), "both off: the manager itself");
	}

	/** The staged game, the compiled game side and the kernel's own classes in one loader, as in the game. */
	static final class Game {
		final URLClassLoader loader;
		final Class<?> identifier, packResources, resourceManager, packType, ioSupplier, resource;
		final Method parse;

		Game() throws Exception {
			URL boot = net.forbric.kernel.util.ForbricLog.class.getProtectionDomain().getCodeSource().getLocation();
			List<URL> urls = new ArrayList<>(List.of(boot));
			urls.addAll(StagedGameClassLoader.urls());
			loader = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader()) {
				@Override
				protected Class<?> findClass(String name) throws ClassNotFoundException {
					if (FABRIC_MOD_PACK.equals(name)) {
						byte[] bytes = fabricModPackContract();
						return defineClass(name, bytes, 0, bytes.length);
					}
					if (TASK.equals(name)) {
						try (InputStream in = getResourceAsStream(name.replace('.', '/') + ".class")) {
							if (in == null) throw new ClassNotFoundException(name);
							byte[] bytes = taskBytes(in.readAllBytes());
							return defineClass(name, bytes, 0, bytes.length);
						} catch (java.io.IOException e) {
							throw new ClassNotFoundException(name, e);
						}
					}
					return super.findClass(name);
				}
			};
			identifier = Class.forName("net.minecraft.resources.Identifier", true, loader);
			packResources = Class.forName("net.minecraft.server.packs.PackResources", true, loader);
			resourceManager = Class.forName("net.minecraft.server.packs.resources.ResourceManager", true, loader);
			packType = Class.forName("net.minecraft.server.packs.PackType", true, loader);
			ioSupplier = Class.forName("net.minecraft.server.packs.resources.IoSupplier", true, loader);
			resource = Class.forName("net.minecraft.server.packs.resources.Resource", true, loader);
			parse = identifier.getMethod("parse", String.class);
		}

		/** What the kernel does to the task's bytes before the game defines it. */
		static byte[] taskBytes(byte[] in) {
			return new NeoPlatformRegistryViewInjector().transform(TASK, in, null);
		}

		/** What NeoForge's own bus declared, as the kernel records it right after that post. */
		void platformDeclares(String... registries) throws Exception {
			Class.forName("net.forbric.kernel.boot.NeoPlatformDataRegistries", true, loader)
					.getMethod("record", java.util.Collection.class).invoke(null, List.of(registries));
		}

		/** The manager NeoForge's loot-modifier manager scans through: its synthesized prepare's one call. */
		Object lootModifierView(Object manager) throws Exception {
			return Class.forName("net.forbric.kernel.runtime.KernelLootModifiers", true, loader)
					.getMethod("withoutTheLegacyIndex", resourceManager).invoke(null, manager);
		}

		/** fabric-resource-loader v1's mod-pack contract: an interface over {@code PackResources}, nothing else needed. */
		static byte[] fabricModPackContract() {
			ClassWriter writer = new ClassWriter(0);
			writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT,
					FABRIC_MOD_PACK.replace('.', '/'), null, "java/lang/Object",
					new String[] { "net/minecraft/server/packs/PackResources" });
			writer.visitEnd();
			return writer.toByteArray();
		}

		Object id(String text) throws Exception {
			return parse.invoke(null, text);
		}

		/** A server-data pack holding {@code files}, a Fabric mod's when {@code fabricMod}. */
		Object pack(String name, boolean fabricMod, String... files) throws Exception {
			Map<String, Object> ids = new LinkedHashMap<>();
			for (String file : files) ids.put(file, id(file));
			Class<?> face = fabricMod ? Class.forName(FABRIC_MOD_PACK, true, loader) : packResources;
			// Only the id matters here; a composite asks its primary pack's location for it.
			Object location = Class.forName("net.minecraft.server.packs.PackLocationInfo", true, loader).getConstructors()[0]
					.newInstance(name, null, null, Optional.empty());
			InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
				case "packId", "toString" -> name;
				case "hashCode" -> System.identityHashCode(proxy);
				case "equals" -> proxy == args[0];
				case "getNamespaces" -> {
					Set<String> namespaces = new TreeSet<>();
					for (String file : files) namespaces.add(file.substring(0, file.indexOf(':')));
					yield namespaces;
				}
				case "listResources" -> {
					String namespace = (String) args[1];
					String directory = (String) args[2];
					@SuppressWarnings("unchecked") BiConsumer<Object, Object> out = (BiConsumer<Object, Object>) args[3];
					for (Map.Entry<String, Object> file : ids.entrySet()) {
						String path = file.getKey().substring(file.getKey().indexOf(':') + 1);
						if (file.getKey().startsWith(namespace + ":") && path.startsWith(directory + "/")) {
							out.accept(file.getValue(), contents());
						}
					}
					yield null;
				}
				case "getResource" -> ids.containsValue(args[1]) ? contents() : null;
				case "location" -> location;
				case "getMetadataSection", "getRootResource", "close" -> null;
				case "knownPackInfo" -> Optional.empty();
				default -> {
					if (method.isDefault()) yield InvocationHandler.invokeDefault(proxy, method, args);
					throw new UnsupportedOperationException(method.getName());
				}
			};
			return Proxy.newProxyInstance(loader, new Class<?>[] { face }, handler);
		}

		private Object contents() {
			return Proxy.newProxyInstance(loader, new Class<?>[] { ioSupplier }, (proxy, method, args) -> {
				if ("get".equals(method.getName())) return new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8));
				if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, args);
				return switch (method.getName()) {
					case "toString" -> "contents";
					case "hashCode" -> System.identityHashCode(proxy);
					case "equals" -> proxy == args[0];
					default -> throw new UnsupportedOperationException(method.getName());
				};
			});
		}

		/** The game's own manager over {@code packs}, lowest first, as a reload builds it. */
		Object manager(Object... packs) throws Exception {
			Class<?> multi = Class.forName("net.minecraft.server.packs.resources.MultiPackResourceManager", true, loader);
			Object serverData = packType.getField("SERVER_DATA").get(null);
			return multi.getConstructor(packType, List.class).newInstance(serverData, List.of(packs));
		}

		/** The manager the real registry task for {@code registry} keeps and reads its elements and tags through. */
		Object registryTaskManager(String registry, Object manager) throws Exception {
			Class<?> task = Class.forName(TASK, true, loader);
			Class<?> resourceKey = Class.forName("net.minecraft.resources.ResourceKey", true, loader);
			Class<?> codec = Class.forName("com.mojang.serialization.Codec", true, loader);
			Class<?> lifecycle = Class.forName("com.mojang.serialization.Lifecycle", true, loader);
			Class<?> validator = Class.forName("net.minecraft.resources.RegistryValidator", true, loader);
			Class<?> data = Class.forName("net.minecraft.resources.RegistryDataLoader$RegistryData", true, loader);
			Object key = resourceKey.getMethod("createRegistryKey", identifier).invoke(null, id(registry));
			Object registryData = data.getConstructor(resourceKey, codec, validator)
					.newInstance(key, codec.getField("STRING").get(null), validator.getMethod("none").invoke(null));
			Object built = task.getConstructor(data, lifecycle, Map.class, resourceManager)
					.newInstance(registryData, lifecycle.getMethod("stable").invoke(null), new HashMap<>(), manager);
			java.lang.reflect.Field field = task.getDeclaredField("resourceManager");
			field.setAccessible(true);
			return field.get(built);
		}

		@SuppressWarnings("unchecked")
		Optional<Object> top(Object manager, String file) throws Exception {
			return (Optional<Object>) resourceManager.getMethod("getResource", identifier).invoke(manager, id(file));
		}

		Object source(Optional<Object> found) throws Exception {
			return resource.getMethod("source").invoke(found.orElseThrow());
		}

		List<Object> sources(Object manager, String file) throws Exception {
			List<Object> sources = new ArrayList<>();
			for (Object each : (List<?>) resourceManager.getMethod("getResourceStack", identifier).invoke(manager, id(file))) {
				sources.add(resource.getMethod("source").invoke(each));
			}
			return sources;
		}

		List<Object> packs(Object manager) throws Exception {
			return ((java.util.stream.Stream<?>) resourceManager.getMethod("listPacks").invoke(manager))
					.map(Object.class::cast).toList();
		}

		@SuppressWarnings("unchecked")
		Map<String, Integer> stacks(Object manager, String directory) throws Exception {
			Map<Object, List<?>> found = (Map<Object, List<?>>) resourceManager.getMethod("listResourceStacks", String.class,
					Predicate.class).invoke(manager, directory, (Predicate<Object>) id -> true);
			Map<String, Integer> sizes = new java.util.TreeMap<>();
			for (Map.Entry<Object, List<?>> each : found.entrySet()) sizes.put(each.getKey().toString(), each.getValue().size());
			return sizes;
		}

		@SuppressWarnings("unchecked")
		Set<String> listed(Object manager, String directory) throws Exception {
			Map<Object, Object> found = (Map<Object, Object>) resourceManager.getMethod("listResources", String.class,
					Predicate.class).invoke(manager, directory, (Predicate<Object>) id -> true);
			Set<String> names = new TreeSet<>();
			for (Object id : found.keySet()) names.add(id.toString());
			return names;
		}
	}
}
