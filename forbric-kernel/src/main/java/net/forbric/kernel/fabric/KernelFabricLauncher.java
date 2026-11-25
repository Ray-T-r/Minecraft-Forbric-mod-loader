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

package net.forbric.kernel.fabric;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;

import net.forbric.kernel.classloading.ForbricClassLoader;
import net.forbric.kernel.classloading.LoaderProbePolicy;
import net.forbric.kernel.transform.LifecycleHookInjector;
import net.forbric.kernel.util.ForbricLog;
import net.forbric.kernel.util.Caught;

/**
 * The kernel's answer to {@code FabricLauncherBase.getLauncher()} — what a mod reaches for when it needs to put a
 * jar it just unpacked onto the running classpath.
 *
 * <p>Under Fabric that call lands on Knot. There is no Knot here, so it lands on the sovereign loader instead:
 * the jar becomes an owned URL and its classes go through the full pipeline (access tweakers, the compat chain,
 * then Mixin), which is what the mod expects and what Fabric's own {@code addToClassPath} provides.
 *
 * <p>{@code allowedPrefixes} is accepted and ignored: it exists so Knot can keep a jar's packages from shadowing
 * another's, and the kernel has one flat loader with no per-jar package filter to express that against.
 *
 * <p>The jar is recorded as Fabric's for environment stripping: Knot strips what it loads from it like any other
 * Fabric class, and a client-only member left in it on a server fails the class the way CreativeCore's did.
 * {@code -Dforbric.envStrip.runtimeJars=off} leaves such a jar unstripped, as before.
 *
 * <p>The rest of the launcher is answered from the same loader, as Knot answers it from its own:
 * {@link #loadIntoTarget} defines a class there (OneConfig loads the class that talks to the Mod Menu API stand-in it
 * just added this way), {@link #isClassLoaded} asks it, and {@link #getClassByteArray} hands out a class's bytes
 * as its jar holds them or, with transformers, as Mixin is given them.
 */
public final class KernelFabricLauncher extends FabricLauncherBase {
	/** {@code -Dforbric.envStrip.runtimeJars=off}: a jar added here is not recorded as Fabric's for the strip. */
	public static final String RUNTIME_JARS_SWITCH = "forbric.envStrip.runtimeJars";
	/** {@code -Dforbric.runtimeJarOwners=off}: the configs a jar added here declares are not claimed for its mod. */
	public static final String RUNTIME_OWNERS_SWITCH = "forbric.runtimeJarOwners";

	private final ForbricClassLoader loader;
	private final EnvType envType;

	private KernelFabricLauncher(ForbricClassLoader loader, EnvType envType) {
		this.loader = loader;
		this.envType = envType;
	}

	/** Builds the launcher view and publishes it. Call once, before any mod class loads. */
	public static void install(ForbricClassLoader loader, EnvType envType) {
		FabricLauncherBase.setLauncher(new KernelFabricLauncher(loader, envType));
	}

	@Override
	public void addToClassPath(Path path, String... allowedPrefixes) {
		try {
			loader.addURL(path.toUri().toURL());
			if (!"off".equalsIgnoreCase(System.getProperty(RUNTIME_JARS_SWITCH, "on").trim())) {
				loader.addRuntimeJarFamily(path, LoaderProbePolicy.Family.FABRIC);
			}
			ForbricLog.info("[Forbric/Fabric] a mod added %s to the classpath at runtime", path.getFileName());
		} catch (Throwable t) {
			throw new RuntimeException("could not add " + path + " to the classpath", t);
		}
		claimDeclaredConfigs(path, envType);
	}

