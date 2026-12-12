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

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import net.forbric.api.DiscoveredMod;
import net.forbric.api.ModPresence;
import net.forbric.api.Side;
import net.forbric.api.Ecosystem;
import net.forbric.api.ForeignType;
import net.forbric.kernel.discovery.ForbricModDiscoverer;
import net.forbric.kernel.discovery.ModAnnotationScanner;
import net.forbric.kernel.metadata.forge.LanguageProviders;
import net.forbric.kernel.metadata.forge.ModsTomlParser;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;
import net.forbric.kernel.util.Reflect;
import net.forbric.api.CompatibilityFindings;
import net.forbric.api.ModCatalog;

/**
 * Constructs discovered NeoForge {@code @Mod} classes natively — the M3 keystone for real mods.
 *
 * <p>For each mod jar it ASM-scans for {@code @Mod} classes ({@link ModAnnotationScanner}) and constructs each on
 * its own mod-event bus. No FancyModLoader discovery / module layer / sorting runs — the kernel owns construction.
 * Each constructed mod's bus is returned so the caller can fire {@code RegisterEvent} on it (flushing the mod's
 * {@code DeferredRegister}s).
 *
 * <p>Each mod gets a {@code BusBuilder} {@code IEventBus} + a kernel-manufactured {@code ModContainer}, with the ctor
 * filled by parameter type ({@code IEventBus} → bus, {@code Dist} → dist, {@code ModContainer} → container).
 */
public final class KernelModLoader {
	private KernelModLoader() {
	}

	/** A constructed mod and the NeoForge {@code IEventBus} the caller fires {@code RegisterEvent} at. */
	public record ConstructedMod(String modId, String className, Ecosystem family, Object bus) {}

	/**
	 * A NeoForge mod's identity: ONE bus and ONE {@code ModContainer} per mod id, shared by every {@code @Mod} class
	 * that declares that id. Genuine NeoForge works the same way — a mod has one container and one bus, not one per
	 * annotated class — and here it is also forced by {@code ModList.setLoadedMods}, whose {@code indexedMods} is
	 * built with {@code Collectors.toMap(ModContainer::getModId, identity())}: two containers sharing an id throw
	 * {@code IllegalStateException: Duplicate key}. Real mods do ship several (balm: {@code NeoForgeBalm} +
	 * {@code NeoForgeBalmClient}; FallingTree the same).
	 */
	public record NeoIdentity(Object bus, Object container) {}

	/**
	 * The NeoForge mods this kernel loaded, by mod id — their bus and container, as published to {@code ModList}, and in
	 * {@code ModList}'s order (see {@link #published}).
	 *
	 * <p>Exposed so the lifecycle can post the FML setup events ({@code FMLCommonSetupEvent},
	 * {@code FMLClientSetupEvent}, {@code FMLLoadCompleteEvent}) at every mod, which needs exactly this pairing.
	 */
	public static Map<String, NeoIdentity> publishedNeoMods() {
		return publishedNeo;
	}

	private static volatile Map<String, NeoIdentity> publishedNeo = Map.of();

	/** {@code off}: defer populating {@code ModList} with mod containers until mod loading (after {@code Bootstrap}). */
	static final String EARLY_MODLIST_SWITCH = "forbric.earlyModListContainers";

	private record PreSeeded(ClassLoader loader, List<Path> jars, Prepared prepared) {}
	private static volatile PreSeeded preSeeded;

	/**
	 * Pre-builds and publishes NeoForge mod containers into {@code ModList} before {@code Bootstrap.bootStrap()}, so
	 * mixins firing inside {@code BuiltInRegistries.<clinit>} that ask {@code ModList.get().getModContainerById(id)}
	 * find their container and event bus. The exact {@link Prepared} state is reused later by {@link #prepareMods}.
	 */
	static void preSeedModList(ClassLoader cl, List<Path> modJars) {
		if ("off".equalsIgnoreCase(net.forbric.kernel.util.ForbricSwitches.get(EARLY_MODLIST_SWITCH, "on"))
				|| cl == null || modJars == null || modJars.isEmpty()) {
			preSeeded = null;
			return;
		}
		try {
			Prepared prep = prepareMods(cl, modJars);
			preSeeded = new PreSeeded(cl, List.copyOf(modJars), prep);
			ForbricLog.info("[Forbric/ModLoader] pre-seeded ModList with %d NeoForge mod container(s) before "
					+ "Bootstrap (-D%s=off to defer until mod loading)", prep.publishedNeo().size(), EARLY_MODLIST_SWITCH);
		} catch (Throwable t) {
			preSeeded = null;
			Caught.warn(t, "[Forbric/ModLoader] could not pre-seed ModList before Bootstrap; containers will be "
					+ "published during mod loading");
		}
	}

	/** Test seam: clears any cached pre-seeded {@link Prepared} state. */
	static void clearPreSeeded() {
		preSeeded = null;
	}

	/**
	 * The part of {@link #publishedNeoMods()} that declares no {@code @Mod} class — see
	 * {@link #declaredWithoutClass}. Its buses carry only what an {@code @EventBusSubscriber} put there, and the
	 * lifecycle needs them apart because it posts {@code RegisterEvent} per CONSTRUCTED mod, a list these are
	 * deliberately not in.
	 */
	public static Map<String, NeoIdentity> classlessNeoMods() {
		return classlessNeo;
	}

	private static volatile Map<String, NeoIdentity> classlessNeo = Map.of();

	/** The jar that declares each of {@link #classlessNeoMods()}. */
	private static volatile Map<String, Path> classlessNeoJars = Map.of();

	/**
	 * The one mod of {@link #classlessNeoMods()} that {@code jar} declares, or null when it declares none or several.
	 *
	 * <p>FML injects a jar's {@code @EventBusSubscriber} classes through the containers of that jar's mods, and a
	 * subscriber that names no mod id belongs to the container injecting it. A mod with no {@code @Mod} class gets
	 * a container like any other, so an unnamed subscriber in its jar is its own — which only this can say, since
	 * no {@code @Mod} class in that jar names it.
	 */
	static String soleClasslessNeoModIn(Path jar) {
		String only = null;
		for (Map.Entry<String, Path> entry : classlessNeoJars.entrySet()) {
			if (!entry.getValue().equals(jar)) continue;
			if (only != null) return null;
			only = entry.getKey();
		}
		return only;
	}

	/**
	 * The scanned, sorted, and pre-published state of a boot's NeoForge mods, ready either for per-mod construction
	 * tasks ({@link #constructSingleMod} + {@link #settleConstructedMods}) or for the legacy three-pass
	 * {@link #constructMods}.
	 */
	record Prepared(
			List<ModAnnotationScanner.ModClassInfo> claimed,
			Map<String, Path> jarOfMod,
			List<String> modOrder,
			Map<String, NeoIdentity> neo,
			Map<String, NeoIdentity> classless,
			Map<String, Path> classlessJars,
			Map<String, NeoIdentity> aliases,
			Map<String, NeoIdentity> publishedNeo) {

		/** One task per NeoForge mod in dependency order (both {@code @Mod} mods and classless mods). */
		List<ModTask> modTasks() {
			Map<String, List<ModAnnotationScanner.ModClassInfo>> classesByMod = new LinkedHashMap<>();
			for (ModAnnotationScanner.ModClassInfo info : claimed) {
				classesByMod.computeIfAbsent(safeId(info), k -> new ArrayList<>()).add(info);
			}
			List<ModTask> tasks = new ArrayList<>();
			Set<String> seen = new LinkedHashSet<>();
			for (Map.Entry<String, NeoIdentity> entry : publishedNeo.entrySet()) {
				String modId = entry.getKey();
				seen.add(modId);
				Path jar = jarOfMod.containsKey(modId) ? jarOfMod.get(modId) : classlessJars.get(modId);
				tasks.add(new ModTask(modId, entry.getValue(), jar,
						List.copyOf(classesByMod.getOrDefault(modId, List.of()))));
			}
			// Any @Mod whose container failed to build is still scheduled so its construction failure is reported.
			for (Map.Entry<String, List<ModAnnotationScanner.ModClassInfo>> entry : classesByMod.entrySet()) {
				if (seen.add(entry.getKey())) {
					tasks.add(new ModTask(entry.getKey(), null, jarOfMod.get(entry.getKey()),
							List.copyOf(entry.getValue())));
				}
			}
			return tasks;
		}
	}

	/** One mod's slice of "Mod Construction": its identity, jar, and {@code @Mod} classes in native order. */
	record ModTask(String modId, NeoIdentity identity, Path jar, List<ModAnnotationScanner.ModClassInfo> classes) {}

	/** One {@code @Mod} class whose constructor threw during {@link #constructSingleMod}. */
	record FailedClass(ModAnnotationScanner.ModClassInfo info, Throwable cause) {}

	/** What {@link #constructSingleMod} produced for one mod on its worker thread. */
	record ModConstructionOutcome(
			ModTask task,
			List<ConstructedMod> built,
			List<ModAnnotationScanner.ModClassInfo> otherSideClasses,
			List<FailedClass> failures) {
		boolean failed() {
			return !failures.isEmpty();
		}
	}

