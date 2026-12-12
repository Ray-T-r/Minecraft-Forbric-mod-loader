/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import net.forbric.api.Ecosystem;

class CarrierDefaultChainsWrapAndStubTest {
	private static final String WRAP_OP = "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
	private static final String MOD_EXPR = "Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;";
	private static final String OP_DESC = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";

	@AfterEach
	void reset() {
		System.clearProperty(CarrierDefaultChains.WRAP_PROPERTY);
		System.clearProperty(CarrierDefaultChains.VIA_STUB_PROPERTY);
		System.clearProperty(MixinRenamedBodyEdges.PIECE_RETURNS_PROPERTY);
	}

	@Test
	void relocatesWrapOperationAndModifyExpressionValueAcrossDefaultChainAndRespectsSwitch() {
		// Carrier interface default: IExt.getVal(int) -> Base.rawVal()
		ClassNode ext = new ClassNode();
		ext.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, "pkg/IExt", null, "java/lang/Object", null);
		MethodNode extDefault = new MethodNode(Opcodes.ACC_PUBLIC, "getVal", "(I)F", null, null);
		extDefault.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		extDefault.instructions.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "pkg/IExt", "rawVal", "()F", true));
		extDefault.instructions.add(new InsnNode(Opcodes.FRETURN));
		extDefault.maxLocals = 2;
		extDefault.maxStack = 2;
		ext.methods.add(extDefault);

		ClassNode state = new ClassNode();
		state.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "pkg/State", null, "java/lang/Object", new String[] { "pkg/IExt" });
		MethodNode rawVal = new MethodNode(Opcodes.ACC_PUBLIC, "rawVal", "()F", null, null);
		rawVal.instructions.add(new InsnNode(Opcodes.FCONST_1));
		rawVal.instructions.add(new InsnNode(Opcodes.FRETURN));
		rawVal.maxLocals = 1;
		rawVal.maxStack = 1;
		state.methods.add(rawVal);

		// Vanilla Host.compute(State): calls state.rawVal()
		ClassNode vanillaHost = new ClassNode();
		vanillaHost.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "pkg/Host", null, "java/lang/Object", null);
		MethodNode vCompute = new MethodNode(Opcodes.ACC_PUBLIC, "compute", "(Lpkg/State;)F", null, null);
		vCompute.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
		vCompute.instructions.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "pkg/IExt", "rawVal", "()F", true));
		vCompute.instructions.add(new InsnNode(Opcodes.FRETURN));
		vCompute.maxLocals = 2;
		vCompute.maxStack = 2;
		vanillaHost.methods.add(vCompute);

		// Carrier Host.compute(State): calls state.getVal(1)
		ClassNode carrierHost = new ClassNode();
		carrierHost.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "pkg/Host", null, "java/lang/Object", null);
		MethodNode cCompute = new MethodNode(Opcodes.ACC_PUBLIC, "compute", "(Lpkg/State;)F", null, null);
		cCompute.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
		cCompute.instructions.add(new InsnNode(Opcodes.ICONST_1));
		cCompute.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "pkg/State", "getVal", "(I)F", false));
		cCompute.instructions.add(new InsnNode(Opcodes.FRETURN));
		cCompute.maxLocals = 2;
		cCompute.maxStack = 2;
		carrierHost.methods.add(cCompute);

		Map<String, ClassNode> classes = Map.of("pkg/IExt", ext, "pkg/State", state, "pkg/Host", carrierHost);
		String mixinName = "pkg/TestWrapMixin";
		MixinStubRebind.noteEcosystem(mixinName, Ecosystem.FABRIC);

		// 1. @WrapOperation on rawVal()F -> becomes @WrapOperation on getVal(I)F with leaf $forbricop helper
		ClassNode wrapMixin = makeMixin(mixinName, "pkg/Host", "wrapRaw", "(Lpkg/IExt;" + OP_DESC + ")F", WRAP_OP, "Lpkg/IExt;rawVal()F");
		int movedWrap = CarrierDefaultChains.adapt(wrapMixin, classes::get, (eco, owner) -> "pkg/Host".equals(owner) ? vanillaHost : null);
		assertEquals(1, movedWrap, "@WrapOperation is relocated onto carrier default chain");
		MethodNode wrapper = wrapMixin.methods.stream().filter(m -> m.name.equals("wrapRaw")).findFirst().orElseThrow();
		assertEquals("(Lpkg/State;I" + OP_DESC + ")F", wrapper.desc, "wrapper takes carrier call operands + Operation");
		assertTrue(wrapMixin.methods.stream().anyMatch(m -> m.name.equals("wrapRaw$forbricop")), "leaf Operation helper emitted");

		// 2. @ModifyExpressionValue(INVOKE) on rawVal()F -> becomes @WrapOperation on getVal(I)F
		ClassNode modMixin = makeMixin(mixinName, "pkg/Host", "modRaw", "(F)F", MOD_EXPR, "Lpkg/IExt;rawVal()F");
		int movedMod = CarrierDefaultChains.adapt(modMixin, classes::get, (eco, owner) -> "pkg/Host".equals(owner) ? vanillaHost : null);
		assertEquals(1, movedMod, "@ModifyExpressionValue(INVOKE) is relocated onto carrier default chain");
		MethodNode modWrapper = modMixin.methods.stream().filter(m -> m.name.equals("modRaw")).findFirst().orElseThrow();
		assertEquals("(Lpkg/State;I" + OP_DESC + ")F", modWrapper.desc);
		assertEquals(WRAP_OP, MixinFit.injectorOf(modWrapper).desc, "emitted as @WrapOperation so overrides & chaining work");

		// Negative control: -Dforbric.carrierDefaultChains.wrap=off leaves both untouched
		System.setProperty(CarrierDefaultChains.WRAP_PROPERTY, "off");
		ClassNode offWrap = makeMixin(mixinName, "pkg/Host", "wrapRaw", "(Lpkg/IExt;" + OP_DESC + ")F", WRAP_OP, "Lpkg/IExt;rawVal()F");
		ClassNode offMod = makeMixin(mixinName, "pkg/Host", "modRaw", "(F)F", MOD_EXPR, "Lpkg/IExt;rawVal()F");
		assertEquals(0, CarrierDefaultChains.adapt(offWrap, classes::get, (eco, owner) -> "pkg/Host".equals(owner) ? vanillaHost : null));
		assertEquals(0, CarrierDefaultChains.adapt(offMod, classes::get, (eco, owner) -> "pkg/Host".equals(owner) ? vanillaHost : null));
	}

	private static ClassNode makeMixin(String mixinName, String target, String handlerName, String handlerDesc,
			String injectorDesc, String atTarget) {
		ClassNode mixin = new ClassNode();
		mixin.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, mixinName, null, "java/lang/Object", null);
		AnnotationNode mixinAnn = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		mixinAnn.values = new ArrayList<>(List.of("value", new ArrayList<>(List.of(Type.getObjectType(target)))));
		mixin.invisibleAnnotations = new ArrayList<>(List.of(mixinAnn));

		MethodNode handler = new MethodNode(Opcodes.ACC_PRIVATE, handlerName, handlerDesc, null, null);
		handler.instructions.add(new InsnNode(Opcodes.FCONST_2));
		handler.instructions.add(new InsnNode(Opcodes.FRETURN));
		handler.maxLocals = 4;
		handler.maxStack = 2;

		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new ArrayList<>(List.of("value", "INVOKE", "target", atTarget));
		AnnotationNode inj = new AnnotationNode(injectorDesc);
		inj.values = new ArrayList<>(List.of("method", new ArrayList<>(List.of("compute")), "at", at));
		handler.visibleAnnotations = new ArrayList<>(List.of(inj));
		mixin.methods.add(handler);
		return mixin;
	}
}
