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

package net.forbric.installer.kernel;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Replicates NeoFormRuntime's {@code gameJarNoRecomp} pipeline ({@code preProcessJar → binaryPatch →
 * copyUnpatchedClasses → applyDevTransforms}) inside the installer's own JVM.
 *
 * <p>Only used when {@link ProcessBuilder#start()} throws {@link IOException} (hosts that forbid executing child
 * processes). Every tool coordinate and argument list is read from the pinned NeoForm zip, NeoForge userdev jar and
 * NFRT {@code tools.properties}, all paths passed to the tools are absolute, and the resulting jar's SHA-1 is verified
 * against {@link Pins#BASE_SHA1} before moving it into place.
 *
 * <p><strong>Safety against {@code System.exit}:</strong> only entry points in {@link #AUDITED_NO_EXIT_MAIN_CLASSES}
 * (verified to return normally from {@code main} on valid CLI arguments and leave no non-daemon threads) may run
 * in-process. Before each tool invocation, {@link #preflightTool} validates every classpath jar, every input file
 * (exists, regular, readable, non-empty), the output parent directory (writable), and the argument list (no
 * unresolved {@code {...}} placeholders) so that {@code ProcessMinecraftJar}'s argument-error {@code System.exit} path
 * cannot be triggered by missing paths or malformed templates. Any unaudited tool class is refused before loading.
 */
final class NeoFormInProcess {

	private static final String NEOFORGED_MVN = "https://maven.neoforged.net/releases";
	private static final String CENTRAL_MVN = "https://repo1.maven.org/maven2";

	/**
	 * External tool entry points audited for in-process execution under pre-validated arguments:
	 * <ul>
	 *   <li>{@code net.neoforged.installertools.ConsoleTool} ({@code installertools} 4.0.16 / 4.0.12) — returns
	 *       normally for valid {@code PROCESS_MINECRAFT_JAR} arguments; only exits on CLI parse errors, which
	 *       {@link #preflightTool} guards against.</li>
	 *   <li>{@code net.neoforged.binarypatcher.ConsoleTool} ({@code binarypatcher} 4.0.17) — returns normally on
	 *       valid arguments and throws exceptions on I/O failures.</li>
	 * </ul>
	 */
	static final Set<String> AUDITED_NO_EXIT_MAIN_CLASSES = Set.of(
			"net.neoforged.installertools.ConsoleTool",
			"net.neoforged.binarypatcher.ConsoleTool");

	private final Http http;
	private final Path artifactsDir;
	private final Path workDir;
	private final Path nfrtJar;
	private final Consumer<String> log;
	private final Set<String> auditedMainClasses;

	NeoFormInProcess(Http http, Path artifactsDir, Path workDir, Path nfrtJar, Consumer<String> log) {
		this(http, artifactsDir, workDir, nfrtJar, log, AUDITED_NO_EXIT_MAIN_CLASSES);
	}

	/** Package-private constructor allowing unit tests to supply a custom allowlist for synthetic tools. */
	NeoFormInProcess(Http http, Path artifactsDir, Path workDir, Path nfrtJar, Consumer<String> log,
			Set<String> auditedMainClasses) {
		this.http = http;
		this.artifactsDir = artifactsDir;
		this.workDir = workDir;
		this.nfrtJar = nfrtJar;
		this.log = log;
		this.auditedMainClasses = auditedMainClasses;
	}

	/**
	 * Runs the pinned {@code gameJarNoRecomp} pipeline in-process and writes the SHA-1 verified base to {@code outJar}.
	 *
	 * @param clientJar  vanilla Minecraft client jar
	 * @param serverJar  vanilla Minecraft server jar
	 * @param userdevJar NeoForge {@code -userdev} jar (if null, fetched via {@link Pins#neoforgeUserdevCoordinate()})
	 * @param outJar     final output path for the patched game jar
	 */
	void build(Path clientJar, Path serverJar, Path userdevJar, Path outJar) throws IOException {
		build(clientJar, serverJar, userdevJar, outJar, Pins.BASE_SHA1);
	}

	/** Package-private overload allowing tests to exercise SHA-1 mismatch rejection. */
	void build(Path clientJar, Path serverJar, Path userdevJar, Path outJar, String expectedSha1) throws IOException {
		requireReadableFile("preProcessJar", clientJar, "vanilla client jar");
		requireReadableFile("preProcessJar", serverJar, "vanilla server jar");
		Path effectiveUserdev = userdevJar != null && Files.isRegularFile(userdevJar)
				? userdevJar
				: ensureArtifact(Pins.neoforgeUserdevCoordinate());

		Map<String, Object> userdevConfig = readJsonEntry(effectiveUserdev, "config.json");
		String mcpCoord = requireString(userdevConfig, "mcp", effectiveUserdev);
		String binpatchesEntry = requireString(userdevConfig, "binpatches", effectiveUserdev);
		String atsPrefix = requireString(userdevConfig, "ats", effectiveUserdev);
		Map<String, Object> binpatcherSpec = requireMap(userdevConfig, "binpatcher", effectiveUserdev);
		String binpatcherCoord = requireString(binpatcherSpec, "version", effectiveUserdev);
		List<String> binpatcherArgsTemplate = requireStringList(binpatcherSpec, "args", effectiveUserdev);

		Path neoformZip = ensureArtifact(mcpCoord);
		Map<String, Object> neoformConfig = readJsonEntry(neoformZip, "config.json");
		Map<String, Object> functions = requireMap(neoformConfig, "functions", neoformZip);
		Map<String, Object> preProcessSpec = requireMap(functions, "preProcessJar", neoformZip);
		List<String> preProcessClasspathCoords = requireStringList(preProcessSpec, "classpath", neoformZip);
		List<String> preProcessArgsTemplate = requireStringList(preProcessSpec, "args", neoformZip);
		String preProcessMainClass = preProcessSpec.get("main_class") instanceof String s ? s : null;

		String devTransformsCoord = readNfrtToolCoordinate("INSTALLER_TOOLS");

		List<Path> preProcessClasspath = new ArrayList<>();
		for (String coord : preProcessClasspathCoords) {
			preProcessClasspath.add(ensureArtifact(coord));
		}
		Path binaryPatcherJar = ensureArtifact(binpatcherCoord);
		Path devTransformsJar = ensureArtifact(devTransformsCoord);

		Files.createDirectories(workDir);
		Path stepDir = Files.createTempDirectory(workDir, "inproc-");
		try {
			Path patchesLzma = stepDir.resolve("patches.lzma");
			extractSingleEntry(effectiveUserdev, binpatchesEntry, patchesLzma);
			List<Path> atFiles = extractDirectoryEntries(effectiveUserdev, atsPrefix, stepDir.resolve("ats"));

			Path preJar = stepDir.resolve("pre.jar").toAbsolutePath();
			Path patchedJar = stepDir.resolve("patched.jar").toAbsolutePath();
			Path mergedJar = stepDir.resolve("copy-unpatched.jar").toAbsolutePath();
			Path devJar = stepDir.resolve("dev.jar").toAbsolutePath();

			// Step 1: preProcessJar (merge client + server into clean joined jar)
			log.accept(InstallerText.neoformInProcessStep(1, 4, "preProcessJar"));
			List<String> preArgs = substitute(preProcessArgsTemplate, Map.of(
					"{inputClientJar}", clientJar.toAbsolutePath().toString(),
					"{inputServerJar}", serverJar.toAbsolutePath().toString(),
					"{output}", preJar.toString()));
			runAuditedTool("preProcessJar", preProcessClasspath, preProcessMainClass, preArgs,
					List.of(clientJar, serverJar), preJar);
			requireOutput(preJar, "preProcessJar");

			// Step 2: binaryPatch (apply patches.lzma to joined jar)
			log.accept(InstallerText.neoformInProcessStep(2, 4, "binaryPatch"));
			List<String> binArgs = substitute(binpatcherArgsTemplate, Map.of(
					"{clean}", preJar.toString(),
					"{output}", patchedJar.toString(),
					"{patch}", patchesLzma.toAbsolutePath().toString()));
			runAuditedTool("binaryPatch", List.of(binaryPatcherJar), null, binArgs,
					List.of(preJar, patchesLzma), patchedJar);
			requireOutput(patchedJar, "binaryPatch");

			// Step 3: copyUnpatchedClasses (all entries from patched + missing .class entries from unpatched)
			log.accept(InstallerText.neoformInProcessStep(3, 4, "copyUnpatchedClasses"));
			copyUnpatchedClasses(patchedJar, preJar, mergedJar);
			requireOutput(mergedJar, "copyUnpatchedClasses");

			// Step 4: applyDevTransforms (apply userdev access transformers)
			log.accept(InstallerText.neoformInProcessStep(4, 4, "applyDevTransforms"));
			List<String> devArgs = new ArrayList<>(List.of(
					"--task", "PROCESS_MINECRAFT_JAR",
					"--input", mergedJar.toString(),
					"--output", devJar.toString(),
					"--no-mod-manifest"));
			List<Path> devInputs = new ArrayList<>();
			devInputs.add(mergedJar);
			for (Path at : atFiles) {
				devArgs.add("--access-transformer");
				devArgs.add(at.toAbsolutePath().toString());
				devInputs.add(at);
			}
			runAuditedTool("applyDevTransforms", List.of(devTransformsJar), null, devArgs, devInputs, devJar);
			requireOutput(devJar, "applyDevTransforms");

			// Verify SHA-1 before publishing outJar
			String actualSha1 = Util.sha1(devJar);
			if (expectedSha1 != null && !expectedSha1.equalsIgnoreCase(actualSha1)) {
				throw new IOException(InstallerText.neoformInProcessSha1Mismatch(
						outJar.getFileName().toString(), expectedSha1, actualSha1));
			}

			Files.createDirectories(outJar.getParent());
			move(devJar, outJar);
		} finally {
			deleteTreeQuietly(stepDir);
		}
	}

	/**
	 * Pre-validates classpath jars, inputs, writable output parent, argument integrity, and the tool allowlist before
	 * invoking {@link InProcessJavaTool#runMain}.
	 */
	private void runAuditedTool(String step, List<Path> classpath, String explicitMain, List<String> args,
			List<Path> inputs, Path output) throws IOException {
		preflightTool(step, classpath, args, inputs, output);
		String effectiveMain = explicitMain != null && !explicitMain.isBlank()
				? explicitMain
				: InProcessJavaTool.readMainClass(classpath.get(0));
		boolean knownNoExit = auditedMainClasses.contains(effectiveMain);
		InProcessJavaTool.runMain(classpath, effectiveMain, args, knownNoExit, artifactsDir, this::logToolLine);
	}

	/**
	 * Pre-flight checks run before every external tool invocation so missing files, non-writable output directories, or
	 * unresolved placeholders fail cleanly with {@link IOException} instead of tripping a tool's {@code System.exit}.
	 */
	static void preflightTool(String step, List<Path> classpath, List<String> args, List<Path> inputs, Path output)
			throws IOException {
		if (classpath == null || classpath.isEmpty()) {
			throw new IOException(InstallerText.inProcessPreflightFailed(step, "empty classpath"));
		}
		for (Path jar : classpath) {
			requireReadableFile(step, jar, "tool jar");
		}
		for (Path input : inputs) {
			requireReadableFile(step, input, "input file");
		}
		if (output == null) {
			throw new IOException(InstallerText.inProcessPreflightFailed(step, "null output path"));
		}
		Path outParent = output.toAbsolutePath().getParent();
		if (outParent == null) {
			throw new IOException(InstallerText.inProcessPreflightFailed(step, "output has no parent directory: " + output));
		}
		Files.createDirectories(outParent);
		if (!Files.isDirectory(outParent) || !Files.isWritable(outParent)) {
			throw new IOException(InstallerText.inProcessPreflightFailed(
					step, "output directory is not writable: " + outParent));
		}
		if (args == null || args.isEmpty()) {
			throw new IOException(InstallerText.inProcessPreflightFailed(step, "empty argument list"));
		}
		for (String arg : args) {
			if (arg == null || arg.isBlank()) {
				throw new IOException(InstallerText.inProcessPreflightFailed(step, "blank argument"));
			}
			if (arg.contains("{") && arg.contains("}")) {
				throw new IOException(InstallerText.inProcessPreflightFailed(
						step, "unresolved placeholder in argument: " + arg));
			}
		}
	}

	private static void requireReadableFile(String step, Path file, String role) throws IOException {
		if (file == null || !Files.isRegularFile(file) || !Files.isReadable(file) || Files.size(file) == 0) {
			throw new IOException(InstallerText.inProcessPreflightFailed(
					step, role + " missing, unreadable, or empty: " + file));
		}
	}

	/**
	 * Ports NFRT's {@code CopyUnpatchedClassesAction}: writes every entry from {@code patchedJar}, followed by every
	 * {@code .class} entry from {@code unpatchedJar} that was not already written from {@code patchedJar}.
	 */
	static void copyUnpatchedClasses(Path patchedJar, Path unpatchedJar, Path outputJar) throws IOException {
		Files.createDirectories(outputJar.getParent());
		Set<String> seen = new HashSet<>();
		try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(outputJar)))) {
			try (ZipInputStream patched = new ZipInputStream(new BufferedInputStream(Files.newInputStream(patchedJar)))) {
				ZipEntry entry;
				while ((entry = patched.getNextEntry()) != null) {
					seen.add(entry.getName());
					copyEntry(entry, patched, zos);
				}
			}
			try (ZipInputStream unpatched = new ZipInputStream(new BufferedInputStream(Files.newInputStream(unpatchedJar)))) {
				ZipEntry entry;
				while ((entry = unpatched.getNextEntry()) != null) {
					String name = entry.getName();
					if (!name.endsWith(".class") || seen.contains(name)) continue;
					seen.add(name);
					copyEntry(entry, unpatched, zos);
				}
			}
		}
	}

	private static void copyEntry(ZipEntry source, ZipInputStream in, ZipOutputStream out) throws IOException {
		ZipEntry copy = new ZipEntry(source.getName());
		if (source.getLastModifiedTime() != null) {
			copy.setLastModifiedTime(source.getLastModifiedTime());
		} else if (source.getTime() != -1L) {
			copy.setTime(source.getTime());
		}
		out.putNextEntry(copy);
		if (!source.isDirectory()) {
			in.transferTo(out);
		}
		out.closeEntry();
	}

	/**
	 * Resolves a Maven coordinate (including optional {@code :classifier} and {@code @ext}, e.g.
	 * {@code net.neoforged:neoform:26.2-2@zip}) to its relative Maven repository path.
	 */
	static String coordinateToMavenPath(String coordinate) {
		String ext = "jar";
		String base = coordinate;
		int at = base.indexOf('@');
		if (at >= 0) {
			ext = base.substring(at + 1);
			base = base.substring(0, at);
		}
		String[] p = base.split(":");
		if (p.length < 3) throw new IllegalArgumentException("bad coordinate: " + coordinate);
		String group = p[0].replace('.', '/');
		String artifact = p[1];
		String version = p[2];
		String classifier = p.length > 3 && !p[3].isEmpty() ? "-" + p[3] : "";
		return group + "/" + artifact + "/" + version + "/" + artifact + "-" + version + classifier + "." + ext;
	}

	private Path ensureArtifact(String coordinate) throws IOException {
		String rel = coordinateToMavenPath(coordinate);
		Path dest = artifactsDir.resolve(rel);
		if (Files.isRegularFile(dest) && Files.size(dest) > 0) return dest;
		if (http == null) {
			throw new IOException("missing artifact " + coordinate + " at " + dest);
		}
		// Http.ensureWithFallback downloads to a sibling .part file and atomically renames into dest.
		http.ensureWithFallback(NEOFORGED_MVN + "/" + rel, CENTRAL_MVN + "/" + rel, dest);
		return dest;
	}

	private String readNfrtToolCoordinate(String key) throws IOException {
		if (nfrtJar == null || !Files.isRegularFile(nfrtJar)) {
			throw new IOException("missing NFRT jar to read tools.properties: " + nfrtJar);
		}
		byte[] bytes = Zips.readEntry(nfrtJar, "tools.properties");
		if (bytes == null) {
			throw new IOException("tools.properties not found in " + nfrtJar.getFileName());
		}
		Properties props = new Properties();
		props.load(new ByteArrayInputStream(bytes));
		String value = props.getProperty(key);
		if (value == null || value.isBlank()) {
			throw new IOException(key + " missing from tools.properties in " + nfrtJar.getFileName());
		}
		return value.trim();
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> readJsonEntry(Path archive, String entryName) throws IOException {
		byte[] bytes = Zips.readEntry(archive, entryName);
		if (bytes == null) {
			throw new IOException("missing " + entryName + " in " + archive.getFileName());
		}
		try {
			Object parsed = Json.parse(new String(bytes, StandardCharsets.UTF_8));
			if (!(parsed instanceof Map<?, ?> map)) {
				throw new IOException(entryName + " in " + archive.getFileName() + " is not a JSON object");
			}
			return (Map<String, Object>) map;
		} catch (RuntimeException e) {
			throw new IOException("malformed " + entryName + " in " + archive.getFileName() + ": " + e.getMessage(), e);
		}
	}

	private static String requireString(Map<String, Object> map, String key, Path source) throws IOException {
		Object v = map.get(key);
		if (v instanceof String s && !s.isBlank()) return s;
		throw new IOException("missing string '" + key + "' in " + source.getFileName());
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> requireMap(Map<String, Object> map, String key, Path source) throws IOException {
		Object v = map.get(key);
		if (v instanceof Map<?, ?> m) return (Map<String, Object>) m;
		throw new IOException("missing object '" + key + "' in " + source.getFileName());
	}

	private static List<String> requireStringList(Map<String, Object> map, String key, Path source) throws IOException {
		Object v = map.get(key);
		if (!(v instanceof List<?> list)) {
			throw new IOException("missing list '" + key + "' in " + source.getFileName());
		}
		List<String> out = new ArrayList<>(list.size());
		for (Object item : list) {
			if (item instanceof String s) out.add(s);
		}
		return out;
	}

	private static List<String> substitute(List<String> template, Map<String, String> vars) {
		List<String> out = new ArrayList<>(template.size());
		for (String arg : template) {
			String s = arg;
			for (Map.Entry<String, String> e : vars.entrySet()) {
				s = s.replace(e.getKey(), e.getValue());
			}
			out.add(s);
		}
		return out;
	}

	private static void extractSingleEntry(Path archive, String entryName, Path dest) throws IOException {
		byte[] bytes = Zips.readEntry(archive, entryName);
		if (bytes == null) {
			throw new IOException("entry '" + entryName + "' not found in " + archive.getFileName());
		}
		Files.createDirectories(dest.getParent());
		Files.write(dest, bytes);
	}

	/** Extracts all non-directory entries under {@code prefix} in deterministic sorted entry-name order. */
	private static List<Path> extractDirectoryEntries(Path archive, String prefix, Path destDir) throws IOException {
		String normPrefix = prefix.endsWith("/") ? prefix : prefix + "/";
		Files.createDirectories(destDir);
		TreeMap<String, ZipEntry> sorted = new TreeMap<>();
		List<Path> extracted = new ArrayList<>();
		try (ZipFile zf = new ZipFile(archive.toFile())) {
			for (Enumeration<? extends ZipEntry> e = zf.entries(); e.hasMoreElements(); ) {
				ZipEntry ze = e.nextElement();
				if (ze.isDirectory()) continue;
				if (ze.getName().startsWith(normPrefix)) {
					sorted.put(ze.getName(), ze);
				}
			}
			for (Map.Entry<String, ZipEntry> e : sorted.entrySet()) {
				String rel = e.getKey().substring(normPrefix.length());
				if (rel.isEmpty()) continue;
				Path target = destDir.resolve(rel).normalize();
				if (!target.startsWith(destDir.normalize())) {
					throw new IOException("zip entry escapes target directory: " + e.getKey());
				}
				Files.createDirectories(target.getParent());
				try (InputStream in = zf.getInputStream(e.getValue())) {
					Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
				}
				extracted.add(target);
			}
		}
		return extracted;
	}

	private static void requireOutput(Path file, String step) throws IOException {
		if (!Files.isRegularFile(file) || Files.size(file) == 0) {
			throw new IOException("in-process " + step + " did not produce " + file.getFileName());
		}
	}

	private void logToolLine(String line) {
		String clean = line.replaceAll("\u001B\\[[;\\d]*m", "").replace('\r', ' ').trim();
		if (!clean.isEmpty()) log.accept("  " + clean);
	}

	private static void move(Path src, Path dest) throws IOException {
		try {
			Files.move(src, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			Files.move(src, dest, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	private static void deleteTreeQuietly(Path dir) {
		if (!Files.exists(dir)) return;
		try (Stream<Path> walk = Files.walk(dir)) {
			walk.sorted(Comparator.reverseOrder()).forEach(p -> {
				try {
					Files.deleteIfExists(p);
				} catch (IOException ignored) {
				}
			});
		} catch (IOException ignored) {
		}
	}
}
