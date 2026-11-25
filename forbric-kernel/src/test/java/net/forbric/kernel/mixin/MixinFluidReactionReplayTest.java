/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import net.forbric.api.Ecosystem;
import net.forbric.kernel.TestFixtures.Fixture;

/**
 * MixinFluidReactionAdapter's replay on the released handlers of {@code LiquidBlock.shouldSpreadLiquid}, against NeoForge's
 * staged liquid block (placement asks vanilla's method, a neighbour change asks NeoForge's registry instead).
 *
 * <p>Better Nether's blue obsidian is an {@code @Inject} at the method's first {@code setBlockAndUpdate} that captures
 * five of its locals ({@code CAPTURE_FAILSOFT}): the values exist only inside vanilla's method, so no wrap of the registry
 * question can hand them to a copy of the handler, and the per-handler wraps leave it to run on placement alone. The
 * replay asks vanilla's method itself again ahead of the registry question, so every Fabric handler in it — this one,
 * fabric-block-api's flow veto, Create Fly's reaction — runs on a neighbour change as compiled.
 */
@ResourceLock("system-properties")
class MixinFluidReactionReplayTest {
	static final Path BETTER_NETHER = Path.of("build/purefabric-2026-10-03/mods/better-nether-26.201.2.jar");
	static final String BLUE_OBSIDIAN = "org/betterx/betternether/mixin/common/LiquidBlockMixin";
	static final String REPLAY_PROPERTY = "forbric.fluidReactionNeighbourChange.replay";
	static final String REPLAY = "forbric$neighbourFluidReplay";

	static ClassNode betterNether() throws Exception {
		ClassNode c = CarpetMixinAdapterTest.from(Fixture.THIRD_PARTY, BETTER_NETHER, BLUE_OBSIDIAN);
		MixinStubRebind.noteEcosystem(c.name, Ecosystem.FABRIC);
		return c;
	}

	static int adapt(ClassNode c) {
		return MixinFluidReactionAdapter.adapt(c, CarpetMixinAdapterTest::target);
	}

	/** The premise: the handler's point is inside the method and its descriptor captures vanilla's locals. */
	static MethodNode capturing(ClassNode c) {
		MethodNode handler = c.methods.stream().filter(m -> MixinFit.injectorOf(m) != null).findFirst().orElseThrow();
		AnnotationNode at = MixinFit.atNodes(MixinFit.injectorOf(handler)).getFirst();
		assertEquals("INVOKE", MixinFit.asString(MixinFit.value(at, "value")), "premise: a point inside the method");
		assertNotEquals(MixinFluidReactionAdapter.HANDLER, handler.desc, "premise: captured locals after the callback");
		assertNotNull(MixinFit.value(MixinFit.injectorOf(handler), "locals"), "premise: a locals capture");
		return handler;
	}

	/**
	 * The wrap of the neighbour change's registry question asks vanilla's own method first, on the block itself, and the
	 * registry only after it; the mixin's own handlers are left exactly as compiled, and nothing is copied.
	 */
	static void assertReplayed(ClassNode c, byte[] handlersBefore) throws Exception {
		CarpetMixinAdapterTest.assertTheBaseSplitsPlacementFromANeighbourChange();
		MethodNode wrap = CarpetMixinAdapterTest.method(c, REPLAY);
		assertNotNull(wrap, "the replay wrap");
		AnnotationNode inject = MixinFit.injectorOf(wrap);
		assertTrue(inject.desc.endsWith("/WrapOperation;"), inject.desc);
		MethodNode changed = CarpetMixinAdapterTest.neighborChanged();
		assertEquals(List.of(changed.name + changed.desc), MixinFit.value(inject, "method"));
		assertEquals("L" + MixinFluidReactionAdapter.REGISTRIES.get(0) + ";canInteract" + MixinFluidReactionAdapter.INTERACT,
				MixinFit.value(MixinFit.atNodes(inject).getFirst(), "target"));
		assertEquals(1, MixinFit.value(inject, "require"));
		int spread = CarpetMixinAdapterTest.at(wrap, call -> call.owner.equals(MixinFluidReactionAdapter.LIQUID)
				&& (call.name + call.desc).equals(MixinFluidReactionAdapter.SPREAD));
		int registry = CarpetMixinAdapterTest.at(wrap, call -> call.name.equals("call"));
		assertTrue(0 <= spread && spread < registry, "vanilla's method, then the registry: " + List.of(spread, registry));
		assertTrue(c.methods.stream().noneMatch(m -> m.name.endsWith("$forbricOriginal")), "no handler is copied");
		assertTrue(c.methods.stream().noneMatch(m -> m.name.equals("forbric$neighbourFluidReaction")), "no per-handler wrap");
		ClassNode handlersOnly = new ClassNode();
		c.accept(handlersOnly);
		handlersOnly.methods.removeIf(m -> m.name.equals(REPLAY));
		assertArrayEquals(handlersBefore, CarpetMixinAdapterTest.bytes(handlersOnly), "the handlers stay as compiled");
		CarpetMixinAdapterTest.verify(c);
		assertEquals(0, adapt(c), "a second pass leaves the replayed mixin alone");
	}

