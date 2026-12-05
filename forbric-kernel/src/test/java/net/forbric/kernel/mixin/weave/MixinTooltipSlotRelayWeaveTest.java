package net.forbric.kernel.mixin.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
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
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.mixin.MixinTooltipSlotRelay;
import net.forbric.kernel.transform.NeoTooltipAppendersInjector;

/**
 * MixinTooltipSlotRelay through the real weave and the kernel's real tooltip wrap: a hook written into vanilla's tooltip
 * body runs in NeoForge's tooltip at the place vanilla ran it.
 *
 * <p>The fixture's {@code ItemStack} has the shape of the carrier-renames.txt pair
 * {@code addDetailsToTooltip -> addDetailsToTooltipComponents | PIECE | FABRIC | UNCALLED}: the dispatcher hands the stack
 * and its arguments to a stand-in {@code ItemTooltipHandler}, and vanilla 26.2's body — its 25 {@code addToTooltip}, the
 * attribute lines, two unit components — is the private renamed method nothing calls. The handler has NeoForge's shapes,
 * so the kernel's {@code NeoTooltipAppendersInjector} splices {@code KernelNeoTooltips.around} into it as it does into
 * NeoForge's; {@code KernelNeoTooltips} is the production source. The mixin is malilib's, cut down, with trinkets' hook
 * beside it: a HEAD hook that binds in the dispatcher, malilib's last hook after the 24th {@code addToTooltip}
 * ({@code BLOCK_STATE}'s), and a hook before the attribute lines. The probe builds the appenders as the kernel does and
 * draws a tooltip through the dispatcher.
 * <ul>
 *   <li>relayed — both hooks leave the mixin, which reads FIT; the last runs right after {@code BLOCK_STATE}'s lines, the
 *       attribute hook right after {@code SULFUR_CUBE_CONTENT}'s, before NeoForge's attribute appender; nothing is reported;</li>
 *   <li>relay-off — {@code -Dforbric.tooltipSlotRelay=off}: both bind in the renamed body (R3), never run, and are reported
 *       as never running, as before the relay;</li>
 *   <li>unlisted — NeoForge lists no appender of {@code BLOCK_STATE}: the last hook is drawn nowhere, and says so on the
 *       mod's row; the attribute hook still runs.</li>
 * </ul>
 */
class MixinTooltipSlotRelayWeaveTest {
	private static final Path SOURCES = Path.of("src/test/resources/weave/tooltipslot");
	private static final String CONFIG = "tooltipslot.mixins.json";
	private static final String MOD = "tooltipslot";
	private static final String ITEM_STACK = "net/minecraft/world/item/ItemStack";
	private static final String MIXIN = "fixture.tooltipslot.mixin.ItemStackMixin";

	private static final String RELAYED = WeaveHarnessMain.DONE
			+ " stack[first;SULFUR_CUBE_CONTENT;attributes-hook;ATTRIBUTE_MODIFIERS;BLOCK_STATE;last(addDetailsToTooltip);ENTITY_DATA;]";
	private static final String UNRELAYED = WeaveHarnessMain.DONE + " stack[first;SULFUR_CUBE_CONTENT;ATTRIBUTE_MODIFIERS;BLOCK_STATE;ENTITY_DATA;]";
	private static final String UNLISTED = WeaveHarnessMain.DONE + " stack[first;SULFUR_CUBE_CONTENT;attributes-hook;ATTRIBUTE_MODIFIERS;ENTITY_DATA;]";
	private static final String FIT = "ItemStackMixin — tooltipslot$last";
	private static final String DRAWN_LAST = "[Forbric/Tooltips] " + MIXIN + ".tooltipslot$last, written into vanilla's tooltip body, is drawn "
			+ "in NeoForge's tooltip after DataComponents.BLOCK_STATE";
	private static final String DRAWN_ATTRIBUTES = "[Forbric/Tooltips] " + MIXIN + ".tooltipslot$attributes, written into vanilla's tooltip "
			+ "body, is drawn in NeoForge's tooltip after DataComponents.SULFUR_CUBE_CONTENT";
	private static final String RAN_LAST = "[Forbric/Tooltips] " + MIXIN + ".tooltipslot$last ran in NeoForge's tooltip after "
			+ "DataComponents.BLOCK_STATE";

	@TempDir static Path work;
	private static Path fixture;
	private static final Map<String, WeaveHarness.Result> RUNS = new LinkedHashMap<>();

	@BeforeAll static void weave() throws Exception {
		List<Path> sources;
		try (Stream<Path> walk = Files.walk(SOURCES)) {
			sources = new ArrayList<>(walk.filter(p -> p.toString().endsWith(".java")).sorted().toList());
		}
		assertEquals(17, sources.size(), "the fixture's sources changed; update this test with it: " + sources);
		// The production tooltip wrap, which ForbricClassLoader defines from a jar it owns; a fresh clone has no compiled
		// runtime source set, so the source is compiled in here against the fixture's stand-ins.
		sources.add(Path.of("src/runtime/java/net/forbric/kernel/runtime/KernelNeoTooltips.java"));
		fixture = WeaveHarness.fixture(work, "tooltipslot", sources, Map.of(CONFIG, SOURCES.resolve(CONFIG)));
		RUNS.put("relayed", run("relayed", Map.of()));
		RUNS.put("relay-off", run("relay-off", Map.of(MixinTooltipSlotRelay.PROPERTY, "off")));
		RUNS.put("unlisted", run("unlisted", Map.of("tooltipslot.unlisted", "BLOCK_STATE")));
	}

