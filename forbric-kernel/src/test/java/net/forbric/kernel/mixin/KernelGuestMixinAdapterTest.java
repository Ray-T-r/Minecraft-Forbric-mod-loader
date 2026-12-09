/*
 * Copyright 2026 The Forbric Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import net.forbric.api.Ecosystem;
import net.forbric.api.ModCatalog;
import net.forbric.kernel.ExpectCaught;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * The adapter must drop a guest mixin exactly when the members it names no longer exist on the merged target —
 * not because of who owns the target class. Targets and mixins are synthesized with ASM so the test does not depend
 * on a real fabric-api jar or a real staged base.
 *
 * <p>The two cases that decide correctness, both measured on the real client set before being written down here:
 * the orphaned-{@code @Shadow} archetype MUST be caught ({@code GuiRenderer.pictureInPictureRenderers} — declared,
 * never assigned), and a PUBLIC field written by some other class MUST NOT be
 * ({@code MovingBlockRenderState.biome} — a render-state DTO, the shape renderer mods target most).
 */
@org.junit.jupiter.api.parallel.ResourceLock("ModCatalog")
class KernelGuestMixinAdapterTest {
	@org.junit.jupiter.api.BeforeEach
	@org.junit.jupiter.api.AfterEach
	void clearCompatibilityEvidence() {
		net.forbric.api.CompatibilityFindings.reset();
		KernelGuestMixinAdapter.resetForTests();
	}

	private static final String PKG = "net/example/mixin";
	private static final String SHADOW = "Lorg/spongepowered/asm/mixin/Shadow;";

	// --- synthetic base targets -------------------------------------------------------------------------

	/**
	 * A target declaring {@code field} of type {@code Ljava/util/Map;}, assigned in {@code <init>} only when
	 * {@code assigned}. Unassigned + private is the orphaned archetype.
	 */
	private static byte[] target(String internalName, String field, int access, boolean assigned) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		cw.visitField(access, field, "Ljava/util/Map;", null, null).visitEnd();

		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		if (assigned) {
			ctor.visitVarInsn(Opcodes.ALOAD, 0);
			ctor.visitInsn(Opcodes.ACONST_NULL);
			ctor.visitFieldInsn(Opcodes.PUTFIELD, internalName, field, "Ljava/util/Map;");
		}
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(3, 1);
		ctor.visitEnd();

		// A method the mixins below can anchor an @Inject on.
		MethodVisitor render = cw.visitMethod(Opcodes.ACC_PUBLIC, "render", "()V", null, null);
		render.visitCode();
		render.visitInsn(Opcodes.RETURN);
		render.visitMaxs(0, 1);
		render.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	// --- synthetic guest mixins --------------------------------------------------------------------------------

