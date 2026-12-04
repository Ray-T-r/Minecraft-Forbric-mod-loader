/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.fabric;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModOrigin;
import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.api.ModPresence;
import net.forbric.kernel.boot.CrossEcosystemDeclarations;
import net.forbric.kernel.boot.DuplicateModArbiter;
import net.forbric.kernel.boot.KernelFabricEcosystem;
import net.forbric.kernel.boot.MultiLoaderArbiter;

/**
 * Every mod Fabric's registry lists came from somewhere on disk, and says where: on Fabric Loader each top-level
 * container has at least one root path and a {@link ModOrigin.Kind#PATH} origin, a nested one a
 * {@link ModOrigin.Kind#NESTED} origin, and none is {@link ModOrigin.Kind#UNKNOWN}. The built-ins are no exception:
 * {@code java} is rooted at {@code java.home}, {@code fabricloader} at the loader's own jar, {@code minecraft} at the
 * game jar. A mod that lists every mod's first root ({@code getAllMods().stream().map(c -> c.getRootPaths().getFirst())})
 * relies on that, and stopped the game in its client entrypoint when the kernel's built-ins had no root at all.
 *
 * <p>Built through the boot path itself ({@link KernelFabricEcosystem#build}) over real jars. The ids are invented: the
 * rule is "every container the registry lists", not any mod's name.
 */
@ResourceLock("KernelFabricEcosystem")
@ResourceLock("ModPresence")
@ResourceLock("CrossEcosystemDeclarations")
@ResourceLock("system-properties")
class ContainerRootsTest {
	@TempDir Path gameDir;
	private Path mods, platform;
	private Object previousLoader;

	@BeforeEach
	void setUp() throws Exception {
		mods = Files.createDirectories(gameDir.resolve("mods"));
		platform = Files.createDirectories(gameDir.resolve("platform"));
		previousLoader = activeLoader().get(null);
		reset();
	}

	@AfterEach
	void tearDown() throws Exception {
		reset();
		activeLoader().set(null, previousLoader);
	}

	private static void reset() {
		KernelFabricLoader.resetForTests();
		KernelFabricEcosystem.resetPhasesForTests();
		KernelLanguageAdapters.reset();
		MultiLoaderArbiter.reset();
		DuplicateModArbiter.reset();
		ModPresence.publishFabric(List.of());
		ModPresence.publishForgeFamily(List.of());
		CrossEcosystemDeclarations.resetForTests();
	}

