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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.tools.ToolProvider;

/**
 * Verifies the structural in-process fallback of {@link LinkCheckTool} and {@link Doctor}/{@link JdkLocator#probe}:
 * when {@link ProcessBuilder#start()} throws {@link IOException} (here simulated by a 0644 non-executable {@code java}
 * file -> {@code EACCES}), {@link LinkCheckTool} falls back to running {@code LinkCheck.run} inside an isolated
 * {@code URLClassLoader} and still enforces the exact same {@link LinkCheckTool#passed} verdict. Conversely, a child
 * process that DOES start and exits non-zero does NOT trigger the fallback.
 */
public final class LinkCheckToolInProcessTest {
	public static void main(String[] args) throws Exception {
		String savedLang = System.getProperty("forbric.dialogLanguage");
		System.setProperty("forbric.dialogLanguage", "en");
		try {
			run(args);
		} finally {
			if (savedLang == null) System.clearProperty("forbric.dialogLanguage");
			else System.setProperty("forbric.dialogLanguage", savedLang);
		}
	}

	private static void run(String[] args) throws Exception {
		Path work = Files.createDirectories(Path.of(args[0]).toAbsolutePath());
		int checks = 0;

		// Build two tiny linked fixture jars.
		Path srcGame = Files.createDirectories(work.resolve("src/game"));
		Path srcCarrier = Files.createDirectories(work.resolve("src/carrier"));
		Path gameClasses = Files.createDirectories(work.resolve("game-classes"));
		Path carrierClasses = Files.createDirectories(work.resolve("carrier-classes"));

		Path hookSrc = srcCarrier.resolve("Hook.java");
		Files.writeString(hookSrc, "package carrier; public class Hook { public static void present() { } }");
		compile(carrierClasses, null, hookSrc);
		Path carrier = work.resolve("carrier.jar");
		jar(carrierClasses, carrier);

		Path targetSrc = srcGame.resolve("Target.java");
		Path callerSrc = srcGame.resolve("Caller.java");
		Files.writeString(targetSrc, "package game; public class Target { public static int value = 7; }");
		Files.writeString(callerSrc, "package game; public class Caller { public static int read() { "
				+ "carrier.Hook.present(); return Target.value; } }");
		compile(gameClasses, carrierClasses.toString(), targetSrc, callerSrc);
		Path game = work.resolve("game.jar");
		jar(gameClasses, game);

		// A 0644 non-executable file (or plain script without .exe/.cmd on Windows) causes ProcessBuilder.start() to throw IOException.
		Path nonExecJava = work.resolve("non-exec-java");
		Files.writeString(nonExecJava, "#!/bin/sh\nexit 0\n");
		if (Files.getFileStore(nonExecJava).supportsFileAttributeView("posix")) {
			Files.setPosixFilePermissions(nonExecJava, PosixFilePermissions.fromString("rw-r--r--"));
		}
		JdkLocator.Jvm nonExecJvm = new JdkLocator.Jvm(nonExecJava, Runtime.version().feature(), "0644 test");

		// 1) Valid pair runs in-process on both passes and logs dangling references: 0.
		List<String> logs = new ArrayList<>();
		LinkCheckTool tool = new LinkCheckTool(work.resolve("tools"), logs::add);
		tool.linkCheck(nonExecJvm, game, carrier);
		require(logs.stream().filter(s -> s.contains("this system cannot start a child Java")
				&& s.contains("running in-process")).count() == 2,
				"expected in-process fallback notice on both link-check passes: " + logs);
		require(logs.stream().filter(s -> s.endsWith("; dangling references: 0")).count() == 2,
				"expected two clean in-process link-check verdicts: " + logs);
		checks += 2;

		// 2) A broken reference is still rejected in-process with the same Failed exception and evidence.
		Files.writeString(targetSrc, "package game; public class Target { }");
		compile(gameClasses, null, targetSrc);
		jar(gameClasses, game);
		logs.clear();
		try {
			tool.linkCheck(nonExecJvm, game, carrier);
			throw new AssertionError("in-process link check accepted a dangling reference");
		} catch (LinkCheckTool.Failed expected) {
			require(expected.getMessage().contains("game/Target.value"),
					"in-process failure lost evidence: " + expected.getMessage());
		}
		checks++;

		// 3) Empty jar is still rejected in-process.
		Path empty = work.resolve("empty.jar");
		try (JarOutputStream ignored = new JarOutputStream(Files.newOutputStream(empty))) { }
		try {
			tool.linkCheck(nonExecJvm, empty, carrier);
			throw new AssertionError("in-process link check accepted an empty jar");
		} catch (LinkCheckTool.Failed expected) {
			require(expected.getMessage().contains("no classes"),
					"in-process empty jar was not explained: " + expected.getMessage());
		}
		checks++;

		// 4) Structural trigger negative control: a child process that DOES start and exits non-zero must NOT fall back.
		Files.writeString(targetSrc, "package game; public class Target { public static int value = 7; }");
		compile(gameClasses, null, targetSrc);
		jar(gameClasses, game);
		boolean isWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
		Path failingJava = work.resolve(isWindows ? "failing-java.cmd" : "failing-java");
		if (isWindows) {
			Files.writeString(failingJava, "@echo off\r\necho child started and failed\r\nexit /b 7\r\n");
		} else {
			Files.writeString(failingJava, "#!/bin/sh\necho \"child started and failed\"\nexit 7\n");
			Files.setPosixFilePermissions(failingJava, PosixFilePermissions.fromString("rwxr-xr-x"));
		}
		JdkLocator.Jvm failingJvm = new JdkLocator.Jvm(failingJava, Runtime.version().feature(), "exit-7 test");
		logs.clear();
		try {
			tool.linkCheck(failingJvm, game, carrier);
			throw new AssertionError("a child exiting 7 should fail, not fall back to in-process");
		} catch (LinkCheckTool.Failed expected) {
			require(expected.getMessage().contains("exit 7"), "expected exit 7: " + expected.getMessage());
			require(logs.stream().noneMatch(s -> s.contains("running in-process")),
					"non-zero exit after child start must not trigger in-process fallback: " + logs);
		}
		checks++;

		// 5) Doctor / JdkLocator.probe distinguishes start() IOException ("cannot start child process") from "did not run".
		JdkLocator.ProbeResult pr = JdkLocator.probe(nonExecJava);
		require(!pr.started() && !pr.usable(), "0644 javaBin should report startFailure: " + pr);
		List<String> docEn = new ArrayList<>();
		Doctor.Report reportEn = new Doctor(docEn::add).examine(work.resolve("no-mc"), nonExecJava, null);
		String docEnText = String.join("\n", docEn);
		require(!reportEn.ok(), "Doctor should reject 0644 --jdk");
		require(docEnText.contains("cannot start child process") && !docEnText.contains("it did not run"),
				"Doctor en should report cannot start child process, not 'did not run':\n" + docEnText);

		System.setProperty("forbric.dialogLanguage", "zh");
		List<String> docZh = new ArrayList<>();
		new Doctor(docZh::add).examine(work.resolve("no-mc"), nonExecJava, null);
		String docZhText = String.join("\n", docZh);
		require(docZhText.contains("无法启动子进程"),
				"Doctor zh should report 无法启动子进程:\n" + docZhText);
		checks += 3;

		System.out.println("PASS link-check in-process fallback: " + checks + " checks (0644 javaBin falls back in-process,"
				+ " broken/empty rejected, exit-7 child does not fall back, Doctor reports cannot start child process)");
	}

	private static void compile(Path classes, String classpath, Path... sources) {
		List<String> args = new ArrayList<>(List.of("--release", "17", "-d", classes.toString()));
		if (classpath != null) args.addAll(List.of("-cp", classpath));
		for (Path source : sources) args.add(source.toString());
		require(ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)) == 0, "javac failed");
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
