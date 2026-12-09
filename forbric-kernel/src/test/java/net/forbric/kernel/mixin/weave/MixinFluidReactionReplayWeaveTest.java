package net.forbric.kernel.mixin.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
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

/**
 * A Fabric mod's handler INSIDE vanilla's {@code LiquidBlock.shouldSpreadLiquid} — at its first {@code setBlockAndUpdate},
 * with the method's locals captured — through the real weave, beside another Fabric mod's cancellable HEAD hook, and the
 * same two guests on the liquid block their own loader has, as the oracle.
 *
 * <p>NeoForge's liquid block asks {@code shouldSpreadLiquid} on placement, where both bind as compiled, but its neighbour
 * change asks NeoForge's fluid interaction registry instead. The captured locals exist only inside vanilla's method, so no
 * handler moved to the registry question can be handed them: on a neighbour change only vanilla's method itself, asked
 * again, runs the handler as it was written. Lava over gold beside water must become crying obsidian there, as it does
 * natively, not the registry's obsidian.
 *
 * <p>For every case the run's trail, with NeoForge's registry question taken out, is the native run's in the same config
 * order, the method is entered exactly once per update (two mixins wrap the registry question, one asks), and the registry
 * is asked on a neighbour change exactly where the native method let the fluid tick, never on a placement.
 */
class MixinFluidReactionReplayWeaveTest {
	private static final Path SOURCES = Path.of("src/test/resources/weave/fluidreplay");
	private static final String GLOW_CONFIG = "glow.mixins.json";
	private static final String SLUICE_CONFIG = "sluice.mixins.json";
	private static final String TARGET = "net/minecraft/world/level/block/LiquidBlock";
	private static final String REPLAY = "forbric.fluidReactionNeighbourChange.replay";
	private static final String NEIGHBOUR = "forbric.fluidReactionNeighbourChange";
	private static final String CELL = "@0,64,0";

	@TempDir static Path work;
	private static Path genuine, natives;
	private static WeaveHarness.Result glowFirst, sluiceFirst, nativeGlowFirst, nativeSluiceFirst, arms, off;

	@BeforeAll static void weaveAll() throws Exception {
		List<Path> sources;
		try (Stream<Path> walk = Files.walk(SOURCES)) {
			sources = walk.filter(p -> p.toString().endsWith(".java") && !SOURCES.relativize(p).startsWith("native")).sorted().toList();
		}
		assertEquals(19, sources.size(), "the fixture's sources changed; update this test with it: " + sources);
		Map<String, Path> configs = Map.of(GLOW_CONFIG, SOURCES.resolve(GLOW_CONFIG), SLUICE_CONFIG, SOURCES.resolve(SLUICE_CONFIG));
		List<Path> nativeSources = new ArrayList<>(sources);
		nativeSources.remove(SOURCES.resolve("net/minecraft/world/level/block/LiquidBlock.java"));
		nativeSources.remove(SOURCES.resolve("net/neoforged/neoforge/fluids/FluidInteractionRegistry.java"));
		nativeSources.remove(SOURCES.resolve("net/neoforged/neoforge/event/EventHooks.java"));
		nativeSources.add(SOURCES.resolve("native/net/minecraft/world/level/block/LiquidBlock.java"));
		// The game jar keeps its LocalVariableTable, and the captured handler is written against vanilla's locals.
		natives = WeaveHarness.fixture(work, "fluidreplay-native", nativeSources, configs, List.of("-g"));
		// The wrap calls the kernel's game-side KernelFluidReplay, which ForbricClassLoader must define from a jar it
		// owns; a fresh clone has no compiled runtime source set, so the production source is compiled in here.
		List<Path> genuineSources = new ArrayList<>(sources);
		genuineSources.add(Path.of("src/runtime/java/net/forbric/kernel/runtime/KernelFluidReplay.java"));
		genuine = NativeWeaveReferences.with(work, WeaveHarness.fixture(work, "fluidreplay", genuineSources, configs, List.of("-g")),
				NativeWeaveReferences.classes(natives));
		var glow = new WeaveHarness.Config(GLOW_CONFIG, "glow", Ecosystem.FABRIC);
		var sluice = new WeaveHarness.Config(SLUICE_CONFIG, "sluice", Ecosystem.FABRIC);
		glowFirst = run(genuine, "glow-first", List.of(glow, sluice), Map.of());
		sluiceFirst = run(genuine, "sluice-first", List.of(sluice, glow), Map.of());
		nativeGlowFirst = run(natives, "native-glow-first", List.of(glow, sluice), Map.of());
		nativeSluiceFirst = run(natives, "native-sluice-first", List.of(sluice, glow), Map.of());
		arms = run(genuine, "replay-off", List.of(glow, sluice), Map.of(REPLAY, "off"));
		off = run(genuine, "neighbour-off", List.of(glow, sluice), Map.of(NEIGHBOUR, "off"));
	}

