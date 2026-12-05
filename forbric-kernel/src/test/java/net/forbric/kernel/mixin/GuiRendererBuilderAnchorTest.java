/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import net.forbric.kernel.TestFixtures.Fixture;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * The released mods that hook {@code ImmutableMap.builder()} in {@code GuiRenderer.<init>} — Create Fly's
 * {@code @WrapOperation} and SuperMartijn642's core lib's {@code @Inject} before it with a {@code LocalRef} to the renderer
 * list — against the genuine GuiRenderer. As NeoForge left it, the constructor makes no builder and both bind nothing.
 * Once the kernel builds the map in vanilla's shape (the pre-Mixin view: the vanilla twins, then the compat repair), each binds as written: its selector names the one constructor, the
 * constructor makes the call exactly once, and the core lib's list capture names one local there. No callback adapter
 * touches either mixin.
 *
 * <p>The same holds for the builder's LAST call: Physics Mod's {@code @Inject} at {@code Builder.buildOrThrow()} with
 * {@code locals = CAPTURE_FAILSOFT} takes the builder from the local vanilla keeps it in and puts its renderers there. The
 * kernel's constructor once built the map inside a helper, so it made {@code builder()} but no {@code buildOrThrow()}, and
 * that hook bound a constructor with no point in it.
 */
class GuiRendererBuilderAnchorTest {
	private static final String GUI = "net/minecraft/client/gui/render/GuiRenderer";
	private static final String BUILDER = "Lcom/google/common/collect/ImmutableMap;builder()Lcom/google/common/collect/ImmutableMap$Builder;";
	private static final String BUILD = "Lcom/google/common/collect/ImmutableMap$Builder;buildOrThrow()Lcom/google/common/collect/ImmutableMap;";

	private static List<ClassNode> releasedMixins() throws Exception {
		return List.of(CreateGuestMixinFixture.mixin("com/zurrtum/create/client/mixin/GuiRendererMixin"),
				CarpetMixinAdapterTest.from(Fixture.THIRD_PARTY, Path.of("build/compat-inputs/sweep90/mods/supermartijn642corelib-1.1.24b-fabric-mc26.2.jar"),
						"com/supermartijn642/core/mixin/GuiRendererMixin"));
	}

	/** GuiRenderer as the adapters see it in the game: the vanilla twins' PiP members, then the compat repair's builder. */
	private static ClassNode kernelShaped() {
		return CarpetMixinAdapterTest.target(GUI);
	}

	@Test void everyReleasedBuilderHookBindsTheConstructorTheKernelShaped() throws Exception {
		ClassNode gui = kernelShaped();
		for (ClassNode mixin : releasedMixins()) {
			List<MethodNode> hooks = builderHooks(mixin);
			assertFalse(hooks.isEmpty(), mixin.name);
			for (MethodNode hook : hooks) {
				List<MethodNode> bound = MixinTargetSelectors.bound(hook, gui);
				assertNotNull(bound, mixin.name);
				assertEquals(1, bound.size(), mixin.name);
				assertEquals("<init>", bound.getFirst().name);
				assertEquals(1, calls(bound.getFirst()).size(), mixin.name + ": the constructor makes the builder once, where the point names it");
				// A @Local capture there names one local: the core lib's LocalRef<List> is the constructor's renderer list.
				for (int p = 0; p < Type.getArgumentTypes(hook.desc).length; p++) {
					AnnotationNode local = MixinStubRebind.sugar(hook, p, MixinRetarget.LOCAL_SUGAR);
					if (local == null) continue;
					int point = bound.getFirst().instructions.indexOf(calls(bound.getFirst()).getFirst());
					assertEquals(3, MixinLocalOriginProof.slot(local, Type.getType("Ljava/util/List;"), bound.getFirst(), point), mixin.name);
				}
			}
			byte[] before = CarpetMixinAdapterTest.bytes(mixin);
			assertEquals(0, MixinCarrierCallbackAdapters.adapt(mixin, name -> name.equals(GUI) ? kernelShaped() : CarpetMixinAdapterTest.target(name),
					(family, name) -> CreateInjectionAdaptersTest.nativeTarget(name)), mixin.name + ": no adapter is written for any mod");
			assertArrayEquals(before, CarpetMixinAdapterTest.bytes(mixin), mixin.name);
		}
	}

