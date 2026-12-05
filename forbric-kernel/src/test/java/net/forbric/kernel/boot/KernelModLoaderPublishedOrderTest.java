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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.api.ModPresence;
import net.forbric.api.Side;
import net.forbric.api.UnifiedDependency;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;

/**
 * {@link KernelModLoader#publishedNeoMods()} walks in {@code ModList}'s order.
 *
 * <p>Every NeoForge setup phase the kernel posts — {@code FMLConstructModEvent}, common setup, the sided setup, both IMC
 * phases and load complete ({@code KernelNeoSetup.firePhase}) — walks that map. It was a {@code Map.copyOf}, so the walk
 * was a hash order salted per JVM: a mod could take its common setup before the library it depends on, and in a
 * different order on the next launch. Native NeoForge dispatches each phase over {@code ModList.getSortedMods()} with
 * every container waiting for its dependencies ({@code ModLoader.dispatchParallelTask}). ModList is published in the
 * kernel's dependency order, so walking it keeps "a dependency first" (Stage 4 C5 lane K3b) — for a mod with no
 * {@code @Mod} class too, which used to follow every constructed mod whatever its dependents said (K3b review A-1).
 */
class KernelModLoaderPublishedOrderTest {
	private static final Path STAGED = TestFixtures.stagedRoot().normalize();

	/**
	 * The jar's eight mods. The staged case does not rely on this order (the scanner may visit the classes in its own
	 * order): it compares the published map with ModList itself. Eight ids, so a hash order matches ModList's by chance
	 * once in 8! = 40320 runs.
	 */
	private static final List<String> SCAN_ORDER = List.of("ordertest_e", "ordertest_b", "ordertest_h", "ordertest_a",
			"ordertest_g", "ordertest_c", "ordertest_f", "ordertest_d");

	@AfterEach
	void reset() {
		MultiLoaderArbiter.reset();
	}

	@Test
	void thePublishedMapKeepsTheOrderItIsGiven() {
		Map<String, Integer> constructed = new LinkedHashMap<>();
		for (int i = 0; i < SCAN_ORDER.size(); i++) constructed.put(SCAN_ORDER.get(i), i);
		Map<String, Integer> classless = new LinkedHashMap<>();
		classless.put("zz_data", 100);
		classless.put("aa_data", 101);

		Map<String, Integer> published = KernelModLoader.published(constructed, classless);

		List<String> expected = new ArrayList<>(SCAN_ORDER);
		expected.addAll(List.of("zz_data", "aa_data"));
		assertEquals(expected, List.copyOf(published.keySet()),
				"the constructed mods in ModList's order, then the mods with no @Mod class, as publishNeoModList hands "
						+ "them to ModList — a hash order here is the setup phases' delivery order");
		assertThrows(UnsupportedOperationException.class, () -> published.put("x", 0),
				"what the lifecycle walks is read-only");
	}

	/**
	 * A mod with no {@code @Mod} class takes its place in the dependency order, not after every constructed mod: a mod
	 * that requires it comes after it, one that does not keeps its place before it.
	 */
	@Test
	void aModWithNoModClassStandsInTheDependencyOrder() {
		Map<String, Integer> constructed = new LinkedHashMap<>();
		constructed.put("free", 0);
		constructed.put("dependent", 1);
		Map<String, Integer> classless = new LinkedHashMap<>();
		classless.put("library", 2);

		Map<String, Integer> published = KernelModLoader.published(constructed, classless,
				List.of("free", "library", "dependent"));

		assertEquals(List.of("free", "library", "dependent"), List.copyOf(published.keySet()),
				"the declared-only library before the mod that requires it, as native NeoForge sorts every mod it lists");
		assertThrows(UnsupportedOperationException.class, () -> published.put("x", 0),
				"what the lifecycle walks is read-only");
		assertEquals(List.of("free", "dependent", "library"),
				List.copyOf(KernelModLoader.published(constructed, classless, List.of()).keySet()),
				"with no order to apply, the constructed mods and then the declared-only ones, as given");
	}

