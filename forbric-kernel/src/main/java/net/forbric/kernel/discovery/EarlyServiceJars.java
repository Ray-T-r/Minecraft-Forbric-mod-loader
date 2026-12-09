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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * The jars of {@code mods/} that NeoForge's FML loads as early-service jars rather than as mods.
 *
 * <p>Before it looks for a single mod, genuine FML 11 walks {@code mods/} to depth one ({@code EarlyServiceDiscovery}:
 * every regular, non-empty {@code *.jar}) and takes every jar whose {@code META-INF/services/} lists one of
 * {@link #SERVICES}. It builds that jar's {@code IModFile} with {@code JarModsDotTomlModFileReader.manifestParser} — a
 * file info with no mod in it — and marks the path located, so the mods-folder locator skips it ("already located
 * earlier"). Whatever {@code neoforge.mods.toml} such a jar carries is never read: no mod, no {@code [[mixins]]}, no
 * dependency of it reaches the game. The jar's services run, its classes are there, and the jars it nests in
 * {@code META-INF/jarjar/} are handed to the dependency locators like any mod file's.
 *
 * <p>Real mods ship exactly that: a small wrapper whose services set up the window or the launch, holding the real mod in
 * its JarJar, with a toml outside "included only for launchers to display mod metadata" (Ixeris says so in a comment;
 * its outer toml declares {@code ixeris_dummy}). Reading that toml as a mod put a phantom mod in ModList — a classless
 * container the Mods screen then reported as not finished loading — and, where the outer toml repeats the inner mod's
 * id (Sodium's NeoForge build, Crash Assistant), made the wrapper win the id from the mod it carries.
 *
 * <p>So discovery asks here, and a located jar's NeoForge manifest yields no mod. The trigger is FML's own: the services
 * the jar lists, read from the jar, and its place directly in {@code mods/}. A jar nested in another is never located —
 * FML's walk does not open jars — and is read like any other. Nothing here knows a mod's name.
 */
public final class EarlyServiceJars {
	/**
	 * FML 11's {@code EarlyServiceDiscovery.SERVICES}, by binary name, in the order its static initializer lists them.
	 * Pinned against the NeoForge carrier's own bytecode by a test: the list is FML's, not a guess at it.
	 */
	public static final List<String> SERVICES = List.of(
			"net.neoforged.neoforgespi.locating.IModFileCandidateLocator",
			"net.neoforged.neoforgespi.locating.IModFileReader",
			"net.neoforged.neoforgespi.locating.IDependencyLocator",
			"net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper",
			"net.neoforged.neoforgespi.earlywindow.ImmediateWindowProvider");

	private static final String SERVICES_DIR = "META-INF/services/";

	/** Located jar (absolute, normalized) -> the early services it lists. */
	private static final Map<Path, List<String>> LOCATED = new ConcurrentHashMap<>();
	/** The {@code mods/} directories already walked, so a second ask costs nothing and logs nothing. */
	private static final Set<Path> WALKED = ConcurrentHashMap.newKeySet();

	private EarlyServiceJars() {
	}

	/**
	 * Locates the early-service jars directly in {@code modsDir}, as FML's {@code EarlyServiceDiscovery} finds them, and
	 * remembers them for {@link #located}. Idempotent per directory. A jar that cannot be opened is not located; reading
	 * it fails again, and is reported, wherever it is read as a mod.
	 *
	 * @return the located jars of this directory and the services each lists, in file-name order
	 */
	public static Map<Path, List<String>> locate(Path modsDir) {
		Map<Path, List<String>> found = new LinkedHashMap<>();
		if (modsDir == null || !Files.isDirectory(modsDir)) return found;
		Path dir = key(modsDir);
		boolean first = WALKED.add(dir);
		List<Path> jars;
		try (Stream<Path> entries = Files.list(dir)) {
			jars = entries.filter(EarlyServiceJars::candidate).sorted().toList();
		} catch (IOException unreadable) {
			Caught.warn(unreadable, "[Forbric/EarlyServices] could not list %s; no jar of it is taken as an early-service jar",
					modsDir);
			return found;
		}
		for (Path jar : jars) {
			Path key = key(jar);
			List<String> services = first ? listed(jar, SERVICES) : LOCATED.getOrDefault(key, List.of());
			if (services.isEmpty()) continue;
			found.put(key, services);
			// Said only where it changes something: a jar with a NeoForge manifest that is not read as one. A Fabric mod
			// listing NeoForge services (jasione) is located just the same and loads as the Fabric mod it is.
			if (first && LOCATED.putIfAbsent(key, services) == null && hasNeoForgeManifest(jar)) {
				ForbricLog.info("[Forbric/EarlyServices] %s lists NeoForge early service(s) %s — FML loads it as a service "
						+ "jar, not as a mod: no mod of its neoforge.mods.toml is listed, as on NeoForge; its classes and "
						+ "services stay, and the mods in its META-INF/jarjar are discovered as usual", jar.getFileName(),
						simpleNames(services));
			}
		}
		return found;
	}

	/** Whether FML located {@code jar} as an early-service jar of a {@code mods/} directory {@link #locate} walked. */
	public static boolean located(Path jar) {
		return jar != null && LOCATED.containsKey(key(jar));
	}

	/** The early services a located jar lists; empty for any other jar. */
	public static List<String> services(Path jar) {
		return jar == null ? List.of() : LOCATED.getOrDefault(key(jar), List.of());
	}

	/**
	 * Which of {@code spis} {@code jar} lists in {@code META-INF/services/}, in {@code spis}' order. FML asks only whether
	 * the file is there ({@code JarFile.getEntry}), not what it names, and so does this. Empty when the jar lists none of
	 * them or cannot be opened.
	 */
	public static List<String> listed(Path jar, Collection<String> spis) {
		List<String> listed = new ArrayList<>();
		try (JarFile zip = new JarFile(jar.toFile(), false)) {
			for (String spi : spis) if (zip.getEntry(SERVICES_DIR + spi) != null) listed.add(spi);
		} catch (IOException | RuntimeException unreadable) {
			// Discovery opens every jar of mods/ itself and reports one that cannot be read; a jar this cannot open
			// lists nothing here.
			Caught.expected(unreadable);
			return List.of();
		}
		return List.copyOf(listed);
	}

	/** Each binary name's simple name, for a log line a player reads. */
	public static List<String> simpleNames(Collection<String> binaryNames) {
		return binaryNames.stream().map(name -> name.substring(name.lastIndexOf('.') + 1)).toList();
	}

	/** Forgets every located jar: at the start of a boot, and for tests. */
	public static void reset() {
		LOCATED.clear();
		WALKED.clear();
	}

	private static boolean hasNeoForgeManifest(Path jar) {
		try (JarFile zip = new JarFile(jar.toFile(), false)) {
			return zip.getEntry(ForbricModDiscoverer.NEOFORGE_MANIFEST) != null;
		} catch (IOException | RuntimeException unreadable) {
			// listed() just opened it; a jar that cannot be opened twice has nothing to say here.
			Caught.expected(unreadable);
			return false;
		}
	}

	/** FML's walk: a regular {@code *.jar} file with content. */
	private static boolean candidate(Path path) {
		try {
			return path.getFileName().toString().endsWith(".jar") && Files.isRegularFile(path) && Files.size(path) > 0;
		} catch (IOException unreadable) {
			Caught.expected(unreadable);
			return false;
		}
	}

	private static Path key(Path path) {
		return path.toAbsolutePath().normalize();
	}
}
