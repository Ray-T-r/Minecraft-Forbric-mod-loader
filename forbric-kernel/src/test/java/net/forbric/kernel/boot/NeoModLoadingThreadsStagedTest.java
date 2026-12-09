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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.api.ForeignType;
import net.forbric.api.ModCatalog;
import net.forbric.api.ModPresence;
import net.forbric.api.Side;
import net.forbric.api.UnifiedDependency;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import net.forbric.kernel.classloading.ForbricClassLoader;

/**
 * NeoForge mods are constructed, and take their setup phases, on NeoForge's own {@code modloading-worker} threads with
 * their own mod active in {@code ModLoadingContext} there, a mod only after the mods it requires — on the real NeoForge
 * carrier (26.2.0.93).
 *
 * <p>Native NeoForge's {@code ModLoader.constructMods} and {@code dispatchParallelEvent} hand every container to
 * {@code ModWorkManager.parallelExecutor()}, whose threads are named {@code modloading-worker-<n>}; on the native .93
 * server every probe mod's constructor, {@code FMLConstructModEvent} and setup listener ran on {@code modloading-worker-0}
 * (Stage 4 C5 lane THR, VERIFY run 2's C-7). The kernel ran them on the caller's thread — {@code main}, or the render
 * thread on a client — one mod after another.
 */
@ResourceLock("ModCatalog")
class NeoModLoadingThreadsStagedTest {
	private static final Path STAGED = TestFixtures.stagedRoot().normalize();
	private static final String PREFIX = "forbric.thrtest.";
	private static final List<String> IDS = List.of("thrtest_lib", "thrtest_dep", "thrtest_free");

	@AfterEach
	void reset() throws Exception {
		MultiLoaderArbiter.reset();
		System.clearProperty(KernelLifecycle.PER_MOD_TASKS_SWITCH);
		RegistrationStop.takePending(RegistrationStop.CONSTRUCTION);
		Field stopping = RegistrationStop.class.getDeclaredField("stopping");
		stopping.setAccessible(true);
		stopping.set(null, null);
		for (String key : Set.copyOf(System.getProperties().stringPropertyNames())) {
			if (key.startsWith(PREFIX)) System.clearProperty(key);
		}
	}

	@Test
	void eachModIsConstructedOnAModloadingWorkerWithItsOwnContainerActive() throws Exception {
		ClassLoader game = game();
		ModPresence.publishForgeFamily(List.of(declared("thrtest_lib"),
				declared("thrtest_dep", new UnifiedDependency("thrtest_lib", "*", true)), declared("thrtest_free")));
		try {
			KernelModLoader.constructMods(game, List.of(modsJar), Side.DEDICATED_SERVER);
		} finally {
			ModPresence.publishForgeFamily(List.of());
		}

		String caller = Thread.currentThread().getName();
		for (String id : IDS) {
			String thread = System.getProperty(PREFIX + id + ".thread");
			assertTrue(thread != null, id + "'s constructor ran");
			assertNotEquals(caller, thread, id + " is not constructed on the caller's thread");
			assertTrue(thread.startsWith("modloading-worker"),
					id + " is constructed on NeoForge's modloading-worker pool, as natively: " + thread);
			assertEquals(id, System.getProperty(PREFIX + id + ".active"),
					"ModLoadingContext on that worker names the mod being constructed");
		}
		assertEquals("true", System.getProperty(PREFIX + "thrtest_dep.libFirst"),
				"a mod is constructed only after the mod it requires");
	}

	@Test
	void aSetupPhaseReachesEachModOnAModloadingWorkerWithItsOwnContainerActive() throws Exception {
		ClassLoader game = game();
		// thrtest_dep requires thrtest_lib: the phase waits by the dependency order this construction computes.
		ModPresence.publishForgeFamily(List.of(declared("thrtest_lib"),
				declared("thrtest_dep", new UnifiedDependency("thrtest_lib", "*", true)), declared("thrtest_free")));
		try {
			KernelModLoader.constructMods(game, List.of(modsJar), Side.DEDICATED_SERVER);
		} finally {
			ModPresence.publishForgeFamily(List.of());
		}
		Map<String, KernelModLoader.NeoIdentity> mods = KernelModLoader.publishedNeoMods();
		assertEquals(Set.copyOf(IDS), mods.keySet(), "every mod of the jar is published");

		Class<?> setup = Class.forName("net.neoforged.fml.event.lifecycle.FMLCommonSetupEvent", false, game);
		Class<?> context = Class.forName("net.neoforged.fml.ModLoadingContext", false, game);
		Map<String, String> threads = new ConcurrentHashMap<>();
		Map<String, String> active = new ConcurrentHashMap<>();
		Map<String, String> libFinished = new ConcurrentHashMap<>();
		for (Map.Entry<String, KernelModLoader.NeoIdentity> mod : mods.entrySet()) {
			Object bus = mod.getValue().bus();
			Consumer<Object> listener = event -> {
				// Before anything else: had the mod it requires finished taking the phase when this one started?
				if (mod.getKey().equals("thrtest_dep")) libFinished.put("atDepStart", String.valueOf(libFinished.containsKey("lib")));
				threads.put(mod.getKey(), Thread.currentThread().getName());
				try {
					Object here = context.getMethod("get").invoke(null);
					active.put(mod.getKey(), (String) context.getMethod("getActiveNamespace").invoke(here));
					// Long enough that a dependent started at the same time would see this one unfinished.
					if (mod.getKey().equals("thrtest_lib")) {
						Thread.sleep(100);
						libFinished.put("lib", "true");
					}
				} catch (ReflectiveOperationException | InterruptedException e) {
					throw new IllegalStateException(e);
				}
			};
			Class.forName("net.neoforged.bus.api.IEventBus", false, game).getMethod("addListener", Class.class, Consumer.class)
					.invoke(bus, setup, listener);
		}

		Object fired = Class.forName("net.forbric.kernel.runtime.KernelNeoSetup", true, game)
				.getMethod("firePhase", Map.class, ForeignType.class, String.class)
				.invoke(null, mods, ForeignType.FML_COMMON_SETUP_EVENT, "common setup");

		assertEquals(IDS.size(), fired, "the phase reached every mod");
		String caller = Thread.currentThread().getName();
		for (String id : IDS) {
			assertNotEquals(caller, threads.get(id), id + "'s setup listener does not run on the caller's thread");
			assertTrue(threads.get(id).startsWith("modloading-worker"),
					id + "'s setup listener runs on NeoForge's modloading-worker pool, as natively: " + threads);
			assertEquals(id, active.get(id), "with its own container active on that worker");
		}
		assertEquals("true", libFinished.get("atDepStart"),
				"a mod takes the phase only after the mod it requires has finished taking it, as natively a container's "
						+ "task waits for its dependencies' (review THR wave 2d, F4a)");
	}