	/**
	 * Against the real carrier: a constructed mod requiring a mod with no {@code @Mod} class is published, into ModList
	 * and into the map the setup phases walk, after it.
	 */
	@Test
	void aDeclaredOnlyLibraryIsPublishedBeforeTheModThatRequiresIt() throws Exception {
		ClassLoader game = game();
		ModPresence.publishForgeFamily(List.of(
				declared("ordertest_dep", new UnifiedDependency("ordertest_lib", "*", true)),
				declared("ordertest_free"),
				declared("ordertest_lib")));
		try {
			KernelModLoader.constructMods(game, List.of(depsJar), Side.DEDICATED_SERVER);
		} finally {
			ModPresence.publishForgeFamily(List.of());
		}

		assertEquals(Set.of("ordertest_lib"), KernelModLoader.classlessNeoMods().keySet(),
				"the library declares no @Mod class and has a container of its own");
		List<String> expected = List.of("ordertest_free", "ordertest_lib", "ordertest_dep");
		assertEquals(expected, List.copyOf(KernelModLoader.publishedNeoMods().keySet()),
				"the setup phases reach the library before the mod that requires it");
		assertEquals(expected, modListOrder(game),
				"and ModList, which RegisterEvent and the mod-bus events walk, has it there too");
	}

	private static DiscoveredMod declared(String id, UnifiedDependency... deps) {
		return new DiscoveredMod(Ecosystem.NEOFORGE, id, "1.0", id, List.of(deps), List.of(), null, "deps.jar");
	}

	/** The published mods' ids in {@code ModList.getSortedMods()}'s order. */
	private static List<String> modListOrder(ClassLoader game) throws Exception {
		Class<?> modListCls = Class.forName("net.neoforged.fml.ModList", false, game);
		Object modList = modListCls.getMethod("get").invoke(null);
		List<String> order = new ArrayList<>();
		for (Object container : (List<?>) modListCls.getMethod("getSortedMods").invoke(modList)) {
			String id = (String) container.getClass().getMethod("getModId").invoke(container);
			if (KernelModLoader.publishedNeoMods().containsKey(id)) order.add(id);
		}
		return order;
	}

	/**
	 * Against the real carrier: after {@code constructMods}, walking {@code publishedNeoMods()} is walking
	 * {@code ModList.getSortedMods()}.
	 */
	@Test
	void walkingThePublishedModsIsWalkingModList() throws Exception {
		ClassLoader game = game();
		KernelModLoader.constructMods(game, List.of(modsJar), Side.DEDICATED_SERVER);

		Class<?> modListCls = Class.forName("net.neoforged.fml.ModList", false, game);
		Object modList = modListCls.getMethod("get").invoke(null);
		List<String> modListOrder = new ArrayList<>();
		for (Object container : (List<?>) modListCls.getMethod("getSortedMods").invoke(modList)) {
			String id = (String) container.getClass().getMethod("getModId").invoke(container);
			if (KernelModLoader.publishedNeoMods().containsKey(id)) modListOrder.add(id);
		}

		assertEquals(Set.copyOf(SCAN_ORDER), KernelModLoader.publishedNeoMods().keySet(),
				"every mod of the jar is constructed and published");
		assertEquals(SCAN_ORDER.size(), modListOrder.size(), "and each is in ModList: " + modListOrder);
		assertEquals(modListOrder, List.copyOf(KernelModLoader.publishedNeoMods().keySet()),
				"the setup phases go to the NeoForge mods in ModList's order, as native NeoForge dispatches them");
	}

