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

package net.forbric.kernel.transform;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.SequencedMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

import net.forbric.api.Ecosystem;
import net.forbric.api.ModCatalog;
import net.forbric.kernel.boot.KernelModCatalog;
import net.forbric.kernel.boot.MultiLoaderArbiter;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Discovers and runs guest NeoForge {@code ClassProcessorProvider} and {@code ClassProcessor} services inside
 * Forbric's unified transformation pipeline.
 *
 * <p>Genuine FML 11 loads {@code ClassProcessor} and {@code ClassProcessorProvider} services from NeoForge mod jars
 * and {@code FMLModType=LIBRARY} jars and runs them in topological order according to {@code OrderingHint},
 * {@code runsBefore()}, and {@code runsAfter()}. Processors ordered before Mixin are registered into
 * {@link TransformPhase#COREMOD}; processors with {@code OrderingHint.LATE} or {@code runsAfter(ClassProcessorIds.MIXIN)}
 * (or transitively after one) run in the post-Mixin hook on {@code ForbricClassLoader}.
 *
 * <p>Every processor invocation is guarded against re-entrancy and exceptions: a broken processor logs via
 * {@link Caught}, attributes a DEGRADED mark to its owning jar, and leaves class bytes unchanged so unrelated classes
 * continue loading. Disable with {@code -Dforbric.neoClassProcessors=off}.
 */
public final class NeoGuestClassProcessors {
	public static final String SWITCH = "forbric.neoClassProcessors";

	public static final String PROCESSOR_SPI = "net.neoforged.neoforgespi.transformation.ClassProcessor";
	public static final String PROVIDER_SPI = "net.neoforged.neoforgespi.transformation.ClassProcessorProvider";
	public static final List<String> SERVICES = List.of(PROCESSOR_SPI, PROVIDER_SPI);

	private static final String MIXIN_ID = "fml:mixin";
	private static final BiConsumer<String, String[]> NO_AUDIT = (a, b) -> { };

	private record Failure(Path jar, String name, String detail) {
	}

	private static final Set<String> EXECUTED_SERVICES = ConcurrentHashMap.newKeySet();
	private static final List<Failure> FAILURES = Collections.synchronizedList(new ArrayList<>());

	private final List<GuestProcessorTransformer> preMixin;
	private final List<GuestProcessorTransformer> postMixin;

	private NeoGuestClassProcessors(List<GuestProcessorTransformer> preMixin, List<GuestProcessorTransformer> postMixin) {
		this.preMixin = List.copyOf(preMixin);
		this.postMixin = List.copyOf(postMixin);
	}

	static boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(SWITCH, "on"));
	}

	/** Clears recorded execution and failure state: at boot start and for tests. */
	public static void reset() {
		EXECUTED_SERVICES.clear();
		FAILURES.clear();
	}

	/** Whether {@code spi} on {@code jar} was discovered and wired cleanly. */
	public static boolean executed(Path jar, String spi) {
		return jar != null && spi != null && EXECUTED_SERVICES.contains(serviceKey(jar, spi));
	}

	/** Marks any jars whose class processor failed to initialize or transform as DEGRADED on {@link ModCatalog}. */
	public static void applyFailures() {
		List<Failure> snapshot;
		synchronized (FAILURES) {
			if (FAILURES.isEmpty()) return;
			snapshot = List.copyOf(FAILURES);
		}
		Set<String> marked = new HashSet<>();
		for (Failure failure : snapshot) {
			String key = key(failure.jar()) + "\0" + failure.name();
			if (!marked.add(key)) continue;
			KernelModCatalog.markByJar(String.valueOf(failure.jar().getFileName()), ModCatalog.Status.DEGRADED,
					"its NeoForge ClassProcessor " + failure.name() + " failed: " + failure.detail());
		}
	}

	/**
	 * Structural eligibility: a jar arbitrated to NeoForge, or an unowned jar with {@code FMLModType=LIBRARY} or
	 * {@code GAMELIBRARY} in its manifest. Fabric-owned and refused jars are excluded.
	 */
	public static boolean isEligible(Path jar) {
		if (jar == null || !Files.isRegularFile(jar)) return false;
		var claim = MultiLoaderArbiter.claimOf(jar);
		if (claim.ownedBy(Ecosystem.NEOFORGE)) return true;
		if (!claim.unowned()) return false;
		try (JarFile zip = new JarFile(jar.toFile(), false)) {
			Manifest manifest = zip.getManifest();
			if (manifest == null) return false;
			String type = manifest.getMainAttributes().getValue("FMLModType");
			if (type == null) return false;
			String upper = type.strip().toUpperCase(Locale.ROOT);
			return "LIBRARY".equals(upper) || "GAMELIBRARY".equals(upper);
		} catch (IOException | RuntimeException unreadable) {
			Caught.expected(unreadable);
			return false;
		}
	}

	/** Discovers guest NeoForge class processors from {@code jars} using {@link #isEligible(Path)}. */
	public static NeoGuestClassProcessors discover(ClassLoader gameLoader, List<Path> jars) {
		return discover(gameLoader, jars, NeoGuestClassProcessors::isEligible);
	}

	/**
	 * Discovers, orders, and links all guest {@code ClassProcessorProvider} and {@code ClassProcessor} services from
	 * eligible {@code jars} on {@code gameLoader}.
	 */
	public static NeoGuestClassProcessors discover(ClassLoader gameLoader, List<Path> jars, Predicate<Path> eligible) {
		if (gameLoader == null || jars == null || jars.isEmpty()) {
			return new NeoGuestClassProcessors(List.of(), List.of());
		}
		if (!enabled()) {
			ForbricLog.warn("[Forbric/ClassProcessor] -D%s=off — guest NeoForge ClassProcessor services are not run",
					SWITCH);
			return new NeoGuestClassProcessors(List.of(), List.of());
		}

		List<DeclaredService> declaredProviders = new ArrayList<>();
		List<DeclaredService> declaredProcessors = new ArrayList<>();
		Set<String> seenProviders = new LinkedHashSet<>();
		Set<String> seenProcessors = new LinkedHashSet<>();

		for (Path jar : jars) {
			if (jar == null || !Files.isRegularFile(jar) || !eligible.test(jar)) continue;
			Path norm = key(jar);
			for (String provider : serviceClasses(norm, PROVIDER_SPI)) {
				if (seenProviders.add(provider)) declaredProviders.add(new DeclaredService(norm, provider));
			}
			for (String processor : serviceClasses(norm, PROCESSOR_SPI)) {
				if (seenProcessors.add(processor)) declaredProcessors.add(new DeclaredService(norm, processor));
			}
		}

		if (declaredProviders.isEmpty() && declaredProcessors.isEmpty()) {
			return new NeoGuestClassProcessors(List.of(), List.of());
		}

		SpiHandle spi = SpiHandle.resolve(gameLoader);
		if (spi == null) {
			ForbricLog.warn("[Forbric/ClassProcessor] %d ClassProcessorProvider and %d ClassProcessor service(s) "
					+ "declared, but NeoForge transformation SPI is absent on the game loader",
					declaredProviders.size(), declaredProcessors.size());
			return new NeoGuestClassProcessors(List.of(), List.of());
		}

		List<CollectedProcessor> collected = new ArrayList<>();
		Set<String> seenProcessorNames = new LinkedHashSet<>();

		// 1. Run ClassProcessorProvider.createProcessors(Context, Collector)
		for (DeclaredService decl : declaredProviders) {
			try {
				Class<?> cls = Class.forName(decl.className(), true, gameLoader);
				if (!spi.providerCls().isAssignableFrom(cls)) {
					throw new ClassCastException(decl.className() + " does not implement " + PROVIDER_SPI);
				}
				Object provider = cls.getDeclaredConstructor().newInstance();
				Object ctx = spi.providerContextCtor().newInstance();
				List<Object> produced = new ArrayList<>();
				Object collector = Proxy.newProxyInstance(gameLoader, new Class<?>[] {spi.providerCollectorCls()},
						(proxy, method, args) -> {
							if ("add".equals(method.getName()) && args != null && args.length == 1 && args[0] != null) {
								produced.add(args[0]);
							}
							return null;
						});
				spi.createProcessors().invoke(provider, ctx, collector);
				for (Object proc : produced) {
					CollectedProcessor cp = inspect(decl.jar(), proc, spi, collected.size());
					if (cp != null && seenProcessorNames.add(cp.id())) {
						collected.add(cp);
					}
				}
				EXECUTED_SERVICES.add(serviceKey(decl.jar(), PROVIDER_SPI));
			} catch (Throwable failed) {
				Throwable cause = unwrap(failed);
				Caught.warn(cause, "[Forbric/ClassProcessor] ClassProcessorProvider %s from %s failed",
						decl.className(), decl.jar().getFileName());
				FAILURES.add(new Failure(decl.jar(), decl.className(), String.valueOf(cause)));
			}
		}

		// 2. Instantiate direct ClassProcessor services
		for (DeclaredService decl : declaredProcessors) {
			try {
				Class<?> cls = Class.forName(decl.className(), true, gameLoader);
				if (!spi.processorCls().isAssignableFrom(cls)) {
					throw new ClassCastException(decl.className() + " does not implement " + PROCESSOR_SPI);
				}
				Object proc = cls.getDeclaredConstructor().newInstance();
				CollectedProcessor cp = inspect(decl.jar(), proc, spi, collected.size());
				if (cp != null && seenProcessorNames.add(cp.id())) {
					collected.add(cp);
				}
				EXECUTED_SERVICES.add(serviceKey(decl.jar(), PROCESSOR_SPI));
			} catch (Throwable failed) {
				Throwable cause = unwrap(failed);
				Caught.warn(cause, "[Forbric/ClassProcessor] ClassProcessor %s from %s failed to instantiate",
						decl.className(), decl.jar().getFileName());
				FAILURES.add(new Failure(decl.jar(), decl.className(), String.valueOf(cause)));
			}
		}

		if (collected.isEmpty()) {
			return new NeoGuestClassProcessors(List.of(), List.of());
		}

		// 3. Split pre-Mixin vs post-Mixin and topologically sort each partition per FML rules.
		Set<String> postIds = determinePostMixin(collected);
		List<CollectedProcessor> preList = new ArrayList<>();
		List<CollectedProcessor> postList = new ArrayList<>();
		for (CollectedProcessor cp : collected) {
			if (postIds.contains(cp.id())) postList.add(cp);
			else preList.add(cp);
		}
		preList = sortProcessors(preList);
		postList = sortProcessors(postList);

		// 4. Link all processors with a LinkContext (SequencedMap + BytecodeProvider).
		List<CollectedProcessor> allOrdered = new ArrayList<>(preList.size() + postList.size());
		allOrdered.addAll(preList);
		allOrdered.addAll(postList);
		linkAll(gameLoader, spi, allOrdered);

		List<GuestProcessorTransformer> preTransformers = new ArrayList<>(preList.size());
		for (CollectedProcessor cp : preList) {
			preTransformers.add(new GuestProcessorTransformer(cp, spi, gameLoader));
		}
		List<GuestProcessorTransformer> postTransformers = new ArrayList<>(postList.size());
		for (CollectedProcessor cp : postList) {
			postTransformers.add(new GuestProcessorTransformer(cp, spi, gameLoader));
		}

		ForbricLog.info("[Forbric/ClassProcessor] installed %d guest NeoForge ClassProcessor(s) (%d pre-Mixin in "
				+ "COREMOD, %d post-Mixin): %s",
				allOrdered.size(), preTransformers.size(), postTransformers.size(),
				allOrdered.stream().map(cp -> cp.id() + " [" + cp.jar().getFileName() + "]").toList());

		return new NeoGuestClassProcessors(preTransformers, postTransformers);
	}

	/** Registers all pre-Mixin guest class processors into {@link TransformPhase#COREMOD}. */
	public void registerPreMixin(TransformChain chain) {
		if (chain == null || preMixin.isEmpty()) return;
		for (int i = 0; i < preMixin.size(); i++) {
			// Negative base for EARLY, 0+ for DEFAULT, preserving exact FML topological order via sortIndex.
			GuestProcessorTransformer t = preMixin.get(i);
			int sortIndex = (t.orderingRank() < 0 ? -1000 : 100) + i;
			chain.register(TransformPhase.COREMOD, t, sortIndex);
		}
	}

	/** Returns the post-Mixin transformation hook, or {@code null} when no post-Mixin processors were discovered. */
	public BiFunction<String, byte[], byte[]> postMixinTransformer() {
		if (postMixin.isEmpty()) return null;
		List<GuestProcessorTransformer> list = this.postMixin;
		return (className, bytes) -> {
			if (bytes == null) return null;
			byte[] current = bytes;
			for (GuestProcessorTransformer t : list) {
				byte[] next = t.transform(className, current, null);
				if (next != null) current = next;
			}
			return current;
		};
	}

	/** Pre-Mixin guest transformers, in FML execution order. */
	public List<ClassTransformer> preMixinTransformers() {
		return List.copyOf(preMixin);
	}

	/** Post-Mixin guest transformers, in FML execution order. */
	public List<ClassTransformer> postMixinTransformers() {
		return List.copyOf(postMixin);
	}

	public boolean isEmpty() {
		return preMixin.isEmpty() && postMixin.isEmpty();
	}

	private record DeclaredService(Path jar, String className) {
	}

	private record CollectedProcessor(
			Path jar,
			Object instance,
			Object processorNameObj,
			String id,
			int orderingRank,
			Set<String> runsBefore,
			Set<String> runsAfter,
			int discoveryOrder) {
	}

	private static CollectedProcessor inspect(Path jar, Object proc, SpiHandle spi, int order) {
		try {
			Object nameObj = spi.name().invoke(proc);
			String id = String.valueOf(nameObj);
			Object hintObj = spi.orderingHint().invoke(proc);
			int rank = switch (String.valueOf(hintObj)) {
				case "EARLY" -> -1;
				case "LATE" -> 1;
				default -> 0;
			};
			Set<String> before = toIdSet(spi.runsBefore().invoke(proc));
			Set<String> after = toIdSet(spi.runsAfter().invoke(proc));
			return new CollectedProcessor(jar, proc, nameObj, id, rank, before, after, order);
		} catch (Throwable failed) {
			Throwable cause = unwrap(failed);
			Caught.warn(cause, "[Forbric/ClassProcessor] could not inspect ClassProcessor %s from %s",
					proc.getClass().getName(), jar.getFileName());
			FAILURES.add(new Failure(jar, proc.getClass().getName(), String.valueOf(cause)));
			return null;
		}
	}

	private static Set<String> toIdSet(Object raw) {
		if (!(raw instanceof Set<?> set) || set.isEmpty()) return Set.of();
		Set<String> out = new LinkedHashSet<>();
		for (Object item : set) if (item != null) out.add(String.valueOf(item));
		return Set.copyOf(out);
	}

	/**
	 * Processors with {@code OrderingHint.LATE} or {@code runsAfter(fml:mixin)}, plus any processor constrained to run
	 * after one of them (unless explicitly constrained {@code runsBefore(fml:mixin)}).
	 */
	private static Set<String> determinePostMixin(List<CollectedProcessor> all) {
		Set<String> post = new LinkedHashSet<>();
		for (CollectedProcessor cp : all) {
			if (cp.runsBefore().contains(MIXIN_ID)) continue;
			if (cp.orderingRank() > 0 || cp.runsAfter().contains(MIXIN_ID)) {
				post.add(cp.id());
			}
		}
		boolean changed = true;
		while (changed) {
			changed = false;
			for (CollectedProcessor cp : all) {
				if (post.contains(cp.id()) || cp.runsBefore().contains(MIXIN_ID)) continue;
				boolean afterPost = cp.runsAfter().stream().anyMatch(post::contains);
				if (!afterPost) {
					for (CollectedProcessor other : all) {
						if (post.contains(other.id()) && other.runsBefore().contains(cp.id())) {
							afterPost = true;
							break;
						}
					}
				}
				if (afterPost) {
					post.add(cp.id());
					changed = true;
				}
			}
		}
		return post;
	}

	/** Topological sort honoring {@code runsBefore}/{@code runsAfter}, broken by orderingHint rank then name. */
	private static List<CollectedProcessor> sortProcessors(List<CollectedProcessor> items) {
		if (items.size() < 2) return items;
		Map<String, CollectedProcessor> byId = new LinkedHashMap<>();
		for (CollectedProcessor cp : items) byId.put(cp.id(), cp);

		Map<String, Integer> inDegree = new HashMap<>();
		Map<String, Set<String>> edges = new HashMap<>();
		for (CollectedProcessor cp : items) {
			inDegree.put(cp.id(), 0);
			edges.put(cp.id(), new LinkedHashSet<>());
		}
		for (CollectedProcessor cp : items) {
			for (String after : cp.runsAfter()) {
				if (byId.containsKey(after) && !after.equals(cp.id()) && edges.get(after).add(cp.id())) {
					inDegree.merge(cp.id(), 1, Integer::sum);
				}
			}
			for (String before : cp.runsBefore()) {
				if (byId.containsKey(before) && !before.equals(cp.id()) && edges.get(cp.id()).add(before)) {
					inDegree.merge(before, 1, Integer::sum);
				}
			}
		}

		PriorityQueue<CollectedProcessor> ready = new PriorityQueue<>(
				Comparator.comparingInt(CollectedProcessor::orderingRank)
						.thenComparing(CollectedProcessor::id)
						.thenComparingInt(CollectedProcessor::discoveryOrder));
		for (CollectedProcessor cp : items) {
			if (inDegree.get(cp.id()) == 0) ready.add(cp);
		}

		List<CollectedProcessor> ordered = new ArrayList<>(items.size());
		while (!ready.isEmpty()) {
			CollectedProcessor current = ready.poll();
			ordered.add(current);
			for (String next : edges.get(current.id())) {
				if (inDegree.merge(next, -1, Integer::sum) == 0) {
					ready.add(byId.get(next));
				}
			}
		}

		if (ordered.size() != items.size()) {
			ForbricLog.warn("[Forbric/ClassProcessor] cyclic runsBefore/runsAfter among guest NeoForge ClassProcessors; "
					+ "falling back to deterministic order for remaining entries");
			Set<String> placed = new HashSet<>();
			for (CollectedProcessor cp : ordered) placed.add(cp.id());
			for (CollectedProcessor cp : items) {
				if (placed.add(cp.id())) ordered.add(cp);
			}
		}
		return ordered;
	}

	@SuppressWarnings({"rawtypes", "unchecked"})
	private static void linkAll(ClassLoader gameLoader, SpiHandle spi, List<CollectedProcessor> ordered) {
		if (spi.link() == null || spi.linkContextCtor() == null || spi.bytecodeProviderCls() == null) return;
		SequencedMap rawMap = new LinkedHashMap();
		for (CollectedProcessor cp : ordered) rawMap.put(cp.processorNameObj(), cp.instance());
		SequencedMap unmodifiable = Collections.unmodifiableSequencedMap(rawMap);

		Object bytecodeProvider = Proxy.newProxyInstance(gameLoader, new Class<?>[] {spi.bytecodeProviderCls()},
				(proxy, method, args) -> {
					if ("getByteCode".equals(method.getName()) && args != null && args.length == 1
							&& args[0] instanceof String className) {
						String resource = className.replace('.', '/') + ".class";
						try (InputStream in = gameLoader.getResourceAsStream(resource)) {
							if (in == null) throw new ClassNotFoundException(className);
							return in.readAllBytes();
						}
					}
					return null;
				});

		for (CollectedProcessor cp : ordered) {
			try {
				Object linkCtx = spi.linkContextCtor().newInstance(unmodifiable, bytecodeProvider);
				spi.link().invoke(cp.instance(), linkCtx);
			} catch (Throwable failed) {
				Throwable cause = unwrap(failed);
				Caught.warn(cause, "[Forbric/ClassProcessor] link() failed for %s from %s",
						cp.id(), cp.jar().getFileName());
				FAILURES.add(new Failure(cp.jar(), cp.id(), "link failed: " + cause));
			}
		}
	}

	/** Adapts a single NeoForge {@code ClassProcessor} to Forbric's {@link ClassTransformer}. */
	private static final class GuestProcessorTransformer implements ClassTransformer {
		private final CollectedProcessor meta;
		private final SpiHandle spi;
		private final ClassLoader gameLoader;
		private final ThreadLocal<Boolean> active = ThreadLocal.withInitial(() -> Boolean.FALSE);

		GuestProcessorTransformer(CollectedProcessor meta, SpiHandle spi, ClassLoader gameLoader) {
			this.meta = meta;
			this.spi = spi;
			this.gameLoader = gameLoader;
		}

		int orderingRank() {
			return meta.orderingRank();
		}

		@Override
		public byte[] transform(String className, byte[] classBytes, TransformContext context) {
			if (classBytes == null || Boolean.TRUE.equals(active.get())) return classBytes;
			active.set(Boolean.TRUE);
			try {
				Type type = Type.getObjectType(className.replace('.', '/'));
				Object selCtx = spi.selectionContextCtor().newInstance(type, false);
				if (!(Boolean) spi.handlesClass().invoke(meta.instance(), selCtx)) {
					return classBytes;
				}
				ClassNode node = new ClassNode();
				new ClassReader(classBytes).accept(node, 0);
				Supplier<byte[]> sha = () -> sha256(classBytes);
				Object txCtx = spi.transformationContextCtor().newInstance(type, node, false, NO_AUDIT, sha);
				Object flags = spi.processClass().invoke(meta.instance(), txCtx);
				if (spi.afterProcessing() != null && spi.afterProcessingContextCtor() != null) {
					spi.afterProcessing().invoke(meta.instance(), spi.afterProcessingContextCtor().newInstance(type));
				}
				int writerFlags = NeoEnumExtensionInjector.writerFlags(flags);
				if (writerFlags < 0) return classBytes;
				ClassWriter writer = (writerFlags & ClassWriter.COMPUTE_FRAMES) != 0
						? new ResourceClassWriter(writerFlags, gameLoader)
						: new ClassWriter(writerFlags);
				node.accept(writer);
				return writer.toByteArray();
			} catch (Throwable failed) {
				Throwable cause = unwrap(failed);
				Caught.warn(cause, "[Forbric/ClassProcessor] %s (from %s) failed on %s — leaving class unchanged",
						meta.id(), meta.jar().getFileName(), className);
				FAILURES.add(new Failure(meta.jar(), meta.id(), "on " + className + ": " + cause));
				return classBytes;
			} finally {
				active.set(Boolean.FALSE);
			}
		}

		@Override
		public String name() {
			return "forbric:neo-guest-processor:" + meta.id();
		}

		@Override
		public AnchorSet anchors() {
			return AnchorSet.scanned("guest NeoForge ClassProcessor " + meta.id() + " from " + meta.jar().getFileName());
		}
	}

	/**
	 * {@link ClassWriter} for {@code COMPUTE_FRAMES} that resolves supertype hierarchies from class resources instead
	 * of calling {@code Class.forName}, avoiding recursive class loading during transformation.
	 */
	private static final class ResourceClassWriter extends ClassWriter {
		private final ClassLoader loader;

		ResourceClassWriter(int flags, ClassLoader loader) {
			super(flags);
			this.loader = loader;
		}

		@Override
		protected String getCommonSuperClass(String type1, String type2) {
			if (type1.equals(type2)) return type1;
			if ("java/lang/Object".equals(type1) || "java/lang/Object".equals(type2)) return "java/lang/Object";
			Set<String> ancestors = new HashSet<>();
			String cur = type1;
			while (cur != null) {
				ancestors.add(cur);
				if (cur.equals(type2)) return type2;
				cur = superNameOf(cur);
			}
			cur = type2;
			while (cur != null) {
				if (ancestors.contains(cur)) return cur;
				cur = superNameOf(cur);
			}
			return "java/lang/Object";
		}

		private String superNameOf(String internalName) {
			if ("java/lang/Object".equals(internalName)) return null;
			try (InputStream in = loader.getResourceAsStream(internalName + ".class")) {
				if (in == null) return "java/lang/Object";
				ClassReader cr = new ClassReader(in.readAllBytes());
				if ((cr.getAccess() & Opcodes.ACC_INTERFACE) != 0) return "java/lang/Object";
				return cr.getSuperName();
			} catch (IOException | RuntimeException unreadable) {
				Caught.expected(unreadable);
				return "java/lang/Object";
			}
		}
	}

	private record SpiHandle(
			Class<?> processorCls,
			Class<?> providerCls,
			Class<?> providerCollectorCls,
			Constructor<?> providerContextCtor,
			Method createProcessors,
			Method name,
			Method orderingHint,
			Method runsBefore,
			Method runsAfter,
			Method handlesClass,
			Method processClass,
			Method afterProcessing,
			Method link,
			Constructor<?> selectionContextCtor,
			Constructor<?> transformationContextCtor,
			Constructor<?> afterProcessingContextCtor,
			Constructor<?> linkContextCtor,
			Class<?> bytecodeProviderCls) {

		static SpiHandle resolve(ClassLoader gameLoader) {
			try {
				Class<?> processor = Class.forName(PROCESSOR_SPI, false, gameLoader);
				Class<?> provider = Class.forName(PROVIDER_SPI, false, gameLoader);
				Class<?> providerCtx = Class.forName(PROVIDER_SPI + "$Context", false, gameLoader);
				Class<?> providerCol = Class.forName(PROVIDER_SPI + "$Collector", false, gameLoader);
				Class<?> selCtx = Class.forName(PROCESSOR_SPI + "$SelectionContext", false, gameLoader);
				Class<?> txCtx = Class.forName(PROCESSOR_SPI + "$TransformationContext", false, gameLoader);
				Class<?> afterCtx = null;
				Method afterProc = null;
				try {
					afterCtx = Class.forName(PROCESSOR_SPI + "$AfterProcessingContext", false, gameLoader);
					afterProc = processor.getMethod("afterProcessing", afterCtx);
				} catch (ClassNotFoundException | NoSuchMethodException absent) {
					Caught.expected(absent);
				}
				Class<?> linkCtx = null;
				Class<?> bcProv = null;
				Method linkMethod = null;
				try {
					linkCtx = Class.forName(PROCESSOR_SPI + "$LinkContext", false, gameLoader);
					bcProv = Class.forName("net.neoforged.neoforgespi.transformation.BytecodeProvider", false, gameLoader);
					linkMethod = processor.getMethod("link", linkCtx);
				} catch (ClassNotFoundException | NoSuchMethodException absent) {
					Caught.expected(absent);
				}
				return new SpiHandle(
						processor,
						provider,
						providerCol,
						providerCtx.getConstructor(),
						provider.getMethod("createProcessors", providerCtx, providerCol),
						processor.getMethod("name"),
						processor.getMethod("orderingHint"),
						processor.getMethod("runsBefore"),
						processor.getMethod("runsAfter"),
						processor.getMethod("handlesClass", selCtx),
						processor.getMethod("processClass", txCtx),
						afterProc,
						linkMethod,
						selCtx.getConstructor(Type.class, boolean.class),
						txCtx.getConstructor(Type.class, ClassNode.class, boolean.class, BiConsumer.class, Supplier.class),
						afterCtx == null ? null : afterCtx.getConstructor(Type.class),
						linkCtx == null ? null : linkCtx.getConstructor(SequencedMap.class, bcProv),
						bcProv);
			} catch (ClassNotFoundException | NoSuchMethodException | LinkageError absent) {
				Caught.expected(absent);
				return null;
			}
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
			Caught.warn(unreadable, "[Forbric/ClassProcessor] could not read META-INF/services/%s from %s",
					spi, jar.getFileName());
		}
		return out;
	}

	private static byte[] sha256(byte[] input) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(input);
		} catch (java.security.NoSuchAlgorithmException impossible) {
			throw new AssertionError(impossible);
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
