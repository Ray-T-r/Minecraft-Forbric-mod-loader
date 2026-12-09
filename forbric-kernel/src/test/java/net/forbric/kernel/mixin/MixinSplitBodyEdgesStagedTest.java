/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import net.forbric.api.Ecosystem;
import net.forbric.kernel.transform.LambdaInvocationThunkInjector;

/**
 * {@code MixinSplitBodyEdges} on NeoForge's own {@code Hud}, as Mixin sees it (the vanilla twins given back), against vanilla's.
 *
 * <p>Vanilla's {@code extractHotbarAndDecorations} is a twin nothing calls; NeoForge registers its work in {@code
 * registerVanillaLayers} as eleven layers in a row, between the camera decorations and the status effects. A guest written
 * as minimega's {@code HudMixin} is — a cancellable start and an end of that method, and a {@code @WrapMethod} gate around
 * {@code extractPlayerHealth} (the dispatcher NeoForge draws as four layers) — lands on the first and last of those layers
 * and on the first health piece. With {@code -Dforbric.splitBodyEdges.layers=off} the edges stay unmoved; with {@code
 * -Dforbric.splitBodyEdges.wrapMethod=off} the gate does.
 */
class MixinSplitBodyEdgesStagedTest {
	private static final String HUD = "net/minecraft/client/gui/Hud";
	private static final String GRAPHICS = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;";
	private static final String DELTA = "Lnet/minecraft/client/DeltaTracker;";
	private static final String CALLBACK = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";
	private static final String OPERATION = "com/llamalad7/mixinextras/injector/wrapoperation/Operation";
	private static final String MIXIN = "org/example/hudgate/HudGateMixin";
	/** The layers NeoForge's registerVanillaLayers registers vanilla's hotbar-and-decorations work as, in its order. */
	private static final List<String> LAYERS = List.of("extractHotbar", "lambda$registerVanillaLayers$3", "lambda$registerVanillaLayers$4",
			"lambda$registerVanillaLayers$5", "lambda$registerVanillaLayers$6", "lambda$registerVanillaLayers$7",
			"extractContextualInfoBarBackground", "extractExperienceLevel", "extractContextualInfoBar", "maybeExtractSelectedItemName",
			"maybeExtractSpectatorTooltip");

	@AfterEach
	void reset() {
		System.clearProperty(MixinSplitBodyEdges.LAYERS_PROPERTY);
		System.clearProperty(MixinSplitBodyEdges.WRAP_METHOD_PROPERTY);
		MixinStubRebind.forget();
	}

	@Test
	void theRegisteredLayersAreTheTwinsPiecesInNeoForgesOrder() throws Exception {
		ClassNode hud = StagedFabricMixinFixture.game(HUD, false), vanilla = StagedFabricMixinFixture.game(HUD, true);
		MethodNode twin = method(hud, "extractHotbarAndDecorations", "(" + GRAPHICS + DELTA + ")V");
		assertNull(CarrierHelpers.dispatchedHelpers(hud, twin), "the twin is vanilla's whole body, no dispatcher");
		List<MethodNode> pieces = MixinSplitBodyEdges.pieces(hud, twin, Ecosystem.FABRIC, references(vanilla));
		assertNotNull(pieces, "NeoForge's HUD layers are the pieces of vanilla's hotbar and decorations");
		assertEquals(LAYERS, pieces.stream().map(p -> p.name).toList());
	}

