/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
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
import net.forbric.kernel.mixin.MergedBaseUncalledMethods;
import net.forbric.kernel.mixin.MixinSplitBodyEdges;
import net.forbric.kernel.transform.LambdaInvocationThunkInjector;

/**
 * {@code MixinSplitBodyEdges} on a body the carrier no longer calls at all, but registers as layers, through the real Mixin
 * weave, on classes that share no name with any game, loader or mod.
 *
 * <p>{@code org.quill.easel.Canvas}, as the guest's loader has it, {@code frame}s by priming, calling {@code paint} — a
 * sketch, {@code shade} (light, then dark), {@code caption}, a signature — and varnishing. As merged, nothing calls {@code
 * paint} (it is there whole, as a vanilla twin gives a body back): the carrier registers its work as layers, one after
 * another, between its own priming and varnishing layers — the sketch and the signature as methods of their own, {@code
 * shade}'s two pieces through lambdas that only forward to them ({@code shade} is left a dispatcher nothing runs), and the
 * caption through the overload the carrier widened {@code caption} into (the old signature is a stub). The guest {@code
 * io.wren.gesso} vetoes at the start of {@code paint}, logs at its end, and gates {@code shade}: a {@code @WrapMethod} that
 * calls the original unless the canvas is bare. A second guest config gates the whole of {@code paint} the same way.
 *
 * <p>Moved, each guest's log is the native one, call for call: the start once per frame before any of paint's work, the end
 * after all of it, a veto skipping every later layer of paint's work and its end but not the carrier's own layers, and each
 * gate skipping exactly what it wraps. {@code -Dforbric.splitBodyEdges.layers=off} leaves the edges of the registered body
 * where they were written (never heard); {@code -Dforbric.splitBodyEdges.wrapMethod=off} leaves the gates where they were
 * written (never heard); {@code -Dforbric.splitBodyEdges=off} leaves all of it.
 */
class MixinSplitBodyEdgesLayersWeaveTest {
	private static final Path SOURCES = Path.of("src/test/resources/weave/splitlayers");
	private static final String CONFIG = "splitlayers.mixins.json";
	private static final String GATE_CONFIG = "splitlayers-gate.mixins.json";
	private static final String TARGET = "org/quill/easel/Canvas";
	private static final String PAINT = TARGET + "#paint(Ljava/lang/String;Ljava/lang/String;)V";

	private static final String NATIVE_GUEST = "[prime:a, before:a, sketch:a, shade:a, light:a, dark:a, letter:a, sign:a!, after:a, varnish:a, "
			+ "prime:veto, before:veto, varnish:veto, "
			+ "prime:bare, before:bare, sketch:bare, shade:bare, letter:bare, sign:bare!, after:bare, varnish:bare, "
			+ "prime:b, before:b, sketch:b, shade:b, light:b, dark:b, letter:b, sign:b!, after:b, varnish:b]";
	private static final String UNHEARD = "[prime:a, sketch:a, light:a, dark:a, letter:a, sign:a!, varnish:a, "
			+ "prime:veto, sketch:veto, light:veto, dark:veto, letter:veto, sign:veto!, varnish:veto, "
			+ "prime:bare, sketch:bare, light:bare, dark:bare, letter:bare, sign:bare!, varnish:bare, "
			+ "prime:b, sketch:b, light:b, dark:b, letter:b, sign:b!, varnish:b]";
	/** Only the gate around {@code shade} moved (layers off): the start and end of paint are never heard. */
	private static final String GATE_ONLY = "[prime:a, sketch:a, shade:a, light:a, dark:a, letter:a, sign:a!, varnish:a, "
			+ "prime:veto, sketch:veto, shade:veto, light:veto, dark:veto, letter:veto, sign:veto!, varnish:veto, "
			+ "prime:bare, sketch:bare, shade:bare, letter:bare, sign:bare!, varnish:bare, "
			+ "prime:b, sketch:b, shade:b, light:b, dark:b, letter:b, sign:b!, varnish:b]";
	/** Only the edges moved (gates off): the gate around shade is never heard, so a bare canvas is shaded too. */
	private static final String EDGES_ONLY = "[prime:a, before:a, sketch:a, light:a, dark:a, letter:a, sign:a!, after:a, varnish:a, "
			+ "prime:veto, before:veto, varnish:veto, "
			+ "prime:bare, before:bare, sketch:bare, light:bare, dark:bare, letter:bare, sign:bare!, after:bare, varnish:bare, "
			+ "prime:b, before:b, sketch:b, light:b, dark:b, letter:b, sign:b!, after:b, varnish:b]";
	private static final String NATIVE_GATE = "[prime:a, gate:a, sketch:a, light:a, dark:a, letter:a, sign:a!, varnish:a, "
			+ "prime:veto, gate:veto, sketch:veto, light:veto, dark:veto, letter:veto, sign:veto!, varnish:veto, "
			+ "prime:bare, gate:bare, varnish:bare, "
			+ "prime:b, gate:b, sketch:b, light:b, dark:b, letter:b, sign:b!, varnish:b]";

