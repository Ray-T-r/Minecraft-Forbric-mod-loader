package net.forbric.kernel.mixin.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.mixin.MixinAtWidenedCall;

/**
 * A {@code @WrapOperation} of a construction the surviving carrier widened, through the real weave, against the same guest
 * woven into the body it was written for.
 *
 * <p>The guest (unrelated names) wraps vanilla's short {@code OutlineState(BlockPos, boolean, VoxelShape)}, changes the
 * position it is handed, and puts a highlight read off the {@code @Local} block state on what was built. The carrier's
 * body makes both of the method's constructions in widened forms — the short one and vanilla's long
 * {@code (…, VoxelShape collision)} one, each with the carrier's list of custom renderers appended — and the owner still
 * declares both vanilla forms. By prefix alone both widened forms are the short one widened; the owner's declarations say
 * the long widened form is the long vanilla one's.
 * <ul>
 *   <li>native — the wrap runs once, on the plain outline: its position moved up, its highlight set;</li>
 *   <li>merged — the wrap moves to the short widened construction: the same outline, the same position and highlight, and
 *       the renderers the carrier appended still reach the state;</li>
 *   <li>merged with {@code -Dforbric.mixinAtWidenWrap=off} (the control) — the wrap names a construction the body never
 *       makes: it never runs, and both the fit check and the final audit name it.</li>
 * </ul>
 */
class WidenedConstructionWrapWeaveTest {
	private static final Path SOURCES = Path.of("src/test/resources/weave/widenedwrap");
	private static final Path NATIVE = Path.of("src/test/resources/weave/widenedwrap-native");
	private static final String CONFIG = "widenedwrap.mixins.json";
	private static final String MOD = "outlinekit";
	private static final String EXTRACTOR = "net/minecraft/client/renderer/OutlineExtractor";
	private static final String RUNTIME = "net/forbric/kernel/runtime/KernelWrapOperations";

	private static final String NATIVE_ANSWER = WeaveHarnessMain.DONE
			+ " plain=[pos=(1,3,3) shape=cube collision=cube renderers=[] highlight=stone]"
			+ " detailed=[pos=(4,5,6) shape=cube collision=slab renderers=[] highlight=none] wraps=1";
	private static final String WRAPPED = WeaveHarnessMain.DONE
			+ " plain=[pos=(1,3,3) shape=cube collision=cube renderers=[glow] highlight=stone]"
			+ " detailed=[pos=(4,5,6) shape=cube collision=slab renderers=[glow] highlight=none] wraps=1";
	private static final String UNWRAPPED = WeaveHarnessMain.DONE
			+ " plain=[pos=(1,2,3) shape=cube collision=cube renderers=[glow] highlight=none]"
			+ " detailed=[pos=(4,5,6) shape=cube collision=slab renderers=[glow] highlight=none] wraps=0";
	private static final String MOVED_LOG = "OutlineExtractorMixin: outlinekit$extractOutline wraps NEW net.minecraft.client.renderer"
			+ ".state.OutlineState(Lnet/minecraft/core/BlockPos;ZLnet/minecraft/world/phys/shapes/VoxelShape;Ljava/util/List;)";
	private static final String FIT_MISS = "OutlineState: handler wraps a 3-arg constructor";

	@TempDir static Path work;
	private static Path merged;
	private static WeaveHarness.Result nativeRun, wrapped, off;

	@BeforeAll static void weave() throws Exception {
		List<Path> shared = List.of(
				SOURCES.resolve("net/minecraft/core/BlockPos.java"),
				SOURCES.resolve("net/minecraft/world/phys/shapes/VoxelShape.java"),
				SOURCES.resolve("net/minecraft/world/level/block/state/BlockState.java"),
				SOURCES.resolve("net/minecraft/client/renderer/state/OutlineState.java"),
				SOURCES.resolve("fixture/outlinekit/Probe.java"),
				SOURCES.resolve("fixture/outlinekit/mixin/OutlineExtractorMixin.java"),
				// The wrap hands the handler KernelWrapOperations' Operation, which ForbricClassLoader must define from a jar it
				// owns; as in MixinWrapOperationShimWeaveTest, the production source is compiled into the fixture.
				Path.of("src/runtime/java/net/forbric/kernel/runtime/KernelWrapOperations.java"));
		// -g: the guest's @Local(ordinal = 0) reads the block state off the table a release build of the game carries.
		Path nativeFixture = WeaveHarness.fixture(work, "widenedwrap-native", with(shared,
				NATIVE.resolve("net/minecraft/client/renderer/OutlineExtractor.java")), Map.of(CONFIG, SOURCES.resolve(CONFIG)), List.of("-g"));
		merged = WeaveHarness.fixture(work, "widenedwrap", with(shared, SOURCES.resolve("net/minecraft/client/renderer/OutlineExtractor.java")),
				Map.of(CONFIG, SOURCES.resolve(CONFIG)), List.of("-g"));
		nativeRun = run("native", nativeFixture, Map.of());
		wrapped = run("wrapped", merged, Map.of());
		off = run("wrap-off", merged, Map.of(MixinAtWidenedCall.WRAP_PROPERTY, "off"));
	}

