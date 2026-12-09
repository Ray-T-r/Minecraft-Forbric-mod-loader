package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;
import net.forbric.api.Ecosystem;

/**
 * Structural tests for {@code crop-growth-twin-dead-wrap}: a {@code @WrapOperation} attached only to an uncalled
 * vanilla twin whose guarded guest-interface answer is already asked natively through an overriding virtual hook on the
 * live sibling method's identical branch.
 *
 * <p>Uses a synthetic fixture carrying the shipped {@code CropBlock#getGrowthSpeed} uncalled-methods row (so zero staged
 * jars are needed) and exercises both {@link MixinFit} and {@link FinalMixinApplications}, plus the four structural
 * negative controls (different guest descriptor, final target hook, guard not from receiver, live sibling decides a
 * different branch) and the {@code -Dforbric.mixinFit.liveness=off} switch.
 */
@ResourceLock("ModCatalog")
@ResourceLock("system-properties")
class NativeHookOverridesTest {
	private static final String CROP = "net/minecraft/world/level/block/CropBlock";
	private static final String BLOCK = "net/minecraft/world/level/block/Block";
	private static final String BLOCK_EXT = "net/neoforged/neoforge/common/extensions/IBlockExtension";
	private static final String STATE = "net/minecraft/world/level/block/state/BlockState";
	private static final String STATE_EXT = "net/neoforged/neoforge/common/extensions/IBlockStateExtension";
	private static final String WORLD = "net/minecraft/world/level/BlockGetter";
	private static final String POS = "net/minecraft/core/BlockPos";
	private static final String SERVER_LEVEL = "net/minecraft/server/level/ServerLevel";
	private static final String RANDOM = "net/minecraft/util/RandomSource";
	private static final String PROP = "net/minecraft/world/level/block/state/properties/Property";
	private static final String GUEST_HOOK = "guest/FarmHook";
	private static final String MIXIN = "guest/CropHookMixin";
	private static final String CONFIG = "crophook.mixins.json";

	private static final String TWIN_DESC = "(L" + BLOCK + ";L" + WORLD + ";L" + POS + ";)F";
	private static final String LIVE_DESC = "(L" + STATE + ";L" + WORLD + ";L" + POS + ";)F";
	private static final String RANDOM_TICK_DESC = "(L" + STATE + ";L" + SERVER_LEVEL + ";L" + POS + ";L" + RANDOM + ";)V";
	private static final String MOISTURE_DESC = "(L" + PROP + ";Ljava/lang/Comparable;)Ljava/lang/Comparable;";
	private static final String STATE_FERTILE_DESC = "(L" + WORLD + ";L" + POS + ";)Z";
	private static final String BLOCK_FERTILE_DESC = "(L" + STATE + ";L" + WORLD + ";L" + POS + ";)Z";
	private static final String CAN_SUSTAIN_DESC = "(L" + STATE + ";L" + WORLD + ";L" + POS + ";)Z";
	private static final String HANDLER_DESC = "(L" + STATE + ";L" + PROP
			+ ";Ljava/lang/Comparable;Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;L" + BLOCK + ";L" + WORLD
			+ ";L" + POS + ";)Ljava/lang/Comparable;";