	@TempDir static Path work;
	private static Path fixture;
	private static WeaveHarness.Result natively, moved, off, layersOff, wrapOff, gateNatively, gateMoved, gateLayersOff;

	@BeforeAll static void weave() throws Exception {
		List<Path> sources;
		try (Stream<Path> walk = Files.walk(SOURCES)) {
			sources = new ArrayList<>(walk.filter(p -> p.toString().endsWith(".java") && !SOURCES.relativize(p).startsWith("native")).sorted().toList());
		}
		// A gate calls the kernel's game-side KernelWrapOperations, which ForbricClassLoader must define from a jar it owns; the
		// harness owns only the fixture, and a fresh clone has no compiled runtime source set, so the production source is compiled in.
		sources.add(Path.of("src/runtime/java/net/forbric/kernel/runtime/KernelWrapOperations.java"));
		List<Path> nativeSources = new ArrayList<>(sources);
		nativeSources.remove(SOURCES.resolve("org/quill/easel/Canvas.java"));
		nativeSources.add(SOURCES.resolve("native/org/quill/easel/Canvas.java"));
		Map<String, Path> configs = Map.of(CONFIG, SOURCES.resolve(CONFIG), GATE_CONFIG, SOURCES.resolve(GATE_CONFIG));
		Path nativeFixture = WeaveHarness.fixture(work, "native", nativeSources, configs, List.of("-g"));
		Path merged = WeaveHarness.fixture(work, "splitlayers", sources, configs, List.of("-g"));
		fixture = NativeWeaveReferences.with(work, merged, NativeWeaveReferences.classes(nativeFixture));

		// The rows this stand-in game's own census would write: nothing calls paint, which the native frame calls; and
		// nothing that runs calls shade — only paint, itself never run, names it.
		Path uncalled = work.resolve("uncalled-extra.txt");
		Files.writeString(uncalled, PAINT + " | FABRIC | " + TARGET + "#frame(Ljava/lang/String;Ljava/lang/String;)V\n"
				+ TARGET + "#shade(Ljava/lang/String;)V | FABRIC | " + PAINT + " | " + PAINT + "\n");
		Map<String, String> tables = Map.of(MergedBaseUncalledMethods.EXTRA_PROPERTY, uncalled.toString());

		natively = run(nativeFixture, "native", CONFIG, Map.of());
		moved = run(fixture, "moved", CONFIG, tables);
		off = run(fixture, "off", CONFIG, with(tables, MixinSplitBodyEdges.PROPERTY, "off"));
		layersOff = run(fixture, "layers-off", CONFIG, with(tables, "forbric.splitBodyEdges.layers", "off"));
		wrapOff = run(fixture, "wrap-off", CONFIG, with(tables, "forbric.splitBodyEdges.wrapMethod", "off"));
		gateNatively = run(nativeFixture, "gate-native", GATE_CONFIG, Map.of());
		gateMoved = run(fixture, "gate-moved", GATE_CONFIG, tables);
		gateLayersOff = run(fixture, "gate-layers-off", GATE_CONFIG, with(tables, "forbric.splitBodyEdges.layers", "off"));
	}

	@Test void natively() throws Exception {
		assertEquals(NATIVE_GUEST, log(natively).toString(), natively.describe());
		assertEquals(NATIVE_GATE, log(gateNatively).toString(), gateNatively.describe());
	}