	/**
	 * The mixin configs a jar added here declares in its {@code fabric.mod.json} belong to that mod, in the Fabric
	 * ecosystem, from the moment the jar is on the classpath. A mod that registers such a jar as a mod itself hands its
	 * configs to Mixin before it builds the mod's container (Essential's loader does, for the 21 jars it unpacks), and
	 * Mixin reads a config the moment it is added: judged then with no owner, a guest mixin had no ecosystem, so nothing
	 * that reads the native game of its own platform could answer for it — fabric-networking's two {@code @WrapOperation}s
	 * of {@code CustomPacketPayload.codec}, which the full fabric-api has moved onto NeoForge's widened call, stayed
	 * unattached. A jar without a {@code fabric.mod.json}, or a config already claimed, is left as it is.
	 * {@code -Dforbric.runtimeJarOwners=off} claims nothing here.
	 */
	static void claimDeclaredConfigs(Path path, EnvType envType) {
		if ("off".equalsIgnoreCase(System.getProperty(RUNTIME_OWNERS_SWITCH, "on").trim())) return;
		try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(path.toFile())) {
			java.util.zip.ZipEntry entry = zip.getEntry("fabric.mod.json");
			if (entry == null) return;
			KernelModMetadata metadata;
			try (java.io.InputStream in = zip.getInputStream(entry)) {
				metadata = FabricModMetadataParser.read(in);
			}
			if (metadata == null || metadata.getId() == null) return;
			for (String config : metadata.getMixinConfigs(envType)) {
				net.forbric.kernel.mixin.MixinConfigOwners.claimLate(config, metadata.getId(), net.forbric.api.Ecosystem.FABRIC);
			}
		} catch (java.util.zip.ZipException notAJar) {
			// Not a jar: it brings no configs to claim.
			Caught.expected(notAJar);
		} catch (Throwable unreadable) {
			Caught.warn(unreadable, "[Forbric/Fabric] could not read the fabric.mod.json of %s; it claims no mixin configs", path);
		}
	}

	/** The kernel's one loader has no per-jar package filter; see the class note. */
	@Override
	public void setAllowedPrefixes(Path path, String... prefixes) {
	}

	/** Which parent-classpath entries may serve classes is the kernel's delegation table's to say, not a mod's. */
	@Override
	public void setValidParentClassPath(Collection<Path> paths) {
	}

	@Override
	public ClassLoader getTargetClassLoader() {
		return loader;
	}

	@Override
	public EnvType getEnvironmentType() {
		return envType;
	}

	@Override
	public boolean isClassLoaded(String name) {
		return loader.isClassLoadedByName(name);
	}

	/**
	 * The class as the game's loader resolves it, by its own delegation rule: a mod class is defined there, through the
	 * whole class pipeline, and a library class comes from the parent, as anywhere else in the game. Not initialised.
	 */
	@Override
	public Class<?> loadIntoTarget(String name) throws ClassNotFoundException {
		return Class.forName(name, false, loader);
	}

	/** The game loader's own jars first, then its parent's classpath, as Knot looks a resource up. */
	@Override
	public InputStream getResourceAsStream(String name) {
		return loader.getGameResourceAsStream(name);
	}

	/**
	 * Without transformers, the bytes in the jar that serves {@code name} (a mod's jar first, then the parent's
	 * classpath, as Knot reads them). With them, the bytes Mixin's bytecode provider is handed: the kernel's class
	 * pipeline up to, not including, the weaving.
	 */
	@Override
	public byte[] getClassByteArray(String name, boolean runTransformers) throws IOException {
		String binary = name.replace('/', '.');
		if (runTransformers) return loader.getPreMixinClassBytes(binary);
		try (InputStream in = loader.getGameResourceAsStream(binary.replace('.', '/') + ".class")) {
			return in == null ? null : in.readAllBytes();
		}
	}

	@Override
	public Manifest getManifest(Path originPath) {
		try {
			if (Files.isDirectory(originPath)) {
				Path file = originPath.resolve(JarFile.MANIFEST_NAME);
				if (!Files.isRegularFile(file)) return null;
				try (InputStream in = Files.newInputStream(file)) {
					return new Manifest(in);
				}
			}
			try (JarFile jar = new JarFile(originPath.toFile(), false)) {
				return jar.getManifest();
			}
		} catch (IOException unreadable) {
			throw new UncheckedIOException("could not read the manifest of " + originPath, unreadable);
		}
	}

	/** The game's main class on this side, the class the kernel's boot hands the game to. */
	@Override
	public String getEntrypoint() {
		return envType == EnvType.CLIENT ? LifecycleHookInjector.CLIENT_MAIN : LifecycleHookInjector.SERVER_MAIN;
	}

	/**
	 * The JVM's classpath — the kernel and the game's libraries — then every jar the game's loader owns, mods and those
	 * added here at runtime included: everything a class can be loaded from, as Knot's list holds it.
	 */
	@Override
	public List<Path> getClassPath() {
		Set<Path> paths = new LinkedHashSet<>();
		for (String entry : System.getProperty("java.class.path", "").split(File.pathSeparator)) {
			if (entry.isBlank()) continue;
			try {
				paths.add(Path.of(entry).toAbsolutePath().normalize());
			} catch (InvalidPathException notAPath) {
				// The JVM was started with it, so it is not a path this list could have held either.
				Caught.expected(notAPath);
			}
		}
		for (URL url : loader.getURLs()) {
			if (!"file".equals(url.getProtocol())) continue;
			try {
				paths.add(Path.of(url.toURI()).toAbsolutePath().normalize());
			} catch (URISyntaxException | IllegalArgumentException notAFile) {
				// An owned URL that is no file on disk has no path to report.
				Caught.expected(notAFile);
			}
		}
		return new ArrayList<>(paths);
	}
}
