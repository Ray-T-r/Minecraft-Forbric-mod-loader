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

import static net.forbric.kernel.boot.PassiveSeederLoadingModListTest.call;
import static net.forbric.kernel.boot.PassiveSeederLoadingModListTest.seededList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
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
import org.objectweb.asm.Opcodes;

import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.api.ModPresence;
import net.forbric.kernel.ExpectCaught;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import net.forbric.kernel.discovery.ForbricModDiscoverer;
import net.forbric.kernel.discovery.MetadataFailures;
import net.forbric.kernel.discovery.ModFileScanner;

/**
 * The {@code ModFile}s in the seeded NeoForge {@code LoadingModList} answer {@code getScanResult()} — against the
 * STAGED neoforge-runtime bytecode, whose getter throws "Scanning of this mod file has not started yet." whenever
 * {@code futureScanResult} is null.
 *
 * <p>What paid for it: RollingGate's constructor walks {@code LoadingModList.getModFiles()} and reads every entry's
 * {@code getFile().getScanResult().getAnnotations()} for its rule containers. Seeded files had no scan, so it threw
 * out of its own constructor and every RollingGate and Server++ rule was missing.
 *
 * <p>The claims, each its own failure mode: a NeoForge jar answers with ITS index, and with the same object
 * {@code KernelModFile} hands out for that jar; nothing is scanned until a mod asks; a Fabric presence entry answers
 * empty, never with the index of a jar another ecosystem is running, and so does a universal jar whose MinecraftForge
 * half is set aside and which runs as Fabric; a MinecraftForge-only jar is refused (Stage 3) and has no entry at all;
 * a jar that cannot be indexed answers empty instead of throwing; and {@code -Dforbric.seededScanData=off} is the old
 * throw.
 */
@ResourceLock("mod-presence")
@ResourceLock("system-properties")
class PassiveSeederScanResultTest {
	private static final String RULES = "Lprobe/Rules;";
	private static final String NEO_MOD = "Lnet/neoforged/fml/common/Mod;";
	private static final String NEO_EBS = "Lnet/neoforged/fml/common/EventBusSubscriber;";

	@TempDir
	Path tmp;

	@AfterEach
	void clearGlobals() {
		System.clearProperty(ModFileScanner.SEEDED_INDEX_PROPERTY);
		System.clearProperty(ForeignScanData.SWITCH);
		ForeignScanData.resetForTests();
		ModPresence.publishFabric(List.of());
		ModPresence.publishForgeFamily(List.of());
		MultiLoaderArbiter.reset();
		MetadataFailures.reset();
	}

