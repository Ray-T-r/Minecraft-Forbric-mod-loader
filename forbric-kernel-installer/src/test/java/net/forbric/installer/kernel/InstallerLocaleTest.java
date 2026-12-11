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
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.tools.ToolProvider;

/**
 * Verifies complete bilingual ({@code zh} / {@code en}) coverage of user-facing installer text:
 * <ol>
 *   <li>Under {@code -Dforbric.dialogLanguage=zh}, {@link Doctor#examine}, a full {@link Installer#install}
 *       (using compiled supplied artifacts + a loopback release server), and real {@link NfrtRunner} +
 *       {@link LinkCheckTool} in-process fallback runs (triggered by a 0644 {@code javaBin}) produce no line with
 *       3+ consecutive English words once paths, bracket tags, {@code RESULT:}/{@code ALSO:}/{@code WARNING:}
 *       prefixes, {@code == ... ==} dividers, pins, Maven coordinates and OS/JVM identifiers are stripped.</li>
 *   <li>Reflectively invokes EVERY {@code static String} / {@code static List<String>} method in {@link InstallerText}
 *       under {@code zh}, preventing new methods from escaping coverage.</li>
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
			checks += checkFilterSelfTest(work);

			System.setProperty("forbric.dialogLanguage", "zh");
			checks += checkDoctorInChinese(work.resolve("doctor-zh"));
			checks += checkInstallInChinese(work.resolve("install-zh"));
			checks += checkInProcessFallbackLogsInChinese(work.resolve("inproc-zh"));
			checks += checkAllInstallerTextMethodsReflectivelyInChinese(work.resolve("reflect-zh"));
			checks += checkInstallerGuiSourceUsesInstallerText();

			System.setProperty("forbric.dialogLanguage", "en");
			checks += checkEnglishIntact(work.resolve("doctor-en"));
		} finally {
			if (savedLang == null) System.clearProperty("forbric.dialogLanguage");
			else System.setProperty("forbric.dialogLanguage", savedLang);
		}
		System.out.println("PASS installer locale: " + checks + " checks (filter self-test, Doctor/Installer/NfrtRunner/"
				+ "LinkCheck zh logs clean, all InstallerText methods verified reflectively, InstallerGui routed through"
				+ " InstallerText, English strings preserved)");
	}

	/** Ensures tightened prose filter still catches x:y and a/b shaped English phrases rather than stripping them. */
	private static int checkFilterSelfTest(Path work) {
		for (String bad : List.of(
				"error: some english words here",
				"hello/world more english words",
				"foo:bar baz qux",
				"WARNING: this sentence is still english")) {
			boolean caught = false;
			try {
				assertNoEnglishProse("self-test", List.of(bad), List.of(work), List.of());
			} catch (AssertionError expected) {
				caught = true;
			}
			require(caught, "assertNoEnglishProse failed to catch English phrase: " + bad);
		}
		return 1;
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
		setNonExecutable(nonExecJava);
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

	/**
	 * Exercises REAL {@link NfrtRunner} and {@link LinkCheckTool} in-process fallback log lines in {@code zh} by
	 * passing a 0644 {@code javaBin} so {@code ProcessBuilder.start()} actually fails and triggers the fallback path.
	 */
	private static int checkInProcessFallbackLogsInChinese(Path work) throws Exception {
		Path nonExecJava = work.resolve("non-exec-java");
		Files.createDirectories(work);
		Files.writeString(nonExecJava, "#!/bin/sh\nexit 0\n");
		setNonExecutable(nonExecJava);
		JdkLocator.Jvm nonExecJvm = new JdkLocator.Jvm(nonExecJava, Runtime.version().feature(), "0644");
		String osStartError = JdkLocator.probe(nonExecJava).startFailure();
		List<String> extraVerbatim = osStartError != null ? List.of(osStartError) : List.of();

		// 1) Real LinkCheckTool in-process fallback in zh
		Path src = Files.createDirectories(work.resolve("lc-src"));
		Path c1 = Files.createDirectories(work.resolve("lc-c1"));
		Path c2 = Files.createDirectories(work.resolve("lc-c2"));
		compile(c2, null, source(src, "carrier", "public class Hook { public static void ping() { } }"));
		compile(c1, c2.toString(), source(src, "game", "public class Main { void f() { carrier.Hook.ping(); } }"));
		Path j1 = work.resolve("game.jar");
		Path j2 = work.resolve("carrier.jar");
		jar(c1, j1);
		jar(c2, j2);
		List<String> lcLogs = new ArrayList<>();
		new LinkCheckTool(work.resolve("lc-tools"), lcLogs::add).linkCheck(nonExecJvm, j1, j2);
		require(lcLogs.stream().anyMatch(l -> l.startsWith("[link-check] 当前系统无法启动子 Java 进程")
				&& l.contains("改为进程内检查")), "missing zh LinkCheck in-process fallback line: " + lcLogs);
		require(lcLogs.stream().anyMatch(l -> l.contains("悬空引用：0")),
				"missing zh LinkCheck verdict line: " + lcLogs);
		assertNoEnglishProse("LinkCheckTool in-process fallback (zh)", lcLogs, List.of(work, nonExecJava), extraVerbatim);

		// 2) Real NfrtRunner -> NeoFormInProcess fallback in zh (offline synthetic cache, no network)
		Path mcDir = Files.createDirectories(work.resolve("nfrt-mc"));
		Path verDir = Files.createDirectories(mcDir.resolve("versions/26.2"));
		Path clientJar = verDir.resolve("26.2.jar");
		Zips.writeJar(clientJar, Map.of("a/Client.class", new byte[] {1}));
		Path serverJar = work.resolve("dl/server.jar");
		Zips.writeJar(serverJar, Map.of("a/Server.class", new byte[] {2}));
		String serverSha1 = Util.sha1(serverJar);
		Files.writeString(verDir.resolve("26.2.json"),
				"{\"id\":\"26.2\",\"downloads\":{\"server\":{\"url\":\"http://127.0.0.1:1/server.jar\",\"sha1\":\""
						+ serverSha1 + "\"}}}");

		Path toolsDir = Files.createDirectories(work.resolve("nfrt-tools"));
		Path nfrtJar = toolsDir.resolve("neoform-runtime-" + Pins.NFRT + "-all.jar");
		Zips.writeJar(nfrtJar, Map.of("tools.properties",
				"INSTALLER_TOOLS=org.example:synth:1.0:fatjar\n".getBytes(StandardCharsets.UTF_8)));

		Path nfrtHome = Files.createDirectories(work.resolve("nfrt-home"));
		Path artifacts = Files.createDirectories(nfrtHome.resolve("artifacts"));
		Path synthToolJar = artifacts.resolve("org/example/synth/1.0/synth-1.0-fatjar.jar");
		Zips.writeJar(synthToolJar, Map.of("META-INF/MANIFEST.MF",
				"Manifest-Version: 1.0\r\nMain-Class: synth.UnauditedTool\r\n\r\n".getBytes(StandardCharsets.UTF_8)));
		Path neoformZip = artifacts.resolve("org/example/neoform/1.0/neoform-1.0.zip");
		Zips.writeJar(neoformZip, Map.of("config.json", """
				{
				  "functions": {
				    "preProcessJar": {
				      "classpath": ["org.example:synth:1.0:fatjar"],
				      "args": ["--input", "{inputClientJar}", "--input", "{inputServerJar}", "--output", "{output}"]
				    }
				  }
				}
				""".getBytes(StandardCharsets.UTF_8)));
		Path userdevJar = work.resolve("dl/userdev.jar");
		Zips.writeJar(userdevJar, Map.of(
				"config.json", """
						{
						  "mcp": "org.example:neoform:1.0@zip",
						  "binpatches": "patches.lzma",
						  "ats": "ats/",
						  "binpatcher": {
						    "version": "org.example:synth:1.0:fatjar",
						    "args": ["--base", "{clean}", "--output", "{output}", "--patches", "{patch}"]
						  }
						}
						""".getBytes(StandardCharsets.UTF_8),
				"patches.lzma", "lzma".getBytes(StandardCharsets.UTF_8),
				"ats/a.cfg", "public a.Client\n".getBytes(StandardCharsets.UTF_8)));

		List<String> nfrtLogs = new ArrayList<>();
		NfrtRunner runner = new NfrtRunner(new Http(nfrtLogs::add), toolsDir, nfrtHome, work.resolve("nfrt-work"),
				nfrtLogs::add);
		try {
			runner.run(nonExecJvm, mcDir, work.resolve("out/patched-mc-neoforge-26.2.jar"),
					"net.forbric:patched-mc-neoforge:test", "26.2", serverJar, userdevJar);
			throw new AssertionError("unaudited synthetic tool should be refused");
		} catch (IOException expected) {
			nfrtLogs.add(expected.getMessage());
		}
		require(nfrtLogs.stream().anyMatch(l -> l.startsWith("[neoform] 正在构建")),
				"missing zh [neoform] building line: " + nfrtLogs);
		require(nfrtLogs.stream().anyMatch(l -> l.startsWith("[neoform] 当前系统无法启动子 Java 进程")
				&& l.contains("改为进程内构建")), "missing zh [neoform] in-process fallback line: " + nfrtLogs);
		require(nfrtLogs.stream().anyMatch(l -> l.startsWith("[neoform] 进程内步骤 1/4")),
				"missing zh [neoform] step 1/4 line: " + nfrtLogs);
		require(nfrtLogs.stream().anyMatch(l -> l.contains("拒绝在进程内运行未经审计的外部工具")),
				"missing zh unaudited-tool refusal: " + nfrtLogs);
		assertNoEnglishProse("NfrtRunner in-process fallback (zh)", nfrtLogs,
				List.of(work, mcDir, nonExecJava), extraVerbatim);
		return 2;
	}

	/**
	 * Reflectively invokes EVERY static {@code String} and {@code List<String>} method in {@link InstallerText} under
	 * {@code zh}, so adding a new method with untranslated English prose cannot silently escape this test.
	 */
	@SuppressWarnings("unchecked")
	private static int checkAllInstallerTextMethodsReflectivelyInChinese(Path work) throws Exception {
		List<Method> methods = Arrays.stream(InstallerText.class.getDeclaredMethods())
				.filter(m -> Modifier.isStatic(m.getModifiers()))
				.filter(m -> m.getReturnType() == String.class || m.getReturnType() == List.class)
				.sorted(Comparator.comparing(Method::getName).thenComparing(Method::getParameterCount))
				.toList();
		require(methods.size() >= 60, "expected >= 60 InstallerText methods, found " + methods.size());

		List<String> outputs = new ArrayList<>();
		for (Method m : methods) {
			m.setAccessible(true);
			Object[] sampleArgs = sampleArgsFor(m, work);
			Object res = m.invoke(null, sampleArgs);
			if (res instanceof String s) {
				for (String part : s.replaceAll("<[^>]+>", " ").split("\\R")) {
					outputs.add(part);
				}
			} else if (res instanceof List<?> list) {
				for (Object item : list) {
					outputs.add(String.valueOf(item));
				}
			}
			// For boolean-parameterized methods, also test the flipped boolean branch!
			Class<?>[] types = m.getParameterTypes();
			for (int i = 0; i < types.length; i++) {
				if (types[i] == boolean.class) {
					Object[] flipped = sampleArgs.clone();
					flipped[i] = !(Boolean) sampleArgs[i];
					Object res2 = m.invoke(null, flipped);
					if (res2 instanceof String s) {
						for (String part : s.replaceAll("<[^>]+>", " ").split("\\R")) outputs.add(part);
					}
				}
			}
		}
		assertNoEnglishProse("InstallerText reflective catalog (zh)", outputs, List.of(work));
		return 1;
	}

	private static Object[] sampleArgsFor(Method m, Path work) {
		Class<?>[] types = m.getParameterTypes();
		Object[] args = new Object[types.length];
		for (int i = 0; i < types.length; i++) {
			Class<?> t = types[i];
			if (t == String.class) {
				args[i] = sampleStringArg(m.getName(), i);
			} else if (t == Path.class) {
				args[i] = work.resolve("sample-path");
			} else if (t == int.class) {
				args[i] = i == 0 ? 2 : 4;
			} else if (t == long.class) {
				args[i] = 42_000_000L;
			} else if (t == boolean.class) {
				args[i] = true;
			} else if (t == Runtime.Version.class) {
				args[i] = Runtime.version();
			} else if (t == List.class) {
				args[i] = List.of("/sample/java (Java 17)");
			} else if (t == JdkLocator.ProbeResult.class) {
				args[i] = new JdkLocator.ProbeResult(-1, "权限不足");
			} else {
				throw new AssertionError("unhandled parameter type " + t.getName() + " in InstallerText." + m.getName());
			}
		}
		return args;
	}

	private static String sampleStringArg(String methodName, int index) {
		if (methodName.equals("linkCheckSummaryForLog") && index == 0) {
			return "[link-check] loaded 13394 classes (13394 scanned; 1243939 references judged, 894 unresolvable"
					+ " through an unread supertype, 363460 out of scope); dangling references: 0";
		}
		if (methodName.equals("doctorPins") || methodName.equals("pinsLine")) {
			return Pins.stamp();
		}
		if (methodName.equals("doctorResultNoBuildJvm") || methodName.equals("doctorResultNoLinkCheckJvm")) {
			return "RESULT: ";
		}
		if (methodName.equals("doctorPlatform")) {
			return index == 0 ? System.getProperty("os.name", "Linux") : System.getProperty("os.arch", "aarch64");
		}
		if (methodName.equals("remoteFetchingManifest") || methodName.equals("remoteFallbackAfterError")
				|| methodName.equals("remoteFallbackWrongBytes")) {
			if (index == 0) return "https://example.invalid/file.jar";
		}
		if (methodName.equals("remoteCached")) {
			return "net.forbric:forbric-kernel:0.4.0-dev";
		}
		if (methodName.equals("unknownOption") || methodName.equals("optionNeedsValue")) {
			return "--dir";
		}
		return "示例";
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
			// Strip ONLY machine-readable tags, prefixes, dividers, URLs, CLI command templates, flags,
			// dot-qualified Maven coordinates, explicit known relative paths, and absolute paths — NOT arbitrary
			// word:word or word/word English phrases.
			s = s.replaceAll("^\\s*\\[[a-z0-9-]+\\]", " ");
			s = s.replaceAll("^\\s*(?:RESULT|ALSO|WARNING):\\s*", " ");
			s = s.replaceAll("==[^=]+==", " ");
			s = s.replaceAll("https?://\\S+", " ");
			s = s.replaceAll("java\\s+-jar\\s+\\S+\\s+(?:--\\S+(?:\\s+[A-Z]+)?\\s*)*", " ");
			s = s.replaceAll("python3\\s+tools/dev\\.py\\s+prepare", " ");
			s = s.replaceAll("(?:^|\\s)(?:--[a-z][a-z0-9-]*|-D[A-Za-z0-9._-]+=[A-Za-z0-9._-]+)(?:\\s+[A-Z]{2,})?(?=\\s|$|[，。）)])", " ");
			// Real Maven coordinates require a dot in the groupId (e.g. net.forbric:forbric-kernel:0.4.0-dev).
			s = s.replaceAll("\\b[a-z][a-z0-9_.-]*\\.[a-z0-9_.-]+:[A-Za-z0-9_.-]+(?::[A-Za-z0-9_.-]+)*\\b", " ");
			// Absolute filesystem paths (Unix /... or Windows C:\...).
			s = s.replaceAll("(?:^|[\\s（(\"])(?:[A-Za-z]:\\\\|/)[A-Za-z0-9_./\\\\-]+", " ");
			// Known relative Minecraft/Forbric directory paths.
			s = s.replaceAll("\\b(?:versions|libraries|neoforge-patched|neoforge-runtime|runtime)/[A-Za-z0-9_./<>-]*", " ");
			s = s.replaceAll("\\.forbric-build/[A-Za-z0-9_./-]+", " ");
			// Archive/config filenames (e.g. patched-mc-neoforge-26.2.jar).
			s = s.replaceAll("\\b[A-Za-z0-9_.-]+\\.(?:jar|json|zip|cfg|lzma)\\b", " ");

			Matcher m = THREE_ENGLISH_WORDS.matcher(s);
			if (m.find()) {
				throw new AssertionError(label + " contains untranslated English prose (\"" + m.group()
						+ "\") in line:\n  raw: " + raw + "\n  cleaned: " + s);
			}
		}
	}

	private static void setNonExecutable(Path file) throws IOException {
		if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
			Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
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
