/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;

/**
 * {@link KernelGuestMixinAdapter#judgeAsHanded}: a PARTIAL verdict the config-time pass printed is read again on the mixin as it
 * is handed to Mixin. An injector the config-time read could not anchor, which an adapter that runs when Mixin loads the class
 * moved onto a method that exists and runs, is withdrawn: the mixin leaves the partial count and its preflight row is resolved.
 * One still missing as handed keeps both. The stand-in names belong to no game or mod.
 */
@ResourceLock("ModCatalog")
@ResourceLock("system-properties")
class KernelGuestMixinAdapterHandedTest {
	private static final String CI = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";
	private static final String TARGET = "net/minecraft/world/HandedTarget";

	@AfterEach void reset() {
		ForbricMixinService.setGuestConfigs(List.of());
		PluginDeclinedMixins.reset();
		MixinCompatibility.reset();
		CompatibilityFindings.reset();
		MixinConfigOwners.reset();
		MixinStubRebind.forget();
	}

	private static ClassNode target() {
		ClassNode node = new ClassNode();
		node.version = Opcodes.V21;
		node.access = Opcodes.ACC_PUBLIC;
		node.name = TARGET;
		node.superName = "java/lang/Object";
		for (String name : List.of("render", "carried")) {
			MethodNode method = new MethodNode(Opcodes.ACC_PUBLIC, name, "()V", null, null);
			method.instructions.add(new InsnNode(Opcodes.RETURN));
			node.methods.add(method);
		}
		return node;
	}

	private static MethodNode handler(String name, String selector) {
		return handler(name, selector, 0);
	}

	/** @param require the injector's own count, or null to leave it to the config's {@code defaultRequire} */
	private static MethodNode handler(String name, String selector, Integer require) {
		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new ArrayList<>(List.of("value", "HEAD"));
		AnnotationNode inject = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");
		inject.values = new ArrayList<>(List.of("method", new ArrayList<>(List.of(selector)), "at", new ArrayList<>(List.of(at))));
		if (require != null) inject.values.addAll(List.of("require", require));
		MethodNode method = new MethodNode(Opcodes.ACC_PRIVATE, name, "(" + CI + ")V", null, null);
		method.visibleAnnotations = new ArrayList<>(List.of(inject));
		method.instructions.add(new InsnNode(Opcodes.RETURN));
		return method;
	}

	/** onRender binds render; onGone names a method the merged class does not have, as the config-time read sees it. */
	private static ClassNode mixin(String pkg, String simpleName) {
		ClassNode node = new ClassNode();
		node.version = Opcodes.V21;
		node.access = Opcodes.ACC_PUBLIC;
		node.name = pkg + "/" + simpleName;
		node.superName = "java/lang/Object";
		AnnotationNode type = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		type.values = new ArrayList<>(List.of("value", new ArrayList<>(List.of(Type.getObjectType(TARGET)))));
		node.invisibleAnnotations = new ArrayList<>(List.of(type));
		node.methods.add(handler("onRender", "render"));
		node.methods.add(handler("onGone", "gone"));
		return node;
	}

	private static byte[] bytes(ClassNode node) {
		ClassWriter writer = new ClassWriter(0);
		node.accept(writer);
		return writer.toByteArray();
	}

	private static ClassNode judged(String config, String pkg, String simpleName) {
		return judged(config, pkg, simpleName, null);
	}

	/** As above, for a config that declares {@code plugin}. */
	private static ClassNode judged(String config, String pkg, String simpleName, String plugin) {
		ClassNode mixin = mixin(pkg, simpleName);
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(TARGET + ".class", bytes(target()));
		classes.put(mixin.name + ".class", bytes(mixin));
		byte[] json = ("{\"package\":\"" + pkg.replace('/', '.') + "\",\"required\":true," + (plugin == null ? "" : "\"plugin\":\"" + plugin + "\",")
				+ "\"mixins\":[\"" + simpleName + "\"]}").getBytes(StandardCharsets.UTF_8);
		assertEquals(List.of(), KernelGuestMixinAdapter.unfitMixins(config, json, classes::get), "kept, partial");
		assertTrue(KernelGuestMixinAdapter.partiallyApplied().contains(config + ":" + simpleName), KernelGuestMixinAdapter.partiallyApplied().toString());
		return mixin;
	}

