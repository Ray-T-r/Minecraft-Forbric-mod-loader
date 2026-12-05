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
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.mixin.MixinStubRebind;

/**
 * MixinStubRebind's {@code @WrapMethod} move through the real weave: a Fabric mod's wrap of a whole vanilla method, which
 * Mixin binds to a carrier's forwarding stub, wraps the body the game actually calls.
 *
 * <p>Two rows of carrier-stubs.txt, by shape: {@code LivingEntity.randomTeleport(DDDZ)Z -> (DDDZLItemStack;)Z} (an
 * instance stub passing {@code ItemStack.EMPTY}) and the static {@code ItemModelGenerator.bakeSideFaces(…)V -> (…,
 * ExtraFaceData)V} (passing {@code ExtraFaceData.DEFAULT}, a value record). The teleport wrap calls its original with x
 * moved by ten (Iris' shape); the side-face wrap replaces the method and never calls it (Sodium's). The probe calls each
 * body with the stub's constant, with a value of the carrier's own (for the record, also an equal one), and each stub.
 * <ul>
 *   <li>fabric — both wraps move: each call of the body runs the teleport wrap once and its original reaches the body
 *       once, with x moved and the stack the call passed; the replacing wrap runs for every call that passes the stub's
 *       face data (or an equal one) and the body runs unwrapped for the carrier's own;</li>
 *   <li>wrap-off — {@code -Dforbric.mixinStubRebind.wrapMethod=off}, the control: both wraps run only when the stub is
 *       called, and every call of the body runs it bare.</li>
 * </ul>
 */
class MixinStubRebindWrapMethodWeaveTest {
	private static final Path SOURCES = Path.of("src/test/resources/weave/stubrebindwrap");
	private static final String CONFIG = "stubrebindwrap.mixins.json";
	private static final String MOD = "stubrebindwrap";
	private static final String ENTITY = "net/minecraft/world/entity/LivingEntity";
	private static final String GENERATOR = "net/minecraft/client/resources/model/cuboid/ItemModelGenerator";
	private static final String TELEPORT_STUB = "(DDDZ)Z";
	private static final String TELEPORT_BODY = "(DDDZLnet/minecraft/world/item/ItemStack;)Z";
	private static final String SIDES = "(Lnet/minecraft/client/resources/model/geometry/QuadCollection$Builder;"
			+ "Lnet/minecraft/client/resources/model/ModelBaker$Interner;Lnet/minecraft/client/renderer/block/dispatch/ModelState;"
			+ "Lnet/minecraft/client/resources/model/geometry/BakedQuad$MaterialInfo;";
	private static final String SIDES_STUB = SIDES + ")V";
	private static final String SIDES_BODY = SIDES + "Lnet/neoforged/neoforge/client/model/ExtraFaceData;)V";

	/** Every body call wrapped once, its original reaching the body once; the replacing wrap only where the stub's face data is passed. */
	private static final String MOVED = "teleport body[wrap(1.0,2.0,3.0,true);body(11.0,empty);land;] "
			+ "item[wrap(7.0,8.0,9.0,true);body(17.0,item);land;] stub[wrap(4.0,5.0,6.0,false);body(14.0,empty);land;] "
			+ "sides default[replaced(a);] equal[replaced(b);] other[sides(c,7);] stub[replaced(d);]";
	/** Both wraps on their stubs: the game's own calls of the bodies run neither. */
	private static final String STAYED = "teleport body[body(1.0,empty);land;] item[body(7.0,item);land;] "
			+ "stub[wrap(4.0,5.0,6.0,false);body(14.0,empty);land;] "
			+ "sides default[sides(a,-1);] equal[sides(b,-1);] other[sides(c,7);] stub[replaced(d);]";
	private static final String TELEPORT_MOVED = "stubrebindwrap$teleport now targets net.minecraft.world.entity.LivingEntity.randomTeleport"
			+ TELEPORT_BODY + " — Mixin bound its selector to the carrier-added stub " + TELEPORT_STUB;
	private static final String SIDES_MOVED = "stubrebindwrap$sides now targets net.minecraft.client.resources.model.cuboid.ItemModelGenerator.bakeSideFaces"
			+ SIDES_BODY + " — Mixin bound its selector to the carrier-added stub " + SIDES_STUB;
	private static final String GUARDED = "it never calls that original, so it runs only for calls that pass the body what the stub passes";