	/**
	 * Each mod's bus takes {@code NewRegistryEvent} with that mod active in {@code ModLoadingContext}, and nothing is left
	 * active after: natively {@code RegistryManager.postNewRegistryEvent} posts it through
	 * {@code ModLoader.postEventWrapContainerInModOrder} (measured on the native .93 server, Stage 4 C5 lane THR). Run, not
	 * read off the bytecode: a kernel that calls the setter with no container passes a shape check (review THR wave 2d, F3).
	 */
	@Test
	// This loader has the NeoForge carrier and no game jar, so filling the event afterwards finds no Registry class: the
	// kernel reports that and goes on, and delivery to the buses, which is what this checks, has already happened.
	void newRegistryEventReachesEachBusWithItsOwnModActive() throws Exception {
		ClassLoader game = game();
		KernelModLoader.constructMods(game, List.of(modsJar), Side.DEDICATED_SERVER);
		Map<String, KernelModLoader.NeoIdentity> mods = KernelModLoader.publishedNeoMods();
		assertEquals(Set.copyOf(IDS), mods.keySet(), "every mod of the jar is published");

		Class<?> newRegistry = Class.forName("net.neoforged.neoforge.registries.NewRegistryEvent", false, game);
		Class<?> context = Class.forName("net.neoforged.fml.ModLoadingContext", false, game);
		Map<String, String> active = new ConcurrentHashMap<>();
		List<Object> buses = new java.util.ArrayList<>();
		for (Map.Entry<String, KernelModLoader.NeoIdentity> mod : mods.entrySet()) {
			Object bus = mod.getValue().bus();
			buses.add(bus);
			Consumer<Object> listener = event -> {
				try {
					Object here = context.getMethod("get").invoke(null);
					active.put(mod.getKey(), (String) context.getMethod("getActiveNamespace").invoke(here));
				} catch (ReflectiveOperationException e) {
					throw new IllegalStateException(e);
				}
			};
			Class.forName("net.neoforged.bus.api.IEventBus", false, game).getMethod("addListener", Class.class, Consumer.class)
					.invoke(bus, newRegistry, listener);
		}

		// After delivery the phase fills the event, and NewRegistryEvent.fill needs the game (net.minecraft.core.Registry),
		// which this loader does not have. Since lane STOP a fill that cannot run ends the phase, as natively, instead of
		// being logged and skipped; so the phase ends here in exactly that way, after every bus has taken the event.
		System.setProperty("forbric.modifyRegistriesEvent", "off");
		java.lang.reflect.InvocationTargetException ended;
		try {
			java.lang.reflect.Method post = Class.forName("net.forbric.kernel.runtime.KernelNeoRegistries", true, game)
					.getMethod("postNewRegistryEvent", List.class);
			ended = org.junit.jupiter.api.Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class,
					() -> post.invoke(null, buses), "the fill has no game to run on here");
		} finally {
			System.clearProperty("forbric.modifyRegistriesEvent");
		}
		assertTrue(ended.getCause() instanceof NoClassDefFoundError missing
						&& String.valueOf(missing.getMessage()).startsWith("net/minecraft/"),
				"the phase ends at the fill, for want of the game, not in the delivery: " + ended.getCause());