	@Test
	void aSeededNeoForgeFileAndFabricPresenceFilesAnswerWithFilteredSharedIndexes() throws Exception {
		try (URLClassLoader game = runtimeLoader()) {
			Path mods = Files.createDirectories(tmp.resolve("mods"));
			Path neoJar = mods.resolve("neoprobe.jar");
			writeJar(neoJar, "META-INF/neoforge.mods.toml", toml("neoprobe"), "probe/neo/RuleContainer");
			// A MinecraftForge-only jar, annotated the same way. Stage 3 refuses it, so it has no entry at all.
			Path forgeJar = mods.resolve("forgeprobe.jar");
			writeJar(forgeJar, "META-INF/mods.toml", toml("forgeprobe"), "probe/forge/RuleContainer");
			// A Fabric jar, listed for presence; outside mods/ as the Fabric side's own jars are.
			Path fabricJar = Files.createDirectories(tmp.resolve("fabric")).resolve("fabricprobe.jar");
			writeJar(fabricJar, "fabric.mod.json",
					"{\"schemaVersion\":1,\"id\":\"fabricprobe\",\"version\":\"1.0.0\"}", "probe/fabric/RuleContainer");
			// A universal jar in mods/: a Forge/NeoForge half carrying @Mod + @EventBusSubscriber beside a Fabric
			// half. Arbitrated to Fabric, so its non-FML plugin annotations are exposed while FML lifecycle annotations
			// on its shelved Forge/NeoForge half are stripped.
			Path universalJar = mods.resolve("uniprobe.jar");
			Map<String, String> manifests = new LinkedHashMap<>();
			manifests.put("META-INF/mods.toml", toml("uniprobe"));
			manifests.put("fabric.mod.json", "{\"schemaVersion\":1,\"id\":\"uniprobe\",\"version\":\"1.0.0\"}");
			writeJarWithExtraAnns(universalJar, manifests, "probe/uni/RuleContainer", List.of(NEO_MOD, NEO_EBS));
			List<DiscoveredMod> fabricSide = new ArrayList<>(new ForbricModDiscoverer().discoverJar(fabricJar));
			// What the Fabric side runs of the universal jar: its Fabric mod, not the Forge one discovery also reports.
			new ForbricModDiscoverer().discoverJar(universalJar).stream()
					.filter(mod -> mod.getEcosystem() == Ecosystem.FABRIC).forEach(fabricSide::add);
			ModPresence.publishFabric(fabricSide);

			Object list = seed(game, mods);

			Object neoScan = scanOf(list, "neoprobe");
			Set<?> annotations = (Set<?>) call(neoScan, "getAnnotations");
			assertEquals(List.of("probe.neo.RuleContainer"), membersAnnotatedWith(annotations, RULES),
					"the NeoForge jar's own index, in FML's shape (TYPE members are dotted names)");
			assertSame(neoScan, scanOf(list, "neoprobe"), "computed once, then the same object");

			Object kernelFile = Class.forName("net.forbric.kernel.runtime.KernelModFile", true, game)
					.getMethod("of", String.class, Path.class).invoke(null, "neoprobe", neoJar);
			assertSame(neoScan, call(kernelFile, "getScanResult"),
					"ModList's file for the same jar must read the same index, as one native ModFile would");

			Object fabricScan = scanOf(list, "fabricprobe");
			assertEquals(List.of("probe.fabric.RuleContainer"),
					membersAnnotatedWith((Set<?>) call(fabricScan, "getAnnotations"), RULES),
					"a Fabric presence entry exposes its jar's plugin annotations to NeoForge scan readers");
			assertSame(fabricScan, ForeignScanData.scanFabricJarShared(fabricJar, game),
					"LoadingModList and ModList share the exact same filtered ModFileScanData for a Fabric jar");

			assertEquals(Ecosystem.FABRIC, MultiLoaderArbiter.ownerOf(universalJar));
			Set<?> uniAnnotations = (Set<?>) call(scanOf(list, "uniprobe"), "getAnnotations");
			assertEquals(List.of("probe.uni.RuleContainer"), membersAnnotatedWith(uniAnnotations, RULES),
					"a Fabric-owned universal jar still exposes non-FML plugin annotations");
			assertTrue(membersAnnotatedWith(uniAnnotations, NEO_MOD).isEmpty(),
					"FML @Mod on a Fabric-owned universal jar's shelved half must be stripped");
			assertTrue(membersAnnotatedWith(uniAnnotations, NEO_EBS).isEmpty(),
					"FML @EventBusSubscriber on a Fabric-owned universal jar's shelved half must be stripped");

			assertTrue(MultiLoaderArbiter.refused(forgeJar));
			assertNull(call(list, "getModFileById", String.class, "forgeprobe"),
					"a refused MinecraftForge-only jar is not seeded, not even for presence");
			List<Object> ids = new ArrayList<>();
			for (Object mod : (List<?>) call(list, "getMods")) ids.add(call(mod, "getModId"));
			assertEquals(Set.of("neoprobe", "fabricprobe", "uniprobe"), Set.copyOf(ids));
			assertEquals(3, ids.size(), "each mod once: " + ids);
		}
	}

	@Test
	void crossEcoPluginsOffRestoresEmptyScanDataForFabricPresenceEntries() throws Exception {
		try (URLClassLoader game = runtimeLoader()) {
			Path mods = Files.createDirectories(tmp.resolve("mods"));
			Path neoJar = mods.resolve("neoprobe.jar");
			writeJar(neoJar, "META-INF/neoforge.mods.toml", toml("neoprobe"), "probe/neo/RuleContainer");
			Path fabricJar = Files.createDirectories(tmp.resolve("fabric")).resolve("fabricprobe.jar");
			writeJar(fabricJar, "fabric.mod.json",
					"{\"schemaVersion\":1,\"id\":\"fabricprobe\",\"version\":\"1.0.0\"}", "probe/fabric/RuleContainer");
			ModPresence.publishFabric(new ForbricModDiscoverer().discoverJar(fabricJar));

			System.setProperty(ForeignScanData.SWITCH, "off");
			Object list = seed(game, mods);

			assertEquals(List.of("probe.neo.RuleContainer"),
					membersAnnotatedWith((Set<?>) call(scanOf(list, "neoprobe"), "getAnnotations"), RULES),
					"NeoForge jars keep their scan data when cross-eco plugins are switched off");
			assertTrue(((Set<?>) call(scanOf(list, "fabricprobe"), "getAnnotations")).isEmpty(),
					"with -Dforbric.crossEcoPlugins=off, Fabric presence entries return empty scan data again");
		}
	}

