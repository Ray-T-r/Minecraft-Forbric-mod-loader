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
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.mixin.MixinOverloadPin;

/**
 * Bare-name overload pinning for non-{@code @Inject} injectors and for {@code @Inject} handlers whose descriptors bind
 * the carrier's first-declared wrapper overload while their {@code @At} anchors live only in vanilla's overload declared
 * behind it.
 */
class MixinBareNameOverloadWeaveTest {
	private static final Path SOURCES = Path.of("src/test/resources/weave/barenameoverload");
	private static final String CONFIG = "barenameoverload.mixins.json";
	private static final String TARGET = "net/minecraft/fixture/overload/Beacon";
	private static final String CARRIER = "(Ljava/lang/String;Ljava/lang/String;I)Ljava/lang/String;";
	private static final String VANILLA = "(Ljava/lang/String;)Ljava/lang/String;";

	@TempDir static Path work;
	private static Path fixture;
	private static WeaveHarness.Result pinned, off;

	@BeforeAll static void weave() throws Exception {
		List<Path> sources;
		try (Stream<Path> walk = Files.walk(SOURCES)) {
			sources = new ArrayList<>(walk.filter(p -> p.toString().endsWith(".java") && !SOURCES.relativize(p).startsWith("native")).sorted().toList());
		}
		Path nativeFixture = WeaveHarness.fixture(work, "native",
				List.of(SOURCES.resolve("native/net/minecraft/fixture/overload/Beacon.java")), Map.of(), List.of("-g"));
		fixture = NativeWeaveReferences.with(work, WeaveHarness.fixture(work, "barenameoverload", sources, Map.of(CONFIG, SOURCES.resolve(CONFIG)), List.of("-g")),
				NativeWeaveReferences.classes(nativeFixture));
		pinned = run("pinned", Map.of());
		off = run("off", Map.of("forbric.mixinOverloadPin", "off"));
	}

	@Test void theFixtureDeclaresTheCarrierWrapperFirst() throws Exception {
		ClassNode node = new ClassNode();
		new ClassReader(off.defined(TARGET)).accept(node, 0);
		List<String> order = node.methods.stream().filter(m -> m.name.equals("signal")).map(m -> m.desc).toList();
		assertEquals(List.of(CARRIER, VANILLA), order);
	}

	@Test void wrapOperationModifyArgAndAnchorDependentInjectPinToVanillasOverload() throws Exception {
		assertEquals("lit:amber!+wrapped [carrier:amber:carrier:3, modifyArg:amber, inject, wrap:amber!, ping:amber!]",
				resultLine(pinned), pinned.describe());
		assertEquals(List.of(), pinned.findings(), "MixinFit and FinalMixinApplications must report zero findings: " + pinned.findings());
		assertTrue(pinned.printed("flare$wrapPing selects signal by name") && pinned.printed("pinned to signal" + VANILLA), pinned.describe());
		WeaveHarness.assertWovenAndVerified(pinned, TARGET, fixture);
	}

	@Test void switchedOffSpongeInjectorsMissVanillasAnchorAndMixinFitReportsPartial() {
		String line = resultLine(off);
		assertFalse(line.contains("modifyArg:"), off.describe());
		assertFalse(line.contains("inject"), off.describe());
		assertTrue(off.printed("applies only partially on this base"), off.describe());
		assertFalse(off.findings().isEmpty(), "unpinned injectors must report findings: " + off.findings());
	}

	private static String resultLine(WeaveHarness.Result run) {
		for (String line : run.output().split("\n")) {
			int at = line.indexOf("[BareOverload] ");
			if (at >= 0) return line.substring(at + "[BareOverload] ".length()).trim();
		}
		return "<none>";
	}

	private static WeaveHarness.Result run(String label, Map<String, String> properties) throws Exception {
		return WeaveHarness.run(work, label, fixture, CONFIG, "flare", Ecosystem.FABRIC, EnvType.SERVER,
				"io.wren.flare.Probe", "probe", properties);
	}
}
