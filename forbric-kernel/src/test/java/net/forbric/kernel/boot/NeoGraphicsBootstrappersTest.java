/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import net.fabricmc.api.EnvType;
import net.forbric.api.DiscoveredMod;
import net.forbric.api.ModCatalog;
import net.forbric.kernel.ExpectCaught;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import net.forbric.kernel.classloading.ForbricClassLoader;
import net.forbric.kernel.discovery.EarlyServiceJars;
import net.forbric.kernel.transform.InjectorExecution;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * NeoForge's {@code GraphicsBootstrapper} services run as genuine FML runs them, chosen by the SPI and never by a mod.
 *
 * <p>The synthetic cases are mods with unrelated names, each a jar with a {@code META-INF/services} file naming the SPI,
 * run against a stand-in of the SPI with the carrier's binary name and shape. The staged case reads the SPI out of the
 * real NeoForge carrier, and the config case runs the carrier's own {@code FMLConfig}.
 */
@ResourceLock("system-properties")
@ResourceLock("ModCatalog")
class NeoGraphicsBootstrappersTest {
	private static final Path NEO_RUNTIME = TestFixtures.stagedRoot().resolve(TestFixtures.NEO_CARRIER_JAR)
			.toAbsolutePath().normalize();

	@TempDir
	Path work;

	@AfterEach
	void reset() {
		System.clearProperty(NeoGraphicsBootstrappers.PROPERTY);
		ModCatalog.publish(List.of());
		DuplicateModArbiter.reset();
		MultiLoaderArbiter.reset();
		EarlyServiceJars.reset();
	}

	private static final Map<String, String> SOURCES = new LinkedHashMap<>(Map.of(
			"net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper", """
					package net.neoforged.neoforgespi.earlywindow;
					/** The carrier's SPI, by its own name and shape. */
					public interface GraphicsBootstrapper {
						String name();
						void bootstrap(String[] arguments);
					}
					""",
			"org.emberforge.ledger.Ledger", """
					package org.emberforge.ledger;
					/** What each provider did, in order: a shared library the test reads back. */
					public final class Ledger {
						public static final java.util.List<String> CALLS = new java.util.ArrayList<>();
					}
					""",
			"org.emberforge.kiln.KilnProbe", """
					package org.emberforge.kiln;
					public class KilnProbe implements net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper {
						public String name() { return "kiln"; }
						public void bootstrap(String[] arguments) {
							org.emberforge.ledger.Ledger.CALLS.add("kiln " + String.join(",", arguments)
									+ " ctx=" + (Thread.currentThread().getContextClassLoader() == getClass().getClassLoader()));
						}
					}
					""",
			"org.emberforge.kiln.Cracked", """
					package org.emberforge.kiln;
					public class Cracked implements net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper {
						public String name() { return "cracked"; }
						public void bootstrap(String[] arguments) {
							org.emberforge.ledger.Ledger.CALLS.add("cracked");
							throw new IllegalStateException("cracked kiln");
						}
					}
					""",
			"org.emberforge.kiln.NotOne", """
					package org.emberforge.kiln;
					public class NotOne {
					}
					""",
			"org.quarrymen.forge.QuarryProbe", """
					package org.quarrymen.forge;
					public class QuarryProbe implements net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper {
						public String name() { return "quarry"; }
						public void bootstrap(String[] arguments) { org.emberforge.ledger.Ledger.CALLS.add("quarry"); }
					}
					""",
			"org.loamworks.late.LateProbe", """
					package org.loamworks.late;
					public class LateProbe implements net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper {
						public String name() { return "late"; }
						public void bootstrap(String[] arguments) { org.emberforge.ledger.Ledger.CALLS.add("late"); }
					}
					"""));

	private record Mods(URLClassLoader loader, Path kiln, Path ash, Path quarry, Path classes) {
	}

	private Mods mods() throws Exception {
		Map<String, byte[]> classes = InjectorExecution.compile(work.resolve("src"), new HashMap<>(SOURCES));
		Path shared = work.resolve("shared");
		for (String name : List.of("net/neoforged/neoforgespi/earlywindow/GraphicsBootstrapper", "org/emberforge/ledger/Ledger")) {
			Path out = shared.resolve(name + ".class");
			Files.createDirectories(out.getParent());
			Files.write(out, classes.get(name));
		}
		// A NeoForge mod: one provider, with a comment and a blank line in its services file, as ServiceLoader allows.
		Path kiln = jar("kiln-2.0.jar", Map.of("org/emberforge/kiln/KilnProbe", classes.get("org/emberforge/kiln/KilnProbe"),
				"org/emberforge/kiln/Cracked", classes.get("org/emberforge/kiln/Cracked"),
				"org/emberforge/kiln/NotOne", classes.get("org/emberforge/kiln/NotOne")),
				"# the kiln's early probe\norg.emberforge.kiln.KilnProbe  # trailing comment\n\n");
		// A second NeoForge mod listing the same provider again (it runs once), one that throws, and one that is no provider.
		Path ash = jar("ash-1.0.jar", Map.of(), "org.emberforge.kiln.KilnProbe\norg.emberforge.kiln.Cracked\norg.emberforge.kiln.NotOne\n");
		// A MinecraftForge mod listing NeoForge's SPI: not NeoForge's to run.
		Path quarry = jar("quarry-1.0.jar", Map.of("org/quarrymen/forge/QuarryProbe", classes.get("org/quarrymen/forge/QuarryProbe")),
				"org.quarrymen.forge.QuarryProbe\n");
		// A provider only a nested jar would list: never handed in, so never run (FML scans mods/ to depth one).
		Path nested = jar("loam-nested.jar", Map.of("org/loamworks/late/LateProbe", classes.get("org/loamworks/late/LateProbe")),
				"org.loamworks.late.LateProbe\n");
		URLClassLoader loader = new URLClassLoader(new URL[] {shared.toUri().toURL(), kiln.toUri().toURL(), ash.toUri().toURL(),
				quarry.toUri().toURL(), nested.toUri().toURL()}, ClassLoader.getPlatformClassLoader());
		return new Mods(loader, kiln, ash, quarry, shared);
	}

	private Path jar(String name, Map<String, byte[]> classes, String services) throws IOException {
		Path jar = work.resolve("mods").resolve(name);
		Files.createDirectories(jar.getParent());
		try (OutputStream raw = Files.newOutputStream(jar); JarOutputStream out = new JarOutputStream(raw)) {
			out.putNextEntry(new JarEntry(NeoGraphicsBootstrappers.SERVICES));
			out.write(services.getBytes(StandardCharsets.UTF_8));
			out.closeEntry();
			for (Map.Entry<String, byte[]> e : classes.entrySet()) {
				out.putNextEntry(new JarEntry(e.getKey() + ".class"));
				out.write(e.getValue());
				out.closeEntry();
			}
		}
		return jar;
	}

