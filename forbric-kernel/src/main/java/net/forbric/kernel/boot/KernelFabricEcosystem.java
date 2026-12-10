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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.entrypoint.EntrypointContainer;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;
import net.fabricmc.loader.api.metadata.CustomValue;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.api.metadata.ModMetadata;

import net.forbric.api.Side;
import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.api.ModPresence;
import net.forbric.kernel.fabric.EntrypointDispatchScan;
import net.forbric.kernel.fabric.FabricModDiscovery;
import net.forbric.kernel.mixin.MixinConfigOwners;
import net.forbric.kernel.fabric.KernelFabricLoader;
import net.forbric.kernel.fabric.KernelLanguageAdapters;
import net.forbric.kernel.fabric.KernelModContainer;
import net.forbric.kernel.fabric.KernelCustomValue;
import net.forbric.kernel.fabric.KernelModMetadata;
import net.forbric.kernel.mixin.MergedBaseMixinCompat;
import net.forbric.kernel.mixin.MixinConfigPolicy;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.CodeRoots;
import net.forbric.kernel.util.ForbricLog;
import net.forbric.api.UnifiedDependency;
import net.forbric.kernel.fabric.KernelMetadataSupport;
import net.forbric.api.ModCatalog;

/**
 * Drives the Fabric ecosystem natively: discovery &rarr; {@link KernelFabricLoader} &rarr; entrypoints.
 *
 * <p>No Fabric Loader code runs. The kernel discovers {@code fabric.mod.json}s itself, builds the mod-facing
 * {@code FabricLoader} view, and invokes {@code ModInitializer.onInitialize()} at the point the registries are
 * writable — the same native registration window in which {@link KernelLifecycle} fires the Forge families'
 * {@code RegisterEvent}s. A Fabric mod's {@code onInitialize} calls {@code Registry.register(...)} directly, so
 * it must run inside that unfreeze/freeze span; running it before {@code Bootstrap.bootStrap} would touch
 * registries that do not exist yet, and after the freeze would throw.
 *
 * <p>The {@code main} entrypoints are guarded to run at most once per process, mirroring the old weld's shared
 * {@code ForbricFabricMains} guard: once the client and server paths both open registration windows, only
 * the first may run them.
 */
public final class KernelFabricEcosystem {
	/**
	 * The Fabric Loader API level the kernel implements. Vendored from the fabric-loader 0.19.5 API sources (byte-identical to 0.19.3's); the
	 * shipped ecosystem requires {@code >=0.18.4}. This is NOT a claim that Fabric Loader is present — the only
	 * {@code net.fabricmc.loader.impl} classes in this process are the slivers mods link against (see
	 * {@code FabricLoaderInternals}), in front of the kernel's own loader.
	 */
	public static final String FABRIC_LOADER_API_LEVEL = "0.19.5";

	private static final AtomicBoolean MAINS_RAN = new AtomicBoolean();
	private static final AtomicBoolean CLIENTS_RAN = new AtomicBoolean();
	/** The entrypoint keys whose phase has run, for {@link KernelFabricLoader#adoptFabricStorage}. */
	private static final Set<String> PHASES_RAN = ConcurrentHashMap.newKeySet();

	/**
	 * Forgets which phases ran, so one test's {@code preLaunch} or {@code main} does not follow the next one around the
	 * JVM as "already ran". Tests only; a real process runs each phase once.
	 */
	public static void resetPhasesForTests() {
		MAINS_RAN.set(false);
		CLIENTS_RAN.set(false);
		PHASES_RAN.clear();
	}

	private static volatile KernelFabricLoader loader;

	private KernelFabricEcosystem() {
	}

	/** Whether any Fabric mod was discovered (so the rest of the kernel can skip Fabric work entirely). */
	public static boolean active() {
		return loader != null && !loader.getAllMods().isEmpty();
	}

	/**
	 * Discovers Fabric mods under {@code modsDir}, creates the process-wide {@code FabricLoader}, and returns the
	 * jars (mods + their extracted JiJ children) that must join the game class loader.
	 */
	public static List<Path> discover(EnvType envType, Path gameDir, String gameVersion, String[] launchArgs) {
		return discover(envType, gameDir, gameVersion, launchArgs, DuplicateModArbiter.Decision.none());
	}

	/**
	 * @param dupes cross-jar arbitration result; a Fabric jar another jar's copy of the same mod won is skipped
	 *              ENTIRELY — not merely left unregistered, as a universal jar is. It must not reach the classpath
	 *              either, or its classes still shadow the winner's (first-URL-wins) and its mixin configs still
	 *              apply.
	 */
	public static List<Path> discover(EnvType envType, Path gameDir, String gameVersion, String[] launchArgs,
			DuplicateModArbiter.Decision dupes) {
		return build(scan(envType, gameDir, dupes, gameVersion), envType, gameDir, gameVersion, launchArgs, dupes);
	}

	/**
	 * The FIRST half: walk {@code mods/}, extract the JiJ children, build the containers — and register nothing.
	 *
	 * <p>Split from {@link #build} so the nested jars of BOTH families are known before either family loads one.
	 * Cross-ecosystem arbitration cannot happen any earlier: the Forge family's nested jars come out of
	 * {@code KernelBoot.extractForgeFamilyJarJar} and Fabric's come out of here, so until both have run, "two jars
	 * claim this id" is a question with only half its evidence. Registering here as well would settle the question
	 * by whichever walk happened to run first, which is the ordering accident this split exists to remove.
	 */
	public static FabricModDiscovery scan(EnvType envType, Path gameDir, DuplicateModArbiter.Decision dupes) {
		return scan(envType, gameDir, dupes, null);
	}

	/** {@code gameVersion}: what a nested mod's {@code minecraft} requirement is held against ({@code null}: not judged). */
	public static FabricModDiscovery scan(EnvType envType, Path gameDir, DuplicateModArbiter.Decision dupes,
			String gameVersion) {
		return scan(envType, gameDir, dupes, gameVersion, List.of());
	}

	/**
	 * As above; {@code requiredElsewhere} is what mods this discovery does not read hard-require, for the no-plan
	 * walk (see {@link FabricModDiscovery#setRequiredElsewhere}).
	 */
	public static FabricModDiscovery scan(EnvType envType, Path gameDir, DuplicateModArbiter.Decision dupes,
			String gameVersion, List<net.forbric.kernel.fabric.NestedFabricRequirements.Requirement> requiredElsewhere) {
		Path cacheDir = gameDir.resolve(".forbric-kernel").resolve("jij");
		FabricModDiscovery discovery = new FabricModDiscovery(envType, cacheDir);
		// A refused MinecraftForge build never enters the plan; with arbitration switched off there is no plan, and the
		// walk lists mods/ itself, so the refusal has to be applied here too or its classes would reach the classpath.
		discovery.setSkip(jar -> dupes.suppressed(jar) || MultiLoaderArbiter.refused(jar));
		discovery.setPlatform(net.forbric.kernel.fabric.NestedFabricRequirements.Platform.running(gameVersion));
		discovery.setRequiredElsewhere(requiredElsewhere);
		discovery.discover(gameDir.resolve("mods"));
		return discovery;
	}

	/**
	 * The SECOND half: build the loader and register what {@code dupes} did not suppress.
	 *
	 * @param dupes the FINAL decision, i.e. after {@code DuplicateModArbiter.arbitrateNested} — a nested jar that
	 *              lost must not be registered AND must not reach the classpath, or its classes still shadow the
	 *              winner's and its mixin configs still apply. That is the whole defect for a mod like Xaero's
	 *              xaerolib: its losing half's mixins stayed live and called into the half-built winner.
	 */
	public static List<Path> build(FabricModDiscovery discovery, EnvType envType, Path gameDir, String gameVersion,
			String[] launchArgs, DuplicateModArbiter.Decision dupes) {
		return build(discovery, envType, gameDir, gameVersion, launchArgs, dupes, null);
	}

	public static List<Path> build(FabricModDiscovery discovery, EnvType envType, Path gameDir, String gameVersion,
			String[] launchArgs, DuplicateModArbiter.Decision dupes, Path gameJar) {
		return build(discovery, envType, gameDir, gameVersion, launchArgs, dupes, gameJar, List.of());
	}

