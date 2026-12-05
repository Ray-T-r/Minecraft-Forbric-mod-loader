package net.forbric.kernel.mixin.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.transform.VanillaEarlyReturns;

/**
 * A TAIL on a method the recompiler turned inside out, through the real weave.
 *
 * <p>The target is a stand-in {@code com.mojang.blaze3d.platform.VideoMode} whose {@code equals} has the shape NeoForge's
 * base has: {@code if (this == o) return true; if (o != null && same class) { return <fields equal>; } return false;} — the
 * guard's {@code false} is the LAST return, so Mixin's TAIL lands on the path vanilla returns early from, and never after the
 * comparison. The shipped {@code vanilla-early-returns.txt} row moves the tail onto the comparison's return. Runs, all
 * through the real Mixin, differing only in owner and switch:
 * <ul>
 *   <li>fabric — the handler sees the two comparisons (equal, different), as on vanilla;</li>
 *   <li>fabric-off — {@code -Dforbric.vanillaEarlyReturns=off}: the base's shape, which is what every build before this one
 *       wove — the handler sees only the guard's two calls (null, another class), and never a comparison;</li>
 *   <li>neoforge — the same restored body, but a NeoForge mod was compiled against the folded one, where TAIL was the
 *       guard's return: MixinNativeTail names that return, and its handler sees the guard's calls, as on its own loader.</li>
 * </ul>
 */
class MixinInvertedTailWeaveTest {
	private static final Path SOURCES = Path.of("src/test/resources/weave/invertedtail");
	private static final String CONFIG = "invertedtail.mixins.json";
	private static final String TARGET = "com/mojang/blaze3d/platform/VideoMode";
	private static final String HANDLER = "invertedtail$afterTheComparison";
	private static final String ANSWERS = WeaveHarnessMain.DONE + " null=false string=false same=true differs=false";
	private static final String SAW_COMPARISONS = ANSWERS + " tail saw [VideoMode=true, VideoMode=false]";
	private static final String SAW_GUARD = ANSWERS + " tail saw [null=false, String=false]";
	private static final String REWRITTEN = "fixture.invertedtail.mixin.VideoModeMixin#" + HANDLER
			+ ": its TAIL still runs at the return the folded body ended with";

	@TempDir static Path work;
	private static Path fixture;
	private static final Map<String, WeaveHarness.Result> RUNS = new LinkedHashMap<>();

	@BeforeAll static void weaveEveryOwner() throws Exception {
		fixture = WeaveHarness.fixture(work, "invertedtail", List.of(
				SOURCES.resolve("com/mojang/blaze3d/platform/VideoMode.java"),
				SOURCES.resolve("fixture/invertedtail/Probe.java"),
				SOURCES.resolve("fixture/invertedtail/Seen.java"),
				SOURCES.resolve("fixture/invertedtail/mixin/VideoModeMixin.java")),
				Map.of(CONFIG, SOURCES.resolve(CONFIG)));
		RUNS.put("fabric", run("fabric", Ecosystem.FABRIC, "on"));
		RUNS.put("fabric-off", run("fabric-off", Ecosystem.FABRIC, "off"));
		RUNS.put("neoforge", run("neoforge", Ecosystem.NEOFORGE, "on"));
	}

	@Test void aFabricTailRunsAfterTheComparisonAsOnVanilla() throws Exception {
		WeaveHarness.Result fabric = RUNS.get("fabric");
		assertTrue(fabric.printed(SAW_COMPARISONS), "the TAIL handler is not after the comparison — " + fabric.describe());
		assertEquals(1, handlerCalls(fabric), fabric.describe());
		assertTrue(lastReturnIsHandled(fabric), "the handler is not woven before the last return — " + fabric.describe());
		assertFalse(fabric.printed("its TAIL still runs at"), fabric.describe());
		assertEquals(List.of(), losses(fabric), fabric.describe());
		WeaveHarness.assertWovenAndVerified(fabric, TARGET, fixture);
	}

	@Test void switchedOffTheTailIsTheGuardsAndTheHandlerNeverSeesAComparison() throws Exception {
		WeaveHarness.Result off = RUNS.get("fabric-off");
		assertTrue(off.printed(SAW_GUARD), "the base's shape, as woven before: " + off.describe());
		assertEquals(1, handlerCalls(off), off.describe());
		assertEquals(List.of(), losses(off), off.describe());
		WeaveHarness.assertWovenAndVerified(off, TARGET, fixture);
	}

