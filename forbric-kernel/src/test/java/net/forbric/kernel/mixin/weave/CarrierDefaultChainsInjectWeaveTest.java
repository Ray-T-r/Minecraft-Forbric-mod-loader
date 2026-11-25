/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.mixin.CarrierDefaultChains;

/**
 * {@code CarrierDefaultChains}' {@code @Inject} path through the real Mixin weave, on classes that share no name with any game,
 * loader or mod.
 *
 * <p>{@code org.quarry.yard.Pick.breakAt}, as the guest's loader has it, places the slurry's stone itself; as merged, the
 * carrier fires an event of its own first (one more local in front of the ones the guest captures) and hands the placement
 * to the stone's {@code onBroken}: an interface default that asks the stone's kind, through a private accessor and a trivial
 * one, whose own default places on a remote ground and, otherwise, asks the ground to clear the spot, which places in turn —
 * the placement on two exclusive branches, one of them a level deeper. The guest {@code io.chisel.split} injects before the
 * placement: in a break, cancellable and capturing the ground, the old stone and its kind the old way; in a chip, whose
 * placement's answer is dropped, reading the kind and the ground with MixinExtras. Moved, each runs once, right before the
 * placement, with the values it is handed natively, and a cancel returns before anything is placed; a carrier mod's kind
 * that overrides {@code onBroken}, or ground that overrides {@code clear}, keeps its override and the guest does not run for
 * it. The guest's redirect of the same placement in a tap, whose chain reaches it on two branches, is not moved. Switched
 * off, neither injector runs.
 */
class CarrierDefaultChainsInjectWeaveTest {
	private static final Path SOURCES = Path.of("src/test/resources/weave/carrierchaininject");
	private static final String CONFIG = "chainhook.mixins.json";
	private static final String MOD = "chisel";
	private static final String TARGET = "org/quarry/yard/Pick";
	/** The new handler asks the kernel's game-side KernelDispatch, which ForbricClassLoader defines from a jar it owns. */
	private static final Path DISPATCH = Path.of("src/runtime/java/net/forbric/kernel/runtime/KernelDispatch.java");

	@TempDir static Path work;
	private static Path fixture;
	private static WeaveHarness.Result moved, off, natively;

	@BeforeAll static void weave() throws Exception {
		List<Path> sources;
		try (Stream<Path> walk = Files.walk(SOURCES)) {
			sources = new ArrayList<>(walk.filter(p -> p.toString().endsWith(".java") && !SOURCES.relativize(p).startsWith("native")).sorted().toList());
		}
		sources.add(DISPATCH);
		List<Path> nativeSources = new ArrayList<>(sources);
		nativeSources.remove(SOURCES.resolve("org/quarry/yard/Pick.java"));
		nativeSources.add(SOURCES.resolve("native/org/quarry/yard/Pick.java"));
		Path nativeFixture = WeaveHarness.fixture(work, "native", nativeSources, Map.of(CONFIG, SOURCES.resolve(CONFIG)), List.of("-g"));
		fixture = NativeWeaveReferences.with(work, WeaveHarness.fixture(work, "chainhook", sources, Map.of(CONFIG, SOURCES.resolve(CONFIG)), List.of("-g")),
				NativeWeaveReferences.classes(nativeFixture));
		moved = run(fixture, "moved", Map.of());
		off = run(fixture, "off", Map.of(CarrierDefaultChains.PROPERTY, "off"));
		natively = run(nativeFixture, "native", Map.of());
	}

	/** On a remote ground the carrier places as vanilla does: the moved injectors run once, right before it, as natively. */
	@Test void theMovedInjectorsRunOnceRightBeforeThePlacementWithTheNativeValues() throws Exception {
		assertEquals("split granite of stone(granite) on remote at a, place a stone(air) flags 11, crumble granite at a, got true",
				steps(natively).get("remote plain"), natively.describe());
		assertEquals("chip flint on remote at f, place f stone(air) flags 11, crumble flint at f", steps(natively).get("chip remote"), natively.describe());
		for (String scenario : List.of("remote plain", "chip remote"))
			assertEquals(steps(natively).get(scenario), steps(moved).get(scenario), scenario + "\n" + moved.describe() + "\n" + natively.describe());
		assertTrue(losses(moved).stream().noneMatch(f -> f.id().contains("chisel$split") || f.id().contains("chisel$chip")), moved.findings().toString());
		WeaveHarness.assertWovenAndVerified(moved, TARGET, fixture);
	}

	/** A cancel returns the callback's answer before the carrier's call: nothing placed, nothing crumbled, as natively. */
	@Test void aCancelReturnsBeforeAnythingIsPlaced() {
		assertEquals("split basalt of stone(basalt) on remote at keep, got true", steps(natively).get("remote keep"), natively.describe());
		assertEquals(steps(natively).get("remote keep"), steps(moved).get("remote keep"), moved.describe());
	}

