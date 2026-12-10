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

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.tools.ToolProvider;

/**
 * Verifies complete bilingual ({@code zh} / {@code en}) coverage of user-facing installer text:
 * <ol>
 *   <li>Under {@code -Dforbric.dialogLanguage=zh}, {@link Doctor#examine} and a full {@link Installer#install}
 *       (using compiled supplied artifacts + a loopback release server) produce no line with 3+ consecutive English
 *       words once paths, bracket tags, {@code RESULT:}/{@code ALSO:}/{@code WARNING:} prefixes, {@code == ... ==}
 *       dividers, pins, coordinates and OS/JVM identifiers are stripped.</li>
 *   <li>Scanning {@code InstallerGui.java} confirms every string passed to Swing components
 *       ({@code JFrame}, {@code JLabel}, {@code JButton}, {@code JTextArea}, {@code JFileChooser}, tooltips,
 *       {@code addRow}) comes from {@link InstallerText}, never a hardcoded string literal.</li>
 *   <li>Under {@code -Dforbric.dialogLanguage=en}, the expected English sentences remain intact.</li>
 * </ol>
 */
public final class InstallerLocaleTest {

	/** Three or more consecutive ASCII English words (2+ letters each). */
	private static final Pattern THREE_ENGLISH_WORDS = Pattern.compile("\\b[A-Za-z]{2,}(?:\\s+[A-Za-z]{2,}){2,}\\b");

	public static void main(String[] args) throws Exception {
		Path work = Files.createDirectories(Path.of(args[0]).toAbsolutePath());
		String savedLang = System.getProperty("forbric.dialogLanguage");
		int checks = 0;
		try {
			System.setProperty("forbric.dialogLanguage", "zh");
			checks += checkDoctorInChinese(work.resolve("doctor-zh"));
			checks += checkInstallInChinese(work.resolve("install-zh"));
			checks += checkInstallerTextCatalogInChinese(work.resolve("catalog-zh"));
			checks += checkInstallerGuiSourceUsesInstallerText();

			System.setProperty("forbric.dialogLanguage", "en");
			checks += checkEnglishIntact(work.resolve("doctor-en"));
		} finally {
			if (savedLang == null) System.clearProperty("forbric.dialogLanguage");
			else System.setProperty("forbric.dialogLanguage", savedLang);
		}
		System.out.println("PASS installer locale: " + checks + " checks (Doctor & Installer zh logs clean of 3+ English"
				+ " words, InstallerGui strings routed through InstallerText, English strings preserved)");
	}

	private static int checkDoctorInChinese(Path work) throws Exception {
		Path emptyMc = work.resolve("empty-mc");
		List<String> lines = new ArrayList<>();
		Doctor.Report report = new Doctor(lines::add).examine(emptyMc, null, null);
		require(report.ok(), "Doctor should succeed on this JVM: " + lines);
		require(lines.stream().anyMatch(l -> l.startsWith("RESULT: ")), "Doctor must preserve RESULT: prefix: " + lines);
		assertNoEnglishProse("Doctor.examine (default)", lines, List.of(work, emptyMc));

		// Also exercise refusal + 0644 --jdk probe + ALSO: prefix in zh.
		Path nonExecJava = work.resolve("fake-java");
		Files.createDirectories(work);
		Files.writeString(nonExecJava, "not executable");
		Files.setPosixFilePermissions(nonExecJava, PosixFilePermissions.fromString("rw-r--r--"));
		Path emptyArtifacts = Files.createDirectories(work.resolve("empty-artifacts"));
		List<String> failLines = new ArrayList<>();
		Doctor.Report failReport = new Doctor(failLines::add).examine(emptyMc, nonExecJava, emptyArtifacts);
		require(!failReport.ok(), "Doctor should fail on empty artifacts + 0644 --jdk");
		require(failLines.stream().anyMatch(l -> l.startsWith("RESULT: "))
				&& failLines.stream().anyMatch(l -> l.startsWith("ALSO: ")),
				"Doctor must preserve RESULT: and ALSO: prefixes: " + failLines);
		require(failLines.stream().anyMatch(l -> l.contains("无法启动子进程")),
				"Doctor zh should report 无法启动子进程 for 0644 --jdk: " + failLines);
		String osStartError = JdkLocator.probe(nonExecJava).startFailure();
		List<String> extraVerbatim = osStartError != null ? List.of(osStartError) : List.of();
		assertNoEnglishProse("Doctor.examine (refusal)", failLines,
				List.of(work, emptyMc, nonExecJava, emptyArtifacts), extraVerbatim);
		return 2;
	}