	@Test void theBlueObsidianHandlerRunsOnANeighbourChangeToo() throws Exception {
		ClassNode c = betterNether();
		capturing(c);
		byte[] before = CarpetMixinAdapterTest.bytes(c);
		assertEquals(1, adapt(c));
		assertReplayed(c, before);
	}

	/** fabric-block-api's veto and Create Fly's reaction (HEAD handlers) are served by the same replay, not by a copy. */
	@Test void theHeadHandlersAreReplayedToo() throws Exception {
		for (ClassNode c : List.of(MixinFluidReactionHeadTest.fabric(), MixinFluidReactionHeadTest.create())) {
			byte[] before = CarpetMixinAdapterTest.bytes(c);
			assertEquals(1, adapt(c), c.name);
			assertReplayed(c, before);
		}
	}

	/** Carpet's TAIL and reaction-point rules too: vanilla's method runs them where it reaches them. */
	@Test void carpetsRulesAreReplayedToo() throws Exception {
		for (String name : CarpetMixinAdapterTest.NAMES.subList(3, 5)) {
			ClassNode c = CarpetMixinAdapterTest.mixin(name);
			byte[] before = CarpetMixinAdapterTest.bytes(c);
			assertEquals(1, adapt(c), name);
			assertReplayed(c, before);
		}
	}

	/**
	 * With the replay off the per-handler wraps come back: they cannot carry the capturing handler, which then runs on
	 * placement alone, and the master switch leaves every handler as compiled.
	 */
	@Test void switchedOffTheCapturingHandlerIsLeftAsCompiled() throws Exception {
		for (String property : List.of(REPLAY_PROPERTY, MixinFluidReactionAdapter.NEIGHBOUR_PROPERTY)) {
			String old = System.setProperty(property, "off");
			try {
				ClassNode c = betterNether();
				byte[] before = CarpetMixinAdapterTest.bytes(c);
				assertEquals(0, adapt(c), property);
				assertArrayEquals(before, CarpetMixinAdapterTest.bytes(c), property);
			} finally {
				if (old == null) System.clearProperty(property);
				else System.setProperty(property, old);
			}
		}
	}

	/** Only a mixin known to be a Fabric mod's: recorded as NeoForge's, or with no family, the released bytes stay. */
	@Test void onlyAFabricMixinIsReplayed() throws Exception {
		for (Ecosystem family : new Ecosystem[] {Ecosystem.NEOFORGE, null}) {
			ClassNode c = betterNether();
			c.name = "forbric/test/fluidreplay/" + family + "/LiquidBlockMixin";
			MixinStubRebind.noteEcosystem(c.name, family);
			byte[] before = CarpetMixinAdapterTest.bytes(c);
			assertEquals(0, adapt(c), String.valueOf(family));
			assertArrayEquals(before, CarpetMixinAdapterTest.bytes(c), String.valueOf(family));
		}
	}

