/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.StringReader;
import java.lang.invoke.MethodHandleProxies;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.ModInitializer;
import net.forbric.kernel.fabric.FabricModMetadataParser;
import net.forbric.kernel.fabric.KernelFabricLoader;
import net.forbric.kernel.fabric.KernelModContainer;

/**
 * A Fabric entrypoint written {@code Owner::method} or {@code Owner::<init>} runs with its mod's NeoForge shim
 * container active, exactly as one written as a class name does.
 *
 * <p>Such a value is bound to the entrypoint interface by {@code MethodHandleProxies.asInterfaceInstance}, and the
 * proxy class that makes is defined in the INTERFACE's loader — the kernel's own, parent of the game loader — not in
 * the mod's. The entrypoint driver handed that proxy's loader to {@link KernelForeignShimContext}, and that loader
 * cannot see NeoForge or the runtime half: so a mod whose first entrypoint was a method reference never got a
 * container at all (the miss was cached against its id, silently — fabric-networking-api-v1's three entrypoints are
 * all of this form), and one whose method reference came after a class entrypoint failed twice per entrypoint to set
 * and clear the container it did have (minimega's {@code MinimegaClient::onInitializeClient}: two Caught WARNs).
 *
 * <p>The game loader here is a child-first loader holding the mod's classes beside minimal stand-ins, under their
 * real names, of what the shim calls: NeoForge's {@code BusBuilder}, {@code ModContainer} and
 * {@code ModLoadingContext}, and the runtime half's {@code KernelContainers}. None of them is on the test class path,
 * which is what makes the kernel's loader blind to them, as it is in the game.
 */
@ResourceLock("KernelFabricEcosystem")
@ResourceLock("system-properties")
class ForeignShimMethodRefTest {
	@TempDir Path directory;

	private static final Map<String, String> SOURCES = Map.of(
			"net/neoforged/bus/api/BusBuilder.java", """
					package net.neoforged.bus.api;
					public final class BusBuilder {
						public static BusBuilder builder() { return new BusBuilder(); }
						public BusBuilder markerType(Class<?> type) { return this; }
						public BusBuilder allowPerPhasePost() { return this; }
						public Object build() { return new Object(); }
					}""",
			"net/neoforged/fml/event/IModBusEvent.java", """
					package net.neoforged.fml.event;
					public interface IModBusEvent {}""",
			"net/neoforged/fml/ModContainer.java", """
					package net.neoforged.fml;
					public class ModContainer {
						private final String id;
						public ModContainer(String id) { this.id = id; }
						public String getModId() { return id; }
					}""",
			"net/neoforged/fml/ModLoadingContext.java", """
					package net.neoforged.fml;
					public final class ModLoadingContext {
						private static final ModLoadingContext INSTANCE = new ModLoadingContext();
						private ModContainer active;
						public static ModLoadingContext get() { return INSTANCE; }
						public void setActiveContainer(ModContainer container) { active = container; }
						public ModContainer getActiveContainer() { return active; }
					}""",
			"net/forbric/kernel/runtime/KernelContainers.java", """
					package net.forbric.kernel.runtime;
					public final class KernelContainers {
						public static Object container(String id, Object bus, java.nio.file.Path root) {
							return new net.neoforged.fml.ModContainer(id);
						}
					}""",
			"probe/Seen.java", """
					package probe;
					public final class Seen {
						public static final java.util.List<String> LOG = new java.util.ArrayList<>();
						public static void note(String who) {
							net.neoforged.fml.ModContainer active = net.neoforged.fml.ModLoadingContext.get().getActiveContainer();
							LOG.add(who + "=" + (active == null ? "none" : active.getModId()));
						}
					}""",
			"probe/Init.java", """
					package probe;
					public class Init {
						public void run() { Seen.note("Init::run"); }
					}""",
			"probe/Statics.java", """
					package probe;
					public final class Statics {
						public static void boot() { Seen.note("Statics::boot"); }
					}""",
			"probe/Factory.java", """
					package probe;
					public class Factory {
						public Factory() { Seen.note("Factory::<init>"); }
					}""",
			"probe/Later.java", """
					package probe;
					public class Later implements net.fabricmc.api.ModInitializer {
						public void onInitialize() { Seen.note("Later"); }
					}""");

