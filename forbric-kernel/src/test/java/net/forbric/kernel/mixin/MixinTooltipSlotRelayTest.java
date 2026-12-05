package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;

/**
 * Where {@link MixinTooltipSlotRelay} places a hook written into vanilla's tooltip body, on a body of that shape built
 * here: a component call is its own component's slot; any other call is placed by the component call next to it across
 * nothing but loads, and by nothing across a branch's landing or a call with an effect. And which hooks it takes.
 */
@ResourceLock("system-properties")
class MixinTooltipSlotRelayTest {
	private static final String STACK = "net/minecraft/world/item/ItemStack";
	private static final String COMPONENTS = "net/minecraft/core/component/DataComponents";
	private static final String TYPE = MixinTooltipSlotRelay.COMPONENT_TYPE;
	private static final String CONTEXT = "Lnet/minecraft/world/item/Item$TooltipContext;";
	private static final String DISPLAY = "Lnet/minecraft/world/item/component/TooltipDisplay;";
	private static final String PLAYER = "Lnet/minecraft/world/entity/player/Player;";
	private static final String FLAG = "Lnet/minecraft/world/item/TooltipFlag;";
	private static final String TOOLTIP = "(" + CONTEXT + DISPLAY + PLAYER + FLAG + "Ljava/util/function/Consumer;)V";
	private static final String ADD_TO_TOOLTIP = "(" + TYPE + CONTEXT + DISPLAY + "Ljava/util/function/Consumer;" + FLAG + ")V";
	private static final String UNIT = "(" + TYPE + "Lnet/minecraft/network/chat/Component;" + DISPLAY + "Ljava/util/function/Consumer;)V";
	private static final String ATTRIBUTES = "(Ljava/util/function/Consumer;" + DISPLAY + PLAYER + ")V";
	private static final String CALLBACK = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";
	private static final String HANDLER = "(" + CONTEXT + DISPLAY + PLAYER + FLAG + "Ljava/util/function/Consumer;" + CALLBACK + ")V";

	@AfterEach
	void reset() {
		System.clearProperty(MixinTooltipSlotRelay.PROPERTY);
		MixinTooltipSlotRelay.reset();
	}

