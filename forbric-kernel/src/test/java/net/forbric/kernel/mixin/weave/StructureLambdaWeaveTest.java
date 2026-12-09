package net.forbric.kernel.mixin.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.mixin.MixinStructurePlacementAdapter;

/**
 * {@code MixinStructurePlacementAdapter}'s lambda move through the real weave: a Fabric mod's {@code @WrapOperation} inside
 * the lambda vanilla's {@code placeEntities} creates for each entity, selected by its bare name (which only the class the
 * mod was compiled against resolves), taking the lambda's own arguments — the rotation, mirror and finalize flag vanilla
 * captured — after its operation; plus a second mixin with a non-leading {@code @Inject(HEAD)} taking only
 * {@code CallbackInfo} and {@code @Local(argsOnly = true) Rotation}. The merged class has no such lambda:
 * {@code addEntitiesToWorld}'s takes the settings and reads the three off them. Moved, both run once per entity in the
 * live lambda and receive what the settings say ({@code CLOCKWISE_90}, {@code FRONT_BACK}, {@code true}) without any
 * apply error; the mixins are judged as the adapter will hand them to Mixin, so neither is left out before the adapter
 * sees it. Switched off, both bind nothing and are reported as losses.
 */
class StructureLambdaWeaveTest {
	private static final Path SOURCES = Path.of("src/test/resources/weave/structurelambda");
	private static final Path STAND_INS = Path.of("src/test/resources/weave/createstructure");
	private static final Path SHARED = Path.of("src/test/resources/weave/replacedcall");
	private static final String CONFIG = "structurelambda.mixins.json";
	private static final String MOD = "camp";

	private static final String ADAPTED = WeaveHarnessMain.DONE + " placed pig@CLOCKWISE_90/FRONT_BACK+final[seen CLOCKWISE_90,FRONT_BACK,true,pig], "
			+ "cow@CLOCKWISE_90/FRONT_BACK+final[seen CLOCKWISE_90,FRONT_BACK,true,cow] | head [CLOCKWISE_90, CLOCKWISE_90]";
	private static final String UNADAPTED = WeaveHarnessMain.DONE + " placed pig@CLOCKWISE_90/FRONT_BACK+final, cow@CLOCKWISE_90/FRONT_BACK+final | head []";

	@TempDir static Path work;
	private static Path fixture;
	private static WeaveHarness.Result adapted;
	private static WeaveHarness.Result off;

	@BeforeAll static void weave() throws Exception {
		String structure = "net/minecraft/world/level/levelgen/structure/templatesystem/";
		Path target = SOURCES.resolve(structure + "StructureTemplate.java");
		List<Path> shared = List.of(
				STAND_INS.resolve("net/minecraft/world/level/ServerLevelAccessor.java"),
				STAND_INS.resolve("net/minecraft/world/level/Level.java"),
				STAND_INS.resolve("net/minecraft/core/BlockPos.java"),
				STAND_INS.resolve("net/minecraft/util/RandomSource.java"),
				STAND_INS.resolve("net/minecraft/util/ProblemReporter.java"),
				SHARED.resolve("net/minecraft/world/level/block/Mirror.java"),
				SHARED.resolve("net/minecraft/world/level/block/Rotation.java"),
				SHARED.resolve("net/minecraft/world/level/levelgen/structure/BoundingBox.java"),
				SOURCES.resolve("net/minecraft/world/entity/EntityFinisher.java"),
				SOURCES.resolve(structure + "StructurePlaceSettings.java"),
				SOURCES.resolve("fixture/structurelambda/Probe.java"));
		List<Path> sources = new ArrayList<>(shared);
		sources.add(target);
		sources.add(SOURCES.resolve("org/example/camp/mixin/CampMixin.java"));
		sources.add(SOURCES.resolve("org/example/camp/mixin/CampHeadLocalMixin.java"));
		fixture = WeaveHarness.fixture(work, "structurelambda", sources, Map.of(CONFIG, SOURCES.resolve(CONFIG)));
		// The class the mod was compiled against: vanilla's placeInWorld calls placeEntities, whose lambda captures the values.
		List<Path> originals = new ArrayList<>(shared);
		originals.add(SOURCES.resolve("native/StructureTemplate.java"));
		Path original = WeaveHarness.fixture(work, "original", originals, Map.of());
		fixture = NativeWeaveReferences.with(work, fixture, NativeWeaveReferences.classes(original));
		adapted = WeaveHarness.run(work, "adapted", fixture, CONFIG, MOD, Ecosystem.FABRIC, EnvType.SERVER, "fixture.structurelambda.Probe", "probe", Map.of());
		off = WeaveHarness.run(work, "lambdas-off", fixture, CONFIG, MOD, Ecosystem.FABRIC, EnvType.SERVER, "fixture.structurelambda.Probe", "probe",
				Map.of(MixinStructurePlacementAdapter.LAMBDAS_PROPERTY, "off"));
	}

	@Test void theWrapRunsOnceForEachEntityInTheLiveLambdaHandedWhatTheSettingsSay() {
		assertTrue(adaptedHolds(adapted), adapted.describe() + "\nfindings " + adapted.findings());
	}

	@Test void theWovenTemplateVerifies() throws Exception {
		WeaveHarness.assertWovenAndVerified(adapted, "net/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplate", fixture);
	}

	@Test void switchedOffTheWrapIsTheModsOneLoss() {
		assertTrue(offHolds(off), off.describe() + "\nfindings " + off.findings());
	}

	@Test void theControlFlipsEveryAdapterAssertion() {
		assertTrue(adaptedHolds(adapted) && !adaptedHolds(off), "adapter predicate does not separate the runs");
		assertTrue(offHolds(off) && !offHolds(adapted), "control predicate does not separate the runs");
	}

	private static boolean adaptedHolds(WeaveHarness.Result run) {
		return run.printedLine(ADAPTED) && !run.printed("failed to apply") && losses(run).isEmpty();
	}

	/** Switched off, both mixins bind nothing and are reported as losses, and the entities are placed unwrapped. */
	private static boolean offHolds(WeaveHarness.Result run) {
		List<WeaveHarness.Finding> losses = losses(run);
		return run.printedLine(UNADAPTED) && losses.size() == 2
				&& losses.stream().anyMatch(f -> f.id().contains("CampMixin"))
				&& losses.stream().anyMatch(f -> f.id().contains("CampHeadLocalMixin"));
	}

	/** The mod's findings that are not resolved: a mixin left out, or an injector that did not attach. */
	private static List<WeaveHarness.Finding> losses(WeaveHarness.Result run) {
		return run.findings().stream().filter(f -> f.modId().equals(MOD) && (f.id().startsWith("mixin-injector:") || f.id().startsWith("mixin:"))
				&& !f.confidence().equals("RESOLVED")).toList();
	}
}
