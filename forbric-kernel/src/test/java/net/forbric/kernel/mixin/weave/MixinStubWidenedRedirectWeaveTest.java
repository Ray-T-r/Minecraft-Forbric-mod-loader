package net.forbric.kernel.mixin.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.mixin.MixinAtWidenedCall;
import net.forbric.kernel.mixin.MixinStubRebind;

/**
 * A Fabric {@code @Redirect} on a carrier forwarding stub ({@code ClientLanguage.appendFrom(3) -> appendFrom(4)}) whose
 * {@code @At(INVOKE)} targets a static call the delegate calls in widened form ({@code Language.loadFromJson(2) ->
 * loadFromJson(3)}), where the short form itself is a constant-appending carrier stub and the handler calls that short
 * form directly.
 *
 * <p>Verifies through the real Mixin pipeline that:
 * <ul>
 *   <li>moved — the redirect follows the stub onto {@code appendFrom(4)} and widens onto {@code loadFromJson(3)},
 *       attaches with zero required losses, populates the guest's per-language map, AND forwards the body's third
 *       (component) consumer into the widened call on every branch so component translations are preserved;</li>
 *   <li>rebind-widened-off ({@code -Dforbric.mixinStubRebind.widened=off}) — the redirect stays on the stub, reports
 *       a required injection loss, and the guest's map stays empty;</li>
 *   <li>short-form-off ({@code -Dforbric.mixinAtWidenRedirect.shortForm=off}) — same control on the short-form
 *       redirect switch.</li>
 * </ul>
 */
class MixinStubWidenedRedirectWeaveTest {
	private static final Path SOURCES = Path.of("src/test/resources/weave/stubwidenedredirect");
	private static final String CONFIG = "stubwidenedredirect.mixins.json";
	private static final String MOD = "stubwidenedredirect";
	private static final String TARGET = "net/minecraft/client/resources/language/ClientLanguage";

	private static final String MOVED = "first[str={plain=hello} comp={rich=gold}] "
			+ "second[str={plain=bonjour} comp={rich=or}] "
			+ "saved={en_us={en_us:plain=hello}}";
	private static final String STAYED = "first[str={plain=hello} comp={rich=gold}] "
			+ "second[str={plain=bonjour} comp={rich=or}] "
			+ "saved={}";

	@TempDir static Path work;
	private static Path fixture;
	private static final Map<String, WeaveHarness.Result> RUNS = new LinkedHashMap<>();

	@BeforeAll static void weaveAll() throws Exception {
		fixture = WeaveHarness.fixture(work, "stubwidenedredirect", List.of(
				SOURCES.resolve("net/minecraft/locale/Language.java"),
				SOURCES.resolve("net/minecraft/client/resources/language/ClientLanguage.java"),
				SOURCES.resolve("fixture/stubwidenedredirect/mixin/LangLoaderMixin.java"),
				SOURCES.resolve("fixture/stubwidenedredirect/Probe.java")),
				Map.of(CONFIG, SOURCES.resolve(CONFIG)));
		RUNS.put("moved", run("moved", Map.of()));
		RUNS.put("rebind-widened-off", run("rebind-widened-off", Map.of(MixinStubRebind.WIDENED_PROPERTY, "off")));
		RUNS.put("short-form-off", run("short-form-off", Map.of(MixinAtWidenedCall.SHORT_FORM_REDIRECT_PROPERTY, "off")));
	}

	@Test void theRedirectMovesOntoTheBodyWidensAndPreservesTheAppendedConsumer() throws Exception {
		WeaveHarness.Result moved = RUNS.get("moved");
		assertTrue(moved.printed(WeaveHarnessMain.DONE), "the woven probe threw — " + moved.describe());
		assertTrue(movedHolds(moved), moved.describe() + "\nfindings: " + moved.findings());
		WeaveHarness.assertWovenAndVerified(moved, TARGET, fixture);
	}

	@Test void eitherOffSwitchLeavesTheRedirectUnattached() throws Exception {
		for (String label : List.of("rebind-widened-off", "short-form-off")) {
			WeaveHarness.Result off = RUNS.get(label);
			assertTrue(off.printed(WeaveHarnessMain.DONE), label + " probe threw — " + off.describe());
			assertTrue(offHolds(off), label + ": " + off.describe() + "\nfindings: " + off.findings());
		}
	}

	/** The run and both controls must be told apart by the very predicates the test uses on them. */
	@Test void theControlsFlipEveryAssertion() {
		WeaveHarness.Result moved = RUNS.get("moved");
		for (String label : List.of("rebind-widened-off", "short-form-off")) {
			WeaveHarness.Result off = RUNS.get(label);
			assertTrue(movedHolds(moved) && !movedHolds(off), label + ": move predicate does not separate the runs");
			assertTrue(offHolds(off) && !offHolds(moved), label + ": control predicate does not separate the runs");
		}
	}

	private static boolean movedHolds(WeaveHarness.Result run) {
		return run.printedLine(WeaveHarnessMain.DONE + " " + MOVED) && !run.printed("applies only partially")
				&& losses(run).isEmpty();
	}

	private static boolean offHolds(WeaveHarness.Result run) {
		return run.printedLine(WeaveHarnessMain.DONE + " " + STAYED) && run.printed("applies only partially")
				&& losses(run).size() == 1;
	}

	private static List<WeaveHarness.Finding> losses(WeaveHarness.Result run) {
		return run.findings().stream()
				.filter(f -> f.modId().equals(MOD) && f.id().startsWith("mixin-injector:")
						&& f.id().contains("#onAppendFrom$saveSeparately(") && f.confirmedRequired())
				.toList();
	}

	private static WeaveHarness.Result run(String label, Map<String, String> properties) throws Exception {
		return WeaveHarness.run(work, label, fixture, CONFIG, MOD, Ecosystem.FABRIC, EnvType.CLIENT,
				"fixture.stubwidenedredirect.Probe", "run", properties);
	}
}
