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
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.tools.ToolProvider;

/**
 * Tests {@link InProcessJavaTool} ({@code knownNoExit} guard, stdout/stderr/partial-line capture, context class loader
 * &amp; stdio restoration, exception and {@link LinkageError} capture) and {@link NeoFormInProcess} (allowlist guard,
 * pre-flight path/argument validation, {@code copyUnpatchedClasses} semantics, coordinate path resolution, SHA-1
 * mismatch rejection, and — when prepared NFRT artifacts exist on disk — real end-to-end build producing
 * {@link Pins#BASE_SHA1}).
 */
public final class NeoFormInProcessTest {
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

		checks += testInProcessJavaTool(work.resolve("tool"));
		checks += testCopyUnpatchedClasses(work.resolve("copy"));
		checks += testCoordinatePaths();
		checks += testPreflightValidation(work.resolve("preflight"));
		checks += testSyntheticPipelineAllowlistAndSha1Rejection(work.resolve("synthetic"));
		checks += testPreparedArtifactsIfPresent(work.resolve("prepared"));

		System.out.println("PASS NeoForm in-process: " + checks + " checks");
	}

	private static int testInProcessJavaTool(Path work) throws Exception {
		Path src = Files.createDirectories(work.resolve("src/demo"));
		Path classes = Files.createDirectories(work.resolve("classes"));
		Path toolSrc = src.resolve("DemoTool.java");
		Files.writeString(toolSrc, """
				package demo;
				public class DemoTool {
					public static void main(String[] args) {
						ClassLoader cl = Thread.currentThread().getContextClassLoader();
						System.out.println("cl=" + cl.getClass().getSimpleName());
						System.out.println("arg=" + (args.length > 0 ? args[0] : "none"));
						System.err.println("err-line");
						System.out.print("trailing-no-newline");
						if (args.length > 0 && "fail".equals(args[0])) {
							throw new IllegalStateException("synthetic boom");
						}
					}
				}
				""");
		Path clinitFailSrc = src.resolve("BadInitTool.java");
		Files.writeString(clinitFailSrc, """
				package demo;
				public class BadInitTool {
					static {
						if (true) throw new RuntimeException("clinit failed");
					}
					public static void main(String[] args) { }
				}
				""");
		require(ToolProvider.getSystemJavaCompiler().run(null, null, null,
				"--release", "17", "-d", classes.toString(), toolSrc.toString(), clinitFailSrc.toString()) == 0,
				"javac failed");
		Path toolJar = work.resolve("demo-tool.jar");
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nMain-Class: demo.DemoTool\r\n\r\n"
				.getBytes(StandardCharsets.UTF_8));
		entries.put("demo/DemoTool.class", Files.readAllBytes(classes.resolve("demo/DemoTool.class")));
		entries.put("demo/BadInitTool.class", Files.readAllBytes(classes.resolve("demo/BadInitTool.class")));
		Zips.writeJar(toolJar, entries);

		PrintStream origOut = System.out;
		PrintStream origErr = System.err;
		ClassLoader origCl = Thread.currentThread().getContextClassLoader();

		// 1) knownNoExit=false is refused immediately before loading or running the tool.
		List<String> lines = new ArrayList<>();
		try {
			InProcessJavaTool.runMain(toolJar, null, List.of("ok"), false, lines::add);
			throw new AssertionError("unaudited tool (knownNoExit=false) was allowed to run in-process");
		} catch (IOException expected) {
			require(expected.getMessage().contains("unaudited tool") && expected.getMessage().contains("System.exit"),
					"unexpected refusal for knownNoExit=false: " + expected.getMessage());
			require(lines.isEmpty(), "refused tool should not have run or produced output: " + lines);
		}
		require(System.out == origOut && System.err == origErr
				&& Thread.currentThread().getContextClassLoader() == origCl, "state mutated on knownNoExit refusal");

		// 2) Normal run with knownNoExit=true: captures stdout, stderr, trailing partial line, and restores stdio + CL.
		lines.clear();
		InProcessJavaTool.runMain(toolJar, null, List.of("ok"), true, lines::add);
		require(System.out == origOut && System.err == origErr, "System.out/err were not restored");
		require(Thread.currentThread().getContextClassLoader() == origCl, "context ClassLoader was not restored");
		require(lines.contains("cl=URLClassLoader"), "context CL was not URLClassLoader: " + lines);
		require(lines.contains("arg=ok"), "stdout line missing: " + lines);
		require(lines.contains("err-line"), "stderr line missing: " + lines);
		require(lines.contains("trailing-no-newline"), "partial trailing line was not flushed: " + lines);

		// 3) Exception run: throws IOException, captures stack trace, still restores stdio + context CL.
		lines.clear();
		try {
			InProcessJavaTool.runMain(toolJar, null, List.of("fail"), true, lines::add);
			throw new AssertionError("expected failure from DemoTool");
		} catch (IOException expected) {
			require(expected.getCause() instanceof IllegalStateException,
					"unexpected cause: " + expected.getCause());
			require(lines.stream().anyMatch(l -> l.contains("IllegalStateException: synthetic boom")),
					"stack trace was not written to log: " + lines);
		}
		require(System.out == origOut && System.err == origErr, "System.out/err were not restored after failure");
		require(Thread.currentThread().getContextClassLoader() == origCl, "context CL was not restored after failure");

		// 4) LinkageError (ExceptionInInitializerError from Class.forName) is converted to IOException, logged,
		//    and still restores stdio + context CL cleanly.
		lines.clear();
		try {
			InProcessJavaTool.runMain(List.of(toolJar), "demo.BadInitTool", List.of(), true,
					work.resolve("cache-dir"), lines::add);
			throw new AssertionError("expected LinkageError from BadInitTool");
		} catch (IOException expected) {
			require(expected.getCause() instanceof ExceptionInInitializerError,
					"expected ExceptionInInitializerError cause, got: " + expected.getCause());
			require(expected.getMessage().contains("cache-dir"),
					"link failure should suggest deleting cache dir: " + expected.getMessage());
			require(lines.stream().anyMatch(l -> l.contains("ExceptionInInitializerError")),
					"LinkageError stack trace was not written to log: " + lines);
		}
		require(System.out == origOut && System.err == origErr, "System.out/err were not restored after LinkageError");
		require(Thread.currentThread().getContextClassLoader() == origCl,
				"context CL was not restored after LinkageError");
		return 5;
	}

	private static int testCopyUnpatchedClasses(Path work) throws Exception {
		Path patched = work.resolve("patched.jar");
		Path unpatched = work.resolve("unpatched.jar");
		Path out = work.resolve("out.jar");

		Zips.writeJar(patched, Map.of(
				"a/Patched.class", "patched-bytes".getBytes(StandardCharsets.UTF_8),
				"assets/keep.txt", "from-patched".getBytes(StandardCharsets.UTF_8)));
		Zips.writeJar(unpatched, Map.of(
				"a/Patched.class", "old-bytes".getBytes(StandardCharsets.UTF_8),
				"a/Unpatched.class", "unpatched-bytes".getBytes(StandardCharsets.UTF_8),
				"assets/drop.txt", "only-in-unpatched".getBytes(StandardCharsets.UTF_8)));

		NeoFormInProcess.copyUnpatchedClasses(patched, unpatched, out);
		Map<String, byte[]> result = Zips.readAll(out);
		require(new String(result.get("a/Patched.class"), StandardCharsets.UTF_8).equals("patched-bytes"),
				"patched class was overwritten");
		require(new String(result.get("a/Unpatched.class"), StandardCharsets.UTF_8).equals("unpatched-bytes"),
				"unpatched class was not copied");
		require(new String(result.get("assets/keep.txt"), StandardCharsets.UTF_8).equals("from-patched"),
				"patched resource was dropped");
		require(!result.containsKey("assets/drop.txt"),
				"non-.class entry from unpatched should not be copied: " + result.keySet());
		return 1;
	}

	private static int testCoordinatePaths() {
		require(NeoFormInProcess.coordinateToMavenPath("net.neoforged:neoform:26.2-2@zip")
				.equals("net/neoforged/neoform/26.2-2/neoform-26.2-2.zip"), "bad @zip path");
		require(NeoFormInProcess.coordinateToMavenPath("net.neoforged.installertools:installertools:4.0.16:fatjar")
				.equals("net/neoforged/installertools/installertools/4.0.16/installertools-4.0.16-fatjar.jar"),
				"bad classifier path");
		return 1;
	}

	/** Verifies pre-flight checks reject missing inputs and unresolved placeholders before any tool runs. */
	private static int testPreflightValidation(Path work) throws Exception {
		Path existingJar = work.resolve("tool.jar");
		Files.createDirectories(work);
		Files.writeString(existingJar, "non-empty");
		Path existingInput = work.resolve("in.jar");
		Files.writeString(existingInput, "non-empty");
		Path outJar = work.resolve("out/result.jar");

		// Missing input file rejected
		try {
			NeoFormInProcess.preflightTool("preProcessJar", List.of(existingJar),
					List.of("--input", work.resolve("missing.jar").toString()),
					List.of(work.resolve("missing.jar")), outJar);
			throw new AssertionError("preflight accepted missing input");
		} catch (IOException expected) {
			require(expected.getMessage().contains("pre-flight check failed")
					&& expected.getMessage().contains("missing"), "unexpected message: " + expected.getMessage());
		}

		// Unresolved placeholder rejected
		try {
			NeoFormInProcess.preflightTool("preProcessJar", List.of(existingJar),
					List.of("--output", "{output}"), List.of(existingInput), outJar);
			throw new AssertionError("preflight accepted unresolved placeholder");
		} catch (IOException expected) {
			require(expected.getMessage().contains("unresolved placeholder"),
					"unexpected message: " + expected.getMessage());
		}

		// Valid pre-flight passes
		NeoFormInProcess.preflightTool("preProcessJar", List.of(existingJar),
				List.of("--input", existingInput.toString(), "--output", outJar.toString()),
				List.of(existingInput), outJar);
		return 3;
	}

	/** Exercises unaudited-tool rejection, full 4-step wiring, and SHA-1 mismatch rejection without network. */
	private static int testSyntheticPipelineAllowlistAndSha1Rejection(Path work) throws Exception {
		Path src = Files.createDirectories(work.resolve("src/synth"));
		Path classes = Files.createDirectories(work.resolve("classes"));
		Path synthSrc = src.resolve("SynthTool.java");
		Files.writeString(synthSrc, """
				package synth;
				import java.io.*;
				import java.nio.file.*;
				import java.util.zip.*;
				public class SynthTool {
					public static void main(String[] args) throws Exception {
						String output = null;
						for (int i = 0; i < args.length; i++) {
							if ("--output".equals(args[i]) && i + 1 < args.length) output = args[++i];
						}
						if (output == null) throw new IllegalArgumentException("missing --output");
						Path out = Path.of(output);
						Files.createDirectories(out.getParent());
						try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(out))) {
							ZipEntry ze = new ZipEntry("net/minecraft/Synth.class");
							ze.setTime(0L);
							zos.putNextEntry(ze);
							zos.write(String.join("|", args).getBytes(java.nio.charset.StandardCharsets.UTF_8));
							zos.closeEntry();
						}
					}
				}
				""");
		require(ToolProvider.getSystemJavaCompiler().run(null, null, null,
				"--release", "17", "-d", classes.toString(), synthSrc.toString()) == 0, "javac failed");

		Path artifacts = Files.createDirectories(work.resolve("artifacts"));
		Path toolJar = artifacts.resolve("org/example/synth/1.0/synth-1.0-fatjar.jar");
		Map<String, byte[]> toolEntries = new LinkedHashMap<>();
		toolEntries.put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nMain-Class: synth.SynthTool\r\n\r\n"
				.getBytes(StandardCharsets.UTF_8));
		toolEntries.put("synth/SynthTool.class", Files.readAllBytes(classes.resolve("synth/SynthTool.class")));
		Zips.writeJar(toolJar, toolEntries);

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

		Path userdevJar = work.resolve("userdev.jar");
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
				"patches.lzma", "fake-lzma".getBytes(StandardCharsets.UTF_8),
				"ats/a.cfg", "public net.minecraft.Synth\n".getBytes(StandardCharsets.UTF_8)));

		Path nfrtJar = work.resolve("nfrt.jar");
		Zips.writeJar(nfrtJar, Map.of("tools.properties",
				"INSTALLER_TOOLS=org.example:synth:1.0:fatjar\n".getBytes(StandardCharsets.UTF_8)));

		Path clientJar = work.resolve("client.jar");
		Path serverJar = work.resolve("server.jar");
		Zips.writeJar(clientJar, Map.of("a/Client.class", new byte[] {1}));
		Zips.writeJar(serverJar, Map.of("a/Server.class", new byte[] {2}));

		// 1) Default audited allowlist refuses synth.SynthTool before invoking it.
		List<String> logs = new ArrayList<>();
		NeoFormInProcess defaultRunner = new NeoFormInProcess(null, artifacts, work.resolve("work-default"), nfrtJar, logs::add);
		Path outJar = work.resolve("out/refused.jar");
		try {
			defaultRunner.build(clientJar, serverJar, userdevJar, outJar, null);
			throw new AssertionError("unaudited synth.SynthTool was allowed under default allowlist");
		} catch (IOException expected) {
			require(expected.getMessage().contains("synth.SynthTool")
					&& expected.getMessage().contains("System.exit"),
					"expected allowlist refusal: " + expected.getMessage());
			require(!Files.exists(outJar), "refused build must not publish outJar");
		}

		// 2) Explicitly allowlisting synth.SynthTool runs all 4 steps and tests SHA-1 mismatch rejection.
		logs.clear();
		NeoFormInProcess synthRunner = new NeoFormInProcess(null, artifacts, work.resolve("work-synth"), nfrtJar,
				logs::add, Set.of("synth.SynthTool"));
		try {
			synthRunner.build(clientJar, serverJar, userdevJar, outJar, "0000000000000000000000000000000000000000");
			throw new AssertionError("SHA-1 mismatch was not rejected");
		} catch (IOException expected) {
			require(expected.getMessage().contains("0000000000000000000000000000000000000000"),
					"mismatch message did not name expected SHA-1: " + expected.getMessage());
			require(!Files.exists(outJar), "refused jar must not be published at outJar");
		}
		return 2;
	}

	/**
	 * When the developer's prepared NFRT artifact cache is present on disk, runs the real 4-step pipeline completely
	 * offline and asserts the output matches {@link Pins#BASE_SHA1} byte-for-byte.
	 */
	private static int testPreparedArtifactsIfPresent(Path work) throws Exception {
		Path buildRoot = findPreparedBuildDir();
		if (buildRoot == null) {
			System.out.println("  [skip] prepared NFRT artifact cache not present on disk");
			return 0;
		}
		Path artifacts = buildRoot.resolve("nfrt/artifacts");
		Path clientJar = artifacts.resolve("minecraft_" + Pins.MINECRAFT + "_client.jar");
		Path serverJar = artifacts.resolve("minecraft_" + Pins.MINECRAFT + "_server.jar");
		Path userdevJar = buildRoot.resolve("dl").resolve(ArtifactBuilder.userdevFile("neoforge", Pins.NEOFORGE));
		Path nfrtJar = buildRoot.resolve("tools").resolve("neoform-runtime-" + Pins.NFRT + "-all.jar");
		if (!Files.isRegularFile(clientJar) || !Files.isRegularFile(serverJar)
				|| !Files.isRegularFile(userdevJar) || !Files.isRegularFile(nfrtJar)) {
			System.out.println("  [skip] prepared NFRT artifact cache incomplete at " + buildRoot);
			return 0;
		}

		Path outJar = work.resolve("patched-mc-neoforge-" + Pins.MINECRAFT + ".jar");
		List<String> logs = new ArrayList<>();
		new NeoFormInProcess(null, artifacts, work.resolve("work"), nfrtJar, logs::add)
				.build(clientJar, serverJar, userdevJar, outJar);
		String actualSha1 = Util.sha1(outJar);
		require(Pins.BASE_SHA1.equalsIgnoreCase(actualSha1),
				"real in-process build SHA-1 mismatch: got " + actualSha1 + ", expected " + Pins.BASE_SHA1);
		System.out.println("  [real] in-process NeoForm matched Pins.BASE_SHA1 " + actualSha1);
		return 1;
	}

	private static Path findPreparedBuildDir() {
		String env = System.getenv("FORBRIC_PREPARED_BUILD");
		if (env != null && !env.isBlank()) {
			Path p = Path.of(env);
			if (Files.isDirectory(p)) return p;
		}
		Path cur = Path.of(System.getProperty("user.dir")).toAbsolutePath();
		for (int i = 0; i < 6 && cur != null; i++) {
			Path candidate = cur.resolve("forbric-kernel/.dev/minecraft/.forbric-build");
			if (Files.isDirectory(candidate.resolve("nfrt/artifacts"))) return candidate;
			cur = cur.getParent();
		}
		return null;
	}

	private static void require(boolean condition, String message) {
		if (!condition) throw new AssertionError(message);
	}
}