	/**
	 * Scans and arbitrates {@code modJars}, sorts them by dependency and native class order, builds containers for
	 * {@code @Mod} mods, presence aliases, and classless mods, and publishes {@code ModList}.
	 */
	static Prepared prepareMods(ClassLoader cl, List<Path> modJars) {
		PreSeeded cached = preSeeded;
		if (cached != null && cached.loader() == cl && cached.jars().equals(modJars)) {
			preSeeded = null;
			return cached.prepared();
		}
		// Phase 1 — scan and ARBITRATE everything first, so the full NeoForge mod set is known before any mod's
		// constructor runs. A universal jar ships one @Mod per family; only the family that OWNS the jar may
		// construct, or the same mod initialises once per live ecosystem (see MultiLoaderArbiter).
		List<ModAnnotationScanner.ModClassInfo> claimed = new ArrayList<>();
		// modId -> the jar it came from, so its container can hand the mod its OWN files (see
		// KernelModContainerFactory.create's jar parameter).
		Map<String, Path> jarOfMod = new LinkedHashMap<>();
		for (Path jar : modJars) {
			List<ModAnnotationScanner.ModClassInfo> mods;
			try {
				mods = ModAnnotationScanner.scan(jar);
			} catch (Throwable t) {
				Caught.warn(t, "[Forbric/ModLoader] could not scan %s for @Mod classes", jar.getFileName());
				continue;
			}
			for (ModAnnotationScanner.ModClassInfo info : mods) {
				if (MultiLoaderArbiter.suppressedFor(jar, info.family)) continue;

				claimed.add(info);
				if (info.modId != null) jarOfMod.putIfAbsent(info.modId, jar);
			}
		}

		// Discover any NeoForge IModLanguageLoader services declared by loaded jars (including nested LIBRARY jars
		// such as a Kotlin language runtime), so classless mods and IModInfo.getLoader() know which language
		// providers are genuinely present on this boot.
		ModLanguageServices.discover(cl, modJars);

		// What each jar's own manifest declares, by id. Every container below is described with it, and it is the
		// only list that knows a mod with no @Mod class at all. See declaredMods.
		Map<String, Declared> declared = declaredMods(modJars);

		// Phase 1b — put them in DEPENDENCY order. Until now this list was in jar-file-name order, alphabetically,
		// which is not an order at all: a mod whose jar sorts before a library it requires was constructed first
		// and called that library's API before the library had initialised. What comes back is an error inside the
		// library, attributed to the library, on a line that has nothing to do with the cause. Both real loaders
		// sort by dependency before they construct anything.
		List<String> modOrder = dependencyOrder();
		claimed = orderByDependency(claimed, modOrder);
		// Phase 1c — the @Mod classes of ONE mod in the order NeoForge constructs them, which is not the class-name
		// order the scanner hands back. See nativeClassOrder.
		claimed = nativeClassOrder(claimed);

		// Phase 2 — build every NeoForge mod's identity. They are PUBLISHED below, before phase 3, because a mod's constructor may ask its family's ModList about ITSELF, and against the kernel's
		// empty ModList that is fatal to that mod (Bookshelf: "Could not find mod 'bookshelf'" from getModBus;
		// Architectury: "Mod 'architectury' is not available!"). Publishing both sets up front also makes inter-mod
		// queries work regardless of construction order.
		//
		// The price, paid on both sides: between the publish and a given mod's own construction its container is
		// half-built — {@code getMod()} answers null where an unpublished list answered an honest empty Optional.
		// That is the better trade for the shape these mods actually use (resolve my container, take its bus), and
		// it is the shape to recognise if a mod ever complains that a NEIGHBOUR exists but has no instance.
		Map<String, NeoIdentity> neo = new LinkedHashMap<>();
		for (ModAnnotationScanner.ModClassInfo info : claimed) {
			String modId = safeId(info);
			if (neo.containsKey(modId)) continue;

			try {
				Object bus = KernelBusSupport.makeModBus(cl);
				Path jar = jarOfMod.get(modId);
				neo.put(modId, new NeoIdentity(bus,
						KernelModContainerFactory.create(cl, modId, bus, jar, declaredIn(declared, modId, jar))));
			} catch (Throwable t) {
				Caught.warn(t, "[Forbric/ModLoader] could not build ModContainer for NeoForge mod %s", modId);
			}
		}
		// Presence aliases: a mod whose NeoForge jar lost cross-jar arbitration is still HERE — the winner's jar is
		// 98–100% the same classes — but without an entry ModList.get().isLoaded(id) answers false, and a NeoForge
		// mod that gates an integration on that check silently disables it. A container with no @Mod behind it:
		// identity only, since the winner already ran the mod's initialisation and registered its content.
		Map<String, NeoIdentity> aliases = new LinkedHashMap<>();
		for (DuplicateModArbiter.Alias alias
				: DuplicateModArbiter.current().aliasesFor(Ecosystem.NEOFORGE)) {
			if (neo.containsKey(alias.modId())) continue; // a real @Mod already owns it
			try {
				Object bus = KernelBusSupport.makeModBus(cl);
				aliases.put(alias.modId(),
						new NeoIdentity(bus, KernelModContainerFactory.create(cl, alias.modId(), bus)));
				ForbricLog.info("[Forbric/ModLoader] presence alias '%s' — its NeoForge jar lost arbitration, but "
						+ "the winning jar supplies the classes; ModList.isLoaded now answers", alias.modId());
			} catch (Throwable t) {
				Caught.warn(t, "[Forbric/ModLoader] could not alias %s into ModList", alias.modId());
			}
		}
		// Declared-only mods: a [[mods]] entry with no @Mod class behind it. That is a legal NeoForge mod — FML gives
		// every mod it lists an FMLModContainer, classes or not, and lowcodefml is mapped onto the same provider —
		// but the kernel built containers only for @Mod classes, so these were in no ModList at all. LibJF paid for
		// it: its Translate module is exactly this shape, LibJF enumerates ModList for `libjf:config` entry points,
		// and the config native NeoForge registers for it never existed here. So were the Modrinth datapack
		// wrappers (mr_fall_effects, mr_no_croptrample), which native NeoForge lists and version-checks.
		//
		// Unlike an alias these ARE the mod, not a stand-in for one that loaded under another jar: they stay in
		// publishedNeo so an @EventBusSubscriber naming them finds their bus and the lifecycle reaches it. They
		// are kept out of `neo`, whose ids are settled by what their constructors did — a mod with no constructor
		// cannot have one that threw.
		Set<String> taken = new LinkedHashSet<>(neo.keySet());
		for (ModAnnotationScanner.ModClassInfo info : claimed) taken.add(safeId(info));
		taken.addAll(aliases.keySet());
		Map<String, NeoIdentity> classless = new LinkedHashMap<>();
		Map<String, Path> classlessJars = new LinkedHashMap<>();
		for (Declared entry : declaredWithoutClass(declared, taken, Ecosystem.NEOFORGE)) {
			String modId = entry.mod().getId();
			try {
				Object bus = KernelBusSupport.makeModBus(cl);
				classless.put(modId, new NeoIdentity(bus,
						KernelModContainerFactory.create(cl, modId, bus, entry.jar(), entry.mod())));
				classlessJars.put(modId, entry.jar());
			} catch (Throwable t) {
				Caught.warn(t, "[Forbric/ModLoader] could not build a ModContainer for NeoForge mod %s, which declares "
						+ "no @Mod class", modId);
			}
		}
		if (!classless.isEmpty()) {
			ForbricLog.info("[Forbric/ModLoader] %d NeoForge mod(s) declare no @Mod class and now have a container "
					+ "of their own, as NeoForge gives every mod it lists — ModList, a config, and a bus for their "
					+ "@EventBusSubscriber classes (-D%s=off to go back): %s", classless.size(), CLASSLESS_SWITCH,
					classless.keySet());
		}
		classlessNeo = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(classless));
		classlessNeoJars = Map.copyOf(classlessJars);

		// Aliases go into ModList but NOT into publishedNeo: nothing must post setup events at a mod that has no
		// @Mod class here, and no caller should resolve an alias as if it were a constructed mod.
		// The mods with no @Mod class take their place in the same dependency order as the rest, not after all of
		// them: native NeoForge sorts every mod it lists together, and a mod that requires a declared-only library is
		// dispatched after it.
		publishedNeo = published(neo, classless, modOrder);
		Map<String, NeoIdentity> published = new LinkedHashMap<>(publishedNeo);
		published.putAll(aliases);

