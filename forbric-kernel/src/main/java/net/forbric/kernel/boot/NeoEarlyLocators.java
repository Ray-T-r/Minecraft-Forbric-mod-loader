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

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.api.ModCatalog;
import net.forbric.api.Side;
import net.forbric.kernel.discovery.EarlyServiceJars;
import net.forbric.kernel.discovery.LoaderPluginJudge;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Runs NeoForge's startup locating SPIs ({@code IModFileCandidateLocator}, {@code IDependencyLocator},
 * {@code IModFileReader}) declared by top-level NeoForge jars of {@code mods/} before cross-jar arbitration.
 *
 * <p>Genuine FML 11 loads these early services into an isolated early layer before mod discovery, marks each service
 * jar located ({@link EarlyServiceJars} already implements that identity rule), and runs their
 * {@code findCandidates}/{@code scanMods}/{@code read} callbacks against {@code ILaunchContext} and
 * {@code IDiscoveryPipeline}. Any jar a locator adds via {@code addPath}/{@code addJarContent}/{@code addModFile}
 * enters the kernel's discovery and {@link DuplicateModArbiter} arbitration as a candidate, while any failure is
 * caught, attributed to the provider's jar, and falls back cleanly without breaking the boot.
 *
 * <p>Everything here is structural: it discovers providers exclusively from {@code META-INF/services/}, never
 * matching mod, jar, class, or package names. Disable with {@code -Dforbric.neoEarlyLocators=off}.
 */
public final class NeoEarlyLocators {
	public static final String SWITCH = "forbric.neoEarlyLocators";

	public static final String CANDIDATE_LOCATOR_SPI = "net.neoforged.neoforgespi.locating.IModFileCandidateLocator";
	public static final String FILE_READER_SPI = "net.neoforged.neoforgespi.locating.IModFileReader";
	public static final String DEPENDENCY_LOCATOR_SPI = "net.neoforged.neoforgespi.locating.IDependencyLocator";
	public static final List<String> SERVICES = List.of(
			CANDIDATE_LOCATOR_SPI,
			FILE_READER_SPI,
			DEPENDENCY_LOCATOR_SPI);

	private record Config(List<Path> carrierJars, List<Path> libraryJars, Path gameDir, Side side, String gameVersion) {
	}

	private record ProviderEntry(Path jar, String spi, String className) {
	}

	private record Failure(Path jar, String spi, String provider, String detail) {
	}

	private static volatile Config config;
	private static final Map<Path, List<Path>> LOCATED_BY_MODS_DIR = new ConcurrentHashMap<>();
	private static final Set<String> EXECUTED_SERVICES = ConcurrentHashMap.newKeySet();
	private static final Set<String> FAILED_SERVICES = ConcurrentHashMap.newKeySet();
	private static final List<Failure> FAILURES = java.util.Collections.synchronizedList(new ArrayList<>());

	private NeoEarlyLocators() {
	}