	/**
	 * In the game, COREMOD's {@link LambdaInvocationThunkInjector} runs before Mixin sees {@code Hud} and rewrites each
	 * virtual {@code this::layer} handle in {@code registerVanillaLayers} to a synthetic forwarding thunk of the same
	 * descriptor. Those thunks must not disguise themselves as extra carrier layers between the real pieces.
	 */
	@Test
	void theRegisteredLayersSurviveLambdaInvocationThunks() throws Exception {
		ClassNode raw = StagedFabricMixinFixture.game(HUD, false), vanilla = StagedFabricMixinFixture.game(HUD, true);
		byte[] thunkedBytes = new LambdaInvocationThunkInjector().transform(HUD.replace('/', '.'), StagedFabricMixinFixture.bytes(raw), null);
		ClassNode hud = MixinFit.parse(thunkedBytes);
		long thunks = hud.methods.stream().filter(m -> LambdaInvocationThunkInjector.isThunk(HUD, m)).count();
		assertTrue(thunks > 0, "expected LambdaInvocationThunkInjector to materialize Hud's virtual method references");
		MethodNode twin = method(hud, "extractHotbarAndDecorations", "(" + GRAPHICS + DELTA + ")V");
		List<MethodNode> pieces = MixinSplitBodyEdges.pieces(hud, twin, Ecosystem.FABRIC, references(vanilla));
		assertNotNull(pieces, "Hud's registered layers must still be recognized after LambdaInvocationThunkInjector (" + thunks + " thunks)");
		assertEquals(LAYERS, pieces.stream().map(p -> p.name).toList());

		ClassNode mixin = minimegaShaped();
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		assertEquals("extractHotbar(" + GRAPHICS + DELTA + ")V", landing(mixin, "r", hud, vanilla));
		assertEquals("maybeExtractSpectatorTooltip(" + GRAPHICS + DELTA + ")V", landing(mixin, "t", hud, vanilla));
		assertEquals("extractHealthLevel(" + GRAPHICS + ")V", landing(mixin, "renderHearts", hud, vanilla));
	}

	@Test
	void minimegasShapeLandsOnTheFirstAndLastLayerAndTheFirstHealthPiece() throws Exception {
		ClassNode hud = StagedFabricMixinFixture.game(HUD, false), vanilla = StagedFabricMixinFixture.game(HUD, true);
		ClassNode mixin = minimegaShaped();
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		assertEquals("extractHotbar(" + GRAPHICS + DELTA + ")V", landing(mixin, "r", hud, vanilla));
		assertEquals("maybeExtractSpectatorTooltip(" + GRAPHICS + DELTA + ")V", landing(mixin, "t", hud, vanilla));
		assertEquals("extractHealthLevel(" + GRAPHICS + ")V", landing(mixin, "renderHearts", hud, vanilla));

		System.setProperty(MixinSplitBodyEdges.LAYERS_PROPERTY, "off");
		assertNull(landing(mixin, "r", hud, vanilla));
		assertNull(landing(mixin, "t", hud, vanilla));
		assertEquals("extractHealthLevel(" + GRAPHICS + ")V", landing(mixin, "renderHearts", hud, vanilla));
		System.clearProperty(MixinSplitBodyEdges.LAYERS_PROPERTY);

		System.setProperty(MixinSplitBodyEdges.WRAP_METHOD_PROPERTY, "off");
		assertNull(landing(mixin, "renderHearts", hud, vanilla));
		assertEquals("extractHotbar(" + GRAPHICS + DELTA + ")V", landing(mixin, "r", hud, vanilla));
	}

