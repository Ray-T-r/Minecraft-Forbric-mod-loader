package net.forbric.kernel.mixin.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.mixin.MixinAnonymousRetarget;

/**
 * {@code MixinAnonymousRetarget} through the real weave: a mixin aimed at a renumbered anonymous class lands on the
 * class that carries the body it was compiled against.
 *
 * <p>The fixture is laid out like the merged base for {@code BoundedFloatFunction}, one of the table's
 * single-home rows: vanilla's {@code $2} body is at {@code $1}, and {@code $2} is a different class with a method
 * of the same shape. The guest mixin targets {@code $2} with a RETURN {@code @Inject} and a {@code @ModifyArg} on
 * an INVOKE point that pins {@code $2} as the owner. With the stage on, both handlers run in {@code $1}; with
 * {@code -Dforbric.mixinAnonymousDrift=off} the RETURN handler binds cleanly to the unrelated {@code $2} — the
 * silent half of the bug — and the pinned point matches nothing, a confirmed loss.
 *
 * <p>The second fixture is laid out like the base for {@code ItemStack}, whose two codecs swapped numbers: both have one
 * method of the same name and descriptor, and only where each was written and what it captures tells them apart. A
 * mixin a Fabric mod compiled against vanilla's {@code $1} lands on {@code $2}, where that body is; one a NeoForge mod
 * compiled against this base's {@code $1} stays there, because on its own platform that number already is the class
 * it means.
 */
class MixinAnonymousRetargetWeaveTest {
	private static final Path SOURCES = Path.of("src/test/resources/weave/anonretarget");
	private static final String CONFIG = "anonretarget.mixins.json";
	private static final String MOD = "anonretarget";
	private static final String HOME = "net/minecraft/util/BoundedFloatFunction$1";
	private static final String HEIR = "net/minecraft/util/BoundedFloatFunction$2";
	private static final String MIXIN = "fixture.anonretarget.mixin.BoundedFloatFunctionMixin";

	@TempDir static Path work;
	private static Path fixture;
	private static WeaveHarness.Result moved;
	private static WeaveHarness.Result off;

	private static final Path SWAP_SOURCES = Path.of("src/test/resources/weave/anonswap");
	private static final String SWAP_VANILLA = "anonswap-vanilla.mixins.json";
	private static final String SWAP_NEOFORGE = "anonswap-neoforge.mixins.json";
	private static final String SWAP_MOD = "anonswap";
	private static final String WRAPPER = "net/minecraft/world/item/ItemStack$1";
	private static final String OPTIONAL = "net/minecraft/world/item/ItemStack$2";
	private static Path swapFixture;
	private static WeaveHarness.Result swapFabric;
	private static WeaveHarness.Result swapNeoForge;

	@BeforeAll static void weaveBoth() throws Exception {
		fixture = WeaveHarness.fixture(work, MOD, List.of(
				SOURCES.resolve("net/minecraft/util/BoundedFloatFunction.java"),
				SOURCES.resolve("fixture/anonretarget/Probe.java"),
				SOURCES.resolve("fixture/anonretarget/mixin/BoundedFloatFunctionMixin.java")),
				Map.of(CONFIG, SOURCES.resolve(CONFIG)));
		moved = run("moved", "on");
		off = run("off", "off");
		swapFixture = WeaveHarness.fixture(work, SWAP_MOD, List.of(
				SWAP_SOURCES.resolve("net/minecraft/world/item/ItemStack.java"),
				SWAP_SOURCES.resolve("fixture/anonswap/Probe.java"),
				SWAP_SOURCES.resolve("fixture/anonswap/mixin/OptionalCodecMixin.java"),
				SWAP_SOURCES.resolve("fixture/anonswap/mixin/WrapperCodecMixin.java")),
				Map.of(SWAP_VANILLA, SWAP_SOURCES.resolve(SWAP_VANILLA), SWAP_NEOFORGE, SWAP_SOURCES.resolve(SWAP_NEOFORGE)));
		swapFabric = WeaveHarness.run(work, "swap-fabric", swapFixture, SWAP_VANILLA, SWAP_MOD, Ecosystem.FABRIC,
				EnvType.SERVER, "fixture.anonswap.Probe", "run", Map.of());
		swapNeoForge = WeaveHarness.run(work, "swap-neoforge", swapFixture, SWAP_NEOFORGE, SWAP_MOD, Ecosystem.NEOFORGE,
				EnvType.SERVER, "fixture.anonswap.Probe", "run", Map.of());
	}

	/**
	 * The optional codec vanilla compiled at {@code $1} is at {@code $2} here. Moved there, the second call of the codec
	 * it captures exists for {@code ordinal = 1} to change, and both handlers run in the optional codec — which the
	 * wrapper also calls, so both paths see them, as they do on Fabric.
	 */
	@Test void aFabricMixinOnASwappedCodecLandsWhereVanillasBodyWent() throws Exception {
		assertTrue(swapFabric.printed(WeaveHarnessMain.DONE
				+ " wrapper(patch(item)+patch(x+guest-arg)+guest-return)|patch(item)+patch(x+guest-arg)+guest-return"),
				swapFabric.describe());
		assertEquals(List.of(), losses(swapFabric, SWAP_MOD), swapFabric.findings() + "\n" + swapFabric.describe());
		assertTrue(WeaveHarness.hasMergedMethod(swapFabric.defined(OPTIONAL)), "$2 was not woven — " + swapFabric.describe());
		assertFalse(WeaveHarness.hasMergedMethod(swapFabric.defined(WRAPPER)), "$1 was woven anyway — " + swapFabric.describe());
		WeaveHarness.assertWovenAndVerified(swapFabric, OPTIONAL, swapFixture);
	}