	@SuppressWarnings("unchecked")
	private static List<String> ledger(ClassLoader loader) throws Exception {
		return (List<String>) loader.loadClass("org.emberforge.ledger.Ledger").getField("CALLS").get(null);
	}

	@Test
	void theServicesFileIsReadAsServiceLoaderReadsIt() throws Exception {
		Mods f = mods();
		List<NeoGraphicsBootstrappers.Declared> declared = NeoGraphicsBootstrappers.declared(List.of(f.kiln(), f.ash()));
		assertEquals(List.of("org.emberforge.kiln.KilnProbe", "org.emberforge.kiln.Cracked", "org.emberforge.kiln.NotOne"),
				declared.stream().map(NeoGraphicsBootstrappers.Declared::provider).toList(),
				"comments and blank lines skipped, a class listed twice once, in jar order then file order");
		assertEquals(f.kiln(), declared.get(0).jar(), "the first jar to list it is the one it is attributed to");
	}

	@Test
	@ExpectCaught("GraphicsBootstrapper org.emberforge.kiln.")
	void everyNeoForgeProviderRunsOnceWithTheGameArgumentsAndOnlyThose() throws Exception {
		Mods f = mods();
		Thread thread = Thread.currentThread();
		ClassLoader outer = thread.getContextClassLoader();
		thread.setContextClassLoader(f.loader());
		List<NeoGraphicsBootstrappers.Outcome> outcomes;
		try {
			outcomes = NeoGraphicsBootstrappers.run(f.loader(), List.of(f.kiln(), f.ash(), f.quarry()),
					jar -> !jar.equals(f.quarry()), new String[] {"--width", "854"});
		} finally {
			thread.setContextClassLoader(outer);
		}
		assertEquals(List.of("kiln --width,854 ctx=true", "cracked"), ledger(f.loader()),
				"the kiln's probe ran once, with the game's arguments and the game loader as context loader; the cracked one "
						+ "ran and threw; the MinecraftForge mod's and the nested jar's never ran");
		assertEquals(List.of("kiln", "cracked", "org.emberforge.kiln.NotOne"),
				outcomes.stream().map(NeoGraphicsBootstrappers.Outcome::name).toList());
		assertTrue(outcomes.get(0).ran());
		assertInstanceOf(IllegalStateException.class, outcomes.get(1).failure(), "the provider's own exception, unwrapped");
		assertInstanceOf(ClassCastException.class, outcomes.get(2).failure(), "listed but no GraphicsBootstrapper");
	}

	@Test
	void switchedOffNothingRuns() throws Exception {
		Mods f = mods();
		System.setProperty(NeoGraphicsBootstrappers.PROPERTY, "off");
		assertEquals(List.of(), NeoGraphicsBootstrappers.run(f.loader(), List.of(f.kiln()), jar -> true, new String[0]));
		assertEquals(List.of(), ledger(f.loader()));
	}

	@Test
	void noDeclarationNoWork() throws Exception {
		Mods f = mods();
		Path plain = jar("plain.jar", Map.of(), "");
		assertEquals(List.of(), NeoGraphicsBootstrappers.run(f.loader(), List.of(plain), jar -> true, new String[0]));
	}

	/** The SPI the kernel reads is the one the NeoForge carrier declares, with the two methods genuine FML calls. */
	@Test
	void theCarrierDeclaresTheSpiByThatNameAndShape() throws Exception {
		byte[] spi = TestFixtures.requireEntry(Fixture.STAGED, NEO_RUNTIME, NeoGraphicsBootstrappers.SPI.replace('.', '/') + ".class");
		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(spi).accept(node, 0);
		assertTrue((node.access & Opcodes.ACC_INTERFACE) != 0);
		Set<String> methods = new java.util.HashSet<>();
		node.methods.forEach(m -> methods.add(m.name + m.desc));
		assertEquals(Set.of("name()Ljava/lang/String;", "bootstrap([Ljava/lang/String;)V"), methods);
		byte[] handler = TestFixtures.requireEntry(Fixture.STAGED, NEO_RUNTIME, "net/neoforged/fml/loading/ImmediateWindowHandler.class");
		assertTrue(new String(handler, StandardCharsets.ISO_8859_1).contains("Running graphics bootstrap plugin {}"),
				"genuine FML runs them from ImmediateWindowHandler.load, the line the kernel's log mirrors");
	}

	/**
	 * The carrier's own FMLConfig: unloaded it promises an early window (the enum's default); seeded it says there is
	 * none, and every other entry answers exactly as before. Nothing is written.
	 */
	@Test
	void neoForgesConfigStopsPromisingAnEarlyWindowAndNothingElseChanges() throws Exception {
		ClassLoader cl = configLoader();
		Class<?> config = Class.forName(PassiveSeeder.NEO_FML_CONFIG, true, cl);
		Class<?> value = Class.forName(PassiveSeeder.NEO_FML_CONFIG + "$ConfigValue", true, cl);
		Object control = value.getField(PassiveSeeder.NEO_EARLY_WINDOW_CONTROL).get(null);
		java.lang.reflect.Method bool = config.getMethod("getBoolConfigValue", value);
		assertEquals(Boolean.TRUE, bool.invoke(null, control), "premise: with no config loaded it promises a window");
		Map<String, Object> before = new LinkedHashMap<>();
		for (Object v : value.getEnumConstants()) before.put(((Enum<?>) v).name(), answer(config, value, v));

		PassiveSeeder.seedNeoForgeNoEarlyWindow(cl);

		assertEquals(Boolean.FALSE, bool.invoke(null, control));
		for (Object v : value.getEnumConstants()) {
			if (v == control) continue;
			assertEquals(before.get(((Enum<?>) v).name()), answer(config, value, v), ((Enum<?>) v).name() + " unchanged");
		}
		assertEquals(List.of(), listFiles(work), "in memory only: no fml.toml written");

		PassiveSeeder.seedNeoForgeNoEarlyWindow(cl);
		assertEquals(Boolean.FALSE, bool.invoke(null, control), "a second seed leaves a loaded config alone");
	}

	/** What FMLConfig's typed getters return for {@code v}: the value's own read of the config FMLConfig holds. */
	private static Object answer(Class<?> config, Class<?> value, Object v) throws Exception {
		java.lang.reflect.Field instance = config.getDeclaredField("INSTANCE");
		instance.setAccessible(true);
		java.lang.reflect.Field data = config.getDeclaredField("configData");
		data.setAccessible(true);
		java.lang.reflect.Method read = value.getDeclaredMethod("getConfigValue", data.getType());
		read.setAccessible(true);
		return read.invoke(v, data.get(instance.get(null)));
	}

	private static List<Path> listFiles(Path dir) throws IOException {
		try (var files = Files.walk(dir)) {
			return files.filter(Files::isRegularFile).filter(p -> p.getFileName().toString().endsWith(".toml")).toList();
		}
	}