		publishNeoModList(cl, published, false);
		return new Prepared(claimed, jarOfMod, modOrder, neo, classless, classlessJars, aliases, publishedNeo);
	}

	/**
	 * Constructs all {@code @Mod} classes belonging to one mod on the current {@code modloading-worker} thread, where
	 * the per-mod task has already set {@code task.identity().container()} active in {@code ModLoadingContext}.
	 * Stops at the first throwing {@code @Mod} class for this mod, as native {@code FMLModContainer.constructMod} does.
	 */
	static ModConstructionOutcome constructSingleMod(ClassLoader cl, ModTask task, Side side) {
		List<ConstructedMod> built = new ArrayList<>();
		List<ModAnnotationScanner.ModClassInfo> otherSide = new ArrayList<>();
		List<FailedClass> failures = new ArrayList<>();
		for (ModAnnotationScanner.ModClassInfo info : task.classes()) {
			if (!info.runsOn(side.distName())) {
				otherSide.add(info);
				ForbricLog.info("[Forbric/ModLoader] @Mod %s (%s) declares it belongs to %s — not constructing it "
						+ "on %s, which is what its own annotation asks for", task.modId(), info.className,
						info.dists, side.distName());
				continue;
			}
			try {
				NeoIdentity identity = task.identity();
				if (identity == null) {
					throw new IllegalStateException("no ModContainer was built for NeoForge @Mod " + task.modId());
				}
				Object instance = constructNeoMod(cl, info.className, identity.bus(), identity.container(), side);
				ForbricLog.info("[Forbric/ModLoader] constructed @Mod %s (NeoForge, %s) -> %s",
						task.modId(), info.className, instance);
				built.add(new ConstructedMod(task.modId(), info.className, info.family, identity.bus()));
			} catch (Throwable t) {
				Caught.expected(t);
				failures.add(new FailedClass(info, t));
				break;
			}
		}
		return new ModConstructionOutcome(task, built, otherSide, failures);
	}

	/**
	 * Settles per-mod construction outcomes on the caller thread in deterministic mod order: records pending
	 * construction failures, marks degraded/withdrawn mods in {@link ModCatalog}, and withdraws failed containers from
	 * {@code ModList}.
	 */
	static List<ConstructedMod> settleConstructedMods(ClassLoader cl, Prepared prep,
			List<ModConstructionOutcome> outcomes) {
		List<ConstructedMod> built = new ArrayList<>();
		Set<String> otherSide = new LinkedHashSet<>();
		Map<String, List<String>> failedNeo = new LinkedHashMap<>();
		for (ModConstructionOutcome outcome : outcomes) {
			if (outcome == null) continue;
			built.addAll(outcome.built());
			for (ModAnnotationScanner.ModClassInfo info : outcome.otherSideClasses()) {
				recordNeoOutcome(info, false, null, otherSide, failedNeo);
			}
			for (FailedClass failed : outcome.failures()) {
				ModAnnotationScanner.ModClassInfo info = failed.info();
				Throwable t = failed.cause();
				recordNeoOutcome(info, true, t, otherSide, failedNeo);
				ForbricLog.error("[Forbric/ModLoader] failed to construct @Mod %s: %s — \"%s\" stops the boot on it once every "
						+ "mod has been constructed", info.className, Reflect.unwrap(t), RegistrationStop.CONSTRUCTION);
				NeoIdentity identity = outcome.task().identity();
				RegistrationStop.pending(RegistrationStop.CONSTRUCTION, outcome.task().modId(),
						RegistrationStop.failedToLoadMod(cl, identity == null ? null : identity.container(), t));
			}
		}
		Set<String> neoConstructed = constructedIds(built);
		NeoSettlement settled = settleNeo(otherSide, neoConstructed, failedNeo.keySet());
		Set<String> neoBuilt = settled.kept();
		markPartlyConstructed(settled.degraded(), failedNeo);
		if (neoNeedsWithdrawal(prep.neo().keySet(), neoBuilt)) {
			List<String> droppedNeo = new ArrayList<>();
			Map<String, NeoIdentity> keptNeo = keepConstructed(prep.neo(), neoBuilt, droppedNeo);
			publishedNeo = published(keptNeo, prep.classless(), prep.modOrder());

			Map<String, NeoIdentity> republish = new LinkedHashMap<>(publishedNeo);
			republish.putAll(prep.aliases());
			publishNeoModList(cl, republish, true);
			ForbricLog.warn("[Forbric/ModLoader] withdrew %d NeoForge container(s) from ModList — their @Mod "
					+ "constructor threw, so the bus those containers hand out is one nothing will ever post "
					+ "to %s", droppedNeo.size(), droppedNeo);
			for (String id : droppedNeo) markWithdrawn(List.of(id), constructorThrew(failedNeo.get(id)));
		}
		return built;
	}

	/** Scans + constructs every {@code @Mod} in {@code modJars}. Best-effort per mod. */
	public static List<ConstructedMod> constructMods(ClassLoader cl, List<Path> modJars, Side side) {
		Prepared prep = prepareMods(cl, modJars);
		List<ModAnnotationScanner.ModClassInfo> claimed = prep.claimed();
		List<String> modOrder = prep.modOrder();
		Map<String, NeoIdentity> neo = prep.neo();
		Map<String, NeoIdentity> classless = prep.classless();
		Map<String, NeoIdentity> aliases = prep.aliases();

		// Phase 3 — construct.
		List<ConstructedMod> built = new ArrayList<>();
		// @Mod classes this side is not supposed to construct. They keep their container — the mod IS installed,
		// and a neighbour asking about it must be told so — they simply do not run here.
		Set<String> otherSide = new LinkedHashSet<>();
		// NeoForge mod ids at least one of whose @Mod constructors threw, with the classes that threw. Kept apart
		// from otherSide because one id can be in both: see settleNeo.
		Map<String, List<String>> failedNeo = new LinkedHashMap<>();
		// The classes to construct here, in the claimed order.
		List<Integer> here = new ArrayList<>();
		for (int i = 0; i < claimed.size(); i++) {
			ModAnnotationScanner.ModClassInfo info = claimed.get(i);
			// Every claimed @Mod is NeoForge's: the scanner records no MinecraftForge @Mod (Forbric no longer loads them).
			// NeoForge's @Mod declares which sides it belongs to, and the kernel constructed every class on every
			// side regardless. Sodium's SodiumForgeMod says dist = {CLIENT}; on a dedicated server its constructor
			// reaches a client-only type and dies with a NoClassDefFoundError blamed on the mod.
			if (!info.runsOn(side.distName())) {
				recordNeoOutcome(info, false, null, otherSide, failedNeo);
				ForbricLog.info("[Forbric/ModLoader] @Mod %s (%s) declares it belongs to %s — not constructing it "
						+ "on %s, which is what its own annotation asks for", safeId(info), info.className,
						info.dists, side.distName());
				continue;
			}
			here.add(i);
		}
		// Each on NeoForge's own modloading-worker pool, as soon as the mods it waits for are constructed, the way
		// ModLoader.constructMods runs them (NeoParallelDispatch); one mod's classes one after another, in the order
		// nativeClassOrder put them in, as FMLModContainer.constructMod constructs them. It ran on the caller's thread, one mod after another: main on a
		// server, the render thread on a client.
		java.util.concurrent.atomic.AtomicReferenceArray<ConstructedMod> constructed =
				new java.util.concurrent.atomic.AtomicReferenceArray<>(claimed.size());
		final List<ModAnnotationScanner.ModClassInfo> toConstruct = claimed;
		List<Throwable> threw = NeoParallelDispatch.run(NeoParallelDispatch.parallelExecutor(cl), here,
				i -> safeId(toConstruct.get(i)), dependencyAfter,
				i -> constructed.set(i, constructNeoFamilyMod(cl, toConstruct.get(i), neo.get(safeId(toConstruct.get(i))), side)));
		// What each class came to, handled here, on the caller's thread and in the order they were claimed, exactly as
		// when the caller constructed them itself.
		for (int k = 0; k < here.size(); k++) {
			int i = here.get(k);
			if (threw.get(k) == null) {
				built.add(constructed.get(i));
			} else {
				ModAnnotationScanner.ModClassInfo info = claimed.get(i);
				Throwable t = threw.get(k);
				// A constructor that died on a class its jar names and this instance lacks: the audit's suspicion, seen.
				AbiLinkAudit.observed(t);
				recordNeoOutcome(info, true, t, otherSide, failedNeo);
				// Natively FMLModContainer.constructMod throws fml.modloadingissue.failedtoloadmod naming the mod, and once
				// every mod has been constructed "Mod Construction" stops the boot on it (RegistrationStop, D82). Not a
				// failure the kernel carries on from, so not a Caught failure site: the throw is handed on as the value
				// that stop reports, and this line says where it came from.
				Caught.expected(t);
				ForbricLog.error("[Forbric/ModLoader] failed to construct @Mod %s: %s — \"%s\" stops the boot on it once every "
						+ "mod has been constructed", info.className, Reflect.unwrap(t), RegistrationStop.CONSTRUCTION);
				NeoIdentity identity = neo.get(safeId(info));
				RegistrationStop.pending(RegistrationStop.CONSTRUCTION, safeId(info),
						RegistrationStop.failedToLoadMod(cl, identity == null ? null : identity.container(), t));
			}
		}
		// A mod whose constructor threw must come back OUT. A NeoForge mod whose constructor threw used to stay in
		// ModList holding a container that passes instanceof FMLModContainer and hands out a live-looking bus — so a LIBRARY mod resolving it and registering onto that bus was
		// registering into nothing, and a mod asking whether its dependency's container exists was told yes about
		// a mod that never finished loading.
		//
		// Presence aliases are deliberately kept: they have no @Mod class here by construction, so "did not
		// construct" is their normal state, not a failure. And the withdrawn mod's FILE entry stays in the by-id
		// map, because its jar really is present — what comes out is the container.
		//
		// Each id is settled from ALL of its @Mod classes (settleNeo): RollingGate's client-only class used to
		// stand in for its common class that threw, and the mod read as fine everywhere a player could look.
		Set<String> neoConstructed = constructedIds(built);
		NeoSettlement settled = settleNeo(otherSide, neoConstructed, failedNeo.keySet());
		Set<String> neoBuilt = settled.kept();
		markPartlyConstructed(settled.degraded(), failedNeo);
		if (neoNeedsWithdrawal(neo.keySet(), neoBuilt)) {
			List<String> droppedNeo = new ArrayList<>();
			Map<String, NeoIdentity> keptNeo = keepConstructed(neo, neoBuilt, droppedNeo);
			// A declared-only mod has no constructor that could have thrown, so it stays whatever else went.
			publishedNeo = published(keptNeo, classless, modOrder);

			Map<String, NeoIdentity> republish = new LinkedHashMap<>(publishedNeo);
			republish.putAll(aliases);
			// allowEmpty: "every NeoForge mod failed and there are no aliases" must publish an EMPTY list rather
			// than leave the full one standing.
			publishNeoModList(cl, republish, true);
			ForbricLog.warn("[Forbric/ModLoader] withdrew %d NeoForge container(s) from ModList — their @Mod "
					+ "constructor threw, so the bus those containers hand out is one nothing will ever post "
					+ "to %s", droppedNeo.size(), droppedNeo);
			for (String id : droppedNeo) markWithdrawn(List.of(id), constructorThrew(failedNeo.get(id)));
		}
		return built;
	}

	/**
	 * The published entries whose {@code @Mod} constructor actually ran, in their original order.
	 *
	 * <p>The reason: a container left standing for a mod that never constructed passes {@code instanceof} and hands out a live-looking event bus that nothing
	 * will ever post to. So a library mod resolving it registers into nothing, and the failure surfaces much
	 * later somewhere that names neither mod.
	 *
	 * @param dropped receives the ids that come out, in order, for the log line
	 */
	static <T> Map<String, T> keepConstructed(Map<String, T> published, Set<String> constructed,
			List<String> dropped) {
		Map<String, T> kept = new LinkedHashMap<>();
		for (Map.Entry<String, T> entry : published.entrySet()) {
			if (constructed.contains(entry.getKey())) kept.put(entry.getKey(), entry.getValue());
			else dropped.add(entry.getKey());
		}
		return kept;
	}

	/**
	 * The ids of the mods whose {@code @Mod} constructor ran, in construction order: what {@link #settleNeo} keeps.
	 *
	 * <p>Every built mod is a NeoForge one (the construction loop builds nothing else), so every built id counts. An
	 * empty answer here withdraws every NeoForge mod from {@code ModList}, silently, which is why it is a helper the
	 * test can reach and not an inline loop.
	 */
	static Set<String> constructedIds(List<ConstructedMod> built) {
		Set<String> ids = new LinkedHashSet<>();
		for (ConstructedMod mod : built) ids.add(mod.modId());
		return ids;
	}

	static final String NEO_TWIN_SWITCH = "forbric.neoTwinCtorFailure";

	/**
	 * The per-class half of what {@link #settleNeo} settles from: a class that does not run on this side, or a
	 * NeoForge class whose constructor threw, recorded under its id with the class that threw.
	 *
	 * <p>Pulled out of the construction loop so the wiring into settleNeo is tested, not only settleNeo: dropping
	 * either branch in the loop brought back RollingGate's masking while every settleNeo test stayed green.
	 *
	 * <p>What the constructor threw goes with it, as evidence for the constructor finding the withdrawal leads to
	 * ({@link CompatibilityFindings#attachEvidence}): the row's reason names only the class, and the exception is what
	 * tells a mod that is broken from a kernel object that is not the native type the mod casts it to
	 * ({@link KernelTypeMismatch}) — the load report's advice depends on which.
	 */
	static void recordNeoOutcome(ModAnnotationScanner.ModClassInfo info, boolean runsHere, Throwable failure,
			Set<String> otherSide, Map<String, List<String>> failedNeo) {
		if (!runsHere) {
			otherSide.add(safeId(info));
			return;
		}
		if (failure != null) {
			failedNeo.computeIfAbsent(safeId(info), id -> new ArrayList<>()).add(info.className);
			CompatibilityFindings.attachEvidence(safeId(info), CONSTRUCTOR_FINDING, KernelTypeMismatch.evidence(failure));
		}
	}

	/** The id of the finding a withdrawn mod's constructor failure becomes ({@code CompatibilityFindings}). */
	static final String CONSTRUCTOR_FINDING = "initialization:constructor";

	/**
	 * The FAILED reason for a withdrawn NeoForge mod, naming the {@code @Mod} classes that threw when known. It starts
	 * with the plain reason, which is what {@code CompatibilityFindings} keys the constructor finding on.
	 */
	static String constructorThrew(List<String> classes) {
		return classes == null || classes.isEmpty() ? "its @Mod constructor threw"
				: "its @Mod constructor threw (" + String.join(", ", classes) + ")";
	}

	/**
	 * What the NeoForge side keeps after construction: {@code kept} is every id whose container stays in
	 * {@code ModList}, {@code degraded} the kept ids that also lost a constructor.
	 */
	record NeoSettlement(Set<String> kept, Set<String> degraded) {
	}

	/**
	 * Settles each NeoForge mod id from what happened to ALL of its {@code @Mod} classes, not to any one of them.
	 *
	 * <p>A mod may ship several {@code @Mod} classes under one id, and the common shape is a common class plus a
	 * {@code dist = CLIENT} one. This used to count an id as settled the moment ANY of its classes was other-side,
	 * and then compared the count with the number of published containers. RollingGate is exactly that shape:
	 * its common {@code RollingGate} threw, its client-only {@code RollingGateClient} put {@code rolling_gate} in
	 * the other-side set, the counts matched, and nothing was withdrawn or reported — the Mods screen and the
	 * compatibility report said OK while every rule it registers was missing, and {@code server_plus_plus}, which
	 * requires it, was told its dependency was live. notenoughcrashes has the same pair of classes.
	 *
	 * <ul>
	 *   <li>something of the id ran here: kept — and if something else of it threw, DEGRADED rather than
	 *       withdrawn, because one id is ONE container and ONE mod bus, so withdrawing would also cut the
	 *       listeners of the class that did construct (RollingGate on a client, where both classes run);</li>
	 *   <li>nothing ran here and nothing threw: every class is other-side, and the mod keeps its container as a
	 *       mod that is installed but does not run on this side — Sodium's CLIENT-only class on a server;</li>
	 *   <li>nothing ran here and something threw: withdrawn, whatever else it has on the other side (RollingGate
	 *       on a dedicated server).</li>
	 * </ul>
	 *
	 * <p>{@code -Dforbric.neoTwinCtorFailure=off} goes back to letting any other-side class stand for the id.
	 */
	static NeoSettlement settleNeo(Set<String> otherSide, Set<String> constructed, Set<String> failed) {
		Set<String> kept = new LinkedHashSet<>(constructed);
		Set<String> degraded = new LinkedHashSet<>();
		if ("off".equalsIgnoreCase(System.getProperty(NEO_TWIN_SWITCH, "on"))) {
			kept.addAll(otherSide);
			return new NeoSettlement(kept, degraded);
		}
		for (String id : otherSide) {
			if (!failed.contains(id)) kept.add(id);
		}
		for (String id : failed) {
			if (constructed.contains(id)) degraded.add(id);
		}
		return new NeoSettlement(kept, degraded);
	}

	/**
	 * Whether any published NeoForge container has to come out.
	 *
	 * <p>By membership, not by count. The count compared the kept set's SIZE with the published map's, and the
	 * kept set can hold an id the map never published — an other-side {@code @Mod} whose container could not be
	 * built at all — so each such id cancelled out one NeoForge mod whose constructor threw, and that dead
	 * container stayed. {@code -Dforbric.neoTwinCtorFailure=off} restores the count.
	 */
	static boolean neoNeedsWithdrawal(Set<String> published, Set<String> kept) {
		if ("off".equalsIgnoreCase(System.getProperty(NEO_TWIN_SWITCH, "on"))) return kept.size() != published.size();
		return !kept.containsAll(published);
	}

	/** One Forge-family {@code [[mods]]} entry and the jar whose manifest declares it. */
	record Declared(DiscoveredMod mod, Path jar) {
	}

	/**
	 * Every Forge-family mod the jars' own manifests declare, by id, first declaration winning.
	 *
	 * <p>Only the family that OWNS each jar counts: {@link MultiLoaderArbiter} has already given a universal jar to
	 * one family, and its other manifest describes a mod that is not being loaded as that family here.
	 *
	 * <p>This is the only description the kernel has of a mod nested inside another mod's jar. Discovery's
	 * {@code ModPresence} list is built from the jars in {@code mods/}, so the containers built for LibJF's twelve
	 * modules — every one of them a jar-in-jar — described themselves at version "0.0" with an empty
	 * {@code [modproperties]} table, and LibJF, which finds every one of its entry points in that table, found none
	 * of theirs.
	 */
	static Map<String, Declared> declaredMods(List<Path> modJars) {
		Map<String, Declared> out = new LinkedHashMap<>();
		// The seeder's discoverer: it has already parsed these jars, so they are not parsed (or logged) again here.
		ForbricModDiscoverer discoverer = PassiveSeeder.MANIFESTS;
		for (Path jar : modJars) {
			List<DiscoveredMod> mods;
			try {
				mods = discoverer.discoverJar(jar);
			} catch (Throwable t) {
				Caught.warn(t, "[Forbric/ModLoader] could not read the manifest of %s; it describes no mod",
						jar.getFileName());
				continue;
			}
			for (DiscoveredMod mod : mods) {
				if (!mod.getEcosystem().isForgeFamily()) continue;
				if (mod.getId() == null || mod.getId().isBlank()) continue;
				if (MultiLoaderArbiter.suppressedFor(jar, mod.getEcosystem())) continue;
				out.putIfAbsent(mod.getId(), new Declared(mod, jar));
			}
		}
		return out;
	}

	/** {@code -Dforbric.classlessModContainers=off} gives a mod with no {@code @Mod} class no container, as before. */
	static final String CLASSLESS_SWITCH = "forbric.classlessModContainers";

	/**
	 * The declared mods of {@code family} that no {@code @Mod} class claims and that the family's own loader
	 * would still give a container, in dependency order among themselves.
	 *
	 * <p>Which ones get a container is the loader's rule, not the kernel's. NeoForge's FancyModLoader gives one to
	 * every mod of a {@code javafml} file whether or not a class carries its id, and maps the deprecated
	 * {@code lowcodefml} onto the same provider (the native log says so for LibJF's own jar). Any other language
	 * belongs to a provider the kernel does not have, and inventing a container for it would claim a mod is
	 * loaded that the real loader might have refused.
	 *
	 * @param taken ids something else already answers for — an {@code @Mod} class of any family, or a presence
	 *              alias — which must not get a second container
	 */
	static List<Declared> declaredWithoutClass(Map<String, Declared> declared, Set<String> taken, Ecosystem family) {
		return declaredWithoutClass(declared, taken, family, entry -> languageOf(entry.jar(), family));
	}

	/** As above, with the language lookup handed in so a test can say what each jar declares. */
	static List<Declared> declaredWithoutClass(Map<String, Declared> declared, Set<String> taken, Ecosystem family,
			java.util.function.Function<Declared, String> languageOf) {
		if ("off".equalsIgnoreCase(System.getProperty(CLASSLESS_SWITCH, "on"))) return List.of();

		List<Declared> out = new ArrayList<>();
		Map<Path, String> languages = new java.util.HashMap<>();
		for (Declared entry : declared.values()) {
			if (entry.mod().getEcosystem() != family || taken.contains(entry.mod().getId())) continue;
			String language = languages.containsKey(entry.jar()) ? languages.get(entry.jar()) : languageOf.apply(entry);
			languages.put(entry.jar(), language);
			if (!getsAContainer(family, language)) {
				ForbricLog.debug("[Forbric/ModLoader] %s declares mod %s with no @Mod class under modLoader=%s, which "
						+ "%s gives no container of its own", entry.jar().getFileName(), entry.mod().getId(), language,
						family);
				continue;
			}
			out.add(entry);
		}
		if (out.size() < 2) return out;
		try {
			List<DiscoveredMod> mods = new ArrayList<>();
			for (Declared entry : out) mods.add(entry.mod());
			return ModConstructionOrder.sort(out, entry -> entry.mod().getId(), ModConstructionOrder.of(mods));
		} catch (Throwable t) {
			// An order is an improvement, never a precondition — the same rule orderByDependency keeps.
			Caught.warn(t, "[Forbric/Order] could not order the %s mods without an @Mod class by dependency; using "
					+ "the order they were found in", family);
			return out;
		}
	}

	/**
	 * Whether {@code family}'s own loader builds a container for a class-less mod written in {@code language}.
	 *
	 * <p>NeoForge's FancyModLoader builds an {@code FMLModContainer} for every mod of a {@code javafml} file and routes
	 * {@code lowcodefml} to the same provider; a non-platform NeoForge language (e.g. a Kotlin language provider) also
	 * builds a container when a jar declaring that {@code IModLanguageLoader} service is present in this boot.
	 */
	static boolean getsAContainer(Ecosystem family, String language) {
		if (language == null) return false;
		if (family == Ecosystem.NEOFORGE) {
			return LanguageProviders.isPlatforms(language) || ModLanguageServices.hasProvider(language);
		}
		return false;
	}

	/**
	 * The {@code modLoader} {@code jar}'s NeoForge manifest declares, normalised; null when there is no such manifest
	 * or it cannot be read. A manifest that names none is a Java one. {@code family} is the mod's (NeoForge's).
	 */
	static String languageOf(Path jar, Ecosystem family) {
		return ModLanguageServices.languageOf(jar);
	}

	/** {@code constructed} followed by {@code classless}, which never share an id. */
	static <T> Map<String, T> withClassless(Map<String, T> constructed, Map<String, T> classless) {
		Map<String, T> out = new LinkedHashMap<>(constructed);
		out.putAll(classless);
		return out;
	}

	/** {@link #published(Map, Map, List)} with no dependency order to apply: {@link #withClassless}, read-only. */
	static <T> Map<String, T> published(Map<String, T> constructed, Map<String, T> classless) {
		return published(constructed, classless, List.of());
	}

	/**
	 * {@link #publishedNeoMods()}: the constructed mods and the mods with no {@code @Mod} class together, in
	 * {@code order} (the kernel's dependency order, {@link #dependencyOrder}), read-only. The same containers go into
	 * {@code ModList} in this order ({@code publishNeoModList} is handed them in it), so walking this map is walking
	 * {@code ModList.getSortedMods()} without the presence aliases. An id {@code order} does not name keeps its place
	 * after the ordered ones ({@link ModConstructionOrder#sort}). With no metadata published (an empty {@code order})
	 * or under {@code -Dforbric.modOrder=name} the map is {@link #withClassless} as it is.
	 *
	 * <p>It was a {@code Map.copyOf}, whose iteration order is a hash order salted per JVM. Every NeoForge setup phase
	 * ({@code FMLConstructModEvent} to {@code FMLLoadCompleteEvent}, {@code KernelNeoSetup.firePhase}) walks this map,
	 * and so do {@code DataPackRegistryEvent.NewRegistry} and {@code deliverModBusEvent}, so a mod could take its
	 * common setup before a library it depends on, in an order that changed from one launch to the next. Native
	 * NeoForge dispatches those phases over {@code ModList.getSortedMods()} with each container waiting for its
	 * dependencies' ({@code ModLoader.dispatchParallelTask}), so a dependency finishes first; walking ModList's
	 * dependency-sorted order one container at a time is an order native NeoForge can produce, and the only one that
	 * keeps that guarantee without its thread pool. Stage 4 C5 lane K3b.
	 *
	 * <p>The mods with no {@code @Mod} class used to follow every constructed mod, whatever their dependencies said, so
	 * a mod requiring a declared-only library took its setup phases before that library's
	 * {@code @EventBusSubscriber} classes did. Native NeoForge sorts them with every other mod (K3b review A-1).
	 */
	static <T> Map<String, T> published(Map<String, T> constructed, Map<String, T> classless, List<String> order) {
		Map<String, T> all = withClassless(constructed, classless);
		if (order.isEmpty()) return java.util.Collections.unmodifiableMap(all);
		Map<String, T> sorted = new LinkedHashMap<>();
		for (Map.Entry<String, T> entry : ModConstructionOrder.sort(new ArrayList<>(all.entrySet()), Map.Entry::getKey,
				order)) {
			sorted.put(entry.getKey(), entry.getValue());
		}
		return java.util.Collections.unmodifiableMap(sorted);
	}

	/**
	 * The entry {@code jar} itself declares for {@code modId}, or null. Only the same jar's entry answers: a
	 * container is built from the jar its {@code @Mod} class came from, and it must not be described with another
	 * jar's claim to the same id.
	 */
	static DiscoveredMod declaredIn(Map<String, Declared> declared, String modId, Path jar) {
		Declared entry = modId == null ? null : declared.get(modId);
		return entry != null && entry.jar().equals(jar) ? entry.mod() : null;
	}

	/** {@code -Dforbric.modClassOrder=off}: one mod's {@code @Mod} classes in class-name order again. */
	static final String CLASS_ORDER_SWITCH = "forbric.modClassOrder";

	/**
	 * Within each mod id, its {@code @Mod} classes in the order NeoForge constructs them; every class keeps the slot of
	 * the list it had, so the order between mods is untouched.
	 *
	 * <p><b>What native NeoForge does</b> (FML 11.0.16, {@code FMLJavaModLanguageProvider.loadMod}, from its bytecode):
	 * it takes the mod file's {@code @Mod} classes naming this mod id, keeps those whose {@code dist} includes this side,
	 * and sorts them with {@code Comparator.comparingInt(depends.size()).thenComparingInt(-getSides(dist).size())},
	 * a stable sort over the order the scan found them in. {@code FMLModContainer} loads them into its
	 * {@code modClasses} list in that order and {@code constructMod} constructs them one after another, in that order, in
	 * the one task the container has. So a class that depends on fewer mods comes first, and of two that depend on as
	 * many, the one that belongs to more sides: a mod's common class ({@code dist} not declared, so both sides) is
	 * constructed before its {@code dist = CLIENT} class, whatever their names.
	 *
	 * <p>The kernel took them in the scanner's class-name order. A mod whose client class sorts first by name and asks
	 * for the instance its common class's constructor publishes (Paraglider: {@code ParagliderClientMod} calls
	 * {@code ParagliderMod.instance()}, which throws "Mod instance not ready yet") had its client class constructed
	 * before the common one, on every client, and the boot stopped on it.
	 *
	 * <p>Ties keep the order they came in, as natively; there the scan order breaks them, here the class name does.
	 */
	static List<ModAnnotationScanner.ModClassInfo> nativeClassOrder(List<ModAnnotationScanner.ModClassInfo> claimed) {
		if ("off".equalsIgnoreCase(System.getProperty(CLASS_ORDER_SWITCH, "on"))) return claimed;

		Map<String, List<Integer>> slots = new LinkedHashMap<>();
		for (int i = 0; i < claimed.size(); i++) {
			ModAnnotationScanner.ModClassInfo info = claimed.get(i);
			if (info == null || info.modId == null) continue;
			slots.computeIfAbsent(info.modId, k -> new ArrayList<>()).add(i);
		}
		List<ModAnnotationScanner.ModClassInfo> ordered = new ArrayList<>(claimed);
		List<String> moved = new ArrayList<>();
		for (Map.Entry<String, List<Integer>> mod : slots.entrySet()) {
			List<Integer> at = mod.getValue();
			if (at.size() < 2) continue;
			List<ModAnnotationScanner.ModClassInfo> classes = new ArrayList<>(at.size());
			for (int i : at) classes.add(claimed.get(i));
			List<ModAnnotationScanner.ModClassInfo> sorted = new ArrayList<>(classes);
			// List.sort is stable, as Stream.sorted on NeoForge's ordered stream is.
			sorted.sort(java.util.Comparator.<ModAnnotationScanner.ModClassInfo>comparingInt(info -> info.depends.size())
					.thenComparingInt(info -> -info.sideCount()));
			if (sorted.equals(classes)) continue;
			for (int k = 0; k < at.size(); k++) ordered.set(at.get(k), sorted.get(k));
			moved.add(mod.getKey() + " " + sorted.stream().map(info -> info.className).toList());
		}
		if (!moved.isEmpty()) {
			ForbricLog.info("[Forbric/ModLoader] %d mod(s) have several @Mod classes, constructed in the order NeoForge "
					+ "constructs them — fewest depends first, then the class that belongs to more sides — not in "
					+ "class-name order (-D%s=off to go back): %s", moved.size(), CLASS_ORDER_SWITCH, moved);
		}
		return ordered;
	}

	/**
	 * The claimed {@code @Mod} classes in dependency order.
	 *
	 * <p>The order comes from what discovery already parsed out of every mod's own metadata — its requirements
	 * and its explicit load-order declarations — through {@link ModConstructionOrder}. Mods the registry has not
	 * heard of keep their place rather than being moved to either end.
	 *
	 * <p><b>The log states the verdict every time</b>, not only when something moved. It used to speak only when the
	 * sorted list differed from the found one, so a pack whose jars already came in dependency order logged nothing —
	 * the same silence as ordering that never ran, or was switched off, or failed. A reader, and every check that
	 * reads the log, could not tell a healthy run from a broken one (a two-mod pack failed a compatibility run on it).
	 * So:
	 * <ul>
	 * <li>ordering applied, classes moved or not: a line that begins {@value #ORDER_APPLIED} — the one sentence the
	 *     gates look for, true in both cases. It is true of the classes the order names, so the line counts them: when
	 *     the order names every class it says so of all of them, and when it names only some it says "the K the order
	 *     names, of N" and lists the mods it does not name, which are constructed after the ordered ones in the order they were found
	 *     (a class whose annotation names no mod of any jar's manifest: nothing is known of what it needs);</li>
	 * <li>the order names none of the classes: a warning that says so and does not begin that way. Nothing moves then,
	 *     exactly as when the classes were found in dependency order already, and for the opposite reason: no
	 *     dependency of these classes was consulted. Comparing the sorted list with the found one cannot tell the two
	 *     apart, so the named classes are counted;</li>
	 * <li>ordering switched off ({@code -Dforbric.modOrder=name}): a line that says so and does not begin that way;</li>
	 * <li>ordering failed: the warning below, and no verdict;</li>
	 * <li>nothing to construct: no line, as nothing was ordered;</li>
	 * <li>no order to apply because discovery published nothing: a warning in the same format as {@code named == 0},
	 *     never starting with {@link #ORDER_APPLIED}.</li>
	 * </ul>
	 */
	static List<ModAnnotationScanner.ModClassInfo> orderByDependency(
			List<ModAnnotationScanner.ModClassInfo> claimed, List<String> order) {
		try {
			// No @Mod class is constructed here, so there is no construction order to give a verdict on.
			if (claimed.isEmpty()) return claimed;
			// Before the sort, and not by comparing its result: with ordering off the sort returns the list as it came,
			// which would read as "already in dependency order" — the opposite of the truth.
			if (!ModConstructionOrder.enabled()) {
				ForbricLog.info("[Forbric/Order] construction order is the order the mods were found in: dependency "
						+ "ordering is off (-D%s=name), so a mod may be constructed before one it needs",
						ModConstructionOrder.SWITCH);
				return claimed;
			}
			if (order.isEmpty()) {
				ForbricLog.warn("[Forbric/Order] construction order is the order the mods were found in: no dependency "
						+ "order was published for the %d @Mod class(es) being constructed, so no dependency of theirs "
						+ "was consulted and a mod may be constructed before one it needs: %s",
						claimed.size(), claimed.stream().map(KernelModLoader::safeId).distinct().toList());
				return claimed;
			}

			// What the order can speak of. A class it does not name has no place in it: the sort leaves such classes
			// after the named ones, as found, and that is no statement about what they need.
			Set<String> known = new java.util.HashSet<>(order);
			List<ModAnnotationScanner.ModClassInfo> unnamed = claimed.stream()
					.filter(info -> info == null || info.modId == null || !known.contains(info.modId)).toList();
			int named = claimed.size() - unnamed.size();
			if (named == 0) {
				ForbricLog.warn("[Forbric/Order] construction order is the order the mods were found in: the dependency "
						+ "order (%d mod(s)) names none of the %d @Mod class(es) being constructed, so no dependency of "
						+ "theirs was consulted and a mod may be constructed before one it needs: %s", order.size(),
						claimed.size(), unnamed.stream().map(KernelModLoader::safeId).distinct().toList());
				return claimed;
			}

			List<ModAnnotationScanner.ModClassInfo> sorted =
					ModConstructionOrder.sort(claimed, info -> info.modId, order);

			// Every class, or "the K the order names, of N" with the rest listed: the sentence is true of those only.
			String which = unnamed.isEmpty() ? "the " + claimed.size() + " @Mod class(es)"
					: "the " + named + " @Mod class(es) the order names, of " + claimed.size();
			String rest = unnamed.isEmpty() ? "" : "; the other " + unnamed.size() + " belong to no mod the order names "
					+ "and are constructed after them, in the order found: "
					+ unnamed.stream().map(KernelModLoader::safeId).distinct().toList();
			if (!sorted.equals(claimed)) {
				ForbricLog.info(ORDER_APPLIED + ", not jar-file order — a mod "
						+ "that needs another to have run now does (-Dforbric.modOrder=name to go back), for %s: %s%s",
						which, sorted.stream().filter(info -> !unnamed.contains(info)).map(KernelModLoader::safeId)
								.distinct().toList(), rest);
			} else {
				ForbricLog.info(ORDER_APPLIED + ": %s%s were found in it already, so "
						+ "none moved (-Dforbric.modOrder=name to switch ordering off)%s", which, unnamed.isEmpty() ? "" : ",",
						rest);
			}
			return sorted;
		} catch (Throwable t) {
			// An order is an improvement, never a precondition. Losing it must not cost the pack its mods.
			Caught.warn(t, "[Forbric/Order] could not order mods by dependency; using the order they were found in");
			return claimed;
		}
	}

	/**
	 * How the construction-order line begins whenever the dependency order was applied. gate-m9 and
	 * {@code run/compat/assert.sh} grep for exactly this, so it is written only where it is true
	 * ({@code ConstructionOrderVerdictTest} runs their patterns over each case).
	 */
	static final String ORDER_APPLIED = "[Forbric/Order] construction order is dependency order";

	/**
	 * Every mod discovery published, in dependency order ({@link ModConstructionOrder#of}); empty when nothing was
	 * published or the order could not be built. One order for the {@code @Mod} classes' construction and for where
	 * every NeoForge container, a declared-only one included, stands in {@code ModList}.
	 */
	private static List<String> dependencyOrder() {
		try {
			List<net.forbric.api.DiscoveredMod> known = new ArrayList<>(ModPresence.forgeFamilyMods());
			known.addAll(ModPresence.fabricMods());
			if (known.isEmpty()) {
				dependencyAfter = null;
				return List.of();
			}
			dependencyAfter = ModConstructionOrder.enabled() ? Map.copyOf(ModConstructionOrder.edges(known)) : null;
			return ModConstructionOrder.of(known);
		} catch (Throwable t) {
			// An order is an improvement, never a precondition — the same rule orderByDependency keeps.
			Caught.warn(t, "[Forbric/Order] could not order mods by dependency; using the order they were found in");
			dependencyAfter = null;
			return List.of();
		}
	}

	/**
	 * The edges of the dependency order ({@link ModConstructionOrder#edges}) the NeoForge phases wait by: a mod starts
	 * once every mod before it here has finished ({@link NeoParallelDispatch}). {@code null} when there is no order
	 * ({@code -Dforbric.modOrder=name}, or it could not be built): the mods then run one after another, in the order
	 * they are walked.
	 */
	public static Map<String, Set<String>> dependencyAfter() {
		return dependencyAfter;
	}

	private static volatile Map<String, Set<String>> dependencyAfter = null;

	/**
	 * Installs the kernel's NeoForge {@code ModContainer}s into the live {@code ModList}, so {@code isLoaded(id)} and
	 * {@code getModContainerById(id)} answer for mods the kernel loaded.
	 *
	 * <p>{@link PassiveSeeder#seedNeoForgeModList} seeds an EMPTY list purely so early base reads do not NPE;
	 * nothing ever put the constructed mods in it. That is invisible to a mod whose entrypoint only registers
	 * listeners — which is why the universal jars (FallingTree, collective) never showed it — but a library mod
	 * typically resolves its OWN container to get its event bus, and got an exception instead.
	 *
	 * <p>The guests are handed to the layout ({@link #layOutModList}), which writes them after the carrier's own containers.
	 * Only {@code mods}/{@code sortedContainers}/{@code indexedMods} (via {@code setLoadedMods}), {@code sortedList} (via
	 * {@link #fillModInfos}) and {@code fileById} are written. {@code modFiles} stays empty, so the resource-pack path
	 * ({@code ResourcePackLoader.findResourcePacks} → {@code getModFiles}) is unchanged.
	 */
	private static void publishNeoModList(ClassLoader cl, Map<String, NeoIdentity> neo, boolean allowEmpty) {
		if ("off".equalsIgnoreCase(System.getProperty("forbric.publishModList", "on"))) {
			ForbricLog.warn("[Forbric/ModLoader] ModList publishing DISABLED — mods that resolve their own "
					+ "container will fail (-Dforbric.publishModList=off)");
			return;
		}

		try {
			List<Object> containers = new ArrayList<>();
			for (NeoIdentity identity : neo.values()) {
				if (identity.container() != null) containers.add(identity.container());
			}
			if (!holdGuests(cl, containers)) return;
			layOutModList(cl);
			// The line gate-m7-neo reads. Not for an empty first publish, which changes nothing: the carrier's own
			// containers are already there (publishCarriers), and the empty list of mods is what the layout started with.
			if (!neo.isEmpty() || allowEmpty) {
				ForbricLog.info("[Forbric/ModLoader] published %d NeoForge mod(s) into ModList %s — mods that resolve "
						+ "their own container (event bus, config) now find themselves", containers.size(), neo.keySet());
			}
		} catch (ClassNotFoundException absent) {
			// NeoForge ModList not present — nothing to publish
			Caught.expected(absent);
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/ModLoader] could not publish NeoForge ModList "
					+ "(mods that look themselves up will fail)");
		}
	}

	// --- the ModList layout ---------------------------------------------------------------------------------------

	/**
	 * What the kernel has put in NeoForge's {@code ModList}: the carrier's own containers and the guests, for one
	 * {@code ModList} instance.
	 *
	 * <p>Native NeoForge builds a container for every mod file {@code LoadingModList} holds, the game's own
	 * ({@code minecraft}, a {@code MinecraftModContainer}) and NeoForge's ({@code neoforge}) among them, and hands them all to
	 * {@code ModList.setLoadedMods} BEFORE {@code constructMods} runs the first constructor (javap of FML 11.0.16's
	 * {@code ModLoader.gatherAndInitializeMods}: {@code setLoadedMods} at bci 271, {@code constructMods} at 282). The kernel
	 * had two writers that disagreed: the publish before construction put in the guests alone, and the lifecycle added
	 * NeoForge's container, and {@code "minecraft"} to the index, only after every constructor had run. So a constructor
	 * asking {@code ModList} for either carrier mod by id got an empty {@code Optional}: REI reads the game version as
	 * {@code getModContainerById("minecraft").get().getModInfo().getVersion()} from its {@code @Mod} constructor, threw
	 * {@code NoSuchElementException}, was withdrawn, and stopped the boot. Every write now goes through
	 * {@link #layOutModList}, so every write lays out the same list.
	 *
	 * <p>Keyed by the {@code ModList} instance so a list seeded afresh (a test's own game loader) starts empty rather than
	 * with another list's containers.
	 */
	private record Layout(Object modList, Object neoForge, Object minecraft, List<Object> guests) {
		static Layout empty(Object modList) {
			return new Layout(modList, null, null, List.of());
		}
	}

	private static final Object LAYOUT_LOCK = new Object();
	private static Layout layout;

	/** The layout of {@code modList}, empty when the one held is another list's. Under {@link #LAYOUT_LOCK}. */
	private static Layout layoutOf(Object modList) {
		return layout != null && layout.modList() == modList ? layout : Layout.empty(modList);
	}

	/**
	 * Hands the layout the carrier's own containers and writes {@code ModList} with them at once: before {@code NeoForgeMod}
	 * and before any mod is constructed, where native NeoForge has them. Called by the lifecycle as soon as NeoForge's
	 * container is built.
	 *
	 * @param neoForge  NeoForge's own container, the one {@code NeoForgeMod} is constructed with
	 * @param minecraft the game's container, or null for the layout to build one that knows nothing of the game's manifest
	 */
	static void publishCarriers(ClassLoader cl, Object neoForge, Object minecraft) {
		try {
			Object modList = neoModList(cl);
			if (modList == null) return;
			synchronized (LAYOUT_LOCK) {
				Layout now = layoutOf(modList);
				layout = new Layout(modList, neoForge, minecraft != null ? minecraft : now.minecraft(), now.guests());
			}
			int containers = layOutModList(cl);
			ForbricLog.info("[Forbric/ModLoader] ModList holds NeoForge's own container (%d container(s)) and \"minecraft\" "
					+ "in its index before any mod is constructed — a constructor asking ModList for either finds it, as on "
					+ "NeoForge", containers);
		} catch (ClassNotFoundException absent) {
			// No NeoForge ModList on this carrier: nothing to lay out.
			Caught.expected(absent);
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/ModLoader] could not put the carrier's own containers into ModList — a mod constructor "
					+ "asking ModList for \"minecraft\" or \"neoforge\" finds nothing");
		}
	}

	/** Records the guest containers, in ModList order, for the live list; false when there is no list to hold them. */
	private static boolean holdGuests(ClassLoader cl, List<Object> guests) throws Exception {
		Object modList = neoModList(cl);
		if (modList == null) return false;
		synchronized (LAYOUT_LOCK) {
			Layout now = layoutOf(modList);
			layout = new Layout(modList, now.neoForge(), now.minecraft(), java.util.Collections.unmodifiableList(
					new ArrayList<>(guests)));
		}
		return true;
	}

	/** {@code ModList.get()}, or null before it is seeded; throws ClassNotFoundException on a carrier without it. */
	private static Object neoModList(ClassLoader cl) throws Exception {
		Class<?> modListCls = Class.forName(ForeignType.MOD_LIST.binary(Ecosystem.NEOFORGE), false, cl);
		return modListCls.getMethod("get").invoke(null);
	}

	/**
	 * Writes the layout into {@code ModList}, the one writer of it after seeding, and returns how many containers the mod-bus
	 * fan-out walks (0, writing nothing, before the list is seeded).
	 *
	 * <ul>
	 *   <li>{@code mods} and {@code sortedContainers}: NeoForge's own container, then the guests in the order they were handed
	 *       over (dependency order). {@code ModLoader.postEvent} fans every mod-bus event out over this list and the Mods
	 *       screen lists it.</li>
	 *   <li>{@code indexedMods}: those, and {@code "minecraft"}. Its container's {@code getEventBus()} is null by design,
	 *       which native {@code acceptEvent} skips but the kernel's own fan-out over the list does not, so it is in the index
	 *       and nowhere else; {@code getModContainerById}/{@code isLoaded} answer for it, and so does NeoForge's
	 *       {@code ModLoadingContext.getActiveContainer()} fallback, which otherwise throws "Where is minecraft???!".</li>
	 *   <li>{@code sortedList} ({@code getMods()}) and {@code fileById}: every one of them, {@code "minecraft"} included, as
	 *       native NeoForge lists every mod it loaded.</li>
	 * </ul>
	 * Then {@code ModLoader.modList} is pointed at the list ({@link #bindModLoaderModList}).
	 */
	static int layOutModList(ClassLoader cl) throws Exception {
		Class<?> modListCls = Class.forName(ForeignType.MOD_LIST.binary(Ecosystem.NEOFORGE), false, cl);
		Object modList = modListCls.getMethod("get").invoke(null);
		if (modList == null) return 0;
		Layout now;
		synchronized (LAYOUT_LOCK) {
			now = layoutOf(modList);
			if (now.minecraft() == null) {
				now = new Layout(modList, now.neoForge(), minecraftContainerOrNull(cl), now.guests());
			}
			layout = now;
		}

		Class<?> containerCls = Class.forName(ForeignType.MOD_CONTAINER.binary(Ecosystem.NEOFORGE), false, cl);
		Method getModId = containerCls.getMethod("getModId");
		// One container per id, the carrier's own first: setLoadedMods indexes by id and throws on a second.
		List<Object> containers = new ArrayList<>();
		Set<String> ids = new LinkedHashSet<>();
		if (now.neoForge() != null && ids.add((String) getModId.invoke(now.neoForge()))) containers.add(now.neoForge());
		for (Object guest : now.guests()) {
			if (ids.add((String) getModId.invoke(guest))) containers.add(guest);
		}
		Object minecraft = now.minecraft() != null && !ids.contains(MINECRAFT_ID) ? now.minecraft() : null;

		Method setLoadedMods = modListCls.getDeclaredMethod("setLoadedMods", List.class);
		setLoadedMods.setAccessible(true);
		setLoadedMods.invoke(modList, List.copyOf(containers));
		// setLoadedMods orders its fan-out list by each container's place in getMods(), which still holds the previous
		// layout's mods here; the order is this layout's.
		Field sorted = modListCls.getDeclaredField("sortedContainers");
		sorted.setAccessible(true);
		sorted.set(modList, List.copyOf(containers));
		if (minecraft != null) {
			Field indexedField = modListCls.getDeclaredField("indexedMods");
			indexedField.setAccessible(true);
			Map<Object, Object> indexed = new java.util.HashMap<>((Map<?, ?>) indexedField.get(modList));
			indexed.put(MINECRAFT_ID, minecraft);
			indexedField.set(modList, indexed);
		}

		List<Object> described = new ArrayList<>();
		if (minecraft != null) described.add(minecraft);
		described.addAll(containers);
		publishModInfos(cl, modListCls, modList, described);
		// Expose Fabric-owned jars lazily through ModList.getAllScanData() (FML lifecycle annotations stripped,
		// Layer 2 entrypoint annotations synthesized) without putting Fabric containers into sortedList/mods.
		ForeignScanData.install(cl, modListCls, modList);
		// Natively gatherAndInitializeMods fills the list and THEN hands it to ModLoader, before constructMods.
		bindModLoaderModList(cl);
		return containers.size();
	}

	private static final String MINECRAFT_ID = "minecraft";

	/**
	 * A plain {@code "minecraft"} container for a layout the lifecycle gave none (a boot never does: it hands one over with
	 * NeoForge's), or null if it cannot be built. Null rather than a throw: failing to index it costs one fallback lookup,
	 * while aborting the layout would cost every mod its container.
	 */
	private static Object minecraftContainerOrNull(ClassLoader cl) {
		try {
			return KernelModContainerFactory.minecraftContainer(cl, null);
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/ModLoader] could not build the 'minecraft' container — ModList does not answer for it, "
					+ "and a mod outside a kernel window asking for the active container gets NeoForge's \"Where is "
					+ "minecraft???!\"");
			return null;
		}
	}

	/**
	 * Hands NeoForge's {@code ModLoader} the live {@code ModList}, the one piece of static state it keeps that the
	 * kernel's lifecycle replaces.
	 *
	 * <p>{@code javap} on FML 11.0.16's {@code ModLoader}: its statics are {@code LOGGER}, {@code loadingIssues} (final,
	 * built in {@code <clinit>}) and {@code modList}, which only {@code gatherAndInitializeMods} writes — to the
	 * {@code ModList} it just filled, right before {@code constructMods} — and only {@code clear()} resets. The kernel
	 * never runs {@code gatherAndInitializeMods}, so the field stayed null for the whole game. Every
	 * {@code ModLoader} entry point that reads {@code ModList.get()} ({@code postEvent}, {@code runEventGenerator},
	 * {@code postEventWrapContainerInModOrder}) worked; the two that read the FIELD did not:
	 * {@code dispatchParallelTask} ({@code modList.size()} on its first instruction) and so
	 * {@code dispatchParallelEvent}, and {@code waitForFuture}'s {@code cancelLoading(modList)}. Natively a mod may
	 * call {@code dispatchParallelEvent} at any time after loading — AE2 posts its own parallel event from a client
	 * reload listener — and on Forbric that NPE'd inside the first resource reload, Minecraft dropped every pack and
	 * the client never left the loading overlay.
	 *
	 * <p>{@code ModList.get()} is the one instance the kernel seeds and then fills in place, so binding it here keeps
	 * the field and {@code ModList.get()} the same object, as natively. Idempotent; a carrier without NeoForge's
	 * {@code ModLoader} is left alone.
	 */
	public static void bindModLoaderModList(ClassLoader cl) {
		try {
			Class<?> modListCls = Class.forName(ForeignType.MOD_LIST.binary(Ecosystem.NEOFORGE), false, cl);
			Object modList = modListCls.getMethod("get").invoke(null);
			if (modList == null) return;
			if (bindModList(Class.forName(MOD_LOADER, false, cl), modList)) {
				// The wording avoids ModLoader's dispatch method names: gate-m1 asserts they never appear in a log, as the
				// trace of a genuine FancyModLoader lifecycle running.
				ForbricLog.debug("[Forbric/ModLoader] ModLoader.modList now names the published ModList — "
						+ "NeoForge's parallel event and task dispatch walk it as natively");
			}
		} catch (ClassNotFoundException absent) {
			// No NeoForge ModList/ModLoader on this carrier — nothing holds the field.
			Caught.expected(absent);
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/ModLoader] could not hand NeoForge's ModLoader the published ModList — a mod "
					+ "calling ModLoader.dispatchParallelEvent will NPE on ModLoader.modList");
		}
	}

	private static final String MOD_LOADER = "net.neoforged.fml.ModLoader";

	/**
	 * The reflective half of {@link #bindModLoaderModList}: points {@code loader}'s static {@code modList} at
	 * {@code modList}. Returns whether it changed.
	 */
	static boolean bindModList(Class<?> loader, Object modList) throws ReflectiveOperationException {
		java.lang.reflect.Field field = loader.getDeclaredField("modList");
		field.setAccessible(true);
		if (field.get(null) == modList) return false;
		field.set(null, modList);
		return true;
	}

	/**
	 * Fills {@code ModList.sortedList} — the field {@code getMods()} returns — with the published containers' own
	 * {@code IModInfo}s.
	 *
	 * <p>{@code setLoadedMods} writes only {@code mods}/{@code sortedContainers}/{@code indexedMods}.
	 * {@code sortedList} is a separate FINAL field written once in {@code ModList}'s private constructor, and
	 * {@link PassiveSeeder#seedNeoForgeModList} necessarily constructs the singleton as
	 * {@code ModList.of(List.of(), List.of())} — long before any mod is known. So {@code getModContainerById(id)}
	 * answered correctly for every kernel-loaded mod while {@code getMods()} answered EMPTY. That split is invisible
	 * until a mod ENUMERATES the list instead of asking for itself by id.
	 *
	 * <p>Sodium is where it turned fatal. Its {@code Minecraft.<init>} mixin calls
	 * {@code ConfigLoaderForge.collectConfigEntryPoints}, which walks {@code getMods()} for the entry whose
	 * {@code getModId()} is {@code "sodium"} in order to register SODIUM'S OWN config; against an empty list it
	 * registers nothing and {@code ConfigManager.registerConfigs} throws {@code "Sodium mod config not found"} before
	 * the window ever opens. The same walk is how every other mod declares a config entry point (via the
	 * {@code sodium:config_api_user} mod property), and Sodium's {@code @Mod} ctor walks it again for FlawlessFrames
	 * providers — that one silently.
	 *
	 * <p>{@code modFiles} is deliberately still NOT filled: it feeds the resource-pack path and
	 * {@code getAllScanData()}, and carries the gate-m7-neo {@code revertToVanilla} risk. This writes only what
	 * {@code getMods()} reads.
	 */
	private static void publishModInfos(ClassLoader cl, Class<?> modListCls, Object modList, List<Object> containers) {
		try {
			// The method is looked up on the abstract ModContainer, not on each container's own class: the
			// implementations are a kernel-generated subclass and a genuine FMLModContainer, and only the declaring
			// type guarantees a publicly accessible handle for both.
			Class<?> modContainerCls = Class.forName(ForeignType.MOD_CONTAINER.binary(Ecosystem.NEOFORGE), false, cl);
			fillModInfos(modListCls, modList, containers, modContainerCls.getMethod("getModInfo"));
			publishFileById(cl, modListCls, modList, containers);
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/ModLoader] could not fill ModList.getMods() — mods that ENUMERATE the mod list "
					+ "(Sodium's config entry points, FlawlessFrames) will find nothing");
		}
	}

	/**
	 * Makes {@code ModList.getModFileById(id)} answer for every loaded mod.
	 *
	 * <p>{@code javap} on NeoForge's {@code ModList}: {@code getModFileById} is {@code fileById.get(id)} followed by
	 * a checkcast to {@code IModFileInfo}, and nothing else in the kernel's routing ever wrote that map. So the
	 * method returned null for every mod the kernel loaded, and {@code ModList.get().getModFileById(MODID)
	 * .getFile()...} — a common enough line that it appears in mods' own version checks and resource lookups —
	 * NPE'd on the spot with nothing in the log.
	 *
	 * <p>Each mod's file comes from its own {@code IModInfo.getOwningFile()}, which is the same object NeoForge's
	 * own discovery would have put there.
	 */
	static void publishFileById(ClassLoader cl, Class<?> modListCls, Object modList, List<Object> containers)
			throws Exception {
		Class<?> modContainerCls = Class.forName(ForeignType.MOD_CONTAINER.binary(Ecosystem.NEOFORGE), false, cl);
		Class<?> modInfoCls = Class.forName(ForeignType.MOD_INFO_SPI.binary(Ecosystem.NEOFORGE), false, cl);
		int added = fillFileById(modListCls, modList, containers, modContainerCls.getMethod("getModInfo"),
				modInfoCls.getMethod("getModId"), modInfoCls.getMethod("getOwningFile"));
		ForbricLog.debug("[Forbric/ModLoader] ModList.getModFileById now answers for %d mod(s)", added);
	}

	/**
	 * The reflective half of {@link #publishFileById}, split out so a test can drive it with stand-in types.
	 *
	 * <p>Merges rather than replaces, because more than one pass publishes containers and the later one must not
	 * drop what the earlier one answered for. A container that cannot produce a file is skipped rather than
	 * aborting the map: one odd mod must not be what costs every other mod its {@code getModFileById}.
	 *
	 * @return how many ids the map gained
	 */
	static int fillFileById(Class<?> modListCls, Object modList, List<Object> containers, Method getModInfo,
			Method getModId, Method getOwningFile) throws Exception {
		Field field = modListCls.getDeclaredField("fileById");
		field.setAccessible(true);

		Map<String, Object> merged = new LinkedHashMap<>();
		if (field.get(modList) instanceof Map<?, ?> existing) {
			for (Map.Entry<?, ?> entry : existing.entrySet()) {
				if (entry.getKey() != null) merged.put(String.valueOf(entry.getKey()), entry.getValue());
			}
		}

		int added = 0;
		for (Object container : containers) {
			try {
				Object info = getModInfo.invoke(container);
				if (info == null) continue;
				Object file = getOwningFile.invoke(info);
				if (file == null) continue;
				Object id = getModId.invoke(info);
				if (!(id instanceof String modId) || modId.isEmpty()) continue;
				if (merged.put(modId, file) == null) added++;
			} catch (ReflectiveOperationException oneMod) {
				Caught.warn(oneMod, "[Forbric/ModLoader] container %s could not name its mod file; getModFileById "
						+ "does not answer for it", container);
			}
		}

		field.set(modList, merged);
		return added;
	}

	/** The reflective half of {@link #publishModInfos}, split out so a test can drive it with stand-in types. */
	static void fillModInfos(Class<?> modListCls, Object modList, List<Object> containers, Method getModInfo)
			throws Exception {
		List<Object> infos = new ArrayList<>(containers.size());
		for (Object container : containers) {
			Object info = getModInfo.invoke(container);
			// A container whose info is null would NPE every consumer that reads getModId() off the list.
			if (info != null) infos.add(info);
		}
		// setAccessible(true) is enough for a NON-STATIC final field — the same JLS carve-out PassiveSeeder relies on.
		Field sortedList = modListCls.getDeclaredField("sortedList");
		sortedList.setAccessible(true);
		sortedList.set(modList, infos);
		ForbricLog.debug("[Forbric/ModLoader] ModList.getMods() now answers with %d mod(s)", infos.size());
	}

	/** NeoForge: the mod's pre-published bus + ModContainer, ctor filled by parameter type. */
	private static ConstructedMod constructNeoFamilyMod(ClassLoader cl, ModAnnotationScanner.ModClassInfo info,
			NeoIdentity identity, Side side) throws Exception {
		String modId = safeId(info);
		if (identity == null) {
			throw new IllegalStateException("no ModContainer was built for NeoForge @Mod " + modId);
		}
		Object bus = identity.bus();
		Object container = identity.container();
		Object instance;
		// The active container: a @Mod ctor that calls
		// ModLoadingContext.get().registerExtensionPoint(...) — the standard config-screen registration — reads
		// getActiveContainer(), which without one set falls back to looking up the "minecraft" container in the
		// (kernel-empty) ModList and throws "Where is minecraft???!". Set this mod's container for the duration of
		// its construction and clear it after, so nothing later registers under a stale namespace.
		setNeoActiveContainer(cl, container);
		try {
			instance = constructNeoMod(cl, info.className, bus, container, side);
		} finally {
			setNeoActiveContainer(cl, null);
		}
		ForbricLog.info("[Forbric/ModLoader] constructed @Mod %s (NeoForge, %s) -> %s", modId, info.className, instance);
		return new ConstructedMod(modId, info.className, info.family, bus);
	}

	/**
	 * Sets (or clears, with null) NeoForge's thread-local active {@code ModContainer}. Best-effort.
	 *
	 * <p>Package-visible because construction is not the only window that needs it: {@code KernelLifecycle} must
	 * set it around each mod's SETUP events too — see the call there for what breaks without it.
	 */
	public static void setNeoActiveContainer(ClassLoader cl, Object container) {
		try {
			Class<?> mlcCls = Class.forName(ForeignType.MOD_LOADING_CONTEXT.binary(Ecosystem.NEOFORGE), false, cl);
			Class<?> modContainer = Class.forName(ForeignType.MOD_CONTAINER.binary(Ecosystem.NEOFORGE), false, cl);
			Object mlc = mlcCls.getMethod("get").invoke(null);
			mlcCls.getMethod("setActiveContainer", modContainer).invoke(mlc, container);
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/ModLoader] could not set NeoForge's active container to %s", container);
		}
	}

	/** Constructs a NeoForge {@code @Mod} by filling its (widest public) constructor's params by type. */
	private static Object constructNeoMod(ClassLoader cl, String className, Object bus, Object container,
			Side side) throws Exception {
		Class<?> modCls = Class.forName(className, true, cl);
		Class<?> iEventBus = Class.forName("net.neoforged.bus.api.IEventBus", false, cl);
		Class<?> distClass = Class.forName(ForeignType.DIST.binary(Ecosystem.NEOFORGE), false, cl);
		Class<?> modContainer = Class.forName(ForeignType.MOD_CONTAINER.binary(Ecosystem.NEOFORGE), false, cl);
		Object dist = Enum.valueOf(distClass.asSubclass(Enum.class), side.distName());

		Constructor<?> best = null;
		for (Constructor<?> c : modCls.getConstructors()) {
			if (best == null || c.getParameterCount() > best.getParameterCount()) best = c;
		}
		if (best == null) {
			Object singleton = languageProvidedInstance(modCls);
			if (singleton != null) {
				ForbricLog.info("[Forbric/ModLoader] %s has no constructor to call and one INSTANCE to use — "
						+ "taking it, the way a language provider would", className);
				return singleton;
			}
			// Name the gap instead of the symptom. A mod whose @Mod class has no public constructor is almost
			// always not written in Java: mods.toml says so in `modLoader` (kotlinforforge, lowcodefml), the
			// kernel parses that field, exposes it -- and has never had a single consumer of it, so the failure
			// arrived as "no public constructor" and read like a broken mod.
			throw new NoSuchMethodException("no public constructor and no INSTANCE on " + className
					+ " — if its mods.toml declares a modLoader other than javafml (kotlinforforge, lowcodefml),"
					+ " that language provider is not implemented here");
		}

		Class<?>[] params = best.getParameterTypes();
		Object[] args = new Object[params.length];
		for (int i = 0; i < params.length; i++) {
			if (iEventBus.isAssignableFrom(params[i]) || params[i] == iEventBus) {
				args[i] = bus;
			} else if (params[i] == distClass) {
				args[i] = dist;
			} else if (params[i] == modContainer || params[i].isAssignableFrom(container.getClass())) {
				args[i] = container;
			} else {
				// A param shape the kernel does not model. Passing null here silently produced mods that NPE'd inside
				// their own ctor (M7 Wall A) — fail loudly instead so the gap names itself.
				throw new IllegalArgumentException("unmodelled @Mod ctor param " + params[i].getName() + " on "
						+ className);
			}
		}
		best.setAccessible(true);
		return best.newInstance(args);
	}

	/**
	 * The instance a non-Java language provider would hand back instead of calling a constructor.
	 *
	 * <p>Kotlin's {@code object} compiles to a class with a private constructor and one
	 * {@code public static final Self INSTANCE}; kotlinforforge's whole job on genuine Forge is to read that
	 * field rather than call {@code newInstance}. The kernel constructs Forge-family mods by reflecting the
	 * widest PUBLIC constructor, so such a mod fails with "no public constructor" — a true sentence about a mod
	 * that is not broken.
	 *
	 * <p>Deliberately narrow: public, static, final, and typed as the mod class itself. That is the Kotlin
	 * {@code object} shape exactly. A looser rule would start picking up an unrelated static field named
	 * INSTANCE and hand the loader an object that is not the mod.
	 */
	static Object languageProvidedInstance(Class<?> modCls) {
		try {
			java.lang.reflect.Field instance = modCls.getDeclaredField("INSTANCE");
			int mods = instance.getModifiers();
			if (!java.lang.reflect.Modifier.isStatic(mods)
					|| !java.lang.reflect.Modifier.isPublic(mods)
					|| !java.lang.reflect.Modifier.isFinal(mods)
					|| instance.getType() != modCls) {
				return null;
			}
			instance.setAccessible(true);
			return instance.get(null);
		} catch (NoSuchFieldException notOne) {
			Caught.expected(notOne);
			return null;
		} catch (IllegalAccessException | RuntimeException | ExceptionInInitializerError notOne) {
			Caught.warn(notOne, "[Forbric/ModLoader] could not read %s.INSTANCE; the mod has no instance to use",
					modCls.getName());
			return null;
		}
	}

	private static String safeId(ModAnnotationScanner.ModClassInfo info) {
		return info.modId != null ? info.modId : info.className;
	}

	/**
	 * Records the withdrawn mods in the catalogue, so the Mods screen and the load report can say so.
	 *
	 * <p>Package-private and taking plain ids, so it stays a list/map operation a unit test can drive -- the same
	 * reason {@code keepConstructed} beside it is shaped that way.
	 *
	 * <p>The wording is "did not finish loading", not "is not running": a withdrawn mod's classes are still
	 * loaded, its mixins still applied, and isLoaded(id) deliberately still answers true.
	 */
	static void markWithdrawn(List<String> modIds, String why) {
		for (String id : modIds) {
			ModCatalog.mark(id, ModCatalog.Status.FAILED, why);
		}
	}

	/**
	 * Reports the NeoForge mods {@link #settleNeo} kept although one of their {@code @Mod} constructors threw.
	 * DEGRADED, not FAILED: the container stays and the class that did construct keeps running, so "did not
	 * finish loading" would be untrue — but OK, which is what these rows said before, is untrue too.
	 *
	 * <p>The row names the class that threw: RollingGate's common half and its client half share one id, and "one of
	 * its @Mod constructors threw" could not say which half is missing.
	 */
	static void markPartlyConstructed(Set<String> modIds, Map<String, List<String>> threw) {
		for (String id : modIds) {
			List<String> classes = threw.getOrDefault(id, List.of());
			String which = classes.isEmpty() ? "one of its @Mod constructors" : "@Mod " + String.join(", ", classes);
			ForbricLog.warn("[Forbric/ModLoader] NeoForge mod '%s' keeps its container although %s threw: another "
					+ "@Mod class of the same id ran on this side and put its listeners on the bus they share, so "
					+ "withdrawing would cut those too. Whatever the failed one sets up is missing", id, which);
			ModCatalog.mark(id, ModCatalog.Status.DEGRADED, which + " threw");
		}
	}
}