	private static int checkInstallInChinese(Path work) throws Exception {
		// Build minimal valid supplied game base + NeoForge runtime that pass both content check and link check.
		Path supplied = Files.createDirectories(work.resolve("supplied"));
		Path base = supplied.resolve("patched-mc-neoforge-26.2.jar");
		Path neo = supplied.resolve("neoforge-runtime.jar");
		Path src = Files.createDirectories(work.resolve("src"));
		Path neoClasses = Files.createDirectories(work.resolve("neo-classes"));
		Path gameClasses = Files.createDirectories(work.resolve("game-classes"));
		Path vanillaClasses = Files.createDirectories(work.resolve("vanilla-classes"));

		compile(neoClasses, null,
				source(src, "net.neoforged.neoforge.common", "public class NeoForge { public static void hook() { } }"),
				source(src, "net.neoforged.fml.loading", "public class FMLLoader { }"),
				source(src, "net.neoforged.neoforgespi.language", "public interface IModInfo { }"));
		Files.writeString(Files.createDirectories(neoClasses.resolve("META-INF")).resolve("MANIFEST.MF"),
				"Manifest-Version: 1.0\r\nImplementation-Title: NeoForge\r\nImplementation-Version: "
						+ Pins.NEOFORGE + "\r\n\r\n");
		jar(neoClasses, neo);

		compile(gameClasses, neoClasses.toString(),
				source(src, "net.minecraft.client",
						"public class Minecraft { void run() { net.neoforged.neoforge.common.NeoForge.hook(); } }"));
		Files.writeString(gameClasses.resolve("version.json"), "{\"id\": \"26.2\"}");
		jar(gameClasses, base);

		compile(vanillaClasses, null,
				source(work.resolve("vanilla-src"), "net.minecraft.client", "public class Minecraft { void run() { } }"));
		Path mcDir = work.resolve("minecraft");
		Path verDir = Files.createDirectories(mcDir.resolve("versions/26.2"));
		Files.writeString(verDir.resolve("26.2.json"), "{\"id\":\"26.2\",\"libraries\":[]}");
		jar(vanillaClasses, verDir.resolve("26.2.jar"));

		// Loopback release server serving a 1-entry manifest + tiny kernel jar so Installer.install runs end-to-end.
		byte[] fakeKernel = Files.readAllBytes(neo);
		String fakeSha1 = Util.sha1(neo);
		String manifestJson = """
				{
				  "version": "0.4.0-dev",
				  "libraries": [
				    {
				      "coordinate": "net.forbric:forbric-kernel:0.4.0-dev",
				      "path": "net/forbric/forbric-kernel/0.4.0-dev/forbric-kernel-0.4.0-dev.jar",
				      "sha1": "%s",
				      "size": %d
				    }
				  ]
				}
				""".formatted(fakeSha1, fakeKernel.length);
		byte[] manifestBytes = manifestJson.getBytes(StandardCharsets.UTF_8);

		HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", exchange -> {
			String path = exchange.getRequestURI().getPath();
			byte[] body = path.endsWith("forbric-kernel-libraries.json") ? manifestBytes : fakeKernel;
			exchange.sendResponseHeaders(200, body.length);
			try (OutputStream os = exchange.getResponseBody()) {
				os.write(body);
			}
		});
		server.start();
		try {
			List<String> logs = new ArrayList<>();
			String mirror = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
			RemoteSource remote = RemoteSource.create(new Http(logs::add), logs::add, "v-locale-test", mirror, true);
			String installedId = new Installer(logs::add).install(mcDir, "26.2", supplied, null, remote);
			require("26.2-forbric".equals(installedId), "unexpected version id: " + installedId);
			require(logs.stream().anyMatch(l -> l.startsWith("[link-check] ")), "missing [link-check] tag: " + logs);
			require(logs.stream().anyMatch(l -> l.startsWith("[vanilla-reference] ")),
					"missing [vanilla-reference] tag: " + logs);
			require(logs.stream().anyMatch(l -> l.startsWith("[cleanup] ")), "missing [cleanup] tag: " + logs);
			require(logs.stream().anyMatch(l -> l.startsWith("WARNING: ")), "missing WARNING: line: " + logs);
			require(logs.stream().anyMatch(l -> l.contains("安装完成")), "missing Chinese Installed line: " + logs);
			assertNoEnglishProse("Installer.install (zh)", logs, List.of(work, mcDir, supplied));
		} finally {
			server.stop(0);
		}
		return 1;
	}

	/** Spot-checks InstallerText methods for build steps, CLI and GUI that are not hit by a supplied-artifact install. */
	private static int checkInstallerTextCatalogInChinese(Path work) {
		List<String> samples = new ArrayList<>();
		samples.add(InstallerText.windowTitle());
		samples.add(InstallerText.title());
		samples.add(InstallerText.windowIntro());
		samples.add(InstallerText.fieldGameVersion());
		samples.add(InstallerText.fieldLoaderVersion());
		samples.add(InstallerText.fieldGameDirectory());
		samples.add(InstallerText.fieldBuiltArtifactsLabel());
		samples.add(InstallerText.fieldBuiltArtifactsTooltip().replaceAll("<[^>]+>", " "));
		samples.add(InstallerText.browseButton());
		samples.add(InstallerText.installButton());
		samples.add(InstallerText.chooseMinecraftDirTitle());
		samples.add(InstallerText.chooseArtifactsDirTitle());
		samples.add(InstallerText.emptyGameDirectory());
		samples.add(InstallerText.invalidFolderPath(InstallerText.fieldGameDirectory(), "bad", "原因"));
		samples.add(InstallerText.installFailed("出错"));
		samples.add(InstallerText.noDisplay());
		samples.add(InstallerText.unknownOption("--foo"));
		samples.add(InstallerText.optionNeedsValue("--dir"));
		samples.add(InstallerText.dirRequired());
		samples.add(InstallerText.slimOfflineRefused());
		samples.add(InstallerText.cliHeader());
		samples.add(InstallerText.cliMinecraftDir(work));
		samples.add(InstallerText.cliGameVersion(Pins.MINECRAFT));
		samples.add(InstallerText.cliForbricJars(InstallerText.sourceBundledOffline()));
		samples.add(InstallerText.cliForbricJars(InstallerText.sourceGitHubRelease(
				InstallerText.remoteDescribe("v0.4.0", true, null))));
		samples.add(InstallerText.cliForbricJars(InstallerText.sourceBundledWithFallback(
				InstallerText.remoteDescribe(null, false, "https://mirror.example/"))));
		samples.add(InstallerText.buildingArtifactsIntro1());
		samples.add(InstallerText.buildingArtifactsIntro2(work));
		samples.add(InstallerText.pinsLine(Pins.stamp()));
		samples.add(InstallerText.sectionChecking());
		samples.add(InstallerText.gameArtifactsReady());
		samples.add(InstallerText.neoforgeRuntimeUpToDate("neoforge-runtime.jar"));
		samples.add(InstallerText.neoforgeRuntimeFetching(16));
		samples.add(InstallerText.neoforgeRuntimeMerging(15, "neoforge-runtime.jar"));
		samples.add(InstallerText.neoforgeRuntimeWrote("neoforge-runtime.jar", 9));
		samples.add(InstallerText.neoformUpToDate("patched-mc-neoforge-26.2.jar"));
		samples.add(InstallerText.neoformBuilding(Pins.NFRT_RESULT));
		samples.add(InstallerText.neoformInProcess("权限不足"));
		samples.add(InstallerText.neoformInProcessStep(1, 4, "preProcessJar"));
		samples.add(InstallerText.neoformInProcessSha1Mismatch("patched-mc-neoforge-26.2.jar", Pins.BASE_SHA1, "deadbeef"));
		samples.add(InstallerText.neoformWrote("patched-mc-neoforge-26.2.jar", 50));
		samples.add(InstallerText.neoformSeeded("minecraft_26.2_server.jar", "server.jar"));
		samples.add(InstallerText.neoformDownloadingServer("26.2"));
		samples.add(InstallerText.downloadingClientJar("26.2", 39_000_000L));
		samples.add(InstallerText.downloadingBaseVersion("26.2"));
		samples.add(InstallerText.remoteUnpinnedWarning());
		samples.add(InstallerText.remoteCached("net.forbric:forbric-kernel:0.4.0-dev"));
		samples.add(InstallerText.remoteFallbackAfterError("https://example.invalid/a.jar", "超时"));
		samples.add(InstallerText.remoteFallbackWrongBytes("https://example.invalid/a.jar"));
		samples.addAll(InstallerText.cliUsage());

		assertNoEnglishProse("InstallerText catalog (zh)", samples, List.of(work));
		return 1;
	}

	/** Scans InstallerGui.java to ensure Swing widgets take strings from InstallerText rather than literals. */
	private static int checkInstallerGuiSourceUsesInstallerText() throws IOException {
		Path guiSource = findInstallerGuiSource();
		String raw = Files.readString(guiSource, StandardCharsets.UTF_8);
		String code = stripJavaComments(raw);

		Pattern widgetLiteral = Pattern.compile(
				"(?:new\\s+(?:JFrame|JLabel|JButton|JTextArea|JFileChooser)\\s*\\(|setDialogTitle\\s*\\(|setToolTipText\\s*\\()\\s*\"");
		Matcher m = widgetLiteral.matcher(code);
		if (m.find()) {
			int line = 1 + (int) code.substring(0, m.start()).chars().filter(c -> c == '\n').count();
			throw new AssertionError("InstallerGui.java passes a string literal directly to a Swing widget near line "
					+ line + ": " + m.group());
		}

		// Also verify addRow calls do not pass hardcoded label or tooltip string literals.
		Pattern addRowLiteral = Pattern.compile("addRow\\s*\\([^;]*\"");
		Matcher m2 = addRowLiteral.matcher(code);
		if (m2.find()) {
			int line = 1 + (int) code.substring(0, m2.start()).chars().filter(c -> c == '\n').count();
			throw new AssertionError("InstallerGui.java passes a string literal to addRow near line "
					+ line + ": " + m2.group());
		}

		// And verify fieldPath calls use InstallerText rather than hardcoded field names.
		Pattern fieldPathLiteral = Pattern.compile("fieldPath\\s*\\(\\s*\"");
		Matcher m3 = fieldPathLiteral.matcher(code);
		if (m3.find()) {
			throw new AssertionError("InstallerGui.java passes a string literal to fieldPath: " + m3.group());
		}
		return 1;
	}

	private static int checkEnglishIntact(Path work) {
		List<String> out = new ArrayList<>();
		Doctor.Report report = new Doctor(out::add).examine(work.resolve("mc"), null, null);
		require(report.ok(), "Doctor en failed: " + out);
		require(out.contains("RESULT: ready to install; the game artifacts will be built here first."),
				"English Doctor RESULT sentence changed: " + out);
		require(InstallerText.installed("26.2-forbric")
				.equals("Installed. In your launcher, pick the version \"26.2-forbric\"."),
				"English Installed sentence changed");
		return 1;
	}

	private static void assertNoEnglishProse(String label, List<String> lines, List<Path> knownPaths) {
		assertNoEnglishProse(label, lines, knownPaths, List.of());
	}

	private static void assertNoEnglishProse(String label, List<String> lines, List<Path> knownPaths,
			List<String> extraVerbatim) {
		String osName = System.getProperty("os.name", "");
		String osArch = System.getProperty("os.arch", "");
		String javaHome = System.getProperty("java.home", "");
		String pins = Pins.stamp();

		for (String raw : lines) {
			if (raw == null || raw.isBlank()) continue;
			String s = raw;
			for (String v : extraVerbatim) {
				if (v != null && !v.isEmpty()) s = s.replace(v, " ");
			}
			for (Path p : knownPaths) {
				s = s.replace(p.toAbsolutePath().toString(), " ");
				s = s.replace(p.toString(), " ");
			}
			if (!javaHome.isEmpty()) s = s.replace(javaHome, " ");
			if (!osName.isEmpty()) s = s.replace(osName, " ");
			if (!osArch.isEmpty()) s = s.replace(osArch, " ");
			s = s.replace(pins, " ");
			// Strip machine-readable tags, prefixes, dividers, URLs, CLI command templates, flags, coordinates and paths.
			s = s.replaceAll("^\\s*\\[[a-z0-9-]+\\]", " ");
			s = s.replaceAll("^\\s*(?:RESULT|ALSO|WARNING):\\s*", " ");
			s = s.replaceAll("==[^=]+==", " ");
			s = s.replaceAll("https?://\\S+", " ");
			s = s.replaceAll("java\\s+-jar\\s+\\S+\\s+(?:--\\S+(?:\\s+[A-Z]+)?\\s*)*", " ");
			s = s.replaceAll("python3\\s+tools/dev\\.py\\s+prepare", " ");
			s = s.replaceAll("--?[A-Za-z][A-Za-z0-9._=-]*(?:\\s+[A-Z]{2,})?", " ");
			s = s.replaceAll("[A-Za-z0-9_.-]+:[A-Za-z0-9_.-]+(?::[A-Za-z0-9_.-]+)*", " ");
			s = s.replaceAll("(?:[A-Za-z]:)?[\\\\/][^\\s，。（）()\"“”]+", " ");
			s = s.replaceAll("[A-Za-z0-9_.-]+/[A-Za-z0-9_./<>-]+", " ");
			s = s.replaceAll("[A-Za-z0-9_.-]+\\.(?:jar|json|zip|cfg|lzma)", " ");

			Matcher m = THREE_ENGLISH_WORDS.matcher(s);
			if (m.find()) {
				throw new AssertionError(label + " contains untranslated English prose (\"" + m.group()
						+ "\") in line:\n  raw: " + raw + "\n  cleaned: " + s);
			}
		}
	}

	private static Path findInstallerGuiSource() {
		Path cur = Path.of(System.getProperty("user.dir")).toAbsolutePath();
		for (int i = 0; i < 4 && cur != null; i++) {
			Path direct = cur.resolve("src/main/java/net/forbric/installer/kernel/InstallerGui.java");
			if (Files.isRegularFile(direct)) return direct;
			Path sub = cur.resolve("forbric-kernel-installer/src/main/java/net/forbric/installer/kernel/InstallerGui.java");
			if (Files.isRegularFile(sub)) return sub;
			cur = cur.getParent();
		}
		throw new AssertionError("cannot locate InstallerGui.java from " + System.getProperty("user.dir"));
	}

	private static String stripJavaComments(String src) {
		StringBuilder out = new StringBuilder(src.length());
		boolean inString = false;
		boolean inChar = false;
		boolean inLine = false;
		boolean inBlock = false;
		for (int i = 0; i < src.length(); i++) {
			char c = src.charAt(i);
			char next = i + 1 < src.length() ? src.charAt(i + 1) : 0;
			if (inLine) {
				if (c == '\n') {
					inLine = false;
					out.append('\n');
				}
				continue;
			}
			if (inBlock) {
				if (c == '*' && next == '/') {
					inBlock = false;
					i++;
				} else if (c == '\n') {
					out.append('\n');
				}
				continue;
			}
			if (inString) {
				out.append(c);
				if (c == '\\' && i + 1 < src.length()) {
					out.append(next);
					i++;
				} else if (c == '"') {
					inString = false;
				}
				continue;
			}
			if (inChar) {
				out.append(c);
				if (c == '\\' && i + 1 < src.length()) {
					out.append(next);
					i++;
				} else if (c == '\'') {
					inChar = false;
				}
				continue;
			}
			if (c == '/' && next == '/') {
				inLine = true;
				i++;
				continue;
			}
			if (c == '/' && next == '*') {
				inBlock = true;
				i++;
				continue;
			}
			if (c == '"') inString = true;
			else if (c == '\'') inChar = true;
			out.append(c);
		}
		return out.toString();
	}

	private static void compile(Path classes, String classpath, Path... sources) {
		List<String> args = new ArrayList<>(List.of("--release", "17", "-d", classes.toString()));
		if (classpath != null) args.addAll(List.of("-cp", classpath));
		for (Path source : sources) args.add(source.toString());
		require(ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)) == 0, "javac failed");
	}

	private static Path source(Path root, String pkg, String body) throws IOException {
		String name = body.replaceFirst("^public (?:class|interface) ([\\w$]+).*$", "$1");
		Path file = Files.createDirectories(root.resolve(pkg.replace('.', '/'))).resolve(name + ".java");
		Files.writeString(file, "package " + pkg + "; " + body);
		return file;
	}

	private static void jar(Path classes, Path dest) throws IOException {
		try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(dest)); var files = Files.walk(classes)) {
			for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
				out.putNextEntry(new JarEntry(classes.relativize(file).toString().replace('\\', '/')));
				Files.copy(file, out);
				out.closeEntry();
			}
		}
	}

	private static void require(boolean condition, String message) {
		if (!condition) throw new AssertionError(message);
	}
}
