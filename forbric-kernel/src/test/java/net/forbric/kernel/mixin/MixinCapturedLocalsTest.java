/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

import javax.tools.ToolProvider;

import net.forbric.api.Ecosystem;
import net.forbric.kernel.TestFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

/**
 * Architectury's CLIENT_RIGHT_CLICK_AIR captures {@code (InteractionHand[], int, int, InteractionHand, ItemStack)} at
 * vanilla's second {@code ItemStack.isEmpty} in {@code Minecraft.startUseItem}. NeoForge keeps its
 * {@code InteractionKeyMappingTriggered} event in slot 5, between the hand and the held item: Mixin's check of the
 * capture failed, the kernel softened it to a skip, and the event never fired. Each captured local now reads the merged
 * slot that holds the same value.
 *
 * <p>The same holds at a point that is not a call: a capture at {@code @At("RETURN")} of {@code FogRenderer.setupFog}
 * lists {@code (float, float, FogType, Entity, FogData, float)}, and NeoForge keeps its chosen {@code FogEnvironment} in
 * slot 11, in front of the last float. Each native point pairs with the current one in its place when both bodies have as
 * many; every pair must prove the same slots.
 */
class MixinCapturedLocalsTest {
	private static final String MINECRAFT = "net/minecraft/client/Minecraft";
	private static final String FOG_RENDERER = "net/minecraft/client/renderer/fog/FogRenderer";
	private static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";
	private static final String AT = "Lorg/spongepowered/asm/mixin/injection/At;";
	private static final String LOCAL_CAPTURE = "Lorg/spongepowered/asm/mixin/injection/callback/LocalCapture;";
	private static final String CIR = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;";
	private static final String FIXTURE = "fixture/capturedlocals/Fog";

	@TempDir static Path work;

	@Test void architecturysRightClickAirReadsTheHeldItemPastNeoForgesEvent() throws Exception {
		ClassNode merged = full(TestFixtures.stagedBase(), MINECRAFT);
		ClassNode vanilla = full(TestFixtures.vanillaJar(), MINECRAFT);
		ClassNode mixin = architectury();
		assertEquals(1, MixinCapturedLocals.adapt(mixin, name -> name.equals(MINECRAFT) ? merged : null,
				(ecosystem, name) -> name.equals(MINECRAFT) ? vanilla : null));
		MethodNode handler = StagedFabricMixinFixture.method(mixin, "rightClickAir");
		assertNull(MixinFit.value(MixinFit.injectorOf(handler), "locals"), "the capture is gone");
		assertEquals(List.of(1, 2, 3, 4, 6), indices(handler, 1, 5), "array, length, index, hand — and the held item past the event in slot 5");
	}

	@Test void onVanillaTheCaptureStaysAsWritten() throws Exception {
		ClassNode vanilla = full(TestFixtures.vanillaJar(), MINECRAFT);
		ClassNode mixin = architectury();
		assertEquals(0, MixinCapturedLocals.adapt(mixin, name -> vanilla, (ecosystem, name) -> vanilla));
		assertNotNull(MixinFit.value(MixinFit.injectorOf(StagedFabricMixinFixture.method(mixin, "rightClickAir")), "locals"));
	}

	/** setupFog's return, captured as vanilla lists it: the last float is read past NeoForge's chosen environment. */
	@Test void aReturnCaptureReadsTheLastFloatPastTheCarriersEnvironment() throws Exception {
		ClassNode merged = full(TestFixtures.stagedBase(), FOG_RENDERER);
		ClassNode vanilla = full(TestFixtures.vanillaJar(), FOG_RENDERER);
		ClassNode mixin = fogMixin();
		assertEquals(1, MixinCapturedLocals.adapt(mixin, name -> name.equals(FOG_RENDERER) ? merged : null,
				(ecosystem, name) -> name.equals(FOG_RENDERER) ? vanilla : null));
		MethodNode handler = StagedFabricMixinFixture.method(mixin, "keepFogEnd");
		assertNull(MixinFit.value(MixinFit.injectorOf(handler), "locals"), "the capture is gone");
		assertEquals(List.of(6, 7, 8, 9, 10, 12), indices(handler, 6, 6),
				"partial tick, distance, fog type, entity, fog data — and the span past the chosen environment in slot 11");
	}

	@Test void onVanillaTheReturnCaptureStaysAsWritten() throws Exception {
		ClassNode vanilla = full(TestFixtures.vanillaJar(), FOG_RENDERER);
		ClassNode mixin = fogMixin();
		assertEquals(0, MixinCapturedLocals.adapt(mixin, name -> vanilla, (ecosystem, name) -> vanilla));
		assertNotNull(MixinFit.value(MixinFit.injectorOf(StagedFabricMixinFixture.method(mixin, "keepFogEnd")), "locals"));
	}

