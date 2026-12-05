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

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.HashMap;

import net.forbric.api.DiscoveredMod;
import net.forbric.kernel.boot.CarrierOwnMod;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.javafmlmod.FMLModContainer;
import net.neoforged.fml.mclanguageprovider.MinecraftModContainer;
import net.neoforged.neoforgespi.language.IModInfo;

/**
 * The game side of the kernel's mod-container factory — the one entry point the boot side calls by name.
 *
 * <p>Everything here used to be reflection on the boot side: {@code Class.forName} for six types, four
 * {@link java.lang.reflect.Proxy} instances switching on method names, and an ASM-generated {@code ModContainer}
 * subclass. None of it could be checked by a compiler, and the proxies in particular answered every method they
 * did not name with a silent null. Sixteen of the thirty-seven SPI methods involved were answered that way.
 *
 * <h2>What is still reflective, and why that is not a shortfall</h2>
 *
 * <p>{@link #genuineFmlContainer} still reads fields by name. That is irreducible: it allocates a
 * {@code FMLModContainer} WITHOUT running a constructor (its only one is the loader-facing 4-arg form, which
 * would run genuine FancyModLoader mod-class discovery) and then writes {@code final} fields directly. Naming a
 * final field to write it is reflection by definition. What the game side buys here is that every TYPE is
 * checked — a renamed class is now a build failure — while only the field names remain strings.
 */
public final class KernelContainers {
	private KernelContainers() {
	}

	/**
	 * An {@code IModInfo} for {@code modId}, backed by {@code jar} when the mod has one.
	 *
	 * <p>Returns {@code Object} because the caller is boot-side and cannot name the type. This is the only cast
	 * in the chain, and it sits exactly at the boundary that is untyped by construction.
	 *
	 * <p>Every mod this class describes is a NeoForge mod, so it shares its jar's one file with the jar's other NeoForge
	 * mods ({@link KernelModInfo#neoForge}), unless {@code -Dforbric.modFilePerJar=off}.
	 */
	public static Object modInfo(String modId, Path jar) {
		return KernelModInfo.neoForge(modId, jar, null);
	}

	/**
	 * The {@code "minecraft"} container, which NeoForge treats as always present and the kernel never published.
	 *
	 * <p>{@code javap} on {@code ModLoadingContext.getActiveContainer}: when no container is active it falls back
	 * to {@code ModList.get().getModContainerById("minecraft").orElseThrow(...)}, and the supplier behind that
	 * throw is the one that says "Where is minecraft???!". So any mod calling a context-sensitive registration —
	 * {@code registerExtensionPoint} is the common one — from OUTSIDE a window the kernel wraps did not get a
	 * wrong answer, it got an exception out of NeoForge's own code with a message that names nothing useful.
	 *
	 * <p>NeoForge's own {@code MinecraftModContainer} is used rather than a kernel stand-in, and its
	 * {@code getEventBus()} returns null by design — which is exactly why the caller publishes it into the
	 * by-id index ONLY, and never into the list the mod-bus fan-out walks.
	 *
	 * <p>Its info describes the game as NeoForge's own does ({@code CarrierOwnMod.minecraft}): "Minecraft", the
	 * game's version, Mojang's license. A mod reading the game version as
	 * {@code getModContainerById("minecraft").get().getModInfo().getVersion()} reads {@code 26.2}, not {@code 0.0}.
	 */
	public static Object minecraftContainer() {
		return minecraftContainer(null);
	}

	/**
	 * {@link #minecraftContainer()} described by {@code declared}, the entry {@code CarrierOwnMod.minecraft(gameJars)}
	 * built at the version the game jar's own manifest declares.
	 *
	 * @param declared a {@code net.forbric.api.DiscoveredMod}, or null to take the version the kernel's Fabric loader
	 *                 registered for the game
	 */
	public static Object minecraftContainer(Object declared) {
		DiscoveredMod mod = declared instanceof DiscoveredMod given ? given
				: CarrierOwnMod.minecraft(CarrierOwnMod.gameVersion());
		return new MinecraftModContainer(KernelModInfo.of(CarrierOwnMod.MINECRAFT_ID, null, mod));
	}

	/**
	 * A {@code ModContainer} for {@code modId} whose {@code getEventBus()} returns {@code bus}.
	 *
	 * @param bus a {@code net.neoforged.bus.api.IEventBus}, handed over untyped from the boot side
	 * @param jar the mod's own jar, or null for a presence alias
	 */
	public static Object container(String modId, Object bus, Path jar) {
		return container(modId, bus, jar, null);
	}