	private static CompatibilityFinding row(String config, String pkg, String simpleName) {
		String id = MixinCompatibility.id(config, pkg.replace('/', '.') + "." + simpleName);
		return CompatibilityFindings.all().stream().filter(f -> f.id().equals(id)).findFirst().orElse(null);
	}

	@Test void anInjectorMovedOntoAMethodThatRunsIsWithdrawnAsHanded() {
		String config = "handed-moved.mixins.json", pkg = "net/example/handed", name = "MovedMixin";
		ClassNode mixin = judged(config, pkg, name);
		assertEquals(CompatibilityFinding.Confidence.SUSPECTED, row(config, pkg, name).confidence());
		// What an adapter that runs when Mixin loads the class does: onGone now names the method that carries its body.
		AnnotationNode inject = MixinFit.injectorOf(mixin.methods.stream().filter(m -> m.name.equals("onGone")).findFirst().orElseThrow());
		inject.values.set(inject.values.indexOf("method") + 1, new ArrayList<>(List.of("carried")));
		KernelGuestMixinAdapter.judgeAsHanded(mixin);
		assertFalse(KernelGuestMixinAdapter.partiallyApplied().contains(config + ":" + name), "it fits as handed to Mixin");
		assertEquals(CompatibilityFinding.Confidence.RESOLVED, row(config, pkg, name).confidence(), CompatibilityFindings.all().toString());
		KernelGuestMixinAdapter.judgeAsHanded(mixin);
		assertEquals(CompatibilityFinding.Confidence.RESOLVED, row(config, pkg, name).confidence(), "read once");
	}

	/** RED control: handed over as the config-time read saw it, the verdict and the row stand. */
	@Test void anInjectorStillMissingAsHandedKeepsTheVerdict() {
		String config = "handed-still.mixins.json", pkg = "net/example/still", name = "StillMixin";
		ClassNode mixin = judged(config, pkg, name);
		KernelGuestMixinAdapter.judgeAsHanded(mixin);
		assertTrue(KernelGuestMixinAdapter.partiallyApplied().contains(config + ":" + name));
		assertEquals(CompatibilityFinding.Confidence.SUSPECTED, row(config, pkg, name).confidence());
	}

	/**
	 * A config with a plugin holds its preflight row back until the load report asks the plugin; the verdict as handed to
	 * Mixin came before that row existed, so it resolved nothing then. It answers the row when the row is written. RED
	 * before the fix: the row was written SUSPECTED at the load report, although the mixin was FIT as handed.
	 */
	@Test void aRowHeldBackForThePluginIsAnsweredByTheVerdictAsHanded() {
		String config = "handed-plugin.mixins.json", pkg = "net/example/handedplugin", name = "PluginMixin";
		ClassNode mixin = judged(config, pkg, name, "net.example.handedplugin.Plugin");
		assertNull(row(config, pkg, name), "held back for the plugin");
		assertEquals(1, PluginDeclinedMixins.pending());
		AnnotationNode inject = MixinFit.injectorOf(mixin.methods.stream().filter(m -> m.name.equals("onGone")).findFirst().orElseThrow());
		inject.values.set(inject.values.indexOf("method") + 1, new ArrayList<>(List.of("carried")));
		KernelGuestMixinAdapter.judgeAsHanded(mixin);
		assertFalse(KernelGuestMixinAdapter.partiallyApplied().contains(config + ":" + name));
		PluginDeclinedMixins.resolve();
		assertEquals(CompatibilityFinding.Confidence.RESOLVED, row(config, pkg, name).confidence(), CompatibilityFindings.all().toString());
	}