	/**
	 * Against the real carrier: a {@code @Mod} constructor that asks {@code ModList} for the carrier's own mods by id finds
	 * both, and NeoForge's own container leads the list the mod-bus fan-out walks.
	 *
	 * <p>Native NeoForge builds a container for every mod file it lists, the game's ({@code minecraft}, a
	 * {@code MinecraftModContainer}) and its own ({@code neoforge}) among them, and hands them all to
	 * {@code ModList.setLoadedMods} before {@code constructMods} runs the first constructor (javap of FML 11.0.16's
	 * {@code ModLoader.gatherAndInitializeMods}). The kernel published only the guests before construction and added
	 * NeoForge's container, and "minecraft" to the index, after every constructor had run, so a constructor reading the game
	 * version the way REI does ({@code getModContainerById("minecraft").get().getModInfo().getVersion()}) threw, and the
	 * mod was withdrawn. The test hands the layout the carrier's containers as the lifecycle does, before construction.
	 */
	@Test
	void aConstructorFindsTheCarriersOwnModsInModList() throws Exception {
		ClassLoader game = game();
		Object neoForge = KernelModContainerFactory.create(game, CarrierOwnMod.NEOFORGE_ID, KernelBusSupport.makeModBus(game),
				null, CarrierOwnMod.neoForge(List.of(STAGED.resolve(TestFixtures.NEO_CARRIER_JAR))));
		Path base = TestFixtures.stagedBase().normalize();
		TestFixtures.requireFiles(Fixture.STAGED, "the patched game jar, whose manifest describes \"minecraft\"", base);
		KernelModLoader.publishCarriers(game, neoForge,
				KernelModContainerFactory.minecraftContainer(game, CarrierOwnMod.minecraft(List.of(base))));

		KernelModLoader.constructMods(game, List.of(carrierAskingJar), Side.DEDICATED_SERVER);

		assertEquals(Set.of(CARRIER_ASKING_ID), KernelModLoader.publishedNeoMods().keySet(),
				"its constructor asked ModList for \"minecraft\" and \"neoforge\" and found both, so it stays published");
		Class<?> modListCls = Class.forName("net.neoforged.fml.ModList", false, game);
		Object modList = modListCls.getMethod("get").invoke(null);
		List<String> sorted = new ArrayList<>();
		for (Object container : (List<?>) modListCls.getMethod("getSortedMods").invoke(modList)) {
			sorted.add((String) container.getClass().getMethod("getModId").invoke(container));
		}
		assertEquals(List.of(CarrierOwnMod.NEOFORGE_ID, CARRIER_ASKING_ID), sorted,
				"NeoForge's own container first, then the mods; \"minecraft\" is in the index only, as its container has no bus");
		Object minecraft = ((java.util.Optional<?>) modListCls.getMethod("getModContainerById", String.class)
				.invoke(modList, "minecraft")).orElseThrow();
		Object info = minecraft.getClass().getMethod("getModInfo").invoke(minecraft);
		assertEquals(CarrierOwnMod.minecraft(List.of(base)).getVersion(),
				info.getClass().getMethod("getVersion").invoke(info).toString(),
				"the game version as REI reads it: the game jar's own manifest, as genuine NeoForge describes the container");
	}

	private static final String CARRIER_ASKING_ID = "carriertest_asks";

	// One game loader for the class. KernelModContainerFactory memoises its game-side method once per process —
	// a boot has exactly one game loader — so a second loader would be handed the first one's method.
	@TempDir
	static Path shared;
	private static URLClassLoader gameLoader;
	private static Path modsJar;
	private static Path depsJar;
	private static Path carrierAskingJar;

	private static ClassLoader game() throws Exception {
		if (gameLoader == null) {
			modsJar = eightModJar(shared.resolve("mods/eight.jar"));
			depsJar = libraryJar(shared.resolve("mods/deps.jar"));
			carrierAskingJar = carrierAskingJar(shared.resolve("mods/carrier-asking.jar"));
			gameLoader = gameLoader(modsJar, depsJar, carrierAskingJar);
			PassiveSeeder.seedNeoForgeModList(gameLoader);
		}
		return gameLoader;
	}