	/**
	 * As {@link #container(String, Object, Path)}, describing the mod with the {@code [[mods]]} entry its own jar
	 * declared.
	 *
	 * @param declared a {@code net.forbric.api.DiscoveredMod}, or null to describe the mod from what discovery
	 *                 published — which knows nothing of a mod nested inside another mod's jar
	 */
	public static Object container(String modId, Object bus, Path jar, Object declared) {
		IEventBus eventBus = (IEventBus) bus;
		IModInfo modInfo = KernelModInfo.neoForge(modId, jar,
				declared instanceof DiscoveredMod mod ? mod : null);

		ModContainer genuine = genuineFmlContainer(modId, modInfo, eventBus);
		if (genuine != null) return genuine;

		ForbricLog.debug("[Forbric/Container] built ModContainer for '%s'", modId);
		return new KernelModContainer(modInfo, eventBus);
	}

	/**
	 * Allocates a genuine {@code FMLModContainer} and fills only the fields the mod-facing API reads.
	 *
	 * <p>Why the genuine class and not the kernel's own subclass: a subclass satisfies every abstract-typed call
	 * but NOT an {@code instanceof}. Real NeoForge library mods resolve their bus with
	 * {@code ModList.get().getModContainerById(id)} and then narrow to {@code FMLModContainer} — Bookshelf does,
	 * and threw {@code IllegalStateException: Mod 'bookshelf' is not an FML mod!} against the generated type,
	 * aborting its construction.
	 *
	 * <p>{@code scanResults}/{@code modClasses}/{@code layer} stay null: they only feed the genuine loader's own
	 * construction path, which never runs here.
	 *
	 * <p>Returns null — caller falls back to {@link KernelModContainer} — if anything is missing, so a runtime
	 * without javafmlmod still boots.
	 *
	 * <p>Allocated and filled with the JDK's own means, not MinecraftForge's {@code UnsafeHacks}, which this used until
	 * the genuine NeoForge base was measured: there, with no MinecraftForge on the classpath, every one of 74 NeoForge
	 * mods fell back to the kernel's subclass and failed {@code instanceof FMLModContainer}. {@code UnsafeHacks.newInstance}
	 * is {@code Unsafe.allocateInstance} and {@code setField} an {@code Unsafe.putObject} at the field's offset; this is
	 * the same allocation and, for these non-static fields, the same write.
	 */
	private static ModContainer genuineFmlContainer(String modId, IModInfo modInfo, IEventBus bus) {
		try {
			FMLModContainer container = allocate(FMLModContainer.class);
			set(FMLModContainer.class, "eventBus", container, bus);
			set(ModContainer.class, "modId", container, modId);
			set(ModContainer.class, "namespace", container, modId);
			set(ModContainer.class, "modInfo", container, modInfo);
			set(ModContainer.class, "extensionPoints", container, new HashMap<>());

			ForbricLog.debug("[Forbric/Container] built genuine FMLModContainer for '%s'", modId);
			return container;
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/Container] no genuine FMLModContainer for '%s' — using the kernel's own subclass, which"
					+ " fails a mod's instanceof FMLModContainer check", modId);
			return null;
		}
	}

	/**
	 * Writes one instance field, final included: {@code setAccessible(true)} is enough for a NON-STATIC final field of an
	 * ordinary class (the carve-out deserialization relies on), the technique {@code PassiveSeeder} and
	 * {@code KernelFmlTransformerView} already use on the same loader.
	 */
	private static void set(Class<?> owner, String name, Object target, Object value) throws Exception {
		Field field = owner.getDeclaredField(name);
		field.setAccessible(true);
		field.set(target, value);
	}

	/**
	 * One of the kernel's mod descriptors ({@link KernelModInfo}, {@link KernelModFileInfo}, {@link KernelModFile}),
	 * which extend FML's {@code ModInfo}, {@code ModFileInfo} and {@code ModFile} and are allocated without FML's
	 * constructors, as {@link #genuineFmlContainer} allocates {@code FMLModContainer}. There is no fallback: a descriptor
	 * that is not FML's concrete type is the defect these classes exist to remove.
	 */
	static <T> T allocateDescriptor(Class<T> type) {
		try {
			return allocate(type);
		} catch (ReflectiveOperationException unallocatable) {
			throw new IllegalStateException("cannot allocate " + type.getName() + " without a constructor", unallocatable);
		}
	}

	/** An instance with no constructor run, from {@code sun.misc.Unsafe.allocateInstance} — the class IS initialised. */
	static <T> T allocate(Class<T> type) throws ReflectiveOperationException {
		Class<?> unsafeType = Class.forName("sun.misc.Unsafe");
		Field theUnsafe = unsafeType.getDeclaredField("theUnsafe");
		theUnsafe.setAccessible(true);
		Object unsafe = theUnsafe.get(null);
		return type.cast(unsafeType.getMethod("allocateInstance", Class.class).invoke(unsafe, type));
	}
}