	@TempDir static Path work;
	private static Path fixture;
	private static final Map<String, WeaveHarness.Result> RUNS = new LinkedHashMap<>();

	@BeforeAll static void weave() throws Exception {
		fixture = WeaveHarness.fixture(work, "stubrebindwrap", List.of(
				SOURCES.resolve("net/minecraft/world/item/ItemStack.java"),
				SOURCES.resolve("net/minecraft/world/entity/LivingEntity.java"),
				SOURCES.resolve("net/minecraft/client/resources/model/geometry/QuadCollection.java"),
				SOURCES.resolve("net/minecraft/client/resources/model/geometry/BakedQuad.java"),
				SOURCES.resolve("net/minecraft/client/resources/model/ModelBaker.java"),
				SOURCES.resolve("net/minecraft/client/renderer/block/dispatch/ModelState.java"),
				SOURCES.resolve("net/neoforged/neoforge/client/model/ExtraFaceData.java"),
				SOURCES.resolve("net/minecraft/client/resources/model/cuboid/ItemModelGenerator.java"),
				SOURCES.resolve("fixture/stubrebindwrap/Probe.java"),
				SOURCES.resolve("fixture/stubrebindwrap/mixin/TeleportWrapMixin.java"),
				SOURCES.resolve("fixture/stubrebindwrap/mixin/SideFacesWrapMixin.java"),
				// The moved wrap is handed a reordered Operation from the kernel's game-side KernelWrapOperations.
				Path.of("src/runtime/java/net/forbric/kernel/runtime/KernelWrapOperations.java")),
				Map.of(CONFIG, SOURCES.resolve(CONFIG)));
		RUNS.put("fabric", run("fabric", Map.of()));
		RUNS.put("wrap-off", run("wrap-off", Map.of(MixinStubRebind.WRAP_METHOD_PROPERTY, "off")));
	}

	@Test void aFabricModsWrapsLeaveTheStubsForTheBodies() throws Exception {
		WeaveHarness.Result fabric = RUNS.get("fabric");
		assertTrue(fabric.printed(WeaveHarnessMain.DONE + " " + MOVED), fabric.describe());
		assertTrue(fabric.printed(TELEPORT_MOVED) && fabric.printed(SIDES_MOVED), fabric.describe());
		assertTrue(fabric.output().lines().anyMatch(l -> l.contains(SIDES_MOVED) && l.contains(GUARDED)), "the replacing wrap is guarded — " + fabric.describe());
		assertTrue(fabric.output().lines().noneMatch(l -> l.contains(TELEPORT_MOVED) && l.contains(GUARDED)), "the passing wrap is not — " + fabric.describe());
		assertEquals(List.of(), losses(fabric), fabric.describe());
		assertEquals(0, handlerCalls(fabric, ENTITY, "randomTeleport", TELEPORT_STUB), fabric.describe());
		assertEquals(1, handlerCalls(fabric, ENTITY, "randomTeleport", TELEPORT_BODY), fabric.describe());
		assertEquals(0, handlerCalls(fabric, GENERATOR, "bakeSideFaces", SIDES_STUB), fabric.describe());
		assertEquals(1, handlerCalls(fabric, GENERATOR, "bakeSideFaces", SIDES_BODY), fabric.describe());
		WeaveHarness.assertWovenAndVerified(fabric, ENTITY, fixture);
		WeaveHarness.assertWovenAndVerified(fabric, GENERATOR, fixture);
	}

