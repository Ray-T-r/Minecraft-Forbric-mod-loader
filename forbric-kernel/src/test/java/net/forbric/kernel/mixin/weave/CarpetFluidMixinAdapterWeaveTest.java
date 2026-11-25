package net.forbric.kernel.mixin.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.mixin.MixinFluidReactionAdapter;

/**
 * MixinFluidReactionAdapter through the real weave: Carpet's renewable-blackstone rule, a TAIL hook on vanilla's
 * {@code shouldSpreadLiquid}, on NeoForge's liquid block, whose placement calls that method and whose neighbour change
 * asks NeoForge's interaction registry instead.
 *
 * <p>The probe places lava under blue ice, changes a neighbour of lava under blue ice, places lava in the open, and
 * changes a neighbour of lava under blue ice in a cell the registry handles (an interaction only NeoForge's registry has,
 * such as a NeoForge mod's). Restored, the rule runs on placement as compiled and on a neighbour change from vanilla's
 * method, asked again ahead of the registry (the replay): the first two cells turn to blackstone and fizz instead of
 * ticking, the open cell ticks, and in the registry's cell the rule runs first too, as it does on placement, where this
 * base never asks the registry; the registry is asked only where vanilla's method lets the fluid spread. With
 * {@code -Dforbric.fluidReactionNeighbourChange.replay=off} a copy of the rule runs where the registry answers "not
 * handled" instead, and the registry's cell is left to the registry. With
 * {@code -Dforbric.fluidReactionNeighbourChange=off} the rule runs on placement alone: the changed cell stays lava and ticks.
 */
class CarpetFluidMixinAdapterWeaveTest {
	private static final Path SOURCES = Path.of("src/test/resources/weave/carpetfluid");
	private static final String CONFIG = "carpetfluid.mixins.json";
	private static final String MOD = "carpet";
	private static final String LIQUID = "net/minecraft/world/level/block/LiquidBlock";
	private static final String CONVERTED = WeaveHarnessMain.DONE + " placed=blackstone changed=blackstone open=air handled=air"
			+ " events=[fizz@0,64,0, fizz@10,64,0, tick@20,64,0]";
	private static final String REPLAYED = WeaveHarnessMain.DONE + " placed=blackstone changed=blackstone open=air handled=blackstone"
			+ " events=[fizz@0,64,0, fizz@10,64,0, tick@20,64,0, fizz@30,64,0]";
	private static final String PLACEMENT_ONLY = WeaveHarnessMain.DONE + " placed=blackstone changed=air open=air handled=air"
			+ " events=[fizz@0,64,0, tick@10,64,0, tick@20,64,0]";
	private static final String RESTORED = "[Forbric/Mixin] fluid reaction callbacks now follow the native interaction sites";

	@TempDir static Path work;
	private static Path fixture;
	private static WeaveHarness.Result restored, arms, off;

	@BeforeAll static void weaveBothWays() throws Exception {
		List<Path> sources;
		try (Stream<Path> walk = Files.walk(SOURCES)) {
			sources = walk.filter(p -> p.toString().endsWith(".java")).sorted().toList();
		}
		assertEquals(15, sources.size(), "the fixture's sources changed; update this test with it: " + sources);
		// The replay calls the kernel's game-side KernelFluidReplay, which ForbricClassLoader must define from a jar it owns;
		// a fresh clone has no compiled runtime source set, so the production source is compiled in here.
		List<Path> withRuntime = new java.util.ArrayList<>(sources);
		withRuntime.add(Path.of("src/runtime/java/net/forbric/kernel/runtime/KernelFluidReplay.java"));
		fixture = WeaveHarness.fixture(work, "carpetfluid", withRuntime, Map.of(CONFIG, SOURCES.resolve(CONFIG)));
		restored = run("restored", Map.of());
		arms = run("replay-off", Map.of(MixinFluidReactionAdapter.REPLAY_PROPERTY, "off"));
		off = run("neighbour-off", Map.of(MixinFluidReactionAdapter.NEIGHBOUR_PROPERTY, "off"));
	}

	@Test void lavaUnderBlueIceTurnsToBlackstoneOnANeighbourChangeAsOnPlacement() throws Exception {
		assertTrue(restored.printed(REPLAYED), restored.describe());
		assertTrue(restored.printed(RESTORED), restored.describe());
		assertEquals(List.of(), unsettled(restored), restored.findings() + "\n" + restored.describe());
		// The neighbour change's registry question is wrapped; placement keeps the hook where vanilla's method binds it.
		assertEquals(List.of("neighborChanged"), wrapped(restored, "forbric$neighbourFluidReplay"), restored.describe());
		assertEquals(List.of(), wrapped(restored, "forbric$neighbourFluidReaction"), restored.describe());
		assertTrue(hooked(restored, "shouldSpreadLiquid"), restored.describe());
		WeaveHarness.assertWovenAndVerified(restored, LIQUID, fixture);
	}