	/** Two returns on each side, the carrier's local in front of the span at both: one mapping, proved at each pair. */
	@Test void everyReturnPairProvesTheSameSlots() throws Exception {
		ClassNode before = compile("native-pairs", """
				  float start=scale(distance);
				  float span=scale(start);
				  if(near)return start;
				  return span;
				""");
		ClassNode after = compile("merged-pairs", """
				  float start=scale(distance);
				  Object chosen=choose();
				  float span=scale(start);
				  if(near&&chosen!=null)return start;
				  return span;
				""");
		assertEquals(2, returns(before));
		assertEquals(2, returns(after));
		ClassNode mixin = endMixin(-1, Type.FLOAT_TYPE, Type.FLOAT_TYPE);
		assertEquals(1, adapt(mixin, before, after));
		assertEquals(List.of(3, 5), indices(StagedFabricMixinFixture.method(mixin, "hook"), 3, 2), "start, and the span past the carrier's local");
	}

	/** A return the carrier added: the native returns no longer pair one to one, and the capture stays as written. */
	@Test void aReturnTheCarrierAddedLeavesTheCaptureAsWritten() throws Exception {
		ClassNode before = compile("native-added", """
				  float start=scale(distance);
				  float span=scale(start);
				  if(near)return start;
				  return span;
				""");
		ClassNode after = compile("merged-added", """
				  float start=scale(distance);
				  Object chosen=choose();
				  if(chosen==null)return 0f;
				  float span=scale(start);
				  if(near)return start;
				  return span;
				""");
		assertEquals(3, returns(after));
		ClassNode every = endMixin(-1, Type.FLOAT_TYPE, Type.FLOAT_TYPE);
		assertEquals(0, adapt(every, before, after));
		assertNotNull(MixinFit.value(MixinFit.injectorOf(StagedFabricMixinFixture.method(every, "hook")), "locals"));
		// One return named by its ordinal: the n-th return of each body is not the same return once the carrier added one.
		ClassNode last = endMixin(1, Type.FLOAT_TYPE, Type.FLOAT_TYPE);
		assertEquals(0, adapt(last, before, after));
		assertNotNull(MixinFit.value(MixinFit.injectorOf(StagedFabricMixinFixture.method(last, "hook")), "locals"));
	}

	/** The captured value sits in one slot at the first return and another at the second: no one index reads it at both. */
	@Test void returnsThatDisagreeOnTheSlotLeaveTheCaptureAsWritten() throws Exception {
		ClassNode before = compile("native-disagree", """
				  if(near){float start=scale(distance);return start;}
				  float start=scale(distance);
				  return start+1f;
				""");
		ClassNode after = compile("merged-disagree", """
				  if(near){float start=scale(distance);return start;}
				  Object chosen=choose();
				  float start=scale(distance);
				  return chosen==null?0f:start+1f;
				""");
		assertEquals(2, returns(before));
		assertEquals(2, returns(after));
		ClassNode mixin = endMixin(-1, Type.FLOAT_TYPE);
		assertEquals(0, adapt(mixin, before, after));
		assertNotNull(MixinFit.value(MixinFit.injectorOf(StagedFabricMixinFixture.method(mixin, "hook")), "locals"));
	}

	/** Any point that is not a call pairs the same way: a field write. Shifted off it, Mixin reads elsewhere: left alone. */
	@Test void aFieldWriteCapturePairsTooUnlessShifted() throws Exception {
		ClassNode before = compile("native-field", """
				  float start=scale(distance);
				  float span=scale(start);
				  total=span;
				  return span;
				""");
		ClassNode after = compile("merged-field", """
				  float start=scale(distance);
				  Object chosen=choose();
				  float span=scale(start);
				  total=span;
				  return chosen==null?0f:span;
				""");
		ClassNode written = fieldMixin(false);
		assertEquals(1, adapt(written, before, after));
		assertEquals(List.of(3, 5), indices(StagedFabricMixinFixture.method(written, "hook"), 3, 2), "start, and the span past the carrier's local");
		ClassNode shifted = fieldMixin(true);
		assertEquals(0, adapt(shifted, before, after));
		assertNotNull(MixinFit.value(MixinFit.injectorOf(StagedFabricMixinFixture.method(shifted, "hook")), "locals"));
	}

	private static ClassNode fieldMixin(boolean shifted) {
		ClassNode mixin = endMixin(-1, Type.FLOAT_TYPE, Type.FLOAT_TYPE);
		AnnotationNode at = MixinFit.atNodes(MixinFit.injectorOf(StagedFabricMixinFixture.method(mixin, "hook"))).getFirst();
		at.values = new ArrayList<>(List.of("value", "FIELD", "target", "L" + FIXTURE + ";total:F", "opcode", Opcodes.PUTFIELD));
		if (shifted) at.values.addAll(List.of("shift", new String[] {"Lorg/spongepowered/asm/mixin/injection/At$Shift;", "AFTER"}));
		return mixin;
	}

	private static int adapt(ClassNode mixin, ClassNode before, ClassNode after) {
		return MixinCapturedLocals.adapt(mixin, name -> name.equals(FIXTURE) ? after : null, (ecosystem, name) -> name.equals(FIXTURE) ? before : null);
	}

