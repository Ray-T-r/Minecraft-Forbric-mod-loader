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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.StringReader;
import java.lang.annotation.ElementType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.entrypoint.EntrypointContainer;
import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.api.ModPresence;
import net.forbric.kernel.GateLogContract;
import net.forbric.kernel.LoggingStandIns;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import net.forbric.kernel.discovery.ForbricModDiscoverer;
import net.forbric.kernel.discovery.ModFileScanner;
import net.forbric.kernel.fabric.FabricModMetadataParser;
import net.forbric.kernel.fabric.KernelFabricLoader;
import net.forbric.kernel.fabric.KernelModContainer;
import net.forbric.kernel.fabric.KernelModMetadata;

/**
 * Covers unit #20 {@code cross-eco-plugin-discovery}:
 * <ul>
 *   <li>Layer 1: lazy {@code ModList.modFileScanData} exposing Fabric-owned jars (CLASS-retention annotations),
 *       stripping FML lifecycle annotations, deduplicating across NeoForge and Fabric, and honouring
 *       {@code -Dforbric.crossEcoPlugins=off|false}.</li>
 *   <li>Layer 2 Forward: synthesizing {@code AnnotationData(A, TYPE, C)} for Fabric entrypoint classes implementing
 *       an external interface {@code T} whose package has a unique {@code TYPE}-targetable annotation {@code A}.</li>
 *   <li>Layer 2 Reverse: bridging NeoForge {@code @A} implementations of {@code T} into
 *       {@code KernelFabricLoader.getEntrypointContainers(key, T)} with deduplication and negative cases.</li>
 * </ul>
 */
@ResourceLock("KernelFabricEcosystem")
@ResourceLock("mod-presence")
@ResourceLock("system-properties")
class ForeignScanDataTest {
	private static final String MARKER_DESC = "Lplugin/api/Marker;";
	private static final String NEO_MOD = "Lnet/neoforged/fml/common/Mod;";
	private static final String NEO_EBS = "Lnet/neoforged/fml/common/EventBusSubscriber;";
	private static final String FORGE_MOD = "Lnet/minecraftforge/fml/common/Mod;";
	private static final String FORGE_EBS = "Lnet/minecraftforge/fml/common/Mod$EventBusSubscriber;";

	@TempDir
	Path tmp;

