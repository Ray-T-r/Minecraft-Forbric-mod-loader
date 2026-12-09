/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.forbric.api.Ecosystem;
import net.forbric.kernel.transform.VanillaEarlyReturns;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * A NeoForge or MinecraftForge mixin's TAIL, on a method whose early returns were restored, still names every return
 * the folded body sent to its tail; a Fabric mixin's keeps vanilla's meaning. The targets are the real split fixtures
 * of {@code VanillaEarlyReturnsTest}: {@code guard} (one block, nothing before it) and {@code mixed} (one inline
 * return, then one block).
 */
class MixinNativeTailTest {
	private static final String FOLDED = "net/forbric/kernel/transform/VanillaEarlyReturnsTest$Folded";
	private static final String VANILLA = "net/forbric/kernel/transform/VanillaEarlyReturnsTest$Vanilla";

	@AfterEach
	void forget() {
		MixinStubRebind.forget();
	}

	@Test
	void aNeoForgeTailOnAFullyFoldedMethodBecomesEveryReturn() {
		ClassNode mixin = mixin("test/NeoGuard", Ecosystem.NEOFORGE, "guard", List.of(at("TAIL", null)));
		assertEquals(1, MixinNativeTail.adapt(mixin, repairedTargets()));
		List<AnnotationNode> ats = MixinFit.atNodes(MixinFit.injectorOf(mixin.methods.get(0)));
		assertEquals(1, ats.size());
		assertEquals("RETURN", MixinFit.value(ats.get(0), "value"));
		assertNull(MixinFit.value(ats.get(0), "ordinal"), "nothing returns before the block: all returns, no ordinal");
		assertTrue(CurrentBodyOrdinals.counted(mixin.methods.get(0)), "rewritten TAIL must mark CurrentBodyOrdinals");
	}

	@Test
	void aNeoForgeTailAfterAnInlineReturnNamesTheBlockAndTheTail() {
		ClassNode mixin = mixin("test/NeoMixed", Ecosystem.NEOFORGE, "mixed", List.of(at("TAIL", null)));
		assertEquals(1, MixinNativeTail.adapt(mixin, repairedTargets()));
		List<AnnotationNode> ats = MixinFit.atNodes(MixinFit.injectorOf(mixin.methods.get(0)));
		assertEquals(List.of(1, 2), ats.stream().map(a -> MixinFit.value(a, "ordinal")).toList(),
				"returns 1 (the block) and 2 (the tail) — never 0, the guard that returned early on its own loader too");
		ats.forEach(a -> assertEquals("RETURN", MixinFit.value(a, "value")));
	}

	@Test
	void aReturnOrdinalThatNamedTheOldTailFollowsIt() {
		ClassNode mixin = mixin("test/NeoOrdinal", Ecosystem.NEOFORGE, "mixed",
				List.of(at("RETURN", 0), at("RETURN", 1)));
		assertEquals(1, MixinNativeTail.adapt(mixin, repairedTargets()));
		List<AnnotationNode> ats = MixinFit.atNodes(MixinFit.injectorOf(mixin.methods.get(0)));
		assertEquals(List.of(0, 1, 2), ats.stream().map(a -> MixinFit.value(a, "ordinal")).toList(),
				"ordinal 0 was the inline return and stays; ordinal 1 was the tail and becomes the block and the tail");
	}

	@Test
	void aFabricTailKeepsVanillasMeaning() {
		ClassNode mixin = mixin("test/FabricGuard", Ecosystem.FABRIC, "guard", List.of(at("TAIL", null)));
		assertEquals(0, MixinNativeTail.adapt(mixin, repairedTargets()));
		assertEquals("TAIL", MixinFit.value(MixinFit.atNodes(MixinFit.injectorOf(mixin.methods.get(0))).get(0), "value"));
	}

	@Test
	void aSingleAtThatCannotCarryTwoOrdinalsIsLeftAndSaysSo() {
		ClassNode mixin = mixin("test/NeoSingle", Ecosystem.NEOFORGE, "mixed", null);
		AnnotationNode injector = MixinFit.injectorOf(mixin.methods.get(0));
		MixinPlayerWorldCallbackAdapter.set(injector, "at", at("TAIL", null));
		assertEquals(0, MixinNativeTail.adapt(mixin, repairedTargets()));
		assertEquals("TAIL", MixinFit.value((AnnotationNode) MixinFit.value(injector, "at"), "value"));
	}