	private static List<Integer> indices(MethodNode handler, int from, int count) {
		List<Integer> indices = new ArrayList<>();
		for (int p = from; p < from + count; p++) indices.add((Integer) MixinFit.value(handler.invisibleParameterAnnotations[p].getFirst(), "index"));
		return indices;
	}

	private static int returns(ClassNode owner) {
		int count = 0;
		for (AbstractInsnNode instruction : StagedFabricMixinFixture.method(owner, "end").instructions)
			if (instruction.getOpcode() >= Opcodes.IRETURN && instruction.getOpcode() <= Opcodes.RETURN) count++;
		return count;
	}

	/** {@code fixture.capturedlocals.Fog} with {@code float end(float distance, boolean near)} of the given body. */
	private static ClassNode compile(String label, String body) throws Exception {
		Path source = Files.createDirectories(work.resolve(label).resolve("src/fixture/capturedlocals")).resolve("Fog.java");
		Path classes = Files.createDirectories(work.resolve(label).resolve("classes"));
		Files.writeString(source, "package fixture.capturedlocals;\npublic class Fog {\n float total;\n static float scale(float v){return v*2f;}\n"
				+ " static Object choose(){return new Object();}\n public float end(float distance,boolean near){\n" + body + " }\n}\n");
		assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none", "-g", "--release", "21", "-d", classes.toString(), source.toString()));
		ClassNode node = new ClassNode();
		new ClassReader(Files.readAllBytes(classes.resolve(FIXTURE + ".class"))).accept(node, ClassReader.SKIP_FRAMES);
		return node;
	}

	/** A Fabric mixin on the fixture: {@code @Inject(method="end", at=@At("RETURN"[, ordinal]), locals=CAPTURE_FAILHARD)}. */
	private static ClassNode endMixin(int ordinal, Type... captured) {
		StringBuilder desc = new StringBuilder("(FZ").append(CIR);
		for (Type type : captured) desc.append(type.getDescriptor());
		return mixin("fixture/capturedlocals/mixin/FogMixin", FIXTURE, "end", ordinal, "hook", desc.append(")V").toString());
	}

	/** The shape of a guest capturing setupFog's locals at its return, as vanilla 26.2 lists them. */
	private static ClassNode fogMixin() {
		return mixin("fixture/capturedlocals/mixin/FogRendererMixin", FOG_RENDERER, "setupFog", -1, "keepFogEnd",
				"(Lnet/minecraft/client/Camera;ILnet/minecraft/client/DeltaTracker;FLnet/minecraft/client/multiplayer/ClientLevel;" + CIR
						+ "FFLnet/minecraft/world/level/material/FogType;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/fog/FogData;F)V");
	}

	private static ClassNode mixin(String name, String target, String method, int ordinal, String handlerName, String handlerDesc) {
		ClassNode mixin = new ClassNode();
		mixin.version = Opcodes.V21;
		mixin.name = name;
		mixin.superName = "java/lang/Object";
		AnnotationNode type = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		type.values = new ArrayList<>(List.of("value", new ArrayList<>(List.of(Type.getObjectType(target)))));
		mixin.invisibleAnnotations = new ArrayList<>(List.of(type));
		AnnotationNode at = new AnnotationNode(AT);
		at.values = new ArrayList<>(List.of("value", "RETURN"));
		if (ordinal >= 0) at.values.addAll(List.of("ordinal", ordinal));
		AnnotationNode inject = new AnnotationNode(INJECT);
		inject.values = new ArrayList<>(List.of("method", new ArrayList<>(List.of(method)), "at", new ArrayList<>(List.of(at)),
				"locals", new String[] {LOCAL_CAPTURE, "CAPTURE_FAILHARD"}));
		MethodNode handler = new MethodNode(Opcodes.ACC_PRIVATE, handlerName, handlerDesc, null, null);
		handler.visibleAnnotations = new ArrayList<>(List.of(inject));
		mixin.methods = new ArrayList<>(List.of(handler));
		MixinStubRebind.noteEcosystem(name, Ecosystem.FABRIC);
		return mixin;
	}

	private static ClassNode architectury() throws Exception {
		Path jar = Path.of("run/client-popular/mods/architectury-fabric-21.1.10.jar");
		TestFixtures.require(TestFixtures.Fixture.THIRD_PARTY, Files.isRegularFile(jar), "popular Architectury fixture");
		ClassNode mixin;
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			mixin = MixinFit.parse(zip.getInputStream(zip.getEntry("dev/architectury/mixin/fabric/client/MixinMinecraft.class")).readAllBytes());
		}
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
		return mixin;
	}

	private static ClassNode full(Path jar, String name) throws Exception {
		TestFixtures.requireFile(TestFixtures.Fixture.STAGED, jar, "game jar");
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			ClassNode node = new ClassNode();
			new ClassReader(zip.getInputStream(zip.getEntry(name + ".class")).readAllBytes()).accept(node, ClassReader.SKIP_FRAMES);
			return node;
		}
	}
}