	/** Control: still missing as handed, the held-back row is written SUSPECTED as before. */
	@Test void aRowHeldBackForThePluginStaysWhenTheMixinIsStillPartialAsHanded() {
		String config = "handed-plugin-still.mixins.json", pkg = "net/example/handedpluginstill", name = "PluginMixin";
		ClassNode mixin = judged(config, pkg, name, "net.example.handedpluginstill.Plugin");
		KernelGuestMixinAdapter.judgeAsHanded(mixin);
		PluginDeclinedMixins.resolve();
		assertEquals(CompatibilityFinding.Confidence.SUSPECTED, row(config, pkg, name).confidence(), CompatibilityFindings.all().toString());
	}

	// --- a mixin its config's plugin adds from getMixins(): in no list the config-time pass read ---

	/** {@code render()V} calls the merged {@code onRender}; the merged {@code onGone} is there and nothing calls it. */
	private static ClassNode definedWith(ClassNode mixin) {
		ClassNode node = target();
		for (String name : List.of("onRender", "onGone")) {
			MethodNode merged = new MethodNode(Opcodes.ACC_PRIVATE, name, "(" + CI + ")V", null, null);
			AnnotationNode annotation = new AnnotationNode("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;");
			annotation.values = new ArrayList<>(List.of("mixin", mixin.name.replace('/', '.')));
			merged.visibleAnnotations = new ArrayList<>(List.of(annotation));
			merged.instructions.add(new InsnNode(Opcodes.RETURN));
			node.methods.add(merged);
		}
		MethodNode render = node.methods.stream().filter(m -> m.name.equals("render")).findFirst().orElseThrow();
		render.instructions.clear();
		render.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
		render.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		render.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL, TARGET, "onRender", "(" + CI + ")V", false));
		render.instructions.add(new InsnNode(Opcodes.RETURN));
		return node;
	}

	/** The plugin config, with no mixin listed: what the config-time pass reads, which registers the package for Mixin's later reads. */
	private static ClassNode pluginAdded(String config, String pkg, String simpleName) {
		ClassNode mixin = mixin(pkg, simpleName);
		mixin.methods.clear();
		mixin.methods.add(handler("onRender", "render", null));
		mixin.methods.add(handler("onGone", "gone", null));
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(TARGET + ".class", bytes(target()));
		classes.put(mixin.name + ".class", bytes(mixin));
		byte[] json = ("{\"package\":\"" + pkg.replace('/', '.') + "\",\"required\":true,\"plugin\":\"" + pkg.replace('/', '.') + ".Plugin\","
				+ "\"injectors\":{\"defaultRequire\":1},\"mixins\":[]}").getBytes(StandardCharsets.UTF_8);
		assertEquals(List.of(), KernelGuestMixinAdapter.unfitMixins(config, json, classes::get));
		return mixin;
	}

	/**
	 * Judged when Mixin first reads it, it is the PARTIAL a listed mixin would be: counted in the partial summary, a preflight
	 * row on the mod -- written at once, since Mixin never asks a plugin about a mixin the plugin added itself -- and an
	 * injector model, so the final class says which handler did not attach. RED before the fix: one log line, and nothing
	 * counted, reported or modelled.
	 */
	@Test void aPluginAddedMixinThatAppliesOnlyPartiallyIsCountedReportedAndModelled() {
		String config = "handed-late.mixins.json", pkg = "net/example/handedlate", name = "LateMixin";
		ClassNode mixin = pluginAdded(config, pkg, name);
		KernelGuestMixinAdapter.judgeLate(mixin.name, bytes(mixin));
		assertTrue(KernelGuestMixinAdapter.partiallyApplied().contains(config + ":" + name), KernelGuestMixinAdapter.partiallyApplied().toString());
		assertEquals(0, PluginDeclinedMixins.pending(), "not held back: the plugin is never asked about a mixin it added");
		assertNotNull(row(config, pkg, name), CompatibilityFindings.all().toString());
		assertEquals(CompatibilityFinding.Confidence.SUSPECTED, row(config, pkg, name).confidence());

		FinalMixinApplications.remember(mixin);
		FinalMixinApplications.observe(TARGET.replace('/', '.'), bytes(definedWith(mixin)),
				(m, n, d) -> List.of(new FinalMixinApplications.Renamed(n, d)));
		String gone = "mixin-injector:" + config + ":" + pkg.replace('/', '.') + "." + name + "#onGone(" + CI + ")V@" + TARGET.replace('/', '.');
		CompatibilityFinding missing = CompatibilityFindings.all().stream().filter(f -> f.id().equals(gone)).findFirst().orElse(null);
		assertNotNull(missing, CompatibilityFindings.all().toString());
		assertEquals(CompatibilityFinding.Confidence.CONFIRMED, missing.confidence(), "defaultRequire 1: the author's own count");
		assertTrue(CompatibilityFindings.all().stream().noneMatch(f -> f.id().contains("#onRender")), "onRender attached");
	}

	/** Control: the switch leaves plugin-added mixins unjudged, as before -- nothing counted or reported. */
	@Test void withLateJudgmentOffAPluginAddedMixinIsLeftUnjudged() {
		System.setProperty(KernelGuestMixinAdapter.LATE_PROPERTY, "off");
		try {
			String config = "handed-late-off.mixins.json", pkg = "net/example/handedlateoff", name = "LateMixin";
			ClassNode mixin = pluginAdded(config, pkg, name);
			KernelGuestMixinAdapter.judgeLate(mixin.name, bytes(mixin));
			assertFalse(KernelGuestMixinAdapter.partiallyApplied().contains(config + ":" + name));
			assertNull(row(config, pkg, name));
		} finally {
			System.clearProperty(KernelGuestMixinAdapter.LATE_PROPERTY);
		}
	}

	private static ClassNode anonymousTarget(String internalName, String... methods) {
		ClassNode node = new ClassNode();
		node.version = Opcodes.V21;
		node.access = Opcodes.ACC_PUBLIC;
		node.name = internalName;
		node.superName = "java/lang/Object";
		for (String name : methods) {
			MethodNode method = new MethodNode(Opcodes.ACC_PUBLIC, name, "()V", null, null);
			method.instructions.add(new InsnNode(Opcodes.RETURN));
			node.methods.add(method);
		}
		return node;
	}

	private static ClassNode anonymousMixin(String pkg, String simpleName, String targetInternalName) {
		ClassNode node = new ClassNode();
		node.version = Opcodes.V21;
		node.access = Opcodes.ACC_PUBLIC;
		node.name = pkg + "/" + simpleName;
		node.superName = "java/lang/Object";
		AnnotationNode type = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		type.values = new ArrayList<>(List.of("targets", new ArrayList<>(List.of(targetInternalName))));
		node.invisibleAnnotations = new ArrayList<>(List.of(type));
		node.methods.add(handler("onEncode", "encode"));
		node.methods.add(handler("onGone", "gone"));
		return node;
	}

	/**
	 * A Fabric mixin targeting a swapped anonymous class ({@code ItemStack$1 -> $2}) that was PARTIAL at config time has
	 * already been retargeted to {@code $2} by {@code ForbricMixinService.getClassNode} before {@code judgeAsHanded} runs.
	 * Re-applying {@code MixinAnonymousRetarget.home} there would bounce {@code $2} back to {@code $1}, changing the missing
	 * anchor's owner or resolving it against the wrong class and falsely withdrawing the PARTIAL verdict.
	 */
	@Test void aRetargetedAnonymousMixinStillMissingAnAnchorIsNotDoubleRetargetedOrWithdrawn() {
		String config = "handed-anon-still.mixins.json", pkg = "net/example/anonstill", name = "AnonStillMixin";
		String vanillaTarget = "net/minecraft/world/item/ItemStack$1", baseHome = "net/minecraft/world/item/ItemStack$2";
		MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned(config, "anonstill", net.forbric.api.Ecosystem.FABRIC)));
		ClassNode mixin = anonymousMixin(pkg, name, vanillaTarget);
		Map<String, byte[]> classes = new HashMap<>();
		// On this base $2 is where vanilla's $1 moved (has encode, lacks gone); $1 is the swapped class (has both).
		classes.put(baseHome + ".class", bytes(anonymousTarget(baseHome, "encode", "carried")));
		classes.put(vanillaTarget + ".class", bytes(anonymousTarget(vanillaTarget, "encode", "gone")));
		classes.put(mixin.name + ".class", bytes(mixin));
		byte[] json = ("{\"package\":\"" + pkg.replace('/', '.') + "\",\"required\":true,\"mixins\":[\"" + name + "\"]}")
				.getBytes(StandardCharsets.UTF_8);

		assertEquals(List.of(), KernelGuestMixinAdapter.unfitMixins(config, json, classes::get));
		assertTrue(KernelGuestMixinAdapter.partiallyApplied().contains(config + ":" + name), "partial at config time on $2");
		assertEquals(CompatibilityFinding.Confidence.SUSPECTED, row(config, pkg, name).confidence());

		// As ForbricMixinService.getClassNode hands the node over: @Mixin(targets) is already rewritten to $2.
		assertEquals(1, MixinAnonymousRetarget.retarget(mixin, binary -> classes.containsKey(binary.replace('.', '/') + ".class")));
		KernelGuestMixinAdapter.judgeAsHanded(mixin);

		assertTrue(KernelGuestMixinAdapter.partiallyApplied().contains(config + ":" + name),
				"must stay partial on $2 rather than bouncing back to $1 and withdrawing missing anchors");
		assertEquals(CompatibilityFinding.Confidence.SUSPECTED, row(config, pkg, name).confidence(),
				CompatibilityFindings.all().toString());
	}

	/**
	 * The positive half: when an adapter actually repairs the missing anchor on the retargeted home ({@code $2}, where
	 * {@code carried} exists and {@code $1} lacks it), {@code judgeAsHanded} evaluates on {@code $2} without bouncing back
	 * to {@code $1} and without adding a spurious drifted-target soft anchor for {@code $2}, so PARTIAL resolves to FIT.
	 */
	@Test void aRetargetedAnonymousMixinWhoseMissingAnchorMovesOnItsNewHomeResolves() {
		String config = "handed-anon-moved.mixins.json", pkg = "net/example/anonmoved", name = "AnonMovedMixin";
		String vanillaTarget = "net/minecraft/world/item/ItemStack$1", baseHome = "net/minecraft/world/item/ItemStack$2";
		MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned(config, "anonmoved", net.forbric.api.Ecosystem.FABRIC)));
		ClassNode mixin = anonymousMixin(pkg, name, vanillaTarget);
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(baseHome + ".class", bytes(anonymousTarget(baseHome, "encode", "carried")));
		classes.put(vanillaTarget + ".class", bytes(anonymousTarget(vanillaTarget, "encode")));
		classes.put(mixin.name + ".class", bytes(mixin));
		byte[] json = ("{\"package\":\"" + pkg.replace('/', '.') + "\",\"required\":true,\"mixins\":[\"" + name + "\"]}")
				.getBytes(StandardCharsets.UTF_8);

		assertEquals(List.of(), KernelGuestMixinAdapter.unfitMixins(config, json, classes::get));
		assertTrue(KernelGuestMixinAdapter.partiallyApplied().contains(config + ":" + name));

		assertEquals(1, MixinAnonymousRetarget.retarget(mixin, binary -> classes.containsKey(binary.replace('.', '/') + ".class")));
		AnnotationNode inject = MixinFit.injectorOf(mixin.methods.stream().filter(m -> m.name.equals("onGone")).findFirst().orElseThrow());
		inject.values.set(inject.values.indexOf("method") + 1, new ArrayList<>(List.of("carried")));
		KernelGuestMixinAdapter.judgeAsHanded(mixin);

		assertFalse(KernelGuestMixinAdapter.partiallyApplied().contains(config + ":" + name),
				"repaired on $2, the mixin fits as handed to Mixin");
		assertEquals(CompatibilityFinding.Confidence.RESOLVED, row(config, pkg, name).confidence(),
				CompatibilityFindings.all().toString());
	}
}