	/** A Fabric mixin of the block that binds nothing in shouldSpreadLiquid gets no replay. */
	@Test void aMixinThatDoesNotBindTheMethodIsLeftAlone() throws Exception {
		ClassNode c = betterNether();
		for (MethodNode m : c.methods) if (MixinFit.injectorOf(m) != null) MixinPlayerWorldCallbackAdapter.set(MixinFit.injectorOf(m), "method", List.of("onPlace"));
		byte[] before = CarpetMixinAdapterTest.bytes(c);
		assertEquals(0, adapt(c));
		assertArrayEquals(before, CarpetMixinAdapterTest.bytes(c));
	}

	/**
	 * Nothing moves, so a handler that may not be moved — one in an injector group, or two that would make a moved copy
	 * ambiguous — is replayed as written: Mixin binds it in vanilla's method as compiled.
	 */
	@Test void aGroupedOrDuplicatedHandlerIsReplayedAsWritten() throws Exception {
		ClassNode grouped = CarpetMixinAdapterTest.mixin(CarpetMixinAdapterTest.NAMES.get(4));
		for (MethodNode m : grouped.methods) if (MixinFit.injectorOf(m) != null) {
			if (m.visibleAnnotations == null) m.visibleAnnotations = new java.util.ArrayList<>();
			m.visibleAnnotations.add(new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Group;"));
		}
		byte[] before = CarpetMixinAdapterTest.bytes(grouped);
		assertEquals(1, adapt(grouped));
		assertReplayed(grouped, before);
		ClassNode duplicated = betterNether();
		for (MethodNode m : new java.util.ArrayList<>(duplicated.methods)) if (MixinFit.injectorOf(m) != null) {
			MethodNode copy = new MethodNode(m.access, m.name + "Duplicate", m.desc, m.signature, m.exceptions.toArray(String[]::new));
			m.accept(copy);
			duplicated.methods.add(copy);
		}
		before = CarpetMixinAdapterTest.bytes(duplicated);
		assertEquals(1, adapt(duplicated));
		assertReplayed(duplicated, before);
	}

	/** An {@code @Overwrite} of the method is bound to it as much as an injector is. */
	@Test void anOverwriteOfTheMethodIsReplayedToo() throws Exception {
		ClassNode c = betterNether();
		c.methods.removeIf(m -> MixinFit.injectorOf(m) != null);
		MethodNode overwrite = new MethodNode(org.objectweb.asm.Opcodes.ACC_PRIVATE, "shouldSpreadLiquid",
				MixinFluidReactionAdapter.SPREAD.substring(MixinFluidReactionAdapter.SPREAD.indexOf('(')), null, null);
		overwrite.visibleAnnotations = new java.util.ArrayList<>(List.of(new AnnotationNode(MixinFluidReactionAdapter.OVERWRITE)));
		overwrite.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.ICONST_1));
		overwrite.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.IRETURN));
		overwrite.maxStack = 1;
		overwrite.maxLocals = 4;
		c.methods.add(overwrite);
		byte[] before = CarpetMixinAdapterTest.bytes(c);
		assertEquals(1, adapt(c));
		assertReplayed(c, before);
	}

	/** Where the class the mod was compiled against is at hand, its neighbour change must ask the method: else nothing. */
	@Test void aNativeNeighbourChangeThatDoesNotAskTheMethodIsNotReplayed() throws Exception {
		ClassNode c = betterNether();
		byte[] before = CarpetMixinAdapterTest.bytes(c);
		ClassNode foreign = CarpetMixinAdapterTest.target(MixinFluidReactionAdapter.LIQUID);
		assertEquals(0, MixinFluidReactionAdapter.adapt(c, CarpetMixinAdapterTest::target, owner -> owner.equals(MixinFluidReactionAdapter.LIQUID) ? foreign : null),
				"the base's own neighbour change, which asks the registry, as the native one");
		assertArrayEquals(before, CarpetMixinAdapterTest.bytes(c));
	}
}