	@BeforeEach @AfterEach void reset() {
		KernelForeignShimContext.reset();
		System.clearProperty(KernelForeignShimContext.SWITCH);
	}

	/** An instance method reference: the shape whose proxy is defined in the interface's loader, not the mod's. */
	@Test void aMethodReferenceEntrypointRunsWithItsModsContainer() throws Exception {
		ClassLoader game = game();
		KernelFabricLoader loader = loader(game);
		register(loader, "probe", "probe.Init::run");
		loader.freeze();

		assertEquals(1, invokeMain(loader));

		assertEquals(List.of("Init::run=probe"), seen(game));
		assertTrue(KernelForeignShimContext.handedOut().containsKey("probe"), KernelForeignShimContext.handedOut().toString());
	}

	/**
	 * fabric-networking-api-v1's shape: the mod's FIRST entrypoint is a method reference. The miss used to be cached
	 * against the mod's id, so its later class entrypoint, resolved through the right loader, went without too.
	 */
	@Test void aModWhoseFirstEntrypointIsAMethodReferenceKeepsItsContainerForTheRest() throws Exception {
		ClassLoader game = game();
		KernelFabricLoader loader = loader(game);
		register(loader, "netlike", "probe.Statics::boot", "probe.Later");
		loader.freeze();

		assertEquals(2, invokeMain(loader));

		assertEquals(List.of("Statics::boot=netlike", "Later=netlike"), seen(game));
		assertTrue(KernelForeignShimContext.handedOut().containsKey("netlike"), KernelForeignShimContext.handedOut().toString());
	}

	/**
	 * minimega's shape: a class entrypoint first, which minted the container through the mod's loader, then a
	 * constructor reference — whose set and clear of that container went through the proxy's loader and each failed.
	 * No {@code @ExpectCaught}: either failure fails this test.
	 */
	@Test void aConstructorReferenceAfterAClassEntrypointSetsTheContainerItAlreadyHas() throws Exception {
		ClassLoader game = game();
		KernelFabricLoader loader = loader(game);
		register(loader, "minilike", "probe.Later", "probe.Factory::<init>");
		loader.freeze();

		assertEquals(2, invokeMain(loader));

		assertEquals(List.of("Later=minilike", "Factory::<init>=minilike"), seen(game));
	}

	/** The premise, so the tests above stay about what they say: the proxy really is not the mod's class. */
	@Test void theProxyAMethodReferenceBecomesIsDefinedOutsideTheModsLoader() throws Exception {
		ClassLoader game = game();
		KernelFabricLoader loader = loader(game);
		register(loader, "probe", "probe.Init::run");
		loader.freeze();

		ModInitializer entrypoint = loader.getEntrypointContainers("main", ModInitializer.class).getFirst().getEntrypoint();

		assertTrue(MethodHandleProxies.isWrapperInstance(entrypoint));
		assertSame(ModInitializer.class.getClassLoader(), entrypoint.getClass().getClassLoader());
		assertSame(game, loader.entrypointLoader());
	}

	/**
	 * A loader that cannot see the runtime is not an answer about the mod: asked through one first, the mod still gets
	 * its container when asked through one that can. The miss used to be cached against the mod's id for good.
	 */
	@Test void aLoaderThatCannotSeeTheRuntimeDoesNotCostTheModItsContainer() throws Exception {
		ClassLoader game = game();

		assertNull(KernelForeignShimContext.identityFor(ModInitializer.class.getClassLoader(), "blindfirst"));
		KernelModLoader.NeoIdentity identity = KernelForeignShimContext.identityFor(game, "blindfirst");

		assertNotNull(identity, "minted through the loader that sees the runtime");
		assertSame(identity, KernelForeignShimContext.identityFor(game, "blindfirst"), "and then kept");
		assertEquals(List.of("blindfirst"), List.copyOf(KernelForeignShimContext.handedOut().keySet()));
	}