	/** A wrapper that does anything after it proceeds, or proceeds with other values, is no gate and stays. */
	@Test
	void aWrapperThatIsNoGateStays() throws Exception {
		ClassNode hud = StagedFabricMixinFixture.game(HUD, false), vanilla = StagedFabricMixinFixture.game(HUD, true);
		ClassNode mixin = minimegaShaped();
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		MethodNode hearts = method(mixin, "renderHearts", "(" + GRAPHICS + "L" + OPERATION + ";)V");
		// …then draws over what it let run: work after the call is work after the method's, which a start cannot place.
		hearts.instructions.insertBefore(hearts.instructions.getLast(), new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Thread",
				"onSpinWait", "()V", false));
		assertNull(landing(mixin, "renderHearts", hud, vanilla));
		ClassNode passesNull = minimegaShaped();
		MethodNode other = method(passesNull, "renderHearts", "(" + GRAPHICS + "L" + OPERATION + ";)V");
		for (var insn : other.instructions) {
			if (insn instanceof VarInsnNode load && load.var == 1) {
				other.instructions.set(load, new InsnNode(Opcodes.ACONST_NULL));
				break;
			}
		}
		assertNull(landing(passesNull, "renderHearts", hud, vanilla));
	}

	private static String landing(ClassNode mixin, String handler, ClassNode hud, ClassNode vanilla) {
		MethodNode m = mixin.methods.stream().filter(x -> x.name.equals(handler)).findFirst().orElseThrow();
		MethodNode piece = MixinSplitBodyEdges.destination(mixin, m, hud, references(vanilla));
		return piece == null ? null : piece.name + piece.desc;
	}

	private static BiFunction<Ecosystem, String, ClassNode> references(ClassNode vanilla) {
		return (ecosystem, name) -> ecosystem == Ecosystem.FABRIC && name.equals(HUD) ? vanilla : null;
	}

	private static MethodNode method(ClassNode owner, String name, String desc) {
		return owner.methods.stream().filter(m -> m.name.equals(name) && m.desc.equals(desc)).findFirst().orElseThrow();
	}

	/**
	 * minimega's HudMixin as far as this rule reads it: {@code r}, a cancellable start of {@code extractHotbarAndDecorations};
	 * {@code renderHearts}, a {@code @WrapMethod} of {@code extractPlayerHealth} that proceeds with its own argument and returns;
	 * and {@code t}, an end of {@code extractHotbarAndDecorations} (Farmer's Delight's shape).
	 */
	private static ClassNode minimegaShaped() {
		ClassNode mixin = new ClassNode();
		mixin.version = Opcodes.V21;
		mixin.access = Opcodes.ACC_PUBLIC;
		mixin.name = MIXIN;
		mixin.superName = "java/lang/Object";
		AnnotationNode target = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		target.values = new ArrayList<>(List.of("value", new ArrayList<>(List.of(Type.getObjectType(HUD)))));
		mixin.invisibleAnnotations = new ArrayList<>(List.of(target));
		mixin.methods.add(inject("r", "extractHotbarAndDecorations", "HEAD", true));
		mixin.methods.add(inject("t", "extractHotbarAndDecorations", "TAIL", false));
		MethodNode hearts = new MethodNode(Opcodes.ASM9, 0, "renderHearts", "(" + GRAPHICS + "L" + OPERATION + ";)V", null, null);
		AnnotationNode wrap = new AnnotationNode("Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;");
		wrap.values = new ArrayList<>(List.of("method", new ArrayList<>(List.of("extractPlayerHealth"))));
		hearts.visibleAnnotations = new ArrayList<>(List.of(wrap));
		hearts.instructions.add(new VarInsnNode(Opcodes.ALOAD, 2));
		hearts.instructions.add(new InsnNode(Opcodes.ICONST_1));
		hearts.instructions.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"));
		hearts.instructions.add(new InsnNode(Opcodes.DUP));
		hearts.instructions.add(new InsnNode(Opcodes.ICONST_0));
		hearts.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
		hearts.instructions.add(new InsnNode(Opcodes.AASTORE));
		hearts.instructions.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, OPERATION, "call", "([Ljava/lang/Object;)Ljava/lang/Object;", true));
		hearts.instructions.add(new InsnNode(Opcodes.POP));
		hearts.instructions.add(new InsnNode(Opcodes.RETURN));
		mixin.methods.add(hearts);
		return mixin;
	}

	private static MethodNode inject(String name, String method, String at, boolean cancellable) {
		MethodNode handler = new MethodNode(Opcodes.ASM9, 0, name, "(" + GRAPHICS + DELTA + CALLBACK + ")V", null, null);
		AnnotationNode inject = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");
		AnnotationNode point = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		point.values = new ArrayList<>(List.of("value", at));
		inject.values = new ArrayList<>(List.of("method", new ArrayList<>(List.of(method)), "at", new ArrayList<>(List.of(point))));
		if (cancellable) {
			inject.values.add("cancellable");
			inject.values.add(Boolean.TRUE);
		}
		handler.visibleAnnotations = new ArrayList<>(List.of(inject));
		handler.instructions.add(new InsnNode(Opcodes.RETURN));
		return handler;
	}
}