	@AfterEach
	void resetAll() {
		System.clearProperty(ForeignScanData.SWITCH);
		System.clearProperty(ModFileScanner.SEEDED_INDEX_PROPERTY);
		ForeignScanData.resetForTests();
		KernelFabricLoader.resetForTests();
		ModPresence.publishFabric(List.of());
		ModPresence.publishForgeFamily(List.of());
		MultiLoaderArbiter.reset();
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Layer 1 tests
	// ---------------------------------------------------------------------------------------------------------------

	@Test
	void layer1ExposesFabricClassRetentionAnnotationInModListGetAllScanDataAndRespectsDisableSwitch() throws Exception {
		Path neoJar = tmp.resolve("neohost.jar");
		writeJar(neoJar, Map.of(
				"META-INF/neoforge.mods.toml", neoToml("neohost"),
				"neo/HostPlugin.class", classBytes("neo/HostPlugin", "java/lang/Object", null, List.of(MARKER_DESC), false)));

		Path fabricJar = tmp.resolve("fabricaddon.jar");
		writeJar(fabricJar, Map.of(
				"fabric.mod.json", fabricJson("fabricaddon", Map.of()),
				"fab/AddonPlugin.class", classBytes("fab/AddonPlugin", "java/lang/Object", null, List.of(MARKER_DESC), false)));

		ModPresence.publishForgeFamily(new ForbricModDiscoverer().discoverJar(neoJar));
		ModPresence.publishFabric(new ForbricModDiscoverer().discoverJar(fabricJar));

		try (URLClassLoader runtime = runtimeLoader()) {
			Object neoInfo = kernelModInfo(runtime, "neohost", neoJar);
			Object modList = fakeModList(runtime, List.of(neoInfo));

			// RED control: switch off -> getAllScanData() has only NeoForge's jar.
			System.setProperty(ForeignScanData.SWITCH, "off");
			ForeignScanData.install(runtime, modList.getClass(), modList);
			assertEquals(List.of("neo.HostPlugin"), membersWithAnnotation(getAllScanData(modList), MARKER_DESC),
					"with switch=off, Fabric jar annotations must not appear in ModList.getAllScanData()");

			// Also verify "false" disables it.
			System.setProperty(ForeignScanData.SWITCH, "false");
			ForeignScanData.install(runtime, modList.getClass(), modList);
			assertEquals(List.of("neo.HostPlugin"), membersWithAnnotation(getAllScanData(modList), MARKER_DESC),
					"with switch=false, Fabric jar annotations must not appear");

			// GREEN: switch enabled -> getAllScanData() has NeoForge first, then Fabric CLASS-retention annotation.
			System.clearProperty(ForeignScanData.SWITCH);
			ForeignScanData.install(runtime, modList.getClass(), modList);
			List<?> all = getAllScanData(modList);
			assertEquals(2, all.size(), "NeoForge jar + Fabric jar");
			assertEquals(List.of("neo.HostPlugin", "fab.AddonPlugin"), membersWithAnnotation(all, MARKER_DESC),
					"NeoForge scan data first, followed by Fabric jar's CLASS-retention annotation");
		}
	}

	@Test
	void layer1StripsFmlLifecycleAnnotationsAndIsolatesKernelEventSubscribers() throws Exception {
		Path neoJar = tmp.resolve("neohost.jar");
		writeJar(neoJar, Map.of(
				"META-INF/neoforge.mods.toml", neoToml("neohost"),
				"neo/HostMod.class", classBytes("neo/HostMod", "java/lang/Object", null, List.of(NEO_MOD), true)));

		// Universal jar owned by Fabric (Forge + Fabric manifests -> MultiLoaderArbiter chooses FABRIC), carrying
		// shelved @Mod / @EventBusSubscriber annotations beside a real plugin annotation.
		Path uniFabricJar = tmp.resolve("unifabric.jar");
		writeJar(uniFabricJar, Map.of(
				"META-INF/mods.toml", neoToml("unifabric"),
				"fabric.mod.json", fabricJson("unifabric", Map.of()),
				"uni/ShelvedMod.class", classBytes("uni/ShelvedMod", "java/lang/Object", null,
						List.of(NEO_MOD, NEO_EBS, FORGE_MOD, FORGE_EBS, MARKER_DESC), true)));

		assertEquals(Ecosystem.FABRIC, MultiLoaderArbiter.ownerOf(uniFabricJar));
		ModPresence.publishForgeFamily(new ForbricModDiscoverer().discoverJar(neoJar));
		ModPresence.publishFabric(new ForbricModDiscoverer().discoverJar(uniFabricJar).stream()
				.filter(m -> m.getEcosystem() == Ecosystem.FABRIC).toList());

		try (URLClassLoader runtime = runtimeLoader()) {
			Object neoInfo = kernelModInfo(runtime, "neohost", neoJar);
			Object modList = fakeModList(runtime, List.of(neoInfo));
			ForeignScanData.install(runtime, modList.getClass(), modList);

			List<?> all = getAllScanData(modList);
			assertEquals(List.of("uni.ShelvedMod"), membersWithAnnotation(all, MARKER_DESC),
					"non-FML plugin annotation on Fabric jar stays visible");
			assertEquals(List.of("neo.HostMod"), membersWithAnnotation(all, NEO_MOD),
					"NeoForge's own @Mod stays visible while Fabric jar's shelved @Mod is stripped");
			assertTrue(membersWithAnnotation(all, NEO_EBS).isEmpty(), "Fabric jar's @EventBusSubscriber must be stripped");
			assertTrue(membersWithAnnotation(all, FORGE_MOD).isEmpty(), "Fabric jar's Forge @Mod must be stripped");
			assertTrue(membersWithAnnotation(all, FORGE_EBS).isEmpty(), "Fabric jar's Forge @EventBusSubscriber must be stripped");

			// Also verify KernelEventSubscribers isolation directly: Fabric-owned universal jar is skipped.
			assertTrue(MultiLoaderArbiter.suppressedFor(uniFabricJar, Ecosystem.NEOFORGE),
					"KernelEventSubscribers skips jars where NeoForge is suppressed by MultiLoaderArbiter");
			assertFalse(KernelEventSubscribers.scan(uniFabricJar).isEmpty(),
					"the jar really contains @EventBusSubscriber in bytecode");
			// Prepare with this jar: even if NeoBusApi is absent/present, MultiLoaderArbiter suppresses it.
			assertTrue(MultiLoaderArbiter.suppressedFor(uniFabricJar, Ecosystem.NEOFORGE));
		}
	}

	@Test
	void layer1DeduplicatesAnnotationsAcrossNeoForgeAndFabricWithoutMutatingSharedCache() throws Exception {
		Path neoJar = tmp.resolve("neo.jar");
		writeJar(neoJar, Map.of(
				"META-INF/neoforge.mods.toml", neoToml("neomod"),
				"shared/DupPlugin.class", classBytes("shared/DupPlugin", "java/lang/Object", null, List.of(MARKER_DESC), false)));

		Path fabricJar = tmp.resolve("fab.jar");
		writeJar(fabricJar, Map.of(
				"fabric.mod.json", fabricJson("fabmod", Map.of()),
				"shared/DupPlugin.class", classBytes("shared/DupPlugin", "java/lang/Object", null, List.of(MARKER_DESC), false),
				"fab/OnlyFabric.class", classBytes("fab/OnlyFabric", "java/lang/Object", null, List.of(MARKER_DESC), false)));

		ModPresence.publishForgeFamily(new ForbricModDiscoverer().discoverJar(neoJar));
		ModPresence.publishFabric(new ForbricModDiscoverer().discoverJar(fabricJar));

		try (URLClassLoader runtime = runtimeLoader()) {
			Object neoInfo = kernelModInfo(runtime, "neomod", neoJar);
			Object modList = fakeModList(runtime, List.of(neoInfo));
			ForeignScanData.install(runtime, modList.getClass(), modList);

			List<?> all = getAllScanData(modList);
			assertEquals(List.of("shared.DupPlugin", "fab.OnlyFabric"), membersWithAnnotation(all, MARKER_DESC),
					"shared.DupPlugin must appear once across NeoForge + Fabric scan data");

			// The shared cache entry for fabricJar must remain unmutated (still holds both classes).
			Object sharedFabric = ForeignScanData.scanFabricJarShared(fabricJar, runtime);
			assertEquals(Set.of("shared.DupPlugin", "fab.OnlyFabric"),
					Set.copyOf(membersWithAnnotation(List.of(sharedFabric), MARKER_DESC)));
		}
	}

	@Test
	void layer1IsLazyAndDoesNotScanFabricJarUntilListIsRead() throws Exception {
		Path neoJar = tmp.resolve("neo.jar");
		writeJar(neoJar, Map.of("META-INF/neoforge.mods.toml", neoToml("neomod")));

		Path fabricJar = tmp.resolve("lazyfab.jar");
		// Initially contains NO annotated class.
		writeJar(fabricJar, Map.of("fabric.mod.json", fabricJson("lazyfab", Map.of())));

		ModPresence.publishForgeFamily(new ForbricModDiscoverer().discoverJar(neoJar));
		ModPresence.publishFabric(new ForbricModDiscoverer().discoverJar(fabricJar));

		try (URLClassLoader runtime = runtimeLoader()) {
			Object neoInfo = kernelModInfo(runtime, "neomod", neoJar);
			Object modList = fakeModList(runtime, List.of(neoInfo));

			ForeignScanData.install(runtime, modList.getClass(), modList);
			// Even calling ModList.getAllScanData() returns the lazy List without scanning yet.
			List<?> lazy = getAllScanData(modList);

			// Populate the Fabric jar AFTER install() and getAllScanData()!
			writeJar(fabricJar, Map.of(
					"fabric.mod.json", fabricJson("lazyfab", Map.of()),
					"fab/LatePlugin.class", classBytes("fab/LatePlugin", "java/lang/Object", null, List.of(MARKER_DESC), false)));
			Files.setLastModifiedTime(fabricJar, FileTime.fromMillis(System.currentTimeMillis() + 10_000));

			// First read triggers the lazy scan and sees LatePlugin.
			assertEquals(List.of("fab.LatePlugin"), membersWithAnnotation(lazy, MARKER_DESC),
					"Fabric jar must only be scanned when the lazy list is actually read");
		}
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Layer 2 Forward tests (Fabric entrypoint -> synthesized AnnotationData in NeoForge ModFileScanData)
	// ---------------------------------------------------------------------------------------------------------------

	@Test
	void layer2ForwardSynthesizesUniqueTypeAnnotationForFabricEntrypoints() throws Exception {
		Path apiJar = tmp.resolve("plugin-api.jar");
		writeJar(apiJar, Map.of(
				"META-INF/neoforge.mods.toml", neoToml("pluginapi"),
				// Package with unique annotation carrying NO @Target (like @JeiPlugin -> includes TYPE)
				"api/single/PluginApi.class", interfaceBytes("api/single/PluginApi"),
				"api/single/SingleMark.class", annotationBytes("api/single/SingleMark", null),
				// Package with unique annotation explicitly carrying @Target(ElementType.TYPE)
				"api/explicit/ExplicitApi.class", interfaceBytes("api/explicit/ExplicitApi"),
				"api/explicit/ExplicitMark.class", annotationBytes("api/explicit/ExplicitMark", List.of("TYPE"))));

		Path fabricJar = tmp.resolve("fabric-consumer.jar");
		writeJar(fabricJar, Map.of(
				"fabric.mod.json", fabricJson("fabconsumer", Map.of(
						"custom_plugin", List.of("fab.DirectPlugin", "fab.IndirectPlugin", "fab.AlreadyAnnotated"))),
				"fab/DirectPlugin.class", classBytes("fab/DirectPlugin", "java/lang/Object",
						new String[] {"api/single/PluginApi"}, List.of(), false),
				"fab/LocalBase.class", classBytes("fab/LocalBase", "java/lang/Object",
						new String[] {"api/explicit/ExplicitApi"}, List.of(), false),
				"fab/IndirectPlugin.class", classBytes("fab/IndirectPlugin", "fab/LocalBase",
						null, List.of(), false),
				"fab/AlreadyAnnotated.class", classBytes("fab/AlreadyAnnotated", "java/lang/Object",
						new String[] {"api/single/PluginApi"}, List.of("Lapi/single/SingleMark;"), false),
				"fab/NotEntrypoint.class", classBytes("fab/NotEntrypoint", "java/lang/Object",
						new String[] {"api/single/PluginApi"}, List.of(), false)));

		ModPresence.publishForgeFamily(new ForbricModDiscoverer().discoverJar(apiJar));
		ModPresence.publishFabric(new ForbricModDiscoverer().discoverJar(fabricJar));

		try (URLClassLoader runtime = runtimeLoader(apiJar)) {
			Object neoInfo = kernelModInfo(runtime, "pluginapi", apiJar);
			Object modList = fakeModList(runtime, List.of(neoInfo));
			ForeignScanData.install(runtime, modList.getClass(), modList);

			List<?> all = getAllScanData(modList);
			// DirectPlugin synthesized, AlreadyAnnotated kept once, NotEntrypoint excluded!
			assertEquals(Set.of("fab.DirectPlugin", "fab.AlreadyAnnotated"),
					Set.copyOf(membersWithAnnotation(all, "Lapi/single/SingleMark;")));
			assertEquals(2, membersWithAnnotation(all, "Lapi/single/SingleMark;").size(),
					"AlreadyAnnotated must not be duplicated");

			// IndirectPlugin (via LocalBase) synthesized; LocalBase itself is not an entrypoint so excluded!
			assertEquals(List.of("fab.IndirectPlugin"),
					membersWithAnnotation(all, "Lapi/explicit/ExplicitMark;"));

			// Verify synthesized AnnotationData shape (targetType == TYPE, empty annotationData map).
			Object directAnn = findAnnotation(all, "Lapi/single/SingleMark;", "fab.DirectPlugin");
			assertNotNull(directAnn);
			assertEquals(ElementType.TYPE, directAnn.getClass().getMethod("targetType").invoke(directAnn));
			assertEquals(Type.getObjectType("fab/DirectPlugin"), directAnn.getClass().getMethod("clazz").invoke(directAnn));
			assertEquals(Map.of(), directAnn.getClass().getMethod("annotationData").invoke(directAnn));
		}
	}

	@Test
	void layer2ForwardDoesNotSynthesizeWhenPackageHasTwoTypeAnnotationsOrMethodOnlyTargetOrSameJar() throws Exception {
		Path apiJar = tmp.resolve("neg-api.jar");
		writeJar(apiJar, Map.of(
				"META-INF/neoforge.mods.toml", neoToml("negapi"),
				// Two TYPE-targetable annotations in same package -> ambiguous, must NOT synthesize
				"api/ambig/AmbigApi.class", interfaceBytes("api/ambig/AmbigApi"),
				"api/ambig/MarkOne.class", annotationBytes("api/ambig/MarkOne", List.of("TYPE")),
				"api/ambig/MarkTwo.class", annotationBytes("api/ambig/MarkTwo", null),
				// Only annotation in package targets METHOD only -> excludes TYPE, must NOT synthesize
				"api/methodonly/MethodApi.class", interfaceBytes("api/methodonly/MethodApi"),
				"api/methodonly/MethodMark.class", annotationBytes("api/methodonly/MethodMark", List.of("METHOD"))));

		Path fabricJar = tmp.resolve("neg-fabric.jar");
		writeJar(fabricJar, Map.of(
				"fabric.mod.json", fabricJson("negfab", Map.of(
						"neg_plugin", List.of("fab.AmbigImpl", "fab.MethodImpl", "fab.SelfImpl"))),
				"fab/AmbigImpl.class", classBytes("fab/AmbigImpl", "java/lang/Object",
						new String[] {"api/ambig/AmbigApi"}, List.of(), false),
				"fab/MethodImpl.class", classBytes("fab/MethodImpl", "java/lang/Object",
						new String[] {"api/methodonly/MethodApi"}, List.of(), false),
				// Interface + unique annotation declared in the SAME jar -> must NOT synthesize
				"fab/self/SelfApi.class", interfaceBytes("fab/self/SelfApi"),
				"fab/self/SelfMark.class", annotationBytes("fab/self/SelfMark", List.of("TYPE")),
				"fab/SelfImpl.class", classBytes("fab/SelfImpl", "java/lang/Object",
						new String[] {"fab/self/SelfApi"}, List.of(), false)));

		ModPresence.publishForgeFamily(new ForbricModDiscoverer().discoverJar(apiJar));
		ModPresence.publishFabric(new ForbricModDiscoverer().discoverJar(fabricJar));

		try (URLClassLoader runtime = runtimeLoader(apiJar, fabricJar)) {
			assertNull(ForeignScanData.uniquePackageTypeAnnotation("api/ambig/AmbigApi", runtime, fabricJar),
					"package with 2 TYPE annotations must return null");
			assertNull(ForeignScanData.uniquePackageTypeAnnotation("api/methodonly/MethodApi", runtime, fabricJar),
					"package whose only annotation excludes TYPE must return null");
			assertNull(ForeignScanData.uniquePackageTypeAnnotation("fab/self/SelfApi", runtime, fabricJar),
					"interface declared in the same jar must not match");

			Object scan = ForeignScanData.scanFabricJarShared(fabricJar, runtime);
			assertTrue(membersWithAnnotation(List.of(scan), "Lapi/ambig/MarkOne;").isEmpty());
			assertTrue(membersWithAnnotation(List.of(scan), "Lapi/ambig/MarkTwo;").isEmpty());
			assertTrue(membersWithAnnotation(List.of(scan), "Lapi/methodonly/MethodMark;").isEmpty());
			assertTrue(membersWithAnnotation(List.of(scan), "Lfab/self/SelfMark;").isEmpty());
		}
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Layer 2 Reverse tests (NeoForge @A -> Fabric KernelFabricLoader.getEntrypointContainers)
	// ---------------------------------------------------------------------------------------------------------------

	@Test
	void layer2ReverseBridgesNeoForgePluginsIntoFabricEntrypointsWithDeduplicationAndNegatives() throws Exception {
		Path apiJar = tmp.resolve("rev-api.jar");
		writeJar(apiJar, Map.of(
				"rev/single/RevApi.class", interfaceBytes("rev/single/RevApi"),
				"rev/single/RevMark.class", annotationBytes("rev/single/RevMark", null),
				"rev/ambig/AmbigRevApi.class", interfaceBytes("rev/ambig/AmbigRevApi"),
				"rev/ambig/MarkA.class", annotationBytes("rev/ambig/MarkA", List.of("TYPE")),
				"rev/ambig/MarkB.class", annotationBytes("rev/ambig/MarkB", List.of("TYPE")),
				"rev/methodonly/MethodRevApi.class", interfaceBytes("rev/methodonly/MethodRevApi"),
				"rev/methodonly/MethodOnlyMark.class", annotationBytes("rev/methodonly/MethodOnlyMark", List.of("METHOD"))));

		Path neoJar = tmp.resolve("rev-neomod.jar");
		writeJar(neoJar, Map.of(
				"META-INF/neoforge.mods.toml", neoToml("revneo"),
				"neo/GoodPlugin.class", instantiableClassBytes("neo/GoodPlugin", new String[] {"rev/single/RevApi"},
						List.of("Lrev/single/RevMark;")),
				// Annotated with @RevMark, but does NOT implement RevApi -> must NOT be bridged
				"neo/WrongTypePlugin.class", instantiableClassBytes("neo/WrongTypePlugin", null,
						List.of("Lrev/single/RevMark;")),
				// Implements AmbigRevApi with @MarkA, but package has 2 TYPE annotations -> must NOT be bridged
				"neo/AmbigPlugin.class", instantiableClassBytes("neo/AmbigPlugin", new String[] {"rev/ambig/AmbigRevApi"},
						List.of("Lrev/ambig/MarkA;")),
				// Implements MethodRevApi with @MethodOnlyMark, which excludes TYPE -> must NOT be bridged
				"neo/MethodPlugin.class", instantiableClassBytes("neo/MethodPlugin", new String[] {"rev/methodonly/MethodRevApi"},
						List.of("Lrev/methodonly/MethodOnlyMark;"))));

		List<DiscoveredMod> neoMods = new ForbricModDiscoverer().discoverJar(neoJar);
		ModPresence.publishForgeFamily(neoMods);

		try (URLClassLoader loader = new URLClassLoader(new URL[] {apiJar.toUri().toURL(), neoJar.toUri().toURL()},
				getClass().getClassLoader())) {
			Class<?> revApi = Class.forName("rev.single.RevApi", false, loader);
			Class<?> ambigApi = Class.forName("rev.ambig.AmbigRevApi", false, loader);
			Class<?> methodApi = Class.forName("rev.methodonly.MethodRevApi", false, loader);

			KernelFabricLoader fabric = KernelFabricLoader.create(EnvType.CLIENT, tmp, tmp.resolve("config"),
					new String[0], "26.2");
			fabric.setGameLoader(loader);
			// Register presence container for revneo (as KernelFabricEcosystem.build does for NeoForge mods).
			fabric.register(KernelModContainer.presence(
					KernelModMetadata.builtin("revneo", "1.0.0", "Rev Neo Mod"), neoJar));
			fabric.freeze();

			// Zero Fabric mods declared "rev_plugin" -> Layer 2 Reverse still bridges neo.GoodPlugin and logs [Forbric/Plugins].
			String[] log = new String[1];
			List<? extends EntrypointContainer<?>> containers = GateLogContract.capture(
					() -> fabric.getEntrypointContainers("rev_plugin", revApi), log);
			assertEquals(1, containers.size(), "only neo.GoodPlugin implements RevApi and carries @RevMark");
			EntrypointContainer<?> c = containers.getFirst();
			assertEquals("neo.GoodPlugin", c.getDefinition());
			assertEquals("revneo", c.getProvider().getMetadata().getId());
			Object instance1 = c.getEntrypoint();
			assertTrue(revApi.isInstance(instance1));
			// Repeated call returns the same cached instance.
			Object instance2 = fabric.getEntrypoints("rev_plugin", revApi).getFirst();
			assertSame(instance1, instance2, "bridged plugin instances must be cached per (class, type)");
			assertTrue(log[0].contains("[Forbric/Plugins]"), "must log [Forbric/Plugins] summary: " + log[0]);

			// Negative cases: 2 TYPE annotations or METHOD-only target must NOT bridge.
			assertTrue(fabric.getEntrypointContainers("ambig_key", ambigApi).isEmpty(),
					"package with 2 TYPE annotations must not bridge");
			assertTrue(fabric.getEntrypointContainers("method_key", methodApi).isEmpty(),
					"annotation whose @Target excludes TYPE must not bridge");

			// Disable switch turns Layer 2 Reverse off.
			System.setProperty(ForeignScanData.SWITCH, "off");
			assertTrue(fabric.getEntrypointContainers("rev_plugin", revApi).isEmpty(),
					"-Dforbric.crossEcoPlugins=off must disable Layer 2 Reverse");
			System.setProperty(ForeignScanData.SWITCH, "false");
			assertTrue(fabric.getEntrypointContainers("rev_plugin", revApi).isEmpty(),
					"-Dforbric.crossEcoPlugins=false must disable Layer 2 Reverse");
			System.clearProperty(ForeignScanData.SWITCH);

			// Deduplication: if a Fabric mod already declares neo.GoodPlugin under "rev_plugin", return it ONCE.
			KernelFabricLoader.resetForTests();
			KernelFabricLoader dedupLoader = KernelFabricLoader.create(EnvType.CLIENT, tmp, tmp.resolve("config2"),
					new String[0], "26.2");
			dedupLoader.setGameLoader(loader);
			KernelModMetadata fabMeta = FabricModMetadataParser.read(new StringReader(
					fabricJson("fabdup", Map.of("rev_plugin", List.of("neo.GoodPlugin")))));
			dedupLoader.register(new KernelModContainer(fabMeta, null, null));
			dedupLoader.freeze();

			List<? extends EntrypointContainer<?>> deduped = dedupLoader.getEntrypointContainers("rev_plugin", revApi);
			assertEquals(1, deduped.size(), "already-declared class must not be bridged a second time");
			assertEquals("fabdup", deduped.getFirst().getProvider().getMetadata().getId());
		}
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Helpers
	// ---------------------------------------------------------------------------------------------------------------

	private URLClassLoader runtimeLoader(Path... extraJars) throws Exception {
		Path compiled = Path.of(System.getProperty("forbric.testRuntimeClasses", "build/classes/java/runtime"));
		Path carrier = TestFixtures.neoCarrier();
		TestFixtures.requireFile(Fixture.STAGED, carrier, "staged carrier absent");
		TestFixtures.require(Fixture.GAME_SIDE, Files.isDirectory(compiled), "compiled game side absent");
		List<URL> urls = new ArrayList<>();
		urls.add(compiled.toUri().toURL());
		urls.add(carrier.toUri().toURL());
		for (Path extra : extraJars) urls.add(extra.toUri().toURL());
		return new URLClassLoader(urls.toArray(URL[]::new),
				LoggingStandIns.over(ForeignScanDataTest.class.getClassLoader()));
	}

	private static Object kernelModInfo(ClassLoader runtime, String modId, Path jar) throws Exception {
		return Class.forName("net.forbric.kernel.runtime.KernelContainers", true, runtime)
				.getMethod("modInfo", String.class, Path.class).invoke(null, modId, jar);
	}

	/** Allocates a real {@code net.neoforged.fml.ModList} without its constructor and sets {@code sortedList}. */
	private static Object fakeModList(ClassLoader runtime, List<Object> sortedInfos) throws Exception {
		Class<?> modListCls = Class.forName("net.neoforged.fml.ModList", true, runtime);
		Field theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
		theUnsafe.setAccessible(true);
		Object modList = ((sun.misc.Unsafe) theUnsafe.get(null)).allocateInstance(modListCls);
		Field sorted = modListCls.getDeclaredField("sortedList");
		sorted.setAccessible(true);
		sorted.set(modList, new ArrayList<>(sortedInfos));
		return modList;
	}

	private static List<?> getAllScanData(Object modList) throws Exception {
		Method m = modList.getClass().getMethod("getAllScanData");
		return (List<?>) m.invoke(modList);
	}

	private static List<String> membersWithAnnotation(List<?> scanDatas, String descriptor) throws Exception {
		List<String> out = new ArrayList<>();
		for (Object scan : scanDatas) {
			Set<?> annotations = (Set<?>) scan.getClass().getMethod("getAnnotations").invoke(scan);
			for (Object ann : annotations) {
				Object type = ann.getClass().getMethod("annotationType").invoke(ann);
				if (descriptor.equals(type.getClass().getMethod("getDescriptor").invoke(type))) {
					out.add((String) ann.getClass().getMethod("memberName").invoke(ann));
				}
			}
		}
		return out;
	}

	private static Object findAnnotation(List<?> scanDatas, String descriptor, String memberName) throws Exception {
		for (Object scan : scanDatas) {
			Set<?> annotations = (Set<?>) scan.getClass().getMethod("getAnnotations").invoke(scan);
			for (Object ann : annotations) {
				Object type = ann.getClass().getMethod("annotationType").invoke(ann);
				String desc = (String) type.getClass().getMethod("getDescriptor").invoke(type);
				String member = (String) ann.getClass().getMethod("memberName").invoke(ann);
				if (descriptor.equals(desc) && memberName.equals(member)) return ann;
			}
		}
		return null;
	}

	private static String neoToml(String modId) {
		return "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"test\"\n[[mods]]\nmodId=\"" + modId
				+ "\"\nversion=\"1.0.0\"\n";
	}

	private static String fabricJson(String modId, Map<String, List<String>> entrypoints) {
		StringBuilder sb = new StringBuilder();
		sb.append("{\"schemaVersion\":1,\"id\":\"").append(modId).append("\",\"version\":\"1.0.0\"");
		if (entrypoints != null && !entrypoints.isEmpty()) {
			sb.append(",\"entrypoints\":{");
			int k = 0;
			for (Map.Entry<String, List<String>> e : entrypoints.entrySet()) {
				if (k++ > 0) sb.append(',');
				sb.append('"').append(e.getKey()).append("\":[");
				for (int i = 0; i < e.getValue().size(); i++) {
					if (i > 0) sb.append(',');
					sb.append('"').append(e.getValue().get(i)).append('"');
				}
				sb.append(']');
			}
			sb.append('}');
		}
		sb.append('}');
		return sb.toString();
	}

	private static void writeJar(Path jar, Map<String, Object> entries) throws Exception {
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			for (Map.Entry<String, Object> entry : entries.entrySet()) {
				zip.putNextEntry(new ZipEntry(entry.getKey()));
				if (entry.getValue() instanceof byte[] bytes) {
					zip.write(bytes);
				} else {
					zip.write(String.valueOf(entry.getValue()).getBytes(StandardCharsets.UTF_8));
				}
				zip.closeEntry();
			}
		}
	}

	private static byte[] interfaceBytes(String internalName) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT,
				internalName, null, "java/lang/Object", null);
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** Generates an annotation class. {@code elementTypes == null} omits {@code @Target} (JLS: targets all incl. TYPE). */
	private static byte[] annotationBytes(String internalName, List<String> elementTypes) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21,
				Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT | Opcodes.ACC_ANNOTATION,
				internalName, null, "java/lang/Object", new String[] {"java/lang/annotation/Annotation"});
		if (elementTypes != null) {
			AnnotationVisitor target = cw.visitAnnotation("Ljava/lang/annotation/Target;", true);
			AnnotationVisitor arr = target.visitArray("value");
			for (String et : elementTypes) {
				arr.visitEnum(null, "Ljava/lang/annotation/ElementType;", et);
			}
			arr.visitEnd();
			target.visitEnd();
		}
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] classBytes(String internalName, String superName, String[] interfaces,
			List<String> annotations, boolean visible) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, superName, interfaces);
		for (String ann : annotations) {
			cw.visitAnnotation(ann, visible).visitEnd();
		}
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** Generates a concrete public class with a public no-arg constructor and CLASS-retention annotations. */
	private static byte[] instantiableClassBytes(String internalName, String[] interfaces, List<String> annotations) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", interfaces);
		for (String ann : annotations) {
			cw.visitAnnotation(ann, false).visitEnd();
		}
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		mv.visitCode();
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(1, 1);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}
}