	@Test void theOracleRunsTheCapturedHandlerOnANeighbourChange() {
		for (WeaveHarness.Result oracle : List.of(nativeGlowFirst, nativeSluiceFirst)) {
			assertEquals("neighbor gold: head" + CELL + ", glow obsidian" + CELL + ", set crying_obsidian" + CELL + "; block=crying_obsidian",
					update(oracle, "neighbor gold"), oracle.describe());
			assertEquals("neighbor sponge: head" + CELL + "; block=lava", update(oracle, "neighbor sponge"), oracle.describe());
		}
	}

	@Test void glowFirstEachUpdateIsTheNativeOneWithTheRegistrysQuestionAdded() throws Exception {
		assertTrue(matchesNative(glowFirst, nativeGlowFirst), glowFirst.describe() + "\nnative " + trail(nativeGlowFirst));
		WeaveHarness.assertWovenAndVerified(glowFirst, TARGET, genuine);
	}

	@Test void sluiceFirstEachUpdateIsTheNativeOneWithTheRegistrysQuestionAdded() throws Exception {
		assertTrue(matchesNative(sluiceFirst, nativeSluiceFirst), sluiceFirst.describe() + "\nnative " + trail(nativeSluiceFirst));
		WeaveHarness.assertWovenAndVerified(sluiceFirst, TARGET, genuine);
	}

	/** Lava over gold beside water, whose neighbour changed: the captured handler's crying obsidian, not the registry's obsidian. */
	@Test void theCapturedHandlerRunsOnANeighbourChange() {
		for (WeaveHarness.Result run : List.of(glowFirst, sluiceFirst)) {
			assertEquals("neighbor gold: head" + CELL + ", glow obsidian" + CELL + ", set crying_obsidian" + CELL + "; block=crying_obsidian",
					update(run, "neighbor gold"), run.describe());
		}
	}

	/**
	 * The per-handler wraps ({@code -Dforbric.fluidReactionNeighbourChange.replay=off}) still serve the HEAD hook, but no
	 * wrap of the registry question can hand the captured handler vanilla's locals: on a neighbour change it never runs and
	 * the registry makes obsidian (firing NeoForge's FluidPlaceBlockEvent).
	 */
	@Test void withoutTheReplayTheCapturedHandlerRunsOnPlacementAlone() throws Exception {
		assertEquals("neighbor gold: head" + CELL + ", registry" + CELL + ", fluidPlaceEvent obsidian" + CELL + ", set obsidian" + CELL + ", event1501" + CELL + "; block=obsidian",
				update(arms, "neighbor gold"), arms.describe());
		assertEquals("neighbor sponge: head" + CELL + "; block=lava", update(arms, "neighbor sponge"), arms.describe());
		assertTrue(update(arms, "place gold").endsWith("block=crying_obsidian"), arms.describe());
		WeaveHarness.assertWovenAndVerified(arms, TARGET, genuine);
	}

	/** With the neighbour-change wraps off neither hook runs on a neighbour change: the registry alone decides. */
	@Test void switchedOffNeitherHookRunsOnANeighbourChange() throws Exception {
		assertEquals("neighbor gold: registry" + CELL + ", fluidPlaceEvent obsidian" + CELL + ", set obsidian" + CELL + ", event1501" + CELL + "; block=obsidian",
				update(off, "neighbor gold"), off.describe());
		assertEquals("neighbor sponge: registry" + CELL + ", fluidPlaceEvent obsidian" + CELL + ", set obsidian" + CELL + ", event1501" + CELL + "; block=obsidian",
				update(off, "neighbor sponge"), off.describe());
		assertTrue(update(off, "place gold").endsWith("block=crying_obsidian"), off.describe());
		assertFalse(calls(woven(off), "shouldSpreadLiquid", false), off.describe());
		WeaveHarness.assertWovenAndVerified(off, TARGET, genuine);
	}

	/**
	 * Replayed vanilla reactions must still fire NeoForge's {@code BlockEvent.FluidPlaceBlockEvent} once on a neighbour
	 * change (matching the registry path) and on placement too; a cancelled capture reaction or vetoed/open cell fires none.
	 */
	@Test void replayedVanillaReactionsStillFireFluidPlaceBlockEventOnce() {
		for (WeaveHarness.Result run : List.of(glowFirst, sluiceFirst)) {
			assertEquals(1, count(update(run, "neighbor stone"), "fluidPlaceEvent obsidian" + CELL), run.describe());
			assertEquals(1, count(update(run, "place stone"), "fluidPlaceEvent obsidian" + CELL), run.describe());
			assertEquals(0, count(update(run, "neighbor gold"), "fluidPlaceEvent"), run.describe());
			assertEquals(0, count(update(run, "place gold"), "fluidPlaceEvent"), run.describe());
			assertEquals(0, count(update(run, "neighbor open"), "fluidPlaceEvent"), run.describe());
			assertEquals(0, count(update(run, "neighbor sponge"), "fluidPlaceEvent"), run.describe());
		}
		assertEquals(1, count(update(arms, "neighbor stone"), "fluidPlaceEvent obsidian" + CELL), arms.describe());
		assertEquals(1, count(update(off, "neighbor stone"), "fluidPlaceEvent obsidian" + CELL), off.describe());
	}