	/** A NeoForge mod's mixin was compiled against this base: its {@code $1} is the wrapper it means, and it stays there. */
	@Test void aNeoForgeMixinOnTheSameNumberKeepsTheClassItWasCompiledAgainst() throws Exception {
		assertTrue(swapNeoForge.printed(WeaveHarnessMain.DONE + " wrapper(patch(item)+patch(x))+neo-return|patch(item)+patch(x)"),
				swapNeoForge.describe());
		assertEquals(List.of(), losses(swapNeoForge, SWAP_MOD), swapNeoForge.findings() + "\n" + swapNeoForge.describe());
		assertTrue(WeaveHarness.hasMergedMethod(swapNeoForge.defined(WRAPPER)), "$1 was not woven — " + swapNeoForge.describe());
		assertFalse(WeaveHarness.hasMergedMethod(swapNeoForge.defined(OPTIONAL)), "$2 was woven anyway — " + swapNeoForge.describe());
	}

	@Test void theMixinLandsOnTheBodyItWasCompiledAgainst() throws Exception {
		// Both handlers ran in $1: the argument one only matches once the pinned owner was dropped as well.
		assertTrue(moved.printed(WeaveHarnessMain.DONE + " vanilla-body(x+guest-arg)+guest-return|heir-body(x)"),
				moved.describe());
		assertEquals(List.of(), losses(moved), moved.describe());
		assertFalse(drifted(moved), moved.findings().toString());
		assertEquals("RESOLVED", verdict(moved), moved.findings().toString());

		assertTrue(WeaveHarness.hasMergedMethod(moved.defined(HOME)), "$1 was not woven — " + moved.describe());
		assertFalse(WeaveHarness.hasMergedMethod(moved.defined(HEIR)), "$2 was woven anyway — " + moved.describe());
		WeaveHarness.assertWovenAndVerified(moved, HOME, fixture);
	}

	@Test void withTheSwitchOffTheMixinAppliesCleanlyToUnrelatedCode() throws Exception {
		assertTrue(off.printed(WeaveHarnessMain.DONE + " vanilla-body(x)|heir-body(x)+guest-return"), off.describe());
		List<WeaveHarness.Finding> losses = losses(off);
		assertEquals(1, losses.size(), off.findings() + "\n" + off.describe());
		assertTrue(losses.get(0).id().endsWith("#anonretarget$markArgument(Ljava/lang/String;)Ljava/lang/String;@"
				+ HEIR.replace('/', '.')), losses.get(0).toString());
		assertTrue(drifted(off), off.findings().toString());
		assertEquals("SUSPECTED", verdict(off), off.findings().toString());

		assertTrue(WeaveHarness.hasMergedMethod(off.defined(HEIR)), "$2 was not woven — " + off.describe());
		assertFalse(WeaveHarness.hasMergedMethod(off.defined(HOME)), "$1 was woven anyway — " + off.describe());
		WeaveHarness.assertWovenAndVerified(off, HEIR, fixture);
	}

	/** The run and its control must be told apart by the very predicates the test uses on them. */
	@Test void theControlFlipsEveryRetargetAssertion() throws Exception {
		assertTrue(movedHolds(moved) && !movedHolds(off), "the retarget predicate does not separate the runs");
		assertTrue(offHolds(off) && !offHolds(moved), "the control predicate does not separate the runs");
	}

	private static boolean movedHolds(WeaveHarness.Result run) throws Exception {
		return run.printed("vanilla-body(x+guest-arg)+guest-return|heir-body(x)") && losses(run).isEmpty()
				&& !drifted(run) && "RESOLVED".equals(verdict(run))
				&& WeaveHarness.hasMergedMethod(run.defined(HOME)) && !WeaveHarness.hasMergedMethod(run.defined(HEIR));
	}

	private static boolean offHolds(WeaveHarness.Result run) throws Exception {
		return run.printed("vanilla-body(x)|heir-body(x)+guest-return") && losses(run).size() == 1 && drifted(run)
				&& WeaveHarness.hasMergedMethod(run.defined(HEIR)) && !WeaveHarness.hasMergedMethod(run.defined(HOME));
	}

	private static WeaveHarness.Result run(String label, String stage) throws Exception {
		return WeaveHarness.run(work, label, fixture, CONFIG, MOD, Ecosystem.FABRIC, EnvType.SERVER,
				"fixture.anonretarget.Probe", "run", Map.of(MixinAnonymousRetarget.PROPERTY, stage));
	}

	private static List<WeaveHarness.Finding> losses(WeaveHarness.Result run) {
		return losses(run, MOD);
	}

	private static List<WeaveHarness.Finding> losses(WeaveHarness.Result run, String mod) {
		return run.findings().stream().filter(f -> f.id().startsWith("mixin-injector:") && f.modId().equals(mod)
				&& f.confirmedRequired()).toList();
	}

	/** Whether the preflight still saw the mixin aimed at a renumbered name. */
	private static boolean drifted(WeaveHarness.Result run) {
		return run.findings().stream().anyMatch(f -> f.id().equals("mixin-target-drift:" + CONFIG + ":" + MIXIN));
	}

	/** The mixin's own row after the runtime audit: RESOLVED once every injector it models is attached. */
	private static String verdict(WeaveHarness.Result run) {
		return run.findings().stream().filter(f -> f.id().equals("mixin:" + CONFIG + ":" + MIXIN))
				.map(WeaveHarness.Finding::confidence).findFirst().orElse("absent");
	}
}
