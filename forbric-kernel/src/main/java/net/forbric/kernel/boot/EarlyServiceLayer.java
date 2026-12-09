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

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.CodeSigner;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.json.JsonFormat;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

import net.fabricmc.api.EnvType;
import net.forbric.kernel.classloading.DelegationPolicy;
import net.forbric.kernel.classloading.ForbricClassLoader;
import net.forbric.kernel.mixin.ForbricMixinService;
import net.forbric.kernel.mixin.KernelMixinBootstrap;
import net.forbric.kernel.mixin.MixinConfigOwners;
import net.forbric.kernel.mixin.MixinFit;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Replicates NeoForge FML 11's {@code "FML Early Services"} loader topology inside Forbric's merged classloader graph.
 *
 * <p>Genuine {@code FMLLoader.create} loads the top-level early-service jars of {@code mods/} ({@code EarlyServiceJars})
 * into a {@link URLClassLoader} named {@value #LOADER_NAME} whose parent is the bootstrap class loader ({@code app}
 * under standard {@code java -cp} launch) — the same loader that defines Minecraft's libraries (LWJGL, Gson, …) and sits
 * above the game class loader. Early-service providers ({@code GraphicsBootstrapper}s such as Ixeris and Sodium's
 * {@code SodiumWorkarounds}) run in that layer before mod discovery and Mixin:
 * <ul>
 *   <li>Providers verify the loader names ({@value #LOADER_NAME} over {@code app}), read library bytes from their
 *       parent's resources, and may define helper or transformed library classes directly into their parent via
 *       {@code ClassLoader.defineClass}.</li>
 *   <li>The game class loader sits below both loaders, so anything a provider defines into its parent — or initializes
 *       inside {@value #LOADER_NAME} — is the single class identity the game links against.</li>
 * </ul>
 *
 * <p>Under Forbric, Minecraft's libraries live on {@link ForbricClassLoader} ({@code forbric}) so Fabric mixins can
 * target them. Putting early-service jars on {@code forbric} broke all three parts of FML's contract: the provider ran
 * under the wrong loader name, saw a parent that did not own the game's LWJGL copy, and ran after Mixin had already
 * defined classes from the wrapper jar into {@code forbric}.
 *
 * <p>This layer keeps the merged topology sound with two loaders:
 * <ol>
 *   <li><b>Bootstrap stand-in ({@code B})</b> — named after the JVM's application class loader ({@code app}), with no
 *       URLs of its own. Its resource lookups read from {@code forbric}'s owned jars (so a provider reading
 *       {@code org/lwjgl/glfw/GLFW.class} gets the exact bytes the game would define). Once a provider defines any class
 *       in a runtime package into {@code B}, {@code B} claims that entire package ({@link ClassLoader#getDefinedPackage})
 *       and defines any remaining game-owned classes of that package itself (avoiding split nestmates such as
 *       {@code GLFW} and {@code GLFW$Functions}, while never duplicating a class {@code forbric} already defined).
 *       {@code B} never sees {@code E}'s jars, preserving FML's parent-before-child visibility so a provider's
 *       topological class-loading loop receives {@code NoClassDefFoundError} until each dependency is defined.</li>
 *   <li><b>Early-service loader ({@code E})</b> — a {@link URLClassLoader} named {@value #LOADER_NAME} with parent
 *       {@code B}, holding only the NeoForge early-service jars (which are excluded from {@code forbric}'s owned URLs).
 *       Platform packages ({@link DelegationPolicy#alwaysGame}) and {@link DelegationPolicy#alwaysParent} delegate to
 *       {@code forbric} / the boot parent so FML API and logging have one copy; classes owned by {@code forbric}
 *       (MC libraries) delegate parent-first to {@code forbric}; classes present only in {@code E}'s jars are defined by
 *       {@code E}.</li>
 * </ol>
 *
 * <p>Lock ordering is strictly one-way ({@code lock_E -> lock_B -> lock_F}): {@link ForbricClassLoader#loadClass} and
 * {@link ForbricClassLoader#isClassLoadedByName} release {@code lock_F(name)} before consulting this layer, {@code B}
 * never delegates to {@code E}, and {@code B}/{@code E} delegate to {@code forbric} through own-only entry points that
 * never recurse back into this layer.
 */
public final class EarlyServiceLayer implements Closeable {
	/** The class loader name genuine FML 11 gives its early-service {@link URLClassLoader}. */
	public static final String LOADER_NAME = "FML Early Services";

	private final ForbricClassLoader gameLoader;
	private final BootstrapStandIn bootstrap;
	private final EarlyServicesLoader services;
	private final List<Path> jars;
	private final Set<String> reportedDuplicates = ConcurrentHashMap.newKeySet();
	private final Set<String> reportedMixinConflicts = ConcurrentHashMap.newKeySet();

	private EarlyServiceLayer(ForbricClassLoader gameLoader, BootstrapStandIn bootstrap, EarlyServicesLoader services,
			List<Path> jars) {
		this.gameLoader = gameLoader;
		this.bootstrap = bootstrap;
		this.services = services;
		this.jars = List.copyOf(jars);
	}

	/**
	 * The parent loader name a provider sees under genuine FML's {@code java -cp} launch: the system class loader's name
	 * ({@code "app"} on standard JVMs).
	 */
	public static String bootstrapLoaderName() {
		ClassLoader system = ClassLoader.getSystemClassLoader();
		String name = system == null ? null : system.getName();
		return (name == null || name.isBlank()) ? "app" : name;
	}

	/**
	 * Builds the early-service layer for {@code earlyServiceJars} and attaches it to {@code gameLoader}. The jars must
	 * have been excluded from {@code gameLoader}'s owned URLs ({@link KernelOwnedClasspath#compose}).
	 */
	public static EarlyServiceLayer attach(ForbricClassLoader gameLoader, List<Path> earlyServiceJars)
			throws MalformedURLException {
		URL[] urls = new URL[earlyServiceJars.size()];
		List<String> names = new ArrayList<>(earlyServiceJars.size());
		for (int i = 0; i < earlyServiceJars.size(); i++) {
			Path jar = earlyServiceJars.get(i);
			urls[i] = jar.toUri().toURL();
			names.add(String.valueOf(jar.getFileName()));
		}
		ClassLoader bootParent = gameLoader.getParent();
		BootstrapStandIn bootstrap = new BootstrapStandIn(gameLoader, bootParent);
		EarlyServicesLoader services = new EarlyServicesLoader(urls, bootstrap, gameLoader, bootParent);
		EarlyServiceLayer layer = new EarlyServiceLayer(gameLoader, bootstrap, services, earlyServiceJars);
		gameLoader.setEarlyServiceLayer(layer);
		ForbricLog.info("[Forbric/EarlyServices] created %s layer (%d jar(s), parent=%s): %s",
				LOADER_NAME, earlyServiceJars.size(), bootstrap.getName(), names);
		return layer;
	}

	/** The {@value #LOADER_NAME} {@link URLClassLoader} that loads early-service providers and their wrapper classes. */
	public ClassLoader serviceLoader() {
		return services;
	}

	/** The bootstrap stand-in parent of {@link #serviceLoader()}, named {@link #bootstrapLoaderName()}. */
	public ClassLoader bootstrapLoader() {
		return bootstrap;
	}

	/** The early-service jars held by this layer, in discovery order. */
	public List<Path> jars() {
		return jars;
	}

	/** Every named runtime package in which at least one class has been defined in the bootstrap stand-in. */
	public Set<String> claimedPackages() {
		return bootstrap.claimedPackages();
	}

	/** Whether {@code pkg} has been claimed by a class definition in the bootstrap stand-in. */
	public boolean claimsPackage(String pkg) {
		return bootstrap.claimsPackage(pkg);
	}

	/**
	 * Consulted by {@link ForbricClassLoader#loadClass} before checking its own jars: returns any class defined by or
	 * claimed in the bootstrap stand-in, or — when {@code gameLoader} has no owned copy of the class — defined directly
	 * from one of the early-service jars in {@link #serviceLoader()}. Never recurses back into {@code gameLoader.loadClass}.
	 */
	public Class<?> loadForGame(String name) throws ClassNotFoundException {
		Class<?> fromBootstrap = bootstrap.loadOwnOrClaimed(name);
		if (fromBootstrap != null) return fromBootstrap;
		return services.loadOwnIfPresent(name);
	}

	/** Whether either loader in this layer has already defined {@code name}. */
	public boolean isDefined(String name) {
		return bootstrap.hasDefinedClass(name) || services.hasDefinedClass(name);
	}

	/** A resource present in one of the early-service jars, or {@code null}. Does not delegate to parent or game loader. */
	public URL findEarlyResource(String name) {
		return services.findResource(name);
	}

	/** Every resource with {@code name} present in the early-service jars. Does not delegate to parent or game loader. */
	public Enumeration<URL> findEarlyResources(String name) throws IOException {
		return services.findResources(name);
	}

	/** Raw bytes of a class stored in an early-service jar, for Mixin inspection; {@code null} if absent. */
	public byte[] readEarlyClassBytes(String binaryName) {
		URL url = services.findResource(binaryName.replace('.', '/') + ".class");
		if (url == null) return null;
		try (InputStream in = url.openStream()) {
			return in.readAllBytes();
		} catch (IOException unreadable) {
			Caught.warn(unreadable, "[Forbric/EarlyServices] could not read %s from %s; Mixin sees no bytes for it",
					binaryName, url);
			return null;
		}
	}

	/**
	 * Reports any class name that a provider defined into the bootstrap stand-in even though {@code forbric} had already
	 * defined that exact class name. Such a split leaves the game linking against {@code forbric}'s earlier copy instead
	 * of the provider's definition and must never stay silent.
	 */
	public void auditDuplicateDefinitions(String provider, Path jar) {
		for (String definedInGame : gameLoader.definedClassNames()) {
			if (!bootstrap.hasDefinedClass(definedInGame)) continue;
			if (!reportedDuplicates.add(definedInGame)) continue;
			Caught.warn(new IllegalStateException(definedInGame + " defined in both " + bootstrap.getName()
					+ " and " + gameLoader.getName()),
					"[Forbric/EarlyWindow] GraphicsBootstrapper %s (%s) defined %s into %s, but %s had already defined "
							+ "it — the game keeps linking against %s's earlier definition",
					provider, jar == null ? "?" : jar.getFileName(), definedInGame, bootstrap.getName(),
					gameLoader.getName(), gameLoader.getName());
		}
	}

	/**
	 * Reports any registered mixin whose target lies in a package claimed by the bootstrap stand-in. Classes defined by
	 * {@code B} bypass {@code forbric}'s transform pipeline (as classes in {@code app} do on genuine NeoForge), so a
	 * mixin targeting them cannot weave them and must be reported loudly rather than silently doing nothing.
	 */
	public void auditMixinTargets(List<String> mixinConfigs, EnvType side) {
		if (mixinConfigs == null || mixinConfigs.isEmpty() || claimedPackages().isEmpty()) return;
		String sideKey = side == EnvType.CLIENT ? "client" : "server";
		for (String configName : mixinConfigs) {
			byte[] raw = readConfigBytes(configName);
			if (raw == null) continue;
			UnmodifiableConfig json;
			try {
				json = JsonFormat.minimalInstance().createParser().parse(new String(raw, StandardCharsets.UTF_8));
			} catch (RuntimeException unreadable) {
				Caught.expected(unreadable);
				continue;
			}
			String pkg = json.get("package") instanceof String s ? s : "";
			List<String> entries = new ArrayList<>();
			addStrings(json.get("mixins"), entries);
			addStrings(json.get(sideKey), entries);
			for (String entry : entries) {
				String mixinBinary = pkg.isEmpty() ? entry : pkg + "." + entry;
				byte[] classBytes = gameLoader.getPreMixinClassBytes(mixinBinary);
				if (classBytes == null) continue;
				ClassNode node = new ClassNode();
				try {
					new ClassReader(classBytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
				} catch (RuntimeException unreadable) {
					Caught.expected(unreadable);
					continue;
				}
				for (String internalTarget : MixinFit.mixinTargets(node)) {
					String targetBinary = internalTarget.replace('/', '.');
					String targetPkg = packageOf(targetBinary);
					if (!claimsPackage(targetPkg)) continue;
					String key = configName + '\0' + mixinBinary + '\0' + targetBinary;
					if (!reportedMixinConflicts.add(key)) continue;
					Caught.warn(new IllegalStateException("mixin " + mixinBinary + " targets " + targetBinary
							+ " in early-service-claimed package " + targetPkg),
							"[Forbric/EarlyWindow] mixin %s (from %s) targets %s, whose package %s was claimed by an "
									+ "early service in %s — Mixin does not weave classes defined in %s",
							mixinBinary, MixinConfigOwners.describe(configName), targetBinary, targetPkg,
							bootstrap.getName(), bootstrap.getName());
				}
			}
		}
	}

	private byte[] readConfigBytes(String configName) {
		if (KernelMixinBootstrap.isInitialized()) {
			byte[] served = ForbricMixinService.servedConfig(configName);
			if (served != null) return served;
		}
		try (InputStream in = gameLoader.getGameResourceAsStream(configName)) {
			return in == null ? null : in.readAllBytes();
		} catch (IOException unreadable) {
			Caught.expected(unreadable);
			return null;
		}
	}

	private static void addStrings(Object raw, List<String> out) {
		if (!(raw instanceof List<?> list)) return;
		for (Object item : list) if (item instanceof String s && !s.isBlank()) out.add(s);
	}

	@Override
	public void close() throws IOException {
		services.close();
	}

	static String packageOf(String binaryName) {
		int dot = binaryName.lastIndexOf('.');
		return dot < 0 ? "" : binaryName.substring(0, dot);
	}

	/**
	 * The parent of {@link EarlyServicesLoader}: stands in for genuine FML's bootstrap ({@code app}) class loader so a
	 * provider sees the expected parent name, reads game-owned library bytes from it, and defines rewritten classes into
	 * it while sharing every other library with {@link ForbricClassLoader}.
	 */
	private static final class BootstrapStandIn extends ClassLoader {
		static {
			ClassLoader.registerAsParallelCapable();
		}

		private final ForbricClassLoader gameLoader;
		private final ClassLoader bootParent;
		private final Map<String, ProtectionDomain> domains = new ConcurrentHashMap<>();

		BootstrapStandIn(ForbricClassLoader gameLoader, ClassLoader bootParent) {
			super(bootstrapLoaderName(), bootParent);
			this.gameLoader = gameLoader;
			this.bootParent = bootParent;
		}

		boolean hasDefinedClass(String name) {
			Class<?> fast = findLoadedClass(name);
			if (fast != null) return fast.getClassLoader() == this;
			if (!claimsPackage(packageOf(name))) return false;
			synchronized (getClassLoadingLock(name)) {
				Class<?> c = findLoadedClass(name);
				return c != null && c.getClassLoader() == this;
			}
		}

		boolean claimsPackage(String pkg) {
			return pkg != null && !pkg.isEmpty() && getDefinedPackage(pkg) != null;
		}

		Set<String> claimedPackages() {
			Set<String> out = new LinkedHashSet<>();
			for (Package pkg : getDefinedPackages()) {
				String name = pkg.getName();
				if (!name.isEmpty()) out.add(name);
			}
			return Set.copyOf(out);
		}

		/**
		 * Returns {@code name} if already defined in this loader, or — when this loader has claimed {@code name}'s
		 * package — defines it from {@code gameLoader}'s owned bytes (unless {@code gameLoader} already defined it).
		 * Never looks in {@link EarlyServicesLoader} and never calls {@code gameLoader.loadClass}.
		 */
		Class<?> loadOwnOrClaimed(String name) {
			if (DelegationPolicy.alwaysParent(name)) return null;
			Class<?> fastLoaded = findLoadedClass(name);
			if (fastLoaded != null) return fastLoaded;
			String pkg = packageOf(name);
			if (!claimsPackage(pkg)) return null;
			synchronized (getClassLoadingLock(name)) {
				Class<?> loaded = findLoadedClass(name);
				if (loaded != null) return loaded;
				// Never split one class name across two loaders if forbric already defined it before pkg was claimed
				// (e.g. a provider probing an interface like GLFWErrorCallbackI before transforming GLFW).
				Class<?> alreadyInGame = gameLoader.findAlreadyLoadedClass(name);
				if (alreadyInGame != null && alreadyInGame.getClassLoader() == gameLoader) return alreadyInGame;
				String path = name.replace('.', '/') + ".class";
				URL resource = gameLoader.findOwnedResource(path);
				if (resource == null) return null;
				byte[] bytes = read(resource);
				if (bytes == null) return null;
				try {
					return defineClass(name, bytes, 0, bytes.length, domainFor(resource));
				} catch (LinkageError duplicate) {
					Class<?> raced = findLoadedClass(name);
					if (raced == null) throw duplicate;
					Caught.expected(duplicate);
					return raced;
				}
			}
		}

		@Override
		protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
			Class<?> c;
			if (DelegationPolicy.alwaysParent(name)) {
				c = bootParent.loadClass(name);
			} else {
				c = loadOwnOrClaimed(name);
				if (c == null) {
					// Outside lock_B(name): delegate to gameLoader's owned jars + bootParent only (never E).
					c = gameLoader.loadGameOwnedOrParent(name);
				}
			}
			if (resolve) resolveClass(c);
			return c;
		}

		@Override
		public URL getResource(String name) {
			return gameLoader.getGameResource(name);
		}

		@Override
		public InputStream getResourceAsStream(String name) {
			return gameLoader.getGameOwnedResourceAsStream(name);
		}

		@Override
		public Enumeration<URL> getResources(String name) throws IOException {
			List<URL> all = new ArrayList<>();
			Set<String> seen = new LinkedHashSet<>();
			appendUnique(all, seen, gameLoader.findOwnedResources(name));
			appendUnique(all, seen, bootParent.getResources(name));
			return Collections.enumeration(all);
		}

		private byte[] read(URL resource) {
			try (InputStream in = resource.openStream()) {
				return in.readAllBytes();
			} catch (IOException unreadable) {
				Caught.warn(unreadable, "[Forbric/EarlyServices] could not read %s for %s; treating it as absent",
						resource, getName());
				return null;
			}
		}

		private ProtectionDomain domainFor(URL resource) {
			String spelling = jarUrlOf(resource);
			if (spelling == null) return null;
			ProtectionDomain cached = domains.get(spelling);
			if (cached != null) return cached;
			try {
				ProtectionDomain built = new ProtectionDomain(
						new CodeSource(new URL(spelling), (CodeSigner[]) null), null, this, null);
				ProtectionDomain raced = domains.putIfAbsent(spelling, built);
				return raced != null ? raced : built;
			} catch (Throwable failed) {
				Caught.warn(failed, "[Forbric/EarlyServices] no code source for %s in %s; classes get no protection domain",
						spelling, getName());
				return null;
			}
		}

		private static String jarUrlOf(URL resource) {
			if (resource == null) return null;
			if (!"jar".equals(resource.getProtocol())) return resource.toString();
			String file = resource.getFile();
			int bang = file.indexOf("!/");
			return bang < 0 ? null : file.substring(0, bang);
		}
	}

	/**
	 * Genuine FML's {@value #LOADER_NAME} {@link URLClassLoader}: holds only the NeoForge early-service jars, with
	 * {@link BootstrapStandIn} as its parent.
	 */
	private static final class EarlyServicesLoader extends URLClassLoader {
		static {
			ClassLoader.registerAsParallelCapable();
		}

		private final BootstrapStandIn bootstrap;
		private final ForbricClassLoader gameLoader;
		private final ClassLoader bootParent;

		EarlyServicesLoader(URL[] urls, BootstrapStandIn bootstrap, ForbricClassLoader gameLoader, ClassLoader bootParent) {
			super(LOADER_NAME, urls, bootstrap);
			this.bootstrap = bootstrap;
			this.gameLoader = gameLoader;
			this.bootParent = bootParent;
		}

		boolean hasOwnClass(String binaryName) {
			return findResource(binaryName.replace('.', '/') + ".class") != null;
		}

		boolean hasDefinedClass(String binaryName) {
			Class<?> fast = findLoadedClass(binaryName);
			if (fast != null) return fast.getClassLoader() == this;
			if (!hasOwnClass(binaryName)) return false;
			synchronized (getClassLoadingLock(binaryName)) {
				Class<?> c = findLoadedClass(binaryName);
				return c != null && c.getClassLoader() == this;
			}
		}

		/**
		 * Returns {@code name} from this loader's own jars when {@code gameLoader} has no owned copy, short-circuiting
		 * without acquiring {@code lock_E(name)} for the common case where {@code name} does not live in an early-service jar.
		 */
		Class<?> loadOwnIfPresent(String name) throws ClassNotFoundException {
			Class<?> fast = findLoadedClass(name);
			if (fast != null && fast.getClassLoader() == this) return fast;
			if (!hasOwnClass(name) || gameLoader.hasOwnedClass(name)) return null;
			return loadOwn(name);
		}

		/** Defines or returns a class directly from this loader's own jars without delegating back to {@code gameLoader}. */
		Class<?> loadOwn(String name) throws ClassNotFoundException {
			synchronized (getClassLoadingLock(name)) {
				Class<?> loaded = findLoadedClass(name);
				if (loaded != null) return loaded;
				return super.findClass(name);
			}
		}

		@Override
		protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
			Class<?> c;
			if (DelegationPolicy.alwaysParent(name)) {
				c = bootParent.loadClass(name);
			} else if (DelegationPolicy.alwaysGame(name)) {
				// FML SPI, FMLEnvironment, FMLConfig, Dist, Minecraft classes: one copy on forbric.
				c = gameLoader.loadGameOwnedOrParent(name);
			} else {
				c = bootstrap.loadOwnOrClaimed(name);
				if (c == null) {
					if (gameLoader.hasOwnedClass(name)) {
						// Parent-first relative to game-owned MC libraries (matching app > FML Early Services).
						c = gameLoader.loadGameOwnedOrParent(name);
					} else if (hasOwnClass(name)) {
						c = loadOwn(name);
					} else {
						c = bootParent.loadClass(name);
					}
				}
			}
			if (resolve) resolveClass(c);
			return c;
		}
	}

	private static void appendUnique(List<URL> out, Set<String> seen, Enumeration<URL> urls) {
		if (urls == null) return;
		while (urls.hasMoreElements()) {
			URL url = urls.nextElement();
			if (seen.add(url.toString())) out.add(url);
		}
	}
}