	/** A NeoForge FluidPlaceBlockEvent listener that changes the resulting state takes effect on both paths. */
	@Test void fluidPlaceBlockEventListenerCanOverrideResultingBlockState() throws Exception {
		var glow = new WeaveHarness.Config(GLOW_CONFIG, "glow", Ecosystem.FABRIC);
		var sluice = new WeaveHarness.Config(SLUICE_CONFIG, "sluice", Ecosystem.FABRIC);
		WeaveHarness.Result overridden = WeaveHarness.run(work, "event-override", genuine, List.of(glow, sluice), List.of(),
				EnvType.SERVER, "fixture.fluidreplay.Probe", "probeEventOverride", Map.of());
		assertEquals("place override: head" + CELL + ", glow obsidian" + CELL + ", fluidPlaceEvent obsidian" + CELL + ", set basalt" + CELL + ", event1501" + CELL + "; block=basalt",
				update(overridden, "place override"), overridden.describe());
		assertEquals("neighbor override: head" + CELL + ", glow obsidian" + CELL + ", fluidPlaceEvent obsidian" + CELL + ", set basalt" + CELL + ", event1501" + CELL + "; block=basalt",
				update(overridden, "neighbor override"), overridden.describe());
	}

	@Test void theControlsFlipTheNeighbourChange() throws Exception {
		assertTrue(matchesNative(glowFirst, nativeGlowFirst) && !matchesNative(arms, nativeGlowFirst) && !matchesNative(off, nativeGlowFirst),
				"the replay predicate does not separate the runs");
	}

	/**
	 * Every update of {@code run} is {@code oracle}'s with NeoForge's registry question taken out; that question stands, on
	 * a neighbour change, exactly where the native method let the fluid tick, and never on a placement; the method is
	 * entered once per update; vanilla's method is asked again from a wrap merged into the block, not from neighborChanged.
	 */
	private static boolean matchesNative(WeaveHarness.Result run, WeaveHarness.Result oracle) throws Exception {
		String[] updates = trail(run).split(" \\| "), nativeUpdates = trail(oracle).split(" \\| ");
		if (updates.length != 6 || nativeUpdates.length != 6) return false;
		for (int i = 0; i < updates.length; i++) {
			if (!withoutCarrierHooks(updates[i]).equals(nativeUpdates[i])) return false;
			boolean asked = updates[i].contains("registry" + CELL), ticked = nativeUpdates[i].contains("tick" + CELL);
			if (updates[i].startsWith("neighbor") ? asked != ticked : asked) return false;
			if (count(updates[i], "head" + CELL) != 1) return false;
		}
		return calls(woven(run), "shouldSpreadLiquid", true) && !run.printed("Method overwrite conflict");
	}

	private static int count(String text, String part) {
		int n = 0;
		for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + 1)) n++;
		return n;
	}

	/** One update's trail without NeoForge's registry question and FluidPlaceBlockEvent hook. */
	private static String withoutCarrierHooks(String update) {
		int colon = update.indexOf(": "), semicolon = update.lastIndexOf("; ");
		String steps = Arrays.stream(update.substring(colon + 2, semicolon).split(", "))
				.filter(step -> !step.equals("registry" + CELL) && !step.startsWith("fluidPlaceEvent "))
				.collect(Collectors.joining(", "));
		return update.substring(0, colon + 2) + (steps.isEmpty() ? "-" : steps) + update.substring(semicolon);
	}

	private static String update(WeaveHarness.Result run, String name) {
		return Arrays.stream(trail(run).split(" \\| ")).filter(update -> update.startsWith(name + ":")).findFirst().orElse("");
	}

	private static String trail(WeaveHarness.Result run) {
		return run.output().lines().filter(line -> line.startsWith(WeaveHarnessMain.DONE + " ")).map(line -> line.substring(WeaveHarnessMain.DONE.length() + 1))
				.findFirst().orElse("");
	}

	/**
	 * Whether a method of the woven block other than {@code onPlace} and {@code shouldSpreadLiquid} itself calls vanilla's
	 * {@code shouldSpreadLiquid} ({@code expected}: and neighborChanged does not, it still asks the registry).
	 */
	private static boolean calls(ClassNode node, String callee, boolean expected) {
		boolean elsewhere = false, fromNeighbourChange = false;
		for (MethodNode m : node.methods) {
			if (m.name.equals("onPlace") || m.name.equals(callee)) continue;
			for (var insn : m.instructions) if (insn instanceof MethodInsnNode call && call.owner.equals(TARGET) && call.name.equals(callee)) {
				if (m.name.equals("neighborChanged")) fromNeighbourChange = true;
				else elsewhere = true;
			}
		}
		return expected ? elsewhere && !fromNeighbourChange : elsewhere;
	}

	private static ClassNode woven(WeaveHarness.Result run) throws Exception {
		ClassNode node = new ClassNode();
		new ClassReader(run.defined(TARGET)).accept(node, 0);
		return node;
	}

	private static WeaveHarness.Result run(Path fixture, String label, List<WeaveHarness.Config> configs, Map<String, String> properties)
			throws Exception {
		return WeaveHarness.run(work, label, fixture, configs, List.of(), EnvType.SERVER, "fixture.fluidreplay.Probe", "probe", properties);
	}
}
