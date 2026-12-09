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
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import net.forbric.api.Ecosystem;
import net.forbric.kernel.discovery.ForbricModDiscoverer;
import net.forbric.kernel.metadata.forge.LanguageProviders;
import net.forbric.kernel.metadata.forge.ModsTomlParser;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Discovers NeoForge {@code IModLanguageLoader} services declared by loaded NeoForge jars (including nested
 * {@code LIBRARY} jars such as a Kotlin runtime bundle's language module) and exposes the language contract
 * metadata the kernel needs without invoking external {@code IModLanguageLoader.loadMod} (which requires FML's
 * JPMS {@code ModuleLayer}).
 *
 * <p>Everything here is structural: it reads {@code META-INF/services/net.neoforged.neoforgespi.language.IModLanguageLoader}
 * and {@code META-INF/neoforge.mods.toml}, never matching mod, jar, or package names.
 */
public final class ModLanguageServices {
	public static final String SPI = "net.neoforged.neoforgespi.language.IModLanguageLoader";
	static final String SERVICES = "META-INF/services/" + SPI;

	/** One discovered NeoForge language loader service. */
	public record Provider(String name, String version, String className, Path jar) {
	}

	private static final Map<String, Provider> PROVIDERS = new ConcurrentHashMap<>();

	private ModLanguageServices() {
	}

	/**
	 * Scans {@code jars} for NeoForge {@code IModLanguageLoader} services, resolving each provider's {@code name()} and
	 * {@code version()} (via {@code loader} when available, with a bytecode + jar-manifest fallback when the SPI or its
	 * runtime classes are absent).
	 *
	 * <p>Jars arbitrated away from NeoForge are skipped; unowned library jars (such as {@code FMLModType=LIBRARY}
	 * nested modules) are included.
	 */
	public static List<Provider> discover(ClassLoader loader, List<Path> jars) {
		if (jars == null || jars.isEmpty()) return List.of();
		List<Provider> found = new ArrayList<>();
		Set<String> seenClasses = new LinkedHashSet<>();

		Class<?> spi = null;
		Method nameMethod = null;
		Method versionMethod = null;
		if (loader != null) {
			try {
				spi = Class.forName(SPI, false, loader);
				nameMethod = spi.getMethod("name");
				versionMethod = spi.getMethod("version");
			} catch (ClassNotFoundException | NoSuchMethodException | LinkageError absent) {
				Caught.expected(absent);
				spi = null;
			}
		}

		for (Path jar : jars) {
			if (jar == null || !Files.isRegularFile(jar)) continue;
			if (MultiLoaderArbiter.suppressedFor(jar, Ecosystem.NEOFORGE)) continue;
			List<String> declared = serviceClasses(jar);
			if (declared.isEmpty()) continue;

			String manifestVersion = manifestImplementationVersion(jar);
			for (String className : declared) {
				if (!seenClasses.add(className)) continue;
				Provider provider = resolveProvider(loader, spi, nameMethod, versionMethod, jar, className, manifestVersion);
				if (provider == null || provider.name().isBlank()) continue;
				String key = normalize(provider.name());
				PROVIDERS.putIfAbsent(key, provider);
				found.add(provider);
			}
		}

		if (!found.isEmpty()) {
			List<String> summary = found.stream()
					.map(p -> p.name() + "@" + p.version() + " (" + p.jar().getFileName() + ")")
					.toList();
			ForbricLog.info("[Forbric/Language] discovered %d NeoForge IModLanguageLoader service(s): %s",
					found.size(), summary);
		}
		return List.copyOf(found);
	}

	/** Whether a NeoForge {@code IModLanguageLoader} service is present for {@code language}. */
	public static boolean hasProvider(String language) {
		String key = normalize(language);
		return key != null && PROVIDERS.containsKey(key);
	}

	/** The discovered provider for {@code language}, or {@code null} when absent. */
	public static Provider provider(String language) {
		String key = normalize(language);
		return key == null ? null : PROVIDERS.get(key);
	}

	/** Snapshot of all discovered providers keyed by normalized language name. */
	public static Map<String, Provider> providers() {
		return Collections.unmodifiableMap(new LinkedHashMap<>(PROVIDERS));
	}

	/** Registers a provider directly (for tests). */
	static void register(Provider provider) {
		if (provider == null) return;
		String key = normalize(provider.name());
		if (key != null) PROVIDERS.put(key, provider);
	}

	/** Forgets all discovered providers: at boot start and for tests. */
	public static void reset() {
		PROVIDERS.clear();
	}

	/**
	 * The {@code modLoader} {@code jar}'s NeoForge manifest declares, normalised; null when there is no such manifest
	 * or it cannot be read. A manifest that names none is {@link LanguageProviders#JAVA}.
	 */
	public static String languageOf(Path jar) {
		if (jar == null || !Files.isRegularFile(jar)) return null;
		String manifest = ForbricModDiscoverer.NEOFORGE_MANIFEST;
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			ZipEntry entry = zip.getEntry(manifest);
			if (entry == null) return null;
			try (InputStream in = zip.getInputStream(entry)) {
				return LanguageProviders.of(ModsTomlParser.parse(in));
			}
		} catch (Exception unreadable) {
			Caught.warn(unreadable, "[Forbric/ModLoader] could not read the %s of %s; its language is unknown",
					manifest, jar.getFileName());
			return null;
		}
	}

	private static Provider resolveProvider(ClassLoader loader, Class<?> spi, Method nameMethod, Method versionMethod,
			Path jar, String className, String manifestVersion) {
		if (loader != null && spi != null) {
			try {
				Class<?> cls = Class.forName(className, false, loader);
				if (spi.isAssignableFrom(cls)) {
					Object instance = cls.getDeclaredConstructor().newInstance();
					Object rawName = nameMethod.invoke(instance);
					String name = rawName instanceof String s ? s.strip() : null;
					String version = null;
					try {
						Object rawVersion = versionMethod.invoke(instance);
						if (rawVersion instanceof String s && !s.isBlank()) version = s.strip();
					} catch (Throwable versionFailed) {
						// Some language loaders read Package.getImplementationVersion() which may be null if not set.
						Caught.expected(versionFailed);
					}
					if (version == null || version.isBlank()) {
						version = manifestVersion != null ? manifestVersion : "1";
					}
					if (name != null && !name.isBlank()) {
						return new Provider(name, version, className, jar);
					}
				}
			} catch (Throwable failed) {
				Caught.warn(failed, "[Forbric/Language] could not instantiate IModLanguageLoader %s from %s; "
						+ "falling back to bytecode inspection", className, jar.getFileName());
			}
		}

		// Bytecode fallback: inspect the provider class directly from its jar for a constant-returning name().
		String bytecodeName = constantReturnOf(jar, className, "name");
		if (bytecodeName == null || bytecodeName.isBlank()) return null;
		String bytecodeVersion = constantReturnOf(jar, className, "version");
		String version = bytecodeVersion != null && !bytecodeVersion.isBlank()
				? bytecodeVersion
				: (manifestVersion != null ? manifestVersion : "1");
		return new Provider(bytecodeName.strip(), version, className, jar);
	}

	/** Reads the provider binary names listed in {@value #SERVICES} of {@code jar}. */
	static List<String> serviceClasses(Path jar) {
		List<String> out = new ArrayList<>();
		try (JarFile zip = new JarFile(jar.toFile(), false)) {
			ZipEntry entry = zip.getEntry(SERVICES);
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
			Caught.warn(unreadable, "[Forbric/Language] could not read %s from %s", SERVICES, jar.getFileName());
		}
		return out;
	}

	private static String manifestImplementationVersion(Path jar) {
		try (JarFile zip = new JarFile(jar.toFile(), false)) {
			Manifest manifest = zip.getManifest();
			if (manifest == null) return null;
			String v = manifest.getMainAttributes().getValue(Attributes.Name.IMPLEMENTATION_VERSION);
			return v == null || v.isBlank() ? null : v.strip();
		} catch (IOException | RuntimeException unreadable) {
			Caught.expected(unreadable);
			return null;
		}
	}

	/** If {@code className}.{@code methodName}() returns a single constant String via LDC + ARETURN, returns it. */
	private static String constantReturnOf(Path jar, String className, String methodName) {
		String entryName = className.replace('.', '/') + ".class";
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			ZipEntry entry = zip.getEntry(entryName);
			if (entry == null) return null;
			byte[] bytes;
			try (InputStream in = zip.getInputStream(entry)) {
				bytes = in.readAllBytes();
			}
			String[] result = new String[1];
			new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
				@Override
				public MethodVisitor visitMethod(int access, String name, String descriptor, String sig, String[] ex) {
					if (!methodName.equals(name) || !"()Ljava/lang/String;".equals(descriptor)) return null;
					return new MethodVisitor(Opcodes.ASM9) {
						String lastString;
						boolean simple = true;

						@Override
						public void visitLdcInsn(Object value) {
							if (value instanceof String s && lastString == null) lastString = s;
							else simple = false;
						}

						@Override
						public void visitInsn(int opcode) {
							if (opcode == Opcodes.ARETURN && simple && lastString != null) {
								result[0] = lastString;
							} else if (opcode != Opcodes.NOP) {
								simple = false;
							}
						}

						@Override
						public void visitMethodInsn(int op, String o, String n, String d, boolean itf) {
							simple = false;
						}

						@Override
						public void visitFieldInsn(int op, String o, String n, String d) {
							simple = false;
						}
					};
				}
			}, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
			return result[0];
		} catch (IOException | RuntimeException unreadable) {
			Caught.expected(unreadable);
			return null;
		}
	}

	private static String normalize(String language) {
		if (language == null || language.isBlank()) return null;
		return language.strip().toLowerCase(Locale.ROOT);
	}
}
