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

package net.forbric.kernel.discovery;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarFile;

import net.forbric.kernel.util.Caught;

/**
 * Whether a jar of {@code mods/} is a NeoForge loader plug-in carrying its mod: a "loader inside the loader".
 *
 * <p>The shape is a wrapper with no mod manifest of its own ({@code fabric.mod.json}, {@code neoforge.mods.toml},
 * {@code mods.toml}), whose {@code META-INF/services/} lists a service that extends FML's own discovery or rewrites
 * classes ({@link #PLUGIN_SERVICES}), holding the plug-in's mod in its JarJar ({@code META-INF/jarjar/metadata.json}).
 * Sinytra Connector's NeoForge build is that shape. On NeoForge the plug-in runs first — its locators add files, its
 * class processors rewrite classes — and the mod inside is built against it.
 *
 * <p>Forbric runs no loader plug-in. Taken as a plain library bundle (the way kotlinforforge's {@code -all} jar is), the
 * plug-in's mod was constructed without it: the wrapper is no mod, so its own classes never reached the class path, and
 * the mod died on a class of the wrapper the moment it was built, taking the boot down with a message that named only
 * the mod inside. Such a jar is refused instead, on the path a MinecraftForge build takes
 * ({@link MetadataFailures.Kind#LOADER_PLUGIN}): nothing of it loads, and the player is told which services it needed.
 *
 * <p>A language loader alone ({@code IModLanguageLoader}) is not a plug-in: it is how a runtime bundle offers a language,
 * and such a bundle keeps loading. A jar with a mod manifest of its own is a mod, whatever services it lists, and is not
 * judged here.
 */
public final class LoaderPluginJudge {
	/**
	 * The services that make a jar a loader plug-in: FML 11's file locators and readers and its class processors, the
	 * plug-in SPIs that exist on this carrier (pinned against its jar by a test). Binary names, as {@code META-INF/services}
	 * spells them. The ModLauncher services of older NeoForge builds ({@code ITransformationService},
	 * {@code ILaunchPluginService}) and the retired {@code IModLocator} are not here: genuine 26.2 does not have them and
	 * ignores a jar's listing of them, so a multi-version bundle that lists only those loads its JarJar mod as a bundle.
	 */
	public static final List<String> PLUGIN_SERVICES = List.of(
			"net.neoforged.neoforgespi.locating.IModFileCandidateLocator",
			"net.neoforged.neoforgespi.locating.IDependencyLocator",
			"net.neoforged.neoforgespi.locating.IModFileReader",
			"net.neoforged.neoforgespi.transformation.ClassProcessor",
			"net.neoforged.neoforgespi.transformation.ClassProcessorProvider");

	/** {@code off}: do not isolate NeoForge early-service jars that bundle or invoke {@code FabricLoaderImpl}. */
	public static final String ISOLATE_BRIDGE_PROPERTY = "forbric.isolateForeignBridgeServices";

	private static final List<String> LOCATOR_SERVICES = List.of(
			"net.neoforged.neoforgespi.locating.IModFileCandidateLocator",
			"net.neoforged.neoforgespi.locating.IDependencyLocator",
			"net.neoforged.neoforgespi.locating.IModFileReader");
	private static final String FABRIC_LOADER_IMPL_CLASS = "net/fabricmc/loader/impl/FabricLoaderImpl.class";
	private static final byte[] FABRIC_LOADER_IMPL_REF = "net/fabricmc/loader/impl/FabricLoaderImpl"
			.getBytes(java.nio.charset.StandardCharsets.UTF_8);

	private static final String JARJAR_METADATA = "META-INF/jarjar/metadata.json";

	private LoaderPluginJudge() {
	}