	/**
	 * @param platformJars the jars the kernel itself carries onto the game side ({@link KernelBundledJars#extract}).
	 *                     Fabric Loader's own {@code fabric.mod.json} nests a jar ({@code "jars"}: MixinExtras), and the
	 *                     loader reads its own nested jars like any mod's: on Fabric that jar is a mod, contained in
	 *                     {@code fabricloader}, and {@code getAllMods()}, {@code isModLoaded} and Mod Menu's count all see
	 *                     it. Each of these jars that is a Fabric mod is registered the same way, nested in the
	 *                     {@code fabricloader} built-in; one that is not a mod is not.
	 */
	public static List<Path> build(FabricModDiscovery discovery, EnvType envType, Path gameDir, String gameVersion,
			String[] launchArgs, DuplicateModArbiter.Decision dupes, Path gameJar, List<Path> platformJars) {
		KernelFabricLoader fabric = KernelFabricLoader.create(envType, gameDir, gameDir.resolve("config"),
				launchArgs, gameVersion);

		fabric.register(new KernelModContainer(
				KernelModMetadata.builtin("minecraft", gameVersion, "Minecraft"), gameJar, null));
		// The other two built-ins own no mod jar, but each still came from a place on disk, as on Fabric: Fabric Loader
		// roots java at java.home and fabricloader at its own jar. A mod listing every mod's first root needs one for each.
		fabric.register(KernelModContainer.builtin(
				KernelModMetadata.builtin("java", String.valueOf(Runtime.version().feature()), "Java"), javaHome()));
		KernelModContainer fabricLoader = KernelModContainer.builtin(
				KernelModMetadata.builtin("fabricloader", FABRIC_LOADER_API_LEVEL, "Fabric Loader (Forbric kernel)", Map.of(),
						loaderEntrypoints(envType)),
				CodeRoots.of(KernelFabricLoader.class));
		fabric.register(fabricLoader);
		List<KernelModContainer> inLoader = registerLoaderNested(fabric, fabricLoader, platformJars, envType,
				orderByDependency(discovery.getContainers()), dupes);
		int builtins = fabric.getAllMods().size();

		// A universal jar also ships a fabric.mod.json; register it as a Fabric mod only if Fabric OWNS the jar,
		// otherwise the same mod runs its Fabric entrypoints on top of the Forge/NeoForge @Mod that already claimed
		// it (see MultiLoaderArbiter). The jar stays on the classpath either way — the owning family needs its
		// classes; only the Fabric-side registration (and with it the entrypoints) is skipped.
		int suppressed = 0;
		int lostNested = 0;
		// Registered in DEPENDENCY order, and put in Fabric Loader's order (by mod id) just before the freeze; see
		// putInFabricOrder. The dependency order still decides which of two same-id containers is kept, as it
		// always did, and it is the order the Forge-family seeders read the Fabric mods in below.
		// A guest copy of a mod the loader itself nests is the one Fabric Loader leaves out (see registerLoaderNested),
		// and what that copy nests goes with it, as a mod nested only in a mod that does not load does not load.
		// Decided in discovery order, where every parent comes before what it nests.
		java.util.Set<ModContainer> outranked = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		for (KernelModContainer container : discovery.getContainers()) {
			KernelModContainer loaderCopy = answering(inLoader, container.getMetadata());
			if (loaderCopy != null || container.getContainingMod().filter(outranked::contains).isPresent()) {
				outranked.add(container);
			}
		}
		for (KernelModContainer container : orderByDependency(discovery.getContainers())) {
			Path jar = container.getJar();
			if (jar != null && MultiLoaderArbiter.suppressedFor(jar, Ecosystem.FABRIC)) {
				suppressed++;
				continue;
			}
			// Cross-jar arbitration, which by now has seen the nested jars too. Unlike the universal-jar case
			// above, this jar does not stay on the classpath (see build's @param dupes) — the winner's copy is
			// the same library, and leaving the loser's would keep its platform mixins live.
			if (jar != null && dupes.suppressed(jar)) {
				lostNested++;
				continue;
			}
			if (outranked.contains(container)) {
				KernelModContainer loaderCopy = answering(inLoader, container.getMetadata());
				if (loaderCopy != null) logOutranked(container, loaderCopy);
				container.leaveParent();
				continue;
			}
			fabric.register(container);
		}
		// Everything registered so far is what Fabric Loader itself would list: the builtins and the Fabric mods.
		int fabricOwn = fabric.getAllMods().size();
		if (lostNested > 0) {
			ForbricLog.info("[Forbric/Fabric] skipped %d Fabric registration(s) whose mod id another jar won",
					lostNested);
		}
		if (suppressed > 0) {
			ForbricLog.info("[Forbric/Fabric] skipped %d Fabric registration(s) for jars a Forge family owns", suppressed);
		}

		// Presence aliases: a mod whose Fabric jar lost cross-jar arbitration is still HERE — the winner's jar is
		// 98–100% the same classes — but without this, FabricLoader.isModLoaded(id) answers false and a Fabric mod
		// that gates an integration on that check silently disables it. Register the identity, nothing else: no
		// entrypoints, no mixins, no assets, all of which the winner already provides.
		for (DuplicateModArbiter.Alias alias : dupes.aliasesFor(Ecosystem.FABRIC)) {
			// The loader's own nested copy already answers for this id, as on Fabric whichever guest copy lost.
			if (answering(inLoader, alias.modId()) != null) continue;
			// What the winner declares to Fabric mods, plus what only the losing Fabric build offered them under a key
			// another mod reads (its modmenu plugin) where the winner can satisfy it: see ArbitratedAwayEntrypoints.
			Map<String, List<KernelModMetadata.EntrypointDecl>> entrypoints = new LinkedHashMap<>(foreignEntrypoints(alias.modId()));
			try {
				// Only a mod's own jar: the game jar and the built-ins are no framework of anyone's.
				java.util.Set<Path> modJars = new java.util.HashSet<>();
				for (Path jar : discovery.getClasspathJars()) modJars.add(jar.toAbsolutePath().normalize());
				java.util.function.Function<String, Path> loadedJarOf = id -> fabric.getModContainer(id)
						.filter(found -> found instanceof KernelModContainer).map(found -> ((KernelModContainer) found).getJar())
						.filter(jar -> modJars.contains(jar.toAbsolutePath().normalize())).orElse(null);
				for (Map.Entry<String, List<KernelModMetadata.EntrypointDecl>> adopted
						: ArbitratedAwayEntrypoints.adopted(alias.modId(), dupes, entrypoints, loadedJarOf).entrySet()) {
					entrypoints.computeIfAbsent(adopted.getKey(), k -> new ArrayList<>()).addAll(adopted.getValue());
				}
			} catch (Throwable t) {
				Caught.warn(t, "[Forbric/DupeId] could not work out which entrypoints %s's losing Fabric build offered other "
						+ "mods — none of them is declared", alias.modId());
			}
			// Shown as its own Fabric build shows itself: that build's fabric.mod.json is how the mod presents itself to
			// a Fabric mod list, and the bare id made it a nameless, iconless row on Mod Menu.
			LosingBuild shown = losingBuildOf(discovery, dupes, alias.modId());
			// Where its files are read from, which is also where it says it came from: the jar that won the id. An id
			// only the losing Fabric half declares has no winner of its own -- a universal jar whose fabric.mod.json
			// names a different id than its neoforge.mods.toml -- and then the jar that declared it is the one place
			// it is on disk. Without one the identity had no root and an UNKNOWN origin, and a mod mapping every
			// container to its first root stopped the game on it.
			Path source = presenceSource(alias.modId(), dupes);
			if (source == null && shown != null) source = shown.jar();
			fabric.register(KernelModContainer.presence(KernelModMetadata.presenceShownAs(
					shown == null ? null : shown.metadata(), alias.modId(), alias.version(),
					foreignCustomValues(alias.modId()), entrypoints),
					source, shown == null ? null : shown.jar()));
			ForbricLog.info("[Forbric/Fabric] presence alias '%s' %s — its Fabric jar lost arbitration, but the "
					+ "winning jar supplies the classes; isModLoaded now answers", alias.modId(), alias.version());
		}

		// The same identity problem across ECOSYSTEMS. A Fabric mod asking isModLoaded("jei") next to a NeoForge
		// JEI was told no, because each loader only ever knew its own family's mods; the answer is almost always a
		// compatibility branch, so a wrong no silently disables an integration that would have worked. Presence
		// only, exactly like the arbitration aliases above: identity, no lifecycle entrypoints, no mixins, no assets —
		// the mod is really loaded, by the other family's lifecycle, which owns everything else about it. What it
		// DECLARES to other mods does cross, in Fabric's spelling: its [modproperties] as custom values, and the
		// classes of its own jar it names under a namespaced key as entrypoints of that key (CrossEcosystemDeclarations).
		int foreign = 0;
		int declaring = 0;
		for (DiscoveredMod mod : ModPresence.forgeFamilyVisibleToFabric()) {
			if (mod.getId() == null || mod.getId().isBlank()) continue;
			if (fabric.getModContainer(mod.getId()).isPresent()) continue;
			Map<String, List<KernelModMetadata.EntrypointDecl>> entrypoints =
					CrossEcosystemDeclarations.fabricEntrypoints(mod);
			fabric.register(KernelModContainer.presence(KernelModMetadata.builtin(mod.getId(),
					mod.getVersion() == null ? "0" : mod.getVersion(),
					mod.getDisplayName() == null ? mod.getId() : mod.getDisplayName(),
					customValuesOf(mod), entrypoints), loadedFrom(mod)));
			foreign++;
			if (!entrypoints.isEmpty()) declaring++;
		}
		if (declaring > 0) {
			ForbricLog.info("[Forbric/Fabric] %d Forge-family mod(s) name a class under a namespaced [modproperties] "
					+ "key; a Fabric mod reading that key's entrypoints now meets them", declaring);
		}
		if (foreign > 0) {
			ForbricLog.info("[Forbric/Fabric] %d Forge-family mod(s) registered for presence only — a Fabric mod "
					+ "asking isModLoaded() about one of them now gets the truth instead of no", foreign);
		}

		// Read before the reorder: this is the order the Forge-family seeders below have always been given.
		List<ModContainer> registered = List.copyOf(fabric.getAllMods());
		putInFabricOrder(fabric, registered, builtins, fabricOwn);

		fabric.freeze();
		loader = fabric;

		// The mirror image: what the Forge-family lists have to be seeded with so their mods can see these.
		// Built-ins and the jar-less aliases above are left out — NeoForge's list is built per JAR, and those
		// have no jar; "minecraft"/"java"/"fabricloader" are not mods a compatibility branch asks about anyway.
		//
		// In registration order, not getAllMods() order. KernelModLoader orders the Forge-family @Mod classes over
		// a graph that includes these (a NeoForge mod can require a Fabric one), and where a Fabric mod sits in that
		// graph's input decides where a Forge-family mod waiting on it lands. Handing it the Fabric order would
		// reorder the NeoForge mods as a side effect.
		List<DiscoveredMod> fabricMods = new ArrayList<>();
		Map<String, Map<String, Object>> entrypointNames = new LinkedHashMap<>();
		int declaringFabric = 0;
		for (ModContainer container : registered) {
			if (!(container instanceof KernelModContainer kernel) || kernel.getJar() == null) continue;
			String id = kernel.getMetadata().getId();
			// Minecraft has real resource roots, but remains a builtin rather than a foreign mod alias.
			if (id != null && java.util.Set.of("minecraft", "java", "fabricloader").contains(id)) continue;
			// What the loader itself nests is part of the Fabric platform, as the built-ins are: MinecraftForge ships
			// its MixinExtras as a library, not as a mod in its list, and the kernel used to seed none.
			if (inLoader.contains(kernel)) continue;
			if (id == null || id.isBlank() || ModPresence.isLoaded(id)) continue;
			// The provides aliases ride along. FabricLoader resolves them itself, but the Forge-family lists and
			// ModPresence are built from THIS list, and every LibJF module is named through an alias.
			// So does what the mod declares to other mods, in the [modproperties] spelling a Forge-family reader asks
			// for: its custom values here, and its entrypoint names beside them (CrossEcosystemDeclarations decides
			// under which keys those are offered). The seeded LoadingModList and every kernel-built IModInfo describe
			// the mod from this object.
			Map<String, Object> declared = CrossEcosystemDeclarations.customProperties(kernel.getMetadata().getCustomValues());
			Map<String, Object> names = CrossEcosystemDeclarations.entrypointNames(kernel.getMetadata().getEntrypoints());
			if (!names.isEmpty()) entrypointNames.put(id, names);
			if (!declared.isEmpty() || !names.isEmpty()) declaringFabric++;
			fabricMods.add(new DiscoveredMod(Ecosystem.FABRIC, id,
					String.valueOf(kernel.getMetadata().getVersion()), kernel.getMetadata().getName(),
					unifiedDependencies(kernel.getMetadata()), List.of(), null, kernel.getJar().toString())
					.withAliases(List.copyOf(kernel.getMetadata().getProvides()))
					.withSchemaVersion(kernel.getMetadata().getSchemaVersion())
					.withModProperties(declared));
		}
		CrossEcosystemDeclarations.publishFabricEntrypointNames(entrypointNames);
		ModPresence.publishFabric(fabricMods);
		if (declaringFabric > 0) {
			ForbricLog.info("[Forbric/Fabric] %d Fabric mod(s) declare custom values or namespaced entrypoints; a "
					+ "Forge-family mod reading [modproperties] now reads them there", declaringFabric);
		}

		List<Path> jars = new ArrayList<>();
		for (Path jar : discovery.getClasspathJars()) {
			if (!dupes.suppressed(jar)) jars.add(jar);
		}
		ForbricLog.info("[Forbric/Fabric] discovered %d Fabric mod(s) in %d jar(s) (incl. nested)",
				discovery.getContainers().size(), jars.size());

		return jars;
	}

