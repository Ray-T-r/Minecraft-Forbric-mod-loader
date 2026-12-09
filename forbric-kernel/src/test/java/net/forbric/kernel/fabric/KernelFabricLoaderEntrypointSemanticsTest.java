/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.ModInitializer;
import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;

/**
 * Covers Fabric Loader's per-requested-type entrypoint caching and visible reporting when a lifecycle entrypoint
 * declaration does not match its expected type.
 */
@ResourceLock("KernelFabricEcosystem")
class KernelFabricLoaderEntrypointSemanticsTest {
	@TempDir
	Path dir;

	private KernelFabricLoader loader;

	@FunctionalInterface
	public interface HookA {
		void run();
	}

	public interface InterfaceA {
		String tag();
	}

	public interface InterfaceB {
		String tag();
	}

	public static final class Hooks {
		static final AtomicInteger RUNS = new AtomicInteger();

		public static void run() {
			RUNS.incrementAndGet();
		}
	}

	public static final class DualEntry implements InterfaceA, InterfaceB {
		static final AtomicInteger CONSTRUCTS = new AtomicInteger();
		private final int id = CONSTRUCTS.incrementAndGet();

		@Override
		public String tag() {
			return "dual#" + id;
		}
	}

	public static final class NotAModInitializer {
		public void hello() {
		}
	}

	@BeforeEach
	void setUp() {
		KernelFabricLoader.resetForTests();
		CompatibilityFindings.reset();
		Hooks.RUNS.set(0);
		DualEntry.CONSTRUCTS.set(0);
		loader = KernelFabricLoader.create(EnvType.CLIENT, dir, dir.resolve("config"), new String[0], "26.2");
		loader.setGameLoader(getClass().getClassLoader());
	}

	@AfterEach
	void tearDown() {
		KernelFabricLoader.resetForTests();
		CompatibilityFindings.reset();
	}

	@Test
	void methodReferenceEntrypointCanBeQueriedThroughTwoDifferentFunctionalInterfaces() {
		register("hookmod", "{\"k\":[\"" + Hooks.class.getName() + "::run\"]}");
		loader.freeze();

		List<Runnable> runnables = loader.getEntrypoints("k", Runnable.class);
		assertEquals(1, runnables.size());
		runnables.getFirst().run();

		List<HookA> hooks = loader.getEntrypoints("k", HookA.class);
		assertEquals(1, hooks.size());
		hooks.getFirst().run();

		assertEquals(2, Hooks.RUNS.get());
		assertSame(runnables.getFirst(), loader.getEntrypoints("k", Runnable.class).getFirst(),
				"same type stays cached");
		assertSame(hooks.getFirst(), loader.getEntrypoints("k", HookA.class).getFirst(),
				"second type is cached independently");
	}

	@Test
	void classImplementingTwoInterfacesIsConstructedPerRequestedTypeAsInFabricLoader() {
		register("dualmod", "{\"dual\":[\"" + DualEntry.class.getName() + "\"]}");
		loader.freeze();

		InterfaceA a1 = loader.getEntrypoints("dual", InterfaceA.class).getFirst();
		InterfaceA a2 = loader.getEntrypoints("dual", InterfaceA.class).getFirst();
		assertSame(a1, a2);
		assertEquals(1, DualEntry.CONSTRUCTS.get());

		InterfaceB b1 = loader.getEntrypoints("dual", InterfaceB.class).getFirst();
		InterfaceB b2 = loader.getEntrypoints("dual", InterfaceB.class).getFirst();
		assertSame(b1, b2);
		assertNotSame(a1, b1, "Fabric Loader caches per (declaration, requested type)");
		assertEquals(2, DualEntry.CONSTRUCTS.get());
	}

	@Test
	void lifecycleKeyTypeMismatchLogsWarningAndRecordsSuspectedFinding() {
		String badClass = NotAModInitializer.class.getName();
		register("badmain", "{\"main\":[\"" + badClass + "\"]}");
		loader.freeze();

		ByteArrayOutputStream captured = new ByteArrayOutputStream();
		PrintStream prevOut = System.out;
		PrintStream prevErr = System.err;
		List<?> containers;
		try {
			PrintStream both = new PrintStream(captured, true, StandardCharsets.UTF_8);
			System.setOut(both);
			System.setErr(both);
			containers = loader.getEntrypointContainers("main", ModInitializer.class);
		} finally {
			System.setOut(prevOut);
			System.setErr(prevErr);
		}

		assertTrue(containers.isEmpty(), "mismatch stays leniently skipped for now");
		String log = captured.toString(StandardCharsets.UTF_8);
		assertTrue(log.contains("badmain") && log.contains("main") && log.contains(badClass)
				&& log.contains(ModInitializer.class.getName()), "expected WARN naming mod, key, decl, type:\n" + log);

		List<CompatibilityFinding> findings = CompatibilityFindings.all().stream()
				.filter(f -> "badmain".equals(f.modId()) && f.confidence() == CompatibilityFinding.Confidence.SUSPECTED)
				.toList();
		assertEquals(1, findings.size(), "expected one SUSPECTED finding: " + CompatibilityFindings.all());
		String detail = findings.getFirst().detail() + " " + findings.getFirst().evidence();
		assertTrue(detail.contains("main") && detail.contains(badClass) && detail.contains(ModInitializer.class.getName()),
				"finding must name key, declaration, expected type: " + detail);
	}

	private void register(String id, String entrypointsJson) {
		String json = "{\"schemaVersion\":1,\"id\":\"" + id + "\",\"version\":\"1.0.0\",\"entrypoints\":"
				+ entrypointsJson + "}";
		KernelModMetadata meta = FabricModMetadataParser.read(new StringReader(json));
		loader.register(new KernelModContainer(meta, dir.resolve(id + ".jar"), null));
	}
}
