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
import java.io.InputStream;
import java.lang.annotation.ElementType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.api.ForeignType;
import net.forbric.api.ModPresence;
import net.forbric.kernel.discovery.ModFileScanner;
import net.forbric.kernel.fabric.FabricModDiscovery;
import net.forbric.kernel.fabric.FabricModMetadataParser;
import net.forbric.kernel.fabric.KernelModMetadata;
import net.forbric.kernel.fabric.KernelModMetadata.EntrypointDecl;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Cross-ecosystem plugin discovery bridge between NeoForge's annotation scan ({@code ModList.getAllScanData()} /
 * {@code LoadingModList}) and Fabric's entrypoint mechanism ({@code FabricLoader.getEntrypointContainers}).
 *
 * <h2>Two structural layers (no mod or plugin names)</h2>
 * <ol>
 *   <li><b>Layer 1 (NeoForge &rarr; Fabric jars):</b> Installs a lazy {@code List<ModFileScanData>} into
 *       {@code ModList.modFileScanData} that exposes NeoForge's own scan data followed by filtered scan data for
 *       Fabric-owned jars ({@link #scanFabricJarShared}), and backs {@code PassiveSeeder}'s Fabric presence entries
 *       with the same shared object. FML lifecycle annotations ({@code @Mod}, {@code @EventBusSubscriber}) are stripped
 *       from Fabric-owned jars so a shelved Forge/NeoForge half of a universal jar is never mistaken for a live
 *       NeoForge mod or event subscriber. Annotations are deduplicated across entries by class and member.</li>
 *   <li><b>Layer 2 (Interface &harr; unique package-sibling TYPE annotation):</b>
 *       When a class {@code C} implements an interface {@code T} declared in another jar, and {@code T}'s package
 *       contains <em>exact one</em> annotation type {@code A} whose {@code @Target} includes {@code TYPE} (or omits
 *       {@code @Target}, which in Java includes {@code TYPE}):
 *       <ul>
 *         <li><b>Forward (Fabric entrypoint &rarr; NeoForge scan data):</b> For declared entrypoint classes in a Fabric
 *             jar that implement {@code T} without already carrying {@code A}, synthesizes
 *             {@code AnnotationData(A, ElementType.TYPE, C, C, Map.of())}.</li>
 *         <li><b>Reverse (NeoForge {@code @A} &rarr; Fabric entrypoints):</b> When a Fabric consumer calls
 *             {@code getEntrypointContainers(key, T)}, finds NeoForge-owned classes annotated with {@code A} that
 *             implement {@code T}, deduplicated by class name.</li>
 *       </ul>
 *   </li>
 * </ol>
 *
 * <p>Switch: {@code -Dforbric.crossEcoPlugins=off} (or {@code false}) disables both layers.
 */
public final class ForeignScanData {
	/** Escape hatch: {@code -Dforbric.crossEcoPlugins=off} (or {@code false}) disables cross-ecosystem plugin discovery. */
	public static final String SWITCH = "forbric.crossEcoPlugins";

	/**
	 * FML lifecycle annotations stripped from Fabric-owned jars before exposing their scan data to NeoForge readers,
	 * so a shelved Forge/NeoForge half of a universal jar is never mistaken for a live Forge/NeoForge mod or
	 * automatic event bus subscriber.
	 */
	private static final Set<String> FML_LIFECYCLE_ANNOTATIONS = Set.of(
			"Lnet/neoforged/fml/common/Mod;",
			"Lnet/neoforged/fml/common/EventBusSubscriber;",
			"Lnet/minecraftforge/fml/common/Mod;",
			"Lnet/minecraftforge/fml/common/Mod$EventBusSubscriber;");

	private static final String TARGET_DESC = "Ljava/lang/annotation/Target;";
	private static final String ELEMENT_TYPE_DESC = "Ljava/lang/annotation/ElementType;";

	/** Sentinel cached when a package has 0 or 2+ TYPE-targetable annotations. */
	private static final String NO_UNIQUE_ANNOTATION = "";

	private record PackageKey(Path root, long lastModifiedMillis, String pkgPrefix) {
	}

	private record AnnotationKey(String annotationDesc, ElementType targetType, String ownerInternalName,
			String memberName) {
	}

	/** One Fabric-owned jar to include in {@code ModList.getAllScanData()}, with its first mod id for owner lookup. */
	record FabricJarSource(Path jar, String firstModId) {
	}

	/** One NeoForge plugin class bridged into a Fabric entrypoint query. */
	public record BridgedPlugin(String className, String modId, String version, String displayName, Path jar) {
	}

	/** Result of a reverse plugin query: the unique annotation descriptor matched and the bridged NeoForge classes. */
	public record BridgedResult(String annotationDesc, List<BridgedPlugin> plugins) {
		public static final BridgedResult EMPTY = new BridgedResult(null, List.of());
	}

	/** Shared filtered+synthesized {@code ModFileScanData} per (gameLoader, real jar path). */
	private static final Map<ClassLoader, Map<Path, Object>> SHARED_FOREIGN_INDEX = new HashMap<>();

	/** Cache of unique TYPE-targetable annotation descriptor (or {@link #NO_UNIQUE_ANNOTATION}) per package root. */
	private static final Map<PackageKey, String> PACKAGE_UNIQUE_ANNOTATION = new ConcurrentHashMap<>();

	private ForeignScanData() {
	}

	/** Whether cross-ecosystem plugin discovery is enabled (on unless set to {@code off} or {@code false}). */
	public static boolean enabled() {
		String value = System.getProperty(SWITCH, "on");
		return !"off".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value);
	}

	/** Whether {@code descriptor} is an FML lifecycle annotation that must be stripped from foreign Fabric jars. */
	static boolean isFmlLifecycleAnnotation(String descriptor) {
		return descriptor != null && FML_LIFECYCLE_ANNOTATIONS.contains(descriptor);
	}

	/** Clears process-wide caches. For tests. */
	public static void resetForTests() {
		synchronized (SHARED_FOREIGN_INDEX) {
			SHARED_FOREIGN_INDEX.clear();
		}
		PACKAGE_UNIQUE_ANNOTATION.clear();
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Layer 1: Shared filtered+synthesized scan data for Fabric-owned jars + lazy ModList.modFileScanData installer
	// ---------------------------------------------------------------------------------------------------------------

	/**
	 * Builds (at most once per jar per loader) the NeoForge {@code ModFileScanData} view of a Fabric-owned jar:
	 * strips FML lifecycle annotations ({@code @Mod}, {@code @EventBusSubscriber}) and applies Layer 2 forward synthesis
	 * for declared Fabric entrypoints.
	 *
	 * <p>Shared between {@code PassiveSeeder} ({@code LoadingModList}) and {@code ModList.getAllScanData()} so both
	 * readers see the same object and the jar is scanned at most once. Returns {@code null} if disabled or unreadable.
	 */
	public static Object scanFabricJarShared(Path jar, ClassLoader gameLoader) {
		if (!enabled()) return null;
		if (!ModFileScanner.neoIndexEnabled()) {
			// Delegate once through scan() semantics so the standard off-switch warning is honoured.
			return ModFileScanner.scan(jar, gameLoader);
		}
		if (!ModFileScanner.seededIndexEnabled()) {
			return buildForeignScan(jar, gameLoader);
		}
		Path key = ModFileScanner.cacheKey(jar);
		synchronized (SHARED_FOREIGN_INDEX) {
			Map<Path, Object> byJar = SHARED_FOREIGN_INDEX.get(gameLoader);
			Object known = byJar == null ? null : byJar.get(key);
			if (known != null) return known;
		}
		Object built = buildForeignScan(jar, gameLoader);
		if (built == null) return null;
		synchronized (SHARED_FOREIGN_INDEX) {
			Object first = SHARED_FOREIGN_INDEX.computeIfAbsent(gameLoader, loader -> new HashMap<>())
					.putIfAbsent(key, built);
			return first != null ? first : built;
		}
	}

	private static Object buildForeignScan(Path jar, ClassLoader gameLoader) {
		try {
			ModFileScanner.RawScan raw = ModFileScanner.collectShared(jar);
			List<ModFileScanner.Found> filtered = new ArrayList<>(raw.found().size());
			for (ModFileScanner.Found f : raw.found()) {
				if (isFmlLifecycleAnnotation(f.annotationDesc())) continue;
				filtered.add(f);
			}
			synthesizeEntrypointAnnotations(jar, gameLoader, filtered, raw.classes());
			return ModFileScanner.materialise(filtered, raw.classes(), jar, gameLoader, "Fabric");
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/Plugins] could not scan Fabric jar %s for NeoForge plugin discovery",
					jar.getFileName());
			return null;
		}
	}

	/**
	 * Installs a lazy {@code List<ModFileScanData>} into {@code modList.modFileScanData} combining NeoForge's own
	 * scan data with filtered scan data for every Fabric-owned jar published in {@link ModPresence}.
	 *
	 * <p>When the switch is off or there are no Fabric jars, clears {@code modFileScanData} to {@code null} so
	 * NeoForge's own {@code ModList.getAllScanData()} path runs unchanged.
	 */
	public static void install(ClassLoader cl, Class<?> modListCls, Object modList) {
		if (modListCls == null || modList == null) return;
		try {
			List<FabricJarSource> fabricJars = enabled() ? fabricJarSources() : List.of();
			install(cl, modListCls, modList, fabricJars);
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/Plugins] could not install lazy cross-ecosystem scan data on ModList — "
					+ "NeoForge mods will only see NeoForge jars in getAllScanData()");
		}
	}

	/** Test seam: installs the lazy list over explicit Fabric jars onto a live or stand-in {@code ModList}. */
	static void install(ClassLoader cl, Class<?> modListCls, Object modList, List<FabricJarSource> fabricJars)
			throws ReflectiveOperationException {
		Field scanField = modListCls.getDeclaredField("modFileScanData");
		scanField.setAccessible(true);
		if (!enabled() || fabricJars == null || fabricJars.isEmpty()) {
			scanField.set(modList, null);
			return;
		}
		List<FabricJarSource> deduped = deduplicateJars(fabricJars);
		if (deduped.isEmpty()) {
			scanField.set(modList, null);
			return;
		}
		scanField.set(modList, new LazyScanDataList(cl, modListCls, modList, deduped));
	}

	private static List<FabricJarSource> fabricJarSources() {
		List<FabricJarSource> out = new ArrayList<>();
		for (DiscoveredMod mod : ModPresence.fabricVisibleToForgeFamily()) {
			if (mod == null || mod.getSource() == null || mod.getSource().isBlank()) continue;
			Path jar;
			try {
				jar = Path.of(mod.getSource());
			} catch (RuntimeException invalidPath) {
				Caught.expected(invalidPath);
				continue;
			}
			if (!Files.isRegularFile(jar)) continue;
			if (MultiLoaderArbiter.suppressedFor(jar, Ecosystem.FABRIC)) continue;
			out.add(new FabricJarSource(jar, mod.getId()));
		}
		return out;
	}

	private static List<FabricJarSource> deduplicateJars(List<FabricJarSource> sources) {
		Map<Path, FabricJarSource> byKey = new LinkedHashMap<>();
		for (FabricJarSource src : sources) {
			if (src == null || src.jar() == null) continue;
			byKey.putIfAbsent(ModFileScanner.cacheKey(src.jar()), src);
		}
		return List.copyOf(byKey.values());
	}

	/**
	 * Lazy {@code List<ModFileScanData>} installed into {@code ModList.modFileScanData}. Performs zero jar I/O until
	 * a consumer actually reads elements or size, then computes NeoForge's own scan data followed by Fabric jars'
	 * filtered scan data with cross-entry annotation deduplication.
	 */
	private static final class LazyScanDataList extends AbstractList<Object> {
		private final ClassLoader cl;
		private final Class<?> modListCls;
		private final Object modList;
		private final List<FabricJarSource> fabricJars;
		private volatile List<Object> materialized;

		LazyScanDataList(ClassLoader cl, Class<?> modListCls, Object modList, List<FabricJarSource> fabricJars) {
			this.cl = cl;
			this.modListCls = modListCls;
			this.modList = modList;
			this.fabricJars = fabricJars;
		}

		private List<Object> resolved() {
			List<Object> ready = materialized;
			if (ready != null) return ready;
			synchronized (this) {
				if (materialized != null) return materialized;
				materialized = materialize();
				return materialized;
			}
		}

		private List<Object> materialize() {
			List<Object> result = new ArrayList<>();
			Set<Path> neoJarKeys = new LinkedHashSet<>();
			Set<AnnotationKey> seenAnnotations = new LinkedHashSet<>();

			collectNativeNeoForgeScanData(result, neoJarKeys, seenAnnotations);

			int foreignAdded = 0;
			if (enabled()) {
				for (FabricJarSource src : fabricJars) {
					Path jar = src.jar();
					if (jar == null || !Files.isRegularFile(jar)) continue;
					Path key = ModFileScanner.cacheKey(jar);
					if (neoJarKeys.contains(key)) continue;
					if (MultiLoaderArbiter.suppressedFor(jar, Ecosystem.FABRIC)) continue;

					Object scanData = scanFabricJarShared(jar, cl);
					if (scanData == null) continue;

					attachSeededOwnerIfEmpty(cl, scanData, src.firstModId());
					Object entry = deduplicateScanData(scanData, seenAnnotations);
					if (entry != null) {
						result.add(entry);
						foreignAdded++;
					}
				}
			}
			if (foreignAdded > 0) {
				ForbricLog.info("[Forbric/Plugins] exposed %d Fabric jar(s) to ModList.getAllScanData() "
						+ "(%d scan data entries total)", foreignAdded, result.size());
			}
			return result;
		}

		private void collectNativeNeoForgeScanData(List<Object> result, Set<Path> neoJarKeys,
				Set<AnnotationKey> seenAnnotations) {
			try {
				Field sortedField = modListCls.getDeclaredField("sortedList");
				sortedField.setAccessible(true);
				Object raw = sortedField.get(modList);
				if (!(raw instanceof List<?> sortedList) || sortedList.isEmpty()) return;

				Method spiGetOwningFile = resolveSpiMethod(cl, ForeignType.MOD_INFO_SPI.binary(Ecosystem.NEOFORGE),
						"getOwningFile");
				Method spiGetFile = resolveSpiMethod(cl, "net.neoforged.neoforgespi.language.IModFileInfo", "getFile");
				Method spiGetScanResult = resolveSpiMethod(cl, "net.neoforged.neoforgespi.locating.IModFile",
						"getScanResult");
				Method spiGetFilePath = resolveSpiMethod(cl, "net.neoforged.neoforgespi.locating.IModFile",
						"getFilePath");

				Set<Object> seenFiles = new LinkedHashSet<>();
				for (Object modInfo : sortedList) {
					if (modInfo == null) continue;
					Object owningFile = invokeAccessible(spiGetOwningFile, modInfo, "getOwningFile");
					if (owningFile == null) continue;
					Object modFile = invokeAccessible(spiGetFile, owningFile, "getFile");
					if (modFile == null || !seenFiles.add(modFile)) continue;

					Object pathObj = invokeAccessible(spiGetFilePath, modFile, "getFilePath");
					if (pathObj instanceof Path p && Files.isRegularFile(p)) {
						neoJarKeys.add(ModFileScanner.cacheKey(p));
					}

					Object scanData = invokeAccessible(spiGetScanResult, modFile, "getScanResult");
					if (scanData != null) {
						result.add(scanData);
						recordAnnotationKeys(scanData, seenAnnotations);
					}
				}
			} catch (Throwable t) {
				Caught.warn(t, "[Forbric/Plugins] could not collect native NeoForge scan data from ModList.sortedList");
			}
		}

		@Override
		public Object get(int index) {
			return resolved().get(index);
		}

		@Override
		public int size() {
			return resolved().size();
		}

		@Override
		public Object set(int index, Object element) {
			return resolved().set(index, element);
		}

		@Override
		public void add(int index, Object element) {
			resolved().add(index, element);
		}

		@Override
		public Object remove(int index) {
			return resolved().remove(index);
		}
	}

	private static Method resolveSpiMethod(ClassLoader cl, String className, String methodName) {
		if (cl == null) return null;
		try {
			return Class.forName(className, false, cl).getMethod(methodName);
		} catch (Throwable absent) {
			Caught.expected(absent);
			return null;
		}
	}

	private static Object invokeAccessible(Method spiFallback, Object target, String methodName) throws Exception {
		if (target == null) return null;
		// Prefer the concrete public class's method over the SPI interface method: reflecting through IModInfo
		// triggers IModInfo.<clinit> (MavenVersionAdapter -> log4j), whereas concrete ModInfo/KernelModInfo does not.
		if (Modifier.isPublic(target.getClass().getModifiers())) {
			try {
				return target.getClass().getMethod(methodName).invoke(target);
			} catch (NoSuchMethodException absent) {
				Caught.expected(absent);
			}
		}
		if (spiFallback != null && spiFallback.getDeclaringClass().isInstance(target)) {
			return spiFallback.invoke(target);
		}
		return null;
	}

	/** Best-effort attaches the seeded {@code ModFileInfo} owner when a foreign scan data has no owner yet. */
	private static void attachSeededOwnerIfEmpty(ClassLoader cl, Object scanData, String modId) {
		if (cl == null || scanData == null || modId == null || modId.isBlank()) return;
		try {
			Method owners = scanData.getClass().getMethod("getIModInfoData");
			synchronized (scanData) {
				if (!((List<?>) owners.invoke(scanData)).isEmpty()) return;
				Class<?> fmlLoader = Class.forName(ForeignType.FML_LOADER.binary(Ecosystem.NEOFORGE), false, cl);
				Method getCurrentOrNull = fmlLoader.getDeclaredMethod("getCurrentOrNull");
				getCurrentOrNull.setAccessible(true);
				Object loader = getCurrentOrNull.invoke(null);
				if (loader == null) return;
				Method getLoadingModList = fmlLoader.getMethod("getLoadingModList");
				Object lml = getLoadingModList.invoke(loader);
				if (lml == null) return;
				Object fileInfo = lml.getClass().getMethod("getModFileById", String.class).invoke(lml, modId);
				if (fileInfo == null) return;
				for (Method m : scanData.getClass().getMethods()) {
					if (m.getName().equals("addModFileInfo") && m.getParameterCount() == 1
							&& m.getParameterTypes()[0].isInstance(fileInfo)) {
						m.invoke(scanData, fileInfo);
						return;
					}
				}
			}
		} catch (Throwable ignored) {
			// Best-effort: FMLLoader may not be seeded in isolated unit tests.
			Caught.expected(ignored);
		}
	}

	private static void recordAnnotationKeys(Object scanData, Set<AnnotationKey> seen) {
		try {
			Object raw = scanData.getClass().getMethod("getAnnotations").invoke(scanData);
			if (!(raw instanceof Collection<?> annotations)) return;
			for (Object ann : annotations) {
				AnnotationKey key = annotationKeyOf(ann);
				if (key != null) seen.add(key);
			}
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/Plugins] could not read annotations from scan data for deduplication");
		}
	}

	/**
	 * Ensures no annotation in {@code scanData} duplicates one already present in {@code seenAnnotations}.
	 * When there are no duplicates (the common case), returns {@code scanData} itself so the shared instance is kept.
	 * When duplicates exist, returns a fresh copy with duplicates omitted without mutating the shared cache entry.
	 */
	@SuppressWarnings("unchecked")
	private static Object deduplicateScanData(Object scanData, Set<AnnotationKey> seenAnnotations) {
		try {
			Object rawAnns = scanData.getClass().getMethod("getAnnotations").invoke(scanData);
			if (!(rawAnns instanceof Collection<?> annotations) || annotations.isEmpty()) return scanData;

			List<Object> kept = new ArrayList<>(annotations.size());
			List<AnnotationKey> newKeys = new ArrayList<>(annotations.size());
			boolean hadDuplicate = false;
			for (Object ann : annotations) {
				AnnotationKey key = annotationKeyOf(ann);
				if (key != null && seenAnnotations.contains(key)) {
					hadDuplicate = true;
					continue;
				}
				kept.add(ann);
				if (key != null) newKeys.add(key);
			}
			seenAnnotations.addAll(newKeys);
			if (!hadDuplicate) return scanData;

			// Build a fresh ModFileScanData with only the non-duplicate annotations.
			Object copy = scanData.getClass().getConstructor().newInstance();
			Set<Object> copyAnns = (Set<Object>) copy.getClass().getMethod("getAnnotations").invoke(copy);
			copyAnns.addAll(kept);
			Object rawClasses = scanData.getClass().getMethod("getClasses").invoke(scanData);
			if (rawClasses instanceof Collection<?> classes) {
				Set<Object> copyClasses = (Set<Object>) copy.getClass().getMethod("getClasses").invoke(copy);
				copyClasses.addAll(classes);
			}
			Object rawInfos = scanData.getClass().getMethod("getIModInfoData").invoke(scanData);
			if (rawInfos instanceof List<?> infos && !infos.isEmpty()) {
				Method addInfo = null;
				for (Method m : copy.getClass().getMethods()) {
					if (m.getName().equals("addModFileInfo") && m.getParameterCount() == 1) {
						addInfo = m;
						break;
					}
				}
				if (addInfo != null) {
					for (Object info : infos) {
						if (info != null && addInfo.getParameterTypes()[0].isInstance(info)) {
							addInfo.invoke(copy, info);
						}
					}
				}
			}
			return copy;
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/Plugins] could not deduplicate foreign scan data; keeping as-is");
			return scanData;
		}
	}

	private static AnnotationKey annotationKeyOf(Object annData) {
		if (annData == null) return null;
		try {
			Class<?> cls = annData.getClass();
			Object annType = cls.getMethod("annotationType").invoke(annData);
			Object target = cls.getMethod("targetType").invoke(annData);
			Object clazz = cls.getMethod("clazz").invoke(annData);
			Object member = cls.getMethod("memberName").invoke(annData);
			String annDesc = annType instanceof Type t ? t.getDescriptor() : String.valueOf(annType);
			ElementType elementType = target instanceof ElementType et ? et : null;
			String owner = clazz instanceof Type t ? t.getInternalName() : String.valueOf(clazz);
			String memberName = member == null ? "" : String.valueOf(member);
			return new AnnotationKey(annDesc, elementType, owner, memberName);
		} catch (Throwable t) {
			Caught.expected(t);
			return null;
		}
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Layer 2: Heuristic interface <-> unique package-sibling TYPE annotation bridge
	// ---------------------------------------------------------------------------------------------------------------

	/**
	 * Layer 2 Forward: for each class declared as an entrypoint in {@code fabricJar}'s {@code fabric.mod.json},
	 * if the class implements an external interface {@code T} (declared in another jar) whose package contains
	 * exactly one {@code TYPE}-targetable annotation {@code A}, and the class does not already carry {@code A},
	 * appends {@code Found(A, ElementType.TYPE, C, C_dotted, Map.of())} to {@code found}.
	 *
	 * @return number of annotations synthesized
	 */
	static int synthesizeEntrypointAnnotations(Path fabricJar, ClassLoader gameLoader,
			List<ModFileScanner.Found> found, List<ModFileScanner.ClassEntry> classes) {
		if (!enabled() || fabricJar == null || classes == null || classes.isEmpty()) return 0;

		Set<String> entrypoints = declaredFabricEntrypointClasses(fabricJar);
		if (entrypoints.isEmpty()) return 0;

		Map<String, ModFileScanner.ClassEntry> localClasses = new HashMap<>(classes.size() * 2);
		for (ModFileScanner.ClassEntry entry : classes) {
			localClasses.put(entry.name().getInternalName(), entry);
		}

		Set<String> existingTypeAnns = new LinkedHashSet<>();
		for (ModFileScanner.Found f : found) {
			if (f.target() == ElementType.TYPE) {
				existingTypeAnns.add(f.ownerInternalName() + "|" + f.annotationDesc());
			}
		}

		int synthesized = 0;
		for (String entryInternal : entrypoints) {
			if (!localClasses.containsKey(entryInternal)) continue;
			Set<String> externalInterfaces = externalInterfacesOf(entryInternal, localClasses);
			if (externalInterfaces.isEmpty()) continue;

			String dottedName = Type.getObjectType(entryInternal).getClassName();
			for (String ifaceInternal : externalInterfaces) {
				String annDesc = uniquePackageTypeAnnotation(ifaceInternal, gameLoader, fabricJar);
				if (annDesc == null) continue;
				if (existingTypeAnns.add(entryInternal + "|" + annDesc)) {
					found.add(new ModFileScanner.Found(annDesc, ElementType.TYPE, entryInternal, dottedName, Map.of()));
					synthesized++;
				}
			}
		}
		if (synthesized > 0) {
			ForbricLog.info("[Forbric/Plugins] synthesized %d TYPE annotation(s) for Fabric entrypoint(s) in %s",
					synthesized, fabricJar.getFileName());
		}
		return synthesized;
	}

	private static Set<String> declaredFabricEntrypointClasses(Path fabricJar) {
		Set<String> classes = new LinkedHashSet<>();
		try (JarFile zip = new JarFile(fabricJar.toFile())) {
			ZipEntry entry = zip.getEntry(FabricModDiscovery.MANIFEST);
			if (entry == null) return Set.of();
			KernelModMetadata meta;
			try (InputStream in = zip.getInputStream(entry)) {
				meta = FabricModMetadataParser.read(in);
			}
			for (List<EntrypointDecl> decls : meta.getEntrypoints().values()) {
				if (decls == null) continue;
				for (EntrypointDecl decl : decls) {
					if (decl == null || decl.value() == null) continue;
					String value = decl.value().trim();
					// Skip method/field references (Owner::member): NeoForge scan data expects instantiable classes.
					if (value.isEmpty() || value.contains("::")) continue;
					classes.add(value.replace('.', '/'));
				}
			}
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/Plugins] could not read %s from %s for entrypoint annotation synthesis",
					FabricModDiscovery.MANIFEST, fabricJar.getFileName());
		}
		return classes;
	}

	/**
	 * All interfaces implemented by {@code startInternal} (directly or via local superclasses/superinterfaces in
	 * {@code localClasses}) that are NOT defined in {@code localClasses} (i.e. declared in another jar).
	 */
	private static Set<String> externalInterfacesOf(String startInternal,
			Map<String, ModFileScanner.ClassEntry> localClasses) {
		Set<String> external = new LinkedHashSet<>();
		Set<String> visited = new LinkedHashSet<>();
		ArrayDeque<String> queue = new ArrayDeque<>();
		queue.add(startInternal);
		visited.add(startInternal);

		while (!queue.isEmpty()) {
			String current = queue.poll();
			ModFileScanner.ClassEntry entry = localClasses.get(current);
			if (entry == null) continue;
			if (entry.interfaces() != null) {
				for (Type iface : entry.interfaces()) {
					String ifaceName = iface.getInternalName();
					if (localClasses.containsKey(ifaceName)) {
						if (visited.add(ifaceName)) queue.add(ifaceName);
					} else {
						external.add(ifaceName);
					}
				}
			}
			if (entry.parent() != null) {
				String parentName = entry.parent().getInternalName();
				if (localClasses.containsKey(parentName) && visited.add(parentName)) {
					queue.add(parentName);
				}
			}
		}
		return external;
	}

	/**
	 * Layer 2 Reverse: finds NeoForge-owned classes annotated with the unique TYPE-targetable annotation in
	 * {@code interfaceType}'s package that are assignable to {@code interfaceType}, excluding any class name already
	 * in {@code alreadyPresentClassNames}.
	 */
	public static BridgedResult findNeoForgePlugins(Class<?> interfaceType, ClassLoader gameLoader,
			Set<String> alreadyPresentClassNames) {
		if (!enabled() || interfaceType == null || !interfaceType.isInterface() || interfaceType.isAnnotation()) {
			return BridgedResult.EMPTY;
		}
		String annDesc = uniquePackageTypeAnnotation(interfaceType);
		if (annDesc == null) return BridgedResult.EMPTY;

		ClassLoader loader = gameLoader != null ? gameLoader : interfaceType.getClassLoader();
		if (loader == null) return BridgedResult.EMPTY;

		Map<Path, DiscoveredMod> neoJars = new LinkedHashMap<>();
		for (DiscoveredMod mod : ModPresence.forgeFamilyVisibleToFabric()) {
			if (mod == null || mod.getEcosystem() != Ecosystem.NEOFORGE) continue;
			if (mod.getSource() == null || mod.getSource().isBlank()) continue;
			Path jar;
			try {
				jar = Path.of(mod.getSource());
			} catch (RuntimeException invalid) {
				Caught.expected(invalid);
				continue;
			}
			if (!Files.isRegularFile(jar)) continue;
			if (MultiLoaderArbiter.suppressedFor(jar, Ecosystem.NEOFORGE)) continue;
			neoJars.putIfAbsent(ModFileScanner.cacheKey(jar), mod);
		}
		if (neoJars.isEmpty()) return BridgedResult.EMPTY;

		Set<String> seenClasses = new LinkedHashSet<>();
		if (alreadyPresentClassNames != null) seenClasses.addAll(alreadyPresentClassNames);

		List<BridgedPlugin> matched = new ArrayList<>();
		for (Map.Entry<Path, DiscoveredMod> entry : neoJars.entrySet()) {
			Path jar = entry.getKey();
			DiscoveredMod mod = entry.getValue();
			ModFileScanner.RawScan raw;
			try {
				raw = ModFileScanner.collectShared(jar);
			} catch (Throwable t) {
				Caught.warn(t, "[Forbric/Plugins] could not scan NeoForge jar %s for @%s plugins",
						jar.getFileName(), simpleAnnotationName(annDesc));
				continue;
			}
			for (ModFileScanner.Found f : raw.found()) {
				if (f.target() != ElementType.TYPE || !annDesc.equals(f.annotationDesc())) continue;
				String className = f.memberName();
				if (className == null || className.isBlank() || !seenClasses.add(className)) continue;
				if (!isInstantiableSubtype(className, interfaceType, loader)) continue;
				matched.add(new BridgedPlugin(className, mod.getId(), mod.getVersion(), mod.getDisplayName(), jar));
			}
		}
		return matched.isEmpty() ? BridgedResult.EMPTY : new BridgedResult(annDesc, List.copyOf(matched));
	}

	private static boolean isInstantiableSubtype(String className, Class<?> interfaceType, ClassLoader loader) {
		try {
			// Load without running <clinit> so candidate inspection has no side effects.
			Class<?> cls = Class.forName(className, false, loader);
			int mods = cls.getModifiers();
			return interfaceType.isAssignableFrom(cls) && !cls.isInterface() && !Modifier.isAbstract(mods);
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/Plugins] could not verify candidate NeoForge plugin %s against %s — skipped",
					className, interfaceType.getName());
			return false;
		}
	}

	/** Human-readable annotation name for log messages (e.g. {@code "Lcom/example/Plugin;"} &rarr; {@code "com.example.Plugin"}). */
	public static String simpleAnnotationName(String descriptor) {
		if (descriptor == null) return "";
		if (descriptor.startsWith("L") && descriptor.endsWith(";")) {
			return descriptor.substring(1, descriptor.length() - 1).replace('/', '.');
		}
		return descriptor;
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Package-unique TYPE annotation discovery (ASM bytecode only — zero classloading)
	// ---------------------------------------------------------------------------------------------------------------

	/**
	 * Finds the unique {@code TYPE}-targetable annotation descriptor in {@code interfaceType}'s package by inspecting
	 * bytecode in {@code interfaceType}'s jar/directory (without loading sibling classes). Returns {@code null} when
	 * there are 0 or 2+ such annotations.
	 */
	public static String uniquePackageTypeAnnotation(Class<?> interfaceType) {
		if (interfaceType == null || !interfaceType.isInterface() || interfaceType.isAnnotation()) return null;
		String internalName = interfaceType.getName().replace('.', '/');
		if (isPlatformPackage(internalName)) return null;

		ClassLoader loader = interfaceType.getClassLoader();
		String found = uniquePackageTypeAnnotation(internalName, loader, null);
		if (found != null) return found;

		// Fallback to CodeSource location if a custom classloader does not expose getResources().
		try {
			if (interfaceType.getProtectionDomain() != null
					&& interfaceType.getProtectionDomain().getCodeSource() != null) {
				URL location = interfaceType.getProtectionDomain().getCodeSource().getLocation();
				if (location != null && "file".equals(location.getProtocol())) {
					Path root = Path.of(location.toURI());
					int slash = internalName.lastIndexOf('/');
					if (slash > 0) {
						String pkgPrefix = internalName.substring(0, slash + 1);
						if (Files.isRegularFile(root)) {
							return uniqueTypeAnnotationInJarPackage(root, pkgPrefix, internalName);
						} else if (Files.isDirectory(root)) {
							return uniqueTypeAnnotationInDirPackage(root.resolve(pkgPrefix), pkgPrefix, internalName);
						}
					}
				}
			}
		} catch (Throwable ignored) {
			Caught.expected(ignored);
		}
		return null;
	}

	/**
	 * Finds the unique {@code TYPE}-targetable annotation descriptor in {@code interfaceInternalName}'s package by
	 * reading bytecode from the jar/directory declaring {@code interfaceInternalName} (excluding {@code excludeJar}
	 * when non-null). Returns {@code null} when there are 0 or 2+ such annotations, or when the interface cannot be
	 * located outside {@code excludeJar}.
	 */
	public static String uniquePackageTypeAnnotation(String interfaceInternalName, ClassLoader loader, Path excludeJar) {
		if (interfaceInternalName == null || interfaceInternalName.isBlank()) return null;
		int slash = interfaceInternalName.lastIndexOf('/');
		if (slash <= 0 || isPlatformPackage(interfaceInternalName)) return null;

		String pkgPrefix = interfaceInternalName.substring(0, slash + 1);
		String resource = interfaceInternalName + ".class";
		Path excludeKey = excludeJar == null ? null : ModFileScanner.cacheKey(excludeJar);

		// 1. Locate via ClassLoader.getResources (zero classloading; works for both jars and class directories).
		if (loader != null) {
			try {
				Enumeration<URL> urls = loader.getResources(resource);
				while (urls.hasMoreElements()) {
					URL url = urls.nextElement();
					String protocol = url.getProtocol();
					if ("jrt".equals(protocol)) continue;
					if ("jar".equals(protocol)) {
						Path jar = jarPathFromUrl(url);
						if (jar == null || !Files.isRegularFile(jar)) continue;
						if (excludeKey != null && excludeKey.equals(ModFileScanner.cacheKey(jar))) continue;
						return uniqueTypeAnnotationInJarPackage(jar, pkgPrefix, interfaceInternalName);
					}
					if ("file".equals(protocol)) {
						Path classFile = Path.of(url.toURI());
						Path pkgDir = classFile.getParent();
						if (pkgDir == null || !Files.isDirectory(pkgDir)) continue;
						return uniqueTypeAnnotationInDirPackage(pkgDir, pkgPrefix, interfaceInternalName);
					}
				}
			} catch (Throwable t) {
				Caught.expected(t);
			}
		}

		// 2. Fallback: search jars known to ModPresence (handles tests/contexts where mod jars are not on loader).
		for (Path candidateJar : knownModJars()) {
			Path key = ModFileScanner.cacheKey(candidateJar);
			if (excludeKey != null && excludeKey.equals(key)) continue;
			if (!jarContainsEntry(candidateJar, resource)) continue;
			return uniqueTypeAnnotationInJarPackage(candidateJar, pkgPrefix, interfaceInternalName);
		}
		return null;
	}

	private static boolean isPlatformPackage(String internalName) {
		return internalName.startsWith("java/")
				|| internalName.startsWith("javax/")
				|| internalName.startsWith("jdk/")
				|| internalName.startsWith("sun/")
				|| internalName.startsWith("org/objectweb/asm/");
	}

	private static Path jarPathFromUrl(URL jarUrl) {
		try {
			String spec = jarUrl.getFile();
			int bang = spec.indexOf("!/");
			if (bang <= 0) return null;
			URI jarUri = URI.create(spec.substring(0, bang));
			return "file".equals(jarUri.getScheme()) ? Path.of(jarUri) : null;
		} catch (RuntimeException invalid) {
			Caught.expected(invalid);
			return null;
		}
	}

	private static List<Path> knownModJars() {
		Map<Path, Path> jars = new LinkedHashMap<>();
		for (DiscoveredMod mod : ModPresence.forgeFamilyMods()) addJarIfRegular(jars, mod);
		for (DiscoveredMod mod : ModPresence.fabricMods()) addJarIfRegular(jars, mod);
		return List.copyOf(jars.values());
	}

	private static void addJarIfRegular(Map<Path, Path> sink, DiscoveredMod mod) {
		if (mod == null || mod.getSource() == null || mod.getSource().isBlank()) return;
		try {
			Path path = Path.of(mod.getSource());
			if (Files.isRegularFile(path)) sink.putIfAbsent(ModFileScanner.cacheKey(path), path);
		} catch (RuntimeException invalid) {
			Caught.expected(invalid);
		}
	}

	private static boolean jarContainsEntry(Path jar, String entryName) {
		try (JarFile zip = new JarFile(jar.toFile())) {
			return zip.getEntry(entryName) != null;
		} catch (IOException unreadable) {
			Caught.expected(unreadable);
			return false;
		}
	}

	private static String uniqueTypeAnnotationInJarPackage(Path jar, String pkgPrefix, String interfaceInternalName) {
		Path keyRoot = ModFileScanner.cacheKey(jar);
		long mtime = lastModifiedMillis(jar);
		PackageKey cacheKey = new PackageKey(keyRoot, mtime, pkgPrefix);
		String cached = PACKAGE_UNIQUE_ANNOTATION.get(cacheKey);
		if (NO_UNIQUE_ANNOTATION.equals(cached)) return null;

		try (JarFile zip = new JarFile(jar.toFile())) {
			if (!isInterfaceClassInJar(zip, interfaceInternalName + ".class")) return null;
			if (cached != null) return cached;

			String unique = null;
			int count = 0;
			for (Enumeration<JarEntry> entries = zip.entries(); entries.hasMoreElements(); ) {
				JarEntry entry = entries.nextElement();
				String name = entry.getName();
				if (entry.isDirectory() || !isDirectPackageClass(name, pkgPrefix)) continue;
				try (InputStream in = zip.getInputStream(entry)) {
					String annDesc = inspectIfTypeAnnotation(in);
					if (annDesc != null) {
						unique = annDesc;
						count++;
						if (count > 1) break;
					}
				} catch (Throwable perClass) {
					Caught.expected(perClass);
				}
			}
			String result = count == 1 ? unique : NO_UNIQUE_ANNOTATION;
			PACKAGE_UNIQUE_ANNOTATION.put(cacheKey, result);
			return result.isEmpty() ? null : result;
		} catch (IOException unreadable) {
			Caught.expected(unreadable);
			return null;
		}
	}

	private static String uniqueTypeAnnotationInDirPackage(Path pkgDir, String pkgPrefix, String interfaceInternalName) {
		String simple = interfaceInternalName.substring(pkgPrefix.length());
		Path ifaceFile = pkgDir.resolve(simple + ".class");
		if (!Files.isRegularFile(ifaceFile)) return null;
		try (InputStream in = Files.newInputStream(ifaceFile)) {
			if (!isInterfaceClass(in)) return null;
		} catch (Throwable unreadable) {
			Caught.expected(unreadable);
			return null;
		}

		Path normDir = pkgDir.toAbsolutePath().normalize();
		PackageKey cacheKey = new PackageKey(normDir, lastModifiedMillis(normDir), pkgPrefix);
		String cached = PACKAGE_UNIQUE_ANNOTATION.get(cacheKey);
		if (cached != null) return cached.isEmpty() ? null : cached;

		String unique = null;
		int count = 0;
		try (var stream = Files.list(pkgDir)) {
			for (Path file : stream.toList()) {
				String fileName = file.getFileName().toString();
				if (!Files.isRegularFile(file) || !fileName.endsWith(".class")) continue;
				if ("package-info.class".equals(fileName) || "module-info.class".equals(fileName)) continue;
				try (InputStream in = Files.newInputStream(file)) {
					String annDesc = inspectIfTypeAnnotation(in);
					if (annDesc != null) {
						unique = annDesc;
						count++;
						if (count > 1) break;
					}
				} catch (Throwable perClass) {
					Caught.expected(perClass);
				}
			}
		} catch (IOException unreadable) {
			Caught.expected(unreadable);
			return null;
		}
		String result = count == 1 ? unique : NO_UNIQUE_ANNOTATION;
		PACKAGE_UNIQUE_ANNOTATION.put(cacheKey, result);
		return result.isEmpty() ? null : result;
	}

	private static boolean isDirectPackageClass(String entryName, String pkgPrefix) {
		if (!entryName.startsWith(pkgPrefix) || !entryName.endsWith(".class")) return false;
		if (entryName.indexOf('/', pkgPrefix.length()) >= 0) return false;
		String fileName = entryName.substring(pkgPrefix.length());
		return !"package-info.class".equals(fileName) && !"module-info.class".equals(fileName);
	}

	private static boolean isInterfaceClassInJar(JarFile zip, String entryName) {
		ZipEntry entry = zip.getEntry(entryName);
		if (entry == null) return false;
		try (InputStream in = zip.getInputStream(entry)) {
			return isInterfaceClass(in);
		} catch (Throwable unreadable) {
			Caught.expected(unreadable);
			return false;
		}
	}

	private static boolean isInterfaceClass(InputStream classBytes) throws IOException {
		boolean[] ok = {false};
		new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
			@Override
			public void visit(int version, int access, String name, String signature, String superName,
					String[] interfaces) {
				ok[0] = (access & Opcodes.ACC_INTERFACE) != 0 && (access & Opcodes.ACC_ANNOTATION) == 0;
			}
		}, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		return ok[0];
	}

	/**
	 * Reads class bytecode via ASM without classloading and returns its descriptor ({@code "Lpkg/Ann;"}) if and only if
	 * it is an annotation type whose {@code @Target} includes {@code ElementType.TYPE} (or omits {@code @Target},
	 * which per JLS §9.6.4.1 includes {@code TYPE}).
	 */
	static String inspectIfTypeAnnotation(InputStream classBytes) throws IOException {
		String[] internalName = {null};
		boolean[] isAnnotation = {false};
		boolean[] hasTarget = {false};
		boolean[] targetsType = {false};

		new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
			@Override
			public void visit(int version, int access, String name, String signature, String superName,
					String[] interfaces) {
				internalName[0] = name;
				isAnnotation[0] = (access & Opcodes.ACC_ANNOTATION) != 0;
			}

			@Override
			public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
				if (!isAnnotation[0] || !TARGET_DESC.equals(descriptor)) return null;
				hasTarget[0] = true;
				return new AnnotationVisitor(Opcodes.ASM9) {
					@Override
					public AnnotationVisitor visitArray(String name) {
						if (!"value".equals(name)) return null;
						return new AnnotationVisitor(Opcodes.ASM9) {
							@Override
							public void visitEnum(String ignored, String desc, String value) {
								if (ELEMENT_TYPE_DESC.equals(desc) && "TYPE".equals(value)) {
									targetsType[0] = true;
								}
							}
						};
					}
				};
			}
		}, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

		if (!isAnnotation[0] || internalName[0] == null) return null;
		if (hasTarget[0] && !targetsType[0]) return null;
		return "L" + internalName[0] + ";";
	}

	private static long lastModifiedMillis(Path path) {
		try {
			return Files.getLastModifiedTime(path).toMillis();
		} catch (IOException | SecurityException unreadable) {
			Caught.expected(unreadable);
			return 0L;
		}
	}
}