	@Test void theControlLeavesThemOnTheStubs() throws Exception {
		WeaveHarness.Result off = RUNS.get("wrap-off");
		assertTrue(off.printed(WeaveHarnessMain.DONE + " " + STAYED), off.describe());
		assertFalse(off.printed(TELEPORT_MOVED) || off.printed(SIDES_MOVED), off.describe());
		assertEquals(1, handlerCalls(off, ENTITY, "randomTeleport", TELEPORT_STUB), off.describe());
		assertEquals(0, handlerCalls(off, ENTITY, "randomTeleport", TELEPORT_BODY), off.describe());
		assertEquals(1, handlerCalls(off, GENERATOR, "bakeSideFaces", SIDES_STUB), off.describe());
		assertEquals(0, handlerCalls(off, GENERATOR, "bakeSideFaces", SIDES_BODY), off.describe());
		WeaveHarness.assertWovenAndVerified(off, ENTITY, fixture);
		WeaveHarness.assertWovenAndVerified(off, GENERATOR, fixture);
	}

	/** The run and its control must be told apart by the very predicates the tests use on them. */
	@Test void theControlFlipsEveryAssertion() {
		WeaveHarness.Result fabric = RUNS.get("fabric");
		WeaveHarness.Result off = RUNS.get("wrap-off");
		assertTrue(moved(fabric) && !moved(off), "move predicate does not separate the runs");
		assertTrue(stayed(off) && !stayed(fabric), "control predicate does not separate the runs");
	}

	private static boolean moved(WeaveHarness.Result run) {
		return run.printed(WeaveHarnessMain.DONE + " " + MOVED) && run.printed(TELEPORT_MOVED) && run.printed(SIDES_MOVED)
				&& handlerCalls(run, ENTITY, "randomTeleport", TELEPORT_BODY) == 1 && handlerCalls(run, GENERATOR, "bakeSideFaces", SIDES_BODY) == 1;
	}

	private static boolean stayed(WeaveHarness.Result run) {
		return run.printed(WeaveHarnessMain.DONE + " " + STAYED) && !run.printed(TELEPORT_MOVED) && !run.printed(SIDES_MOVED)
				&& handlerCalls(run, ENTITY, "randomTeleport", TELEPORT_STUB) == 1 && handlerCalls(run, GENERATOR, "bakeSideFaces", SIDES_STUB) == 1;
	}

	private static WeaveHarness.Result run(String label, Map<String, String> properties) throws Exception {
		return WeaveHarness.run(work, label, fixture, CONFIG, MOD, Ecosystem.FABRIC, EnvType.CLIENT,
				"fixture.stubrebindwrap.Probe", "run", properties);
	}

	private static List<WeaveHarness.Finding> losses(WeaveHarness.Result run) {
		return run.findings().stream().filter(f -> f.modId().equals(MOD) && f.id().startsWith("mixin-injector:") && f.confirmedRequired()).toList();
	}

	/** Calls from the woven method {@code name + desc} of {@code owner} to a method Mixin merged in. */
	private static int handlerCalls(WeaveHarness.Result run, String owner, String name, String desc) {
		ClassNode woven = new ClassNode();
		try {
			new ClassReader(run.defined(owner)).accept(woven, 0);
		} catch (java.io.IOException unreadable) {
			throw new java.io.UncheckedIOException(unreadable);
		}
		List<String> merged = woven.methods.stream().filter(m -> m.visibleAnnotations != null && m.visibleAnnotations.stream()
				.anyMatch(a -> a.desc.equals("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;")))
				.map(m -> m.name + m.desc).toList();
		int calls = 0;
		for (MethodNode method : woven.methods) {
			if (!method.name.equals(name) || !method.desc.equals(desc)) continue;
			for (AbstractInsnNode insn : method.instructions) {
				if (insn instanceof MethodInsnNode call && call.owner.equals(owner) && merged.contains(call.name + call.desc)) calls++;
			}
		}
		return calls;
	}
}