	@Test
	void everyListedModHasARootAndAnOriginThatSaysWhereItCameFrom() throws Exception {
		Path gameJar = jar(gameDir.resolve("game.jar"), Map.of("version.json", "{}"));
		Path toolkit = jar(platform.resolve("toolkit.jar"), Map.of(FabricModDiscovery.MANIFEST,
				"{\"schemaVersion\":1,\"id\":\"toolkit\",\"version\":\"2.3.0\"}"));
		jar(mods.resolve("widget.jar"), Map.of(FabricModDiscovery.MANIFEST, """
				{"schemaVersion":1,"id":"widget","version":"1.0.0","jars":[{"file":"META-INF/jars/gizmo-1.0.0.jar"}]}
				""", "META-INF/jars/gizmo-1.0.0.jar", jarBytes(Map.of(FabricModDiscovery.MANIFEST,
				"{\"schemaVersion\":1,\"id\":\"gizmo\",\"version\":\"1.0.0\"}"))));
		Path lantern = jar(mods.resolve("lantern-neoforge.jar"), Map.of("META-INF/neoforge.mods.toml",
				"modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"lantern\"\nversion=\"4.0.0\"\n",
				"lantern.toml", "glow = true\n"));
		ModPresence.publishForgeFamily(List.of(new DiscoveredMod(Ecosystem.NEOFORGE, "lantern", "4.0.0", "Lantern",
				List.of(), List.of(), null, lantern.toString())));

		FabricModDiscovery discovery = KernelFabricEcosystem.scan(EnvType.CLIENT, gameDir, DuplicateModArbiter.Decision.none());
		List<Path> classpath = KernelFabricEcosystem.build(discovery, EnvType.CLIENT, gameDir, "26.2", new String[0],
				DuplicateModArbiter.Decision.none(), gameJar, List.of(toolkit));
		KernelFabricLoader loader = KernelFabricLoader.getInstanceOrNull();

		Map<String, ModOrigin.Kind> kinds = new LinkedHashMap<>();
		for (ModContainer mod : loader.getAllMods()) {
			String id = mod.getMetadata().getId();
			ModOrigin origin = mod.getOrigin();
			kinds.put(id, origin.getKind());
			assertFalse(mod.getRootPaths().isEmpty(), id + " has a root, as every mod has on Fabric");
			assertNotEquals(ModOrigin.Kind.UNKNOWN, origin.getKind(), id + " says where it came from");
			if (origin.getKind() == ModOrigin.Kind.PATH) {
				List<Path> paths = assertDoesNotThrow(origin::getPaths, id);
				assertFalse(paths.isEmpty(), id + "'s origin names its path");
				assertTrue(mod.getContainingMod().isEmpty(), id + " is a top-level mod");
			} else {
				assertEquals(mod.getContainingMod().orElseThrow().getMetadata().getId(), origin.getParentModId(), id);
			}
		}
		assertEquals(Map.of("minecraft", ModOrigin.Kind.PATH, "java", ModOrigin.Kind.PATH, "fabricloader", ModOrigin.Kind.PATH,
				"toolkit", ModOrigin.Kind.NESTED, "widget", ModOrigin.Kind.PATH, "gizmo", ModOrigin.Kind.NESTED,
				"lantern", ModOrigin.Kind.PATH), kinds, "the fixture lists each shape of container once");

		ModContainer java = loader.getModContainer("java").orElseThrow();
		Path javaHome = Path.of(System.getProperty("java.home"));
		assertEquals(List.of(javaHome), java.getRootPaths(), "java is rooted at java.home, as Fabric Loader roots it");
		assertEquals(List.of(javaHome), java.getOrigin().getPaths());

		ModContainer fabricLoader = loader.getModContainer("fabricloader").orElseThrow();
		assertTrue(fabricLoader.findPath(KernelFabricLoader.class.getName().replace('.', '/') + ".class").isPresent(),
				"fabricloader is rooted where the loader's own code is, as Fabric Loader's jar is its root");

		assertEquals(List.of(gameJar), loader.getModContainer("minecraft").orElseThrow().getOrigin().getPaths());
		ModContainer lanternIdentity = loader.getModContainer("lantern").orElseThrow();
		assertEquals(List.of(lantern), lanternIdentity.getOrigin().getPaths(),
				"a mod another family loads came from the jar that loaded it");
		assertEquals("glow = true\n", Files.readString(lanternIdentity.findPath("lantern.toml").orElseThrow()));

		for (String builtin : List.of("java", "fabricloader")) {
			KernelModContainer kernel = (KernelModContainer) loader.getModContainer(builtin).orElseThrow();
			assertNull(kernel.getJar(), builtin + " owns no mod jar: no code, mixins or assets are taken from it");
			assertEquals("builtin", kernel.getMetadata().getType(), "Fabric's resource loader skips builtin mods");
			for (Path root : kernel.getOrigin().getPaths()) {
				assertFalse(classpath.contains(root), builtin + "'s place on disk is no Fabric jar of the classpath: " + classpath);
			}
		}
		assertFalse(ModPresence.fabricMods().stream().anyMatch(m -> List.of("java", "fabricloader").contains(m.getId())),
				"and no Forge-family list is seeded with a built-in");
	}

	/**
	 * A Fabric jar that lost its id to another family's build of the same mod is still listed, as a presence identity,
	 * and it came from the jar that won: that is where its files are read from, so that is its origin.
	 */
	@Test
	void anIdentityWhoseFabricJarLostComesFromTheJarThatWon() throws Exception {
		jar(mods.resolve("ember-fabric.jar"), Map.of(FabricModDiscovery.MANIFEST,
				"{\"schemaVersion\":1,\"id\":\"ember\",\"version\":\"2.0.0\"}"));
		Path neoJar = jar(mods.resolve("ember-neoforge.jar"), Map.of("META-INF/neoforge.mods.toml",
				"modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"ember\"\nversion=\"2.0.0\"\n"));
		ModPresence.publishForgeFamily(List.of(new DiscoveredMod(Ecosystem.NEOFORGE, "ember", "2.0.0", "Ember",
				List.of(), List.of(), null, neoJar.toString())));
		DuplicateModArbiter.Decision dupes = DuplicateModArbiter.arbitrate(mods, EnvType.CLIENT);
		assertEquals(List.of(new DuplicateModArbiter.Alias("ember", Ecosystem.FABRIC, "2.0.0")),
				dupes.aliasesFor(Ecosystem.FABRIC), "the arbiter's own decision: a FABRIC presence alias for the id it lost");

		FabricModDiscovery discovery = KernelFabricEcosystem.scan(EnvType.CLIENT, gameDir, dupes);
		KernelFabricEcosystem.build(discovery, EnvType.CLIENT, gameDir, "26.2", new String[0], dupes, null);

		ModContainer alias = KernelFabricLoader.getInstanceOrNull().getModContainer("ember").orElseThrow();
		assertNull(((KernelModContainer) alias).getJar(), "still a presence identity");
		assertFalse(alias.getRootPaths().isEmpty());
		assertEquals(ModOrigin.Kind.PATH, alias.getOrigin().getKind());
		assertEquals(List.of(neoJar), alias.getOrigin().getPaths());
	}