	/** Points entrypoint resolution at the transforming loader. Must precede any entrypoint invocation. */
	public static void bindGameLoader(ClassLoader gameLoader) {
		if (loader != null) loader.setGameLoader(gameLoader);
	}

	/**
	 * Constructs every language adapter a Fabric mod declares, in mod order, where Fabric Loader does: its
	 * {@code freeze()} builds them all before Mixin starts and before {@code preLaunch}, whether or not any
	 * entrypoint names them.
	 *
	 * <p>Some adapters exist for their constructor alone. Configured Defaults copies a pack's default config files
	 * from {@code config/defaults} there and declares no entrypoint; built only when an entrypoint asked, it never
	 * ran, and a pack's defaults never arrived — while the launch looked healthy. Before Mixin, as on Fabric, because
	 * what such a constructor writes (config files) is read as early as a mixin config plugin.
	 *
	 * <p>Must follow {@link #bindGameLoader}: an adapter is a mod class and loads through the game loader. Classes
	 * loaded here are defined before Mixin is installed and cannot be woven — the same as on Fabric, where they load
	 * before {@code FabricMixinBootstrap.init}. An adapter that throws fails its mod and the entrypoints naming it; on
	 * Fabric it ends the launch.
	 */
	public static void constructLanguageAdapters() {
		if (loader == null) return;
		if (!KernelLanguageAdapters.eager()) {
			ForbricLog.info("[Forbric/Fabric] -D%s=off — language adapters are constructed when an entrypoint first "
					+ "names them, so one that works in its constructor alone never runs", KernelLanguageAdapters.EAGER_PROPERTY);
			return;
		}

		List<String> names = new ArrayList<>();
		for (ModContainer mod : loader.getAllMods()) {
			if (!(mod instanceof KernelModContainer kernel)) continue;
			for (String name : kernel.getMetadata().getLanguageAdapters().keySet()) {
				if (!names.contains(name)) names.add(name);
			}
		}
		if (names.isEmpty()) return;

		List<KernelLanguageAdapters.Failure> failures = KernelLanguageAdapters.constructAll(names);
		for (KernelLanguageAdapters.Failure failure : failures) {
			ForbricLog.error("[Forbric/Fabric] the language adapter '" + failure.name() + "' (" + failure.className()
					+ ") of " + failure.modId() + " could not be constructed", failure.cause());
			ModCatalog.mark(failure.modId(), ModCatalog.Status.FAILED,
					"its language adapter '" + failure.name() + "' could not be constructed");
		}
		ForbricLog.info("[Forbric/Fabric] constructed %d of %d declared language adapter(s) before Mixin, as Fabric "
				+ "Loader's freeze does", names.size() - failures.size(), names.size());
	}

	/**
	 * Every discovered Fabric mod's declared access widener ({@code .classtweaker}) file contents, in mod order.
	 *
	 * <p>Read from each mod's own jar. A declared-but-missing file is a mod packaging error: warn and skip rather
	 * than fail the launch, since the mixins that need it will fail loudly on their own.
	 */
	public static List<byte[]> accessWideners() {
		List<byte[]> files = new ArrayList<>();
		for (net.forbric.kernel.access.ClassTweakerTransformer.File file : accessWidenerFiles()) files.add(file.bytes());
		return files;
	}

	/**
	 * {@link #accessWideners()} with each file's jar name beside it, for the access census, and its mod's id, which a
	 * file the game cannot use (written for another namespace) is held against.
	 */
	public static List<net.forbric.kernel.access.ClassTweakerTransformer.File> accessWidenerFiles() {
		if (loader == null) return List.of();

		List<net.forbric.kernel.access.ClassTweakerTransformer.File> files = new ArrayList<>();

		for (ModContainer mod : loader.getAllMods()) {
			if (!(mod instanceof KernelModContainer)) continue;

			KernelModContainer container = (KernelModContainer) mod;
			String path = container.getMetadata().getAccessWidener();
			if (path == null || path.isEmpty()) continue;

			try (java.util.jar.JarFile jar = new java.util.jar.JarFile(container.getJar().toFile())) {
				java.util.zip.ZipEntry entry = jar.getEntry(path);

				if (entry == null) {
					ForbricLog.warn("[Forbric/Access] %s declares accessWidener '%s' which is not in its jar",
							container.getMetadata().getId(), path);
					continue;
				}

				try (java.io.InputStream in = jar.getInputStream(entry)) {
					files.add(new net.forbric.kernel.access.ClassTweakerTransformer.File(
							container.getJar().getFileName().toString(), container.getMetadata().getId(), in.readAllBytes()));
				}
			} catch (Exception e) {
				Caught.warn(e, "[Forbric/Access] could not read accessWidener of %s",
						container.getMetadata().getId());
			}
		}

		return files;
	}

	/**
	 * Every discovered Fabric mod's mixin configs that apply to the running side, in mod order.
	 *
	 * <p>A config declared {@code {"config": "...", "environment": "client"}} is dropped on a dedicated server —
	 * its mixins target client-only classes that do not exist here, and registering it would fail the whole config.
	 */
	public static List<MixinConfigOwners.Owned> mixinConfigs() {
		if (loader == null) return List.of();

		EnvType envType = loader.getEnvironmentType();
		List<MixinConfigOwners.Owned> configs = new ArrayList<>();

		for (ModContainer mod : loader.getAllMods()) {
			if (!(mod instanceof KernelModContainer)) continue;

			for (KernelModMetadata.MixinConfigDecl decl : ((KernelModContainer) mod).getMetadata().getMixinConfigs()) {
				if (!decl.environment().matches(envType)) continue;

				if (MixinConfigPolicy.isDisabled(decl.config())) {
					ForbricLog.warn("[Forbric/Mixin] mixin config %s DISABLED by -Dforbric.disableMixinConfigs — "
							+ "that module's mixins will not apply",
							MixinConfigOwners.describe(decl.config()));
					continue;
				}

				configs.add(new MixinConfigOwners.Owned(decl.config(), mod.getMetadata().getId(),
						Ecosystem.FABRIC));
			}
		}

		return configs;
	}