	private ClassLoader configLoader() throws Exception {
		TestFixtures.requireFile(Fixture.STAGED, NEO_RUNTIME, "staged neoforge-runtime.jar absent");
		TestFixtures.require(Fixture.JAVA_25, Runtime.version().feature() >= 25,
				"the carrier's classes are class-file 69, which only Java 25 links");
		Path nightConfig = kernelNightConfig();
		Path stubs = Files.createDirectories(work.resolve("stubs"));
		writeClass(stubs, "org/slf4j/Logger", emptyInterface("org/slf4j/Logger"));
		writeClass(stubs, "org/slf4j/Marker", emptyInterface("org/slf4j/Marker"));
		writeClass(stubs, "com/mojang/logging/LogUtils", logUtils());
		return new URLClassLoader(new URL[] {stubs.toUri().toURL(), NEO_RUNTIME.toUri().toURL(), nightConfig.toUri().toURL()},
				ClassLoader.getPlatformClassLoader());
	}

	/**
	 * night-config as the game gets it: the kernel's own copy. The NeoForge runtime is built without it
	 * (NeoForgeRuntimeBuilder.isProvidedElsewhere) and the kernel's class loader pins the package to its parent, so
	 * the carrier's FMLConfig links against the jar the kernel depends on, the one the installer stages. A launcher's
	 * library tree is not that: it has night-config only where some NeoForge install put it, in whatever versions.
	 */
	private static Path kernelNightConfig() throws Exception {
		return Path.of(com.electronwill.nightconfig.core.Config.class.getProtectionDomain().getCodeSource().getLocation().toURI());
	}

	private static void writeClass(Path root, String internalName, byte[] bytes) throws IOException {
		Path out = root.resolve(internalName + ".class");
		Files.createDirectories(out.getParent());
		Files.write(out, bytes);
	}

