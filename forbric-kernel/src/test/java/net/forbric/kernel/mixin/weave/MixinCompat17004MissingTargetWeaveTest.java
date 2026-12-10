package net.forbric.kernel.mixin.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;

/**
 * A {@code required: true} mixin config naming a target class that is on no class path, woven by the real pipeline
 * at the two Mixin compatibility levels Fabric Loader gives a mod.
 *
 * <p>Native: at level 17004 (the mod declares {@code fabricloader >= 0.19.4}) sponge-mixin 0.17.4 ends the launch with
 * an {@code InvalidMixinException} for a required config; at 17001 ({@code >=0.19.0 <0.19.4}) it only warns. The
 * kernel serves every guest config relaxed ({@code required} false), so by default both levels only warn and the probe
 * runs — a documented difference from native at 17004. With {@code -Dforbric.relaxGuestMixins=off} the config stays
 * required and the native behaviour returns: stop at 17004, warn at 17001. The four runs pin both that the level
 * reaches Mixin and what the kernel's relaxation does with it.
 */
class MixinCompat17004MissingTargetWeaveTest {
	private static final String CONFIG = "ghost.mixins.json";
	private static final String ENDED = "InvalidMixinException";
	private static final String WARNED = "@Mixin target fixture.ghost.Absent was not found";
	private static final String L17004 = "fabricloader=>=0.19.5";
	private static final String L17001 = "fabricloader=>=0.19.0 <0.19.4";

	@TempDir static Path work;
	private static Path fixture;
	private static WeaveHarness.Result relaxed17004;
	private static WeaveHarness.Result relaxed17001;
	private static WeaveHarness.Result native17004;
	private static WeaveHarness.Result native17001;

	@BeforeAll static void weave() throws Exception {
		Path probe = source("fixture/ghost/Probe.java", """
				package fixture.ghost;
				public class Probe { public String run() { return "ran"; } }
				""");
		Path mixin = source("fixture/ghost/mixin/GhostMixin.java", """
				package fixture.ghost.mixin;
				import org.spongepowered.asm.mixin.Mixin;
				@Mixin(targets = "fixture.ghost.Absent")
				public abstract class GhostMixin { }
				""");
		Path json = source(CONFIG, "{\"required\":true,\"compatibilityLevel\":\"JAVA_21\",\"package\":\"fixture.ghost.mixin\","
				+ "\"mixins\":[\"GhostMixin\"]}");
		fixture = WeaveHarness.fixture(work, "ghost", List.of(probe, mixin), Map.of(CONFIG, json));
		relaxed17004 = run("relaxed-17004", L17004, "on");
		relaxed17001 = run("relaxed-17001", L17001, "on");
		native17004 = run("native-17004", L17004, "off");
		native17001 = run("native-17001", L17001, "off");
	}

	@Test void byDefaultTheKernelRelaxesTheRequiredConfigAndOnlyWarnsAtEveryLevel() {
		for (WeaveHarness.Result run : List.of(relaxed17004, relaxed17001)) {
			assertTrue(run.printed(WARNED), run.describe());
			assertFalse(run.printed(ENDED), run.describe());
			assertTrue(run.printedLine(WeaveHarnessMain.DONE + " ran"), run.describe());
		}
		assertTrue(relaxed17004.printed("level=configs): {17004=1}"), relaxed17004.describe());
		assertTrue(relaxed17001.printed("level=configs): {17001=1}"), relaxed17001.describe());
	}

	@Test void withTheRelaxationOffLevel17004EndsTheLaunchAsNativeFabricDoes() {
		assertTrue(native17004.printed("level=configs): {17004=1}"), native17004.describe());
		assertTrue(native17004.printed(ENDED), native17004.describe());
		assertFalse(native17004.printedLine(WeaveHarnessMain.DONE + " ran"), native17004.describe());
	}

	@Test void withTheRelaxationOffLevel17001StillOnlyWarns() {
		assertTrue(native17001.printed("level=configs): {17001=1}"), native17001.describe());
		assertTrue(native17001.printed(WARNED), native17001.describe());
		assertFalse(native17001.printed(ENDED), native17001.describe());
		assertTrue(native17001.printedLine(WeaveHarnessMain.DONE + " ran"), native17001.describe());
	}

	@Test void theControlFlipsEveryAssertion() {
		assertTrue(native17004.printed(ENDED) && !native17001.printed(ENDED) && !relaxed17004.printed(ENDED));
		assertTrue(relaxed17004.printedLine(WeaveHarnessMain.DONE + " ran") && !native17004.printedLine(WeaveHarnessMain.DONE + " ran"));
	}

	private static WeaveHarness.Result run(String label, String requires, String relax) throws Exception {
		return WeaveHarness.run(work, label, fixture, CONFIG, "ghost", Ecosystem.FABRIC, EnvType.SERVER,
				"fixture.ghost.Probe", "run", Map.of(WeaveHarnessMain.REQUIRES, requires, "forbric.relaxGuestMixins", relax));
	}

	private static Path source(String relative, String body) throws Exception {
		Path file = work.resolve("src").resolve(relative);
		Files.createDirectories(file.getParent());
		return Files.writeString(file, body);
	}
}