	/** The per-handler TAIL wrap (the replay off): the rule runs where the registry answers "not handled". */
	@Test void withoutTheReplayTheRuleRunsWhereTheRegistryLeavesTheCell() throws Exception {
		assertTrue(arms.printed(CONVERTED), arms.describe());
		assertTrue(arms.printed(RESTORED), arms.describe());
		assertEquals(List.of(), unsettled(arms), arms.findings() + "\n" + arms.describe());
		assertEquals(List.of("neighborChanged"), wrapped(arms, "forbric$neighbourFluidReaction"), arms.describe());
		assertTrue(hooked(arms, "shouldSpreadLiquid"), arms.describe());
		WeaveHarness.assertWovenAndVerified(arms, LIQUID, fixture);
	}

	@Test void switchedOffTheRuleRunsOnPlacementAloneAndTheChangedCellTicks() throws Exception {
		assertTrue(off.printed(PLACEMENT_ONLY), off.describe());
		assertFalse(off.printed(RESTORED), off.describe());
		assertEquals(List.of(), unsettled(off), off.findings() + "\n" + off.describe());
		assertEquals(List.of(), wrapped(off, "forbric$neighbourFluid"), off.describe());
		assertTrue(hooked(off, "shouldSpreadLiquid"), off.describe());
		WeaveHarness.assertWovenAndVerified(off, LIQUID, fixture);
	}

	/** The switch is the runs' only difference, so each run's predicate must reject the other. */
	@Test void theControlFlipsEveryFluidAssertion() throws Exception {
		assertTrue(replayedHolds(restored) && !replayedHolds(arms) && !replayedHolds(off), "the restored predicate does not separate the runs");
		assertTrue(convertedHolds(arms) && !convertedHolds(restored) && !convertedHolds(off), "the replay-off predicate does not separate the runs");
		assertTrue(placementOnlyHolds(off) && !placementOnlyHolds(restored) && !placementOnlyHolds(arms),
				"the control predicate does not separate the runs");
	}

	private static boolean replayedHolds(WeaveHarness.Result run) throws Exception {
		return run.printed(REPLAYED) && run.printed(RESTORED) && wrapped(run, "forbric$neighbourFluidReplay").equals(List.of("neighborChanged"));
	}

	private static boolean convertedHolds(WeaveHarness.Result run) throws Exception {
		return run.printed(CONVERTED) && run.printed(RESTORED) && wrapped(run, "forbric$neighbourFluidReaction").equals(List.of("neighborChanged"));
	}

	private static boolean placementOnlyHolds(WeaveHarness.Result run) throws Exception {
		return run.printed(PLACEMENT_ONLY) && !run.printed(RESTORED) && wrapped(run, "forbric$neighbourFluid").isEmpty();
	}

	/** The woven methods that no longer ask the registry themselves but hand the question to the merged wrap {@code wrap}. */
	private static List<String> wrapped(WeaveHarness.Result run, String wrap) throws Exception {
		return woven(run).methods.stream().filter(m -> calls(m, wrap)).map(m -> m.name).sorted().toList();
	}

	private static boolean hooked(WeaveHarness.Result run, String method) throws Exception {
		MethodNode body = woven(run).methods.stream().filter(m -> m.name.equals(method)).findFirst().orElseThrow();
		return calls(body, "receiveFluidToBlackstone");
	}

	private static boolean calls(MethodNode method, String handler) {
		for (var insn : method.instructions) {
			if (insn instanceof MethodInsnNode call && call.owner.equals(LIQUID) && call.name.contains(handler)) return true;
		}
		return false;
	}

	private static ClassNode woven(WeaveHarness.Result run) throws Exception {
		ClassNode node = new ClassNode();
		new ClassReader(run.defined(LIQUID)).accept(node, 0);
		return node;
	}

	/** The mod's required findings that the final class did not settle. */
	private static List<WeaveHarness.Finding> unsettled(WeaveHarness.Result run) {
		return run.findings().stream().filter(f -> f.modId().equals(MOD) && f.required() && !"RESOLVED".equals(f.confidence())).toList();
	}

	private static WeaveHarness.Result run(String label, Map<String, String> properties) throws Exception {
		return WeaveHarness.run(work, label, fixture, CONFIG, MOD, Ecosystem.FABRIC, EnvType.SERVER,
				"fixture.carpetfluid.Probe", "probe", properties);
	}
}