	/**
	 * Physics Mod's hook at {@code buildOrThrow} binds the kernel-shaped constructor, finds its point there once, and the
	 * first local past the constructor's arguments at that point is the builder (what its CAPTURE_FAILSOFT handler takes).
	 */
	@Test void theReleasedHookAtTheBuildersLastCallFindsItWithTheBuilderLocal() throws Exception {
		ClassNode mixin = CarpetMixinAdapterTest.from(Fixture.THIRD_PARTY, Path.of("build/sweep80-mac/mods/physics-mod-3.2.4-mc-26.2-fabric.jar"),
				"net/diebuddies/mixins/MixinGuiRenderer");
		ClassNode gui = kernelShaped();
		List<MethodNode> hooks = hooks(mixin, BUILD);
		assertEquals(1, hooks.size(), "the released mixin hooks buildOrThrow once");
		MethodNode hook = hooks.getFirst();
		List<MethodNode> bound = MixinTargetSelectors.bound(hook, gui);
		assertNotNull(bound);
		assertEquals(1, bound.size());
		MethodNode init = bound.getFirst();
		assertEquals("<init>", init.name);
		List<MethodInsnNode> points = calls(init, BUILD);
		assertEquals(1, points.size(), "the constructor builds the map with buildOrThrow once, where the point names it");
		assertTrue(MixinFit.findsAPoint(MixinFit.injectorOf(hook), init));
		// CAPTURE_FAILSOFT hands the handler the locals past the target's arguments: the first is the builder.
		Type[] handler = Type.getArgumentTypes(hook.desc), target = Type.getArgumentTypes(init.desc);
		String captured = handler[target.length + 1].getDescriptor();
		assertEquals("Lcom/google/common/collect/ImmutableMap$Builder;", captured);
		int firstLocal = 1;
		for (Type argument : target) firstLocal += argument.getSize();
		int point = init.instructions.indexOf(points.getFirst());
		final int slot = firstLocal;
		assertTrue(init.localVariables.stream().anyMatch(local -> local.index == slot && local.desc.equals(captured)
				&& init.instructions.indexOf(local.start) <= point && point < init.instructions.indexOf(local.end)),
				"the builder is the first local past the arguments, live at buildOrThrow");
	}

	@Test void onTheConstructorNeoForgeLeftNoHookHasAPoint() throws Exception {
		ClassNode gui = CarpetMixinAdapterTest.raw(GUI);
		for (ClassNode mixin : releasedMixins()) for (MethodNode hook : builderHooks(mixin)) {
			List<MethodNode> bound = MixinTargetSelectors.bound(hook, gui);
			assertNotNull(bound, mixin.name);
			for (MethodNode constructor : bound) assertEquals(0, calls(constructor).size(), mixin.name);
		}
	}

	private static List<MethodNode> builderHooks(ClassNode mixin) {
		return hooks(mixin, BUILDER);
	}

	private static List<MethodNode> hooks(ClassNode mixin, String target) {
		List<MethodNode> hooks = new ArrayList<>();
		for (MethodNode method : mixin.methods) {
			AnnotationNode injector = MixinFit.injectorOf(method);
			if (injector != null && MixinFit.atNodes(injector).stream().anyMatch(at -> target.equals(MixinFit.value(at, "target")))) hooks.add(method);
		}
		return hooks;
	}

	private static List<MethodInsnNode> calls(MethodNode method) {
		return calls(method, BUILDER);
	}

	private static List<MethodInsnNode> calls(MethodNode method, String member) {
		List<MethodInsnNode> found = new ArrayList<>();
		for (var insn : method.instructions) if (insn instanceof MethodInsnNode call && ("L" + call.owner + ";" + call.name + call.desc).equals(member)) found.add(call);
		return found;
	}
}