	/** Publishes the game object (the {@code MinecraftServer}) for {@code FabricLoader.getGameInstance()}. */
	public static void setGameInstance(Object gameInstance) {
		if (loader != null) loader.setGameInstance(gameInstance);
	}

	/**
	 * {@code -Dforbric.preLaunchFailure=warn}: a {@code preLaunch} entrypoint that throws, or cannot be loaded, is only
	 * logged again, and its mod still reads as loaded.
	 */
	public static final String PRELAUNCH_FAILURE_PROPERTY = "forbric.preLaunchFailure";

	/**
	 * Runs the {@code preLaunch} entrypoints, before any game class is loaded. Per Fabric's contract these must
	 * not touch game classes; the kernel does not enforce that, but it does run them at the correct point.
	 *
	 * <p>A {@code preLaunch} that throws fails its mod, as {@code main}, {@code client} and {@code server} already did:
	 * on Fabric it takes the whole game down. It used to be an ERROR line and nothing else, so Core Lib's preLaunch
	 * dying on a missing Fabric Loader internal left every SuperMartijn642 mod without its content while the Mods
	 * screen called Core Lib loaded. An entrypoint that cannot even be loaded arrives here too: the loader hands a
	 * lifecycle key's load failure to its driver.
	 */
	public static void runPreLaunch() {
		if (loader == null) return;

		if (loader.hasEntrypoints("preLaunch")) {
			for (EntrypointContainer<PreLaunchEntrypoint> c
					: loader.getEntrypointContainers("preLaunch", PreLaunchEntrypoint.class)) {
				String id = c.getProvider().getMetadata().getId();

				try {
					c.getEntrypoint().onPreLaunch();
					ForbricLog.info("[Forbric/Fabric] preLaunch entrypoint of %s", id);
				} catch (Throwable t) {
					Caught.error(t, "[Forbric/Fabric] preLaunch entrypoint of %s failed", id);
					if (!"warn".equalsIgnoreCase(System.getProperty(PRELAUNCH_FAILURE_PROPERTY, "fail"))) {
						ModCatalog.mark(id, ModCatalog.Status.FAILED, "its preLaunch entrypoint threw");
					}
				}
			}
		}
		PHASES_RAN.add("preLaunch");
		// preLaunch is where Fabric mods edit Fabric Loader's own entrypoint index (Core Lib appends the entrypoint
		// that flushes every SuperMartijn642 mod's registrations), and a mixin plugin may already have: take it back
		// now, before the first phase that could run what was added.
		adoptFabricStorage();
	}