	private static byte[] emptyInterface(String internalName) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE, internalName, null,
				"java/lang/Object", null);
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** {@code LogUtils.getLogger()} answering null: FMLConfig only logs at trace from load(), which nothing calls here. */
	private static byte[] logUtils() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "com/mojang/logging/LogUtils", null, "java/lang/Object", null);
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "getLogger", "()Lorg/slf4j/Logger;", null, null);
		mv.visitCode();
		mv.visitInsn(Opcodes.ACONST_NULL);
		mv.visitInsn(Opcodes.ARETURN);
		mv.visitMaxs(1, 0);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/**
	 * RED before the fix: the provider ran on {@code forbric} instead of {@code "FML Early Services"} over a bootstrap
	 * stand-in, and redefining a library class into its parent left the child-first game loader seeing its own copy.
	 */
	@Test
	void aProviderRunsInFmlsEarlyServiceTopology() throws Exception {
		Map<String, String> srcs = new LinkedHashMap<>();
		srcs.put("net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper",
				SOURCES.get("net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper"));
		srcs.put("org.emberforge.lamp.Lens", """
				package org.emberforge.lamp;
				public final class Lens {
					public static final String KIND = "glass";
				}
				""");
		srcs.put("org.emberforge.lamp.Lamp", """
				package org.emberforge.lamp;
				public final class Lamp {
					public static final String COLOR = "amber";
					private static final String SECRET = "warm";
					public static final class Filament {
						public static String readSecret() { return SECRET; }
					}
				}
				""");
		srcs.put("org.emberforge.glow.GlowProbe", """
				package org.emberforge.glow;
				import java.io.InputStream;
				import java.lang.invoke.MethodHandle;
				import java.lang.invoke.MethodHandles;
				import java.lang.reflect.Field;
				import java.lang.reflect.Method;
				import java.nio.charset.StandardCharsets;
				import sun.misc.Unsafe;
				public final class GlowProbe implements net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper {
					public static String ownName;
					public static String parentName;
					public static ClassLoader ownLoader;
					public static ClassLoader parentLoader;
					public static ClassLoader ctxLoader;
					public static boolean lensSameLoader;
					public static String redefinedColor;
					public String name() { return "glow"; }
					public void bootstrap(String[] arguments) {
						ownLoader = GlowProbe.class.getClassLoader();
						parentLoader = ownLoader.getParent();
						ctxLoader = Thread.currentThread().getContextClassLoader();
						ownName = ownLoader.getName();
						parentName = parentLoader == null ? null : parentLoader.getName();
						try {
							Class<?> lensViaOwn = Class.forName("org.emberforge.lamp.Lens", false, ownLoader);
							Class<?> lensViaParent = Class.forName("org.emberforge.lamp.Lens", false, parentLoader);
							lensSameLoader = (lensViaOwn == lensViaParent);
							byte[] lampBytes;
							try (InputStream in = parentLoader.getResourceAsStream("org/emberforge/lamp/Lamp.class")) {
								if (in == null) throw new IllegalStateException("parent has no Lamp.class resource");
								lampBytes = in.readAllBytes();
							}
							// Rewrite the 5-byte UTF8 constant "amber" -> "vivid" in-place so the class file stays valid.
							byte[] patched = replaceUtf8(lampBytes, "amber", "vivid");
							Field uf = Unsafe.class.getDeclaredField("theUnsafe");
							uf.setAccessible(true);
							Unsafe unsafe = (Unsafe) uf.get(null);
							Field lf = MethodHandles.Lookup.class.getDeclaredField("IMPL_LOOKUP");
							MethodHandles.Lookup lookup = (MethodHandles.Lookup) unsafe.getObject(
									unsafe.staticFieldBase(lf), unsafe.staticFieldOffset(lf));
							Method def = ClassLoader.class.getDeclaredMethod("defineClass",
									String.class, byte[].class, int.class, int.class);
							MethodHandle mh = lookup.unreflect(def);
							Class<?> defined = (Class<?>) mh.invoke(parentLoader, "org.emberforge.lamp.Lamp",
									patched, 0, patched.length);
							redefinedColor = (String) defined.getField("COLOR").get(null);
						} catch (Throwable t) {
							throw new RuntimeException(t);
						}
					}
					private static byte[] replaceUtf8(byte[] data, String from, String to) {
						byte[] a = from.getBytes(StandardCharsets.UTF_8);
						byte[] b = to.getBytes(StandardCharsets.UTF_8);
						byte[] copy = data.clone();
						outer: for (int i = 0; i <= copy.length - a.length; i++) {
							for (int j = 0; j < a.length; j++) if (copy[i + j] != a[j]) continue outer;
							System.arraycopy(b, 0, copy, i, b.length);
						}
						return copy;
					}
				}
				""");
		Map<String, byte[]> compiled = InjectorExecution.compile(work.resolve("topo-src"), srcs);
		Path spiJar = writeJar(work.resolve("topo/spi.jar"),
				Map.of("net/neoforged/neoforgespi/earlywindow/GraphicsBootstrapper.class",
						compiled.get("net/neoforged/neoforgespi/earlywindow/GraphicsBootstrapper")));
		Path lampJar = writeJar(work.resolve("topo/lamp.jar"),
				Map.of("org/emberforge/lamp/Lens.class", compiled.get("org/emberforge/lamp/Lens"),
						"org/emberforge/lamp/Lamp.class", compiled.get("org/emberforge/lamp/Lamp"),
						"org/emberforge/lamp/Lamp$Filament.class", compiled.get("org/emberforge/lamp/Lamp$Filament")));
		Path glowJar = jar("glow-1.0.jar",
				Map.of("org/emberforge/glow/GlowProbe", compiled.get("org/emberforge/glow/GlowProbe")),
				"org.emberforge.glow.GlowProbe\n");

		List<URL> owned = KernelOwnedClasspath.compose(List.of(spiJar.toUri().toURL()), List.of(lampJar),
				List.of(glowJar), List.of(), List.of(), Set.of(glowJar));
		assertFalse(owned.contains(glowJar.toUri().toURL()), "early-service jar must not enter forbric's owned URLs");
		try (ForbricClassLoader gameLoader = new ForbricClassLoader(owned.toArray(URL[]::new),
				ClassLoader.getSystemClassLoader())) {
			EarlyServiceLayer layer = EarlyServiceLayer.attach(gameLoader, List.of(glowJar));
			List<NeoGraphicsBootstrappers.Outcome> outcomes = NeoGraphicsBootstrappers.run(
					gameLoader, List.of(glowJar), jar -> true, new String[0]);
			assertEquals(1, outcomes.size());
			assertTrue(outcomes.getFirst().ran(), () -> "unexpected failure: " + outcomes.getFirst().failure());

			Class<?> probe = gameLoader.loadClass("org.emberforge.glow.GlowProbe");
			assertSame(layer.serviceLoader(), probe.getClassLoader(), "game loader must see E's GlowProbe class");
			assertEquals("FML Early Services", probe.getField("ownName").get(null),
					"provider must run in FML's early-service loader, not forbric");
			assertEquals(EarlyServiceLayer.bootstrapLoaderName(), probe.getField("parentName").get(null),
					"provider's parent loader name must match genuine FML's bootstrap loader");
			assertSame(probe.getField("ownLoader").get(null), probe.getField("ctxLoader").get(null),
					"context loader during bootstrap must be the early-service loader");
			assertEquals(Boolean.TRUE, probe.getField("lensSameLoader").get(null));
			assertEquals("vivid", probe.getField("redefinedColor").get(null));

			ClassLoader parent = (ClassLoader) probe.getField("parentLoader").get(null);
			assertSame(layer.bootstrapLoader(), parent);
			Class<?> lampInGame = gameLoader.loadClass("org.emberforge.lamp.Lamp");
			Class<?> lampInParent = Class.forName("org.emberforge.lamp.Lamp", false, parent);
			assertSame(lampInParent, lampInGame, "game loader and parent must share the one redefined Lamp class");
			assertEquals("vivid", lampInGame.getField("COLOR").get(null),
					"game loader must observe the provider's redefined Lamp bytes");

			Class<?> filament = gameLoader.loadClass("org.emberforge.lamp.Lamp$Filament");
			assertSame(parent, filament.getClassLoader(),
					"nestmate in a parent-claimed package must be defined in the same loader as Lamp");
			assertEquals("warm", filament.getMethod("readSecret").invoke(null));
			assertNotNull(gameLoader.getPreMixinClassBytes("org.emberforge.glow.GlowProbe"),
					"Mixin bytecode inspection must still see classes living in the early-service layer");
		}
	}

	/**
	 * Sodium's {@code SodiumWorkarounds} shape: state initialized in a class living only in the early-service wrapper jar
	 * during {@code bootstrap} must be seen on the single shared {@code Class<?>} instance when the game mod reads it.
	 */
	@Test
	void earlyServiceOnlyClassSharesSingleIdentityWithGameLoader() throws Exception {
		Map<String, String> srcs = new LinkedHashMap<>();
		srcs.put("net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper",
				SOURCES.get("net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper"));
		srcs.put("org.emberforge.hearth.HearthState", """
				package org.emberforge.hearth;
				public final class HearthState {
					public static volatile String mode = "unset";
				}
				""");
		srcs.put("org.emberforge.hearth.HearthBootstrap", """
				package org.emberforge.hearth;
				public final class HearthBootstrap implements net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper {
					public String name() { return "hearth"; }
					public void bootstrap(String[] arguments) { HearthState.mode = "lit"; }
				}
				""");
		Map<String, byte[]> compiled = InjectorExecution.compile(work.resolve("hearth-src"), srcs);
		Path spiJar = writeJar(work.resolve("hearth/spi.jar"),
				Map.of("net/neoforged/neoforgespi/earlywindow/GraphicsBootstrapper.class",
						compiled.get("net/neoforged/neoforgespi/earlywindow/GraphicsBootstrapper")));
		Path hearthJar = jar("hearth-1.0.jar",
				Map.of("org/emberforge/hearth/HearthState", compiled.get("org/emberforge/hearth/HearthState"),
						"org/emberforge/hearth/HearthBootstrap", compiled.get("org/emberforge/hearth/HearthBootstrap")),
				"org.emberforge.hearth.HearthBootstrap\n");

		List<URL> owned = KernelOwnedClasspath.compose(List.of(spiJar.toUri().toURL()), List.of(),
				List.of(hearthJar), List.of(), List.of(), Set.of(hearthJar));
		try (ForbricClassLoader gameLoader = new ForbricClassLoader(owned.toArray(URL[]::new),
				ClassLoader.getSystemClassLoader())) {
			EarlyServiceLayer layer = EarlyServiceLayer.attach(gameLoader, List.of(hearthJar));
			List<NeoGraphicsBootstrappers.Outcome> outcomes = NeoGraphicsBootstrappers.run(
					gameLoader, List.of(hearthJar), jar -> true, new String[0]);
			assertEquals(1, outcomes.size());
			assertTrue(outcomes.getFirst().ran());

			Class<?> stateInGame = gameLoader.loadClass("org.emberforge.hearth.HearthState");
			Class<?> stateInEarly = layer.serviceLoader().loadClass("org.emberforge.hearth.HearthState");
			assertSame(stateInEarly, stateInGame);
			assertSame(layer.serviceLoader(), stateInGame.getClassLoader());
			assertEquals("lit", stateInGame.getField("mode").get(null));
			assertNotNull(gameLoader.getResource("org/emberforge/hearth/HearthState.class"));
		}
	}

	/**
	 * When a provider defines a class into the bootstrap stand-in that {@code forbric} had already defined, the split is
	 * reported through {@code Caught} rather than staying silent.
	 */
	@Test
	@ExpectCaught("had already defined it")
	void providerRedefiningAlreadyLoadedClassIsReportedViaCaught() throws Exception {
		Map<String, String> srcs = new LinkedHashMap<>();
		srcs.put("net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper",
				SOURCES.get("net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper"));
		srcs.put("org.emberforge.split.Target", """
				package org.emberforge.split;
				public final class Target {
					public static final int VALUE = 1;
				}
				""");
		srcs.put("org.emberforge.splitprobe.SplitProbe", """
				package org.emberforge.splitprobe;
				import java.io.InputStream;
				import java.lang.invoke.MethodHandle;
				import java.lang.invoke.MethodHandles;
				import java.lang.reflect.Field;
				import java.lang.reflect.Method;
				import sun.misc.Unsafe;
				public final class SplitProbe implements net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper {
					public String name() { return "split"; }
					public void bootstrap(String[] arguments) {
						try {
							ClassLoader parent = SplitProbe.class.getClassLoader().getParent();
							byte[] bytes;
							try (InputStream in = parent.getResourceAsStream("org/emberforge/split/Target.class")) {
								bytes = in.readAllBytes();
							}
							Field uf = Unsafe.class.getDeclaredField("theUnsafe");
							uf.setAccessible(true);
							Unsafe unsafe = (Unsafe) uf.get(null);
							Field lf = MethodHandles.Lookup.class.getDeclaredField("IMPL_LOOKUP");
							MethodHandles.Lookup lookup = (MethodHandles.Lookup) unsafe.getObject(
									unsafe.staticFieldBase(lf), unsafe.staticFieldOffset(lf));
							Method def = ClassLoader.class.getDeclaredMethod("defineClass",
									String.class, byte[].class, int.class, int.class);
							MethodHandle mh = lookup.unreflect(def);
							mh.invoke(parent, "org.emberforge.split.Target", bytes, 0, bytes.length);
						} catch (Throwable t) {
							throw new RuntimeException(t);
						}
					}
				}
				""");
		Map<String, byte[]> compiled = InjectorExecution.compile(work.resolve("split-src"), srcs);
		Path spiJar = writeJar(work.resolve("split/spi.jar"),
				Map.of("net/neoforged/neoforgespi/earlywindow/GraphicsBootstrapper.class",
						compiled.get("net/neoforged/neoforgespi/earlywindow/GraphicsBootstrapper")));
		Path targetJar = writeJar(work.resolve("split/target.jar"),
				Map.of("org/emberforge/split/Target.class", compiled.get("org/emberforge/split/Target")));
		Path probeJar = jar("split-1.0.jar",
				Map.of("org/emberforge/splitprobe/SplitProbe", compiled.get("org/emberforge/splitprobe/SplitProbe")),
				"org.emberforge.splitprobe.SplitProbe\n");

		List<URL> owned = KernelOwnedClasspath.compose(List.of(spiJar.toUri().toURL()), List.of(targetJar),
				List.of(probeJar), List.of(), List.of(), Set.of(probeJar));
		try (ForbricClassLoader gameLoader = new ForbricClassLoader(owned.toArray(URL[]::new),
				ClassLoader.getSystemClassLoader())) {
			EarlyServiceLayer.attach(gameLoader, List.of(probeJar));
			// Pre-define Target in forbric BEFORE the bootstrapper defines it into B.
			assertSame(gameLoader, gameLoader.loadClass("org.emberforge.split.Target").getClassLoader());
			List<NeoGraphicsBootstrappers.Outcome> outcomes = NeoGraphicsBootstrappers.run(
					gameLoader, List.of(probeJar), jar -> true, new String[0]);
			assertEquals(1, outcomes.size());
			assertTrue(outcomes.getFirst().ran());
		}
	}

	/**
	 * A mixin targeting a class in a package claimed by the early-service bootstrap stand-in cannot be woven by Mixin
	 * and must be reported through {@code Caught}.
	 */
	@Test
	@ExpectCaught("claimed by an early service")
	void mixinTargetingEarlyServiceClaimedPackageIsReportedViaCaught() throws Exception {
		Map<String, String> srcs = new LinkedHashMap<>();
		srcs.put("net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper",
				SOURCES.get("net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper"));
		srcs.put("org.emberforge.lamp.Lamp", """
				package org.emberforge.lamp;
				public final class Lamp { }
				""");
		srcs.put("org.emberforge.glow.ClaimProbe", """
				package org.emberforge.glow;
				import java.io.InputStream;
				import java.lang.invoke.MethodHandle;
				import java.lang.invoke.MethodHandles;
				import java.lang.reflect.Field;
				import java.lang.reflect.Method;
				import sun.misc.Unsafe;
				public final class ClaimProbe implements net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper {
					public String name() { return "claim"; }
					public void bootstrap(String[] arguments) {
						try {
							ClassLoader parent = ClaimProbe.class.getClassLoader().getParent();
							byte[] bytes;
							try (InputStream in = parent.getResourceAsStream("org/emberforge/lamp/Lamp.class")) {
								bytes = in.readAllBytes();
							}
							Field uf = Unsafe.class.getDeclaredField("theUnsafe");
							uf.setAccessible(true);
							Unsafe unsafe = (Unsafe) uf.get(null);
							Field lf = MethodHandles.Lookup.class.getDeclaredField("IMPL_LOOKUP");
							MethodHandles.Lookup lookup = (MethodHandles.Lookup) unsafe.getObject(
									unsafe.staticFieldBase(lf), unsafe.staticFieldOffset(lf));
							Method def = ClassLoader.class.getDeclaredMethod("defineClass",
									String.class, byte[].class, int.class, int.class);
							MethodHandle mh = lookup.unreflect(def);
							mh.invoke(parent, "org.emberforge.lamp.Lamp", bytes, 0, bytes.length);
						} catch (Throwable t) {
							throw new RuntimeException(t);
						}
					}
				}
				""");
		Map<String, byte[]> compiled = InjectorExecution.compile(work.resolve("conflict-src"), srcs);
		ClassWriter mixinCw = new ClassWriter(0);
		mixinCw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "org/emberforge/guest/LampMixin", null, "java/lang/Object", null);
		var ann = mixinCw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		var targets = ann.visitArray("targets");
		targets.visit(null, "org.emberforge.lamp.Lamp");
		targets.visitEnd();
		ann.visitEnd();
		mixinCw.visitEnd();

		Path spiJar = writeJar(work.resolve("conflict/spi.jar"),
				Map.of("net/neoforged/neoforgespi/earlywindow/GraphicsBootstrapper.class",
						compiled.get("net/neoforged/neoforgespi/earlywindow/GraphicsBootstrapper")));
		Path lampJar = writeJar(work.resolve("conflict/lamp.jar"),
				Map.of("org/emberforge/lamp/Lamp.class", compiled.get("org/emberforge/lamp/Lamp")));
		Path probeJar = jar("claim-1.0.jar",
				Map.of("org/emberforge/glow/ClaimProbe", compiled.get("org/emberforge/glow/ClaimProbe")),
				"org.emberforge.glow.ClaimProbe\n");
		Path guestJar = writeJar(work.resolve("conflict/guest.jar"), Map.of(
				"guest.mixins.json", "{\"package\":\"org.emberforge.guest\",\"client\":[\"LampMixin\"]}".getBytes(StandardCharsets.UTF_8),
				"org/emberforge/guest/LampMixin.class", mixinCw.toByteArray()));

		List<URL> owned = KernelOwnedClasspath.compose(List.of(spiJar.toUri().toURL()), List.of(lampJar),
				List.of(probeJar), List.of(guestJar), List.of(), Set.of(probeJar));
		try (ForbricClassLoader gameLoader = new ForbricClassLoader(owned.toArray(URL[]::new),
				ClassLoader.getSystemClassLoader())) {
			EarlyServiceLayer layer = EarlyServiceLayer.attach(gameLoader, List.of(probeJar));
			NeoGraphicsBootstrappers.run(gameLoader, List.of(probeJar), jar -> true, new String[0]);
			assertTrue(layer.claimsPackage("org.emberforge.lamp"));
			layer.auditMixinTargets(List.of("guest.mixins.json"), EnvType.CLIENT);
		}
	}

	/**
	 * RED before the fix: {@code NeoGraphicsBootstrappers.run} ran after {@code KernelMixinBootstrap.init}, so the
	 * first weave loaded early-service classes into {@code forbric} before the bootstrapper could run, and a failing
	 * bootstrapper could not withhold its bundled mod's mixin configs.
	 */
	@Test
	void graphicsBootstrappersRunBeforeMixinInitAndAfterNoEarlyWindow() throws Exception {
		Path bootClass = Path.of(System.getProperty("user.dir"), "build", "classes", "java", "main",
				"net", "forbric", "kernel", "boot", "KernelBoot.class");
		ClassNode node = new ClassNode();
		new ClassReader(Files.readAllBytes(bootClass)).accept(node, 0);
		MethodNode launch = node.methods.stream().filter(m -> m.name.equals("launch")).findFirst().orElseThrow();
		List<String> calls = new ArrayList<>();
		for (AbstractInsnNode insn : launch.instructions) {
			if (insn instanceof MethodInsnNode call) calls.add(call.owner + "." + call.name);
		}
		int attach = calls.indexOf("net/forbric/kernel/boot/EarlyServiceLayer.attach");
		int seedLoader = calls.indexOf("net/forbric/kernel/boot/PassiveSeeder.seedNeoForgeLoader");
		int seedNoWindow = calls.indexOf("net/forbric/kernel/boot/PassiveSeeder.seedNeoForgeNoEarlyWindow");
		int bootstrappers = calls.indexOf("net/forbric/kernel/boot/NeoGraphicsBootstrappers.run");
		int filterMixins = calls.indexOf("net/forbric/kernel/boot/NeoGraphicsBootstrappers.filterFailedMixins");
		int selectMixins = calls.indexOf("net/forbric/kernel/boot/KernelForgeFamilyMixins.select");
		int mixinInit = calls.indexOf("net/forbric/kernel/mixin/KernelMixinBootstrap.init");
		assertTrue(attach >= 0 && attach < bootstrappers, "EarlyServiceLayer must be attached before running bootstrappers");
		assertTrue(seedLoader >= 0 && bootstrappers > seedLoader,
				"bootstrappers run after FMLLoader identity is seeded: " + seedLoader + " vs " + bootstrappers);
		assertTrue(seedNoWindow >= 0 && bootstrappers > seedNoWindow,
				"FMLConfig earlyWindowControl=false is seeded before bootstrappers run: " + seedNoWindow + " vs " + bootstrappers);
		assertTrue(mixinInit >= 0 && bootstrappers < mixinInit,
				"bootstrappers must run BEFORE KernelMixinBootstrap.init: bootstrappers=" + bootstrappers + " mixinInit=" + mixinInit);
		assertTrue(filterMixins > bootstrappers && filterMixins < selectMixins,
				"failed bootstrapper mixins must be filtered out before KernelForgeFamilyMixins.select");
	}

	/**
	 * RED before the fix: when an early-service wrapper's GraphicsBootstrapper throws, its JarJar mod's mixin config
	 * was still handed to Mixin and applied.
	 */
	@Test
	@ExpectCaught("GraphicsBootstrapper org.emberforge.kiln.Cracked")
	void providerFailureFailsBundledModsAndWithholdsTheirMixins() throws Exception {
		Map<String, byte[]> compiled = InjectorExecution.compile(work.resolve("fail-src"), new HashMap<>(SOURCES));
		Path modsDir = Files.createDirectories(work.resolve("fail-mods"));
		byte[] innerJarBytes = zipBytes(Map.of(
				"META-INF/neoforge.mods.toml", ("""
						modLoader="javafml"
						loaderVersion="[1,)"
						license="MIT"
						[[mods]]
						modId="kiln"
						version="2.0"
						displayName="Kiln"
						[[mixins]]
						config="kiln.mixins.json"
						""").getBytes(StandardCharsets.UTF_8),
				"kiln.mixins.json", "{\"package\":\"org.emberforge.kiln.mixin\"}".getBytes(StandardCharsets.UTF_8)));
		String metadataJson = """
				{"jars":[{"identifier":{"group":"org.emberforge","artifact":"kiln-mod"},"version":{"range":"[2.0,)","artifactVersion":"2.0"},"path":"META-INF/jarjar/kiln-mod.jar"}]}
				""";
		Path wrapper = writeJar(modsDir.resolve("kiln-2.0.jar"), Map.of(
				NeoGraphicsBootstrappers.SERVICES, "org.emberforge.kiln.Cracked\n".getBytes(StandardCharsets.UTF_8),
				"org/emberforge/kiln/Cracked.class", compiled.get("org/emberforge/kiln/Cracked"),
				"META-INF/neoforge.mods.toml", ("""
						modLoader="javafml"
						loaderVersion="[1,)"
						license="MIT"
						[[mods]]
						modId="kiln_dummy"
						version="2.0"
						displayName="Kiln Dummy"
						""").getBytes(StandardCharsets.UTF_8),
				"META-INF/jarjar/kiln-mod.jar", innerJarBytes,
				"META-INF/jarjar/metadata.json", metadataJson.getBytes(StandardCharsets.UTF_8)));

		DuplicateModArbiter.arbitrate(modsDir, EnvType.CLIENT);
		NestedCandidatePlan plan = DuplicateModArbiter.currentPlan();
		assertNotNull(plan);
		List<Path> nested = plan.nestedFiles();
		assertEquals(1, nested.size());

		List<DiscoveredMod> mods = new ArrayList<>();
		mods.addAll(PassiveSeeder.arbitratedForgeFamilyMods(modsDir));
		mods.addAll(PassiveSeeder.arbitratedNestedForgeFamilyMods(nested, new java.util.LinkedHashSet<>()));
		KernelModCatalog.publish(mods, modsDir);

		List<KernelForgeFamilyMixins.ForgeMixinConfig> decls = KernelBoot.discoverForgeMixinConfigs(nested, "nested");
		assertEquals(1, decls.size());

		Path spiJar = writeJar(work.resolve("fail-spi.jar"), Map.of(
				"net/neoforged/neoforgespi/earlywindow/GraphicsBootstrapper.class",
				compiled.get("net/neoforged/neoforgespi/earlywindow/GraphicsBootstrapper"),
				"org/emberforge/ledger/Ledger.class",
				compiled.get("org/emberforge/ledger/Ledger")));
		List<NeoGraphicsBootstrappers.Outcome> outcomes;
		try (URLClassLoader loader = new URLClassLoader(
				new URL[] {spiJar.toUri().toURL(), wrapper.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
			outcomes = NeoGraphicsBootstrappers.run(loader, List.of(wrapper), jar -> true, new String[0]);
			assertEquals(1, outcomes.size());
			assertFalse(outcomes.getFirst().ran());
		}

		ModCatalog.Entry kilnRow = ModCatalog.everything().stream()
				.filter(e -> "kiln".equals(e.modId())).findFirst().orElseThrow();
		assertEquals(ModCatalog.Status.FAILED, kilnRow.status(), "bundled mod must be marked FAILED");

		Set<Path> failedJars = NeoGraphicsBootstrappers.failedJars(outcomes);
		assertTrue(failedJars.contains(wrapper.toAbsolutePath().normalize()));
		assertTrue(failedJars.contains(nested.getFirst().toAbsolutePath().normalize()),
				"carried JarJar mod jar must be in failedJars: " + failedJars);

		List<KernelForgeFamilyMixins.ForgeMixinConfig> keptDecls =
				NeoGraphicsBootstrappers.filterFailedMixins(decls, failedJars);
		List<net.forbric.kernel.mixin.MixinConfigOwners.Owned> selected = KernelForgeFamilyMixins.select(keptDecls);
		assertTrue(selected.isEmpty(),
				"mixin config of a mod whose wrapper's GraphicsBootstrapper failed must not be selected: " + selected);

		List<Path> activeModJars = NeoGraphicsBootstrappers.filterFailedModJars(
				List.of(wrapper, nested.getFirst()), failedJars);
		assertTrue(activeModJars.isEmpty(),
				"failed wrapper and its carried JarJar mod jar must be withheld from @Mod construction and subscribers: "
						+ activeModJars);
	}

	/**
	 * RED before the lock-ordering fix: {@code ForbricClassLoader.loadClassInternal} called
	 * {@code early.loadForGame(name)} while holding {@code lock_F(name)}, whereas
	 * {@code BootstrapStandIn.loadOwnOrClaimed(name)} held {@code lock_B(name)} and called
	 * {@code gameLoader.findAlreadyLoadedClass(name)} (acquiring {@code lock_F(name)}), producing an AB-BA deadlock
	 * when the game loader and bootstrap stand-in concurrently load unloaded classes in a B-claimed package.
	 */
	@Test
	void concurrentLoadingInClaimedPackageDoesNotDeadlockAndSharesIdentity() throws Exception {
		final int classCount = 500;
		Map<String, String> srcs = new LinkedHashMap<>();
		srcs.put("net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper",
				SOURCES.get("net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper"));
		srcs.put("org.emberforge.bulb.Anchor", """
				package org.emberforge.bulb;
				public final class Anchor { }
				""");
		srcs.put("org.emberforge.bulbprobe.BulbProbe", """
				package org.emberforge.bulbprobe;
				import java.io.InputStream;
				import java.lang.invoke.MethodHandle;
				import java.lang.invoke.MethodHandles;
				import java.lang.reflect.Field;
				import java.lang.reflect.Method;
				import sun.misc.Unsafe;
				public final class BulbProbe implements net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper {
					public String name() { return "bulb"; }
					public void bootstrap(String[] arguments) {
						try {
							ClassLoader parent = BulbProbe.class.getClassLoader().getParent();
							byte[] bytes;
							try (InputStream in = parent.getResourceAsStream("org/emberforge/bulb/Anchor.class")) {
								bytes = in.readAllBytes();
							}
							Field uf = Unsafe.class.getDeclaredField("theUnsafe");
							uf.setAccessible(true);
							Unsafe unsafe = (Unsafe) uf.get(null);
							Field lf = MethodHandles.Lookup.class.getDeclaredField("IMPL_LOOKUP");
							MethodHandles.Lookup lookup = (MethodHandles.Lookup) unsafe.getObject(
									unsafe.staticFieldBase(lf), unsafe.staticFieldOffset(lf));
							Method def = ClassLoader.class.getDeclaredMethod("defineClass",
									String.class, byte[].class, int.class, int.class);
							MethodHandle mh = lookup.unreflect(def);
							mh.invoke(parent, "org.emberforge.bulb.Anchor", bytes, 0, bytes.length);
						} catch (Throwable t) {
							throw new RuntimeException(t);
						}
					}
				}
				""");
		Map<String, byte[]> compiled = InjectorExecution.compile(work.resolve("concurrent-src"), srcs);
		Map<String, byte[]> bulbEntries = new LinkedHashMap<>();
		bulbEntries.put("org/emberforge/bulb/Anchor.class", compiled.get("org/emberforge/bulb/Anchor"));
		for (int i = 0; i < classCount; i++) {
			String internal = "org/emberforge/bulb/Bulb" + i;
			bulbEntries.put(internal + ".class", emptyClass(internal));
		}
		Path spiJar = writeJar(work.resolve("concurrent/spi.jar"),
				Map.of("net/neoforged/neoforgespi/earlywindow/GraphicsBootstrapper.class",
						compiled.get("net/neoforged/neoforgespi/earlywindow/GraphicsBootstrapper")));
		Path bulbJar = writeJar(work.resolve("concurrent/bulb.jar"), bulbEntries);
		Path probeJar = jar("bulb-probe-1.0.jar",
				Map.of("org/emberforge/bulbprobe/BulbProbe", compiled.get("org/emberforge/bulbprobe/BulbProbe")),
				"org.emberforge.bulbprobe.BulbProbe\n");

		List<URL> owned = KernelOwnedClasspath.compose(List.of(spiJar.toUri().toURL()), List.of(bulbJar),
				List.of(probeJar), List.of(), List.of(), Set.of(probeJar));
		try (ForbricClassLoader gameLoader = new ForbricClassLoader(owned.toArray(URL[]::new),
				ClassLoader.getSystemClassLoader())) {
			EarlyServiceLayer layer = EarlyServiceLayer.attach(gameLoader, List.of(probeJar));
			List<NeoGraphicsBootstrappers.Outcome> outcomes = NeoGraphicsBootstrappers.run(
					gameLoader, List.of(probeJar), jar -> true, new String[0]);
			assertEquals(1, outcomes.size());
			assertTrue(outcomes.getFirst().ran(), () -> "unexpected failure: " + outcomes.getFirst().failure());
			assertTrue(layer.claimsPackage("org.emberforge.bulb"));

			Class<?>[] fromGame = new Class<?>[classCount];
			Class<?>[] fromBootstrap = new Class<?>[classCount];
			java.util.concurrent.CyclicBarrier barrier = new java.util.concurrent.CyclicBarrier(2);
			java.util.concurrent.atomic.AtomicReference<Throwable> error = new java.util.concurrent.atomic.AtomicReference<>();
			java.util.concurrent.CountDownLatch finished = new java.util.concurrent.CountDownLatch(2);

			Thread gameThread = new Thread(() -> {
				try {
					for (int i = 0; i < classCount; i++) {
						barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
						fromGame[i] = gameLoader.loadClass("org.emberforge.bulb.Bulb" + i);
					}
				} catch (Throwable t) {
					error.compareAndSet(null, t);
				} finally {
					finished.countDown();
				}
			}, "forbric-game-loader-race");
			gameThread.setDaemon(true);

			Thread bootstrapThread = new Thread(() -> {
				try {
					for (int i = 0; i < classCount; i++) {
						barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
						fromBootstrap[i] = layer.bootstrapLoader().loadClass("org.emberforge.bulb.Bulb" + i);
					}
				} catch (Throwable t) {
					error.compareAndSet(null, t);
				} finally {
					finished.countDown();
				}
			}, "forbric-bootstrap-loader-race");
			bootstrapThread.setDaemon(true);

			gameThread.start();
			bootstrapThread.start();

			java.lang.management.ThreadMXBean mxBean = java.lang.management.ManagementFactory.getThreadMXBean();
			long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
			while (!finished.await(50, java.util.concurrent.TimeUnit.MILLISECONDS)) {
				long[] deadlocked = mxBean.findDeadlockedThreads();
				if (deadlocked != null) {
					for (long tid : deadlocked) {
						if (tid == gameThread.threadId() || tid == bootstrapThread.threadId()) {
							java.lang.management.ThreadInfo[] infos = mxBean.getThreadInfo(deadlocked, true, true);
							StringBuilder dump = new StringBuilder("Deadlock detected between concurrent classloaders:\n");
							for (java.lang.management.ThreadInfo info : infos) dump.append(info);
							fail(dump.toString());
						}
					}
				}
				if (System.nanoTime() >= deadline) {
					fail("Timed out waiting for concurrent classloading of " + classCount + " classes in claimed package");
				}
			}

			assertNull(error.get(), () -> "worker threw: " + error.get());
			for (int i = 0; i < classCount; i++) {
				assertNotNull(fromGame[i], "gameLoader returned null for Bulb" + i);
				assertSame(fromBootstrap[i], fromGame[i], "Bulb" + i + " must share identical Class identity");
				assertSame(layer.bootstrapLoader(), fromGame[i].getClassLoader(),
						"Bulb" + i + " must be defined by bootstrap stand-in");
			}
		}
	}

	/**
	 * Loading classes in packages not claimed by the bootstrap stand-in must short-circuit before synchronizing on
	 * {@code BootstrapStandIn.getClassLoadingLock(name)}, avoiding permanent lock-object allocation for ordinary game
	 * classes in {@code parallelLockMap}.
	 */
	@Test
	void unclaimedPackageClassesDoNotAllocateBootstrapLocks() throws Exception {
		Map<String, byte[]> gameEntries = new LinkedHashMap<>();
		for (int i = 0; i < 64; i++) {
			String internal = "org/emberforge/plain/Plain" + i;
			gameEntries.put(internal + ".class", emptyClass(internal));
		}
		Path gameJar = writeJar(work.resolve("unclaimed/game.jar"), gameEntries);
		Path earlyJar = writeJar(work.resolve("unclaimed/early.jar"),
				Map.of("org/emberforge/earlyonly/Marker.class", emptyClass("org/emberforge/earlyonly/Marker")));

		List<URL> owned = KernelOwnedClasspath.compose(List.of(), List.of(gameJar),
				List.of(earlyJar), List.of(), List.of(), Set.of(earlyJar));
		try (ForbricClassLoader gameLoader = new ForbricClassLoader(owned.toArray(URL[]::new),
				ClassLoader.getSystemClassLoader())) {
			EarlyServiceLayer layer = EarlyServiceLayer.attach(gameLoader, List.of(earlyJar));
			for (int i = 0; i < 64; i++) {
				String name = "org.emberforge.plain.Plain" + i;
				Class<?> c = gameLoader.loadClass(name);
				assertSame(gameLoader, c.getClassLoader());
				assertTrue(gameLoader.isClassLoadedByName(name));
			}
			// Query isClassLoadedByName on an unloaded unclaimed class too.
			assertFalse(gameLoader.isClassLoadedByName("org.emberforge.plain.NeverDefined"));

			Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
			java.lang.reflect.Field uf = unsafeClass.getDeclaredField("theUnsafe");
			uf.setAccessible(true);
			Object unsafe = uf.get(null);
			java.lang.reflect.Field lf = java.lang.invoke.MethodHandles.Lookup.class.getDeclaredField("IMPL_LOOKUP");
			Object base = unsafeClass.getMethod("staticFieldBase", java.lang.reflect.Field.class).invoke(unsafe, lf);
			long offset = (long) unsafeClass.getMethod("staticFieldOffset", java.lang.reflect.Field.class).invoke(unsafe, lf);
			java.lang.invoke.MethodHandles.Lookup lookup = (java.lang.invoke.MethodHandles.Lookup)
					unsafeClass.getMethod("getObject", Object.class, long.class).invoke(unsafe, base, offset);
			java.lang.invoke.VarHandle lockMapHandle = lookup.findVarHandle(
					ClassLoader.class, "parallelLockMap", java.util.concurrent.ConcurrentHashMap.class);
			Map<?, ?> bootstrapLocks = (Map<?, ?>) lockMapHandle.get(layer.bootstrapLoader());
			Map<?, ?> servicesLocks = (Map<?, ?>) lockMapHandle.get(layer.serviceLoader());
			assertTrue(bootstrapLocks.isEmpty(),
					"BootstrapStandIn.parallelLockMap must stay empty for unclaimed packages: " + bootstrapLocks.keySet());
			assertTrue(servicesLocks.isEmpty(),
					"EarlyServicesLoader.parallelLockMap must stay empty for non-early classes: " + servicesLocks.keySet());
		}
	}

	private static byte[] emptyClass(String internalName) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, internalName, null, "java/lang/Object", null);
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static Path writeJar(Path path, Map<String, byte[]> entries) throws IOException {
		Files.createDirectories(path.getParent());
		Files.write(path, zipBytes(entries));
		return path;
	}

	private static byte[] zipBytes(Map<String, byte[]> entries) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(out)) {
			for (Map.Entry<String, byte[]> e : entries.entrySet()) {
				zip.putNextEntry(new ZipEntry(e.getKey()));
				zip.write(e.getValue());
				zip.closeEntry();
			}
		}
		return out.toByteArray();
	}
}