	static boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(SWITCH, "on"));
	}

	/** Configures the carrier and library classpath used for the isolated early-service loader. */
	public static void configure(List<Path> carrierJars, List<Path> libraryJars, Path gameDir, Side side,
			String gameVersion) {
		config = new Config(
				carrierJars == null ? List.of() : List.copyOf(carrierJars),
				libraryJars == null ? List.of() : List.copyOf(libraryJars),
				gameDir,
				side,
				gameVersion);
	}

	/** Clears all cached locator results and configuration: at boot start and for tests. */
	public static void reset() {
		config = null;
		LOCATED_BY_MODS_DIR.clear();
		EXECUTED_SERVICES.clear();
		FAILED_SERVICES.clear();
		FAILURES.clear();
	}

	/** Extra mod jars discovered by early locators for {@code modsDir}, in discovery order. */
	public static List<Path> locatedJarsFor(Path modsDir) {
		if (modsDir == null) return List.of();
		return LOCATED_BY_MODS_DIR.getOrDefault(key(modsDir), List.of());
	}

	/** Whether {@code spi} on {@code jar} was executed cleanly by this runner. */
	public static boolean executed(Path jar, String spi) {
		return jar != null && spi != null && EXECUTED_SERVICES.contains(serviceKey(jar, spi));
	}

	/** Whether {@code spi} on {@code jar} was attempted and failed (and therefore already attributed). */
	public static boolean failed(Path jar, String spi) {
		return jar != null && spi != null && FAILED_SERVICES.contains(serviceKey(jar, spi));
	}

	/** Marks any failed early-locator jars DEGRADED on {@link ModCatalog} after the catalog is published. */
	public static void applyFailures() {
		List<Failure> snapshot;
		synchronized (FAILURES) {
			if (FAILURES.isEmpty()) return;
			snapshot = List.copyOf(FAILURES);
		}
		for (Failure failure : snapshot) {
			String simple = failure.spi().substring(failure.spi().lastIndexOf('.') + 1);
			for (String rowJar : KernelModCatalog.rowJarsOf(failure.jar())) {
				ModCatalog.markByJar(rowJar, ModCatalog.Status.DEGRADED,
						"its NeoForge " + simple + " (" + failure.provider() + ") failed: " + failure.detail());
			}
		}
	}

	/**
	 * Runs all NeoForge early locating services declared by top-level non-Fabric jars of {@code modsDir}, caching and
	 * returning any extra jar paths added through {@code IDiscoveryPipeline}.
	 */
	public static List<Path> locate(Path modsDir, EnvType envType, Set<Path> disabled) {
		if (modsDir == null || !Files.isDirectory(modsDir)) return List.of();
		if (!enabled()) {
			ForbricLog.warn("[Forbric/EarlyLocators] -D%s=off — NeoForge locating SPIs are not run", SWITCH);
			return List.of();
		}
		Path dirKey = key(modsDir);
		List<Path> existing = LOCATED_BY_MODS_DIR.get(dirKey);
		if (existing != null) return existing;

		Config cfg = config;
		if (cfg == null || cfg.carrierJars().isEmpty()) {
			return List.of();
		}

		List<Path> topLevel;
		try (Stream<Path> entries = Files.list(dirKey)) {
			topLevel = entries.filter(NeoEarlyLocators::candidateJar).sorted().toList();
		} catch (IOException unreadable) {
			Caught.warn(unreadable, "[Forbric/EarlyLocators] could not list %s; no early locators run", modsDir);
			return List.of();
		}

		Set<Path> disabledAbs = new LinkedHashSet<>();
		if (disabled != null) {
			for (Path p : disabled) if (p != null) disabledAbs.add(key(p));
		}

		List<ProviderEntry> readers = new ArrayList<>();
		List<ProviderEntry> candidateLocators = new ArrayList<>();
		List<ProviderEntry> dependencyLocators = new ArrayList<>();
		Set<Path> serviceJars = new LinkedHashSet<>();
		List<Path> nonFabricTopLevel = new ArrayList<>();

		for (Path jar : topLevel) {
			Path norm = key(jar);
			if (disabledAbs.contains(norm)) continue;
			JarClaim claim = MultiLoaderArbiter.claimOf(norm);
			// Fabric-owned jars and refused jars do not run NeoForge early services; loader-plugin bundles without a
			// mod manifest are handled by LoaderPluginJudge.
			if (claim.ownedBy(Ecosystem.FABRIC) || claim instanceof JarClaim.Refused) continue;
			if (!LoaderPluginJudge.pluginServices(norm).isEmpty()) continue;
			nonFabricTopLevel.add(norm);

			for (String spi : SERVICES) {
				List<String> providers = serviceClasses(norm, spi);
				if (providers.isEmpty()) continue;
				serviceJars.add(norm);
				for (String provider : providers) {
					ProviderEntry entry = new ProviderEntry(norm, spi, provider);
					switch (spi) {
						case FILE_READER_SPI -> readers.add(entry);
						case CANDIDATE_LOCATOR_SPI -> candidateLocators.add(entry);
						case DEPENDENCY_LOCATOR_SPI -> dependencyLocators.add(entry);
						default -> { }
					}
				}
			}
		}

		if (serviceJars.isEmpty()) {
			LOCATED_BY_MODS_DIR.put(dirKey, List.of());
			return List.of();
		}

		Path gameDir = cfg.gameDir() != null ? cfg.gameDir().toAbsolutePath().normalize()
				: (dirKey.getParent() != null ? dirKey.getParent() : dirKey);
		List<Path> added = runInIsolatedLoader(cfg, gameDir, envType, serviceJars, nonFabricTopLevel,
				readers, candidateLocators, dependencyLocators);
		LOCATED_BY_MODS_DIR.put(dirKey, added);
		return added;
	}

	private static List<Path> runInIsolatedLoader(Config cfg, Path gameDir, EnvType envType,
			Set<Path> serviceJars, List<Path> nonFabricTopLevel,
			List<ProviderEntry> readerEntries, List<ProviderEntry> candidateEntries,
			List<ProviderEntry> dependencyEntries) {
		List<URL> urls = new ArrayList<>();
		addUrls(urls, serviceJars);
		addUrls(urls, cfg.carrierJars());
		addUrls(urls, cfg.libraryJars());

		List<Closeable> toClose = new ArrayList<>();
		Set<Path> addedJars = new LinkedHashSet<>();
		List<Object> discoveredModFiles = new ArrayList<>();
		Set<Path> locatedPaths = ConcurrentHashMap.newKeySet();
		for (Path jar : serviceJars) locatedPaths.add(jar);

		try (URLClassLoader earlyLoader = new URLClassLoader("forbric-early-locators",
				urls.toArray(new URL[0]), NeoEarlyLocators.class.getClassLoader())) {
			// Seed FMLPaths on the isolated early loader so JarInJarDependencyLocator.JIJ_CACHEDIR and other locators
			// reading FMLPaths.GAMEDIR/MODSDIR/JIJ_CACHEDIR work natively.
			PassiveSeeder.seedNeoForgePaths(earlyLoader, gameDir);

			Class<?> iLaunchContext = Class.forName("net.neoforged.neoforgespi.ILaunchContext", false, earlyLoader);
			Class<?> iDiscoveryPipeline = Class.forName("net.neoforged.neoforgespi.locating.IDiscoveryPipeline", false, earlyLoader);
			Class<?> iModFile = Class.forName("net.neoforged.neoforgespi.locating.IModFile", false, earlyLoader);
			Class<?> iModFileReader = Class.forName(FILE_READER_SPI, false, earlyLoader);
			Class<?> iCandidateLocator = Class.forName(CANDIDATE_LOCATOR_SPI, false, earlyLoader);
			Class<?> iDependencyLocator = Class.forName(DEPENDENCY_LOCATOR_SPI, false, earlyLoader);
			Class<?> jarContentsCls = Class.forName("net.neoforged.fml.jarcontents.JarContents", false, earlyLoader);
			Class<?> attrsCls = Class.forName("net.neoforged.neoforgespi.locating.ModFileDiscoveryAttributes", false, earlyLoader);
			Object defaultAttrs = attrsCls.getField("DEFAULT").get(null);

			// 1. Instantiate guest IModFileReader providers, ordered by descending getPriority().
			List<Object> guestReaders = instantiateAll(earlyLoader, iModFileReader, readerEntries);

			// Build ILaunchContext & IDiscoveryPipeline adapters.
			Object launchContext = createLaunchContext(earlyLoader, iLaunchContext, envType, gameDir, cfg.gameVersion(),
					locatedPaths);
			Object pipeline = createDiscoveryPipeline(earlyLoader, iDiscoveryPipeline, iModFile, jarContentsCls,
					attrsCls, defaultAttrs, guestReaders, addedJars, discoveredModFiles, toClose);

			// 2. Run IModFileCandidateLocator.findCandidates(ILaunchContext, IDiscoveryPipeline).
			List<Instantiated> candidateLocators = instantiateWithMeta(earlyLoader, iCandidateLocator, candidateEntries);
			Method findCandidates = iCandidateLocator.getMethod("findCandidates", iLaunchContext, iDiscoveryPipeline);
			for (Instantiated loc : candidateLocators) {
				try {
					ForbricLog.info("[Forbric/EarlyLocators] running %s (%s) from %s",
							"IModFileCandidateLocator", loc.entry().className(), loc.entry().jar().getFileName());
					findCandidates.invoke(loc.instance(), launchContext, pipeline);
					EXECUTED_SERVICES.add(serviceKey(loc.entry().jar(), loc.entry().spi()));
				} catch (Throwable thrown) {
					Throwable cause = unwrap(thrown);
					Caught.warn(cause, "[Forbric/EarlyLocators] IModFileCandidateLocator %s from %s threw — "
							+ "falling back to existing discovery for its jar", loc.entry().className(),
							loc.entry().jar().getFileName());
					FAILED_SERVICES.add(serviceKey(loc.entry().jar(), loc.entry().spi()));
					FAILURES.add(new Failure(loc.entry().jar(), loc.entry().spi(), loc.entry().className(),
							String.valueOf(cause)));
				}
			}

			// Mark readers as executed if they instantiated cleanly.
			for (ProviderEntry entry : readerEntries) {
				if (guestReaders.stream().anyMatch(r -> r.getClass().getName().equals(entry.className()))) {
					EXECUTED_SERVICES.add(serviceKey(entry.jar(), entry.spi()));
				}
			}

			// 3. Run IDependencyLocator.scanMods(List<IModFile>, IDiscoveryPipeline).
			if (!dependencyEntries.isEmpty()) {
				// Seed discoveredModFiles with top-level non-Fabric jars that are not already represented.
				Set<Path> seenModFilePaths = new LinkedHashSet<>();
				for (Object mf : discoveredModFiles) {
					Path p = pathOfModFile(mf);
					if (p != null) seenModFilePaths.add(key(p));
				}
				Method ofPath = jarContentsCls.getMethod("ofPath", Path.class);
				for (Path jar : nonFabricTopLevel) {
					if (!seenModFilePaths.add(jar)) continue;
					try {
						Object jc = ofPath.invoke(null, jar);
						if (jc instanceof Closeable c) toClose.add(c);
						Object mf = readModFile(earlyLoader, iModFile, attrsCls, defaultAttrs, guestReaders, jc, defaultAttrs);
						if (mf != null) discoveredModFiles.add(mf);
					} catch (Throwable unreadable) {
						Caught.expected(unreadable);
					}
				}

				List<Instantiated> depLocators = instantiateWithMeta(earlyLoader, iDependencyLocator, dependencyEntries);
				Method scanMods = iDependencyLocator.getMethod("scanMods", List.class, iDiscoveryPipeline);
				for (Instantiated loc : depLocators) {
					try {
						ForbricLog.info("[Forbric/EarlyLocators] running %s (%s) from %s",
								"IDependencyLocator", loc.entry().className(), loc.entry().jar().getFileName());
						scanMods.invoke(loc.instance(), List.copyOf(discoveredModFiles), pipeline);
						EXECUTED_SERVICES.add(serviceKey(loc.entry().jar(), loc.entry().spi()));
					} catch (Throwable thrown) {
						Throwable cause = unwrap(thrown);
						Caught.warn(cause, "[Forbric/EarlyLocators] IDependencyLocator %s from %s threw — "
								+ "falling back to existing discovery for its jar", loc.entry().className(),
								loc.entry().jar().getFileName());
						FAILED_SERVICES.add(serviceKey(loc.entry().jar(), loc.entry().spi()));
						FAILURES.add(new Failure(loc.entry().jar(), loc.entry().spi(), loc.entry().className(),
								String.valueOf(cause)));
					}
				}
			}
		} catch (Throwable setupFailed) {
			Caught.warn(setupFailed, "[Forbric/EarlyLocators] could not initialize isolated early-service loader — "
					+ "falling back to built-in discovery");
		} finally {
			for (Closeable c : toClose) {
				try {
					c.close();
				} catch (IOException | RuntimeException ignored) {
					Caught.expected(ignored);
				}
			}
		}

		// Filter out paths that are already the service jars themselves (unless explicitly re-added as a distinct file).
		List<Path> result = new ArrayList<>();
		for (Path p : addedJars) {
			if (p != null && Files.isRegularFile(p)) result.add(p);
		}
		if (!result.isEmpty()) {
			ForbricLog.info("[Forbric/EarlyLocators] NeoForge early locators added %d candidate jar(s): %s",
					result.size(), result.stream().map(p -> String.valueOf(p.getFileName())).toList());
		}
		return List.copyOf(result);
	}

	private record Instantiated(ProviderEntry entry, Object instance, int priority) {
	}

	private static List<Object> instantiateAll(ClassLoader loader, Class<?> spi, List<ProviderEntry> entries) {
		return instantiateWithMeta(loader, spi, entries).stream().map(Instantiated::instance).toList();
	}

	private static List<Instantiated> instantiateWithMeta(ClassLoader loader, Class<?> spi, List<ProviderEntry> entries) {
		List<Instantiated> out = new ArrayList<>();
		Set<String> seen = new LinkedHashSet<>();
		for (ProviderEntry entry : entries) {
			if (!seen.add(entry.className())) continue;
			try {
				Class<?> cls = Class.forName(entry.className(), true, loader);
				if (!spi.isAssignableFrom(cls)) {
					throw new ClassCastException(entry.className() + " does not implement " + spi.getName());
				}
				Object instance = cls.getDeclaredConstructor().newInstance();
				int priority = priorityOf(instance);
				out.add(new Instantiated(entry, instance, priority));
			} catch (Throwable failed) {
				Throwable cause = unwrap(failed);
				Caught.warn(cause, "[Forbric/EarlyLocators] could not instantiate %s (%s) from %s",
						spi.getSimpleName(), entry.className(), entry.jar().getFileName());
				FAILED_SERVICES.add(serviceKey(entry.jar(), entry.spi()));
				FAILURES.add(new Failure(entry.jar(), entry.spi(), entry.className(), String.valueOf(cause)));
			}
		}
		out.sort(Comparator.comparingInt(Instantiated::priority).reversed());
		return out;
	}

	private static int priorityOf(Object orderedProvider) {
		try {
			Method getPriority = orderedProvider.getClass().getMethod("getPriority");
			Object value = getPriority.invoke(orderedProvider);
			return value instanceof Integer i ? i : 0;
		} catch (Throwable ignored) {
			Caught.expected(ignored);
			return 0;
		}
	}

	private static Object createLaunchContext(ClassLoader loader, Class<?> iLaunchContext, EnvType envType,
			Path gameDir, String gameVersion, Set<Path> locatedPaths) throws Exception {
		Class<?> distCls = Class.forName("net.neoforged.api.distmarker.Dist", false, loader);
		Object dist = Enum.valueOf(distCls.asSubclass(Enum.class),
				envType == EnvType.CLIENT ? "CLIENT" : "DEDICATED_SERVER");
		Object versionInfo = buildVersionInfo(loader, gameVersion);

		return Proxy.newProxyInstance(loader, new Class<?>[] {iLaunchContext}, (proxy, method, args) -> {
			String name = method.getName();
			return switch (name) {
				case "getRequiredDistribution" -> dist;
				case "gameDirectory" -> gameDir;
				case "isLocated" -> args != null && args.length == 1 && args[0] instanceof Path p
						&& (locatedPaths.contains(key(p)) || EarlyServiceJars.located(p));
				case "addLocated" -> args != null && args.length == 1 && args[0] instanceof Path p
						&& locatedPaths.add(key(p));
				case "loadServices" -> {
					if (args != null && args.length == 1 && args[0] instanceof Class<?> serviceClass) {
						yield ServiceLoader.load(serviceClass, loader).stream();
					}
					yield Stream.empty();
				}
				case "getVersions" -> versionInfo;
				case "toString" -> "KernelLaunchContext[" + gameDir + "]";
				case "hashCode" -> System.identityHashCode(proxy);
				case "equals" -> proxy == (args == null ? null : args[0]);
				default -> null;
			};
		});
	}

	private static Object buildVersionInfo(ClassLoader loader, String gameVersion) {
		try {
			Class<?> versionInfoCls = Class.forName("net.neoforged.fml.loading.VersionInfo", false, loader);
			String mc = gameVersion != null && !gameVersion.isBlank() ? gameVersion : "26.2";
			String neo = net.forbric.kernel.metadata.forge.EcosystemVersions.provided("neoforge");
			if (neo == null || neo.isBlank()) neo = "26.2.0";
			return versionInfoCls.getConstructor(String.class, String.class, String.class).newInstance(neo, mc, "0");
		} catch (Throwable unavailable) {
			Caught.expected(unavailable);
			return null;
		}
	}

	private static Object createDiscoveryPipeline(ClassLoader loader, Class<?> iDiscoveryPipeline, Class<?> iModFile,
			Class<?> jarContentsCls, Class<?> attrsCls, Object defaultAttrs, List<Object> guestReaders,
			Set<Path> addedJars, List<Object> discoveredModFiles, List<Closeable> toClose) throws Exception {
		Method ofPath = jarContentsCls.getMethod("ofPath", Path.class);
		Method ofPaths = jarContentsCls.getMethod("ofPaths", java.util.Collection.class);

		return Proxy.newProxyInstance(loader, new Class<?>[] {iDiscoveryPipeline}, (proxy, method, args) -> {
			String name = method.getName();
			return switch (name) {
				case "addPath" -> {
					List<Path> paths = new ArrayList<>();
					if (args[0] instanceof Path single) {
						paths.add(single);
					} else if (args[0] instanceof List<?> list) {
						for (Object item : list) if (item instanceof Path p) paths.add(p);
					}
					Object attrs = args.length > 1 && args[1] != null ? args[1] : defaultAttrs;
					List<Path> existing = new ArrayList<>();
					for (Path p : paths) {
						if (p != null && Files.exists(p)) {
							Path norm = key(p);
							existing.add(norm);
							if (Files.isRegularFile(norm) && norm.getFileName().toString().endsWith(".jar")) {
								addedJars.add(norm);
							}
						}
					}
					if (existing.isEmpty()) yield Optional.empty();
					try {
						Object jc = existing.size() == 1
								? ofPath.invoke(null, existing.get(0))
								: ofPaths.invoke(null, existing);
						if (jc instanceof Closeable c) toClose.add(c);
						Object mf = readModFile(loader, iModFile, attrsCls, defaultAttrs, guestReaders, jc, attrs);
						if (mf != null) {
							discoveredModFiles.add(mf);
							yield Optional.of(mf);
						}
					} catch (Throwable unreadable) {
						Caught.warn(unreadable, "[Forbric/EarlyLocators] could not read locator-added path %s", existing);
					}
					yield Optional.empty();
				}
				case "addJarContent" -> {
					Object jc = args[0];
					Object attrs = args.length > 1 && args[1] != null ? args[1] : defaultAttrs;
					Path primary = primaryPathOf(jc);
					if (primary != null && Files.isRegularFile(primary)
							&& primary.getFileName().toString().endsWith(".jar")) {
						addedJars.add(key(primary));
					}
					Object mf = readModFile(loader, iModFile, attrsCls, defaultAttrs, guestReaders, jc, attrs);
					if (mf != null) {
						discoveredModFiles.add(mf);
						yield Optional.of(mf);
					}
					yield Optional.empty();
				}
				case "addModFile" -> {
					Object mf = args[0];
					if (mf == null) yield false;
					Path path = pathOfModFile(mf);
					boolean added = false;
					if (path != null && Files.isRegularFile(path)
							&& path.getFileName().toString().endsWith(".jar")) {
						added = addedJars.add(key(path));
					}
					discoveredModFiles.add(mf);
					yield added || path != null;
				}
				case "readModFile" -> {
					Object jc = args[0];
					Object attrs = args.length > 1 && args[1] != null ? args[1] : defaultAttrs;
					yield readModFile(loader, iModFile, attrsCls, defaultAttrs, guestReaders, jc, attrs);
				}
				case "addIssue" -> {
					if (args != null && args.length > 0 && args[0] != null) {
						ForbricLog.warn("[Forbric/EarlyLocators] locator reported issue: %s", args[0]);
					}
					yield null;
				}
				case "toString" -> "KernelDiscoveryPipeline";
				case "hashCode" -> System.identityHashCode(proxy);
				case "equals" -> proxy == (args == null ? null : args[0]);
				default -> null;
			};
		});
	}

	private static Object readModFile(ClassLoader loader, Class<?> iModFile, Class<?> attrsCls, Object defaultAttrs,
			List<Object> guestReaders, Object jarContents, Object attrs) {
		if (jarContents == null) return null;
		Object effectiveAttrs = attrs != null ? attrs : defaultAttrs;
		// 1. Guest IModFileReaders in priority order.
		for (Object reader : guestReaders) {
			try {
				Method read = reader.getClass().getMethod("read",
						Class.forName("net.neoforged.fml.jarcontents.JarContents", false, loader), attrsCls);
				Object result = read.invoke(reader, jarContents, effectiveAttrs);
				if (result != null) return result;
			} catch (Throwable failed) {
				Caught.warn(unwrap(failed), "[Forbric/EarlyLocators] IModFileReader %s failed on %s",
						reader.getClass().getName(), primaryPathOf(jarContents));
			}
		}
		// 2. FML's built-in JarModsDotTomlModFileReader.
		try {
			Class<?> tomlReader = Class.forName(
					"net.neoforged.fml.loading.moddiscovery.readers.JarModsDotTomlModFileReader", false, loader);
			Method create = tomlReader.getMethod("createModFile",
					Class.forName("net.neoforged.fml.jarcontents.JarContents", false, loader), attrsCls);
			Object mf = create.invoke(null, jarContents, effectiveAttrs);
			if (mf != null) return mf;
		} catch (Throwable failed) {
			// In minimal environments without MC's LogUtils/SLF4J, JarModsDotTomlModFileReader's static logger fails;
			// fall back to a thin IModFile proxy backed by JarContents so addPath/addModFile still succeed.
			Caught.expected(failed);
		}
		// 3. Lightweight IModFile proxy fallback.
		return fallbackModFileProxy(loader, iModFile, jarContents, effectiveAttrs);
	}

	private static Object fallbackModFileProxy(ClassLoader loader, Class<?> iModFile, Object jarContents, Object attrs) {
		Path primary = primaryPathOf(jarContents);
		String fileName = primary == null ? "unknown.jar" : String.valueOf(primary.getFileName());
		Object modType = null;
		try {
			Class<?> typeCls = Class.forName("net.neoforged.neoforgespi.locating.IModFile$Type", false, loader);
			modType = Enum.valueOf(typeCls.asSubclass(Enum.class), "MOD");
		} catch (Throwable ignored) {
			Caught.expected(ignored);
		}
		final Object finalType = modType;
		return Proxy.newProxyInstance(loader, new Class<?>[] {iModFile}, (proxy, method, args) -> switch (method.getName()) {
			case "getContents" -> jarContents;
			case "getFilePath" -> primary;
			case "getFileName" -> fileName;
			case "getId" -> fileName;
			case "getType" -> finalType;
			case "getDiscoveryAttributes" -> attrs;
			case "getModInfos" -> List.of();
			case "getSubstitutionMap" -> (java.util.function.Supplier<Map<String, Object>>) Map::of;
			case "toString" -> "KernelEarlyModFile[" + fileName + "]";
			case "hashCode" -> System.identityHashCode(proxy);
			case "equals" -> proxy == (args == null ? null : args[0]);
			default -> null;
		});
	}

	private static Path primaryPathOf(Object jarContents) {
		if (jarContents == null) return null;
		try {
			Object p = jarContents.getClass().getMethod("getPrimaryPath").invoke(jarContents);
			return p instanceof Path path ? path : null;
		} catch (Throwable ignored) {
			Caught.expected(ignored);
			return null;
		}
	}

	private static Path pathOfModFile(Object modFile) {
		if (modFile == null) return null;
		try {
			Object p = modFile.getClass().getMethod("getFilePath").invoke(modFile);
			if (p instanceof Path path) return path;
		} catch (Throwable ignored) {
			Caught.expected(ignored);
		}
		try {
			Object jc = modFile.getClass().getMethod("getContents").invoke(modFile);
			return primaryPathOf(jc);
		} catch (Throwable ignored) {
			Caught.expected(ignored);
			return null;
		}
	}

	private static List<String> serviceClasses(Path jar, String spi) {
		List<String> out = new ArrayList<>();
		try (JarFile zip = new JarFile(jar.toFile(), false)) {
			ZipEntry entry = zip.getEntry("META-INF/services/" + spi);
			if (entry == null) return List.of();
			try (InputStream in = zip.getInputStream(entry);
					BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
				for (String line; (line = reader.readLine()) != null;) {
					int hash = line.indexOf('#');
					String provider = (hash >= 0 ? line.substring(0, hash) : line).trim();
					if (!provider.isEmpty() && !out.contains(provider)) out.add(provider);
				}
			}
		} catch (IOException | RuntimeException unreadable) {
			Caught.warn(unreadable, "[Forbric/EarlyLocators] could not read META-INF/services/%s from %s",
					spi, jar.getFileName());
		}
		return out;
	}

	private static void addUrls(List<URL> urls, Iterable<Path> paths) {
		Set<String> seen = new LinkedHashSet<>();
		for (URL existing : urls) seen.add(existing.toString());
		for (Path p : paths) {
			if (p == null || !Files.exists(p)) continue;
			try {
				URL url = p.toAbsolutePath().normalize().toUri().toURL();
				if (seen.add(url.toString())) urls.add(url);
			} catch (IOException | RuntimeException bad) {
				Caught.warn(bad, "[Forbric/EarlyLocators] could not turn %s into a URL", p);
			}
		}
	}

	private static boolean candidateJar(Path path) {
		try {
			return path.getFileName().toString().endsWith(".jar") && Files.isRegularFile(path) && Files.size(path) > 0;
		} catch (IOException unreadable) {
			Caught.expected(unreadable);
			return false;
		}
	}

	private static Throwable unwrap(Throwable t) {
		while (t instanceof InvocationTargetException ite && ite.getCause() != null) t = ite.getCause();
		return t;
	}

	private static Path key(Path path) {
		return path.toAbsolutePath().normalize();
	}

	private static String serviceKey(Path jar, String spi) {
		return key(jar) + "\0" + spi;
	}
}
