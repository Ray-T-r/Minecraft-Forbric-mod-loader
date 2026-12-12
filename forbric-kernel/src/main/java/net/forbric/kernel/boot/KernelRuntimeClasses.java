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

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.forbric.kernel.classloading.ForbricClassLoader;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * The boot→game seam: every {@code net.forbric.kernel.runtime.} class the boot side names, and every method it
 * calls on one.
 *
 * <h2>Why a registry, and why it is checked at boot</h2>
 *
 * <p>The boot side cannot name a game-side class as a TYPE — that is the whole reason the game side exists — so
 * it names them as STRINGS: a {@code Class.forName} argument, a {@code getMethod} name, an ASM internal name.
 * Nothing in the compiler relates a string to the code that satisfies it. A string that has drifted produces no
 * error and no warning; it produces a {@code ClassNotFoundException} or {@code NoSuchMethodException} at the
 * moment of USE, which for these is the middle of a mod's construction.
 *
 * <p>Two failures are worth separating and both are caught here. A boot jar built on a machine with no staged
 * artifacts carries no {@code forbric-kernel-runtime.jar} at all — it launches, boots, loads mods, and dies on
 * the first game-side class with a message that names the class and says nothing about the build. And a
 * game-side method renamed without its caller produces the same shape of report one layer deeper. Checking the
 * whole seam once, right after the pipeline is assembled, turns both into one line at the top of the log.
 *
 * <p>This lists the SEAM, not the whole game side. A name belongs here when boot-side code spells it; the classes
 * a game-side class reaches on its own are ordinary Java to it, checked by javac, and listing them would be
 * listing things that cannot drift. {@code KernelRuntimeClassesTest} enforces that correspondence in both
 * directions — a registry nobody is forced to update goes stale silently, which is the defect it exists to
 * prevent, one level up.
 *
 * <p>{@link Origin#GENERATED} entries are deliberately NOT checked: they are emitted by a boot-side
 * {@code ClassWriter} on demand and are correctly absent from the jar. They are listed anyway so this file is the
 * one place that answers "what is on the game side, and how does it get there".
 */
public final class KernelRuntimeClasses {
	/** How a game-side kernel class comes into being. */
	public enum Origin {
		/** Compiled from {@code src/runtime/java} and delivered in {@code forbric-kernel-runtime.jar}. */
		COMPILED,
		/**
		 * Emitted at runtime by a boot-side ASM {@code ClassWriter}. Correct — and unavoidable — where the class
		 * must implement a type that is NOT on the game source set's compile classpath, i.e. anything from
		 * fabric-api, which is a mod the user installs rather than a staged artifact.
		 */
		GENERATED,
		/**
		 * Compiled into {@code forbric-kernel-runtime.jar} like {@link #COMPILED}, but implementing an API that only an
		 * installed mod -- or the kernel's stand-in for it -- defines, so whether it LINKS is a property of the launch,
		 * not of the build. {@link #verify} checks that it is packed and never loads it: loading it on a launch without
		 * that API would fail for no fault of the build, and loading it on one with the API would define the mod's
		 * interface at boot for no reason. Its source is not in {@code src/runtime/java} but in the source set that
		 * compiles against the API.
		 */
		PACKED,
	}

	/**
	 * A static method the boot side calls across the seam.
	 *
	 * <p>Every type named here is a JDK type on purpose. Game objects cross this boundary as {@code Object} —
	 * they have to, the boot side cannot name them — so the signature is expressible on both sides, and that is
	 * what makes it checkable from here at all.
	 */
	public record Call(String name, Class<?> returns, Class<?>... parameters) {
	}

	private record Entry(Origin origin, List<Call> calls) {
	}

	/** Binary name → how it is delivered and what is called on it. Insertion-ordered for a stable message. */
	private static final Map<String, Entry> CLASSES = new LinkedHashMap<>();

	static {
		// The mod-container factory: the whole IModInfo/IModFileInfo/IModFile/IConfigurable chain plus the
		// ModContainer itself. Only this entry point is named from the boot side; the five classes behind it are
		// reached through it, game-side, with the compiler checking every call. See KernelModContainerFactory.
		CLASSES.put("net.forbric.kernel.runtime.KernelContainers", new Entry(Origin.COMPILED, List.of(
				new Call("container", Object.class, String.class, Object.class, Path.class),
				new Call("container", Object.class, String.class, Object.class, Path.class, Object.class),
				new Call("modInfo", Object.class, String.class, Path.class),
				new Call("minecraftContainer", Object.class, Object.class))));
		// Every parameter is Object (netty is not on the runtime source set's compile path), so the call CAN be
		// checked: a rename on either side becomes one line at the top of the log instead of an AbstractMethodError
		// inside the netty pipeline.
		CLASSES.put("net.forbric.kernel.runtime.KernelPacketContext", new Entry(Origin.COMPILED, List.of(
				new Call("encodeInFabricContext", void.class, Object.class, Object.class, Object.class,
						Object.class))));
		// Serving a Forge-family mod jar's own data/ to the server datapack repository. The POLICY — which jars
		// carry data, who owns them, what each pack is called and how they stack — stays boot-side in
		// KernelDataPacks, where it names no game type and is tested as such. See KernelDataPackSource.
		CLASSES.put("net.forbric.kernel.runtime.KernelDataPackSource", new Entry(Origin.COMPILED, List.of(
				new Call("buildPack", Object.class, String.class, Path.class, Object.class),
				new Call("buildPack", Object.class, String.class, Path.class, Object.class, String.class, String.class, String.class),
				new Call("addSource", void.class, Object.class, List.class, String.class))));
		// Renaming, in a world's saved pack lists, the NeoForge carrier's pack id an earlier install wrote (D43;
		// v0.3.1-beta2 or older, or a 0.4.0-dev build that still had MinecraftForge). Called from the head of
		// MinecraftServer.configurePackRepository with its WorldDataConfiguration, a game type no JDK type stands for;
		// the rule itself is boot-side (KernelDataPacks.migrateCarrierIds).
		CLASSES.put("net.forbric.kernel.runtime.KernelCarrierPackIds", new Entry(Origin.COMPILED, List.of()));
		// The "Mod List" section of a crash report, from the kernel's catalogue when NeoForge's own (it lists ModList.modFiles,
		// which the kernel leaves empty) names no mod. Called only from the end of ModList's supplier, whose String no JDK
		// type stands for the owner of; see ModListCrashReportInjector.
		CLASSES.put("net.forbric.kernel.runtime.KernelModListCrashReport", new Entry(Origin.COMPILED, List.of()));
		// Serving an ecosystem jar's assets/ to the CLIENT resource repository: every Pack, the visible parent
		// that lets a player's own pack sit above mod textures, the overlay count and the RepositorySource. The
		// policy stays boot-side in KernelClientPacks. See KernelClientPackSource.
		CLASSES.put("net.forbric.kernel.runtime.KernelClientPackSource", new Entry(Origin.COMPILED, List.of(
				new Call("buildPack", Object.class, String.class, Path.class, boolean.class, boolean.class),
				new Call("buildStandalonePack", Object.class, String.class, Path.class, String.class, String.class),
				new Call("buildParentPack", Object.class, String.class, List.class),
				new Call("withOverlays", int.class, List.class),
				new Call("addSource", void.class, Object.class, List.class, String.class))));
		// The registry repairs the kernel makes once its registration window closes. WHEN each runs is
		// hand-ordered in KernelLifecycle.closeRegistrationWindow and stays there; only what each DOES is here.
		// See KernelRegistryContent.
		CLASSES.put("net.forbric.kernel.runtime.KernelRegistryContent", new Entry(Origin.COMPILED, List.of(
				new Call("initialiseBlockStateCaches", int.class),
				new Call("initialiseBlockInfoCaches", boolean.class),
				new Call("sortCreativeTabs", void.class),
				new Call("startCreativeTabProbe", void.class),
				new Call("linkBlockItems", int.class),
				new Call("logRegisteredContent", void.class))));
		// Loading NeoForge's configs: the early pass and the late pass that catches what it could not have seen.
		// WHICH types each covers stays boot-side, where lateConfigTypes has a test. See KernelConfigLoad.
		// Key mappings a mod registered on a bus that is not in ModList, so the one fan-out from Options.<init>
		// never reached it. See KernelForeignShimKeys and KernelForeignShimContext.
		CLASSES.put("net.forbric.kernel.runtime.KernelForeignShimKeys", new Entry(Origin.COMPILED, List.of(
				new Call("deliver", int.class, java.util.Collection.class))));
		CLASSES.put("net.forbric.kernel.runtime.KernelForeignShimRegistries", new Entry(Origin.COMPILED, List.of(
				new Call("wrapBus", Object.class, Object.class))));
		CLASSES.put("net.forbric.kernel.runtime.KernelConfigLoad", new Entry(Origin.COMPILED, List.of(
				new Call("loadEarly", void.class, List.class),
				new Call("openLate", List.class, List.class))));
		// Called by game bytecode; its signatures name Minecraft client types, not boot-side seam types.
		CLASSES.put("net.forbric.kernel.runtime.KernelCompatibilityPrompts", new Entry(Origin.COMPILED, List.of()));
		CLASSES.put("net.forbric.kernel.runtime.soak.ClientSoakController", new Entry(Origin.COMPILED,
				List.of(new Call("onTick", void.class, Object.class))));
		CLASSES.put(KernelTransferInterop.BRIDGE, new Entry(Origin.COMPILED, List.of(new Call("install", void.class))));
		CLASSES.put(KernelTransferInterop.ISSUES, new Entry(Origin.COMPILED,
				List.of(new Call("setReporter", void.class, java.util.function.Consumer.class))));
		// Only required, loaded and verified when Team Reborn Energy is installed: its signatures stay free of Reborn
		// types, but its body is the one place that links against them.
		CLASSES.put(KernelTransferInterop.ENERGY, new Entry(Origin.COMPILED, List.of(new Call("install", void.class),
				new Call("installItems", void.class))));
		// Item-held stores; also called by NeoForge's ItemCapability bytecode (TransferItemCapabilityFallback).
		CLASSES.put(KernelTransferInterop.ITEMS, new Entry(Origin.COMPILED, List.of(new Call("install", void.class))));
		// Called by NeoForge's HopperBlockEntity's bytecode (HopperFabricStorageInjector); required whenever
		// fabric-transfer-api and NeoForge's hopper are both present, with or without the bridge.
		CLASSES.put(KernelTransferInterop.HOPPER, new Entry(Origin.COMPILED, List.of()));
		CLASSES.put(KernelTransferInterop.TRANSACTIONS, new Entry(Origin.COMPILED, List.of(
				new Call("beforeOpen", void.class), new Call("beforeClose", void.class, Object.class, boolean.class),
				new Call("afterClose", void.class, Object.class, Throwable.class),
				new Call("fabricFinal", void.class, Object.class, Object.class), new Call("neoFinal", void.class, Object.class))));
		// The loot-table chain (NeoForge, then Fabric) is routed to by LootTableEventBridgeInjector and named by nothing else.
		CLASSES.put("net.forbric.kernel.runtime.KernelLootBridge", new Entry(Origin.COMPILED, List.of()));
		CLASSES.put("net.forbric.kernel.runtime.KernelLootModifiers", new Entry(Origin.COMPILED, List.of()));
		// NeoForge's own datapack registries read through it (NeoPlatformRegistryViewInjector), and the loot-modifier scan.
		CLASSES.put("net.forbric.kernel.runtime.KernelEcosystemDataView", new Entry(Origin.COMPILED, List.of()));
		CLASSES.put("net.forbric.kernel.runtime.KernelFeatureFlags", new Entry(Origin.COMPILED, List.of()));
		CLASSES.put("net.forbric.kernel.runtime.KernelSnippets", new Entry(Origin.COMPILED, List.of()));
		CLASSES.put("net.forbric.kernel.runtime.KernelWidenedFields", new Entry(Origin.COMPILED, List.of()));
		// The NeoForge setup phases: NeoForge dispatches on a per-mod IEventBus. See KernelNeoSetup.
		CLASSES.put("net.forbric.kernel.runtime.KernelNeoSetup", new Entry(Origin.COMPILED, List.of(
				new Call("firePhase", int.class, Map.class, net.forbric.api.ForeignType.class, String.class),
				new Call("newConstructQueue", Object.class),
				new Call("postConstructEvent", void.class, Object.class, Object.class),
				new Call("drainConstructQueue", void.class, Object.class))));
		// The client's end of a mod-loading stop after the registry phase: ClientModLoader.finish's handler. See
		// KernelNeoClientStop and KernelLifecycle.onNeoClientSetup.
		CLASSES.put("net.forbric.kernel.runtime.KernelNeoClientStop", new Entry(Origin.COMPILED, List.of(
				new Call("asClientModLoaderFinishDoes", void.class, Throwable.class))));
		// NeoForge's registry phase: NewRegistryEvent on the mods' buses. RegisterEvent is posted by NeoForge's own
		// GameData.postRegisterEvents (RegisterEventsSeam); which buses stay boot-side, as does the unfreeze/freeze
		// window it all runs inside. See KernelNeoRegistries.
		CLASSES.put("net.forbric.kernel.runtime.KernelNeoRegistries", new Entry(Origin.COMPILED, List.of(
				new Call("postNewRegistryEvent", int.class, List.class))));
		// Materialises the kernel's own annotation scan into NeoForge's ModFileScanData. The scan itself is
		// boot-side bytecode work; only this last step needs game types. See ModFileScanner.
		CLASSES.put("net.forbric.kernel.runtime.KernelScanData", new Entry(Origin.COMPILED, List.of(
				new Call("build", Object.class, List.class, List.class))));
		// A Fabric mod's creative tabs placed by the Fabric pager's rule in NeoForge's order; CreativeTabOrderInjector calls place.
		CLASSES.put("net.forbric.kernel.runtime.KernelCreativeTabOrder", new Entry(Origin.COMPILED, List.of()));
		// fabric-content-registries' fuel events on NeoForge's fuel builder; FabricFuelValuesInjector calls apply.
		CLASSES.put("net.forbric.kernel.runtime.KernelFabricFuel", new Entry(Origin.COMPILED, List.of()));
		// Fabric's fluid models for NeoForge's completeness check; FabricFluidModelsInjector calls hasModel.
		CLASSES.put("net.forbric.kernel.runtime.KernelFabricFluidModels", new Entry(Origin.COMPILED, List.of()));
		// Vanilla's compostables map behind NeoForge's data map: NeoForge's ComposterBlock's bootStrap records vanilla's
		// own entries and its four composter sites ask the rest; WorkAtComposter's initialiser records vanilla's villager
		// list and its data-map ask lets a mod's additions through (CompostablesFallbackInjector); no boot-side call.
		CLASSES.put("net.forbric.kernel.runtime.KernelCompostables", new Entry(Origin.COMPILED, List.of()));
		// NeoForge's item tooltip appenders, built once from postRegisterEvents' own tail step (RegisterEventsSeam); also the
		// per-container delivery NeoTooltipAppendersInjector sends ItemTooltipHandler.init's event through.
		CLASSES.put("net.forbric.kernel.runtime.KernelNeoTooltips", new Entry(Origin.COMPILED, List.of(
				new Call("init", void.class))));
		// NeoForge's recipe-sync payload without the recipes their own serializer cannot encode; CommonHooks.sendRecipes.
		CLASSES.put("net.forbric.kernel.runtime.KernelRecipeSync", new Entry(Origin.COMPILED, List.of()));
		// Vanilla's plain picture-in-picture map. NeoForge's GuiRenderer's constructor and close() call these
		// directly, so a renamed entry point here is a NoSuchMethodError inside the game's own constructor. putRenderers
		// takes Guava's ImmutableMap.Builder as an Object for exactly this list: a game-side type this boot class cannot name.
		CLASSES.put("net.forbric.kernel.runtime.KernelForgePipRenderers", new Entry(Origin.COMPILED, List.of(
				new Call("putRenderers", void.class, Object.class, List.class),
				new Call("poolRegistrations", List.class, List.class),
				new Call("close", void.class, java.util.Map.class))));
		// The kernel's own server duties (KernelServerDutiesInstaller): the game instance, the server-started work, the
		// experience relay; and the
		// compatibility tick, an ASM owner the tick return seam calls (ServerCompatibilityTickInjector).
		CLASSES.put("net.forbric.kernel.runtime.KernelServerDuties", new Entry(Origin.COMPILED, List.of(
				new Call("onCompatibilityTick", void.class, Object.class),
				new Call("installGameInstance", void.class, Object.class),
				new Call("installStartedDuties", void.class, Object.class),
				new Call("installExperienceRelay", void.class, Object.class))));
		// The unified Mods screen. Named by ModsButtonRedirector as an ASM internal name rather than called — the seam
		// is the class existing and carrying a (Screen) constructor, and a missing runtime jar would otherwise surface
		// as a NoClassDefFoundError the moment a player opens the pause menu. Its two calls are the client smoke's.
		CLASSES.put("net.forbric.kernel.runtime.KernelModListScreen", new Entry(Origin.COMPILED, List.of(
				// Read back by the client smoke's mods-screen check: frames drawn and rows built.
				new Call("framesDrawn", int.class),
				new Call("rowsBuilt", int.class))));
		// The three config-screen registries behind that screen's Config button. Called by the client smoke,
		// which is the only thing that can prove a screen belonging to another mod actually opens.
		CLASSES.put("net.forbric.kernel.runtime.KernelModConfigScreens", new Entry(Origin.COMPILED, List.of(
				new Call("summary", String.class),
				new Call("firstWithConfig", net.forbric.api.ModCatalog.Entry.class, String.class),
				new Call("openById", Object.class, String.class, Object.class),
				// The client smoke's config walk asks it of every row the Mods screen's list widget holds.
				new Call("has", boolean.class, net.forbric.kernel.ui.ModListRows.Row.class))));
		// The kernel's own "modmenu" entrypoint, which the fabricloader built-in declares on a client
		// (KernelFabricEcosystem.loaderEntrypoints); Mod Menu constructs it, nothing calls it by name. PACKED: it
		// implements Mod Menu's API, which exists only when Mod Menu or the kernel's stand-in does.
		CLASSES.put("net.forbric.kernel.runtime.modmenu.KernelModMenuPlugin", new Entry(Origin.PACKED, List.of()));
		// The ABI shim's landing site: ForgeConfigAPIPort's registrations, re-aimed at the real ConfigTracker.
		// Named by ConfigApiAbiInjector as generated bytecode, so it needs an entry here to stay honest.
		CLASSES.put("net.forbric.kernel.runtime.KernelConfigApiBridge", new Entry(Origin.COMPILED, List.of()));
		// ParticleResources carries two same-named `providers` fields — vanilla's int-keyed one (VanillaMemberTwinInjector's
		// twin) and NeoForge's Identifier-keyed one — and only NeoForge's is written. This turns the other into a live
		// view of it, because fabric-api reads that field DIRECTLY.
		CLASSES.put("net.forbric.kernel.runtime.KernelParticleProviders", new Entry(Origin.COMPILED, List.of(
				new Call("intKeyedView", Object.class, java.util.Map.class),
				// Asked at the head of fabric-registry-sync's Int2ObjectMapTracker.register (ParticleViewTrackerInjector):
				// the view's int keys follow the registry by construction, so its remap tracker is not attached.
				new Call("followsTheRegistry", boolean.class, Object.class, String.class))));
		// NeoForge re-types KeyMapping's vanilla MAP to its own KeyMappingLookup and keeps neither
		// vanilla's descriptor nor a value for it; a mod reading it as a Map died. The transformer adds the field back
		// and this is its value: a view of vanilla's ALL by key.
		CLASSES.put("net.forbric.kernel.runtime.KernelKeyMappingMap", new Entry(Origin.COMPILED, List.of(
				new Call("vanillaView", Object.class, java.util.Map.class))));
		// NeoForge worldgen the kernel drives itself: its biome/structure modifier pass, guarded, and the monster-room
		// mob pick, which draws vanilla's while NeoForge's data map is its default. Its two entry points are called from
		// REWRITTEN CALL SITES, so their descriptors are the ones the base and the carrier already had — game types, not
		// the JDK types this registry's own seams use. Listed with no calls for that reason, as KernelConfigApiBridge is.
		CLASSES.put("net.forbric.kernel.runtime.KernelNeoWorldgen", new Entry(Origin.COMPILED, List.of()));
		// ChunkGenerator.refreshFeaturesPerStep's body when a Fabric mod replaced the feature list NeoForge casts to its Lazy;
		// called from the instruction FeaturesPerStepRefreshInjector writes there, with that method's game-typed descriptor.
		CLASSES.put("net.forbric.kernel.runtime.KernelFeaturesPerStep", new Entry(Origin.COMPILED, List.of()));
		// Called from the position check SpawnPositionCallsInjector writes into BaseSpawner.serverTick.
		CLASSES.put("net.forbric.kernel.runtime.KernelSpawnPosition", new Entry(Origin.COMPILED, List.of()));
		// NeoForge's coremods, done after Mixin (NativeCoremodParity) and before it (BiomeInfoRebaseInjector): the helper
		// they route to.
		CLASSES.put("net.forbric.kernel.runtime.KernelBiomeView", new Entry(Origin.COMPILED, List.of()));
		CLASSES.put("net.forbric.kernel.runtime.KernelNeoDataMapWatch", new Entry(Origin.COMPILED, List.of(
				new Call("installDataMapWatch", void.class, Object.class))));
		// NeoForge's condition evaluator runs over every datapack element from every pack in the base, so
		// a Fabric mod's own condition id failed the whole registry load. This wraps ICondition.CODEC; the call
		// site is an inserted instruction in that class's <clinit>, in Codec, which no JDK type can stand for.
		CLASSES.put("net.forbric.kernel.runtime.KernelNeoConditions", new Entry(Origin.COMPILED, List.of()));
		// Which pack the data file being decoded came from, so that leniency applies to a Fabric mod's pack only (D69);
		// called from the instruction the compat transformer puts at the head of Resource.open().
		CLASSES.put("net.forbric.kernel.runtime.KernelConditionSources", new Entry(Origin.COMPILED, List.of()));
		// A Fabric mod's PoiTypes.registerBlockStates on the states NeoForge's PoiType add-callback already mapped to the same
		// type; called by the instruction the compat transformer puts at the head of that method. And the PoI table NeoForge's
		// own writers (the callback, PoiTypeExtender) write when a mod replaced PoiTypes.TYPE_BY_STATE; called after each
		// read of NeoForge's map there.
		CLASSES.put("net.forbric.kernel.runtime.KernelPoiStates", new Entry(Origin.COMPILED, List.of(
				new Call("beforeRegisterBlockStates", void.class, java.util.Map.class, Object.class, java.util.Set.class),
				new Call("liveTable", java.util.Map.class, java.util.Map.class))));
		// The reordering Operation a wrapped @WrapOperation handler receives; called from the outer handler
		// MixinWrapOperationShim writes into a guest mixin, so there is no boot-side entry point.
		CLASSES.put("net.forbric.kernel.runtime.KernelWrapOperations", new Entry(Origin.COMPILED, List.of()));
		// Which implementation a virtual call selects for a receiver; asked by the redirect handlers CarrierDefaultChains
		// writes into a guest mixin, so the inherited implementation runs with the mod's handler only where it is inherited.
		CLASSES.put("net.forbric.kernel.runtime.KernelDispatch", new Entry(Origin.COMPILED, List.of()));
		// The vanilla-shaped Operation a Fabric shears wrap is handed at the carrier's canPerformAction; called from the
		// outer handler MixinShearsRelay writes into the guest mixin.
		CLASSES.put("net.forbric.kernel.runtime.KernelShears", new Entry(Origin.COMPILED, List.of()));
		// Vanilla's is() and NeoForge's shearing entry for a Fabric shears wrap of a sheep's or snow golem's mobInteract;
		// called from the HEAD inject MixinShearsRelay writes into the guest mixin.
		CLASSES.put("net.forbric.kernel.runtime.KernelMobShears", new Entry(Origin.COMPILED, List.of()));
		// Whether vanilla's shouldSpreadLiquid reaches its lava-meets-water reaction for a cell; asked by the neighbour-change
		// wrap MixinFluidReactionAdapter writes into a guest mixin of LiquidBlock.
		CLASSES.put("net.forbric.kernel.runtime.KernelFluidReactions", new Entry(Origin.COMPILED, List.of()));
		// Which of the chained neighbour-change wraps MixinFluidReactionAdapter writes into the Fabric mixins of LiquidBlock
		// asks vanilla's shouldSpreadLiquid again: the outermost, alone.
		CLASSES.put("net.forbric.kernel.runtime.KernelFluidReplay", new Entry(Origin.COMPILED, List.of()));
		// The vanilla-shaped player and Operation a Fabric damage wrap is handed at NeoForge's LivingEntity overload of
		// ItemStack.hurtAndBreak; called from the outer handler FabricItemDamageMixinAdapter writes into the guest mixin.
		CLASSES.put("net.forbric.kernel.runtime.KernelItemDamage", new Entry(Origin.COMPILED, List.of()));
		// Asked by Fluid.getFluidType() (ForeignFluidTypeInjector) before NeoForge's throwing lookup, and by
		// EntityFluidInteraction.getFluidTypeByTag before its throw (FabricFluidBehaviorInjector).
		CLASSES.put("net.forbric.kernel.runtime.KernelFluidTypes", new Entry(Origin.COMPILED, List.of()));
		CLASSES.put("net.forbric.kernel.runtime.KernelFabricTagViews", new Entry(Origin.COMPILED, List.of()));
		CLASSES.put("net.forbric.kernel.runtime.KernelTagFacadeSources", new Entry(Origin.COMPILED, List.of()));
		// Asked by NeoForge's breathing hook where it would hold the air of a body that breathes in its fluid (VanillaAirRefillInjector),
		// and by the cross-host predicate island's protected decision: the refill vanilla gives there.
		CLASSES.put("net.forbric.kernel.runtime.KernelAirRefill", new Entry(Origin.COMPILED, List.of()));
		// Asked by NeoForge's block-drops hook (NativeDropXpInjector): the dropXp a block's own spawnAfterBreak is handed, and
		// whether the drops event keeps the experience it starts from. Inserted calls, so the methods are the seam.
		CLASSES.put("net.forbric.kernel.runtime.KernelDropExperience", new Entry(Origin.COMPILED, List.of(
				new Call("dropXp", boolean.class, Object.class),
				new Call("startingExperience", void.class, Object.class))));
		CLASSES.put("net.forbric.kernel.runtime.KernelFluidPredicateSeams", new Entry(Origin.COMPILED, List.of()));
		// A class that reads [modproperties] out of a Forge-family ModList calls these instead of that ModList
		// (DeclarationReaderModListInjector). Rewritten calls with the family's own ModList/IModInfo descriptors.
		CLASSES.put("net.forbric.kernel.runtime.KernelDeclarationReaders", new Entry(Origin.COMPILED, List.of()));
		CLASSES.put("net.forbric.kernel.runtime.KernelSharedPredicateScopes", new Entry(Origin.COMPILED, List.of()));
		CLASSES.put("net.forbric.kernel.runtime.KernelFluidPredicateIslands", new Entry(Origin.COMPILED, List.of()));
		CLASSES.put("net.forbric.kernel.runtime.KernelSourceDecodeScopes", new Entry(Origin.COMPILED, List.of()));
		// The vanilla damage reads VanillaDamageReadInjector routes through it (vanillaRead / absorbedRead).
		CLASSES.put("net.forbric.kernel.runtime.KernelLivingDamage", new Entry(Origin.COMPILED, List.of()));
		// NeoForge's CustomPacketPayload.codec calls through(), and vanilla's asks protocol()/flow(): every payload codec
		// is built through vanilla's overload again (PayloadCodecFunnelInjector). Inserted calls, game-typed descriptors.
		CLASSES.put("net.forbric.kernel.runtime.KernelPayloadCodecs", new Entry(Origin.COMPILED, List.of()));
		// FabricCreativeModeInventoryScreen answered from NeoForge's pager: the bodies CreativePagerBridgeInjector gives
		// the creative screen call the first, and the screen implements the second. Descriptors name game types only.
		CLASSES.put("net.forbric.kernel.runtime.KernelCreativePager", new Entry(Origin.COMPILED, List.of()));
		CLASSES.put("net.forbric.kernel.runtime.KernelCreativePagerScreen", new Entry(Origin.COMPILED, List.of()));
		// NeoForge refuses to NAME a client reload listener a mixin added, and throws inside Minecraft.<init>.
		// Called from a REWRITTEN CALL SITE, so it carries that site's game-typed descriptor.
		CLASSES.put("net.forbric.kernel.runtime.KernelClientReloadNames", new Entry(Origin.COMPILED, List.of()));
		CLASSES.put("net.forbric.kernel.runtime.KernelServerReloadNames", new Entry(Origin.COMPILED, List.of()));
		CLASSES.put("net.forbric.kernel.runtime.KernelBlockSoundQuery", new Entry(Origin.COMPILED, List.of()));
		CLASSES.put("net.forbric.kernel.runtime.KernelBlockSoundPlayback", new Entry(Origin.COMPILED, List.of()));
		CLASSES.put("net.forbric.kernel.runtime.KernelHudContextQuery", new Entry(Origin.COMPILED, List.of()));
		// A write to a frozen built-in registry before Fabric's registry freeze point (FabricRegistryWindow), asked from
		// MappedRegistry.validateWrite; its descriptor names only Object.
		CLASSES.put("net.forbric.kernel.runtime.KernelFabricRegistryWindow", new Entry(Origin.COMPILED, List.of()));
		// fabric-api's own two mixins for fabric:load_conditions cannot apply on NeoForge's base, so nothing
		// evaluated them. Wrapped into ConditionalOps' one codec factory by an inserted instruction, in Codec,
		// which no JDK type can stand for.
		CLASSES.put("net.forbric.kernel.runtime.KernelFabricConditions", new Entry(Origin.COMPILED, List.of()));
		// NeoForge's model deserializer throws on a loader it did not register and never reads fabric:type. Called
		// from an inserted instruction ahead of its dispatch, with the JsonObject and context NeoForge holds there.
		CLASSES.put("net.forbric.kernel.runtime.KernelModelFormats", new Entry(Origin.COMPILED, List.of()));
		// fabric-model-loading replaces NeoForge's block-state codecs outright; FabricBlockStateCodecMixinAdapter makes
		// its two redirect handlers keep NeoForge's and call this with both. Codec-typed, from guest mixin code.
		CLASSES.put("net.forbric.kernel.runtime.KernelBlockStateModelFormats", new Entry(Origin.COMPILED, List.of()));
		// Between a NeoForge mod's getContextClassLoader() and its cast to FML's TransformingClassLoader
		// (FmlContextLoaderRewriter): LibJF's ASM layer reaches the Mixin weaver through what it returns.
		CLASSES.put("net.forbric.kernel.runtime.KernelFmlTransformerView", new Entry(Origin.COMPILED, List.of(
				new Call("contextLoader", ClassLoader.class, ClassLoader.class))));
		// Generated class family: the closed source group derives the suffix from its executable body digest.
		// LootSourceCallbacks offers the actual bytes; LootSourceContracts checks every final helper method.
		CLASSES.put("net.forbric.kernel.runtime.generated.LootCallbacks$", new Entry(Origin.GENERATED, List.of()));
	}

	private KernelRuntimeClasses() {
	}

	/** Every registered game-side class, mapped to how it is delivered. */
	public static Map<String, Origin> all() {
		Map<String, Origin> out = new LinkedHashMap<>();
		CLASSES.forEach((name, entry) -> out.put(name, entry.origin()));
		return Map.copyOf(out);
	}

	/** The names that must be present in an owned jar for this kernel to be complete. */
	public static List<String> compiled() {
		return CLASSES.entrySet().stream()
				.filter(e -> e.getValue().origin() == Origin.COMPILED)
				.filter(e -> !KernelTransferInterop.ownsOptionalRuntime(e.getKey())
						|| KernelTransferInterop.optionalRuntimeActive(e.getKey()))
				.map(Map.Entry::getKey)
				.toList();
	}

	/** The names that must be packed in an owned jar but are never loaded by {@link #verify}: see {@link Origin#PACKED}. */
	public static List<String> packed() {
		return CLASSES.entrySet().stream().filter(e -> e.getValue().origin() == Origin.PACKED).map(Map.Entry::getKey).toList();
	}

	/** The calls the boot side makes on {@code binaryName}; empty if it is not registered. */
	public static List<Call> callsOn(String binaryName) {
		Entry entry = CLASSES.get(binaryName);
		return entry == null ? List.of() : entry.calls();
	}

	/**
	 * Loads every {@link Origin#COMPILED} class through {@code loader} and resolves every method the boot side
	 * calls on it.
	 *
	 * <p>A real load, not a resource probe, because the two failures worth separating are only distinguishable
	 * that way: a class that is in no owned jar means the boot jar was built without staged artifacts, and a class
	 * that IS there but does not define means the pipeline carrying it broke. Those have different fixes, so they
	 * get different messages. A third, outside the kernel: a class that defines but whose method signatures name a
	 * game type this launch does not have. That is the game jars' fault, not the build's, and it is reported, not
	 * thrown -- {@link LaunchInputCheck} should have stopped such a launch already, and this must not be the place it
	 * dies if it did not.
	 *
	 * <p>Runs after the transform chain and Mixin are installed, so these classes take exactly the path every game
	 * class takes. Nothing targets them, but a self-check that skipped the pipeline would not be checking the
	 * thing that can break. And after the Fabric {@code preLaunch} entrypoints: resolving the signatures defines the
	 * game types they name, and a mixin config a mod registers from {@code preLaunch} must still find its targets
	 * undefined.
	 *
	 * <p>{@code initialize = false}: proving the class links is the point; running its static initialiser at boot
	 * is not, and for a class that one day holds game state it would be actively wrong.
	 *
	 * @return true if the whole seam is present and callable
	 */
	public static boolean verify(ForbricClassLoader loader) {
		List<String> names = compiled();
		int ok = 0;

		for (String name : names) {
			Class<?> c;
			try {
				c = Class.forName(name, false, loader);
			} catch (ClassNotFoundException | LinkageError absent) {
				boolean packed = loader.findResource(name.replace('.', '/') + ".class") != null;
				Caught.error(absent, packed
						? "[Forbric/Runtime] the kernel's own game-side class %s is present in an owned jar but would "
								+ "not define"
						: "[Forbric/Runtime] the kernel's own game-side class %s is in no owned jar. "
								+ "This boot jar was built without the staged game artifacts, so "
								+ "forbric-kernel-runtime.jar was never packed into it, and everything needing a "
								+ "game-side kernel class will fail to link far from here. Fix: put the staged jars "
								+ "in ../forbric-loader/run/ and rebuild with ./gradlew jar", name);
				continue;
			}

			List<String> broken;
			try {
				broken = unresolvable(c, callsOn(name));
			} catch (LinkageError unlinkable) {
				// Loading with initialize=false resolves nothing, so a class whose method signatures name a game type
				// that is not there loads fine and fails HERE: getMethod resolves the parameter and return types of
				// every public method the class declares, not only the one asked for. Issue #13's runtime jars held
				// no NeoForge, and this NoClassDefFoundError was the whole boot's last word -- on stderr, outside
				// latest.log -- because only NoSuchMethodException was caught.
				Caught.error(unlinkable, "[Forbric/Runtime] the kernel's own game-side class %s is there, but a game type its "
						+ "methods name cannot be loaded: %s. The kernel was built against a game that has it, so the "
						+ "game jars this launch was given (--gameJar / --runtimeJar) are incomplete or from another "
						+ "build. Players: run the Forbric installer again with \"Built artifacts\" left empty; "
						+ "developers: python3 tools/dev.py prepare", name, String.valueOf(unlinkable));
				continue;
			}
			if (!broken.isEmpty()) {
				ForbricLog.error("[Forbric/Runtime] %s is there but the boot side calls methods it does not have: "
						+ "%s. Boot-side call sites name these as strings, so this is not a compile error on "
						+ "either side — it would have surfaced inside mod construction instead",
						name, String.join(", ", broken));
				continue;
			}

			// No check that c.getClassLoader() == loader. It would read well and it can never fail: this package
			// is pinned ALWAYS_GAME, so loadClass routes it to defineGameClass, which either defines it here or
			// throws — there is no path on which it comes back from somewhere else. The invariant that CAN break
			// is the pin itself, and that is a pure function of DelegationPolicy, asserted in
			// KernelRuntimeClassesTest where it can actually be made to fail.
			ok++;
		}

		boolean allPacked = true;
		for (String name : packed()) {
			if (loader.findResource(name.replace('.', '/') + ".class") != null) continue;
			allPacked = false;
			ForbricLog.error("[Forbric/Runtime] the kernel's own game-side class %s is in no owned jar. It is not loaded "
					+ "at boot (it implements a mod's API), so nothing else would notice until that mod asked for it. Fix: "
					+ "rebuild with ./gradlew jar on a machine with the staged game artifacts", name);
		}

		if (ok == names.size() && allPacked) {
			ForbricLog.info("[Forbric/Runtime] game-side kernel classes: %d/%d linked", ok, names.size());
			return true;
		}

		ForbricLog.error("[Forbric/Runtime] game-side kernel classes: %d/%d linked", ok, names.size());
		return false;
	}

	/** The calls {@code c} cannot satisfy, described the way a reader would need to fix them. */
	private static List<String> unresolvable(Class<?> c, List<Call> calls) {
		List<String> broken = new ArrayList<>();

		for (Call call : calls) {
			try {
				Method m = c.getMethod(call.name(), call.parameters());
				if (!call.returns().isAssignableFrom(m.getReturnType())) {
					broken.add(call.name() + " returns " + m.getReturnType().getSimpleName() + ", not "
							+ call.returns().getSimpleName());
				}
			} catch (NoSuchMethodException missing) {
				Caught.expected(missing);
				broken.add(call.name() + describe(call.parameters()));
			}
		}

		return broken;
	}

	private static String describe(Class<?>[] parameters) {
		List<String> names = new ArrayList<>();
		for (Class<?> p : parameters) names.add(p.getSimpleName());
		return "(" + String.join(", ", names) + ")";
	}
}
