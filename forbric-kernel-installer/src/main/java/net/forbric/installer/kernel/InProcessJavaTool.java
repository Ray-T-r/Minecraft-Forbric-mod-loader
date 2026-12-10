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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * Runs a standalone Java CLI tool inside the installer's own JVM, in an isolated {@link URLClassLoader} whose parent is
 * the platform class loader.
 *
 * <p>Only used as a fallback when {@link ProcessBuilder#start()} throws {@link IOException} (for example on hosts that
 * forbid executing child binaries). Because the installer runs sequentially, {@link #runMain} temporarily redirects
 * {@link System#out} and {@link System#err} under {@link #STDIO_LOCK} and always restores both streams and the thread's
 * context class loader in a {@code finally} block.
 *
 * <h2>Residual risks and {@code System.exit} policy</h2>
 *
 * <p>{@code SecurityManager} is permanently disabled/removed on modern JVMs (Java 21/25), so a tool that invokes
 * {@link System#exit(int)} in-process cannot be intercepted at runtime and will terminate the installer JVM immediately
 * without running {@code finally} blocks. Therefore {@link #runMain} requires the caller to pass
 * {@code knownNoExit = true} explicitly; any call with {@code knownNoExit = false} is refused with an
 * {@link IOException} before loading the tool. Callers may pass {@code true} ONLY for tools audited not to call
 * {@code System.exit} under valid arguments (and must run pre-flight argument/path validation beforehand — e.g.
 * {@code ProcessMinecraftJar} calls {@code System.exit} only on invalid CLI arguments). Tools that spawn non-daemon
 * background threads are similarly unsuitable because {@link URLClassLoader#close()} runs when {@code main} returns;
 * the audited NeoForm tools and {@code LinkCheck} have been verified to leave zero non-daemon threads behind.
 *
 * <p>Tools that expose a stream-taking entry point ({@link #runWithStreams}) do not touch {@link System#out} or
 * {@link System#err} at all and return their exit code directly.
 */
final class InProcessJavaTool {

	/** Serializes global {@link System#out}/{@link System#err} redirection when {@link #runMain} runs. */
	private static final Object STDIO_LOCK = new Object();

	private InProcessJavaTool() {
	}

	/**
	 * Loads {@code jars} in an isolated {@link URLClassLoader} (parent = platform loader), redirects {@code System.out}
	 * and {@code System.err} line-by-line to {@code lineSink}, and invokes {@code mainClass.main(String[])}.
	 *
	 * @param jars        one or more fat/classpath jars (the first jar's manifest supplies {@code Main-Class} if
	 *                    {@code mainClass} is null)
	 * @param mainClass   fully qualified class name, or null to read {@code Main-Class} from {@code jars.get(0)}
	 * @param args        command-line arguments passed to {@code main}
	 * @param knownNoExit must be {@code true}, asserting the caller audited this tool not to call {@code System.exit}
	 *                    for these pre-validated arguments; {@code false} is refused immediately
	 * @param lineSink    receives each stdout/stderr line (and any exception/error stack trace)
	 * @throws IOException if {@code knownNoExit} is false, the tool cannot be loaded/linked, or {@code main} throws
	 */
	static void runMain(List<Path> jars, String mainClass, List<String> args, boolean knownNoExit,
			Consumer<String> lineSink) throws IOException {
		runMain(jars, mainClass, args, knownNoExit, null, lineSink);
	}

	/** Package-private overload carrying the artifact cache directory for actionable link-error diagnostics. */
	static void runMain(List<Path> jars, String mainClass, List<String> args, boolean knownNoExit,
			Path artifactsCacheHint, Consumer<String> lineSink) throws IOException {
		if (jars == null || jars.isEmpty()) {
			throw new IOException("in-process tool needs at least one jar");
		}
		String effectiveMain = mainClass != null && !mainClass.isBlank() ? mainClass : readMainClass(jars.get(0));
		if (!knownNoExit) {
			throw new IOException(InstallerText.inProcessToolExitNotAudited(effectiveMain));
		}
		URL[] urls = toUrls(jars);
		Consumer<String> safeSink = lineSink != null ? lineSink : line -> { };
		Object sinkLock = new Object();
		Consumer<String> syncedSink = line -> {
			synchronized (sinkLock) {
				safeSink.accept(line);
			}
		};

		synchronized (STDIO_LOCK) {
			Thread current = Thread.currentThread();
			ClassLoader prevCl = current.getContextClassLoader();
			PrintStream prevOut = System.out;
			PrintStream prevErr = System.err;
			LineSinkOutputStream outSink = new LineSinkOutputStream(syncedSink);
			LineSinkOutputStream errSink = new LineSinkOutputStream(syncedSink);
			PrintStream capturedOut = new PrintStream(outSink, true, StandardCharsets.UTF_8);
			PrintStream capturedErr = new PrintStream(errSink, true, StandardCharsets.UTF_8);

			try (URLClassLoader loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader())) {
				current.setContextClassLoader(loader);
				System.setOut(capturedOut);
				System.setErr(capturedErr);
				Class<?> cls = Class.forName(effectiveMain, true, loader);
				Method main = cls.getMethod("main", String[].class);
				main.invoke(null, (Object) args.toArray(new String[0]));
			} catch (InvocationTargetException e) {
				Throwable cause = e.getTargetException() != null ? e.getTargetException() : e;
				flushAll(capturedOut, outSink, capturedErr, errSink);
				logStackTrace(cause, syncedSink);
				throw new IOException(effectiveMain + " failed in-process: " + cause, cause);
			} catch (LinkageError e) {
				flushAll(capturedOut, outSink, capturedErr, errSink);
				logStackTrace(e, syncedSink);
				throw new IOException(InstallerText.inProcessToolLinkFailed(
						effectiveMain, artifactsCacheHint, e.toString()), e);
			} catch (ReflectiveOperationException e) {
				flushAll(capturedOut, outSink, capturedErr, errSink);
				logStackTrace(e, syncedSink);
				throw new IOException(InstallerText.inProcessToolLinkFailed(
						effectiveMain, artifactsCacheHint, e.toString()), e);
			} finally {
				flushAll(capturedOut, outSink, capturedErr, errSink);
				System.setOut(prevOut);
				System.setErr(prevErr);
				current.setContextClassLoader(prevCl);
			}
		}
	}

	/** Convenience overload for a single fat jar. */
	static void runMain(Path jar, String mainClass, List<String> args, boolean knownNoExit,
			Consumer<String> lineSink) throws IOException {
		runMain(List.of(jar), mainClass, args, knownNoExit, null, lineSink);
	}

	/**
	 * Invokes {@code public static int <methodName>(String[] args, PrintStream out, PrintStream err)} inside an isolated
	 * {@link URLClassLoader} without touching {@link System#out} or {@link System#err}.
	 *
	 * <p>Used for {@code net.forbric.kernel.linkcheck.LinkCheck#run(String[], PrintStream, PrintStream)}, which returns
	 * its exit code directly instead of calling {@code System.exit}. If the invoked method throws (or linking fails),
	 * its stack trace is written to {@code lineSink} and {@code 1} is returned, matching a child JVM exiting non-zero
	 * on an uncaught error.
	 */
	static int runWithStreams(Path jar, String className, String methodName, List<String> args,
			Consumer<String> lineSink) throws IOException {
		URL[] urls = toUrls(List.of(jar));
		Consumer<String> safeSink = lineSink != null ? lineSink : line -> { };
		Object sinkLock = new Object();
		Consumer<String> syncedSink = line -> {
			synchronized (sinkLock) {
				safeSink.accept(line);
			}
		};

		Thread current = Thread.currentThread();
		ClassLoader prevCl = current.getContextClassLoader();
		LineSinkOutputStream outSink = new LineSinkOutputStream(syncedSink);
		LineSinkOutputStream errSink = new LineSinkOutputStream(syncedSink);
		PrintStream capturedOut = new PrintStream(outSink, true, StandardCharsets.UTF_8);
		PrintStream capturedErr = new PrintStream(errSink, true, StandardCharsets.UTF_8);

		try (URLClassLoader loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader())) {
			current.setContextClassLoader(loader);
			Class<?> cls = Class.forName(className, true, loader);
			Method run = cls.getMethod(methodName, String[].class, PrintStream.class, PrintStream.class);
			Object result = run.invoke(null, args.toArray(new String[0]), capturedOut, capturedErr);
			if (!(result instanceof Integer code)) {
				throw new IOException(className + "." + methodName + " did not return int: " + result);
			}
			return code;
		} catch (InvocationTargetException e) {
			Throwable cause = e.getTargetException() != null ? e.getTargetException() : e;
			flushAll(capturedOut, outSink, capturedErr, errSink);
			logStackTrace(cause, syncedSink);
			return 1;
		} catch (LinkageError e) {
			flushAll(capturedOut, outSink, capturedErr, errSink);
			logStackTrace(e, syncedSink);
			return 1;
		} catch (ReflectiveOperationException e) {
			throw new IOException("cannot invoke " + className + "." + methodName + " in " + jar.getFileName()
					+ ": " + e, e);
		} finally {
			flushAll(capturedOut, outSink, capturedErr, errSink);
			current.setContextClassLoader(prevCl);
		}
	}

	/** Reads {@code Main-Class} from {@code jar}'s manifest. */
	static String readMainClass(Path jar) throws IOException {
		try (JarFile jf = new JarFile(jar.toFile())) {
			Manifest manifest = jf.getManifest();
			String main = manifest == null ? null : manifest.getMainAttributes().getValue("Main-Class");
			if (main == null || main.isBlank()) {
				throw new IOException(jar.getFileName() + " has no Main-Class in META-INF/MANIFEST.MF");
			}
			return main.trim();
		}
	}

	private static URL[] toUrls(List<Path> jars) throws IOException {
		URL[] urls = new URL[jars.size()];
		for (int i = 0; i < jars.size(); i++) {
			urls[i] = jars.get(i).toAbsolutePath().toUri().toURL();
		}
		return urls;
	}

	private static void flushAll(PrintStream out, LineSinkOutputStream outSink,
			PrintStream err, LineSinkOutputStream errSink) {
		out.flush();
		outSink.flushTrailing();
		err.flush();
		errSink.flushTrailing();
	}

	private static void logStackTrace(Throwable t, Consumer<String> sink) {
		StringWriter sw = new StringWriter();
		t.printStackTrace(new PrintWriter(sw));
		for (String line : sw.toString().split("\\R")) {
			sink.accept(line);
		}
	}

	/**
	 * Line-buffered {@link OutputStream} that decodes UTF-8 (replacing malformed byte sequences rather than throwing)
	 * and delivers each line to a sink; {@link #flushTrailing()} emits any final line that lacked a trailing newline.
	 */
	private static final class LineSinkOutputStream extends OutputStream {
		private final Consumer<String> sink;
		private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(256);

		LineSinkOutputStream(Consumer<String> sink) {
			this.sink = sink;
		}

		@Override
		public synchronized void write(int b) {
			if (b == '\n') {
				emitLine();
			} else {
				buffer.write(b);
			}
		}

		@Override
		public synchronized void write(byte[] b, int off, int len) {
			int start = off;
			int end = off + len;
			for (int i = off; i < end; i++) {
				if (b[i] == '\n') {
					if (i > start) buffer.write(b, start, i - start);
					emitLine();
					start = i + 1;
				}
			}
			if (start < end) buffer.write(b, start, end - start);
		}

		synchronized void flushTrailing() {
			if (buffer.size() > 0) emitLine();
		}

		private void emitLine() {
			byte[] bytes = buffer.toByteArray();
			buffer.reset();
			int length = bytes.length;
			if (length > 0 && bytes[length - 1] == '\r') length--;
			sink.accept(new String(bytes, 0, length, StandardCharsets.UTF_8));
		}
	}
}