	/**
	 * Reads back Fabric Loader's internal entrypoint storage, if a mod has reached for it. Idempotent — an unchanged
	 * storage changes nothing — and so called again before each later phase, in case one was edited in between.
	 */
	private static void adoptFabricStorage() {
		KernelFabricLoader current = loader;
		if (current == null) return;
		try {
			current.adoptFabricStorage(PHASES_RAN);
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/Fabric] could not read back Fabric Loader's internal entrypoint storage — "
					+ "entrypoints a mod added there will not run");
		}
	}

	/**
	 * Runs every Fabric {@code main} entrypoint, plus the {@code server} one on a dedicated server, exactly once per
	 * process. Must be called with the registries unfrozen — this is where mods register content.
	 *
	 * <p>On a CLIENT this is called from {@code KernelLifecycle.onClientEntrypoints}, inside {@code Minecraft.<init>}
	 * and immediately before {@link #runClientEntrypoints()} — Fabric's own {@code Hooks.startClient} order, at
	 * Fabric's own point in the constructor. {@code Minecraft.getInstance()} is live there and {@code Options} is
	 * not yet built, which is the window mods are written against from both ends: keymapping registration reads
	 * {@code Minecraft.getInstance().options} and NPEs if the instance is null (run too early) or throws
	 * "GameOptions has already been initialised" (run too late). That hook reopens the registries and rebuilds what
	 * reopening invalidates, so "unfrozen" still holds — see {@code ClientEntrypointHookInjector}.
	 *
	 * <p>A dedicated server calls it from the pre-{@code Minecraft} registration window instead, because there is no
	 * {@code Minecraft} to wait for and Fabric's {@code startServer} runs {@code main} just as early.
	 *
	 * @return true if this call ran them, false if they had already run
	 */
	public static boolean runMainEntrypoints() {
		if (loader == null) return false;
		adoptFabricStorage();
		if (!MAINS_RAN.compareAndSet(false, true)) return false;

		EnvType envType = loader.getEnvironmentType();
		PHASES_RAN.add("main");
		int main = invokePhase("main", ModInitializer.class, ModInitializer::onInitialize, EntrypointDispatchScan.Phase.MAIN);

		if (envType == EnvType.CLIENT) {
			ForbricLog.info("[Forbric/Fabric] invoked %d Fabric main entrypoint(s) in the %s window", main,
					mainsRunInConstructor() ? "Minecraft.<init>" : "pre-Minecraft registration");
		} else {
			// Fabric's startServer reads the storage afresh for each phase, so a 'server' entry a mod adds during its
			// own onInitialize runs. Read it back here too, and only then call the phase run; marking 'server' as run
			// before main dropped such an entry with a warning that it came too late.
			adoptFabricStorage();
			PHASES_RAN.add("server");
			int server = invokePhase("server", DedicatedServerModInitializer.class,
					DedicatedServerModInitializer::onInitializeServer, EntrypointDispatchScan.Phase.SERVER);
			ForbricLog.info("[Forbric/Fabric] invoked %d Fabric main entrypoint(s) + %d server entrypoint(s)",
					main, server);
		}
		return true;
	}

	/**
	 * The containers in dependency order: the order they are registered in, which decides which of two same-id
	 * containers is kept, and the order the Forge-family seeders are given the Fabric mods in.
	 *
	 * <p>It is the order they INITIALISE in only under {@code -Dforbric.fabricOrder=off}; by default
	 * {@link #putInFabricOrder} puts them in Fabric Loader's order before anything runs. It was introduced to
	 * replace discovery order (jar file name, alphabetically), which made a mod whose file sorted before a library it
	 * requires initialise first. Fabric Loader has no such rule, and Fabric mods are written against the one it
	 * does have (see {@link FabricLoadOrder}), so the switch is where this order now lives.
	 *
	 * <p>Best effort: an order is an improvement, never a precondition, and losing it must not cost the pack its
	 * mods.
	 */
	private static List<KernelModContainer> orderByDependency(List<KernelModContainer> containers) {
		try {
			List<DiscoveredMod> known = new ArrayList<>(containers.size());
			for (KernelModContainer container : containers) {
				String id = container.getMetadata().getId();
				if (id == null || id.isBlank()) continue;
				known.add(new DiscoveredMod(Ecosystem.FABRIC, id,
						String.valueOf(container.getMetadata().getVersion()), container.getMetadata().getName(),
						unifiedDependencies(container.getMetadata()), List.of(), null, id)
						.withAliases(List.copyOf(container.getMetadata().getProvides())));
			}
			if (known.isEmpty()) return containers;

			List<KernelModContainer> sorted = ModConstructionOrder.sort(containers,
					c -> c.getMetadata().getId(), ModConstructionOrder.of(known));
			// Said only when it is also the order they initialise in. By default it is not, and this line would
			// claim the opposite of what happens.
			if (!sorted.equals(containers) && !FabricLoadOrder.enabled()) {
				ForbricLog.info("[Forbric/Order] %d Fabric mod(s) initialise in dependency order, not jar-file "
						+ "order (-Dforbric.modOrder=name to go back)", sorted.size());
			}
			return sorted;
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/Order] could not order Fabric mods by dependency; using discovery order");
			return containers;
		}
	}

	/**
	 * Puts the Fabric mods in Fabric Loader's order — by mod id — before any of them runs.
	 *
	 * <p>Fabric Loader lists its mods, fills every entrypoint key and registers mixin configs in the order its
	 * resolver returns, which is the resolved set sorted by id, nested mods and builtins included (see
	 * {@link FabricLoadOrder}). Pets Mod is the case that showed it matters: its client JOIN listener throws in every
	 * singleplayer world, fabric-api's JOIN invoker does not catch per listener, and so every listener registered
	 * after it is skipped. Natively that spares bclib and OptiGUI, whose ids sort first; in dependency order both
	 * came after Pets Mod and lost their join handlers.
	 *
	 * <p>The first {@code fabricOwn} entries of {@code registered} — the builtins and the Fabric mods — are sorted.
	 * The presence-only identities after them have no Fabric Loader counterpart and keep their place at the end.
	 *
	 * <p>Best effort, like the dependency order it replaces: a failure keeps the registration order and says so.
	 *
	 * @param builtins how many of {@code registered} are the builtins, which are not counted as mods in the log line
	 */
	private static void putInFabricOrder(KernelFabricLoader fabric, List<ModContainer> registered, int builtins,
			int fabricOwn) {
		if (!FabricLoadOrder.enabled()) return;
		try {
			List<ModContainer> order = new ArrayList<>(FabricLoadOrder.byModId(registered.subList(0, fabricOwn),
					container -> container.getMetadata().getId()));
			order.addAll(registered.subList(fabricOwn, registered.size()));
			fabric.reorder(order);
			if (fabricOwn > builtins) {
				ForbricLog.info("[Forbric/Order] %d Fabric mod(s) initialise in Fabric Loader's order, by mod id, as "
						+ "native Fabric orders them (-D%s=off for Forbric's previous order)", fabricOwn - builtins,
						FabricLoadOrder.SWITCH);
			}
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/Order] could not put Fabric mods in Fabric Loader's order; they initialise in "
					+ "the order they were registered in");
		}
	}

	/**
	 * Registers, nested in {@code fabricLoader}, every jar of {@code platformJars} that is a Fabric mod for this side.
	 *
	 * <p>Fabric Loader is itself a mod on Fabric, read from its own jar's {@code fabric.mod.json}, and that file nests a
	 * jar ({@code "jars"}: {@code META-INF/jars/mixinextras-fabric-*.jar} in 0.19.x) the loader reads like any mod's
	 * nested jar. So on Fabric MixinExtras is a mod contained in {@code fabricloader}. The kernel carries its own
	 * game-side jars the same way, inside its own jar ({@link KernelBundledJars}); which of them is a mod is read from
	 * the jar, not named here: one with a {@code fabric.mod.json} is, the kernel's runtime jar is not.
	 *
	 * <p>One mod per id, as on Fabric. Where a guest jar nests a copy of the same mod, Fabric Loader keeps one, the
	 * highest version; here the copy that answers is the one whose classes every mod actually gets, which is the
	 * kernel's own, read ahead of every guest copy ({@link KernelOwnedClasspath#bundledFirst}). With that switched off a
	 * guest copy is read first, so an installed guest copy answers and the kernel's is not registered.
	 */
	private static List<KernelModContainer> registerLoaderNested(KernelFabricLoader fabric, KernelModContainer fabricLoader,
			List<Path> platformJars, EnvType envType, List<KernelModContainer> candidates, DuplicateModArbiter.Decision dupes) {
		List<KernelModContainer> nested = new ArrayList<>();
		if (platformJars == null || platformJars.isEmpty()) return nested;
		boolean kernelFirst = KernelOwnedClasspath.bundledFirst();
		for (Path jar : platformJars) {
			KernelModMetadata metadata = fabricManifest(jar);
			if (metadata == null || !metadata.getEnvironment().matches(envType)) continue;
			if (!kernelFirst) {
				KernelModContainer guest = null;
				for (KernelModContainer candidate : candidates) {
					Path candidateJar = candidate.getJar();
					if (candidateJar != null && (MultiLoaderArbiter.suppressedFor(candidateJar, Ecosystem.FABRIC)
							|| dupes.suppressed(candidateJar))) continue;
					if (sharesId(candidate.getMetadata(), metadata)) {
						guest = candidate;
						break;
					}
				}
				if (guest != null) {
					ForbricLog.info("[Forbric/Fabric] -D%s=off: '%s' is read from the guest copy %s first, so that copy "
							+ "answers for it and the platform loader's own %s is not registered", KernelOwnedClasspath.SWITCH,
							metadata.getId(), guest, metadata.getVersion().getFriendlyString());
					continue;
				}
			}
			nested.add(new KernelModContainer(metadata, jar, fabricLoader));
			fabric.register(nested.getLast());
		}
		if (!nested.isEmpty()) {
			List<String> names = new ArrayList<>();
			for (KernelModContainer container : nested) {
				names.add(container.getMetadata().getId() + " " + container.getMetadata().getVersion().getFriendlyString());
			}
			ForbricLog.info("[Forbric/Fabric] %d mod(s) nested in fabricloader, as Fabric Loader nests them in its own jar: %s",
					nested.size(), String.join(", ", names));
		}
		return nested;
	}

	/** The jar's own {@code fabric.mod.json}, or null when it has none: then it is a library, not a mod. */
	private static KernelModMetadata fabricManifest(Path jar) {
		try (java.util.jar.JarFile file = new java.util.jar.JarFile(jar.toFile())) {
			java.util.zip.ZipEntry entry = file.getEntry(FabricModDiscovery.MANIFEST);
			if (entry == null) return null;
			try (java.io.InputStream in = file.getInputStream(entry)) {
				return net.forbric.kernel.fabric.FabricModMetadataParser.read(in);
			}
		} catch (Exception unreadable) {
			Caught.warn(unreadable, "[Forbric/Fabric] could not read the fabric.mod.json of the kernel's own %s; it is not "
					+ "registered as a mod nested in fabricloader", jar.getFileName());
			return null;
		}
	}

	/** Whether two mods answer to one id, their own or one they {@code provides}: Fabric Loader keeps one of them. */
	static boolean sharesId(ModMetadata first, ModMetadata second) {
		java.util.Set<String> ids = new java.util.HashSet<>(first.getProvides());
		ids.add(first.getId());
		if (ids.contains(second.getId())) return true;
		for (String alias : second.getProvides()) if (ids.contains(alias)) return true;
		return false;
	}

	private static KernelModContainer answering(List<KernelModContainer> inLoader, ModMetadata metadata) {
		for (KernelModContainer nested : inLoader) if (sharesId(nested.getMetadata(), metadata)) return nested;
		return null;
	}

	private static KernelModContainer answering(List<KernelModContainer> inLoader, String id) {
		for (KernelModContainer nested : inLoader) {
			if (nested.getMetadata().getId().equals(id) || nested.getMetadata().getProvides().contains(id)) return nested;
		}
		return null;
	}

	/** Says why a guest copy of a mod the loader nests is not registered, and where that differs from native. */
	private static void logOutranked(KernelModContainer guest, KernelModContainer loaderCopy) {
		String guestVersion = guest.getMetadata().getVersion().getFriendlyString();
		String ownVersion = loaderCopy.getMetadata().getVersion().getFriendlyString();
		String where = guest.getContainingMod().map(parent -> "nested in " + parent.getMetadata().getId())
				.orElse("in mods/");
		int newer;
		try {
			newer = guest.getMetadata().getVersion().compareTo(loaderCopy.getMetadata().getVersion());
		} catch (RuntimeException incomparable) {
			Caught.expected(incomparable);
			newer = 0;
		}
		if (newer <= 0) {
			ForbricLog.info("[Forbric/Fabric] '%s' %s (%s, %s) is not registered: fabricloader nests its own %s, and of two "
					+ "copies of one mod Fabric Loader keeps the higher version", guest.getMetadata().getId(), guestVersion,
					guest.getJar() == null ? "?" : guest.getJar().getFileName(), where, ownVersion);
		} else {
			ForbricLog.info("[Forbric/Fabric] '%s' %s (%s, %s) is not registered although it is newer than fabricloader's "
					+ "own %s: native Fabric Loader would keep and run this copy, but here every mod runs on the kernel's %s, "
					+ "which the class path reads ahead of every guest copy, so FabricLoader names the copy that runs",
					guest.getMetadata().getId(), guestVersion, guest.getJar() == null ? "?" : guest.getJar().getFileName(),
					where, ownVersion, ownVersion);
		}
	}

	/**
	 * A Fabric mod's declared dependencies in the unified model.
	 *
	 * <p>These used to be {@code List.of()} — not because Fabric mods declare none, but because nobody filled them
	 * in. A {@link DiscoveredMod} reporting an empty dependency list is indistinguishable from one that genuinely
	 * has none, so {@code DependencyAudit} silently judged only the Forge families and nothing said so.
	 *
	 * <p>Only POSITIVE kinds cross over. A {@code breaks}/{@code conflicts} entry is a requirement that a mod be
	 * ABSENT, and carrying it here as a dependency would make the audit report "requires X — not installed" about
	 * a mod that must not be installed. {@link UnifiedDependency} has no negative sense yet, and inventing one
	 * that nothing evaluates is how this field came to lie in the first place.
	 *
	 * <p>Fabric declares no side or ordering axis, so both stay neutral rather than being guessed at from the
	 * mod's {@code environment} — that says where the MOD runs, not where its requirement applies.
	 */
	static List<UnifiedDependency> unifiedDependencies(ModMetadata metadata) {
		List<UnifiedDependency> out = new ArrayList<>();
		for (ModDependency dep : metadata.getDependencies()) {
			if (!dep.getKind().isPositive()) continue;
			out.add(new UnifiedDependency(dep.getModId(), constraintOf(dep), !dep.getKind().isSoft()));
		}
		return out;
	}

	/** The predicate as declared; the array form is OR-joined, which is what {@code VersionPredicate} reads. */
	static String constraintOf(ModDependency dep) {
		if (dep instanceof KernelMetadataSupport.SimpleModDependency simple && !simple.getConstraints().isEmpty()) {
			return String.join(" || ", simple.getConstraints());
		}
		return "*";
	}

	/**
	 * The physical side this boot is running on, or {@code null} while the Fabric side has not been brought up.
	 *
	 * <p>There is no other authority for this in the kernel: the game base carries the client classes even on a
	 * dedicated server, so "can I load Minecraft.class" answers the wrong question. Callers that would have to
	 * guess should treat {@code null} as "do not judge side-scoped things" rather than picking a side.
	 */
	public static Side physicalSide() {
		KernelFabricLoader current = loader;
		return current == null ? null : Side.parse(String.valueOf(current.getEnvironmentType()));
	}

	/**
	 * Runs the Fabric {@code client} entrypoints, exactly once. Called from within {@code Minecraft.<init>} (after the
	 * singleton is set, before {@code Options} is built) by {@code ClientEntrypointHookInjector} — the window Fabric
	 * itself uses, so mods that touch {@code Minecraft.getInstance()} (keymappings, renderers) see a live instance.
	 *
	 * @return true if this call ran them, false if already run or off the client
	 */
	public static boolean runClientEntrypoints() {
		if (loader == null || loader.getEnvironmentType() != EnvType.CLIENT) return false;
		adoptFabricStorage();
		if (!CLIENTS_RAN.compareAndSet(false, true)) return false;
		PHASES_RAN.add("client");

		int client = invokePhase("client", ClientModInitializer.class, ClientModInitializer::onInitializeClient,
				EntrypointDispatchScan.Phase.CLIENT);
		ForbricLog.info("[Forbric/Fabric] invoked %d Fabric client entrypoint(s) (Minecraft.<init> window)", client);
		reportActiveRenderer();
		return true;
	}

	/**
	 * Names whichever mod ended up owning the Fabric Rendering API's single renderer slot.
	 *
	 * <p>That slot takes exactly one occupant — {@code RendererManager.registerRenderer} throws on a second — and
	 * on a normal Fabric instance Sodium takes it and Indigo stands down. Every party to that handover is
	 * cross-ecosystem here (a NeoForge Sodium declaring itself to a Fabric Indigo through the kernel's metadata),
	 * and when it goes wrong NOTHING says so at the time: the wrong renderer registers quietly and the first
	 * frame that draws a mesh-emitting model dies with {@code MutableQuadViewWrapper cannot be cast to
	 * MutableQuadViewImpl}, inside a mod, with no mention of a renderer. So the handover is stated out loud at the
	 * one moment both candidates have had their say.
	 *
	 * <p>Asked through the API's own public {@code Renderer.get()}, which throws when the slot is empty. Reflective, and
	 * silent when FRAPI is not installed — most instances have no renderer slot at all.
	 */
	private static void reportActiveRenderer() {
		try {
			if (loader == null) return;
			ClassLoader mods = Thread.currentThread().getContextClassLoader();
			Class<?> api;
			try {
				api = Class.forName("net.fabricmc.fabric.api.client.renderer.v1.Renderer", true, mods);
			} catch (ClassNotFoundException absent) {
				// No Fabric Rendering API installed: there is no renderer slot to report on.
				Caught.expected(absent);
				return;
			}
			Object renderer;
			try {
				renderer = api.getMethod("get").invoke(null);
			} catch (java.lang.reflect.InvocationTargetException empty) {
				Caught.warn(empty, "[Forbric/Fabric] the Fabric Rendering API has NO renderer registered — the next "
						+ "model that emits a mesh will die on \"%s\"", String.valueOf(empty.getCause() == null ? empty : empty.getCause().getMessage()));
				return;
			}
			if (renderer == null) return;
			ForbricLog.info("[Forbric/Fabric] the Fabric Rendering API renderer is %s — the one slot is taken, and "
					+ "whoever lost it must have stood down rather than registered", renderer.getClass().getName());
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/Fabric] could not read the active Fabric renderer");
		}
	}

	/** Whether the Fabric main entrypoints have already run. */
	public static boolean mainsAlreadyRan() {
		return MAINS_RAN.get();
	}

	/** The switch that puts the client's {@code main} entrypoints back in the pre-{@code Minecraft} window. */
	public static final String MAIN_WINDOW_SWITCH = "forbric.fabricMainInConstructor";

	/**
	 * Whether the client's {@code main} entrypoints run inside {@code Minecraft.<init>}, where Fabric runs them.
	 *
	 * <p>Fabric's own {@code Hooks.startClient} invokes {@code main} and then {@code client}, and its game patch
	 * inserts that call before the {@code Thread.currentThread()} in the constructor — after {@code instance = this}.
	 * So on Fabric a {@code main} entrypoint always sees a live {@code Minecraft.getInstance()}.
	 *
	 * <p>The kernel used to run them in its own pre-{@code Minecraft} registration window instead, because that
	 * window is where the registries are unfrozen. {@code getInstance()} is null there, and a mod that caches it —
	 * ClickCrystals holds it in a {@code static final} interface field read from the first line of its
	 * {@code onInitialize} — cached null for the rest of the process and took the game down inside the constructor
	 * with an NPE naming neither the loader nor the window. The client-entrypoint hook already reopens the
	 * registries and rebuilds what the reopen invalidates, so the two phases now run there together, in Fabric's
	 * order and at very nearly Fabric's instruction.
	 *
	 * <p>{@code -Dforbric.fabricMainInConstructor=off} puts them back in the pre-{@code Minecraft} window.
	 */
	public static boolean mainsRunInConstructor() {
		return !"off".equalsIgnoreCase(System.getProperty(MAIN_WINDOW_SWITCH, "on"));
	}

	/** Every entrypoint key a discovered Fabric mod declares, for working out which of them nothing dispatches. */
	public static Set<String> declaredEntrypointKeys() {
		KernelFabricLoader current = loader;
		return current == null ? Set.of() : current.entrypointKeys();
	}

	/**
	 * Every mod id and {@code provides} alias the Fabric side knows, the presence-only identities of the other
	 * ecosystems' mods included.
	 */
	public static Set<String> knownModIds() {
		KernelFabricLoader current = loader;
		if (current == null) return Set.of();
		Set<String> ids = new java.util.LinkedHashSet<>();
		for (ModContainer mod : current.getAllMods()) {
			ids.add(mod.getMetadata().getId());
			ids.addAll(mod.getMetadata().getProvides());
		}
		return ids;
	}

	/**
	 * Dispatches, at {@code phase}, the custom keys only a library build that lost arbitration would have dispatched
	 * (see {@link ArbitratedAwayDispatchers}): each declared entrypoint of the key that is of the losing build's
	 * entrypoint type gets the call that build made on it. Failures are the entrypoint's own, as for {@code main}.
	 *
	 * <p>All of them at once, here: the phase that has no entrypoints of its own to run among ({@code PRE_INIT}). The
	 * {@code main}, {@code client} and {@code server} phases place each one among their entrypoints instead
	 * ({@link #invokePhase}).
	 *
	 * @return how many entrypoints were invoked
	 */
	public static int dispatchArbitratedAwayKeys(EntrypointDispatchScan.Phase phase) {
		KernelFabricLoader current = loader;
		if (current == null) return 0;
		int total = 0;
		for (ArbitratedAwayDispatchers.Orphan orphan : dueArbitratedAway(current, phase)) {
			total += dispatchOrphan(current, orphan, "");
		}
		return total;
	}

	private static List<ArbitratedAwayDispatchers.Orphan> dueArbitratedAway(KernelFabricLoader current,
			EntrypointDispatchScan.Phase phase) {
		List<ArbitratedAwayDispatchers.Orphan> due = new ArrayList<>();
		for (ArbitratedAwayDispatchers.Orphan orphan
				: ArbitratedAwayDispatchers.due(phase, current.getEnvironmentType() == EnvType.CLIENT)) {
			if (current.hasEntrypoints(orphan.key())) due.add(orphan);
		}
		return due;
	}

	/**
	 * Runs one lifecycle phase's entrypoints, and the custom keys a losing library build dispatched from that phase
	 * where that build's own entrypoint of the phase would have run ({@link ArbitratedAwayDispatchers#place}).
	 *
	 * <p>They used to run after every entrypoint of the phase. The library's own entrypoint is what dispatched them, so
	 * on Fabric a consumer whose entrypoint comes after the library's has had its declaration called by the time its
	 * own {@code onInitialize} runs, and reads what that set up (its config, typically) from there. Run last, it read
	 * it unset.
	 *
	 * @return how many of the phase's own entrypoints were invoked, the dispatched keys' not counted
	 */
	static <T> int invokePhase(String key, Class<T> type, java.util.function.Consumer<T> action,
			EntrypointDispatchScan.Phase phase) {
		KernelFabricLoader current = loader;
		if (current == null) return 0;
		List<EntrypointContainer<T>> containers = current.getEntrypointContainers(key, type);
		List<ArbitratedAwayDispatchers.Orphan> due = dueArbitratedAway(current, phase);
		if (due.isEmpty()) return invokeEntrypoints(key, containers, action);

		List<ModMetadata> providers = new ArrayList<>(containers.size());
		for (EntrypointContainer<T> container : containers) providers.add(container.getProvider().getMetadata());
		List<ArbitratedAwayDispatchers.Place> places = new ArrayList<>(due.size());
		try {
			boolean fabricOrder = FabricLoadOrder.enabled();
			for (ArbitratedAwayDispatchers.Orphan orphan : due) {
				places.add(ArbitratedAwayDispatchers.place(orphan, providers, fabricOrder));
			}
		} catch (Throwable t) {
			// Placing them is an improvement on running them last, never a reason for the phase not to run.
			Caught.warn(t, "[Forbric/Fabric] could not work out where among the %s entrypoints a superseded build's keys "
					+ "belong; they run after all of them", key);
			places.clear();
			for (int j = 0; j < due.size(); j++) places.add(new ArbitratedAwayDispatchers.Place(containers.size(), "unplaced"));
		}
		int count = 0;
		RuntimeException failure = null;
		for (int i = 0; i <= containers.size(); i++) {
			for (int j = 0; j < due.size(); j++) {
				if (places.get(j).before() != i) continue;
				String where = i < containers.size()
						? "before " + providers.get(i).getId() + "'s " + key + " entrypoint, " + places.get(j).why()
						: "after every " + key + " entrypoint, " + places.get(j).why();
				try {
					dispatchOrphan(current, due.get(j), " " + where);
				} catch (Throwable t) {
					// What the losing build's own dispatch would have thrown from inside its entrypoint of this stage: natively
					// that entrypoint fails, and with it the stage (gathered, as Fabric Loader gathers it).
					Caught.expected(t);
					ForbricLog.error("[Forbric/Fabric] the '%s' entrypoints of %s's losing build failed: %s", due.get(j).key(),
							due.get(j).library(), t);
					// Natively it is the losing build's own entrypoint of this stage that threw, so the stage's error names
					// that library and where its dispatch is.
					failure = gatherStageFailure(key, due.get(j).library(), due.get(j).dispatch().site(), t, failure);
				}
			}
			if (i < containers.size()) {
				Throwable failed = invokeOne(key, containers.get(i), action);
				if (failed == null) count++;
				else failure = gatherStageFailure(key, containers.get(i), failed, failure);
			}
		}
		KernelForeignShimContext.report();
		if (failure != null) throw failure;
		return count;
	}

	private static int dispatchOrphan(KernelFabricLoader current, ArbitratedAwayDispatchers.Orphan orphan, String where) {
		EntrypointDispatchScan.Dispatch dispatch = orphan.dispatch();
		Class<?> type;
		java.lang.reflect.Method contract;
		try {
			// Through the loader the entrypoints link against: a type only the losing build has is served from it there.
			type = Class.forName(dispatch.type().replace('/', '.'), false, current.entrypointLoader());
			contract = type.getMethod(dispatch.method());
			try {
				contract.setAccessible(true);
			} catch (RuntimeException closed) {
				// A public method of a public type needs none; anything else fails on invoke, per entrypoint.
				Caught.expected(closed);
			}
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/Fabric] could not dispatch the '%s' entrypoints %s's losing build dispatched",
					dispatch.key(), orphan.library());
			return 0;
		}
		int count = invokeContract(dispatch.key(), type, contract);
		ForbricLog.info("[Forbric/Fabric] dispatched %d '%s' entrypoint(s) through %s.%s in place of %s's losing build "
				+ "(%s)%s", count, dispatch.key(), type.getSimpleName(), contract.getName(), orphan.library(),
				orphan.losingBuild().getFileName(), where);
		return count;
	}

	private static <T> int invokeContract(String key, Class<T> type, java.lang.reflect.Method contract) {
		return invokeEntrypoints(key, type, entrypoint -> {
			try {
				contract.invoke(entrypoint);
			} catch (java.lang.reflect.InvocationTargetException failure) {
				throw KernelFabricEcosystem.<RuntimeException>rethrow(failure.getCause());
			} catch (IllegalAccessException denied) {
				throw new IllegalStateException(denied);
			}
		});
	}

	@SuppressWarnings("unchecked")
	private static <E extends Throwable> E rethrow(Throwable failure) throws E {
		throw (E) failure;
	}

	/**
	 * Invokes one entrypoint key as Fabric Loader's {@code FabricLoaderImpl.invokeEntrypoints} does: every entrypoint runs
	 * even when an earlier one threw, then the stage throws {@code RuntimeException("Could not execute entrypoint stage '<key>'
	 * due to errors, provided by '<mod>' at '<definition>'!")} with the first failure as its cause and every later one
	 * suppressed (fabric-loader 0.18/0.19). Natively that takes the game down (D87, "stop like native"); the kernel used to
	 * report each failure and carry on.
	 */
	public static <T> int invokeEntrypoints(String key, Class<T> type, java.util.function.Consumer<T> action) {
		if (loader == null) return 0;
		return invokeEntrypoints(key, loader.getEntrypointContainers(key, type), action);
	}

	private static <T> int invokeEntrypoints(String key, List<EntrypointContainer<T>> containers,
			java.util.function.Consumer<T> action) {
		int count = 0;
		RuntimeException failure = null;
		for (EntrypointContainer<T> c : containers) {
			Throwable failed = invokeOne(key, c, action);
			if (failed == null) count++;
			else failure = gatherStageFailure(key, c, failed, failure);
		}
		KernelForeignShimContext.report();
		if (failure != null) throw failure;
		return count;
	}

	/**
	 * Fabric Loader's {@code ExceptionUtil.gatherExceptions} for one failed entrypoint of stage {@code key}: the first failure
	 * becomes the cause of the stage's {@code RuntimeException} (worded as {@code FabricLoaderImpl.invokeEntrypoints} words it,
	 * naming the entrypoint's mod and definition), every later one is added to it as suppressed, once.
	 */
	public static RuntimeException gatherStageFailure(String key, EntrypointContainer<?> c, Throwable failed, RuntimeException previous) {
		return gatherStageFailure(key, c == null ? "?" : c.getProvider().getMetadata().getId(), c == null ? "" : c.getDefinition(),
				failed, previous);
	}

	/**
	 * The same for an entrypoint known by its mod id and definition rather than its container: a losing library build's,
	 * whose dispatch the kernel runs in its place ({@link #invokePhase}).
	 */
	static RuntimeException gatherStageFailure(String key, String id, String definition, Throwable failed, RuntimeException previous) {
		Throwable cause = failed;
		while ((cause instanceof java.lang.reflect.InvocationTargetException || cause instanceof java.util.concurrent.ExecutionException
				|| cause instanceof java.util.concurrent.CompletionException) && cause.getCause() != null) {
			cause = cause.getCause();
		}
		if (previous == null) {
			return new RuntimeException(String.format("Could not execute entrypoint stage '%s' due to errors, provided by '%s' at '%s'!",
					key, id, definition), cause);
		}
		if (cause != previous) {
			for (Throwable already : previous.getSuppressed()) if (cause.equals(already)) return previous;
			previous.addSuppressed(cause);
		}
		return previous;
	}

	/** One entrypoint, its failure reported against its mod and handed back; null when it ran to completion. */
	private static <T> Throwable invokeOne(String key, EntrypointContainer<T> c, java.util.function.Consumer<T> action) {
		String id = c.getProvider().getMetadata().getId();
		try {
			T entrypoint = c.getEntrypoint();
			// With a NeoForge ModContainer active for THIS mod, because a Fabric mod can be holding the
			// NeoForge build of a multi-loader library: only one copy of a class exists, so the build the
			// nested-jar arbitration kept is the build every host gets. Without this, EntityCulling's
			// onInitializeClient asked tr7zw's TRansition to register a keybind, that build asked
			// ModLoadingContext for the active container, got NeoForge's "minecraft" fallback whose
			// getEventBus() is null by design, and threw out of its first line — losing the whole entrypoint.
			// The MOD's loader, not the kernel's: the runtime half and NeoForge itself are transform-loaded,
			// and the kernel's own boot classloader cannot see either of them. The loader the entrypoint was
			// RESOLVED through, not the instance's class's: an "Owner::method" or "Owner::<init>" value is bound
			// to the entrypoint interface by MethodHandleProxies, whose proxy class is defined in the interface's
			// loader — the kernel's. Asked through that, a mod whose first entrypoint was a method reference got
			// no container at all, and one whose method reference came after a class entrypoint failed to set it.
			KernelFabricLoader current = loader;
			ClassLoader resolving = current != null ? current.entrypointLoader() : entrypoint.getClass().getClassLoader();
			KernelForeignShimContext.with(resolving, id, () -> action.accept(entrypoint));
			ForbricLog.info("[Forbric/Fabric] invoked %s entrypoint of %s", key, id);
			reportSwallowedFailure(key, id, entrypoint);
			return null;
		} catch (Throwable t) {
			// Handed back to the stage, which throws Fabric Loader's stage error once every entrypoint has run, and that
			// stops the boot (D82): not a failure the kernel carries on from, so not a Caught failure site.
			Caught.expected(t);
			AbiLinkAudit.observed(t);
			ForbricLog.error("[Forbric/Fabric] %s entrypoint of %s failed: %s — the '%s' stage stops the boot once its "
					+ "entrypoints have run", key, id, t, key);
			ModCatalog.mark(id, ModCatalog.Status.FAILED, "its " + key + " entrypoint threw");
			return t;
		}
	}

	/**
	 * Reports an initialization failure a mod caught and parked in one of its own fields instead of rethrowing.
	 *
	 * <p>{@code try { loadCommon(); loadClient(); } catch (Throwable t) { this.firstStageError = t; }} is a common
	 * shape, and it turns a loader problem into a lie: the entrypoint returns normally, the kernel logs it as
	 * invoked, and the mod then dies far away with something that names neither the cause nor the mod's own init.
	 * Xaero's World Map does exactly this — its swallowed failure surfaced a hundred ticks later as
	 * {@code "xaero.map.WorldMap.events" is null} inside {@code Minecraft.runTick}, with nothing in between.
	 *
	 * <p>So after a successful-looking entrypoint, any non-null {@code Throwable} field on the instance is surfaced
	 * once, at the point it actually happened. This reads fields the mod declared on itself; it changes nothing.
	 */
	private static void reportSwallowedFailure(String key, String id, Object entrypoint) {
		if (entrypoint == null) return;

		for (java.lang.reflect.Field field : entrypoint.getClass().getDeclaredFields()) {
			if (java.lang.reflect.Modifier.isStatic(field.getModifiers())
					|| !Throwable.class.isAssignableFrom(field.getType())) {
				continue;
			}
			try {
				field.setAccessible(true);
				Throwable parked = (Throwable) field.get(entrypoint);

				if (parked != null) {
					ForbricLog.warn("[Forbric/Fabric] " + key + " entrypoint of " + id + " returned normally but "
							+ "caught its own failure into " + field.getName() + " — the mod is only PARTLY "
							+ "initialised and will fail later somewhere unrelated", parked);
					ModCatalog.mark(id, ModCatalog.Status.DEGRADED,
							"its " + key + " entrypoint swallowed its own failure");
				}
			} catch (Throwable inaccessible) {
				// A mod that hides the field from reflection simply keeps its secret; this is diagnostics only.
				Caught.expected(inaccessible);
			}
		}
	}

	/**
	 * A Forge-family mod's {@code [modproperties.<id>]} table, as Fabric custom values.
	 *
	 * <p>The two ecosystems spell the same declaration differently and each family's loader only ever exposed its
	 * own spelling, so a Fabric mod asking a NeoForge mod what it offers was told "nothing" — the answer a mod
	 * reads as "not installed", by a different route.
	 *
	 * <p>The measured case: Sodium's NeoForge build declares {@code "fabric-renderer-api-v1:contains_renderer" =
	 * true}, which is the ONLY way Indigo (fabric-renderer-indigo) learns that another rendering plug-in is
	 * present — {@code IndigoMixinConfigPlugin} walks {@code FabricLoader.getAllMods()} and calls
	 * {@code ModMetadata.containsCustomValue} on that exact key. Told nothing, Indigo registered ITSELF as the
	 * FRAPI renderer, so a connected-texture mod built its mesh with Indigo's encoding and Sodium's feature
	 * renderer then handed that mesh Sodium's own emitter: {@code MutableQuadViewWrapper cannot be cast to
	 * MutableQuadViewImpl}, every frame, the instant a CTM block was on screen.
	 *
	 * <p>The key names are not a coincidence to be exploited — the {@code modproperties} table is where the Forge
	 * family agreed cross-loader declarations live, and mods write Fabric's namespaced keys into it verbatim.
	 */
	private static Map<String, CustomValue> customValuesOf(DiscoveredMod mod) {
		Map<String, Object> properties = mod == null ? null : mod.getModProperties();
		if (properties == null || properties.isEmpty()) return Map.of();

		Map<String, CustomValue> values = new LinkedHashMap<>();
		for (Map.Entry<String, Object> entry : properties.entrySet()) {
			values.put(entry.getKey(), KernelCustomValue.of(entry.getValue()));
		}
		if (values.containsKey(CONTAINS_RENDERER) && !keepsRendererPromise(mod)) values.remove(CONTAINS_RENDERER);
		if (values.isEmpty()) return Map.of();
		ForbricLog.info("[Forbric/Fabric] %s's %d [modproperties] key(s) are now Fabric custom values %s — a Fabric "
				+ "mod asking this mod what it offers (Indigo asking Sodium whether a renderer is already here) "
				+ "reads the same declaration its own family would have written", mod.getId(), values.size(),
				values.keySet());
		return values;
	}

	static final String CONTAINS_RENDERER = "fabric-renderer-api-v1:contains_renderer";

	/**
	 * Forwarding {@code contains_renderer} makes Indigo stand down, so it is forwarded only when the loaded build can
	 * keep the promise (see {@link FrapiRendererEvidence}). Unreadable jars keep the declaration, as before.
	 */
	static boolean keepsRendererPromise(DiscoveredMod mod) {
		String source = mod.getSource();
		if (source == null || !Files.isRegularFile(Path.of(source))) return true;
		try {
			if (FrapiRendererEvidence.registersRenderer(Path.of(source))) return true;
		} catch (IOException | RuntimeException unreadable) {
			Caught.warn(unreadable, "[Forbric/Fabric] could not check whether %s registers a Fabric renderer; keeping "
					+ "its declaration", mod.getId());
			return true;
		}
		ForbricLog.warn("[Forbric/Fabric] %s declares %s, but the build that loaded never registers a Fabric renderer "
				+ "— not forwarding it, so Indigo takes the slot instead of leaving it empty", mod.getId(), CONTAINS_RENDERER);
		return false;
	}

	/**
	 * The class the kernel's own {@code "modmenu"} entrypoint is: it offers Mod Menu the config screens of the mods Fabric
	 * knows only by their id (see {@code KernelModMenuPlugin}). Game-side, in the kernel's runtime jar.
	 */
	public static final String MOD_MENU_PLUGIN = "net.forbric.kernel.runtime.modmenu.KernelModMenuPlugin";

	/**
	 * What the {@code fabricloader} built-in declares: on a client, the kernel's Mod Menu entrypoint. Fabric Loader is
	 * where the kernel registers the identities of mods another family loads, so it is the one to answer for them in a
	 * Fabric mod list. Mod Menu is a client mod and reads its entrypoints on the client only; a server declares nothing.
	 */
	static Map<String, List<KernelModMetadata.EntrypointDecl>> loaderEntrypoints(EnvType envType) {
		if (envType != EnvType.CLIENT) return Map.of();
		return Map.of(net.forbric.kernel.interop.protocol.modmenu.ModMenuConfigFactories.KEY,
				List.of(new KernelModMetadata.EntrypointDecl("default", MOD_MENU_PLUGIN)));
	}

	/** A Fabric build of a mod that did not win its id: what its {@code fabric.mod.json} says, and the jar it is in. */
	record LosingBuild(KernelModMetadata metadata, Path jar) {
	}

	/**
	 * {@code id}'s Fabric build that lost its id, as it shows itself: null when there is none to read.
	 *
	 * <p>Two places, because a losing build reaches one of two: discovery read and did not register the Fabric half of a
	 * universal jar a Forge family owns and a nested jar whose id another jar won; a top-level Fabric jar that lost to
	 * another jar (its NeoForge build beside it in {@code mods/}) is never read at all -- discovery skips a suppressed jar
	 * -- so its {@code fabric.mod.json} is read here, from the jar, which is still there.
	 */
	static LosingBuild losingBuildOf(FabricModDiscovery discovery, DuplicateModArbiter.Decision dupes, String id) {
		if (id == null) return null;
		if (discovery != null) {
			for (KernelModContainer container : discovery.getContainers()) {
				if (id.equals(container.getMetadata().getId())) return new LosingBuild(container.getMetadata(), container.getJar());
			}
		}
		if (dupes == null) return null;
		List<Path> suppressed = new ArrayList<>(dupes.suppressedJars());
		suppressed.sort(java.util.Comparator.comparing(Path::toString));
		for (Path jar : suppressed) {
			KernelModMetadata metadata = fabricManifestOf(jar);
			if (metadata != null && id.equals(metadata.getId())) return new LosingBuild(metadata, jar);
		}
		return null;
	}

	/** {@code jar}'s own {@code fabric.mod.json}, or null when it has none or it will not parse. */
	private static KernelModMetadata fabricManifestOf(Path jar) {
		if (jar == null || !Files.isRegularFile(jar)) return null;
		try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile())) {
			java.util.zip.ZipEntry manifest = zip.getEntry(FabricModDiscovery.MANIFEST);
			if (manifest == null) return null;
			try (java.io.InputStream in = zip.getInputStream(manifest)) {
				return net.forbric.kernel.fabric.FabricModMetadataParser.read(in);
			}
		} catch (java.io.IOException | RuntimeException unreadable) {
			Caught.expected(unreadable);
			return null;
		}
	}

	/**
	 * Cross-jar winners are recorded by the arbiter; a single universal jar has no contested id and hence
	 * no owner-map entry. Its presence alias must still read the loaded family's jar (LambDynamicLights
	 * reads its default config this way through Yumi), before the later foreign-mod loop skips that alias.
	 */
	static Path presenceSource(String id, DuplicateModArbiter.Decision dupes) {
		Path winner = dupes.ownerByModId().get(id);
		if (winner != null) return winner;
		for (DiscoveredMod mod : ModPresence.forgeFamilyVisibleToFabric()) {
			if (id.equals(mod.getId())) return loadedFrom(mod);
		}
		return null;
	}

	/** Where the {@code java} built-in comes from, as Fabric Loader has it: the running Java's {@code java.home}. */
	private static Path javaHome() {
		String home = System.getProperty("java.home");
		return home == null || home.isBlank() ? null : Path.of(home);
	}

	/** The jar a Forge-family mod was discovered in, when it is one this machine can read. */
	private static Path loadedFrom(DiscoveredMod mod) {
		try {
			Path source = mod.getSource() == null ? null : Path.of(mod.getSource());
			return source != null && (Files.isRegularFile(source) || Files.isDirectory(source)) ? source : null;
		} catch (RuntimeException unusable) {
			Caught.expected(unusable);
			return null;
		}
	}

	/**
	 * The same table, found by mod id — for the arbitration aliases, where the losing FABRIC jar supplies the
	 * identity but the WINNING Forge-family jar supplies the declaration. Sodium arrives this way whenever both
	 * builds are installed, which is the configuration that crashed.
	 */
	private static Map<String, CustomValue> foreignCustomValues(String id) {
		if (id == null) return Map.of();
		for (DiscoveredMod mod : ModPresence.forgeFamilyVisibleToFabric()) {
			if (id.equals(mod.getId())) return customValuesOf(mod);
		}
		return Map.of();
	}

	/** The winning Forge-family jar's declared entrypoints, for an alias; see {@link CrossEcosystemDeclarations}. */
	private static Map<String, List<KernelModMetadata.EntrypointDecl>> foreignEntrypoints(String id) {
		if (id == null) return Map.of();
		for (DiscoveredMod mod : ModPresence.forgeFamilyVisibleToFabric()) {
			if (id.equals(mod.getId())) return CrossEcosystemDeclarations.fabricEntrypoints(mod);
		}
		return Map.of();
	}
}