	/** Every call of the body in order, the point of each test: A; attributes; unit B; [advanced: C]; landing; get(E); D. */
	private static ClassNode stack(boolean handsOwnArguments) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, STACK, null, "java/lang/Object", null);
		MethodVisitor dispatcher = cw.visitMethod(Opcodes.ACC_PUBLIC, "addDetailsToTooltip", TOOLTIP, null, null);
		dispatcher.visitCode();
		dispatcher.visitVarInsn(Opcodes.ALOAD, 0);
		if (handsOwnArguments) {
			for (int i = 1; i <= 5; i++) dispatcher.visitVarInsn(Opcodes.ALOAD, i);
		} else {
			dispatcher.visitVarInsn(Opcodes.ALOAD, 2);
			dispatcher.visitVarInsn(Opcodes.ALOAD, 1);
			for (int i = 3; i <= 5; i++) dispatcher.visitVarInsn(Opcodes.ALOAD, i);
		}
		dispatcher.visitMethodInsn(Opcodes.INVOKESTATIC, MixinTooltipSlotRelay.HANDLER_CLASS, "addDetailsToTooltipMiddle",
				"(L" + STACK + ";" + TOOLTIP.substring(1), false);
		dispatcher.visitInsn(Opcodes.RETURN);
		dispatcher.visitMaxs(0, 0);
		dispatcher.visitEnd();

		MethodVisitor body = cw.visitMethod(Opcodes.ACC_PRIVATE, "addDetailsToTooltipComponents", TOOLTIP, null, null);
		body.visitCode();
		component(body, "A");
		body.visitVarInsn(Opcodes.ALOAD, 0);
		body.visitVarInsn(Opcodes.ALOAD, 5);
		body.visitVarInsn(Opcodes.ALOAD, 2);
		body.visitVarInsn(Opcodes.ALOAD, 3);
		body.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STACK, "addAttributeTooltips", ATTRIBUTES, false);
		body.visitVarInsn(Opcodes.ALOAD, 0);
		body.visitFieldInsn(Opcodes.GETSTATIC, COMPONENTS, "B", TYPE);
		body.visitFieldInsn(Opcodes.GETSTATIC, STACK, "UNIT_TOOLTIP", "Lnet/minecraft/network/chat/Component;");
		body.visitVarInsn(Opcodes.ALOAD, 2);
		body.visitVarInsn(Opcodes.ALOAD, 5);
		body.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STACK, "addUnitComponentToTooltip", UNIT, false);
		Label skip = new Label();
		body.visitVarInsn(Opcodes.ALOAD, 4);
		body.visitMethodInsn(Opcodes.INVOKEINTERFACE, "net/minecraft/world/item/TooltipFlag", "isAdvanced", "()Z", true);
		body.visitJumpInsn(Opcodes.IFEQ, skip);
		component(body, "C");
		body.visitLabel(skip);
		body.visitVarInsn(Opcodes.ALOAD, 0);
		body.visitFieldInsn(Opcodes.GETSTATIC, COMPONENTS, "E", TYPE);
		body.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STACK, "get", "(" + TYPE + ")Ljava/lang/Object;", false);
		body.visitInsn(Opcodes.POP);
		component(body, "D");
		body.visitInsn(Opcodes.RETURN);
		body.visitMaxs(0, 0);
		body.visitEnd();
		cw.visitEnd();
		return MixinFit.parse(cw.toByteArray());
	}

	/** {@code this.addToTooltip(DataComponents.<field>, context, display, out, flag)}, as vanilla's body makes it. */
	private static void component(MethodVisitor body, String field) {
		body.visitVarInsn(Opcodes.ALOAD, 0);
		body.visitFieldInsn(Opcodes.GETSTATIC, COMPONENTS, field, TYPE);
		body.visitVarInsn(Opcodes.ALOAD, 1);
		body.visitVarInsn(Opcodes.ALOAD, 2);
		body.visitVarInsn(Opcodes.ALOAD, 5);
		body.visitVarInsn(Opcodes.ALOAD, 4);
		body.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STACK, "addToTooltip", ADD_TO_TOOLTIP, false);
	}

	private static MethodNode method(ClassNode node, String name) {
		return node.methods.stream().filter(m -> m.name.equals(name)).findFirst().orElseThrow();
	}

	private static AnnotationNode at(String target, String shift, Integer ordinal) {
		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new ArrayList<>(List.of("value", "INVOKE", "target", target));
		if (shift != null) at.values.addAll(List.of("shift", new String[] {"Lorg/spongepowered/asm/mixin/injection/At$Shift;", shift}));
		if (ordinal != null) at.values.addAll(List.of("ordinal", ordinal));
		return at;
	}

	private static List<String> slots(String target, String shift, Integer ordinal) {
		ClassNode stack = stack(true);
		return MixinTooltipSlotRelay.slots(stack, method(stack, "addDetailsToTooltipComponents"), at(target, shift, ordinal));
	}

	private static String after(String field) {
		return "after:" + COMPONENTS + "." + field;
	}

	private static String before(String field) {
		return "before:" + COMPONENTS + "." + field;
	}

	private static final String ADD = "L" + STACK + ";addToTooltip" + ADD_TO_TOOLTIP;

	@Test
	void aComponentCallIsItsOwnComponentsSlot() {
		assertEquals(List.of(after("A")), slots(ADD, "AFTER", 0), "malilib's shape: after the call, after its lines");
		assertEquals(List.of(before("A")), slots(ADD, null, 0), "an unshifted INVOKE point is before the call");
		assertEquals(List.of(before("A")), slots(ADD, "BEFORE", 0));
		assertEquals(List.of(after("C")), slots(ADD, "AFTER", 1), "the ordinal counts the body's matches");
		assertEquals(List.of(after("A"), after("C"), after("D")), slots(ADD, "AFTER", null), "no ordinal: every match");
		assertNull(slots(ADD, "AFTER", 3), "an ordinal past the matches places nothing");
		assertEquals(List.of(after("B")), slots("L" + STACK + ";addUnitComponentToTooltip" + UNIT, "AFTER", null),
				"a unit component is a component call too: one component constant beside another constant");
	}

	@Test
	void anyOtherCallIsPlacedByTheComponentCallNextToItAcrossLoadsOnly() {
		String attributes = "L" + STACK + ";addAttributeTooltips" + ATTRIBUTES;
		assertEquals(List.of(after("A")), slots(attributes, "BEFORE", null),
				"trinkets' shape: before the attribute lines is after the previous component's");
		assertEquals(List.of(before("B")), slots(attributes, "AFTER", null), "after them is before the next component's");
		String advanced = "Lnet/minecraft/world/item/TooltipFlag;isAdvanced()Z";
		assertEquals(List.of(after("B")), slots(advanced, "BEFORE", null), "back over a load to B's call");
		assertNull(slots(advanced, "AFTER", null), "a branch on the answer is not a load");
		String get = "L" + STACK + ";get(" + TYPE + ")Ljava/lang/Object;";
		assertNull(slots(get, "BEFORE", null), "back across the label the branch lands on");
		assertNull(slots(get, "AFTER", null), "its result is popped: not a load");
	}

	@Test
	void theDispatcherMustHandItsOwnArgumentsToTheAppenders() {
		ClassNode own = stack(true), swapped = stack(false);
		assertTrue(MixinTooltipSlotRelay.handsToAppenders(own, method(own, "addDetailsToTooltip")));
		assertFalse(MixinTooltipSlotRelay.handsToAppenders(swapped, method(swapped, "addDetailsToTooltip")),
				"two arguments swapped: the appenders are not handed what the hook was");
		assertFalse(MixinTooltipSlotRelay.handsToAppenders(own, method(own, "addDetailsToTooltipComponents")), "no hand-off at all");
	}

	private static MethodNode handler(String desc, boolean isStatic) {
		return new MethodNode(Opcodes.ACC_PRIVATE | (isStatic ? Opcodes.ACC_STATIC : 0), "hook", desc, null, null);
	}

	private static AnnotationNode inject(Object... extra) {
		AnnotationNode inject = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");
		inject.values = new ArrayList<>(List.of("method", List.of("addDetailsToTooltip"), "at", List.of(at(ADD, "AFTER", 23))));
		inject.values.addAll(List.of(extra));
		return inject;
	}

	@Test
	void onlyAPlainInjectThatCannotCancelIsRelayed() {
		MethodNode selected = method(stack(true), "addDetailsToTooltip");
		assertTrue(MixinTooltipSlotRelay.plainHandler(handler(HANDLER, false), inject(), selected), "malilib's handler");
		assertTrue(MixinTooltipSlotRelay.plainHandler(handler("(" + CALLBACK + ")V", false), inject(), selected), "the callback alone");
		assertFalse(MixinTooltipSlotRelay.plainHandler(handler(HANDLER, false), inject("cancellable", true), selected),
				"a cancel would end vanilla's whole tooltip; a slot cannot");
		assertFalse(MixinTooltipSlotRelay.plainHandler(handler(HANDLER, false),
				inject("locals", new String[] {"Lorg/spongepowered/asm/mixin/injection/callback/LocalCapture;", "CAPTURE_FAILSOFT"}),
				selected), "the body's locals are not in a slot");
		assertFalse(MixinTooltipSlotRelay.plainHandler(handler(HANDLER, true), inject(), selected), "static");
		AnnotationNode twoMethods = inject();
		twoMethods.values.set(1, List.of("addDetailsToTooltip", "appendHoverText"));
		assertFalse(MixinTooltipSlotRelay.plainHandler(handler(HANDLER, false), twoMethods, selected),
				"a second method the injector names would lose the hook with it");
		assertFalse(MixinTooltipSlotRelay.plainHandler(handler("(" + CONTEXT + CALLBACK + ")V", false), inject(), selected),
				"a prefix of the arguments is not a handler Mixin takes");
		MethodNode sugared = handler(HANDLER, false);
		@SuppressWarnings("unchecked")
		List<AnnotationNode>[] parameters = new List[6];
		parameters[1] = List.of(new AnnotationNode("Lcom/llamalad7/mixinextras/sugar/Local;"));
		sugared.invisibleParameterAnnotations = parameters;
		assertFalse(MixinTooltipSlotRelay.plainHandler(sugared, inject(), selected), "sugar");
		AnnotationNode twoPoints = inject();
		twoPoints.values.set(3, List.of(at(ADD, "AFTER", 1), at(ADD, "AFTER", 2)));
		assertFalse(MixinTooltipSlotRelay.plainHandler(handler(HANDLER, false), twoPoints, selected), "two points");
		AnnotationNode assign = inject();
		AnnotationNode point = at(ADD, "AFTER", 23);
		point.values.set(1, "INVOKE_ASSIGN");
		assign.values.set(3, List.of(point));
		assertFalse(MixinTooltipSlotRelay.plainHandler(handler(HANDLER, false), assign, selected), "INVOKE only");
	}

	/** The rewrite: the injector leaves, the handler goes aside, and a public bridge of the method's descriptor hands it on. */
	@Test
	void theBridgeHandsTheHandlerTheArgumentsAndACallbackThatCannotCancel() throws Exception {
		ClassNode mixin = new ClassNode();
		mixin.name = "fixture/Hooks";
		mixin.methods = new ArrayList<>();
		MethodNode hook = handler(HANDLER, false);
		hook.visibleAnnotations = new ArrayList<>(List.of(inject()));
		hook.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
		mixin.methods.add(hook);
		MixinRetarget.Rewrite rewrite = new MixinRetarget.Rewrite("hook" + HANDLER, MixinRetarget.Element.SLOT, "hook" + HANDLER,
				"addDetailsToTooltip" + TOOLTIP + " " + after("BLOCK_STATE"), "test");
		assertTrue(MixinTooltipSlotRelay.apply(mixin, rewrite));
		assertFalse(MixinTooltipSlotRelay.apply(mixin, rewrite), "once");
		assertEquals(2, mixin.methods.size());
		MethodNode aside = mixin.methods.get(0), bridge = mixin.methods.get(1);
		assertEquals(MixinHandlerShim.asideName(mixin.name, "hook", MixinTooltipSlotRelay.SUFFIX), aside.name);
		assertNull(MixinFit.injectorOf(aside), "a plain method now");
		assertEquals(MixinHandlerShim.asideName(mixin.name, "hook", MixinTooltipSlotRelay.BRIDGE_SUFFIX), bridge.name);
		assertEquals(TOOLTIP, bridge.desc);
		assertEquals(Opcodes.ACC_PUBLIC, bridge.access);
		new Analyzer<>(new BasicVerifier()).analyze(mixin.name, bridge);
		List<String> calls = new ArrayList<>();
		for (var insn : bridge.instructions) if (insn instanceof MethodInsnNode call) calls.add(call.owner + "." + call.name + call.desc);
		assertEquals(List.of("org/spongepowered/asm/mixin/injection/callback/CallbackInfo.<init>(Ljava/lang/String;Z)V",
				mixin.name + "." + aside.name + HANDLER), calls);

		// Only the node Mixin receives records its slot, under the mixin's one target.
		mixin.invisibleAnnotations = new ArrayList<>(List.of(mixinAnnotation()));
		MixinTooltipSlotRelay.register(mixin, new MixinRetarget.Plan(mixin.name, List.of(rewrite)));
		assertEquals(List.of(new MixinTooltipSlotRelay.Slot(STACK, bridge.name, TOOLTIP, COMPONENTS, "BLOCK_STATE", true, mixin.name, "hook")),
				MixinTooltipSlotRelay.slots());
		assertEquals("after DataComponents.BLOCK_STATE", MixinTooltipSlotRelay.slots().get(0).place());
	}

	private static AnnotationNode mixinAnnotation() {
		AnnotationNode mixin = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		mixin.values = new ArrayList<>(List.of("value", List.of(org.objectweb.asm.Type.getObjectType(STACK))));
		return mixin;
	}

	@Test
	void switchedOffNothingIsRelayed() {
		System.setProperty(MixinTooltipSlotRelay.PROPERTY, "off");
		assertFalse(MixinTooltipSlotRelay.enabled());
		System.clearProperty(MixinTooltipSlotRelay.PROPERTY);
		assertTrue(MixinTooltipSlotRelay.enabled());
	}
}