	@Test void theHooksRunInNeoForgesTooltipWhereVanillaRanThem() throws Exception {
		WeaveHarness.Result relayed = RUNS.get("relayed");
		assertTrue(relayedHolds(relayed), relayed.describe() + "\nfindings: " + relayed.findings());
		WeaveHarness.assertWovenAndVerified(relayed, ITEM_STACK, fixture);
		// The bridge Mixin merged in, which the wrap calls: public, of the dispatcher's descriptor.
		ClassNode woven = woven(relayed);
		assertEquals(2, woven.methods.stream().filter(m -> m.name.contains(MixinTooltipSlotRelayNames.BRIDGE)
				&& (m.access & Opcodes.ACC_PUBLIC) != 0 && m.desc.equals(TOOLTIP)).count(), relayed.describe());
	}

	@Test void switchedOffTheyBindInTheBodyNothingCallsAndNeverRun() throws Exception {
		WeaveHarness.Result off = RUNS.get("relay-off");
		assertTrue(unrelayedHolds(off), off.describe() + "\nfindings: " + off.findings());
		WeaveHarness.assertWovenAndVerified(off, ITEM_STACK, fixture);
	}

	@Test void aHookWhoseComponentNeoForgeDoesNotListIsDrawnNowhereAndSaysSo() throws Exception {
		WeaveHarness.Result unlisted = RUNS.get("unlisted");
		assertTrue(unlistedHolds(unlisted), unlisted.describe() + "\nfindings: " + unlisted.findings());
		WeaveHarness.assertWovenAndVerified(unlisted, ITEM_STACK, fixture);
	}

	/** The runs differ only in a switch or the stand-in's list, so each run's predicate must reject the others. */
	@Test void theControlsFlipEveryAssertion() {
		WeaveHarness.Result relayed = RUNS.get("relayed"), off = RUNS.get("relay-off"), unlisted = RUNS.get("unlisted");
		assertTrue(relayedHolds(relayed) && !relayedHolds(off) && !relayedHolds(unlisted), "the relay predicate does not separate the runs");
		assertTrue(unrelayedHolds(off) && !unrelayedHolds(relayed) && !unrelayedHolds(unlisted), "the control predicate does not separate the runs");
		assertTrue(unlistedHolds(unlisted) && !unlistedHolds(relayed) && !unlistedHolds(off), "the unlisted predicate does not separate the runs");
	}

	private static boolean relayedHolds(WeaveHarness.Result run) {
		return run.printed(RELAYED) && run.printed(FIT) && run.printed("verdict PARTIAL→FIT") && run.printed(DRAWN_LAST)
				&& run.printed(DRAWN_ATTRIBUTES) && run.printed(RAN_LAST) && !run.printed("[Forbric/Caught]")
				&& modFindings(run).isEmpty();
	}

	/** Both hooks bound in the renamed body, each reported as never running, and the mixin read PARTIAL for it. */
	private static boolean unrelayedHolds(WeaveHarness.Result run) {
		List<WeaveHarness.Finding> injectors = modFindings(run).stream().filter(f -> f.id().startsWith("mixin-injector:")).toList();
		return run.printed(UNRELAYED) && !run.printed(DRAWN_LAST) && !run.printed(RAN_LAST) && injectors.size() == 2
				&& injectors.stream().allMatch(f -> "CONFIRMED".equals(f.confidence()) && !f.required() && f.detail().contains("never runs"))
				&& modFindings(run).stream().anyMatch(f -> f.id().equals("mixin:" + CONFIG + ":" + MIXIN)
						&& f.detail().contains("addDetailsToTooltipComponents never runs"));
	}

	private static boolean unlistedHolds(WeaveHarness.Result run) {
		List<WeaveHarness.Finding> rows = modFindings(run);
		return run.printed(UNLISTED) && run.printed(DRAWN_ATTRIBUTES) && !run.printed(DRAWN_LAST) && !run.printed(RAN_LAST)
				&& rows.size() == 1 && rows.get(0).id().equals("tooltip-slot-relay:" + MIXIN + "#tooltipslot$last")
				&& "CONFIRMED".equals(rows.get(0).confidence()) && !rows.get(0).required()
				&& rows.get(0).detail().contains("NeoForge lists no appender of that component");
	}

	/** Every row on the mod that is not RESOLVED: a hook that never runs, or one drawn nowhere. */
	private static List<WeaveHarness.Finding> modFindings(WeaveHarness.Result run) {
		return run.findings().stream().filter(f -> f.modId().equals(MOD) && !"RESOLVED".equals(f.confidence())).toList();
	}

	private static final String TOOLTIP = "(Lnet/minecraft/world/item/Item$TooltipContext;Lnet/minecraft/world/item/component/TooltipDisplay;"
			+ "Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/item/TooltipFlag;Ljava/util/function/Consumer;)V";

	/** The bridge's name part, as the relay names it ({@code <handler>$forbricSlot$<mixin hash>}). */
	private static final class MixinTooltipSlotRelayNames {
		static final String BRIDGE = "$forbricSlot$";
	}

	private static ClassNode woven(WeaveHarness.Result run) throws IOException {
		ClassNode node = new ClassNode();
		new ClassReader(run.defined(ITEM_STACK)).accept(node, 0);
		return node;
	}

	private static WeaveHarness.Result run(String label, Map<String, String> properties) throws Exception {
		return WeaveHarness.run(work, label, fixture, List.of(new WeaveHarness.Config(CONFIG, MOD, Ecosystem.FABRIC)),
				List.of(NeoTooltipAppendersInjector.class), EnvType.CLIENT, "fixture.tooltipslot.Probe", "run", properties);
	}
}