	private static List<Path> with(List<Path> shared, Path extra) {
		List<Path> all = new ArrayList<>(shared);
		all.add(extra);
		return all;
	}

	@Test void natively_theWrapRunsOnThePlainOutline() {
		assertTrue(nativeRun.printed(NATIVE_ANSWER), nativeRun.describe());
		assertEquals(List.of(), ours(nativeRun), nativeRun.describe());
	}

	@Test void merged_theWrapMovesToTheShortWidenedConstructionAndTheAppendedRenderersStillArrive() throws Exception {
		assertTrue(wrapped.printed(WRAPPED), wrapped.describe());
		assertTrue(wrapped.printed(MOVED_LOG), wrapped.describe());
		assertEquals(List.of(), ours(wrapped), wrapped.describe());
		assertTrue(callsAnywhere(wrapped, RUNTIME, "reordered"), "no reordered Operation in the woven extractor — " + wrapped.describe());
		assertTrue(WeaveHarness.hasMergedMethod(wrapped.defined(EXTRACTOR)), wrapped.describe());
		WeaveHarness.assertWovenAndVerified(wrapped, EXTRACTOR, merged);
	}

	@Test void switchedOff_theWrapIsUnboundAndNamed() throws Exception {
		assertTrue(off.printed(UNWRAPPED), off.describe());
		assertFalse(off.printed(MOVED_LOG), off.describe());
		assertEquals(1, unbound(off).size(), "findings: " + off.findings() + "\n" + off.describe());
		assertEquals(1, fitMisses(off).size(), "findings: " + off.findings() + "\n" + off.describe());
		assertFalse(callsAnywhere(off, RUNTIME, "reordered"), off.describe());
		WeaveHarness.assertWovenAndVerified(off, EXTRACTOR, merged);
	}

	/** The two merged runs must be told apart by the very predicates the tests use on them. */
	@Test void theControlFlipsEveryWrapAssertion() throws Exception {
		assertTrue(wrapHolds(wrapped) && !wrapHolds(off), "wrap predicate does not separate the runs");
		assertTrue(offHolds(off) && !offHolds(wrapped), "control predicate does not separate the runs");
	}

	private static boolean wrapHolds(WeaveHarness.Result run) throws Exception {
		return run.printed(WRAPPED) && run.printed(MOVED_LOG) && ours(run).isEmpty() && callsAnywhere(run, RUNTIME, "reordered");
	}

	private static boolean offHolds(WeaveHarness.Result run) throws Exception {
		return run.printed(UNWRAPPED) && !run.printed(MOVED_LOG) && unbound(run).size() == 1 && fitMisses(run).size() == 1
				&& !callsAnywhere(run, RUNTIME, "reordered");
	}

	private static boolean callsAnywhere(WeaveHarness.Result run, String owner, String name) throws Exception {
		ClassNode node = new ClassNode();
		new ClassReader(run.defined(EXTRACTOR)).accept(node, 0);
		for (MethodNode method : node.methods) {
			for (var insn : method.instructions) {
				if (insn instanceof MethodInsnNode call && call.owner.equals(owner) && call.name.equals(name)) return true;
			}
		}
		return false;
	}

	private static List<WeaveHarness.Finding> ours(WeaveHarness.Result run) {
		return run.findings().stream().filter(f -> f.modId().equals(MOD)).toList();
	}

	/** The final audit's row for the handler: required, and not settled either way (no RESOLVED). */
	private static List<WeaveHarness.Finding> unbound(WeaveHarness.Result run) {
		return ours(run).stream().filter(f -> f.id().startsWith("mixin-injector:") && f.id().contains("#outlinekit$extractOutline(")
				&& f.required() && !"RESOLVED".equals(f.confidence())).toList();
	}

	private static List<WeaveHarness.Finding> fitMisses(WeaveHarness.Result run) {
		return ours(run).stream().filter(f -> f.id().startsWith("mixin:") && f.detail().contains(FIT_MISS)).toList();
	}

	private static WeaveHarness.Result run(String label, Path fixture, Map<String, String> properties) throws Exception {
		return WeaveHarness.run(work, label, fixture, CONFIG, MOD, Ecosystem.FABRIC, EnvType.CLIENT,
				"fixture.outlinekit.Probe", "probe", properties);
	}
}