	@Test void aNeoForgeTailStaysOnTheGuardsReturnItsOwnLoaderEndedWith() throws Exception {
		WeaveHarness.Result neo = RUNS.get("neoforge");
		assertTrue(neo.printed(SAW_GUARD), "the NeoForge TAIL left the return its folded body ended with — " + neo.describe());
		assertTrue(neo.printed(REWRITTEN), neo.describe());
		assertEquals(1, handlerCalls(neo), neo.describe());
		assertFalse(lastReturnIsHandled(neo), "a NeoForge TAIL was woven at the moved tail — " + neo.describe());
		assertEquals(List.of(), losses(neo), neo.describe());
		WeaveHarness.assertWovenAndVerified(neo, TARGET, fixture);
	}

	/** Each run's predicate must fail on the others, or the runs are not told apart by what this test asserts. */
	@Test void everyRunIsToldApartByItsOwnPredicate() throws Exception {
		WeaveHarness.Result fabric = RUNS.get("fabric"), off = RUNS.get("fabric-off"), neo = RUNS.get("neoforge");
		assertTrue(fabricHolds(fabric) && !fabricHolds(off) && !fabricHolds(neo), "fabric predicate");
		assertTrue(offHolds(off) && !offHolds(fabric) && !offHolds(neo), "control predicate");
		assertTrue(neoHolds(neo) && !neoHolds(fabric) && !neoHolds(off), "neoforge predicate");
	}

	private static boolean fabricHolds(WeaveHarness.Result run) throws Exception {
		return run.printed(SAW_COMPARISONS) && lastReturnIsHandled(run) && !run.printed(REWRITTEN);
	}

	private static boolean offHolds(WeaveHarness.Result run) throws Exception {
		return run.printed(SAW_GUARD) && lastReturnIsHandled(run) && !run.printed(REWRITTEN);
	}

	private static boolean neoHolds(WeaveHarness.Result run) throws Exception {
		return run.printed(SAW_GUARD) && !lastReturnIsHandled(run) && run.printed(REWRITTEN);
	}

	private static WeaveHarness.Result run(String label, Ecosystem owner, String earlyReturns) throws Exception {
		return WeaveHarness.run(work, label, fixture, List.of(new WeaveHarness.Config(CONFIG, "invertedtail", owner)),
				List.of(VanillaEarlyReturns.class), EnvType.CLIENT, "fixture.invertedtail.Probe", "probe",
				Map.of("forbric.vanillaEarlyReturns", earlyReturns));
	}

	/** Calls from the woven equals into the merged TAIL handler. */
	private static long handlerCalls(WeaveHarness.Result run) throws Exception {
		long n = 0;
		for (AbstractInsnNode insn : equalsOf(run).instructions) if (isHandlerCall(insn)) n++;
		return n;
	}

	/** Whether the handler call is in the run that ends with equals' last return. */
	private static boolean lastReturnIsHandled(WeaveHarness.Result run) throws Exception {
		MethodNode equals = equalsOf(run);
		AbstractInsnNode last = equals.instructions.getLast();
		while (last != null && last.getOpcode() != Opcodes.IRETURN) last = last.getPrevious();
		for (AbstractInsnNode insn = last; insn != null; insn = insn.getPrevious()) {
			if (isHandlerCall(insn)) return true;
			int op = insn.getOpcode();
			if (insn != last && (op == Opcodes.IRETURN || op == Opcodes.GOTO || op == Opcodes.ATHROW)) return false;
		}
		return false;
	}

	private static boolean isHandlerCall(AbstractInsnNode insn) {
		return insn instanceof MethodInsnNode call && call.owner.equals(TARGET) && call.name.endsWith(HANDLER);
	}

	private static MethodNode equalsOf(WeaveHarness.Result run) throws Exception {
		ClassNode woven = new ClassNode();
		new ClassReader(run.defined(TARGET)).accept(woven, 0);
		return woven.methods.stream().filter(m -> m.name.equals("equals")).findFirst().orElseThrow();
	}

	private static List<WeaveHarness.Finding> losses(WeaveHarness.Result run) {
		return run.findings().stream().filter(f -> f.id().startsWith("mixin-injector:") && f.confirmedRequired()).toList();
	}
}