	/**
	 * One mod, {@value #CARRIER_ASKING_ID}, whose {@code @Mod} constructor runs
	 * {@code ModList.get().getModContainerById("minecraft").orElseThrow()} and the same for {@code "neoforge"}.
	 */
	private static Path carrierAskingJar(Path jar) throws IOException {
		Files.createDirectories(jar.getParent());
		String toml = "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "[[mods]]\nmodId=\"" + CARRIER_ASKING_ID + "\"\nversion=\"1.0\"\n";
		String name = "carriertest/AsksMod";
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
		AnnotationVisitor mod = cw.visitAnnotation("Lnet/neoforged/fml/common/Mod;", true);
		mod.visit("value", CARRIER_ASKING_ID);
		mod.visitEnd();
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		for (String carrier : new String[] {"minecraft", "neoforge"}) {
			init.visitMethodInsn(Opcodes.INVOKESTATIC, "net/neoforged/fml/ModList", "get", "()Lnet/neoforged/fml/ModList;", false);
			init.visitLdcInsn(carrier);
			init.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/neoforged/fml/ModList", "getModContainerById",
					"(Ljava/lang/String;)Ljava/util/Optional;", false);
			init.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/Optional", "orElseThrow", "()Ljava/lang/Object;", false);
			init.visitInsn(Opcodes.POP);
		}
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();
		cw.visitEnd();
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			KernelModLoaderDeclaredTest.put(zip, "META-INF/neoforge.mods.toml", toml);
			zip.putNextEntry(new ZipEntry(name + ".class"));
			zip.write(cw.toByteArray());
			zip.closeEntry();
		}
		return jar;
	}

	@AfterAll
	static void forgetTheGameLoader() throws Exception {
		if (gameLoader != null) gameLoader.close();
		gameLoader = null;
		for (String memo : new String[] {"containerMethod", "modInfoMethod", "minecraftMethod"}) {
			Field field = KernelModContainerFactory.class.getDeclaredField(memo);
			field.setAccessible(true);
			field.set(null, null);
		}
	}

	/** One {@code neoforge.mods.toml} with eight mods, each with its {@code @Mod} class, written in {@link #SCAN_ORDER}. */
	private static Path eightModJar(Path jar) throws IOException {
		Files.createDirectories(jar.getParent());
		StringBuilder toml = new StringBuilder("modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n");
		for (String id : SCAN_ORDER) toml.append("[[mods]]\nmodId=\"").append(id).append("\"\nversion=\"1.0\"\n");
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			KernelModLoaderDeclaredTest.put(zip, "META-INF/neoforge.mods.toml", toml.toString());
			for (String id : SCAN_ORDER) {
				String name = "ordertest/" + Character.toUpperCase(id.charAt(id.length() - 1)) + "Mod";
				zip.putNextEntry(new ZipEntry(name + ".class"));
				zip.write(modClass(name, id));
				zip.closeEntry();
			}
		}
		return jar;
	}

	/**
	 * Three mods in one {@code neoforge.mods.toml}: {@code ordertest_dep} (an {@code @Mod} class) requires
	 * {@code ordertest_lib}, which has no {@code @Mod} class; {@code ordertest_free} (an {@code @Mod} class) requires
	 * nothing.
	 */
	private static Path libraryJar(Path jar) throws IOException {
		Files.createDirectories(jar.getParent());
		String toml = "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "[[mods]]\nmodId=\"ordertest_dep\"\nversion=\"1.0\"\n"
				+ "[[mods]]\nmodId=\"ordertest_free\"\nversion=\"1.0\"\n"
				+ "[[mods]]\nmodId=\"ordertest_lib\"\nversion=\"1.0\"\n"
				+ "[[dependencies.ordertest_dep]]\nmodId=\"ordertest_lib\"\ntype=\"required\"\nversionRange=\"[1,)\"\n";
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			KernelModLoaderDeclaredTest.put(zip, "META-INF/neoforge.mods.toml", toml);
			for (String[] mod : new String[][] {{"ordertestdeps/DepMod", "ordertest_dep"},
					{"ordertestdeps/FreeMod", "ordertest_free"}}) {
				zip.putNextEntry(new ZipEntry(mod[0] + ".class"));
				zip.write(modClass(mod[0], mod[1]));
				zip.closeEntry();
			}
		}
		return jar;
	}

	/** {@code @Mod(id) public class <name> { public <name>() {} }} */
	private static byte[] modClass(String internalName, String modId) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		AnnotationVisitor mod = cw.visitAnnotation("Lnet/neoforged/fml/common/Mod;", true);
		mod.visit("value", modId);
		mod.visitEnd();
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** The game side as a boot sees it: the kernel's runtime classes, the NeoForge carrier and the mod jar. */
	private static URLClassLoader gameLoader(Path... modJars) throws Exception {
		Path compiled = Path.of(System.getProperty("forbric.testRuntimeClasses", "build/classes/java/runtime"));
		Path neo = STAGED.resolve(TestFixtures.NEO_CARRIER_JAR);
		TestFixtures.requireFiles(Fixture.STAGED, "staged runtime classes/carrier absent", neo);
		TestFixtures.require(Fixture.GAME_SIDE, Files.isDirectory(compiled), "staged runtime classes/carriers absent");
		Path stubs = PassiveSeederLoadingModListTest.loggingStubs(shared.resolve("stubs"));
		Set<URL> urls = new LinkedHashSet<>(List.of(compiled.toUri().toURL(), stubs.toUri().toURL(),
				neo.toUri().toURL()));
		for (Path modJar : modJars) urls.add(modJar.toUri().toURL());
		String log4j = System.getProperty("forbric.log4jApiForTests", "");
		assertTrue(!log4j.isEmpty() && Files.isRegularFile(Path.of(log4j)),
				"log4j-api for the event bus absent: '" + log4j + "'");
		urls.add(Path.of(log4j).toUri().toURL());
		return new URLClassLoader(urls.toArray(URL[]::new), KernelModLoaderPublishedOrderTest.class.getClassLoader());
	}
}