	@BeforeEach @AfterEach
	void reset() {
		System.clearProperty(MixinFit.LIVENESS_PROPERTY);
		MixinStubRebind.forget();
		MergedBaseUncalledMethods.forgetGuests();
		MixinCompatibility.reset();
		CompatibilityFindings.reset();
		MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned(CONFIG, "crophook", Ecosystem.FABRIC)));
	}

	@Test void deadTwinWrapWhoseGuardedAnswerIsAskedNativelyCarriesNativeHookEvidenceInMixinFit() {
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		Map<String, byte[]> classes = syntheticWorld(BLOCK_FERTILE_DESC, false, false, 3.0f);
		byte[] mixin = wrapMixin(BLOCK_FERTILE_DESC, true);
		MixinFit.Result fit = MixinFit.evaluate(mixin, resolver(classes), NativeHookOverridesTest::isGame);

		assertEquals(MixinFit.Verdict.PARTIAL, fit.verdict(), fit.unresolved().toString());
		assertEquals(1, fit.unresolved().size(), fit.unresolved().toString());
		String line = fit.unresolved().getFirst();
		assertTrue(line.startsWith("@WrapOperation target CropBlock.getGrowthSpeed never runs:"), line);
		assertTrue(line.contains("its guarded answer " + GUEST_HOOK + "#isFertile" + BLOCK_FERTILE_DESC
				+ " is asked natively: every " + GUEST_HOOK + " that is a " + BLOCK + " overrides "
				+ BLOCK + "#isFertile" + BLOCK_FERTILE_DESC + " (same name and descriptor)"), line);
		assertTrue(line.contains("not carried: canSustain, the original value"), line);
	}

	@Test void livenessOffCountsTheDeadTwinWrapAsFit() {
		System.setProperty(MixinFit.LIVENESS_PROPERTY, "off");
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		Map<String, byte[]> classes = syntheticWorld(BLOCK_FERTILE_DESC, false, false, 3.0f);
		MixinFit.Result fit = MixinFit.evaluate(wrapMixin(BLOCK_FERTILE_DESC, true), resolver(classes), NativeHookOverridesTest::isGame);
		assertEquals(MixinFit.Verdict.FIT, fit.verdict(), fit.unresolved().toString());
	}

	@Test void finalLedgerKeepsSuspectedAndAppendsNativeHookEvidence() {
		Map<String, byte[]> classes = syntheticWorld(BLOCK_FERTILE_DESC, false, false, 3.0f);
		byte[] mixinBytes = wrapMixin(BLOCK_FERTILE_DESC, true);
		MixinCompatibility.rememberOriginalConfig(CONFIG, ("{\"required\":true,\"package\":\"guest\","
				+ "\"mixins\":[\"CropHookMixin\"],\"injectors\":{\"defaultRequire\":1}}").getBytes(StandardCharsets.UTF_8));
		ClassNode mixinNode = MixinFit.parse(mixinBytes);
		FinalMixinApplications.remember(mixinNode);

		// Post-Mixin CropBlock: twin calls the merged wrapOperation handler; live sibling still calls isFertile.
		ClassNode wovenCrop = MixinFit.parse(classes.get(CROP));
		String mergedName = "wrapOperation$zzi000$crophook$wrapMoisture";
		MethodNode mergedHandler = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, mergedName, HANDLER_DESC, null, null);
		mergedHandler.visibleAnnotations = List.of(annotation("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;", "mixin", MIXIN.replace('/', '.')));
		mergedHandler.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		mergedHandler.instructions.add(new InsnNode(Opcodes.ARETURN));
		wovenCrop.methods.add(mergedHandler);
		MethodNode twin = wovenCrop.methods.stream().filter(m -> m.name.equals("getGrowthSpeed") && m.desc.equals(TWIN_DESC)).findFirst().orElseThrow();
		// Replace the getValueOrElse call in twin with a call to mergedHandler (as Mixin does at weave time).
		for (var insn = twin.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn instanceof MethodInsnNode call && call.name.equals("getValueOrElse")) {
				twin.instructions.insertBefore(call, new InsnNode(Opcodes.ACONST_NULL));
				twin.instructions.insertBefore(call, new VarInsnNode(Opcodes.ALOAD, 0));
				twin.instructions.insertBefore(call, new VarInsnNode(Opcodes.ALOAD, 1));
				twin.instructions.insertBefore(call, new VarInsnNode(Opcodes.ALOAD, 2));
				twin.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, CROP, mergedName, HANDLER_DESC, false));
				break;
			}
		}
		ClassWriter w = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		wovenCrop.accept(w);
		try {
			NativeHookOverrides.classResolverForTest(resolver(classes), NativeHookOverridesTest::isGame);
			FinalMixinApplications.observe(CROP.replace('/', '.'), w.toByteArray(),
					(mx, name, desc) -> List.of(new FinalMixinApplications.Renamed(mergedName, desc)));
		} finally {
			NativeHookOverrides.classResolverForTest(null, null);
		}
		CompatibilityFinding row = CompatibilityFindings.all().stream()
				.filter(f -> f.id().startsWith("mixin-injector:")).findFirst()
				.orElseThrow(() -> new AssertionError(CompatibilityFindings.all().toString()));
		assertEquals(CompatibilityFinding.Confidence.SUSPECTED, row.confidence(), "approximation must never promote to RESOLVED: " + row);
		assertTrue(row.evidence().stream().anyMatch(e -> e.contains("asked natively")
				&& e.contains(BLOCK + "#isFertile" + BLOCK_FERTILE_DESC)), row.evidence().toString());
	}

	/** Arbitrary non-Minecraft names ({@code game/Crop}, {@code game/Block}, {@code game/State}, {@code guest/G}) prove the trigger is purely structural. */
	@Test void arbitraryGameAndGuestClassNamesMatchStructurally(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
		String crop = "game/Crop", block = "game/Block", state = "game/State", guest = "guest/G", mx = "guest/CropMixin";
		String twinDesc = "(L" + block + ";)F", liveDesc = "(L" + state + ";)F", fertileDesc = "(L" + state + ";)Z";
		String moistDesc = "()Ljava/lang/Comparable;";
		String handlerDesc = "(L" + state + ";Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;L" + block + ";)Ljava/lang/Comparable;";
		java.nio.file.Path extra = tmp.resolve("extra-uncalled.txt");
		java.nio.file.Files.writeString(extra, crop + "#speed" + twinDesc + " | FABRIC | " + crop + "#tick()V\n", StandardCharsets.UTF_8);
		System.setProperty(MergedBaseUncalledMethods.EXTRA_PROPERTY, extra.toString());
		MergedBaseUncalledMethods.reloadForTest();
		try {
			MixinStubRebind.noteEcosystem(mx, Ecosystem.FABRIC);
			Map<String, byte[]> map = new LinkedHashMap<>();
			// game/Crop
			ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
			cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, crop, null, "java/lang/Object", null);
			MethodVisitor tick = cw.visitMethod(Opcodes.ACC_PUBLIC, "tick", "()V", null, null);
			tick.visitCode(); tick.visitInsn(Opcodes.ACONST_NULL);
			tick.visitMethodInsn(Opcodes.INVOKESTATIC, crop, "speed", liveDesc, false);
			tick.visitInsn(Opcodes.POP); tick.visitInsn(Opcodes.RETURN); tick.visitMaxs(0, 0); tick.visitEnd();
			MethodVisitor twin = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "speed", twinDesc, null, null);
			twin.visitCode(); twin.visitInsn(Opcodes.FCONST_1); twin.visitVarInsn(Opcodes.FSTORE, 1);
			twin.visitInsn(Opcodes.ACONST_NULL);
			twin.visitMethodInsn(Opcodes.INVOKEVIRTUAL, state, "moisture", moistDesc, false);
			twin.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Integer");
			twin.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false);
			Label skip1 = new Label(); twin.visitJumpInsn(Opcodes.IFLE, skip1);
			twin.visitLdcInsn(3.0f); twin.visitVarInsn(Opcodes.FSTORE, 1);
			twin.visitLabel(skip1); twin.visitVarInsn(Opcodes.FLOAD, 1); twin.visitInsn(Opcodes.FRETURN); twin.visitMaxs(0, 0); twin.visitEnd();
			MethodVisitor live = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "speed", liveDesc, null, null);
			live.visitCode(); live.visitInsn(Opcodes.FCONST_1); live.visitVarInsn(Opcodes.FSTORE, 2);
			live.visitVarInsn(Opcodes.ALOAD, 0);
			live.visitMethodInsn(Opcodes.INVOKEVIRTUAL, state, "fertile", "()Z", false);
			Label skip2 = new Label(); live.visitJumpInsn(Opcodes.IFEQ, skip2);
			live.visitLdcInsn(3.0f); live.visitVarInsn(Opcodes.FSTORE, 2);
			live.visitLabel(skip2); live.visitVarInsn(Opcodes.FLOAD, 2); live.visitInsn(Opcodes.FRETURN); live.visitMaxs(0, 0); live.visitEnd();
			cw.visitEnd(); map.put(crop, cw.toByteArray());
			// game/State: getBlock() -> Block, fertile() -> this.getBlock().fertile(this)
			ClassWriter sw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
			sw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, state, null, "java/lang/Object", null);
			MethodVisitor gb = sw.visitMethod(Opcodes.ACC_PUBLIC, "getBlock", "()L" + block + ";", null, null);
			gb.visitCode(); gb.visitInsn(Opcodes.ACONST_NULL); gb.visitInsn(Opcodes.ARETURN); gb.visitMaxs(0, 0); gb.visitEnd();
			MethodVisitor sf = sw.visitMethod(Opcodes.ACC_PUBLIC, "fertile", "()Z", null, null);
			sf.visitCode(); sf.visitVarInsn(Opcodes.ALOAD, 0);
			sf.visitMethodInsn(Opcodes.INVOKEVIRTUAL, state, "getBlock", "()L" + block + ";", false);
			sf.visitVarInsn(Opcodes.ALOAD, 0);
			sf.visitMethodInsn(Opcodes.INVOKEVIRTUAL, block, "fertile", fertileDesc, false);
			sf.visitInsn(Opcodes.IRETURN); sf.visitMaxs(0, 0); sf.visitEnd();
			sw.visitEnd(); map.put(state, sw.toByteArray());
			// game/Block: non-final fertile(State)Z
			ClassWriter bw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
			bw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, block, null, "java/lang/Object", null);
			MethodVisitor bf = bw.visitMethod(Opcodes.ACC_PUBLIC, "fertile", fertileDesc, null, null);
			bf.visitCode(); bf.visitInsn(Opcodes.ICONST_0); bf.visitInsn(Opcodes.IRETURN); bf.visitMaxs(0, 0); bf.visitEnd();
			bw.visitEnd(); map.put(block, bw.toByteArray());
			// guest/G: interface declaring abstract fertile(State)Z
			ClassWriter gw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
			gw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, guest, null, "java/lang/Object", null);
			gw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "fertile", fertileDesc, null, null).visitEnd();
			gw.visitEnd(); map.put(guest, gw.toByteArray());
			// guest/CropMixin
			ClassWriter mw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
			mw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, mx, null, "java/lang/Object", null);
			AnnotationVisitor mAnn = mw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
			AnnotationVisitor tArr = mAnn.visitArray("targets"); tArr.visit(null, crop.replace('/', '.')); tArr.visitEnd(); mAnn.visitEnd();
			MethodVisitor hm = mw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "wrap", handlerDesc, null, null);
			AnnotationVisitor wAnn = hm.visitAnnotation("Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;", true);
			AnnotationVisitor mArr = wAnn.visitArray("method"); mArr.visit(null, "speed" + twinDesc); mArr.visitEnd();
			AnnotationVisitor aArr = wAnn.visitArray("at");
			AnnotationVisitor at = aArr.visitAnnotation(null, "Lorg/spongepowered/asm/mixin/injection/At;");
			at.visit("value", "INVOKE"); at.visit("target", "L" + state + ";moisture" + moistDesc); at.visitEnd(); aArr.visitEnd(); wAnn.visitEnd();
			hm.visitCode();
			hm.visitVarInsn(Opcodes.ALOAD, 1); hm.visitInsn(Opcodes.ICONST_1); hm.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
			hm.visitInsn(Opcodes.DUP); hm.visitInsn(Opcodes.ICONST_0); hm.visitVarInsn(Opcodes.ALOAD, 0); hm.visitInsn(Opcodes.AASTORE);
			hm.visitMethodInsn(Opcodes.INVOKEINTERFACE, "com/llamalad7/mixinextras/injector/wrapoperation/Operation", "call", "([Ljava/lang/Object;)Ljava/lang/Object;", true);
			hm.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Comparable"); hm.visitVarInsn(Opcodes.ASTORE, 3);
			Label fb = new Label();
			hm.visitVarInsn(Opcodes.ALOAD, 0); hm.visitMethodInsn(Opcodes.INVOKEVIRTUAL, state, "getBlock", "()L" + block + ";", false);
			hm.visitVarInsn(Opcodes.ASTORE, 4); hm.visitVarInsn(Opcodes.ALOAD, 4); hm.visitTypeInsn(Opcodes.INSTANCEOF, guest);
			hm.visitJumpInsn(Opcodes.IFEQ, fb);
			hm.visitVarInsn(Opcodes.ALOAD, 4); hm.visitTypeInsn(Opcodes.CHECKCAST, guest); hm.visitVarInsn(Opcodes.ALOAD, 0);
			hm.visitMethodInsn(Opcodes.INVOKEINTERFACE, guest, "fertile", fertileDesc, true);
			hm.visitJumpInsn(Opcodes.IFEQ, fb);
			hm.visitInsn(Opcodes.ICONST_1); hm.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
			hm.visitInsn(Opcodes.ARETURN);
			hm.visitLabel(fb); hm.visitVarInsn(Opcodes.ALOAD, 3); hm.visitInsn(Opcodes.ARETURN); hm.visitMaxs(0, 0); hm.visitEnd();
			mw.visitEnd();

			MixinFit.Result fit = MixinFit.evaluate(mw.toByteArray(), resolver(map), d -> d.startsWith("game."));
			assertEquals(MixinFit.Verdict.PARTIAL, fit.verdict(), fit.unresolved().toString());
			String line = fit.unresolved().getFirst();
			assertTrue(line.contains("its guarded answer " + guest + "#fertile" + fertileDesc + " is asked natively: every "
					+ guest + " that is a " + block + " overrides " + block + "#fertile" + fertileDesc), line);
			assertTrue(line.contains("not carried: the original value"), line);
		} finally {
			System.clearProperty(MergedBaseUncalledMethods.EXTRA_PROPERTY);
			MergedBaseUncalledMethods.reloadForTest();
		}
	}

	/** Negative control 1: guest interface method descriptor differs from T.m. */
	@Test void differentGuestDescriptorProducesNoNativeHookEvidence() {
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		String wrongDesc = "(L" + STATE + ";)Z";
		Map<String, byte[]> classes = syntheticWorld(wrongDesc, false, false, 3.0f);
		MixinFit.Result fit = MixinFit.evaluate(wrapMixin(wrongDesc, true), resolver(classes), NativeHookOverridesTest::isGame);
		assertEquals(MixinFit.Verdict.PARTIAL, fit.verdict());
		assertFalse(fit.unresolved().getFirst().contains("asked natively"), fit.unresolved().toString());
	}

	/** Negative control 2: T.m is final, so a subtype implementing G cannot override it. */
	@Test void finalTargetMethodProducesNoNativeHookEvidence() {
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		Map<String, byte[]> classes = syntheticWorld(BLOCK_FERTILE_DESC, true, false, 3.0f);
		MixinFit.Result fit = MixinFit.evaluate(wrapMixin(BLOCK_FERTILE_DESC, true), resolver(classes), NativeHookOverridesTest::isGame);
		assertEquals(MixinFit.Verdict.PARTIAL, fit.verdict());
		assertFalse(fit.unresolved().getFirst().contains("asked natively"), fit.unresolved().toString());
	}

	/** Negative control 3: the instanceof G guard tests a different parameter, not the wrapped call's receiver getter. */
	@Test void guardNotDerivedFromReceiverProducesNoNativeHookEvidence() {
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		Map<String, byte[]> classes = syntheticWorld(BLOCK_FERTILE_DESC, false, false, 3.0f);
		MixinFit.Result fit = MixinFit.evaluate(wrapMixin(BLOCK_FERTILE_DESC, false), resolver(classes), NativeHookOverridesTest::isGame);
		assertEquals(MixinFit.Verdict.PARTIAL, fit.verdict());
		assertFalse(fit.unresolved().getFirst().contains("asked natively"), fit.unresolved().toString());
	}

	/** Negative control 4: live sibling S decides a different branch (stores 9.0f instead of 3.0f). */
	@Test void liveSiblingDecidingDifferentBranchProducesNoNativeHookEvidence() {
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		Map<String, byte[]> classes = syntheticWorld(BLOCK_FERTILE_DESC, false, false, 9.0f);
		MixinFit.Result fit = MixinFit.evaluate(wrapMixin(BLOCK_FERTILE_DESC, true), resolver(classes), NativeHookOverridesTest::isGame);
		assertEquals(MixinFit.Verdict.PARTIAL, fit.verdict());
		assertFalse(fit.unresolved().getFirst().contains("asked natively"), fit.unresolved().toString());
	}

	/** Minor control: self-recursion in sibling is not a native caller, and distinct MultiANewArrayInsnNode operands are not equal. */
	@Test void selfRecursionAndDifferentMultiANewArrayDoNotMatch() {
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		Map<String, byte[]> classes = syntheticWorld(BLOCK_FERTILE_DESC, false, false, 3.0f);
		// Replace CropBlock so randomTick does NOT call live getGrowthSpeed, while live getGrowthSpeed calls itself recursively.
		ClassNode crop = MixinFit.parse(classes.get(CROP));
		crop.methods.removeIf(m -> m.name.equals("randomTick"));
		MethodNode rt = new MethodNode(Opcodes.ACC_PUBLIC, "randomTick", RANDOM_TICK_DESC, null, null);
		rt.instructions.add(new InsnNode(Opcodes.RETURN));
		crop.methods.add(rt);
		MethodNode live = crop.methods.stream().filter(m -> m.name.equals("getGrowthSpeed") && m.desc.equals(LIVE_DESC)).findFirst().orElseThrow();
		live.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, CROP, "getGrowthSpeed", LIVE_DESC, false));
		live.instructions.insert(new VarInsnNode(Opcodes.ALOAD, 2));
		live.instructions.insert(new VarInsnNode(Opcodes.ALOAD, 1));
		live.instructions.insert(new VarInsnNode(Opcodes.ALOAD, 0));
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		crop.accept(cw);
		classes.put(CROP, cw.toByteArray());
		MixinFit.Result fit = MixinFit.evaluate(wrapMixin(BLOCK_FERTILE_DESC, true), resolver(classes), NativeHookOverridesTest::isGame);
		assertEquals(MixinFit.Verdict.PARTIAL, fit.verdict());
		assertFalse(fit.unresolved().getFirst().contains("asked natively"),
				"self-recursion in sibling must not count as a native caller: " + fit.unresolved());

		// Also verify sameBlock rejects differing MultiANewArrayInsnNode operands in decided blocks.
		Map<String, byte[]> classes2 = syntheticWorld(BLOCK_FERTILE_DESC, false, false, 3.0f);
		ClassNode crop2 = MixinFit.parse(classes2.get(CROP));
		MethodNode twin2 = crop2.methods.stream().filter(m -> m.name.equals("getGrowthSpeed") && m.desc.equals(TWIN_DESC)).findFirst().orElseThrow();
		MethodNode live2 = crop2.methods.stream().filter(m -> m.name.equals("getGrowthSpeed") && m.desc.equals(LIVE_DESC)).findFirst().orElseThrow();
		for (var insn = twin2.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() == Opcodes.IFLE) {
				twin2.instructions.insert(insn, new InsnNode(Opcodes.POP));
				twin2.instructions.insert(insn, new org.objectweb.asm.tree.MultiANewArrayInsnNode("[[I", 2));
				twin2.instructions.insert(insn, new InsnNode(Opcodes.ICONST_1));
				twin2.instructions.insert(insn, new InsnNode(Opcodes.ICONST_1));
				break;
			}
		}
		for (var insn = live2.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() == Opcodes.IFEQ) {
				live2.instructions.insert(insn, new InsnNode(Opcodes.POP));
				live2.instructions.insert(insn, new org.objectweb.asm.tree.MultiANewArrayInsnNode("[[J", 2));
				live2.instructions.insert(insn, new InsnNode(Opcodes.ICONST_1));
				live2.instructions.insert(insn, new InsnNode(Opcodes.ICONST_1));
				break;
			}
		}
		ClassWriter cw2 = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		crop2.accept(cw2);
		classes2.put(CROP, cw2.toByteArray());
		MixinFit.Result fit2 = MixinFit.evaluate(wrapMixin(BLOCK_FERTILE_DESC, true), resolver(classes2), NativeHookOverridesTest::isGame);
		assertEquals(MixinFit.Verdict.PARTIAL, fit2.verdict());
		assertFalse(fit2.unresolved().getFirst().contains("asked natively"),
				"different MultiANewArrayInsnNode descriptors must not match as identical branch: " + fit2.unresolved());
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Synthetic class builders

	private static boolean isGame(String dotted) {
		return dotted.startsWith("net.minecraft.") || dotted.startsWith("net.neoforged.");
	}

	private static Function<String, byte[]> resolver(Map<String, byte[]> classes) {
		return name -> classes.get(name.endsWith(".class") ? name.substring(0, name.length() - ".class".length()) : name);
	}

	private static Map<String, byte[]> syntheticWorld(String guestFertileDesc, boolean finalBlockMethod, boolean finalBlockClass,
			float liveBranchConstant) {
		Map<String, byte[]> map = new LinkedHashMap<>();
		map.put(CROP, cropClass(liveBranchConstant));
		map.put(STATE_EXT, stateExtInterface());
		map.put(STATE, stateClass());
		map.put(BLOCK_EXT, blockExtInterface());
		map.put(BLOCK, blockClass(finalBlockMethod, finalBlockClass));
		map.put(GUEST_HOOK, guestHookInterface(guestFertileDesc));
		return map;
	}

	/** CropBlock with randomTick calling live getGrowthSpeed(State,...), dead twin getGrowthSpeed(Block,...), and live sibling. */
	private static byte[] cropClass(float liveConstant) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, CROP, null, "java/lang/Object", null);

		// randomTick calls the LIVE sibling getGrowthSpeed(BlockState, BlockGetter, BlockPos)F
		MethodVisitor rt = cw.visitMethod(Opcodes.ACC_PUBLIC, "randomTick", RANDOM_TICK_DESC, null, null);
		rt.visitCode();
		rt.visitVarInsn(Opcodes.ALOAD, 1);
		rt.visitVarInsn(Opcodes.ALOAD, 2);
		rt.visitVarInsn(Opcodes.ALOAD, 3);
		rt.visitMethodInsn(Opcodes.INVOKESTATIC, CROP, "getGrowthSpeed", LIVE_DESC, false);
		rt.visitInsn(Opcodes.POP);
		rt.visitInsn(Opcodes.RETURN);
		rt.visitMaxs(0, 0);
		rt.visitEnd();

		// Dead vanilla twin: getGrowthSpeed(Block, BlockGetter, BlockPos)F -> getValueOrElse -> intValue -> ifle -> 3.0f
		MethodVisitor twin = cw.visitMethod(Opcodes.ACC_PROTECTED | Opcodes.ACC_STATIC, "getGrowthSpeed", TWIN_DESC, null, null);
		twin.visitCode();
		twin.visitInsn(Opcodes.FCONST_1);
		twin.visitVarInsn(Opcodes.FSTORE, 3);
		twin.visitInsn(Opcodes.ACONST_NULL);
		twin.visitVarInsn(Opcodes.ASTORE, 4);
		twin.visitVarInsn(Opcodes.ALOAD, 4);
		twin.visitInsn(Opcodes.ACONST_NULL);
		twin.visitInsn(Opcodes.ICONST_0);
		twin.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
		twin.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STATE, "getValueOrElse", MOISTURE_DESC, false);
		twin.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Integer");
		twin.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false);
		Label twinSkip = new Label();
		twin.visitJumpInsn(Opcodes.IFLE, twinSkip);
		twin.visitLdcInsn(3.0f);
		twin.visitVarInsn(Opcodes.FSTORE, 3);
		twin.visitLabel(twinSkip);
		twin.visitVarInsn(Opcodes.FLOAD, 3);
		twin.visitInsn(Opcodes.FRETURN);
		twin.visitMaxs(0, 0);
		twin.visitEnd();

		// Live sibling: getGrowthSpeed(BlockState, BlockGetter, BlockPos)F -> extra local slot shift (+1), calls BlockState.isFertile -> ifeq -> liveConstant
		MethodVisitor live = cw.visitMethod(Opcodes.ACC_PROTECTED | Opcodes.ACC_STATIC, "getGrowthSpeed", LIVE_DESC, null, null);
		live.visitCode();
		live.visitVarInsn(Opcodes.ALOAD, 0);
		live.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STATE, "getBlock", "()L" + BLOCK + ";", false);
		live.visitVarInsn(Opcodes.ASTORE, 3); // extra local like NeoForge's Block type = state.getBlock()
		live.visitInsn(Opcodes.FCONST_1);
		live.visitVarInsn(Opcodes.FSTORE, 4);
		live.visitVarInsn(Opcodes.ALOAD, 0);
		live.visitVarInsn(Opcodes.ALOAD, 1);
		live.visitVarInsn(Opcodes.ALOAD, 2);
		live.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STATE, "isFertile", STATE_FERTILE_DESC, false);
		Label liveSkip = new Label();
		live.visitJumpInsn(Opcodes.IFEQ, liveSkip);
		live.visitLdcInsn(liveConstant);
		live.visitVarInsn(Opcodes.FSTORE, 4);
		live.visitLabel(liveSkip);
		live.visitVarInsn(Opcodes.FLOAD, 4);
		live.visitInsn(Opcodes.FRETURN);
		live.visitMaxs(0, 0);
		live.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] stateExtInterface() {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, STATE_EXT, null, "java/lang/Object", null);
		MethodVisitor self = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "self", "()L" + STATE + ";", null, null);
		self.visitEnd();
		MethodVisitor fertile = cw.visitMethod(Opcodes.ACC_PUBLIC, "isFertile", STATE_FERTILE_DESC, null, null);
		fertile.visitCode();
		fertile.visitVarInsn(Opcodes.ALOAD, 0);
		fertile.visitMethodInsn(Opcodes.INVOKEINTERFACE, STATE_EXT, "self", "()L" + STATE + ";", true);
		fertile.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STATE, "getBlock", "()L" + BLOCK + ";", false);
		fertile.visitVarInsn(Opcodes.ALOAD, 0);
		fertile.visitMethodInsn(Opcodes.INVOKEINTERFACE, STATE_EXT, "self", "()L" + STATE + ";", true);
		fertile.visitVarInsn(Opcodes.ALOAD, 1);
		fertile.visitVarInsn(Opcodes.ALOAD, 2);
		fertile.visitMethodInsn(Opcodes.INVOKEVIRTUAL, BLOCK, "isFertile", BLOCK_FERTILE_DESC, false);
		fertile.visitInsn(Opcodes.IRETURN);
		fertile.visitMaxs(0, 0);
		fertile.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] stateClass() {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, STATE, null, "java/lang/Object", new String[] { STATE_EXT });
		MethodVisitor getBlock = cw.visitMethod(Opcodes.ACC_PUBLIC, "getBlock", "()L" + BLOCK + ";", null, null);
		getBlock.visitCode();
		getBlock.visitInsn(Opcodes.ACONST_NULL);
		getBlock.visitInsn(Opcodes.ARETURN);
		getBlock.visitMaxs(0, 0);
		getBlock.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] blockExtInterface() {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, BLOCK_EXT, null, "java/lang/Object", null);
		MethodVisitor fertile = cw.visitMethod(Opcodes.ACC_PUBLIC, "isFertile", BLOCK_FERTILE_DESC, null, null);
		fertile.visitCode();
		fertile.visitInsn(Opcodes.ICONST_0);
		fertile.visitInsn(Opcodes.IRETURN);
		fertile.visitMaxs(0, 0);
		fertile.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] blockClass(boolean finalMethod, boolean finalClass) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | (finalClass ? Opcodes.ACC_FINAL : 0), BLOCK, null, "java/lang/Object", new String[] { BLOCK_EXT });
		if (finalMethod) {
			MethodVisitor fertile = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "isFertile", BLOCK_FERTILE_DESC, null, null);
			fertile.visitCode();
			fertile.visitInsn(Opcodes.ICONST_0);
			fertile.visitInsn(Opcodes.IRETURN);
			fertile.visitMaxs(0, 0);
			fertile.visitEnd();
		}
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] guestHookInterface(String fertileDesc) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, GUEST_HOOK, null, "java/lang/Object", null);
		cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "canSustain", CAN_SUSTAIN_DESC, null, null).visitEnd();
		cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "isFertile", fertileDesc, null, null).visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/**
	 * Builds {@code @WrapOperation(method="getGrowthSpeed(Block,BlockGetter,BlockPos)F", at=@At(INVOKE, getValueOrElse))}.
	 * When {@code guardFromReceiver} is true, tests {@code instance.getBlock() instanceof FarmHook}; when false, tests
	 * {@code blockParam instanceof FarmHook} (slot 4, NOT derived from receiver slot 0).
	 */
	private static byte[] wrapMixin(String guestFertileDesc, boolean guardFromReceiver) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, MIXIN, null, "java/lang/Object", null);
		AnnotationVisitor mixin = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		AnnotationVisitor targets = mixin.visitArray("targets");
		targets.visit(null, CROP.replace('/', '.'));
		targets.visitEnd();
		mixin.visitEnd();

		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "wrapMoisture", HANDLER_DESC, null, null);
		AnnotationVisitor wrap = mv.visitAnnotation("Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;", true);
		AnnotationVisitor methods = wrap.visitArray("method");
		methods.visit(null, "getGrowthSpeed" + TWIN_DESC);
		methods.visitEnd();
		AnnotationVisitor ats = wrap.visitArray("at");
		AnnotationVisitor at = ats.visitAnnotation(null, "Lorg/spongepowered/asm/mixin/injection/At;");
		at.visit("value", "INVOKE");
		at.visit("target", "L" + STATE + ";getValueOrElse" + MOISTURE_DESC);
		at.visitEnd();
		ats.visitEnd();
		wrap.visitEnd();

		mv.visitCode();
		// slot 7 = original.call(instance, prop, defaultVal)
		mv.visitVarInsn(Opcodes.ALOAD, 3);
		mv.visitInsn(Opcodes.ICONST_3);
		mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
		mv.visitInsn(Opcodes.DUP);
		mv.visitInsn(Opcodes.ICONST_0);
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		mv.visitInsn(Opcodes.AASTORE);
		mv.visitInsn(Opcodes.DUP);
		mv.visitInsn(Opcodes.ICONST_1);
		mv.visitVarInsn(Opcodes.ALOAD, 1);
		mv.visitInsn(Opcodes.AASTORE);
		mv.visitInsn(Opcodes.DUP);
		mv.visitInsn(Opcodes.ICONST_2);
		mv.visitVarInsn(Opcodes.ALOAD, 2);
		mv.visitInsn(Opcodes.AASTORE);
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "com/llamalad7/mixinextras/injector/wrapoperation/Operation",
				"call", "([Ljava/lang/Object;)Ljava/lang/Object;", true);
		mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Comparable");
		mv.visitVarInsn(Opcodes.ASTORE, 7);

		Label fallback = new Label();
		mv.visitVarInsn(Opcodes.ALOAD, 7);
		mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Integer");
		mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false);
		mv.visitJumpInsn(Opcodes.IFGT, fallback);

		if (guardFromReceiver) {
			mv.visitVarInsn(Opcodes.ALOAD, 0);
			mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STATE, "getBlock", "()L" + BLOCK + ";", false);
		} else {
			mv.visitVarInsn(Opcodes.ALOAD, 4);
		}
		mv.visitVarInsn(Opcodes.ASTORE, 8);
		mv.visitVarInsn(Opcodes.ALOAD, 8);
		mv.visitTypeInsn(Opcodes.INSTANCEOF, GUEST_HOOK);
		mv.visitJumpInsn(Opcodes.IFEQ, fallback);

		mv.visitVarInsn(Opcodes.ALOAD, 8);
		mv.visitTypeInsn(Opcodes.CHECKCAST, GUEST_HOOK);
		mv.visitVarInsn(Opcodes.ASTORE, 9);

		mv.visitVarInsn(Opcodes.ALOAD, 9);
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		mv.visitVarInsn(Opcodes.ALOAD, 5);
		mv.visitVarInsn(Opcodes.ALOAD, 6);
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, GUEST_HOOK, "canSustain", CAN_SUSTAIN_DESC, true);
		mv.visitJumpInsn(Opcodes.IFEQ, fallback);

		mv.visitVarInsn(Opcodes.ALOAD, 9);
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		if (guestFertileDesc.equals(BLOCK_FERTILE_DESC)) {
			mv.visitVarInsn(Opcodes.ALOAD, 5);
			mv.visitVarInsn(Opcodes.ALOAD, 6);
		}
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, GUEST_HOOK, "isFertile", guestFertileDesc, true);
		mv.visitJumpInsn(Opcodes.IFEQ, fallback);

		mv.visitInsn(Opcodes.ICONST_1);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
		mv.visitInsn(Opcodes.ARETURN);

		mv.visitLabel(fallback);
		mv.visitVarInsn(Opcodes.ALOAD, 7);
		mv.visitInsn(Opcodes.ARETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static AnnotationNode annotation(String desc, String key, Object value) {
		AnnotationNode a = new AnnotationNode(desc);
		a.values = new ArrayList<>(List.of(key, value));
		return a;
	}
}