	/** The switch still puts back NeoForge's fallback, for a method reference as for anything else. */
	@Test void theSwitchStillTurnsItOff() throws Exception {
		ClassLoader game = game();
		KernelFabricLoader loader = loader(game);
		register(loader, "probe", "probe.Init::run");
		loader.freeze();
		System.setProperty(KernelForeignShimContext.SWITCH, "off");

		assertEquals(1, invokeMain(loader));

		assertEquals(List.of("Init::run=none"), seen(game));
		assertTrue(KernelForeignShimContext.handedOut().isEmpty());
	}

	private ClassLoader game() throws IOException {
		Path src = directory.resolve("src");
		Path out = directory.resolve("classes");
		List<String> args = new ArrayList<>(List.of("-d", out.toString(), "-cp", location(ModInitializer.class)));
		for (Map.Entry<String, String> e : SOURCES.entrySet()) {
			Path file = src.resolve(e.getKey());
			Files.createDirectories(file.getParent());
			Files.writeString(file, e.getValue());
			args.add(file.toString());
		}
		JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
		assertEquals(0, javac.run(null, null, null, args.toArray(new String[0])), "stand-ins compile");
		return new ChildFirst(out.toUri().toURL(), getClass().getClassLoader());
	}

	private static String location(Class<?> type) {
		try {
			return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
		} catch (java.net.URISyntaxException e) {
			throw new IllegalStateException(e);
		}
	}

	/** The game loader: the stand-ins and the mod's classes win over anything of the same name further up. */
	private static final class ChildFirst extends URLClassLoader {
		ChildFirst(URL classes, ClassLoader parent) {
			super(new URL[] {classes}, parent);
		}

		@Override
		protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
			if (!name.startsWith("net.neoforged.") && !name.startsWith("net.forbric.kernel.runtime.")
					&& !name.startsWith("probe.")) {
				return super.loadClass(name, resolve);
			}
			synchronized (getClassLoadingLock(name)) {
				Class<?> c = findLoadedClass(name);
				if (c == null) c = findClass(name);
				if (resolve) resolveClass(c);
				return c;
			}
		}
	}

	@SuppressWarnings("unchecked")
	private static List<String> seen(ClassLoader game) throws Exception {
		return List.copyOf((List<String>) Class.forName("probe.Seen", true, game).getField("LOG").get(null));
	}

	private KernelFabricLoader loader(ClassLoader game) throws Exception {
		var constructor = KernelFabricLoader.class.getDeclaredConstructor(EnvType.class, Path.class, Path.class, String[].class, String.class);
		constructor.setAccessible(true);
		KernelFabricLoader loader = constructor.newInstance(EnvType.SERVER, directory, directory.resolve("config"), new String[0], "26.2");
		Field gameLoader = KernelFabricLoader.class.getDeclaredField("gameLoader");
		gameLoader.setAccessible(true);
		gameLoader.set(loader, game);
		return loader;
	}

	private static int invokeMain(KernelFabricLoader loader) throws Exception {
		Field active = KernelFabricEcosystem.class.getDeclaredField("loader");
		active.setAccessible(true);
		Object previous = active.get(null);
		try {
			active.set(null, loader);
			return KernelFabricEcosystem.invokeEntrypoints("main", ModInitializer.class, ModInitializer::onInitialize);
		} finally {
			active.set(null, previous);
		}
	}

	private static void register(KernelFabricLoader loader, String id, String... values) {
		StringBuilder list = new StringBuilder();
		for (String value : values) list.append(list.isEmpty() ? "" : ",").append('"').append(value).append('"');
		String json = "{\"schemaVersion\":1,\"id\":\"" + id + "\",\"version\":\"1\",\"entrypoints\":{\"main\":[" + list + "]}}";
		loader.register(new KernelModContainer(FabricModMetadataParser.read(new StringReader(json)), null, null));
	}
}