	/**
	 * A universal jar whose two manifests name two ids -- its {@code neoforge.mods.toml} the mod, its
	 * {@code fabric.mod.json} a stand-in under another id -- loads as NeoForge, and the Fabric id is handed back as a
	 * presence identity. No jar won that id (nothing contested it) and no Forge-family mod carries it, so the one place
	 * it is on disk is the jar that declared it: that is its root and its origin, not nothing.
	 */
	@Test
	void anIdentityOnlyTheLosingFabricHalfDeclaresComesFromTheJarThatDeclaredIt() throws Exception {
		Path universal = jar(mods.resolve("beacon-universal.jar"), Map.of(
				"META-INF/neoforge.mods.toml",
				"modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"beacon\"\nversion=\"3.0.0\"\n",
				FabricModDiscovery.MANIFEST, "{\"schemaVersion\":1,\"id\":\"beacon-standin\",\"version\":\"3.0.0\"}",
				"standin.txt", "here\n"));
		ModPresence.publishForgeFamily(List.of(new DiscoveredMod(Ecosystem.NEOFORGE, "beacon", "3.0.0", "Beacon",
				List.of(), List.of(), null, universal.toString())));
		DuplicateModArbiter.Decision dupes = DuplicateModArbiter.arbitrate(mods, EnvType.CLIENT);
		assertTrue(dupes.aliasesFor(Ecosystem.FABRIC).stream().anyMatch(a -> a.modId().equals("beacon-standin")),
				"the arbiter's own decision: the Fabric half's id is handed back as a presence alias: "
						+ dupes.aliasesFor(Ecosystem.FABRIC));
		assertFalse(dupes.ownerByModId().containsKey("beacon-standin"), "no jar won this id: nothing contested it");

		FabricModDiscovery discovery = KernelFabricEcosystem.scan(EnvType.CLIENT, gameDir, dupes);
		KernelFabricEcosystem.build(discovery, EnvType.CLIENT, gameDir, "26.2", new String[0], dupes, null);

		ModContainer alias = KernelFabricLoader.getInstanceOrNull().getModContainer("beacon-standin").orElseThrow();
		assertNull(((KernelModContainer) alias).getJar(), "still a presence identity");
		assertFalse(alias.getRootPaths().isEmpty(), "it has a root");
		assertEquals(ModOrigin.Kind.PATH, alias.getOrigin().getKind());
		assertEquals(List.of(universal), alias.getOrigin().getPaths(), "it came from the jar that declared it");
		assertEquals("here\n", Files.readString(alias.findPath("standin.txt").orElseThrow()));
	}

	private static byte[] jarBytes(Map<String, Object> entries) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		write(bytes, entries);
		return bytes.toByteArray();
	}

	private static Path jar(Path target, Map<String, Object> entries) throws IOException {
		try (OutputStream out = Files.newOutputStream(target)) {
			write(out, entries);
		}
		return target;
	}

	private static void write(OutputStream target, Map<String, Object> entries) throws IOException {
		try (JarOutputStream out = new JarOutputStream(target)) {
			for (Map.Entry<String, Object> entry : entries.entrySet()) {
				out.putNextEntry(new JarEntry(entry.getKey()));
				out.write(entry.getValue() instanceof byte[] bytes ? bytes
						: entry.getValue().toString().getBytes(StandardCharsets.UTF_8));
				out.closeEntry();
			}
		}
	}

	private static Field activeLoader() throws NoSuchFieldException {
		Field field = KernelFabricEcosystem.class.getDeclaredField("loader");
		field.setAccessible(true);
		return field;
	}
}