		assertEquals(Set.copyOf(IDS), active.keySet(), "every bus took the event");
		for (String id : IDS) {
			assertEquals(id, active.get(id), id + "'s NewRegistryEvent listener runs with its own mod active, as natively");
		}
		Object here = context.getMethod("get").invoke(null);
		assertEquals("minecraft", context.getMethod("getActiveNamespace").invoke(here),
				"no mod is left active on the caller's thread after the phase");
	}

	/**
	 * Native NeoForge runs one task per mod during "Mod Construction" ({@code constructor -> @EventBusSubscriber ->
	 * FMLConstructModEvent}), and a dependent mod's task waits for that entire task to complete before its constructor
	 * begins. Under three global passes, the dependent's constructor ran before the dependency's subscriber {@code <clinit>}
	 * and {@code FMLConstructModEvent} listener.
	 */
	@Test
	void aDependentsConstructorSeesItsDependencysSubscriberAndConstructEventAlreadyRun(@TempDir Path tmp) throws Exception {
		Path jar = perModOrderJar(tmp.resolve("permod.jar"), "pm", "pm_lib", "pm_dep", false);
		withSovereignGameLoader(List.of(jar), List.of(
				declared("pm_lib"),
				declared("pm_dep", new UnifiedDependency("pm_lib", "*", true))), cl -> {
			KernelLifecycle.constructNeoForgeMods(cl, List.of(jar), Side.DEDICATED_SERVER);
		});

		assertEquals("ready", System.getProperty(PREFIX + "pm.dep.sawLibSub"),
				"dependent constructor must see its dependency's @EventBusSubscriber <clinit> already initialized");
		assertEquals("ready", System.getProperty(PREFIX + "pm.dep.sawLibConstruct"),
				"dependent constructor must see its dependency's FMLConstructModEvent listener already run");
		assertTrue(String.valueOf(System.getProperty(PREFIX + "pm.lib.sub.thread")).startsWith("modloading-worker"),
				"dependency subscriber <clinit> runs on modloading-worker: " + System.getProperty(PREFIX + "pm.lib.sub.thread"));
		assertEquals("pm_lib", System.getProperty(PREFIX + "pm.lib.sub.active"),
				"dependency subscriber <clinit> sees its own mod active");
		assertTrue(String.valueOf(System.getProperty(PREFIX + "pm.lib.construct.thread")).startsWith("modloading-worker"),
				"dependency FMLConstructModEvent runs on modloading-worker: " + System.getProperty(PREFIX + "pm.lib.construct.thread"));
		assertEquals("pm_lib", System.getProperty(PREFIX + "pm.lib.construct.active"),
				"dependency FMLConstructModEvent sees its own mod active");
		assertTrue(String.valueOf(System.getProperty(PREFIX + "pm.lib.deferred.thread")).startsWith("modloading-sync-worker"),
				"FMLConstructModEvent deferred work drains on modloading-sync-worker: " + System.getProperty(PREFIX + "pm.lib.deferred.thread"));
	}

	/**
	 * A NeoForge mod declaring no {@code @Mod} class still gets its own per-mod construction task (subscriber wiring
	 * followed by {@code FMLConstructModEvent}) in dependency order, so a dependent's constructor sees its state ready.
	 */
	@Test
	void aDependentOfAClasslessModSeesItsSubscriberAndConstructEventAlreadyRun(@TempDir Path tmp) throws Exception {
		Path libJar = classlessLibJar(tmp.resolve("cl-lib.jar"), "cl", "cl_lib");
		Path depJar = dependentModJar(tmp.resolve("cl-dep.jar"), "cl", "cl_dep", "cl_lib");
		withSovereignGameLoader(List.of(libJar, depJar), List.of(
				declared("cl_lib"),
				declared("cl_dep", new UnifiedDependency("cl_lib", "*", true))), cl -> {
			KernelLifecycle.constructNeoForgeMods(cl, List.of(libJar, depJar), Side.DEDICATED_SERVER);
		});

		assertEquals("ready", System.getProperty(PREFIX + "cl.dep.sawLibSub"),
				"dependent constructor must see its classless dependency's @EventBusSubscriber <clinit> already run");
		assertEquals("ready", System.getProperty(PREFIX + "cl.dep.sawLibConstruct"),
				"dependent constructor must see its classless dependency's FMLConstructModEvent already run");
		assertEquals("cl_lib", System.getProperty(PREFIX + "cl.lib.sub.active"),
				"classless mod subscriber runs with its own container active");
		assertEquals("cl_lib", System.getProperty(PREFIX + "cl.lib.construct.active"),
				"classless mod FMLConstructModEvent runs with its own container active");
	}

	/**
	 * {@code -Dforbric.neoPerModTasks=off} returns NeoForge construction to the three global passes (all constructors,
	 * then all subscribers, then all {@code FMLConstructModEvent} listeners), reproducing the pre-fix order.
	 */
	@Test
	void perModTasksOffRestoresTheLegacyThreePassOrder(@TempDir Path tmp) throws Exception {
		System.setProperty(KernelLifecycle.PER_MOD_TASKS_SWITCH, "off");
		Path jar = perModOrderJar(tmp.resolve("offmod.jar"), "off", "off_lib", "off_dep", false);
		withSovereignGameLoader(List.of(jar), List.of(
				declared("off_lib"),
				declared("off_dep", new UnifiedDependency("off_lib", "*", true))), cl -> {
			KernelLifecycle.constructNeoForgeMods(cl, List.of(jar), Side.DEDICATED_SERVER);
		});

		assertEquals("null", System.getProperty(PREFIX + "off.dep.sawLibSub"),
				"with neoPerModTasks=off, dependent constructor runs before dependency's subscriber <clinit>");
		assertEquals("null", System.getProperty(PREFIX + "off.dep.sawLibConstruct"),
				"with neoPerModTasks=off, dependent constructor runs before dependency's FMLConstructModEvent");
		assertEquals("ready", System.getProperty(PREFIX + "off.lib.sub.state"),
				"subscriber still runs in pass 2");
		assertEquals("ready", System.getProperty(PREFIX + "off.lib.construct.state"),
				"FMLConstructModEvent still runs in pass 3");
		assertTrue(String.valueOf(System.getProperty(PREFIX + "off.lib.deferred.thread")).startsWith("modloading-sync-worker"),
				"deferred queue still drains on modloading-sync-worker");
	}

	/**
	 * A mod whose constructor throws skips its own subscribers and {@code FMLConstructModEvent}, while healthy mods still
	 * complete their construction tasks; then "Mod Construction" stops the boot with NeoForge's {@code ModLoadingException}
	 * before the construction deferred queue drains.
	 */
	@Test
	void aFailingConstructorSkipsItsOwnSubscribersAndConstructEventAndStopsTheBoot(@TempDir Path tmp) throws Exception {
		Path badJar = failingBadModJar(tmp.resolve("fail-bad.jar"), "fc", "fc_bad");
		Path okJar = healthySiblingJar(tmp.resolve("fail-ok.jar"), "fc", "fc_ok");
		Throwable[] caught = new Throwable[1];
		Class<?>[] mle = new Class<?>[1];
		withSovereignGameLoader(List.of(badJar, okJar), List.of(
				declaredIn("fc_bad", "fail-bad.jar"),
				declaredIn("fc_ok", "fail-ok.jar")), cl -> {
			mle[0] = Class.forName(RegistrationStop.MOD_LOADING_EXCEPTION, false, cl);
			caught[0] = assertThrows(Throwable.class,
					() -> KernelLifecycle.constructNeoForgeMods(cl, List.of(badJar, okJar), Side.DEDICATED_SERVER));
		});

		assertEquals(mle[0], caught[0].getClass(), "stops with NeoForge's ModLoadingException: " + caught[0]);
		assertNull(System.getProperty(PREFIX + "fc.bad.sub.state"),
				"a mod whose constructor threw must not initialise its @EventBusSubscriber");
		assertNull(System.getProperty(PREFIX + "fc.bad.construct.state"),
				"a mod whose constructor threw must not receive FMLConstructModEvent");
		assertEquals("ready", System.getProperty(PREFIX + "fc.ok.sub.state"),
				"an independent healthy mod still runs its subscriber");
		assertEquals("ready", System.getProperty(PREFIX + "fc.ok.construct.state"),
				"an independent healthy mod still receives FMLConstructModEvent");
		assertNull(System.getProperty(PREFIX + "fc.ok.deferred.thread"),
				"deferred work must not run when Mod Construction stops on a failure");
	}

	/**
	 * A mod whose {@code @EventBusSubscriber} static initialiser throws skips its own {@code FMLConstructModEvent} and
	 * stops "Mod Construction" with NeoForge's {@code ModLoadingException}.
	 */
	@Test
	void aFailingSubscriberSkipsItsOwnConstructEventAndStopsTheBoot(@TempDir Path tmp) throws Exception {
		Path jar = failingSubscriberJar(tmp.resolve("fail-sub.jar"), "fs", "fs_bad");
		Throwable[] caught = new Throwable[1];
		Class<?>[] mle = new Class<?>[1];
		withSovereignGameLoader(List.of(jar), List.of(declared("fs_bad")), cl -> {
			mle[0] = Class.forName(RegistrationStop.MOD_LOADING_EXCEPTION, false, cl);
			caught[0] = assertThrows(Throwable.class,
					() -> KernelLifecycle.constructNeoForgeMods(cl, List.of(jar), Side.DEDICATED_SERVER));
		});

		assertEquals(mle[0], caught[0].getClass(), "stops with NeoForge's ModLoadingException: " + caught[0]);
		assertNull(System.getProperty(PREFIX + "fs.bad.construct.state"),
				"a mod whose @EventBusSubscriber threw must not receive FMLConstructModEvent");
	}

	/**
	 * A mod whose {@code FMLConstructModEvent} listener throws stops "Mod Construction" with NeoForge's
	 * {@code ModLoadingException} before the construction deferred queue drains.
	 */
	@Test
	void aFailingConstructEventListenerStopsModConstructionBeforeDeferredWork(@TempDir Path tmp) throws Exception {
		Path badJar = failingConstructEventJar(tmp.resolve("fail-ce.jar"), "fce", "fce_bad");
		Path okJar = healthySiblingJar(tmp.resolve("ok-ce.jar"), "fce", "fce_ok");
		Throwable[] caught = new Throwable[1];
		Class<?>[] mle = new Class<?>[1];
		withSovereignGameLoader(List.of(badJar, okJar), List.of(
				declaredIn("fce_bad", "fail-ce.jar"),
				declaredIn("fce_ok", "ok-ce.jar")), cl -> {
			mle[0] = Class.forName(RegistrationStop.MOD_LOADING_EXCEPTION, false, cl);
			caught[0] = assertThrows(Throwable.class,
					() -> KernelLifecycle.constructNeoForgeMods(cl, List.of(badJar, okJar), Side.DEDICATED_SERVER));
		});

		assertEquals(mle[0], caught[0].getClass(), "stops with NeoForge's ModLoadingException: " + caught[0]);
		assertEquals("ready", System.getProperty(PREFIX + "fce.ok.construct.state"),
				"an independent healthy mod still receives FMLConstructModEvent");
		assertNull(System.getProperty(PREFIX + "fce.ok.deferred.thread"),
				"construction deferred queue must not drain when an FMLConstructModEvent listener threw");
	}

	@FunctionalInterface
	private interface LoaderAction {
		void run(ClassLoader cl) throws Exception;
	}

	/**
	 * Runs {@code action} against a fresh {@link ForbricClassLoader} over the staged NeoForge carrier, runtime classes and
	 * {@code jars}, restoring {@link KernelModContainerFactory}'s memoised methods and {@link ModPresence} / {@link ModCatalog}.
	 */
	private static void withSovereignGameLoader(List<Path> jars, List<DiscoveredMod> presence, LoaderAction action)
			throws Exception {
		clearContainerFactoryMemos();
		List<ModCatalog.Entry> previousCatalog = ModCatalog.everything();
		ModCatalog.publish(presence.stream().map(m -> new ModCatalog.Entry(
				Ecosystem.NEOFORGE, m.getId(), m.getId(), m.getVersion(), "", List.of(), m.getSource(), "", "")).toList());
		ModPresence.publishForgeFamily(presence);
		ForbricClassLoader cl = sovereignLoader(jars.toArray(Path[]::new));
		try (URLClassLoader libs = (URLClassLoader) cl.getParent(); ForbricClassLoader owned = cl) {
			PassiveSeeder.seedNeoForgeModList(owned);
			Class.forName("net.neoforged.fml.ModLoader", true, owned).getMethod("clearLoadingIssues").invoke(null);
			action.run(owned);
		} finally {
			ModPresence.publishForgeFamily(List.of());
			ModCatalog.publish(previousCatalog);
			clearContainerFactoryMemos();
		}
	}

	private static void clearContainerFactoryMemos() throws Exception {
		for (String memo : new String[] {"containerMethod", "modInfoMethod", "minecraftMethod"}) {
			Field field = KernelModContainerFactory.class.getDeclaredField(memo);
			field.setAccessible(true);
			field.set(null, null);
		}
	}

	private static final java.util.regex.Pattern ARTIFACT_PATH =
			java.util.regex.Pattern.compile("\"artifact\"\\s*:\\s*\\{[^}]*?\"path\"\\s*:\\s*\"([^\"]+)\"");

	private static ForbricClassLoader sovereignLoader(Path... modJars) throws Exception {
		Path compiled = Path.of(System.getProperty("forbric.testRuntimeClasses", "build/classes/java/runtime"));
		Path neo = STAGED.resolve(TestFixtures.NEO_CARRIER_JAR);
		TestFixtures.requireFiles(Fixture.STAGED, "staged runtime classes/carrier absent", neo);
		TestFixtures.require(Fixture.GAME_SIDE, Files.isDirectory(compiled), "staged runtime classes/carriers absent");
		Path root = TestFixtures.minecraftDir().resolve("libraries");
		Path version = root.resolveSibling("versions/26.2/26.2.json");
		TestFixtures.require(Fixture.MC_LIBRARIES, Files.isRegularFile(version), "no local Minecraft 26.2 version JSON");
		List<URL> libraries = new java.util.ArrayList<>();
		java.util.regex.Matcher artifact = ARTIFACT_PATH.matcher(Files.readString(version));
		while (artifact.find()) {
			Path jar = root.resolve(artifact.group(1));
			if (Files.isRegularFile(jar)) libraries.add(jar.toUri().toURL());
		}
		URLClassLoader libs = new URLClassLoader(libraries.toArray(URL[]::new),
				NeoModLoadingThreadsStagedTest.class.getClassLoader());
		Set<URL> urls = new LinkedHashSet<>(List.of(compiled.toUri().toURL(), neo.toUri().toURL()));
		for (Path modJar : modJars) urls.add(modJar.toUri().toURL());
		return new ForbricClassLoader(urls.toArray(URL[]::new), libs);
	}

	private static Path perModOrderJar(Path jar, String tag, String libId, String depId, boolean libThrows) throws IOException {
		Files.createDirectories(jar.getParent());
		String toml = "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "[[mods]]\nmodId=\"" + libId + "\"\nversion=\"1.0\"\n"
				+ "[[mods]]\nmodId=\"" + depId + "\"\nversion=\"1.0\"\n"
				+ "[[dependencies." + depId + "]]\nmodId=\"" + libId + "\"\ntype=\"required\"\nversionRange=\"[1,)\"\n";
		String pkg = "thrtest_" + tag + "/";
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			KernelModLoaderDeclaredTest.put(zip, "META-INF/neoforge.mods.toml", toml);
			putClass(zip, pkg + "LibMod", plainModClass(pkg + "LibMod", libId, libThrows, 60L, null, null));
			putClass(zip, pkg + "LibDeferred", deferredRunnable(pkg + "LibDeferred", PREFIX + tag + ".lib.deferred.thread"));
			putClass(zip, pkg + "LibSub", subscriberClass(pkg + "LibSub", libId, PREFIX + tag + ".lib", pkg + "LibDeferred", false));
			putClass(zip, pkg + "DepMod", dependentReaderModClass(pkg + "DepMod", depId,
					PREFIX + tag + ".lib.sub.state", PREFIX + tag + ".dep.sawLibSub",
					PREFIX + tag + ".lib.construct.state", PREFIX + tag + ".dep.sawLibConstruct"));
		}
		return jar;
	}

	private static Path classlessLibJar(Path jar, String tag, String libId) throws IOException {
		Files.createDirectories(jar.getParent());
		String toml = "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "[[mods]]\nmodId=\"" + libId + "\"\nversion=\"1.0\"\n";
		String pkg = "thrtest_" + tag + "/";
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			KernelModLoaderDeclaredTest.put(zip, "META-INF/neoforge.mods.toml", toml);
			putClass(zip, pkg + "LibDeferred", deferredRunnable(pkg + "LibDeferred", PREFIX + tag + ".lib.deferred.thread"));
			// Unnamed @EventBusSubscriber — exercises soleClasslessNeoModIn(jar) ownership too.
			putClass(zip, pkg + "ClasslessSub", subscriberClass(pkg + "ClasslessSub", null, PREFIX + tag + ".lib", pkg + "LibDeferred", false));
		}
		return jar;
	}

	private static Path dependentModJar(Path jar, String tag, String depId, String libId) throws IOException {
		Files.createDirectories(jar.getParent());
		String toml = "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "[[mods]]\nmodId=\"" + depId + "\"\nversion=\"1.0\"\n"
				+ "[[dependencies." + depId + "]]\nmodId=\"" + libId + "\"\ntype=\"required\"\nversionRange=\"[1,)\"\n";
		String pkg = "thrtest_" + tag + "/";
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			KernelModLoaderDeclaredTest.put(zip, "META-INF/neoforge.mods.toml", toml);
			putClass(zip, pkg + "DepMod", dependentReaderModClass(pkg + "DepMod", depId,
					PREFIX + tag + ".lib.sub.state", PREFIX + tag + ".dep.sawLibSub",
					PREFIX + tag + ".lib.construct.state", PREFIX + tag + ".dep.sawLibConstruct"));
		}
		return jar;
	}

	private static Path failingBadModJar(Path jar, String tag, String badId) throws IOException {
		Files.createDirectories(jar.getParent());
		String toml = "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "[[mods]]\nmodId=\"" + badId + "\"\nversion=\"1.0\"\n";
		String pkg = "thrtest_" + tag + "/";
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			KernelModLoaderDeclaredTest.put(zip, "META-INF/neoforge.mods.toml", toml);
			putClass(zip, pkg + "BadMod", plainModClass(pkg + "BadMod", badId, true, 0L, null, null));
			putClass(zip, pkg + "BadSub", subscriberClass(pkg + "BadSub", badId, PREFIX + tag + ".bad", null, false));
		}
		return jar;
	}

	private static Path healthySiblingJar(Path jar, String tag, String okId) throws IOException {
		Files.createDirectories(jar.getParent());
		String toml = "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "[[mods]]\nmodId=\"" + okId + "\"\nversion=\"1.0\"\n";
		String pkg = "thrtest_" + tag + "/";
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			KernelModLoaderDeclaredTest.put(zip, "META-INF/neoforge.mods.toml", toml);
			putClass(zip, pkg + "OkMod", plainModClass(pkg + "OkMod", okId, false, 0L, null, null));
			putClass(zip, pkg + "OkDeferred", deferredRunnable(pkg + "OkDeferred", PREFIX + tag + ".ok.deferred.thread"));
			putClass(zip, pkg + "OkSub", subscriberClass(pkg + "OkSub", okId, PREFIX + tag + ".ok", pkg + "OkDeferred", false));
		}
		return jar;
	}

	private static Path failingSubscriberJar(Path jar, String tag, String badId) throws IOException {
		Files.createDirectories(jar.getParent());
		String toml = "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "[[mods]]\nmodId=\"" + badId + "\"\nversion=\"1.0\"\n";
		String pkg = "thrtest_" + tag + "/";
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			KernelModLoaderDeclaredTest.put(zip, "META-INF/neoforge.mods.toml", toml);
			putClass(zip, pkg + "ConstructListener", constructConsumerClass(pkg + "ConstructListener", PREFIX + tag + ".bad.construct.state", false));
			putClass(zip, pkg + "BadSubMod", plainModClass(pkg + "BadSubMod", badId, false, 0L, pkg + "ConstructListener", null));
			putClass(zip, pkg + "BoomSub", subscriberClass(pkg + "BoomSub", badId, PREFIX + tag + ".bad", null, true));
		}
		return jar;
	}

	private static Path failingConstructEventJar(Path jar, String tag, String badId) throws IOException {
		Files.createDirectories(jar.getParent());
		String toml = "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "[[mods]]\nmodId=\"" + badId + "\"\nversion=\"1.0\"\n";
		String pkg = "thrtest_" + tag + "/";
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			KernelModLoaderDeclaredTest.put(zip, "META-INF/neoforge.mods.toml", toml);
			putClass(zip, pkg + "ThrowingConstructListener", constructConsumerClass(pkg + "ThrowingConstructListener", null, true));
			putClass(zip, pkg + "BadConstructMod", plainModClass(pkg + "BadConstructMod", badId, false, 0L, pkg + "ThrowingConstructListener", null));
		}
		return jar;
	}

	private static void putClass(ZipOutputStream zip, String internalName, byte[] bytes) throws IOException {
		zip.putNextEntry(new ZipEntry(internalName + ".class"));
		zip.write(bytes);
		zip.closeEntry();
	}

	/** {@code @Mod(modId)} whose constructor optionally sleeps, throws, or attaches a Consumer listener for FMLConstructModEvent. */
	private static byte[] plainModClass(String internalName, String modId, boolean throwInCtor, long sleepMs,
			String constructConsumerInternal, String markerProp) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		AnnotationVisitor mod = cw.visitAnnotation("Lnet/neoforged/fml/common/Mod;", true);
		mod.visit("value", modId);
		mod.visitEnd();
		String desc = constructConsumerInternal != null ? "(Lnet/neoforged/bus/api/IEventBus;)V" : "()V";
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", desc, null, new String[] {"java/lang/Exception"});
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		if (sleepMs > 0) {
			init.visitLdcInsn(sleepMs);
			init.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Thread", "sleep", "(J)V", false);
		}
		if (markerProp != null) {
			init.visitLdcInsn(markerProp);
			init.visitLdcInsn("ready");
			setProperty(init);
		}
		if (constructConsumerInternal != null) {
			init.visitVarInsn(Opcodes.ALOAD, 1);
			init.visitLdcInsn(org.objectweb.asm.Type.getObjectType("net/neoforged/fml/event/lifecycle/FMLConstructModEvent"));
			init.visitTypeInsn(Opcodes.NEW, constructConsumerInternal);
			init.visitInsn(Opcodes.DUP);
			init.visitMethodInsn(Opcodes.INVOKESPECIAL, constructConsumerInternal, "<init>", "()V", false);
			init.visitMethodInsn(Opcodes.INVOKEINTERFACE, "net/neoforged/bus/api/IEventBus", "addListener",
					"(Ljava/lang/Class;Ljava/util/function/Consumer;)V", true);
		}
		if (throwInCtor) {
			init.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException");
			init.visitInsn(Opcodes.DUP);
			init.visitLdcInsn("ctor boom for " + modId);
			init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "(Ljava/lang/String;)V", false);
			init.visitInsn(Opcodes.ATHROW);
		} else {
			init.visitInsn(Opcodes.RETURN);
		}
		init.visitMaxs(0, 0);
		init.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** {@code @Mod(modId)} whose constructor snapshots two system properties into two output keys (storing "null" when absent). */
	private static byte[] dependentReaderModClass(String internalName, String modId,
			String readSubKey, String writeSubKey, String readConstructKey, String writeConstructKey) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		AnnotationVisitor mod = cw.visitAnnotation("Lnet/neoforged/fml/common/Mod;", true);
		mod.visit("value", modId);
		mod.visitEnd();
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		copyPropertyOrNull(init, readSubKey, writeSubKey);
		copyPropertyOrNull(init, readConstructKey, writeConstructKey);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static void copyPropertyOrNull(MethodVisitor mv, String readKey, String writeKey) {
		mv.visitLdcInsn(writeKey);
		mv.visitLdcInsn(readKey);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty", "(Ljava/lang/String;)Ljava/lang/String;", false);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/String", "valueOf", "(Ljava/lang/Object;)Ljava/lang/String;", false);
		setProperty(mv);
	}

	/**
	 * {@code @EventBusSubscriber} whose {@code <clinit>} sets {@code propBase + ".sub.{state,thread,active}"} (or throws),
	 * and whose {@code @SubscribeEvent public static void onConstruct(FMLConstructModEvent)} sets
	 * {@code propBase + ".construct.{state,thread,active}"} and optionally calls {@code enqueueWork}.
	 */
	private static byte[] subscriberClass(String internalName, String modId, String propBase,
			String deferredRunnableInternal, boolean throwInClinit) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		AnnotationVisitor ebs = cw.visitAnnotation("Lnet/neoforged/fml/common/EventBusSubscriber;", true);
		if (modId != null) ebs.visit("modid", modId);
		ebs.visitEnd();

		MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
		clinit.visitCode();
		if (throwInClinit) {
			clinit.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException");
			clinit.visitInsn(Opcodes.DUP);
			clinit.visitLdcInsn("subscriber clinit boom");
			clinit.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "(Ljava/lang/String;)V", false);
			clinit.visitInsn(Opcodes.ATHROW);
		} else {
			recordThreadAndActive(clinit, propBase + ".sub");
			clinit.visitLdcInsn(propBase + ".sub.state");
			clinit.visitLdcInsn("ready");
			setProperty(clinit);
			clinit.visitInsn(Opcodes.RETURN);
		}
		clinit.visitMaxs(0, 0);
		clinit.visitEnd();

		MethodVisitor onConstruct = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "onConstruct",
				"(Lnet/neoforged/fml/event/lifecycle/FMLConstructModEvent;)V", null, null);
		onConstruct.visitAnnotation("Lnet/neoforged/bus/api/SubscribeEvent;", true).visitEnd();
		onConstruct.visitCode();
		recordThreadAndActive(onConstruct, propBase + ".construct");
		onConstruct.visitLdcInsn(propBase + ".construct.state");
		onConstruct.visitLdcInsn("ready");
		setProperty(onConstruct);
		if (deferredRunnableInternal != null) {
			onConstruct.visitVarInsn(Opcodes.ALOAD, 0);
			onConstruct.visitTypeInsn(Opcodes.NEW, deferredRunnableInternal);
			onConstruct.visitInsn(Opcodes.DUP);
			onConstruct.visitMethodInsn(Opcodes.INVOKESPECIAL, deferredRunnableInternal, "<init>", "()V", false);
			onConstruct.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/neoforged/fml/event/lifecycle/FMLConstructModEvent",
					"enqueueWork", "(Ljava/lang/Runnable;)Ljava/util/concurrent/CompletableFuture;", false);
			onConstruct.visitInsn(Opcodes.POP);
		}
		onConstruct.visitInsn(Opcodes.RETURN);
		onConstruct.visitMaxs(0, 0);
		onConstruct.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static void recordThreadAndActive(MethodVisitor mv, String base) {
		mv.visitLdcInsn(base + ".thread");
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Thread", "currentThread", "()Ljava/lang/Thread;", false);
		mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Thread", "getName", "()Ljava/lang/String;", false);
		setProperty(mv);
		mv.visitLdcInsn(base + ".active");
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, "net/neoforged/fml/ModLoadingContext", "get",
				"()Lnet/neoforged/fml/ModLoadingContext;", false);
		mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/neoforged/fml/ModLoadingContext", "getActiveNamespace",
				"()Ljava/lang/String;", false);
		setProperty(mv);
	}

	private static byte[] deferredRunnable(String internalName, String propKey) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", new String[] {"java/lang/Runnable"});
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();
		MethodVisitor run = cw.visitMethod(Opcodes.ACC_PUBLIC, "run", "()V", null, null);
		run.visitCode();
		run.visitLdcInsn(propKey);
		run.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Thread", "currentThread", "()Ljava/lang/Thread;", false);
		run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Thread", "getName", "()Ljava/lang/String;", false);
		setProperty(run);
		run.visitInsn(Opcodes.RETURN);
		run.visitMaxs(0, 0);
		run.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] constructConsumerClass(String internalName, String propKey, boolean throwOnAccept) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", new String[] {"java/util/function/Consumer"});
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();
		MethodVisitor accept = cw.visitMethod(Opcodes.ACC_PUBLIC, "accept", "(Ljava/lang/Object;)V", null, null);
		accept.visitCode();
		if (propKey != null) {
			accept.visitLdcInsn(propKey);
			accept.visitLdcInsn("ready");
			setProperty(accept);
		}
		if (throwOnAccept) {
			accept.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException");
			accept.visitInsn(Opcodes.DUP);
			accept.visitLdcInsn("construct event boom");
			accept.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "(Ljava/lang/String;)V", false);
			accept.visitInsn(Opcodes.ATHROW);
		} else {
			accept.visitInsn(Opcodes.RETURN);
		}
		accept.visitMaxs(0, 0);
		accept.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static DiscoveredMod declared(String id, UnifiedDependency... deps) {
		return declaredIn(id, "threads.jar", deps);
	}

	private static DiscoveredMod declaredIn(String id, String jarName, UnifiedDependency... deps) {
		return new DiscoveredMod(Ecosystem.NEOFORGE, id, "1.0", id, List.of(deps), List.of(), null, jarName);
	}

	// One game loader for the class: KernelModContainerFactory memoises its game-side method once per process.
	@TempDir
	static Path shared;
	private static URLClassLoader gameLoader;
	private static Path modsJar;

	private static ClassLoader game() throws Exception {
		if (gameLoader == null) {
			modsJar = threadsJar(shared.resolve("mods/threads.jar"));
			gameLoader = gameLoader(modsJar);
			PassiveSeeder.seedNeoForgeModList(gameLoader);
		}
		return gameLoader;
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

	/**
	 * Three mods in one {@code neoforge.mods.toml}, each with an {@code @Mod} class whose constructor writes down its thread
	 * and the namespace {@code ModLoadingContext} names there; {@code thrtest_dep} requires {@code thrtest_lib} and writes
	 * down whether {@code thrtest_lib} had been constructed first.
	 */
	private static Path threadsJar(Path jar) throws IOException {
		Files.createDirectories(jar.getParent());
		String toml = "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "[[mods]]\nmodId=\"thrtest_lib\"\nversion=\"1.0\"\n"
				+ "[[mods]]\nmodId=\"thrtest_dep\"\nversion=\"1.0\"\n"
				+ "[[mods]]\nmodId=\"thrtest_free\"\nversion=\"1.0\"\n"
				+ "[[dependencies.thrtest_dep]]\nmodId=\"thrtest_lib\"\ntype=\"required\"\nversionRange=\"[1,)\"\n";
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			KernelModLoaderDeclaredTest.put(zip, "META-INF/neoforge.mods.toml", toml);
			for (String id : IDS) {
				String name = "thrtest/" + id.substring("thrtest_".length()).toUpperCase() + "Mod";
				zip.putNextEntry(new ZipEntry(name + ".class"));
				zip.write(modClass(name, id, id.equals("thrtest_dep") ? "thrtest_lib" : null));
				zip.closeEntry();
			}
		}
		return jar;
	}

	/**
	 * {@code @Mod(id) public class <name> { public <name>() { sleep(100); System.setProperty(PREFIX+id+".thread",
	 * Thread.currentThread().getName()); System.setProperty(PREFIX+id+".active",
	 * ModLoadingContext.get().getActiveNamespace()); [System.setProperty(PREFIX+id+".libFirst",
	 * String.valueOf(System.getProperty(PREFIX+waitsFor+".thread") != null));] } }}
	 */
	private static byte[] modClass(String internalName, String modId, String waitsFor) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		AnnotationVisitor mod = cw.visitAnnotation("Lnet/neoforged/fml/common/Mod;", true);
		mod.visit("value", modId);
		mod.visitEnd();
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, new String[] {"java/lang/Exception"});
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		if (waitsFor != null) {
			// Before the wait below: was the mod it requires already constructed when this one started?
			init.visitLdcInsn(PREFIX + modId + ".libFirst");
			init.visitLdcInsn(PREFIX + waitsFor + ".thread");
			init.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty", "(Ljava/lang/String;)Ljava/lang/String;", false);
			org.objectweb.asm.Label absent = new org.objectweb.asm.Label(), done = new org.objectweb.asm.Label();
			init.visitJumpInsn(Opcodes.IFNULL, absent);
			init.visitLdcInsn("true");
			init.visitJumpInsn(Opcodes.GOTO, done);
			init.visitLabel(absent);
			init.visitLdcInsn("false");
			init.visitLabel(done);
			setProperty(init);
		}
		// Long enough that a dependent started at the same time would see this one unfinished.
		init.visitLdcInsn(100L);
		init.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Thread", "sleep", "(J)V", false);
		init.visitLdcInsn(PREFIX + modId + ".thread");
		init.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Thread", "currentThread", "()Ljava/lang/Thread;", false);
		init.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Thread", "getName", "()Ljava/lang/String;", false);
		setProperty(init);
		init.visitLdcInsn(PREFIX + modId + ".active");
		init.visitMethodInsn(Opcodes.INVOKESTATIC, "net/neoforged/fml/ModLoadingContext", "get",
				"()Lnet/neoforged/fml/ModLoadingContext;", false);
		init.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/neoforged/fml/ModLoadingContext", "getActiveNamespace",
				"()Ljava/lang/String;", false);
		setProperty(init);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static void setProperty(MethodVisitor mv) {
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
				"(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
		mv.visitInsn(Opcodes.POP);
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
		return new URLClassLoader(urls.toArray(URL[]::new), NeoModLoadingThreadsStagedTest.class.getClassLoader());
	}
}