	/**
	 * The plug-in services {@code jar} lists when it is a loader plug-in bundle — no mod manifest, JarJar metadata, and at
	 * least one of {@link #PLUGIN_SERVICES} — in that list's order; empty for any other jar, and for one that cannot be read.
	 */
	public static List<String> pluginServices(Path jar) {
		boolean hasManifest;
		boolean hasJarJar;
		try (JarFile zip = new JarFile(jar.toFile(), false)) {
			hasManifest = zip.getEntry(ForbricModDiscoverer.FABRIC_MANIFEST) != null
					|| zip.getEntry(ForbricModDiscoverer.NEOFORGE_MANIFEST) != null
					|| zip.getEntry(ForbricModDiscoverer.FORGE_MANIFEST) != null;
			hasJarJar = zip.getEntry(JARJAR_METADATA) != null;
		} catch (IOException | RuntimeException unreadable) {
			// Not a judgement: a jar that cannot be opened is no bundle of any kind, and the pass that would have taken it
			// as one reports it.
			Caught.expected(unreadable);
			return List.of();
		}
		if (!hasManifest && hasJarJar) {
			return EarlyServiceJars.listed(jar, PLUGIN_SERVICES);
		}
		if (!"off".equalsIgnoreCase(net.forbric.kernel.util.ForbricSwitches.get(ISOLATE_BRIDGE_PROPERTY, "on"))) {
			List<String> locators = EarlyServiceJars.listed(jar, LOCATOR_SERVICES);
			if (!locators.isEmpty() && isForeignFabricBridge(jar, locators)) {
				return locators;
			}
		}
		return List.of();
	}

	/**
	 * Structurally detects a foreign Fabric-on-NeoForge bridge loader: an FML locator/reader service jar that bundles
	 * {@code FabricLoaderImpl} (directly or in a nested jar) or whose listed service implementation classes reference
	 * {@code net/fabricmc/loader/impl/FabricLoaderImpl}.
	 */
	private static boolean isForeignFabricBridge(Path jar, List<String> locators) {
		try (JarFile zip = new JarFile(jar.toFile(), false)) {
			if (zip.getEntry(FABRIC_LOADER_IMPL_CLASS) != null) return true;
			java.util.Set<String> providerClasses = new java.util.HashSet<>();
			for (String spi : locators) {
				var entry = zip.getEntry("META-INF/services/" + spi);
				if (entry == null) continue;
				try (var in = zip.getInputStream(entry)) {
					for (String raw : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
						int hash = raw.indexOf('#');
						String line = (hash >= 0 ? raw.substring(0, hash) : raw).strip();
						if (!line.isEmpty()) providerClasses.add(line.replace('.', '/') + ".class");
					}
				}
			}
			for (String cls : providerClasses) {
				var entry = zip.getEntry(cls);
				if (entry == null) continue;
				try (var in = zip.getInputStream(entry)) {
					if (containsBytes(in.readAllBytes(), FABRIC_LOADER_IMPL_REF)) return true;
				}
			}
			for (var entries = zip.entries(); entries.hasMoreElements(); ) {
				var entry = entries.nextElement();
				if (!entry.getName().endsWith(".jar")) continue;
				try (var zin = new java.util.zip.ZipInputStream(zip.getInputStream(entry))) {
					for (java.util.zip.ZipEntry inner; (inner = zin.getNextEntry()) != null; ) {
						if (FABRIC_LOADER_IMPL_CLASS.equals(inner.getName())) return true;
					}
				} catch (IOException | RuntimeException ignored) {
					Caught.expected(ignored);
				}
			}
		} catch (IOException | RuntimeException unreadable) {
			Caught.expected(unreadable);
		}
		return false;
	}

	private static boolean containsBytes(byte[] haystack, byte[] needle) {
		outer:
		for (int i = 0; i <= haystack.length - needle.length; i++) {
			for (int j = 0; j < needle.length; j++) {
				if (haystack[i + j] != needle[j]) continue outer;
			}
			return true;
		}
		return false;
	}

	/**
	 * Refuses {@code jar} if it is a loader plug-in bundle, recording why in {@link MetadataFailures}, which turns it into
	 * a Lost row and a required finding. Whether it was refused.
	 */
	public static boolean refuse(Path jar) {
		List<String> services = pluginServices(jar);
		if (services.isEmpty()) return false;
		MetadataFailures.record(MetadataFailures.Failure.loaderPlugin(jar, services));
		return true;
	}
}