	/** On the branch that places through the ground's own clear, a level deeper, the injectors still run once, before it. */
	@Test void theBranchThroughADeeperLevelRunsTheInjectorsOnce() {
		assertEquals("split slate of stone(slate) on local at b, place b stone(air) flags 3, crumble slate at b, got true",
				steps(moved).get("local plain"), moved.describe());
	}

	/** A receiver that overrides the carrier's method, at either level, gets its override, and the guest does not run for it. */
	@Test void aCarrierModsOverrideKeepsItsOwnWayWithoutTheGuest() {
		assertEquals("hard holds at c, got false", steps(moved).get("remote hard"), moved.describe());
		assertEquals("logged clear d, place d stone(air) flags 3, crumble chalk at d, got true", steps(moved).get("logged local"), moved.describe());
		assertEquals("hard holds at g, crumble hard at g", steps(moved).get("chip hard"), moved.describe());
	}

	@Test void eachMoveIsLoggedWithTheCarriersCall() {
		assertTrue(moved.printed("[Forbric/Mixin] io.chisel.split.mixin.PickMixin.chisel$split: org.quarry.yard.Ground.place is no longer called in org.quarry.yard.Pick.breakAt;"
				+ " the carrier calls org.quarry.yard.Stone.onBroken there, whose inherited implementation makes that call (through org.quarry.yard.Kind.onBroken,"
				+ " then directly or through org.quarry.yard.Ground.clear)"), moved.describe());
		assertTrue(moved.printed("[Forbric/Mixin] io.chisel.split.mixin.PickMixin.chisel$chip: org.quarry.yard.Ground.place is no longer called in org.quarry.yard.Pick.chip;"),
				moved.describe());
	}

	/** The preflight judges the mixin as the adapter hands it to Mixin: the moved injectors' anchors resolve, the redirect's does not. */
	@Test void thePreflightJudgesTheMovedInjectorsAsBound() {
		assertFalse(moved.printed("org.quarry.yard.Ground.place in Pick.breakAt"), moved.describe());
		assertFalse(moved.printed("org.quarry.yard.Ground.place in Pick.chip"), moved.describe());
		assertTrue(moved.printed("org.quarry.yard.Ground.place in Pick.tap"), moved.describe());
		assertTrue(off.printed("org.quarry.yard.Ground.place in Pick.breakAt"), off.describe());
	}

	/** The relaxed rule is the injector's alone: a redirect of the same placement, reached on two branches, stays as compiled. */
	@Test void aRedirectWhoseChainBranchesIsNotMoved() {
		assertFalse(moved.printed("PickMixin.chisel$tap: org.quarry.yard.Ground.place is no longer called"), moved.describe());
		assertEquals("place e stone(air) flags 11, got true", steps(moved).get("tap"), moved.describe());
		assertTrue(losses(moved).stream().anyMatch(f -> f.id().contains("chisel$tap")), moved.findings().toString());
	}

	@Test void switchedOffNoInjectorRunsWhereTheCarrierRoutesTheCall() {
		for (var entry : steps(off).entrySet()) assertFalse(entry.getValue().contains("split ") || entry.getValue().contains("chip "), entry.getKey() + " " + off.describe());
		assertTrue(losses(off).stream().anyMatch(f -> f.id().contains("chisel$split")), off.findings().toString());
		assertTrue(losses(off).stream().anyMatch(f -> f.id().contains("chisel$chip")), off.findings().toString());
	}

	@Test void theControlFlipsTheMainAssertion() {
		assertNotEquals(steps(natively).get("remote plain"), steps(off).get("remote plain"), "the native oracle must tell the runs apart");
		assertEquals(steps(natively).get("remote plain"), steps(moved).get("remote plain"));
	}

	private static List<WeaveHarness.Finding> losses(WeaveHarness.Result run) {
		return run.findings().stream().filter(f -> f.id().startsWith("mixin-injector:") && f.modId().equals(MOD) && f.required()).toList();
	}

	/** Scenario → its steps. */
	private static Map<String, String> steps(WeaveHarness.Result run) {
		String line = run.output().lines().filter(l -> l.startsWith(WeaveHarnessMain.DONE + " ")).findFirst().orElse("");
		Map<String, String> out = new LinkedHashMap<>();
		for (String entry : line.substring(Math.min(line.length(), WeaveHarnessMain.DONE.length() + 1)).split(" \\| ")) {
			int colon = entry.indexOf(": ");
			if (colon >= 0) out.put(entry.substring(0, colon), entry.substring(colon + 2));
		}
		return out;
	}

	private static WeaveHarness.Result run(Path fixture, String label, Map<String, String> properties) throws Exception {
		return WeaveHarness.run(work, label, fixture, CONFIG, MOD, Ecosystem.FABRIC, EnvType.SERVER, "fixture.chainhook.Probe", "probe", properties);
	}
}