	@Test
	void aKernelModFileReachingTheJarThroughALinkStillReadsTheSameIndex() throws Exception {
		// The seeded list names the jar by its mods/ path; ModList's KernelModFile may hold another spelling of the
		// same file (a linked instance folder, macOS's /var for /private/var). One jar is one index either way.
		try (URLClassLoader game = runtimeLoader()) {
			Path mods = Files.createDirectories(tmp.resolve("mods"));
			Path neoJar = mods.resolve("linkprobe.jar");
			writeJar(neoJar, "META-INF/neoforge.mods.toml", toml("linkprobe"), "probe/link/RuleContainer");
			Path link = Files.createSymbolicLink(tmp.resolve("linked.jar"), neoJar);

			Object list = seed(game, mods);
			Object seeded = scanOf(list, "linkprobe");

			Object kernelFile = Class.forName("net.forbric.kernel.runtime.KernelModFile", true, game)
					.getMethod("of", String.class, Path.class).invoke(null, "linkprobe", link);
			assertSame(seeded, call(kernelFile, "getScanResult"));
		}
	}

	/**
	 * A seeded file's index lists the seeded file info that owns it, as FML's {@code Scanner.scan} adds the file's
	 * {@code ModFileInfo} to every index it builds — the real one and the empty one alike. A mod mapping an
	 * annotation back to its mod reads {@code getIModInfoData().get(0).getMods()}, and on an empty list it stopped
	 * the boot from its own constructor.
	 *
	 * <p>The jar's index is ONE object for both lists ({@code ModFileScanner.scanShared}), so it has one owner, as one
	 * native {@code ModFile} does: whichever reader asks first names it, and the other reads that same entry rather
	 * than adding a second. Here {@code ModList}'s file asks first for one jar and the seeded file for the other.
	 */
	@Test
	void aSeededFilesIndexListsItsOwnFileInfoAndASharedIndexListsOneOwner() throws Exception {
		try (URLClassLoader game = runtimeLoader()) {
			Path mods = Files.createDirectories(tmp.resolve("mods"));
			Path seededFirst = mods.resolve("ownerprobe.jar");
			writeJar(seededFirst, "META-INF/neoforge.mods.toml", toml("ownerprobe"), "probe/owner/RuleContainer");
			Path modListFirst = mods.resolve("listprobe.jar");
			writeJar(modListFirst, "META-INF/neoforge.mods.toml", toml("listprobe"), "probe/list/RuleContainer");
			Path fabricJar = Files.createDirectories(tmp.resolve("fabric")).resolve("fabricowner.jar");
			writeJar(fabricJar, "fabric.mod.json",
					"{\"schemaVersion\":1,\"id\":\"fabricowner\",\"version\":\"1.0.0\"}", null);
			ModPresence.publishFabric(new ForbricModDiscoverer().discoverJar(fabricJar));

			Object list = seed(game, mods);

			Object seededInfo = call(list, "getModFileById", String.class, "ownerprobe");
			Object seededScan = scanOf(list, "ownerprobe");
			assertEquals(List.of(seededInfo), call(seededScan, "getIModInfoData"), "the seeded file info owns its index");
			assertEquals(List.of("ownerprobe"), modIdsOf(seededScan));
			assertEquals(List.of(call(list, "getModFileById", String.class, "fabricowner")),
					call(scanOf(list, "fabricowner"), "getIModInfoData"), "an empty index has its owner too");

			// ModList's file for the seeded-first jar: the same object, still one owner.
			Object kernelInfo = kernelModInfo(game, "ownerprobe", seededFirst);
			Object kernelScan = call(call(call(kernelInfo, "getOwningFile"), "getFile"), "getScanResult");
			assertSame(seededScan, kernelScan);
			assertEquals(List.of(seededInfo), call(kernelScan, "getIModInfoData"), "one owner, not one per reader");

			// ModList's file asks first for the other jar: its file info is the owner, and the seeded file reads it.
			Object listInfo = kernelModInfo(game, "listprobe", modListFirst);
			Object listOwner = call(listInfo, "getOwningFile");
			Object listScan = call(call(listOwner, "getFile"), "getScanResult");
			assertEquals(List.of(listOwner), call(listScan, "getIModInfoData"));
			assertSame(listScan, scanOf(list, "listprobe"));
			assertEquals(List.of(listOwner), call(scanOf(list, "listprobe"), "getIModInfoData"));
			assertEquals(List.of("listprobe"), modIdsOf(listScan));
		}
	}

