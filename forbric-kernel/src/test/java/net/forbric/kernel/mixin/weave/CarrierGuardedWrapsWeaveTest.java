/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;

/**
 * {@code CarrierGuardedPoints}'s guarded-wrap support through the real Mixin + MixinExtras weave, on classes that share
 * no name with any game, loader or mod.
 */
class CarrierGuardedWrapsWeaveTest {
	private static final Path SOURCES = Path.of("src/test/resources/weave/carrierguardwrap");
	private static final String CONFIG = "carrierguardwrap.mixins.json";
	private static final String TARGET = "org/meadow/rest/Camp";

	@TempDir static Path work;
	private static Path fixture;
	private static WeaveHarness.Result adapted, off, natively;

	@BeforeAll static void weave() throws Exception {
		List<Path> sources;
		try (Stream<Path> walk = Files.walk(SOURCES)) {
			sources = walk.filter(p -> p.toString().endsWith(".java") && !SOURCES.relativize(p).startsWith("native")).sorted().toList();
		}
		List<Path> nativeSources = new ArrayList<>(sources);
		nativeSources.remove(SOURCES.resolve("org/meadow/rest/Camp.java"));
		nativeSources.add(SOURCES.resolve("native/org/meadow/rest/Camp.java"));
		Path nativeFixture = WeaveHarness.fixture(work, "native", nativeSources, Map.of(CONFIG, SOURCES.resolve(CONFIG)), List.of("-g"));
		fixture = NativeWeaveReferences.with(work, WeaveHarness.fixture(work, "carrierguardwrap", sources, Map.of(CONFIG, SOURCES.resolve(CONFIG)), List.of("-g")),
				NativeWeaveReferences.classes(nativeFixture));
		adapted = run(fixture, "adapted", Map.of());
		off = run(fixture, "off", Map.of("forbric.carrierGuardedWraps", "off"));
		natively = run(nativeFixture, "native", Map.of());
	}

	@Test void theGuardedWrapRunsForFacinglessSpotsJustAsNatively() throws Exception {
		assertEquals(summary(natively), summary(adapted), adapted.describe() + "\n" + natively.describe());
		assertEquals("bed=SLEPT:FLIP_NORTH/1/NORTH | veto=VETO/1/null | day=DAY_PROBLEM:EAST/1/null", summary(adapted));
		assertTrue(adapted.printed("[Forbric/Mixin] io.sky.hammock.mixin.CampMixin.hammock$wrapFacing:"), adapted.describe());
		WeaveHarness.assertWovenAndVerified(adapted, TARGET, fixture);
	}

	@Test void switchedOffTheCarrierGuardSkipsTheWrap() {
		assertEquals("bed=SLEPT:FLIP_NORTH/1/NORTH | veto=OK/0/UNSET | day=OK/0/UNSET", summary(off));
	}

	private static String summary(WeaveHarness.Result run) {
		for (String line : run.output().split("\n")) {
			int at = line.indexOf("[GuardedWrap] ");
			if (at >= 0) return line.substring(at + "[GuardedWrap] ".length()).trim();
		}
		return "<none>";
	}

	private static WeaveHarness.Result run(Path fixture, String label, Map<String, String> properties) throws Exception {
		return WeaveHarness.run(work, label, fixture, CONFIG, "hammock", Ecosystem.FABRIC, EnvType.SERVER,
				"io.sky.hammock.Probe", "probe", properties);
	}
}