	@Test
	void aNameOnlySelectorFollowsTheMethodMixinBindsPastABridgeOfTheSameName() {
		// AbstractZombieRenderer.getArmPose: javac adds a bridge of the same name AFTER the real method, and Mixin binds
		// the first. This used to stand down silently, so a NeoForge TAIL there lost the folded meaning it had.
		ClassNode folded = repairedTargets().apply(FOLDED);
		folded.methods.add(new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE, "guard", "(Ljava/lang/Object;)V", null, null));
		ClassNode mixin = mixin("test/NeoBridged", Ecosystem.NEOFORGE, "guard", List.of(at("TAIL", null)));
		assertEquals(1, MixinNativeTail.adapt(mixin, name -> FOLDED.equals(name) ? folded : null));
		assertEquals("RETURN", MixinFit.value(MixinFit.atNodes(MixinFit.injectorOf(mixin.methods.get(0))).get(0), "value"));
	}

	@Test
	void ordinalsAreNotWrittenForAMethodNamedByNameAloneThatHasANamesake() {
		// mixed keeps one inline return, so its TAIL would become RETURN ordinals 1 and 2 — counted on mixed. Should
		// an @Overwrite elsewhere make Mixin bind the namesake instead, they would name nothing there.
		ClassNode folded = repairedTargets().apply(FOLDED);
		folded.methods.add(new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE, "mixed", "(Ljava/lang/Object;)V", null, null));
		ClassNode mixin = mixin("test/NeoMixedNamesake", Ecosystem.NEOFORGE, "mixed", List.of(at("TAIL", null)));
		assertEquals(0, MixinNativeTail.adapt(mixin, name -> FOLDED.equals(name) ? folded : null));
	}

	@Test
	void anInjectorThatAlsoSelectsAnUnsplitMethodIsNotRewritten() {
		// Mixin applies the one rewritten @At to every method the injector binds: a RETURN meant for guard would put the
		// handler on every return of the constructor, which was never split.
		ClassNode mixin = mixin("test/NeoTwoMethods", Ecosystem.NEOFORGE, "guard", List.of(at("TAIL", null)));
		AnnotationNode inject = MixinFit.injectorOf(mixin.methods.get(0));
		MixinPlayerWorldCallbackAdapter.set(inject, "method", List.of("guard", "<init>()V"));
		assertEquals(0, MixinNativeTail.adapt(mixin, repairedTargets()));
	}

	@Test
	void aSelectorIsReadTheWayMixinReadsIt() {
		for (String selector : List.of(
				"net.forbric.kernel.transform.VanillaEarlyReturnsTest$Folded.guard",
				"Lnet/forbric/kernel/transform/VanillaEarlyReturnsTest$Folded;guard",
				"guard (Ljava/lang/Object;Ljava/lang/Object;Ljava/util/List;)V")) {
			ClassNode mixin = mixin("test/NeoSpelled", Ecosystem.NEOFORGE, selector, List.of(at("TAIL", null)));
			assertEquals(1, MixinNativeTail.adapt(mixin, repairedTargets()), selector);
			MixinStubRebind.forget();
		}
		ClassNode quantified = mixin("test/NeoQuantified", Ecosystem.NEOFORGE, "guard*", List.of(at("TAIL", null)));
		assertEquals(0, MixinNativeTail.adapt(quantified, repairedTargets()), "a wildcard is not this class's call");
	}

	@Test
	void aNameOnlySelectorWhoseFirstMatchWasNotSplitIsNotTouched() {
		ClassNode folded = repairedTargets().apply(FOLDED);
		folded.methods.add(0, new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "guard", "()V", null, null));
		ClassNode mixin = mixin("test/NeoOverload", Ecosystem.NEOFORGE, "guard", List.of(at("TAIL", null)));
		assertEquals(0, MixinNativeTail.adapt(mixin, name -> FOLDED.equals(name) ? folded : null), "Mixin binds guard()V, which was never split");
	}

	@Test
	void aNeoForgeTailOnAnInvertedBodyStaysOnTheGuardsReturn() {
		// inverted's folded body ended with the guard's return 0: that was its TAIL, on NeoForge too. Once the body's own
		// return is the tail again, the guard's return is the first, and a NeoForge TAIL names it there.
		ClassNode mixin = mixin("test/NeoInverted", Ecosystem.NEOFORGE, "inverted", List.of(at("TAIL", null)));
		assertEquals(1, MixinNativeTail.adapt(mixin, repairedTargets()));
		List<AnnotationNode> ats = MixinFit.atNodes(MixinFit.injectorOf(mixin.methods.get(0)));
		assertEquals(1, ats.size());
		assertEquals("RETURN", MixinFit.value(ats.get(0), "value"));
		assertEquals(0, MixinFit.value(ats.get(0), "ordinal"), "the guard's return, now return 0 — never the body's");
	}

	@Test
	void aSingleNeoForgeTailOnAnInvertedBodyNeedsOneOrdinal() {
		// The guard's return is ONE return: a single @At carries it.
		ClassNode mixin = mixin("test/NeoInvertedSingle", Ecosystem.NEOFORGE, "invertedVoid", null);
		AnnotationNode injector = MixinFit.injectorOf(mixin.methods.get(0));
		MixinPlayerWorldCallbackAdapter.set(injector, "at", at("TAIL", null));
		assertEquals(1, MixinNativeTail.adapt(mixin, repairedTargets()));
		AnnotationNode at = (AnnotationNode) MixinFit.value(injector, "at");
		assertEquals("RETURN", MixinFit.value(at, "value"));
		assertEquals(0, MixinFit.value(at, "ordinal"));
	}

	@Test
	void aNeoForgeReturnOrdinalOnAnInvertedBodyFollowsItsReturn() {
		// Folded: ordinal 0 was the body's return, ordinal 1 the guard's. Restored, the body's is last and the guard's first.
		ClassNode mixin = mixin("test/NeoInvertedOrdinals", Ecosystem.NEOFORGE, "inverted", List.of(at("RETURN", 0), at("RETURN", 1)));
		assertEquals(1, MixinNativeTail.adapt(mixin, repairedTargets()));
		List<AnnotationNode> ats = MixinFit.atNodes(MixinFit.injectorOf(mixin.methods.get(0)));
		assertEquals(List.of(1, 0), ats.stream().map(a -> MixinFit.value(a, "ordinal")).toList());
	}

	@Test
	void aNeoForgeOrdinalOnABodyReturnThatGaveUpAPathNamesItsBlockAndTheTail() {
		// invertedTwice, folded: return 0 was the body's — its own early path and its end both left there — and return 1
		// the guard's. Restored: the guard's is 0, the body's early path has block 1, the body's end is the tail, 2.
		ClassNode mixin = mixin("test/NeoTwice", Ecosystem.NEOFORGE, "invertedTwice", List.of(at("RETURN", 0), at("TAIL", null)));
		assertEquals(1, MixinNativeTail.adapt(mixin, repairedTargets()));
		List<AnnotationNode> ats = MixinFit.atNodes(MixinFit.injectorOf(mixin.methods.get(0)));
		assertEquals(List.of(1, 2, 0), ats.stream().map(a -> MixinFit.value(a, "ordinal")).toList());
	}

	@Test
	void theReturnOrdinalPassLeavesANeoForgeOrdinalOnAMovedTailToThisOne() {
		// MixinReturnOrdinals runs first and maps a native LAST return to the current last: on NeoForge's folded body the
		// last was the guard's, which is not the last any more. It stands down there, and this maps the ordinal exactly.
		ClassNode mixin = mixin("test/NeoTwiceLast", Ecosystem.NEOFORGE, "invertedTwice", List.of(at("RETURN", 1)));
		java.util.function.Function<String, ClassNode> targets = repairedTargets();
		assertEquals(0, MixinReturnOrdinals.adapt(mixin, targets, (ecosystem, owner) -> FOLDED.equals(owner) ? read(FOLDED) : null));
		assertEquals(1, MixinNativeTail.adapt(mixin, targets));
		assertEquals(List.of(0), MixinFit.atNodes(MixinFit.injectorOf(mixin.methods.get(0))).stream()
				.map(a -> MixinFit.value(a, "ordinal")).toList(), "the guard's return, as the folded body's last was");
	}

	@Test
	void aFabricTailOnAnInvertedBodyKeepsVanillasMeaning() {
		ClassNode mixin = mixin("test/FabricInverted", Ecosystem.FABRIC, "inverted", List.of(at("TAIL", null)));
		assertEquals(0, MixinNativeTail.adapt(mixin, repairedTargets()));
		assertEquals("TAIL", MixinFit.value(MixinFit.atNodes(MixinFit.injectorOf(mixin.methods.get(0))).get(0), "value"));
	}

	@Test
	void aMethodThatWasNotSplitIsNotTouched() {
		ClassNode mixin = mixin("test/NeoUnsplit", Ecosystem.NEOFORGE, "<init>()V", List.of(at("TAIL", null)));
		assertEquals(0, MixinNativeTail.adapt(mixin, repairedTargets()));
	}

	// --- fixtures ---

	private static java.util.function.Function<String, ClassNode> repairedTargets() {
		ClassNode folded = read(FOLDED);
		Map<String, Map<String, List<String>>> rows = new HashMap<>();
		for (MethodNode method : read(VANILLA).methods) {
			if ("<init>".equals(method.name) && "()V".equals(method.desc)) continue;
			rows.put(method.name + method.desc, labels(method));
		}
		restore(folded, rows);
		return name -> FOLDED.equals(name) ? folded : null;
	}

	private static ClassNode mixin(String name, Ecosystem ecosystem, String selector, List<AnnotationNode> ats) {
		ClassNode mixin = new ClassNode();
		mixin.version = Opcodes.V21;
		mixin.access = Opcodes.ACC_PUBLIC;
		mixin.name = name;
		mixin.superName = "java/lang/Object";
		AnnotationNode target = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		target.values = new ArrayList<>(List.of("value", List.of(Type.getObjectType(FOLDED))));
		mixin.invisibleAnnotations = new ArrayList<>(List.of(target));
		MethodNode handler = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "handler",
				"(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, null);
		AnnotationNode inject = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");
		inject.values = new ArrayList<>(List.of("method", List.of(selector)));
		if (ats != null) {
			inject.values.add("at");
			inject.values.add(new ArrayList<>(ats));
		}
		handler.visibleAnnotations = new ArrayList<>(List.of(inject));
		mixin.methods.add(handler);
		MixinStubRebind.noteEcosystem(name, ecosystem);
		return mixin;
	}

	private static AnnotationNode at(String value, Integer ordinal) {
		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new ArrayList<>(List.of("value", value));
		if (ordinal != null) {
			at.values.add("ordinal");
			at.values.add(ordinal);
		}
		return at;
	}

	private static ClassNode read(String internal) {
		try (InputStream in = MixinNativeTailTest.class.getResourceAsStream("/" + internal + ".class")) {
			ClassNode node = new ClassNode();
			new ClassReader(in.readAllBytes()).accept(node, 0);
			return node;
		} catch (Exception e) {
			throw new AssertionError(internal, e);
		}
	}

	// VanillaEarlyReturns keeps its census helpers package-private; reach them the way the census test does.
	@SuppressWarnings("unchecked")
	private static Map<String, List<String>> labels(MethodNode method) {
		return (Map<String, List<String>>) call("labels", new Class<?>[] {MethodNode.class}, method);
	}

	private static void restore(ClassNode node, Map<String, Map<String, List<String>>> rows) {
		call("restore", new Class<?>[] {ClassNode.class, Map.class}, node, rows);
	}

	private static Object call(String name, Class<?>[] types, Object... args) {
		try {
			java.lang.reflect.Method m = VanillaEarlyReturns.class.getDeclaredMethod(name, types);
			m.setAccessible(true);
			return m.invoke(null, args);
		} catch (ReflectiveOperationException e) {
			throw new AssertionError(name, e);
		}
	}
}