	@Test
	void nothingIsScannedUntilAModAsks() throws Exception {
		try (URLClassLoader game = runtimeLoader()) {
			Path mods = Files.createDirectories(tmp.resolve("mods"));
			Path jar = mods.resolve("lazyprobe.jar");
			writeJar(jar, "META-INF/neoforge.mods.toml", toml("lazyprobe"), null);

			Object list = seed(game, mods);

			// The jar gains its annotated class only AFTER seeding. An index built at seed time would not have it.
			writeJar(jar, "META-INF/neoforge.mods.toml", toml("lazyprobe"), "probe/lazy/RuleContainer");
			Files.setLastModifiedTime(jar, FileTime.fromMillis(System.currentTimeMillis() + 10_000));

			assertEquals(List.of("probe.lazy.RuleContainer"),
					membersAnnotatedWith((Set<?>) call(scanOf(list, "lazyprobe"), "getAnnotations"), RULES),
					"the scan must run when getScanResult() is first called, not when the list is seeded");
		}
	}

	@ExpectCaught("could not scan brokenprobe.jar for NeoForge")
	@Test
	void aJarThatCannotBeIndexedAnswersEmptyInsteadOfThrowing() throws Exception {
		// A game loader without the kernel's game-side classes, so the index cannot be materialised: the one way
		// ModFileScanner.scan hands back null for a perfectly readable jar.
		TestFixtures.requireFile(Fixture.STAGED, PassiveSeederLoadingModListTest.NEO_RUNTIME,
				"staged neoforge-runtime absent");
		Path stubs = PassiveSeederLoadingModListTest.loggingStubs(tmp.resolve("stubs"));
		try (URLClassLoader game = new URLClassLoader(new URL[] {stubs.toUri().toURL(),
				PassiveSeederLoadingModListTest.NEO_RUNTIME.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
			Path mods = Files.createDirectories(tmp.resolve("mods"));
			writeJar(mods.resolve("brokenprobe.jar"), "META-INF/neoforge.mods.toml", toml("brokenprobe"),
					"probe/broken/RuleContainer");

			Object list = seed(game, mods);

			Object scan = scanOf(list, "brokenprobe");
			assertTrue(((Set<?>) call(scan, "getAnnotations")).isEmpty(), "an unindexable jar reads as empty");
			assertSame(scan, scanOf(list, "brokenprobe"), "and says so once: the empty answer is kept");
			// The owner is named through the carrier's own ModFileScanData, so even a loader without the kernel's
			// game side gives the empty answer its file info, as FML's Scanner gives it to a scan that found nothing.
			assertEquals(List.of(call(list, "getModFileById", String.class, "brokenprobe")),
					call(scan, "getIModInfoData"));
		}
	}

	@Test
	void offSwitchIsTheOldNotStartedYetThrow() throws Exception {
		try (URLClassLoader game = runtimeLoader()) {
			Path mods = Files.createDirectories(tmp.resolve("mods"));
			writeJar(mods.resolve("offprobe.jar"), "META-INF/neoforge.mods.toml", toml("offprobe"),
					"probe/off/RuleContainer");

			System.setProperty(ModFileScanner.SEEDED_INDEX_PROPERTY, "off");
			Object list = seed(game, mods);

			InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
					() -> scanOf(list, "offprobe"));
			assertInstanceOf(IllegalStateException.class, thrown.getCause());
			assertEquals("Scanning of this mod file has not started yet.", thrown.getCause().getMessage());
		}
	}

	// --- helpers ---

	private static Object seed(ClassLoader game, Path mods) throws Exception {
		PassiveSeederLoadingModListTest.FakeFmlLoader loader = new PassiveSeederLoadingModListTest.FakeFmlLoader();
		PassiveSeeder.seedNeoForgeLoadingModList(game, PassiveSeederLoadingModListTest.FakeFmlLoader.class, loader,
				mods);
		Object list = seededList(loader);
		// Every input of the seed is here by now, so seeding nothing is the kernel's failure, not a missing fixture.
		assertNotNull(list, "no LoadingModList was seeded");
		return list;
	}

	/** Exactly the walk RollingGate makes: {@code getModFileById(id).getFile().getScanResult()}. */
	private static Object scanOf(Object list, String modId) throws Exception {
		Object fileInfo = call(list, "getModFileById", String.class, modId);
		Object file = fileInfo.getClass().getMethod("getFile").invoke(fileInfo);
		return file.getClass().getMethod("getScanResult").invoke(file);
	}

	/** What a mod mapping an annotation back to its mod reads: {@code getIModInfoData() → getMods() → getModId()}. */
	private static List<Object> modIdsOf(Object scan) throws Exception {
		List<Object> ids = new ArrayList<>();
		for (Object fileInfo : (List<?>) call(scan, "getIModInfoData")) {
			for (Object mod : (List<?>) call(fileInfo, "getMods")) ids.add(call(mod, "getModId"));
		}
		return ids;
	}

	/** The {@code IModInfo} {@code ModList} holds for a NeoForge mod: {@code KernelContainers.modInfo}, by reflection. */
	private static Object kernelModInfo(ClassLoader game, String modId, Path jar) throws Exception {
		ModPresence.publishForgeFamily(new ForbricModDiscoverer().discoverJar(jar));
		return Class.forName("net.forbric.kernel.runtime.KernelContainers", true, game)
				.getMethod("modInfo", String.class, Path.class).invoke(null, modId, jar);
	}

	private static List<String> membersAnnotatedWith(Set<?> annotations, String descriptor) throws Exception {
		List<String> members = new ArrayList<>();
		for (Object data : annotations) {
			Object type = data.getClass().getMethod("annotationType").invoke(data);
			if (descriptor.equals(type.getClass().getMethod("getDescriptor").invoke(type))) {
				members.add((String) data.getClass().getMethod("memberName").invoke(data));
			}
		}
		return members;
	}

	/**
	 * The staged neoforge-runtime plus the kernel's compiled game side, child of this test's loader so the
	 * boot-side scanner is ONE class on both sides, the way {@code DelegationPolicy} pins it in a real boot.
	 */
	private URLClassLoader runtimeLoader() throws Exception {
		Path compiled = Path.of(System.getProperty("forbric.testRuntimeClasses", "build/classes/java/runtime"));
		TestFixtures.requireFile(Fixture.STAGED, PassiveSeederLoadingModListTest.NEO_RUNTIME,
				"staged neoforge-runtime or compiled game side absent");
		TestFixtures.require(Fixture.GAME_SIDE, Files.isDirectory(compiled),
				"staged neoforge-runtime or compiled game side absent");
		Path stubs = PassiveSeederLoadingModListTest.loggingStubs(tmp.resolve("stubs"));
		return new URLClassLoader(new URL[] {stubs.toUri().toURL(), compiled.toUri().toURL(),
				PassiveSeederLoadingModListTest.NEO_RUNTIME.toUri().toURL()},
				PassiveSeederScanResultTest.class.getClassLoader());
	}

	private static String toml(String modId) {
		return "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"test\"\n[[mods]]\nmodId=\"" + modId
				+ "\"\nversion=\"1.0.0\"\n";
	}

	/** A jar with one metadata file and, optionally, one class carrying a CLASS-retention {@code @probe.Rules}. */
	private static void writeJar(Path jar, String metadataName, String metadata, String annotatedClass)
			throws Exception {
		writeJar(jar, Map.of(metadataName, metadata), annotatedClass);
	}

	/** The same, with one metadata file per loader half. */
	private static void writeJar(Path jar, Map<String, String> metadata, String annotatedClass) throws Exception {
		writeJarWithExtraAnns(jar, metadata, annotatedClass, List.of());
	}

	private static void writeJarWithExtraAnns(Path jar, Map<String, String> metadata, String annotatedClass,
			List<String> extraAnns) throws Exception {
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			for (Map.Entry<String, String> file : metadata.entrySet()) {
				PassiveSeederLoadingModListTest.put(zip, file.getKey(), file.getValue());
			}
			if (annotatedClass != null) {
				zip.putNextEntry(new ZipEntry(annotatedClass + ".class"));
				zip.write(annotated(annotatedClass, extraAnns));
				zip.closeEntry();
			}
		}
	}

	private static byte[] annotated(String internalName, List<String> extraAnns) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		// Invisible, as RollingGate's container annotation and @JeiPlugin are: the index reads bytecode.
		AnnotationVisitor rules = cw.visitAnnotation(RULES, false);
		rules.visit("value", "probe_rules");
		rules.visitEnd();
		for (String extra : extraAnns) {
			cw.visitAnnotation(extra, true).visitEnd();
		}
		cw.visitEnd();
		return cw.toByteArray();
	}
}