	private static ClassWriter beginMixin(String simpleName, String targetInternalName, String... interfaces) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, PKG + "/" + simpleName, null, "java/lang/Object",
				interfaces.length == 0 ? null : interfaces);
		AnnotationVisitor mixin = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		AnnotationVisitor arr = mixin.visitArray("value");
		arr.visit(null, Type.getObjectType(targetInternalName));
		arr.visitEnd();
		mixin.visitEnd();
		return cw;
	}

	/** A mixin that {@code @Shadow}s one Map field and injects into {@code render}. */
	private static byte[] shadowingMixin(String simpleName, String target, String field, String... interfaces) {
		ClassWriter cw = beginMixin(simpleName, target, interfaces);
		FieldVisitor fv = cw.visitField(Opcodes.ACC_PRIVATE, field, "Ljava/util/Map;", null, null);
		fv.visitAnnotation(SHADOW, false).visitEnd();
		fv.visitEnd();

		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE, "onRender", "()V", null, null);
		AnnotationVisitor inject = mv.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", false);
		AnnotationVisitor methods = inject.visitArray("method");
		methods.visit(null, "render");
		methods.visitEnd();
		inject.visitEnd();
		mv.visitCode();
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 1);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** A mixin whose @Inject names a method the target does not have. */
	private static byte[] danglingMixin(String simpleName, String target) {
		ClassWriter cw = beginMixin(simpleName, target);
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE, "onGone", "()V", null, null);
		AnnotationVisitor inject = mv.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", false);
		AnnotationVisitor methods = inject.visitArray("method");
		methods.visit(null, "methodThatNoLongerExists");
		methods.visitEnd();
		inject.visitEnd();
		mv.visitCode();
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 1);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** One anchor resolves ({@code render}) and one does not ({@code methodThatNoLongerExists}) — PARTIAL. */
	private static byte[] halfMixin(String simpleName, String target) {
		ClassWriter cw = beginMixin(simpleName, target);
		for (String[] spec : new String[][] {{"onRender", "render"}, {"onGone", "methodThatNoLongerExists"}}) {
			MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE, spec[0], "()V", null, null);
			AnnotationVisitor inject = mv.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", false);
			AnnotationVisitor methods = inject.visitArray("method");
			methods.visit(null, spec[1]);
			methods.visitEnd();
			inject.visitEnd();
			mv.visitCode();
			mv.visitInsn(Opcodes.RETURN);
			mv.visitMaxs(0, 1);
			mv.visitEnd();
		}
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** A mixin whose one injector lists SEVERAL candidate selectors — Mixin's require=1 alternatives idiom. */
	private static byte[] multiSelectorMixin(String simpleName, String target, String... selectors) {
		ClassWriter cw = beginMixin(simpleName, target);
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE, "onEither", "()V", null, null);
		AnnotationVisitor inject = mv.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", false);
		AnnotationVisitor methods = inject.visitArray("method");
		for (String s : selectors) methods.visit(null, s);
		methods.visitEnd();
		inject.visitEnd();
		mv.visitCode();
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 1);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** A mixin that casts its target to {@code contract} — the dependent half of a cast contract. */
	private static byte[] castingMixin(String simpleName, String target, String contract) {
		ClassWriter cw = beginMixin(simpleName, target);
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE, "onRender", "()V", null, null);
		AnnotationVisitor inject = mv.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", false);
		AnnotationVisitor methods = inject.visitArray("method");
		methods.visit(null, "render");
		methods.visitEnd();
		inject.visitEnd();
		mv.visitCode();
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		mv.visitTypeInsn(Opcodes.CHECKCAST, contract);
		mv.visitInsn(Opcodes.POP);
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(1, 1);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] accessorMixin(String simpleName, String targetInternalName) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE,
				PKG + "/" + simpleName, null, "java/lang/Object", null);
		AnnotationVisitor mixin = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		AnnotationVisitor arr = mixin.visitArray("value");
		arr.visit(null, Type.getObjectType(targetInternalName));
		arr.visitEnd();
		mixin.visitEnd();

		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "getThing", "()I", null, null);
		mv.visitAnnotation("Lorg/spongepowered/asm/mixin/gen/Accessor;", false).visitEnd();
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] config(String pkg, String... clientMixins) {
		StringBuilder sb = new StringBuilder("{\"package\":\"").append(pkg).append("\",\"client\":[");
		for (int i = 0; i < clientMixins.length; i++) {
			if (i > 0) sb.append(',');
			sb.append('"').append(clientMixins[i]).append('"');
		}
		sb.append("]}");
		return sb.toString().getBytes(StandardCharsets.UTF_8);
	}

	/** The same config with a {@code plugin}, which is what makes the attribution deferrable. */
	private static byte[] configWithPlugin(String pkg, String plugin, String... clientMixins) {
		String json = new String(config(pkg, clientMixins), StandardCharsets.UTF_8);
		return json.replaceFirst("^\\{", java.util.regex.Matcher.quoteReplacement("{\"plugin\":\"" + plugin + "\","))
				.getBytes(StandardCharsets.UTF_8);
	}

	private static Function<String, byte[]> resolver(Map<String, byte[]> classes) {
		return path -> classes.get(path);
	}

	// --- tests --------------------------------------------------------------------------------------------------

	@Test
	void dropsOrphanedShadowButKeepsAnIntactMixinOnTheSameOwnedPackage() {
		String gui = "net/minecraft/client/gui/render/SomeGuiThing";
		String ok = "net/minecraft/client/renderer/LevelRenderer";
		Map<String, byte[]> classes = new HashMap<>();
		// The archetype: private, declared, NEVER assigned.
		classes.put(gui + ".class", target(gui, "orphanedRenderers", Opcodes.ACC_PRIVATE, false));
		// Same owned package, but the shadowed field is assigned — under the OLD rule this was dropped too.
		classes.put(ok + ".class", target(ok, "sectionsToRender", Opcodes.ACC_PRIVATE, true));

		classes.put(PKG + "/GuiRendererMixin.class",
				shadowingMixin("GuiRendererMixin", gui, "orphanedRenderers"));
		classes.put(PKG + "/LevelRendererMixin.class",
				shadowingMixin("LevelRendererMixin", ok, "sectionsToRender"));

		List<String> dropped = KernelGuestMixinAdapter.unfitMixins("example.mixins.json",
				config(PKG.replace('/', '.'), "GuiRendererMixin", "LevelRendererMixin"), resolver(classes));

		assertEquals(List.of("GuiRendererMixin"), dropped,
				"only the orphaned-@Shadow mixin should be dropped; owning the package is not a hazard");
	}

	@Test
	void onlyTheArraysMixinPreparesOnThisSideAreJudged() {
		String t = "net/minecraft/client/renderer/GameRenderer";
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(t + ".class", target(t, "unused", Opcodes.ACC_PRIVATE, true));
		classes.put(PKG + "/ClientUnfit.class", danglingMixin("ClientUnfit", t));
		classes.put(PKG + "/ServerUnfit.class", danglingMixin("ServerUnfit", t));
		classes.put(PKG + "/CommonUnfit.class", danglingMixin("CommonUnfit", t));
		byte[] cfg = ("{\"package\":\"" + PKG.replace('/', '.') + "\",\"required\":true,\"mixins\":[\"CommonUnfit\"],"
				+ "\"client\":[\"ClientUnfit\"],\"server\":[\"ServerUnfit\"]}").getBytes(StandardCharsets.UTF_8);

		// fusion's client-array mixin was judged on a dedicated server, recorded as a required loss, and the
		// default STRICT policy stopped a server that would never have applied it.
		assertEquals(List.of("CommonUnfit", "ServerUnfit"), KernelGuestMixinAdapter.unfitMixins("s.mixins.json", cfg,
				resolver(classes), net.fabricmc.api.EnvType.SERVER));
		assertEquals(List.of("CommonUnfit", "ClientUnfit"), KernelGuestMixinAdapter.unfitMixins("s.mixins.json", cfg,
				resolver(classes), net.fabricmc.api.EnvType.CLIENT));
		assertEquals(List.of("CommonUnfit", "ClientUnfit", "ServerUnfit"),
				KernelGuestMixinAdapter.unfitMixins("s.mixins.json", cfg, resolver(classes)), "no side known: every array");

		System.setProperty(KernelGuestMixinAdapter.SIDED_PROPERTY, "off");
		try {
			assertEquals(List.of("CommonUnfit", "ClientUnfit", "ServerUnfit"), KernelGuestMixinAdapter.unfitMixins(
					"s.mixins.json", cfg, resolver(classes), net.fabricmc.api.EnvType.SERVER), "the switch judges both sides");
		} finally {
			System.clearProperty(KernelGuestMixinAdapter.SIDED_PROPERTY);
		}
	}

	@Test
	void keepsAPublicFieldWrittenElsewhere() {
		// MovingBlockRenderState.biome: public, read in-class, written by whoever populates the render state.
		// A class-local putfield scan calls this orphaned; judging only private fields is what makes it sound.
		String state = "net/minecraft/client/renderer/block/MovingBlockRenderState";
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(state + ".class", target(state, "biome", Opcodes.ACC_PUBLIC, false));
		classes.put(PKG + "/MovingBlockRenderStateMixin.class",
				shadowingMixin("MovingBlockRenderStateMixin", state, "biome"));

		assertTrue(KernelGuestMixinAdapter.unfitMixins("example.mixins.json",
				config(PKG.replace('/', '.'), "MovingBlockRenderStateMixin"), resolver(classes)).isEmpty(),
				"a public field may legitimately be assigned by another class — never call it orphaned");
	}

	@Test
	void aSuppressedMixinMarksItsOwningModDegraded() {
		List<ModCatalog.Entry> previous = ModCatalog.everything();
		try {
			MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned("x.mixins.json", "xmod", Ecosystem.FABRIC)));
			ModCatalog.publish(List.of(new ModCatalog.Entry(Ecosystem.FABRIC, "xmod", "X", "1", "", List.of(), "x.jar", "", "")));
			String t = "net/minecraft/client/renderer/GameRenderer";
			Map<String, byte[]> classes = new HashMap<>();
			classes.put(t + ".class", target(t, "unused", Opcodes.ACC_PRIVATE, true));
			classes.put(PKG + "/Dangling.class", danglingMixin("Dangling", t));

			assertEquals(List.of("Dangling"), KernelGuestMixinAdapter.unfitMixins("x.mixins.json",
					config(PKG.replace('/', '.'), "Dangling"), resolver(classes)));
			assertEquals(1, ModCatalog.failures().size(), "the owning mod's row says what was left out");
			ModCatalog.Entry xmod = ModCatalog.failures().get(0);
			assertEquals("xmod", xmod.modId());
			assertEquals(ModCatalog.Status.DEGRADED, xmod.status());
			assertTrue(xmod.statusDetail().contains("Dangling"), xmod.statusDetail());
		} finally {
			MixinConfigOwners.reset();
			ModCatalog.publish(previous);
		}
	}

	/**
	 * Iris' case: a mixin whose target exists only in the build of a duplicated mod the kernel did not load.
	 * Mixin says nothing about a target that never loads, so without this the mod boots clean and the interface
	 * the mixin was there to implant is missing — a ClassCastException at the first use, minutes later.
	 */
	@Test
	void aMixinTargetingAnArbitratedAwayClassIsNamedInsteadOfBeingSilentlyInert() {
		List<ModCatalog.Entry> previous = ModCatalog.everything();
		try {
			net.forbric.kernel.boot.ArbitratedAwayClasses.reset();
			MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned("iris.mixins.json", "iris", Ecosystem.FABRIC)));
			ModCatalog.publish(List.of(new ModCatalog.Entry(Ecosystem.FABRIC, "iris", "Iris", "1", "", List.of(), "i.jar", "", "")));
			String gone = "net/caffeinemc/mods/sodium/fabric/render/FluidRendererImpl";
			net.forbric.kernel.boot.ArbitratedAwayClasses.record(List.of(gone.replace('/', '.')),
					new net.forbric.kernel.boot.ArbitratedAwayClasses.Loss("sodium", Ecosystem.FABRIC,
							Ecosystem.NEOFORGE, "sodium-fabric-0.9.2.jar"));

			// The target's bytes are deliberately STILL SERVABLE, because in the live boot they were: the losing
			// jar stays readable on the owned classpath even though its classes are not the ones in play. A
			// resource check was silent on exactly this case; membership of the registry is the whole test.
			Map<String, byte[]> classes = new HashMap<>();
			classes.put(gone + ".class", target(gone, "unused", Opcodes.ACC_PRIVATE, true));
			classes.put(PKG + "/MixinFluidRendererImpl.class", danglingMixin("MixinFluidRendererImpl", gone));

			assertTrue(KernelGuestMixinAdapter.unfitMixins("iris.mixins.json",
					config(PKG.replace('/', '.'), "MixinFluidRendererImpl"), resolver(classes)).isEmpty(),
					"nothing is suppressed — the mixin was never going to apply; what was missing is the report");
			assertEquals(1, ModCatalog.failures().size());
			String detail = ModCatalog.failures().get(0).statusDetail();
			assertTrue(detail.contains("FluidRendererImpl"), detail);
			assertTrue(detail.contains("sodium"), "the row must name the mod whose build was arbitrated away: " + detail);
			// And the ledger has it: the target never loads, so the mixin is confirmed not to run — but a missing
			// target is only a warning to native Mixin, so it is not a necessary loss that stops a launch.
			var finding = net.forbric.api.CompatibilityFindings.all().stream()
					.filter(f -> f.id().equals(MixinCompatibility.id("iris.mixins.json",
							PKG.replace('/', '.') + ".MixinFluidRendererImpl"))).findFirst().orElseThrow();
			assertEquals(net.forbric.api.CompatibilityFinding.Confidence.CONFIRMED, finding.confidence());
			assertFalse(finding.required());
			assertTrue(net.forbric.api.CompatibilityFindings.confirmedRequired().isEmpty());
		} finally {
			net.forbric.kernel.boot.ArbitratedAwayClasses.reset();
			MixinConfigOwners.reset();
			ModCatalog.publish(previous);
		}
	}

	/**
	 * An addon of the OTHER of two independent mods sharing an id (Create: Adapted's addon beside Create Fly): its
	 * target is not a platform class of the mod that loaded, it is part of a mod that is not running at all. The row
	 * says so instead of offering "install the other build", which for a different mod means nothing.
	 */
	@Test
	void aMixinWrittenForTheOtherOfTwoIndependentModsSharingAnIdSaysSo() {
		List<ModCatalog.Entry> previous = ModCatalog.everything();
		try {
			net.forbric.kernel.boot.ArbitratedAwayClasses.reset();
			MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned("addon.mixins.json", "portxaddon", Ecosystem.NEOFORGE)));
			ModCatalog.publish(List.of(new ModCatalog.Entry(Ecosystem.NEOFORGE, "portxaddon", "Addon", "1", "", List.of(), "a.jar", "", "")));
			String gone = "com/adaptedport/portx/AllBlocks";
			net.forbric.kernel.boot.ArbitratedAwayClasses.record(List.of(gone.replace('/', '.')),
					new net.forbric.kernel.boot.ArbitratedAwayClasses.Loss("portx", Ecosystem.NEOFORGE, Ecosystem.FABRIC,
							"portx-neoforge.jar", net.forbric.kernel.boot.ArbitratedAwayClasses.Kind.INDEPENDENT));
			Map<String, byte[]> classes = new HashMap<>();
			classes.put(PKG + "/AllBlocksMixin.class", danglingMixin("AllBlocksMixin", gone));

			assertTrue(KernelGuestMixinAdapter.unfitMixins("addon.mixins.json",
					config(PKG.replace('/', '.'), "AllBlocksMixin"), resolver(classes)).isEmpty());
			assertEquals(1, ModCatalog.failures().size());
			String detail = ModCatalog.failures().get(0).statusDetail();
			assertTrue(detail.contains("a different mod that uses the id portx"), detail);
			assertTrue(detail.contains("portx-neoforge.jar"), detail);
			assertFalse(detail.contains(" build "), "two independent mods are not two builds of one: " + detail);
		} finally {
			net.forbric.kernel.boot.ArbitratedAwayClasses.reset();
			MixinConfigOwners.reset();
			ModCatalog.publish(previous);
		}
	}

	/** A target that is merely absent — no arbitration removed it — is an ordinary compat mixin and stays quiet. */
	@Test
	void aMixinForAModThatIsSimplyNotInstalledIsNotReported() {
		List<ModCatalog.Entry> previous = ModCatalog.everything();
		try {
			net.forbric.kernel.boot.ArbitratedAwayClasses.reset();
			MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned("q.mixins.json", "qmod", Ecosystem.FABRIC)));
			ModCatalog.publish(List.of(new ModCatalog.Entry(Ecosystem.FABRIC, "qmod", "Q", "1", "", List.of(), "q.jar", "", "")));
			Map<String, byte[]> classes = new HashMap<>();
			classes.put(PKG + "/MixinAbsent.class", danglingMixin("MixinAbsent", "de/example/NotInstalled"));

			KernelGuestMixinAdapter.unfitMixins("q.mixins.json",
					config(PKG.replace('/', '.'), "MixinAbsent"), resolver(classes));

			assertTrue(ModCatalog.failures().isEmpty(),
					"a compat mixin for an uninstalled mod is normal, and marking it would be the false positive "
							+ "this report exists to avoid");
		} finally {
			MixinConfigOwners.reset();
			ModCatalog.publish(previous);
		}
	}

	/**
	 * Iris beside a Sodium that stopped making the call Iris redirects: the anchor misses on ANOTHER MOD's class.
	 * Nothing has been observed to fail yet, so the finding is only SUSPECTED and asks nobody to continue or quit —
	 * but a suspicion still belongs in the details. The dependency dialog's mixin section reads ForeignMixinBreaks
	 * and the Mods screen reads the row; with neither fed, the render crash a frame later names no mod at all.
	 */
	@Test
	void aMissOnAnotherModsClassReachesTheDialogAndTheRowButStaysSuspected() {
		List<ModCatalog.Entry> previous = ModCatalog.everything();
		try {
			ForeignMixinBreaks.reset();
			MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned("iris.mixins.json", "iris", Ecosystem.FABRIC)));
			ModCatalog.publish(List.of(new ModCatalog.Entry(Ecosystem.FABRIC, "iris", "Iris", "1", "", List.of(), "i.jar", "", "")));
			String sodium = "net/caffeinemc/mods/sodium/client/render/chunk/RenderRegionManager";
			Map<String, byte[]> classes = new HashMap<>();
			classes.put(sodium + ".class", target(sodium, "unused", Opcodes.ACC_PRIVATE, true));
			classes.put(PKG + "/MixinRenderRegionManager.class", halfMixin("MixinRenderRegionManager", sodium));

			assertTrue(KernelGuestMixinAdapter.unfitMixins("iris.mixins.json",
					config(PKG.replace('/', '.'), "MixinRenderRegionManager"), resolver(classes)).isEmpty(),
					"a half-fitting cross-mod mixin is kept, like every PARTIAL");

			List<ForeignMixinBreaks.Break> breaks = ForeignMixinBreaks.all();
			assertEquals(1, breaks.size(), "the dependency dialog's mixin section is fed");
			assertEquals("iris.mixins.json", breaks.get(0).config());
			assertEquals("MixinRenderRegionManager", breaks.get(0).mixin());
			assertTrue(breaks.get(0).anchors().stream().anyMatch(a -> a.contains("methodThatNoLongerExists")),
					breaks.get(0).anchors().toString());

			assertEquals(1, ModCatalog.failures().size(), "the Mods screen names the mod");
			assertEquals(ModCatalog.Status.DEGRADED, ModCatalog.failures().get(0).status());
			assertTrue(ModCatalog.failures().get(0).statusDetail().contains("another mod's class"),
					ModCatalog.failures().get(0).statusDetail());

			var finding = net.forbric.api.CompatibilityFindings.all().stream()
					.filter(f -> f.id().equals(MixinCompatibility.id("iris.mixins.json",
							PKG.replace('/', '.') + ".MixinRenderRegionManager"))).findFirst().orElseThrow();
			assertEquals(net.forbric.api.CompatibilityFinding.Confidence.SUSPECTED, finding.confidence());
			assertTrue(net.forbric.api.CompatibilityFindings.confirmedRequired().isEmpty(),
					"a preflight suspicion never asks the player to continue or quit");
		} finally {
			ForeignMixinBreaks.reset();
			MixinConfigOwners.reset();
			ModCatalog.publish(previous);
		}
	}

	/**
	 * A mixin on {@code ByteBufCodecs$15}, whose vanilla body this base renumbered to a class this resolver does not
	 * carry, so nothing can move it.
	 * Every handler then binds — to the unrelated class that now carries that name — and the final-class check
	 * sees all of them attached. That is the evidence for "the anchors resolved", which is all it may discharge;
	 * the drift is a question about WHICH class, and it has to survive the attachment.
	 */
	@Test
	void aDriftedTargetIsNotDischargedByItsHandlersAttaching() {
		MixinCompatibility.reset();
		try {
			MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned("drift.mixins.json", "driftmod", Ecosystem.FABRIC)));
			String drifted = "net/minecraft/network/codec/ByteBufCodecs$15";
			String mixinClass = PKG.replace('/', '.') + ".CodecMixin";
			Map<String, byte[]> classes = new HashMap<>();
			classes.put(drifted + ".class", target(drifted, "unused", Opcodes.ACC_PRIVATE, true));
			classes.put(PKG + "/CodecMixin.class", shadowingMixin("CodecMixin", drifted, "unused"));
			byte[] cfg = ("{\"required\":true,\"package\":\"" + PKG.replace('/', '.') + "\",\"mixins\":[\"CodecMixin\"],"
					+ "\"injectors\":{\"defaultRequire\":1}}").getBytes(StandardCharsets.UTF_8);

			MixinCompatibility.rememberOriginalConfig("drift.mixins.json", cfg);
			assertTrue(KernelGuestMixinAdapter.unfitMixins("drift.mixins.json", cfg, resolver(classes)).isEmpty(),
					"a drifted target is PARTIAL and kept");

			org.objectweb.asm.tree.ClassNode mixin = new org.objectweb.asm.tree.ClassNode();
			new org.objectweb.asm.ClassReader(classes.get(PKG + "/CodecMixin.class")).accept(mixin, 0);
			FinalMixinApplications.remember(mixin);
			// The final class: the merged handler, and the call the injector made to it.
			ClassWriter cw = new ClassWriter(0);
			cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, drifted, null, "java/lang/Object", null);
			MethodVisitor handler = cw.visitMethod(Opcodes.ACC_PRIVATE, "handler$000$onRender", "()V", null, null);
			AnnotationVisitor merged = handler.visitAnnotation("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;", true);
			merged.visit("mixin", mixinClass);
			merged.visitEnd();
			handler.visitCode();
			handler.visitInsn(Opcodes.RETURN);
			handler.visitMaxs(0, 1);
			handler.visitEnd();
			MethodVisitor render = cw.visitMethod(Opcodes.ACC_PUBLIC, "render", "()V", null, null);
			render.visitCode();
			render.visitVarInsn(Opcodes.ALOAD, 0);
			render.visitMethodInsn(Opcodes.INVOKESPECIAL, drifted, "handler$000$onRender", "()V", false);
			render.visitInsn(Opcodes.RETURN);
			render.visitMaxs(1, 1);
			render.visitEnd();
			cw.visitEnd();
			FinalMixinApplications.observe(drifted.replace('/', '.'), cw.toByteArray(),
					(m, name, desc) -> List.of(new FinalMixinApplications.Renamed("handler$000$" + name, desc)));

			var findings = net.forbric.api.CompatibilityFindings.all();
			var whole = findings.stream().filter(f -> f.id().equals(MixinCompatibility.id("drift.mixins.json", mixinClass)))
					.findFirst().orElseThrow();
			assertEquals(net.forbric.api.CompatibilityFinding.Confidence.RESOLVED, whole.confidence(),
					"every anchor attached, and that part of the suspicion is answered");
			var drift = findings.stream().filter(f -> f.id().equals(MixinCompatibility.driftId("drift.mixins.json", mixinClass)))
					.findFirst().orElseThrow(() -> new AssertionError("no drift row survived: " + findings));
			assertEquals(net.forbric.api.CompatibilityFinding.Confidence.SUSPECTED, drift.confidence(),
					"attachment cannot say the handlers bound to the class vanilla compiled at that name");
			assertTrue(drift.evidence().stream().anyMatch(e -> e.contains("ByteBufCodecs$15")), drift.evidence().toString());
			assertTrue(net.forbric.api.CompatibilityFindings.confirmedRequired().isEmpty());
		} finally {
			MixinCompatibility.reset();
			MixinConfigOwners.reset();
		}
	}

	@Test
	void aConfigWithAPluginHoldsTheMarkBackUntilThePluginIsAsked() {
		List<ModCatalog.Entry> previous = ModCatalog.everything();
		try {
			PluginDeclinedMixins.reset();
			MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned("p.mixins.json", "pmod", Ecosystem.FABRIC)));
			ModCatalog.publish(List.of(new ModCatalog.Entry(Ecosystem.FABRIC, "pmod", "P", "1", "", List.of(), "p.jar", "", "")));
			String t = "net/minecraft/client/renderer/GameRenderer";
			Map<String, byte[]> classes = new HashMap<>();
			classes.put(t + ".class", target(t, "unused", Opcodes.ACC_PRIVATE, true));
			classes.put(PKG + "/Dangling.class", danglingMixin("Dangling", t));

			// Same suppression as the test above; the only difference is that this config declares a plugin, and
			// the plugin is the one party that knows whether the mod wanted this mixin here at all.
			assertEquals(List.of("Dangling"), KernelGuestMixinAdapter.unfitMixins("p.mixins.json",
					configWithPlugin(PKG.replace('/', '.'), "com.example.ExamplePlugin", "Dangling"),
					resolver(classes)));
			assertTrue(ModCatalog.failures().isEmpty(), "the mark waits for the plugin's answer");
			assertEquals(1, PluginDeclinedMixins.pending());

			// No plugin instance was ever built, so there is no answer — and no answer marks the mod.
			PluginDeclinedMixins.resolve();
			assertEquals(1, ModCatalog.failures().size());
			assertTrue(ModCatalog.failures().get(0).statusDetail().contains("Dangling"));
		} finally {
			PluginDeclinedMixins.reset();
			MixinConfigOwners.reset();
			ModCatalog.publish(previous);
		}
	}

	/** Declines the mixin for the first target only, the way a plugin reading {@code targetClassName} can. */
	public static final class FirstTargetDecliningPlugin {
		public boolean shouldApplyMixin(String target, String mixin) {
			return !"net.minecraft.client.renderer.GameRenderer".equals(target);
		}
	}

	/** The kernel removes a mixin from EVERY target, so the plugin must be asked about every target too. */
	@Test
	void aSuppressionIsSettledAgainstEveryTargetNotJustTheFirst() {
		List<ModCatalog.Entry> previous = ModCatalog.everything();
		try {
			PluginDeclinedMixins.reset();
			MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned("p.mixins.json", "pmod", Ecosystem.FABRIC)));
			ModCatalog.publish(List.of(new ModCatalog.Entry(Ecosystem.FABRIC, "pmod", "P", "1", "", List.of(), "p.jar", "", "")));
			String first = "net/minecraft/client/renderer/GameRenderer";
			String second = "net/minecraft/client/renderer/LevelRenderer";
			Map<String, byte[]> classes = new HashMap<>();
			classes.put(first + ".class", target(first, "unused", Opcodes.ACC_PRIVATE, true));
			classes.put(second + ".class", target(second, "unused", Opcodes.ACC_PRIVATE, true));
			ClassWriter cw = new ClassWriter(0);
			cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, PKG + "/Both", null, "java/lang/Object", null);
			AnnotationVisitor at = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
			AnnotationVisitor value = at.visitArray("value");
			value.visit(null, Type.getObjectType(first));
			value.visit(null, Type.getObjectType(second));
			value.visitEnd();
			at.visitEnd();
			MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE, "onGone", "()V", null, null);
			AnnotationVisitor inject = mv.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", false);
			AnnotationVisitor methods = inject.visitArray("method");
			methods.visit(null, "methodThatNoLongerExists");
			methods.visitEnd();
			inject.visitEnd();
			mv.visitCode();
			mv.visitInsn(Opcodes.RETURN);
			mv.visitMaxs(0, 1);
			mv.visitEnd();
			cw.visitEnd();
			classes.put(PKG + "/Both.class", cw.toByteArray());

			assertEquals(List.of("Both"), KernelGuestMixinAdapter.unfitMixins("p.mixins.json",
					configWithPlugin(PKG.replace('/', '.'), FirstTargetDecliningPlugin.class.getName(), "Both"),
					resolver(classes)));
			PluginDeclinedMixins.rememberPlugin(new FirstTargetDecliningPlugin());
			PluginDeclinedMixins.resolve();

			assertEquals(1, ModCatalog.failures().size(),
					"the plugin would have applied the mixin to LevelRenderer, so leaving it out there is a loss");
		} finally {
			PluginDeclinedMixins.reset();
			MixinConfigOwners.reset();
			ModCatalog.publish(previous);
		}
	}

	@Test
	void anUnownedConfigMarksNobody() {
		List<ModCatalog.Entry> previous = ModCatalog.everything();
		try {
			MixinConfigOwners.reset();
			ModCatalog.publish(List.of(new ModCatalog.Entry(Ecosystem.FABRIC, "xmod", "X", "1", "", List.of(), "x.jar", "", "")));
			String t = "net/minecraft/client/renderer/GameRenderer";
			Map<String, byte[]> classes = new HashMap<>();
			classes.put(t + ".class", target(t, "unused", Opcodes.ACC_PRIVATE, true));
			classes.put(PKG + "/Dangling.class", danglingMixin("Dangling", t));

			assertEquals(List.of("Dangling"), KernelGuestMixinAdapter.unfitMixins("x.mixins.json",
					config(PKG.replace('/', '.'), "Dangling"), resolver(classes)));
			assertTrue(ModCatalog.failures().isEmpty(), "a config with no single owner names no mod: a wrong name is worse than none");
		} finally {
			ModCatalog.publish(previous);
		}
	}

	@Test
	void dropsAMixinWhoseInjectTargetIsGone() {
		String t = "net/minecraft/client/renderer/GameRenderer";
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(t + ".class", target(t, "unused", Opcodes.ACC_PRIVATE, true));
		classes.put(PKG + "/GoneMixin.class", danglingMixin("GoneMixin", t));

		assertEquals(List.of("GoneMixin"), KernelGuestMixinAdapter.unfitMixins("example.mixins.json",
				config(PKG.replace('/', '.'), "GoneMixin"), resolver(classes)));
	}

	@Test
	void oneOfSeveralSelectorsResolvingIsAFullyAppliedInjector() {
		// Mixin's `method` list is a set of CANDIDATES, not a conjunction: require=1 counts matches across the
		// whole list, so mods ship alternative names to span mappings. Iris's LevelRenderer mixin carries both
		// lambda$addSkyPass$0 and lambda$addSkyPass$8 for one handler; judging each selector separately reported
		// 11 of its 41 anchors missing while the injector was installed the whole time.
		String t = "net/minecraft/client/renderer/GameRenderer";
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(t + ".class", target(t, "unused", Opcodes.ACC_PRIVATE, true));
		classes.put(PKG + "/AltMixin.class", multiSelectorMixin("AltMixin", t, "renderUnderOldName", "render"));

		String previous = System.setProperty("forbric.mixinFit", "strict");
		try {
			// FIT, not PARTIAL — so even strict keeps it.
			assertEquals(List.of(), KernelGuestMixinAdapter.unfitMixins("example.mixins.json",
					config(PKG.replace('/', '.'), "AltMixin"), resolver(classes)));
		} finally {
			if (previous == null) System.clearProperty("forbric.mixinFit");
			else System.setProperty("forbric.mixinFit", previous);
		}
	}

	@Test
	void aRegexSelectorIsNotJudged() {
		// fabric-permission-api-v1's CommandSourceStackMixin selects every builder with `/^with/
		// desc=/CommandSourceStack;$/`. Matching that means reimplementing Mixin's selector engine; treating it
		// as a literal method name reports a miss for something Mixin resolves fine. Un-judgeable → resolved.
		String t = "net/minecraft/commands/CommandSourceStack";
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(t + ".class", target(t, "unused", Opcodes.ACC_PRIVATE, true));
		classes.put(PKG + "/RegexMixin.class",
				multiSelectorMixin("RegexMixin", t, "/^with/ desc=/CommandSourceStack;$/"));

		assertEquals(List.of(), KernelGuestMixinAdapter.unfitMixins("example.mixins.json",
				config(PKG.replace('/', '.'), "RegexMixin"), resolver(classes)));
	}

	/**
	 * A dynamic selector is bound by the resolver a library registers under its id, when Mixin applies the mixin:
	 * MixinSquared's {@code @MixinSquared:Handler} binds a handler another mixin of the same mod merged into the target,
	 * which no class read here declares. AsyncParticles' handler-of-handler mixins, whose only injector selects that way,
	 * were left out as "no anchor resolves", and the CONFIRMED loss took 18 siblings with it through their cast contract.
	 * Not judged, they are kept, strict or not; one Mixin refuses whatever is registered (no dynamic shape) still goes.
	 */
	@Test
	void aDynamicSelectorIsNotJudged() {
		String t = "net/minecraft/client/particle/SomeEngine";
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(t + ".class", target(t, "unused", Opcodes.ACC_PRIVATE, true));
		classes.put(PKG + "/HandlerOnlyMixin.class", multiSelectorMixin("HandlerOnlyMixin", t, "@MixinSquared:Handler"));
		classes.put(PKG + "/DescOnlyMixin.class", multiSelectorMixin("DescOnlyMixin", t, "@Desc(x)"));
		classes.put(PKG + "/NestedMixin.class", multiSelectorMixin("NestedMixin", t, "render()V -> lambda$render$0"));
		classes.put(PKG + "/MalformedMixin.class", multiSelectorMixin("MalformedMixin", t, "@not a selector"));
		byte[] cfg = config(PKG.replace('/', '.'), "HandlerOnlyMixin", "DescOnlyMixin", "NestedMixin", "MalformedMixin");

		assertEquals(List.of("MalformedMixin"), KernelGuestMixinAdapter.unfitMixins("example.mixins.json", cfg, resolver(classes)));
		assertTrue(net.forbric.api.CompatibilityFindings.all().stream().noneMatch(f -> f.id().contains("HandlerOnlyMixin")
				|| f.id().contains("DescOnlyMixin") || f.id().contains("NestedMixin")), net.forbric.api.CompatibilityFindings.all().toString());

		String previous = System.setProperty("forbric.mixinFit", "strict");
		try {
			assertEquals(List.of("MalformedMixin"), KernelGuestMixinAdapter.unfitMixins("example.mixins.json", cfg, resolver(classes)),
					"not judged is FIT, not PARTIAL: strict keeps them too");
		} finally {
			if (previous == null) System.clearProperty("forbric.mixinFit");
			else System.setProperty("forbric.mixinFit", previous);
		}
	}

	@Test
	void dropsTheDependentHalfOfACastContract() {
		// GuiRendererMixin implements GuiRendererExtensions and is dropped as a HAZARD; GameRendererMixin resolves
		// cleanly but casts to that interface, so keeping it alone would ClassCastException.
		String gui = "net/minecraft/client/gui/render/SomeGuiThing";
		String game = "net/minecraft/client/renderer/GameRenderer";
		String contract = "net/fabricmc/fabric/impl/client/rendering/GuiRendererExtensions";
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(gui + ".class", target(gui, "orphanedRenderers", Opcodes.ACC_PRIVATE, false));
		classes.put(game + ".class", target(game, "unused", Opcodes.ACC_PRIVATE, true));
		classes.put(PKG + "/GuiRendererMixin.class",
				shadowingMixin("GuiRendererMixin", gui, "orphanedRenderers", contract));
		classes.put(PKG + "/GameRendererMixin.class", castingMixin("GameRendererMixin", game, contract));

		List<String> dropped = KernelGuestMixinAdapter.unfitMixins("example.mixins.json",
				config(PKG.replace('/', '.'), "GuiRendererMixin", "GameRendererMixin"), resolver(classes));

		assertTrue(dropped.contains("GuiRendererMixin"), "the orphaned mixin is the hazard");
		assertTrue(dropped.contains("GameRendererMixin"),
				"its cast-contract dependent must go with it, or the NPE becomes a CCE");
	}

	/** The dependent half goes because the kernel dropped its sibling: confirmed not to run, recorded as such. */
	@Test
	void theDependentHalfOfACastContractIsAConfirmedFinding() {
		String gui = "net/minecraft/client/gui/render/SomeGuiThing";
		String game = "net/minecraft/client/renderer/GameRenderer";
		String contract = "net/fabricmc/fabric/impl/client/rendering/GuiRendererExtensions";
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(gui + ".class", target(gui, "orphanedRenderers", Opcodes.ACC_PRIVATE, false));
		classes.put(game + ".class", target(game, "unused", Opcodes.ACC_PRIVATE, true));
		classes.put(PKG + "/GuiRendererMixin.class",
				shadowingMixin("GuiRendererMixin", gui, "orphanedRenderers", contract));
		classes.put(PKG + "/GameRendererMixin.class", castingMixin("GameRendererMixin", game, contract));

		KernelGuestMixinAdapter.unfitMixins("example.mixins.json",
				config(PKG.replace('/', '.'), "GuiRendererMixin", "GameRendererMixin"), resolver(classes));

		var dependent = net.forbric.api.CompatibilityFindings.all().stream()
				.filter(f -> f.id().equals(MixinCompatibility.id("example.mixins.json", PKG.replace('/', '.') + ".GameRendererMixin")))
				.findFirst().orElseThrow(() -> new AssertionError("the cascade left no finding: "
						+ net.forbric.api.CompatibilityFindings.all()));
		assertEquals(net.forbric.api.CompatibilityFinding.Confidence.CONFIRMED, dependent.confidence());
		assertFalse(dependent.required(), "the sibling's own row carries the necessity");
		assertTrue(dependent.evidence().stream().anyMatch(e -> e.contains("GuiRendererExtensions")), dependent.evidence().toString());
	}

	// --- what a left-out mixin's contract really costs: co-contributors, plain classes, mixins extending mixins --------

	private static final String DUCK = "net/example/Duck";
	private static final String DUCK_VALUE = "duck$value";
	private static final String QUAD = "net/minecraft/client/particle/SomeQuadThing";
	private static final String QUAD_BASE = "net/minecraft/client/particle/SomeQuadBase";
	private static final String ENGINE = "net/minecraft/client/particle/SomeEngine";

	/** A duck interface whose one method ({@code duck$value()I}) only its implementer supplies. */
	private static byte[] duck() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE, DUCK, null,
				"java/lang/Object", null);
		cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, DUCK_VALUE, "()I", null, null).visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/**
	 * A base class {@code name extends superName implements interfaces} with a {@code render} to anchor on, a private
	 * Map field {@code orphan} never assigned (the HAZARD a shadowing mixin trips on) when not null, and its own
	 * {@code duck$value()I} when {@code suppliesDuck}.
	 */
	private static byte[] baseClass(String name, String superName, String orphan, boolean suppliesDuck, String... interfaces) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name, null, superName, interfaces.length == 0 ? null : interfaces);
		if (orphan != null) cw.visitField(Opcodes.ACC_PRIVATE, orphan, "Ljava/util/Map;", null, null).visitEnd();
		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(1, 1);
		ctor.visitEnd();
		MethodVisitor render = cw.visitMethod(Opcodes.ACC_PUBLIC, "render", "()V", null, null);
		render.visitCode();
		render.visitInsn(Opcodes.RETURN);
		render.visitMaxs(0, 1);
		render.visitEnd();
		if (suppliesDuck) duckValue(cw);
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static void duckValue(ClassWriter cw) {
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, DUCK_VALUE, "()I", null, null);
		mv.visitCode();
		mv.visitInsn(Opcodes.ICONST_1);
		mv.visitInsn(Opcodes.IRETURN);
		mv.visitMaxs(1, 1);
		mv.visitEnd();
	}

	/**
	 * A mixin {@code internalName extends superName} on {@code target}, one handler injected into {@code render}.
	 * {@code orphan}: a field it {@code @Shadow}s, which the target never assigns (the HAZARD seed), or null.
	 * {@code suppliesDuck}: it declares {@code duck$value()I}. {@code castTo}: what its handler casts the target to, or
	 * null. {@code helper}: a plain class whose static {@code m(Object)V} its handler hands the target to, or null.
	 */
	private static byte[] mixinClass(String internalName, String superName, String target, String orphan, boolean suppliesDuck,
			String castTo, String helper, String... interfaces) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, internalName, null,
				superName == null ? "java/lang/Object" : superName, interfaces.length == 0 ? null : interfaces);
		AnnotationVisitor mixin = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		AnnotationVisitor arr = mixin.visitArray("value");
		arr.visit(null, Type.getObjectType(target));
		arr.visitEnd();
		mixin.visitEnd();
		if (orphan != null) {
			FieldVisitor fv = cw.visitField(Opcodes.ACC_PRIVATE, orphan, "Ljava/util/Map;", null, null);
			fv.visitAnnotation(SHADOW, false).visitEnd();
			fv.visitEnd();
		}
		if (suppliesDuck) duckValue(cw);
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE, "onRender", "()V", null, null);
		AnnotationVisitor inject = mv.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", false);
		AnnotationVisitor methods = inject.visitArray("method");
		methods.visit(null, "render");
		methods.visitEnd();
		inject.visitEnd();
		mv.visitCode();
		if (castTo != null) {
			mv.visitVarInsn(Opcodes.ALOAD, 0);
			mv.visitTypeInsn(Opcodes.CHECKCAST, castTo);
			mv.visitInsn(Opcodes.POP);
		}
		if (helper != null) {
			mv.visitVarInsn(Opcodes.ALOAD, 0);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, helper, "m", "(Ljava/lang/Object;)V", false);
		}
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(1, 1);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** A plain guest class (no mixin) whose static {@code m(Object)V} casts its argument to {@code castTo}. */
	private static byte[] plainCaster(String internalName, String castTo) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "m", "(Ljava/lang/Object;)V", null, null);
		mv.visitCode();
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		mv.visitTypeInsn(Opcodes.CHECKCAST, castTo);
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, castTo, DUCK_VALUE, "()I", true);
		mv.visitInsn(Opcodes.POP);
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(1, 1);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** The base side of the shapes below: a quad with an orphaned field under a base class, an engine, the duck. */
	private static Map<String, byte[]> quadWorld() {
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(QUAD_BASE + ".class", baseClass(QUAD_BASE, "java/lang/Object", null, false));
		classes.put(QUAD + ".class", baseClass(QUAD, QUAD_BASE, "orphaned", false));
		classes.put(ENGINE + ".class", baseClass(ENGINE, "java/lang/Object", null, false));
		classes.put(DUCK + ".class", duck());
		return classes;
	}

	private static List<String> judge(Map<String, byte[]> classes, String... mixins) {
		return KernelGuestMixinAdapter.unfitMixins("example.mixins.json", config(PKG.replace('/', '.'), mixins), resolver(classes));
	}

	private static net.forbric.api.CompatibilityFinding findingOf(String config, String mixinClass) {
		return net.forbric.api.CompatibilityFindings.all().stream()
				.filter(f -> f.id().equals(MixinCompatibility.id(config, mixinClass)))
				.findFirst().orElseThrow(() -> new AssertionError("no finding for " + mixinClass + ": "
						+ net.forbric.api.CompatibilityFindings.all()));
	}

	/**
	 * AsyncParticles in miniature: an optional compat mixin (left out as a HAZARD) and the mod's core mixin both implant
	 * the duck interface on the same target, and only the core one supplies it. Leaving the compat one out loses
	 * nothing: the core mixin still implants Duck, so neither it nor the mixin that casts to Duck is a dependent. Before,
	 * every interface a left-out mixin declared counted as lost and implementing it counted as depending on it, so the
	 * core mixin went too, and with it every mixin casting to what it implanted (21 of AsyncParticles' 73, and a
	 * ClassCastException at the first particle tick, through a plain class the closure never saw).
	 */
	@Test
	void keepsTheMixinThatAlsoContributesTheContractItsSiblingLost() {
		Map<String, byte[]> classes = quadWorld();
		classes.put(PKG + "/OptionalCompatMixin.class",
				mixinClass(PKG + "/OptionalCompatMixin", null, QUAD, "orphaned", false, null, null, DUCK));
		classes.put(PKG + "/CoreDuckMixin.class", mixinClass(PKG + "/CoreDuckMixin", null, QUAD, null, true, null, null, DUCK));
		classes.put(PKG + "/EngineMixin.class", mixinClass(PKG + "/EngineMixin", null, ENGINE, null, false, DUCK, null));

		assertEquals(List.of("OptionalCompatMixin"), judge(classes, "OptionalCompatMixin", "CoreDuckMixin", "EngineMixin"),
				"CoreDuckMixin still implants and supplies Duck on the same target: no contract is lost");
	}

	/** The same, with the surviving implanter on the target's superclass: the target inherits the contract from it. */
	@Test
	void aSiblingImplantingTheContractOnTheTargetsSuperclassKeepsIt() {
		Map<String, byte[]> classes = quadWorld();
		classes.put(PKG + "/OptionalCompatMixin.class",
				mixinClass(PKG + "/OptionalCompatMixin", null, QUAD, "orphaned", false, null, null, DUCK));
		classes.put(PKG + "/BaseDuckMixin.class", mixinClass(PKG + "/BaseDuckMixin", null, QUAD_BASE, null, true, null, null, DUCK));
		classes.put(PKG + "/EngineMixin.class", mixinClass(PKG + "/EngineMixin", null, ENGINE, null, false, DUCK, null));

		assertEquals(List.of("OptionalCompatMixin"), judge(classes, "OptionalCompatMixin", "BaseDuckMixin", "EngineMixin"));
	}

	/** A target that implements the interface itself keeps it whoever implants it again. */
	@Test
	void aTargetThatImplementsTheContractItselfLosesNothing() {
		Map<String, byte[]> classes = quadWorld();
		classes.put(QUAD + ".class", baseClass(QUAD, QUAD_BASE, "orphaned", true, DUCK));
		classes.put(PKG + "/OptionalCompatMixin.class",
				mixinClass(PKG + "/OptionalCompatMixin", null, QUAD, "orphaned", false, null, null, DUCK));
		classes.put(PKG + "/EngineMixin.class", mixinClass(PKG + "/EngineMixin", null, ENGINE, null, false, DUCK, null));

		assertEquals(List.of("OptionalCompatMixin"), judge(classes, "OptionalCompatMixin", "EngineMixin"));
	}

	/**
	 * The guard on the narrowing: when the left-out mixin is the one that SUPPLIED the contract and its sibling only
	 * declares it, the contract is lost all the same — kept, the sibling would leave the target claiming Duck with
	 * {@code duck$value} unimplemented. Everything goes, as before.
	 */
	@Test
	void aContractOnlyTheLeftOutSiblingSuppliedIsStillLost() {
		Map<String, byte[]> classes = quadWorld();
		classes.put(PKG + "/SupplyingSeedMixin.class",
				mixinClass(PKG + "/SupplyingSeedMixin", null, QUAD, "orphaned", true, null, null, DUCK));
		classes.put(PKG + "/DeclaringMixin.class", mixinClass(PKG + "/DeclaringMixin", null, QUAD, null, false, null, null, DUCK));
		classes.put(PKG + "/EngineMixin.class", mixinClass(PKG + "/EngineMixin", null, ENGINE, null, false, DUCK, null));

		assertEquals(List.of("SupplyingSeedMixin", "DeclaringMixin", "EngineMixin"),
				judge(classes, "SupplyingSeedMixin", "DeclaringMixin", "EngineMixin"));
	}

	/**
	 * A contract that IS lost reaches further than the config's mixins: a kept mixin that hands the target to the mod's
	 * own plain class, which casts it to the lost interface, throws all the same — the closure only moved the
	 * ClassCastException into the plain class. That mixin goes with the rest, and its row names the plain class.
	 */
	@Test
	void plainGuestClassCastIsReported() {
		Map<String, byte[]> classes = quadWorld();
		String helper = "net/example/ParticleHelper";
		classes.put(helper + ".class", plainCaster(helper, DUCK));
		classes.put(PKG + "/OnlyDuckMixin.class", mixinClass(PKG + "/OnlyDuckMixin", null, QUAD, "orphaned", true, null, null, DUCK));
		classes.put(PKG + "/CallerMixin.class", mixinClass(PKG + "/CallerMixin", null, ENGINE, null, false, null, helper));

		assertEquals(List.of("OnlyDuckMixin", "CallerMixin"), judge(classes, "OnlyDuckMixin", "CallerMixin"),
				"CallerMixin does not name Duck, but the plain class it calls casts to it");
		var caller = findingOf("example.mixins.json", PKG.replace('/', '.') + ".CallerMixin");
		assertEquals(net.forbric.api.CompatibilityFinding.Confidence.CONFIRMED, caller.confidence());
		assertTrue(caller.evidence().stream().anyMatch(e -> e.contains("net.example.ParticleHelper")), caller.evidence().toString());
		assertTrue(caller.evidence().stream().anyMatch(e -> e.contains("Duck")), caller.evidence().toString());
	}

	/**
	 * The walk through plain classes follows calls, not class references: the helper casts to the lost Duck, but only in
	 * a method the mixin never calls ({@code other}); the method it does call ({@code m}) never touches Duck. Kept.
	 * (PlayerAnimationLib: a layer mixin calls only {@code AvatarAnimManager.isActive()}, while the manager's
	 * {@code handleAnimations} calls through the lost interface.)
	 */
	@Test
	void aCastInAMethodTheMixinNeverCallsDoesNotTakeItOut() {
		Map<String, byte[]> classes = quadWorld();
		String helper = "net/example/CalledHelper";
		classes.put(helper + ".class", plainClass(helper, mv -> { }, other -> {
			other.visitVarInsn(Opcodes.ALOAD, 0);
			other.visitTypeInsn(Opcodes.CHECKCAST, DUCK);
			other.visitMethodInsn(Opcodes.INVOKEINTERFACE, DUCK, DUCK_VALUE, "()I", true);
			other.visitInsn(Opcodes.POP);
		}));
		classes.put(PKG + "/OnlyDuckMixin.class", mixinClass(PKG + "/OnlyDuckMixin", null, QUAD, "orphaned", true, null, null, DUCK));
		classes.put(PKG + "/CallerMixin.class", mixinClass(PKG + "/CallerMixin", null, ENGINE, null, false, null, helper));

		assertEquals(List.of("OnlyDuckMixin"), judge(classes, "OnlyDuckMixin", "CallerMixin"),
				"what CallerMixin runs of the helper never casts to Duck");
	}

	/**
	 * Only what would throw counts: a cast the method guards with {@code instanceof} (how a pattern match compiles), and
	 * a call whose descriptor merely names the interface, are no consumption.
	 */
	@Test
	void aGuardedCastOrADescriptorNamingTheContractDoesNotTakeItOut() {
		Map<String, byte[]> classes = quadWorld();
		String guarded = "net/example/GuardedHelper";
		classes.put(guarded + ".class", plainClass(guarded, mv -> {
			org.objectweb.asm.Label skip = new org.objectweb.asm.Label();
			mv.visitVarInsn(Opcodes.ALOAD, 0);
			mv.visitTypeInsn(Opcodes.INSTANCEOF, DUCK);
			mv.visitJumpInsn(Opcodes.IFEQ, skip);
			mv.visitVarInsn(Opcodes.ALOAD, 0);
			mv.visitTypeInsn(Opcodes.CHECKCAST, DUCK);
			mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, DUCK, DUCK_VALUE, "()I", true);
			mv.visitInsn(Opcodes.POP);
			mv.visitLabel(skip);
			mv.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
		}, null));
		String named = "net/example/NamingHelper";
		classes.put(named + ".class", plainClass(named, mv -> {
			mv.visitInsn(Opcodes.ACONST_NULL);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, named, "wrap", "(Ljava/lang/Object;)L" + DUCK + ";", false);
			mv.visitInsn(Opcodes.POP);
		}, null, wrap -> {
			wrap.visitInsn(Opcodes.ACONST_NULL);
			wrap.visitInsn(Opcodes.ARETURN);
		}));
		classes.put(PKG + "/OnlyDuckMixin.class", mixinClass(PKG + "/OnlyDuckMixin", null, QUAD, "orphaned", true, null, null, DUCK));
		classes.put(PKG + "/GuardedCallerMixin.class", mixinClass(PKG + "/GuardedCallerMixin", null, ENGINE, null, false, null, guarded));
		classes.put(PKG + "/NamingCallerMixin.class", mixinClass(PKG + "/NamingCallerMixin", null, ENGINE, null, false, null, named));

		assertEquals(List.of("OnlyDuckMixin"), judge(classes, "OnlyDuckMixin", "GuardedCallerMixin", "NamingCallerMixin"));
	}

	/** The cast is followed down the calls that reach it, and the row names each step. */
	@Test
	void aCastTwoCallsDownIsFollowed() {
		Map<String, byte[]> classes = quadWorld();
		String outer = "net/example/OuterHelper";
		String inner = "net/example/InnerHelper";
		classes.put(outer + ".class", plainClass(outer, mv -> {
			mv.visitVarInsn(Opcodes.ALOAD, 0);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, inner, "m", "(Ljava/lang/Object;)V", false);
		}, null));
		classes.put(inner + ".class", plainCaster(inner, DUCK));
		classes.put(PKG + "/OnlyDuckMixin.class", mixinClass(PKG + "/OnlyDuckMixin", null, QUAD, "orphaned", true, null, null, DUCK));
		classes.put(PKG + "/CallerMixin.class", mixinClass(PKG + "/CallerMixin", null, ENGINE, null, false, null, outer));

		assertEquals(List.of("OnlyDuckMixin", "CallerMixin"), judge(classes, "OnlyDuckMixin", "CallerMixin"));
		var caller = findingOf("example.mixins.json", PKG.replace('/', '.') + ".CallerMixin");
		assertTrue(caller.evidence().stream().anyMatch(e -> e.contains("CallerMixin.onRender → OuterHelper.m → InnerHelper.m")
				&& e.contains("net.example.InnerHelper.m casts to net.example.Duck")), caller.evidence().toString());
	}

	/**
	 * Only the mod's own jar is walked: the same casting helper, served from a library jar the mod nests (or another
	 * mod), is not this mod's consumer of its lost contract. Served from the mixins' own jar, it is.
	 */
	@Test
	void onlyAPlainClassOfTheMixinsOwnJarIsFollowed() {
		Map<String, byte[]> classes = quadWorld();
		String helper = "net/example/lib/LibraryHelper";
		classes.put(helper + ".class", plainCaster(helper, DUCK));
		classes.put(PKG + "/OnlyDuckMixin.class", mixinClass(PKG + "/OnlyDuckMixin", null, QUAD, "orphaned", true, null, null, DUCK));
		classes.put(PKG + "/CallerMixin.class", mixinClass(PKG + "/CallerMixin", null, ENGINE, null, false, null, helper));
		byte[] cfg = config(PKG.replace('/', '.'), "OnlyDuckMixin", "CallerMixin");

		Function<String, String> nested = path -> path.startsWith("net/example/lib/") ? "jar:file:/lib.jar!/" : "jar:file:/mod.jar!/";
		assertEquals(List.of("OnlyDuckMixin"), KernelGuestMixinAdapter.unfitMixins("example.mixins.json", cfg,
				resolver(classes), null, null, null, nested, null), "the helper is the nested library's, not the mod's");

		net.forbric.api.CompatibilityFindings.reset();
		KernelGuestMixinAdapter.resetForTests();
		Function<String, String> together = path -> "jar:file:/mod.jar!/";
		assertEquals(List.of("OnlyDuckMixin", "CallerMixin"), KernelGuestMixinAdapter.unfitMixins("example.mixins.json", cfg,
				resolver(classes), null, null, null, together, null), "the same helper in the mod's own jar is followed");
	}

	/**
	 * A mixin left out by hand ({@code -Dforbric.suppressMixins}) never reaches Mixin, so what it implanted is lost as
	 * if the kernel had left it out: here the only Duck implanter is named by hand, and the mixin whose plain helper
	 * casts to Duck goes with it. (AsyncParticles with {@code core.particle.tick.MixinParticleGroup} named by hand:
	 * {@code AsyncTickBehavior.prepareCleanupTasks} cast to the {@code ParticleGroupAddition} only it implants.)
	 */
	@Test
	@org.junit.jupiter.api.parallel.ResourceLock("system-properties")
	void aMixinLeftOutByHandTakesWhatCastsToItsContractWithIt() {
		Map<String, byte[]> classes = quadWorld();
		String helper = "net/example/HandHelper";
		classes.put(helper + ".class", plainCaster(helper, DUCK));
		classes.put(PKG + "/HandDuckMixin.class", mixinClass(PKG + "/HandDuckMixin", null, QUAD, null, true, null, null, DUCK));
		classes.put(PKG + "/CallerMixin.class", mixinClass(PKG + "/CallerMixin", null, ENGINE, null, false, null, helper));
		System.setProperty("forbric.suppressMixins", "example.mixins.json:HandDuckMixin");
		try {
			assertEquals(List.of("CallerMixin"), judge(classes, "HandDuckMixin", "CallerMixin"),
					"the named mixin is the service's to drop; the kernel adds the one that would throw without it");
		} finally {
			System.clearProperty("forbric.suppressMixins");
		}
		net.forbric.api.CompatibilityFindings.reset();
		KernelGuestMixinAdapter.resetForTests();
		assertEquals(List.of(), judge(classes, "HandDuckMixin", "CallerMixin"), "nothing named, nothing lost");
	}

	/**
	 * An instance method runs only on an instance: when every construction of the class in the jar is in a mixin the
	 * kernel leaves out, a kept mixin calling it never reaches its cast (PlayerAnimationLib's animation manager, which
	 * only the left-out entity mixin creates). RED control: the same class also constructed by a plain class.
	 */
	@Test
	void anInstanceMethodOfAClassOnlyALeftOutMixinConstructsIsNotFollowed() {
		Map<String, byte[]> classes = quadWorld();
		String manager = "net/example/Manager";
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, manager, null, "java/lang/Object", null);
		MethodVisitor run = cw.visitMethod(Opcodes.ACC_PUBLIC, "run", "(Ljava/lang/Object;)V", null, null);
		run.visitCode();
		run.visitVarInsn(Opcodes.ALOAD, 1);
		run.visitTypeInsn(Opcodes.CHECKCAST, DUCK);
		run.visitInsn(Opcodes.POP);
		run.visitInsn(Opcodes.RETURN);
		run.visitMaxs(0, 0);
		run.visitEnd();
		cw.visitEnd();
		classes.put(manager + ".class", cw.toByteArray());
		ClassWriter caller = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		caller.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, PKG + "/ManagerCallerMixin", null, "java/lang/Object", null);
		AnnotationVisitor mixin = caller.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		AnnotationVisitor arr = mixin.visitArray("value");
		arr.visit(null, Type.getObjectType(ENGINE));
		arr.visitEnd();
		mixin.visitEnd();
		MethodVisitor mv = caller.visitMethod(Opcodes.ACC_PRIVATE, "onRender", "(L" + manager + ";)V", null, null);
		AnnotationVisitor inject = mv.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", false);
		AnnotationVisitor methods = inject.visitArray("method");
		methods.visit(null, "render");
		methods.visitEnd();
		inject.visitEnd();
		mv.visitCode();
		mv.visitVarInsn(Opcodes.ALOAD, 1);
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, manager, "run", "(Ljava/lang/Object;)V", false);
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		caller.visitEnd();
		classes.put(PKG + "/ManagerCallerMixin.class", caller.toByteArray());
		classes.put(PKG + "/OnlyDuckMixin.class", mixinClass(PKG + "/OnlyDuckMixin", null, QUAD, "orphaned", true, null, null, DUCK));
		byte[] cfg = config(PKG.replace('/', '.'), "OnlyDuckMixin", "ManagerCallerMixin");
		Function<String, String> oneJar = path -> "jar:file:/mod.jar!/";

		KernelGuestMixinAdapter.JarIndex onlyTheSeed = new KernelGuestMixinAdapter.JarIndex(Map.of(),
				Map.of(manager, java.util.Set.of(PKG + "/OnlyDuckMixin")));
		assertEquals(List.of("OnlyDuckMixin"), KernelGuestMixinAdapter.unfitMixins("example.mixins.json", cfg,
				resolver(classes), null, null, null, oneJar, root -> onlyTheSeed), "no Manager can exist to run the cast");

		net.forbric.api.CompatibilityFindings.reset();
		KernelGuestMixinAdapter.resetForTests();
		KernelGuestMixinAdapter.JarIndex alsoAPlainClass = new KernelGuestMixinAdapter.JarIndex(Map.of(),
				Map.of(manager, java.util.Set.of(PKG + "/OnlyDuckMixin", "net/example/Factory")));
		assertEquals(List.of("OnlyDuckMixin", "ManagerCallerMixin"), KernelGuestMixinAdapter.unfitMixins("example.mixins.json",
				cfg, resolver(classes), null, null, null, oneJar, root -> alsoAPlainClass), "a Manager the mod builds elsewhere");

		net.forbric.api.CompatibilityFindings.reset();
		KernelGuestMixinAdapter.resetForTests();
		KernelGuestMixinAdapter.JarIndex never = new KernelGuestMixinAdapter.JarIndex(Map.of(), Map.of());
		assertEquals(List.of("OnlyDuckMixin", "ManagerCallerMixin"), KernelGuestMixinAdapter.unfitMixins("example.mixins.json",
				cfg, resolver(classes), null, null, null, oneJar, root -> never), "nothing visibly constructs it: followed");
	}

	/** {@link KernelGuestMixinAdapter.JarIndex#of} reads {@code new} and constructor references, and subclasses count. */
	@Test
	void theJarIndexSeesConstructionsAndSubclasses() {
		String base = "net/example/BaseThing";
		String sub = "net/example/SubThing";
		ClassWriter subCw = new ClassWriter(0);
		subCw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, sub, null, base, null);
		subCw.visitEnd();
		ClassWriter maker = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		maker.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "net/example/Maker", null, "java/lang/Object", null);
		MethodVisitor mv = maker.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "make", "()Ljava/lang/Object;", null, null);
		mv.visitCode();
		mv.visitTypeInsn(Opcodes.NEW, sub);
		mv.visitInsn(Opcodes.DUP);
		mv.visitMethodInsn(Opcodes.INVOKESPECIAL, sub, "<init>", "()V", false);
		mv.visitInsn(Opcodes.ARETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		maker.visitEnd();
		KernelGuestMixinAdapter.JarIndex index = KernelGuestMixinAdapter.JarIndex.of(List.of(subCw.toByteArray(), maker.toByteArray()));
		assertEquals(java.util.Set.of("net/example/Maker"), index.constructedBy().get(sub));
		assertTrue(index.onlyConstructedBy(base, c -> c.equals("net/example/Maker")), "a SubThing is a BaseThing");
		assertFalse(index.onlyConstructedBy(base, c -> false), "Maker is kept");
		assertFalse(index.onlyConstructedBy("net/example/Unbuilt", c -> true), "nothing constructs it: not dead");
	}

	/**
	 * A plain class {@code internalName} with a static {@code m(Object)V} whose body {@code m} writes (then returns),
	 * and, when {@code other} is not null, a static {@code other(Object)V} the same way; {@code wrap}, when given, is a
	 * static {@code wrap(Object)LDuck;} whose body it writes in full.
	 */
	@SafeVarargs
	private static byte[] plainClass(String internalName, java.util.function.Consumer<MethodVisitor> m,
			java.util.function.Consumer<MethodVisitor> other, java.util.function.Consumer<MethodVisitor>... wrap) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		for (String name : List.of("m", "other")) {
			java.util.function.Consumer<MethodVisitor> body = name.equals("m") ? m : other;
			if (body == null) continue;
			MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, name, "(Ljava/lang/Object;)V", null, null);
			mv.visitCode();
			body.accept(mv);
			mv.visitInsn(Opcodes.RETURN);
			mv.visitMaxs(0, 0);
			mv.visitEnd();
		}
		for (java.util.function.Consumer<MethodVisitor> body : wrap) {
			MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "wrap", "(Ljava/lang/Object;)L" + DUCK + ";",
					null, null);
			mv.visitCode();
			body.accept(mv);
			mv.visitMaxs(0, 0);
			mv.visitEnd();
		}
		cw.visitEnd();
		return cw.toByteArray();
	}

	/**
	 * Mixin applies a mixin that extends another mixin only where that one applied too ("Super class … was not found in
	 * the hierarchy of target class" otherwise). So a mixin whose superclass the kernel left out goes with it, on the
	 * kernel's own row, instead of failing in Mixin with nobody named.
	 */
	@Test
	void subMixinOfSuppressedParentIsSuppressed() {
		String group = "net/minecraft/client/particle/SomeParticleGroup";
		String quadGroup = "net/minecraft/client/particle/SomeQuadParticleGroup";
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(group + ".class", baseClass(group, "java/lang/Object", "orphaned", false));
		classes.put(quadGroup + ".class", baseClass(quadGroup, group, null, false));
		classes.put(PKG + "/GroupParentMixin.class", mixinClass(PKG + "/GroupParentMixin", null, group, "orphaned", false, null, null));
		classes.put(PKG + "/QuadGroupChildMixin.class",
				mixinClass(PKG + "/QuadGroupChildMixin", PKG + "/GroupParentMixin", quadGroup, null, false, null, null));

		assertEquals(List.of("GroupParentMixin", "QuadGroupChildMixin"), judge(classes, "GroupParentMixin", "QuadGroupChildMixin"));
		var child = findingOf("example.mixins.json", PKG.replace('/', '.') + ".QuadGroupChildMixin");
		assertEquals(net.forbric.api.CompatibilityFinding.Confidence.CONFIRMED, child.confidence());
		assertTrue(child.detail().contains("left out with the mixin it extends"), child.detail());
		assertTrue(child.evidence().stream().anyMatch(e -> e.contains("GroupParentMixin")), child.evidence().toString());
	}

	/** The same across configs: a config read later lists a mixin extending one an earlier config's pass left out. */
	@Test
	void aMixinOfALaterConfigExtendingALeftOutMixinGoesWithIt() {
		String group = "net/minecraft/client/particle/OtherParticleGroup";
		String quadGroup = "net/minecraft/client/particle/OtherQuadParticleGroup";
		String otherPkg = "net/example/othermixin";
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(group + ".class", baseClass(group, "java/lang/Object", "orphaned", false));
		classes.put(quadGroup + ".class", baseClass(quadGroup, group, null, false));
		classes.put(PKG + "/CrossParentMixin.class", mixinClass(PKG + "/CrossParentMixin", null, group, "orphaned", false, null, null));
		classes.put(otherPkg + "/CrossChildMixin.class",
				mixinClass(otherPkg + "/CrossChildMixin", PKG + "/CrossParentMixin", quadGroup, null, false, null, null));

		assertEquals(List.of("CrossParentMixin"), judge(classes, "CrossParentMixin"));
		assertEquals(List.of("CrossChildMixin"), KernelGuestMixinAdapter.unfitMixins("other.mixins.json",
				config(otherPkg.replace('/', '.'), "CrossChildMixin"), resolver(classes)));
	}

	@Test
	void keepsPureAccessorsEvenOnAnOrphanedTarget() {
		String gui = "net/minecraft/client/gui/render/SomeGuiThing";
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(gui + ".class", target(gui, "orphanedRenderers", Opcodes.ACC_PRIVATE, false));
		classes.put(PKG + "/GuiRendererAccessor.class", accessorMixin("GuiRendererAccessor", gui));

		assertTrue(KernelGuestMixinAdapter.unfitMixins("example.mixins.json",
				config(PKG.replace('/', '.'), "GuiRendererAccessor"), resolver(classes)).isEmpty(),
				"an accessor injects no behaviour and other code casts to the interface it contributes");
	}

	@Test
	void honoursTheExplicitKeepListOverTheDerivedVerdict() {
		String gui = "net/minecraft/client/gui/render/SomeGuiThing";
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(gui + ".class", target(gui, "orphanedRenderers", Opcodes.ACC_PRIVATE, false));
		classes.put(PKG + "/KeptMixin.class", shadowingMixin("KeptMixin", gui, "orphanedRenderers"));

		System.setProperty("forbric.keepMixins", "example.mixins.json:KeptMixin");
		try {
			assertTrue(KernelGuestMixinAdapter.unfitMixins("example.mixins.json",
					config(PKG.replace('/', '.'), "KeptMixin"), resolver(classes)).isEmpty(),
					"-Dforbric.keepMixins must override the derived verdict");
		} finally {
			System.clearProperty("forbric.keepMixins");
		}
	}

	@Test
	void aTargetTheResolverCannotSeeIsNotJudged() {
		// JDK classes, other mods' classes and mixin-generated types all resolve to null; nothing to prove.
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(PKG + "/ForeignMixin.class",
				shadowingMixin("ForeignMixin", "com/example/other/Thing", "whatever"));

		assertTrue(KernelGuestMixinAdapter.unfitMixins("example.mixins.json",
				config(PKG.replace('/', '.'), "ForeignMixin"), resolver(classes)).isEmpty());
	}

	@ExpectCaught("could not parse mixin config x.json")
	@Test
	void returnsEmptyForNonMixinJsonOrMissingPackage() {
		assertTrue(KernelGuestMixinAdapter.unfitMixins(
				"x.json", "{\"not\":\"a mixin config\"}".getBytes(StandardCharsets.UTF_8), p -> null).isEmpty());
		assertTrue(KernelGuestMixinAdapter.unfitMixins(
				"x.json", "not even json".getBytes(StandardCharsets.UTF_8), p -> null).isEmpty());
	}

	@Test
	void toleratesAMixinClassThatCannotBeResolved() {
		byte[] cfg = config("net.example.mixin", "GhostMixin");
		assertTrue(KernelGuestMixinAdapter.unfitMixins("example.mixins.json", cfg, p -> null).isEmpty());
	}

	@Test
	void partialIsKeptByDefaultAndDroppedUnderStrict() {
		MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned("example.mixins.json", "halfmod", Ecosystem.FABRIC)));
		String t = "net/minecraft/client/renderer/GameRenderer";
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(t + ".class", target(t, "unused", Opcodes.ACC_PRIVATE, true));
		// One anchor resolves (render), one does not (methodThatNoLongerExists) → PARTIAL.
		classes.put(PKG + "/HalfMixin.class", halfMixin("HalfMixin", t));
		byte[] cfg = config(PKG.replace('/', '.'), "HalfMixin");

		assertTrue(KernelGuestMixinAdapter.unfitMixins("example.mixins.json", cfg, resolver(classes)).isEmpty(),
				"PARTIAL is kept by default so the change stays monotonic against the old rule");
		var finding = net.forbric.api.CompatibilityFindings.all().getFirst();
		assertEquals(net.forbric.api.CompatibilityFinding.Confidence.SUSPECTED, finding.confidence());
		assertTrue(net.forbric.api.CompatibilityFindings.confirmedRequired().isEmpty());

		System.setProperty("forbric.mixinFit", "strict");
		try {
			assertFalse(KernelGuestMixinAdapter.unfitMixins("example.mixins.json", cfg, resolver(classes)).isEmpty(),
					"-Dforbric.mixinFit=strict opts into dropping half-applied mixins");
		} finally {
			System.clearProperty("forbric.mixinFit");
			MixinConfigOwners.reset();
		}
	}

	// --- a pinned mixin's interface, relied on from another mod's config -----------------------------------------

	private static final MergedBaseMixinCompat.PinnedContract PINNED = new MergedBaseMixinCompat.PinnedContract(
            "framework.mixins.json:PagerProvider", "net/minecraft/client/gui/screens/inventory/CreativeModeInventoryScreen",
            "net/fabricmc/fabric/api/client/creativetab/v1/FabricCreativeModeInventoryScreen");
    @org.junit.jupiter.api.BeforeEach void discoveredPinFixture(){MergedBaseMixinCompat.reset();MergedBaseMixinCompat.SUPPRESSED_MIXINS.add(PINNED.pin());MergedBaseMixinCompat.PINNED_CONTRACTS.add(PINNED);}
    @org.junit.jupiter.api.AfterEach void clearPinFixture(){MergedBaseMixinCompat.reset();}

	/**
	 * The pinned contract in miniature, shaped as fabric-api writes it: one method only its implementer supplies
	 * ({@code getCurrentPage()I}, a default that throws) and one that works once that does.
	 */
	private static byte[] pinnedContract() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE, PINNED.contract(), null,
				"java/lang/Object", null);
		MethodVisitor page = cw.visitMethod(Opcodes.ACC_PUBLIC, "getCurrentPage", "()I", null, null);
		page.visitCode();
		page.visitTypeInsn(Opcodes.NEW, "java/lang/AssertionError");
		page.visitInsn(Opcodes.DUP);
		page.visitLdcInsn("Implemented by mixin");
		page.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/AssertionError", "<init>", "(Ljava/lang/Object;)V", false);
		page.visitInsn(Opcodes.ATHROW);
		page.visitMaxs(3, 1);
		page.visitEnd();
		MethodVisitor next = cw.visitMethod(Opcodes.ACC_PUBLIC, "switchToNextPage", "()Z", null, null);
		next.visitCode();
		next.visitVarInsn(Opcodes.ALOAD, 0);
		next.visitMethodInsn(Opcodes.INVOKEINTERFACE, PINNED.contract(), "getCurrentPage", "()I", true);
		next.visitInsn(Opcodes.POP);
		next.visitInsn(Opcodes.ICONST_1);
		next.visitInsn(Opcodes.IRETURN);
		next.visitMaxs(1, 1);
		next.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** The creative screen with a {@code selectTab} to anchor on, backed ({@code getCurrentPage()I}) or not. */
	private static byte[] creativeScreen(boolean backed) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, PINNED.target(), null, "java/lang/Object", new String[] {PINNED.contract()});
		for (String[] m : backed ? new String[][] {{"selectTab", "()V"}, {"getCurrentPage", "()I"}} : new String[][] {{"selectTab", "()V"}}) {
			MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, m[0], m[1], null, null);
			mv.visitCode();
			if (m[1].endsWith("I")) {
				mv.visitInsn(Opcodes.ICONST_0);
				mv.visitInsn(Opcodes.IRETURN);
			} else {
				mv.visitInsn(Opcodes.RETURN);
			}
			mv.visitMaxs(1, 1);
			mv.visitEnd();
		}
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** owo-lib's shape: implements the contract, and calls {@code getCurrentPage()} from an inject at selectTab's tail. */
	private static byte[] pagerMemoryMixin() {
		ClassWriter cw = beginMixin("PagerMemoryMixin", PINNED.target(), PINNED.contract());
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE, "captureSetTab", "()V", null, null);
		AnnotationVisitor inject = mv.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", false);
		AnnotationVisitor methods = inject.visitArray("method");
		methods.visit(null, "selectTab");
		methods.visitEnd();
		inject.visitEnd();
		mv.visitCode();
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, PKG + "/PagerMemoryMixin", "getCurrentPage", "()I", false);
		mv.visitInsn(Opcodes.POP);
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(1, 1);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static List<String> judgePagerMemory(boolean backed) {
		Map<String, byte[]> classes = new HashMap<>();
		classes.put(PINNED.target() + ".class", creativeScreen(backed));
		classes.put(PINNED.contract() + ".class", pinnedContract());
		classes.put(PKG + "/PagerMemoryMixin.class", pagerMemoryMixin());
		return KernelGuestMixinAdapter.unfitMixins("owo.mixins.json", config(PKG.replace('/', '.'), "PagerMemoryMixin"),
				resolver(classes));
	}

	@Test
	void aMixinRelyingOnAPinnedMixinsInterfaceGoesWhenNothingStandsBehindIt() {
		System.setProperty(FabricCreativePagerMixinAdapter.PROPERTY, "off");
		try {
		assertEquals(List.of("PagerMemoryMixin"), judgePagerMemory(false),
				"kept, its getCurrentPage() is the interface default and the creative inventory throws AssertionError");
		var finding = net.forbric.api.CompatibilityFindings.all().stream()
				.filter(f -> f.id().equals(MixinCompatibility.id("owo.mixins.json", PKG.replace('/', '.') + ".PagerMemoryMixin")))
				.findFirst().orElseThrow(() -> new AssertionError(String.valueOf(net.forbric.api.CompatibilityFindings.all())));
		assertEquals(net.forbric.api.CompatibilityFinding.Confidence.CONFIRMED, finding.confidence());
		assertFalse(finding.required(), "the pin's own row carries the necessity");
		assertTrue(finding.evidence().stream().anyMatch(e -> e.contains("getCurrentPage()I")), finding.evidence().toString());
		} finally { System.clearProperty(FabricCreativePagerMixinAdapter.PROPERTY); }
	}

	@Test
	void theSameMixinStaysWhenTheTargetStandsBehindTheInterface() {
		assertEquals(List.of(), judgePagerMemory(true), "the creative pager bridge backs the screen: nothing to protect");
	}

	@Test
	@org.junit.jupiter.api.parallel.ResourceLock("system-properties")
	void theClosureFollowsThePinAndItsOwnSwitch() {
		System.setProperty("forbric.keepMixins", PINNED.pin());
		try {
			assertEquals(List.of(), judgePagerMemory(false), "the pin is kept, so Fabric's own mixin implements it");
		} finally {
			System.clearProperty("forbric.keepMixins");
		}
		System.setProperty(KernelGuestMixinAdapter.PINNED_CONTRACTS_PROPERTY, "off");
		try {
			assertEquals(List.of(), judgePagerMemory(false), "-Dforbric.pinnedContracts=off keeps it (and it throws)");
		} finally {
			System.clearProperty(KernelGuestMixinAdapter.PINNED_CONTRACTS_PROPERTY);
		}
	}
}