	/** The start, the end, the veto and the gate around shade as on the guest's own loader; the carrier's own layers untouched. */
	@Test void movedTheGuestHearsWhatItHearsNatively() throws Exception {
		assertEquals(NATIVE_GUEST, log(moved).toString(), moved.describe());
		assertTrue(moved.printed("gesso$before's start of org.quill.easel.Canvas.paint(Ljava/lang/String;Ljava/lang/String;)V moves to the start of sketch"),
				moved.describe());
		assertTrue(moved.printed("gesso$after's end of org.quill.easel.Canvas.paint(Ljava/lang/String;Ljava/lang/String;)V moves to the end of sign"),
				moved.describe());
		assertTrue(moved.printed("gesso$shade's gate around org.quill.easel.Canvas.shade(Ljava/lang/String;)V moves to the start of shadeLight"),
				moved.describe());
		assertFalse(moved.printed("never runs"), "every injector judged where it lands — " + moved.describe());
		ClassNode defined = new ClassNode();
		new ClassReader(moved.defined(TARGET)).accept(defined, 0);
		long thunks = defined.methods.stream().filter(m -> LambdaInvocationThunkInjector.isThunk(TARGET, m)).count();
		assertTrue(thunks > 0, "expected LambdaInvocationThunkInjector thunks on woven Canvas — " + moved.describe());
		WeaveHarness.assertWovenAndVerified(moved, TARGET, fixture);
	}

	/** A gate around the whole registered body: a bare canvas skips every layer of paint's work, and only those. */
	@Test void aGateAroundTheRegisteredBodySkipsExactlyItsLayers() throws Exception {
		assertEquals(NATIVE_GATE, log(gateMoved).toString(), gateMoved.describe());
		assertTrue(gateMoved.printed("gesso$gate's gate around org.quill.easel.Canvas.paint(Ljava/lang/String;Ljava/lang/String;)V moves to the start of sketch"),
				gateMoved.describe());
		assertFalse(gateMoved.printed("never runs"), "the gate judged where it lands — " + gateMoved.describe());
		WeaveHarness.assertWovenAndVerified(gateMoved, TARGET, fixture);
	}

	@Test void switchedOffTheGuestIsNeverHeard() throws Exception {
		assertEquals(UNHEARD, log(off).toString(), off.describe());
		assertFalse(off.printed("moves to the start of"), off.describe());
		WeaveHarness.assertWovenAndVerified(off, TARGET, fixture);
	}

	@Test void layersOffLeavesTheRegisteredBodysEdgesWhereTheyWereWritten() throws Exception {
		assertEquals(GATE_ONLY, log(layersOff).toString(), layersOff.describe());
		assertFalse(layersOff.printed("of org.quill.easel.Canvas.paint(Ljava/lang/String;Ljava/lang/String;)V moves to"), layersOff.describe());
		assertEquals("[prime:a, sketch:a, light:a, dark:a, letter:a, sign:a!, varnish:a, "
				+ "prime:veto, sketch:veto, light:veto, dark:veto, letter:veto, sign:veto!, varnish:veto, "
				+ "prime:bare, sketch:bare, light:bare, dark:bare, letter:bare, sign:bare!, varnish:bare, "
				+ "prime:b, sketch:b, light:b, dark:b, letter:b, sign:b!, varnish:b]", log(gateLayersOff).toString(), gateLayersOff.describe());
		WeaveHarness.assertWovenAndVerified(layersOff, TARGET, fixture);
	}

	@Test void wrapMethodOffLeavesTheGateWhereItWasWritten() throws Exception {
		assertEquals(EDGES_ONLY, log(wrapOff).toString(), wrapOff.describe());
		assertFalse(wrapOff.printed("gate around"), wrapOff.describe());
		WeaveHarness.assertWovenAndVerified(wrapOff, TARGET, fixture);
	}

	private static Map<String, String> with(Map<String, String> tables, String property, String value) {
		Map<String, String> properties = new HashMap<>(tables);
		properties.put(property, value);
		return properties;
	}

	private static WeaveHarness.Result run(Path fixture, String label, String config, Map<String, String> properties) throws Exception {
		return WeaveHarness.run(work, label, fixture, List.of(new WeaveHarness.Config(config, "gesso", Ecosystem.FABRIC)),
				List.of(LambdaInvocationThunkInjector.class), EnvType.CLIENT, "io.wren.gesso.Probe", "probe", properties);
	}

	private static List<String> log(WeaveHarness.Result run) {
		for (String line : run.output().split("\n")) {
			int at = line.indexOf("[SplitLayers] log=[");
			if (at < 0) continue;
			String body = line.substring(at + "[SplitLayers] log=[".length(), line.lastIndexOf(']'));
			return body.isEmpty() ? List.of() : List.of(body.split(", "));
		}
		throw new AssertionError("no log printed — " + run.describe());
	}
}
