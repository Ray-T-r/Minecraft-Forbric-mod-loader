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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Pins how a Mixin member target is split into owner/name/desc.
 *
 * <p>This is a DIAGNOSTIC's parser, which is exactly why it needs pinning: when it is wrong it does not crash, it
 * lies. Reading the dotted owner form as part of the method name made every such {@code @At(target=…)} report as an
 * unresolved anchor forever — 11 of Shoulder Surfing's mixins looked half-applied when every anchor was present —
 * and would have made {@code -Dforbric.mixinFit=strict} drop mixins that fit.
 */
class MixinFitTest {
	/**
	 * A mixin targeting one class, with one {@code @Shadow} field that the target does not have — the simplest
	 * anchor that can fail.
	 */
	private static byte[] shadowMixin(String target) {
		org.objectweb.asm.ClassWriter cw =
				new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		cw.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC, "test/TheMixin",
				null, "java/lang/Object", null);
		org.objectweb.asm.AnnotationVisitor mixin =
				cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		org.objectweb.asm.AnnotationVisitor targets = mixin.visitArray("targets");
		targets.visit(null, target);
		targets.visitEnd();
		mixin.visitEnd();
		org.objectweb.asm.FieldVisitor fv = cw.visitField(0, "notThere", "I", null, null);
		fv.visitAnnotation("Lorg/spongepowered/asm/mixin/Shadow;", false).visitEnd();
		fv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** An empty class, so the {@code @Shadow} above cannot resolve against it. */
	private static byte[] emptyClass(String name) {
		org.objectweb.asm.ClassWriter cw =
				new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		cw.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC, name, null,
				"java/lang/Object", null);
		cw.visitEnd();
		return cw.toByteArray();
	}

	/**
	 * The discriminator this repo now reports on, and the reason it is worth reporting.
	 *
	 * <p>An anchor that misses on a base class is routine — measured before Stage 4 across every gate log here, 1226 of
	 * them, all on runs that pass. One that misses on ANOTHER MOD's class did not occur once in that same set,
	 * and the one real instance found was Iris beside a Sodium build it no longer fits. Same unresolved anchor,
	 * completely different meaning, so {@code evaluate} has to tell them apart.
	 */
	@Test
	void anAnchorThatMissesOnAnotherModsClassIsSeparatedFromOneThatMissesOnTheGame() {
		String target = "net/example/OtherMod";
		java.util.function.Function<String, byte[]> resolver =
				name -> (target + ".class").equals(name) ? emptyClass(target) : null;

		MixinFit.Result asGame = MixinFit.evaluate(shadowMixin(target), resolver, name -> true);
		assertEquals(MixinFit.Verdict.UNFIT, asGame.verdict(), "the anchor misses either way");
		assertTrue(asGame.foreign().isEmpty(), "a base-class miss is routine and must stay quiet");

		MixinFit.Result asMod = MixinFit.evaluate(shadowMixin(target), resolver, name -> false);
		assertEquals(1, asMod.foreign().size(), "a miss on another mod's class is the signal");
		assertTrue(asMod.foreign().get(0).contains("notThere"), asMod.foreign().toString());
	}

	/**
	 * The production table names the platform's packages only: a miss on fabric-api's class is a miss on another mod's
	 * class, exactly as one on any mod's — the same anchor on the same shape reads the same whichever mod's package it is.
	 */
	@Test
	void fabricApisClassesAreAnotherModsToThePlatformTable() {
		for (String target : List.of("net/fabricmc/fabric/impl/qzx/Widget", "net/qzx/othermod/Widget")) {
			java.util.function.Function<String, byte[]> resolver = name -> (target + ".class").equals(name) ? emptyClass(target) : null;
			MixinFit.Result fit = MixinFit.evaluate(shadowMixin(target), resolver, net.forbric.kernel.classloading.DelegationPolicy::alwaysGame);
			assertEquals(1, fit.foreign().size(), target + " is a mod's class: " + fit.foreign());
		}
		String game = "net/minecraft/qzx/Widget";
		MixinFit.Result platform = MixinFit.evaluate(shadowMixin(game), name -> (game + ".class").equals(name) ? emptyClass(game) : null,
				net.forbric.kernel.classloading.DelegationPolicy::alwaysGame);
		assertTrue(platform.foreign().isEmpty(), "the game's own class is the platform's: " + platform.foreign());
	}

	@Test
	void anAnchorThatRESOLVESIsNeverReportedAsForeign() {
		// The obvious way to get this wrong: report every cross-mod mixin instead of every cross-mod mixin that
		// did not attach. Every pack is full of the former.
		String target = "net/example/OtherMod";
		org.objectweb.asm.ClassWriter cw =
				new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		cw.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC, target, null,
				"java/lang/Object", null);
		cw.visitField(0, "notThere", "I", null, null).visitEnd();
		cw.visitEnd();
		byte[] withField = cw.toByteArray();

		MixinFit.Result fit = MixinFit.evaluate(shadowMixin(target),
				name -> (target + ".class").equals(name) ? withField : null, name -> false);
		assertEquals(MixinFit.Verdict.FIT, fit.verdict());
		assertTrue(fit.foreign().isEmpty(), "it attached — there is nothing to tell the player");
	}

	@Test
	void descriptorFormOwnerIsStripped() {
		MixinFit.Member m = MixinFit.parseMember("Lnet/minecraft/client/CameraType;isFirstPerson()Z");
		assertEquals("net/minecraft/client/CameraType", m.owner());
		assertEquals("isFirstPerson", m.name());
		assertEquals("()Z", m.desc());
	}

	/** The case this fix exists for: Shoulder Surfing, malilib and litematica all write targets this way. */
	@Test
	void dottedInternalNameOwnerIsStripped() {
		MixinFit.Member m = MixinFit.parseMember("net/minecraft/client/CameraType.isFirstPerson()Z");
		assertEquals("net/minecraft/client/CameraType", m.owner());
		assertEquals("isFirstPerson", m.name(), "the owner must not end up glued to the method name");
		assertEquals("()Z", m.desc());
	}

	@Test
	void aFullyDottedOwnerBecomesAnInternalName() {
		MixinFit.Member m = MixinFit.parseMember("com.example.Foo.bar()V");
		assertEquals("com/example/Foo", m.owner(), "owners are compared against ASM's internal names");
		assertEquals("bar", m.name());
	}

	@Test
	void aConstructorTargetKeepsItsAngleBrackets() {
		MixinFit.Member m = MixinFit.parseMember("net/minecraft/client/model/Model.<init>");
		assertEquals("net/minecraft/client/model/Model", m.owner());
		assertEquals("<init>", m.name());
		assertNull(m.desc());
	}

	@Test
	void aBareNameHasNoOwner() {
		MixinFit.Member m = MixinFit.parseMember("addToTooltip");
		assertNull(m.owner());
		assertEquals("addToTooltip", m.name());
		assertNull(m.desc());
	}

	@Test
	void aFieldTargetSplitsOnTheColon() {
		MixinFit.Member m = MixinFit.parseMember("net/minecraft/client/gui/Hud.random:Lnet/minecraft/util/RandomSource;");
		assertEquals("net/minecraft/client/gui/Hud", m.owner());
		assertEquals("random", m.name());
		assertEquals("Lnet/minecraft/util/RandomSource;", m.desc());
	}

	/** Shoulder Surfing writes a space before the descriptor; Mixin ignores it, so this must too. */
	@Test
	void whitespaceInsideTheMemberIsIgnored() {
		MixinFit.Member m = MixinFit.parseMember(
				"net/minecraft/client/renderer/entity/EntityRenderer.createRenderState ()Lnet/minecraft/client/renderer/entity/state/EntityRenderState;");
		assertEquals("net/minecraft/client/renderer/entity/EntityRenderer", m.owner());
		assertEquals("createRenderState", m.name(), "a trailing space must not become part of the method name");
		assertEquals("()Lnet/minecraft/client/renderer/entity/state/EntityRenderState;", m.desc());
	}

	/**
	 * A mixin with one {@code @Inject(method = "discover", at = @At(value = "INVOKE", target = <resolve>))} —
	 * the bare-name selector fabric-model-loading-api-v1 writes for {@code discoverModelDependencies}.
	 */
	private static byte[] injectMixin(String target, String atTarget) {
		org.objectweb.asm.ClassWriter cw =
				new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		cw.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC, "test/TheMixin",
				null, "java/lang/Object", null);
		org.objectweb.asm.AnnotationVisitor mixin =
				cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		org.objectweb.asm.AnnotationVisitor targets = mixin.visitArray("targets");
		targets.visit(null, target);
		targets.visitEnd();
		mixin.visitEnd();
		org.objectweb.asm.MethodVisitor mv = cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PRIVATE, "handler",
				"(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, null);
		org.objectweb.asm.AnnotationVisitor inject =
				mv.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", true);
		org.objectweb.asm.AnnotationVisitor method = inject.visitArray("method");
		method.visit(null, "discover");
		method.visitEnd();
		org.objectweb.asm.AnnotationVisitor ats = inject.visitArray("at");
		org.objectweb.asm.AnnotationVisitor at = ats.visitAnnotation(null, "Lorg/spongepowered/asm/mixin/injection/At;");
		at.visit("value", "INVOKE");
		at.visit("target", atTarget);
		at.visitEnd();
		ats.visitEnd();
		inject.visitEnd();
		mv.visitCode();
		mv.visitInsn(org.objectweb.asm.Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/**
	 * A target with two {@code discover} overloads: {@code discover()V} delegates to {@code discover(I)V}, and only
	 * the second one calls {@code callee} — the merged {@code ModelManager.discoverModelDependencies} shape.
	 */
	private static byte[] twoOverloads(String name, String calleeOwner, String calleeName, String calleeDesc) {
		org.objectweb.asm.ClassWriter cw =
				new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		cw.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC, name, null,
				"java/lang/Object", null);
		org.objectweb.asm.MethodVisitor delegating = cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC,
				"discover", "()V", null, null);
		delegating.visitCode();
		delegating.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 0);
		delegating.visitInsn(org.objectweb.asm.Opcodes.ICONST_0);
		delegating.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKEVIRTUAL, name, "discover", "(I)V", false);
		delegating.visitInsn(org.objectweb.asm.Opcodes.RETURN);
		delegating.visitMaxs(0, 0);
		delegating.visitEnd();
		org.objectweb.asm.MethodVisitor real = cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC,
				"discover", "(I)V", null, null);
		real.visitCode();
		real.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESTATIC, calleeOwner, calleeName, calleeDesc, false);
		real.visitInsn(org.objectweb.asm.Opcodes.POP);
		real.visitInsn(org.objectweb.asm.Opcodes.RETURN);
		real.visitMaxs(0, 0);
		real.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/**
	 * Mixin binds a bare-name selector to the FIRST declared overload only (single-match quantifier; TargetSelectors
	 * stops at the first match). fabric-model-loading-api-v1's {@code discoverModelDependencies} injector lands on the
	 * three-arg stub, and its handler measured zero references at runtime: PARTIAL is the truth, and MixinStubRebind is
	 * what moves it.
	 */
	@Test
	void aBareNameSelectorIsJudgedAgainstTheFirstDeclaredOverloadAsMixinBindsIt() {
		String target = "net/example/ModelManager";
		byte[] targetBytes = twoOverloads(target, "net/example/Discovery", "resolve", "()Ljava/util/Map;");
		java.util.function.Function<String, byte[]> resolver =
				name -> (target + ".class").equals(name) ? targetBytes : null;

		// Mixin binds "discover" to discover()V, declared first — the stub. The call lives only in the second overload,
		// so Mixin finds nothing to inject at: PARTIAL, as the zero handler references measured at runtime said.
		MixinFit.Result partial = MixinFit.evaluate(
				injectMixin(target, "Lnet/example/Discovery;resolve()Ljava/util/Map;"), resolver);
		assertEquals(MixinFit.Verdict.PARTIAL, partial.verdict(),
				"a bare name binds the first declared overload only: " + partial.unresolved());
		assertEquals(1, partial.unresolved().size(), partial.unresolved().toString());
		assertTrue(partial.unresolved().get(0).contains("resolve"), partial.unresolved().toString());
	}

	/**
	 * An {@code @At} into ANOTHER class is reported under that class's full name, and says which of the target's
	 * methods it was looked for in. It used to be reported under the mixin's target: owo's anchor on Fabric Loader's
	 * {@code Hooks.startServer} read "missing: @At(INVOKE) Main.startServer in main", a method that does not exist.
	 * Then under the owner's simple name, where owo's Quilt alternative -- also a class called {@code Hooks} -- read
	 * exactly like the Fabric call that had just been fixed.
	 */
	@Test
	void anAnchorIntoAnotherClassIsReportedUnderThatClass() {
		String target = "net/example/ModelManager";
		byte[] targetBytes = twoOverloads(target, "net/example/Discovery", "resolve", "()Ljava/util/Map;");
		java.util.function.Function<String, byte[]> resolver =
				name -> (target + ".class").equals(name) ? targetBytes : null;

		assertEquals(java.util.List.of("@At(INVOKE) net.example.Discovery.resolve in ModelManager.discover"),
				MixinFit.evaluate(injectMixin(target, "Lnet/example/Discovery;resolve()Ljava/util/Map;"), resolver)
						.unresolved());
		assertEquals(java.util.List.of("@At(INVOKE) net.example.Discovery.resolve in ModelManager.discover"),
				MixinFit.evaluate(injectMixin(target, "net/example/Discovery.resolve()Ljava/util/Map;"), resolver)
						.unresolved(), "the dotted owner form names the same class");
	}

	/**
	 * A {@code @Group}'s members are alternatives: its min/max replace each member's own require, so once one member
	 * binds completely the others' misses are not misses. Only within that group -- another group none of whose
	 * members binds keeps its miss, and so does an injector in no group.
	 */
	@Test
	void aSatisfiedGroupForgivesItsOtherAlternativesAndNothingElse() {
		String target = "net/example/ModelManager";
		byte[] targetBytes = twoOverloads(target, "net/example/Discovery", "resolve", "()Ljava/util/Map;");
		java.util.function.Function<String, byte[]> resolver =
				name -> (target + ".class").equals(name) ? targetBytes : null;
		String here = "Lnet/example/ModelManager;discover(I)V";   // discover()V calls it: resolves
		String gone = "Lnet/example/Gone;call()V";

		MixinFit.Result result = MixinFit.evaluate(groupedMixin(target, new String[][] {
				{"fabricAlternative", "hooks", here},
				{"quiltAlternative", "hooks", gone},
				{"loneAlternative", "other", gone},
				{"unnamedHit", "", here},
				{"unnamedMiss", "", gone},
				{"ungrouped", null, gone},
		}), resolver);

		assertEquals(MixinFit.Verdict.PARTIAL, result.verdict());
		String miss = "@At(INVOKE) net.example.Gone.call in ModelManager.discover";
		assertEquals(java.util.List.of(miss, miss), result.unresolved(),
				"only the group with no binding member, and the injector in none, keep their miss");
	}

	@Test
	void switchedOffEveryGroupMemberIsJudgedAlone() {
		String target = "net/example/ModelManager";
		byte[] targetBytes = twoOverloads(target, "net/example/Discovery", "resolve", "()Ljava/util/Map;");
		java.util.function.Function<String, byte[]> resolver =
				name -> (target + ".class").equals(name) ? targetBytes : null;
		byte[] mixin = groupedMixin(target, new String[][] {
				{"fabricAlternative", "hooks", "Lnet/example/ModelManager;discover(I)V"},
				{"quiltAlternative", "hooks", "Lnet/example/Gone;call()V"},
		});
		assertEquals(MixinFit.Verdict.FIT, MixinFit.evaluate(mixin, resolver).verdict());

		String old = System.getProperty(MixinFit.GROUPS_PROPERTY);
		try {
			System.setProperty(MixinFit.GROUPS_PROPERTY, "off");
			assertEquals(MixinFit.Verdict.PARTIAL, MixinFit.evaluate(mixin, resolver).verdict());
		} finally {
			if (old == null) System.clearProperty(MixinFit.GROUPS_PROPERTY);
			else System.setProperty(MixinFit.GROUPS_PROPERTY, old);
		}
	}

	/** {@code handlers[i] = {name, group ("" = unnamed @Group, null = none), @At(INVOKE) target}}, each on "discover". */
	private static byte[] groupedMixin(String target, String[][] handlers) {
		org.objectweb.asm.ClassWriter cw =
				new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		cw.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC, "test/GroupedMixin",
				null, "java/lang/Object", null);
		org.objectweb.asm.AnnotationVisitor mixin = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		org.objectweb.asm.AnnotationVisitor targets = mixin.visitArray("targets");
		targets.visit(null, target);
		targets.visitEnd();
		mixin.visitEnd();
		for (String[] handler : handlers) {
			org.objectweb.asm.MethodVisitor mv = cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PRIVATE, handler[0],
					"(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, null);
			org.objectweb.asm.AnnotationVisitor inject =
					mv.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", true);
			org.objectweb.asm.AnnotationVisitor method = inject.visitArray("method");
			method.visit(null, "discover");
			method.visitEnd();
			org.objectweb.asm.AnnotationVisitor ats = inject.visitArray("at");
			org.objectweb.asm.AnnotationVisitor at =
					ats.visitAnnotation(null, "Lorg/spongepowered/asm/mixin/injection/At;");
			at.visit("value", "INVOKE");
			at.visit("target", handler[2]);
			at.visitEnd();
			ats.visitEnd();
			inject.visitEnd();
			if (handler[1] != null) {
				// @Group is CLASS-retained: the invisible table, as javac writes it.
				org.objectweb.asm.AnnotationVisitor group =
						mv.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Group;", false);
				if (!handler[1].isEmpty()) group.visit("name", handler[1]);
				group.visit("min", 1);
				group.visitEnd();
			}
			mv.visitCode();
			mv.visitInsn(org.objectweb.asm.Opcodes.RETURN);
			mv.visitMaxs(0, 0);
			mv.visitEnd();
		}
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** An anchor into the target itself, or with no owner at all, keeps the form it always had. */
	@Test
	void anAnchorIntoTheTargetItselfKeepsTheTargetsName() {
		String target = "net/example/ModelManager";
		byte[] targetBytes = twoOverloads(target, target, "resolve", "()Ljava/util/Map;");
		java.util.function.Function<String, byte[]> resolver =
				name -> (target + ".class").equals(name) ? targetBytes : null;

		assertEquals(java.util.List.of("@At(INVOKE) ModelManager.resolve in discover"),
				MixinFit.evaluate(injectMixin(target, "Lnet/example/ModelManager;resolve()Ljava/util/Map;"), resolver)
						.unresolved());
		assertEquals(java.util.List.of("@At(INVOKE) ModelManager.resolve in discover"),
				MixinFit.evaluate(injectMixin(target, "resolve()Ljava/util/Map;"), resolver).unresolved());
	}

	/** A target whose method constructs {@code T} with {@code arity} arguments (all int). */
	private static byte[] constructing(String type, int arity) {
		org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		cw.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC, "net/example/Builder", null, "java/lang/Object", null);
		org.objectweb.asm.MethodVisitor mv = cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "build", "()L" + type + ";", null, null);
		mv.visitCode();
		mv.visitTypeInsn(org.objectweb.asm.Opcodes.NEW, type);
		mv.visitInsn(org.objectweb.asm.Opcodes.DUP);
		StringBuilder desc = new StringBuilder("(");
		for (int i = 0; i < arity; i++) { mv.visitInsn(org.objectweb.asm.Opcodes.ICONST_0); desc.append('I'); }
		mv.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESPECIAL, type, "<init>", desc + ")V", false);
		mv.visitInsn(org.objectweb.asm.Opcodes.ARETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** A mixin {@code @WrapOperation(method="build", at=@At(NEW, target=type))} whose handler takes {@code arity} ints + Operation. */
	private static byte[] wrappingNew(String type, int arity) {
		org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		cw.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC, "test/TheMixin", null, "java/lang/Object", null);
		org.objectweb.asm.AnnotationVisitor mixin = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		org.objectweb.asm.AnnotationVisitor targets = mixin.visitArray("targets");
		targets.visit(null, "net/example/Builder");
		targets.visitEnd();
		mixin.visitEnd();
		StringBuilder desc = new StringBuilder("(");
		for (int i = 0; i < arity; i++) desc.append('I');
		desc.append("Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;)L").append(type).append(';');
		org.objectweb.asm.MethodVisitor mv = cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PRIVATE, "wrap", desc.toString(), null, null);
		org.objectweb.asm.AnnotationVisitor wrap = mv.visitAnnotation("Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;", true);
		org.objectweb.asm.AnnotationVisitor method = wrap.visitArray("method");
		method.visit(null, "build");
		method.visitEnd();
		org.objectweb.asm.AnnotationVisitor at = wrap.visitAnnotation("at", "Lorg/spongepowered/asm/mixin/injection/At;");
		at.visit("value", "NEW");
		at.visit("target", "L" + type + ";");
		at.visitEnd();
		wrap.visitEnd();
		mv.visitCode();
		mv.visitInsn(org.objectweb.asm.Opcodes.ACONST_NULL);
		mv.visitInsn(org.objectweb.asm.Opcodes.ARETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/**
	 * {@code @At(NEW)} was never judged, so fabric-rendering-v1's snippet wrap read FIT while Mixin rejected it at
	 * apply time ("has an invalid signature": NeoForge's constructor takes 12 arguments, the handler wraps 11).
	 */
	@Test
	void aWrapOperationOnNewIsJudgedByTheConstructorsArity() {
		String type = "net/example/Snippet";
		java.util.function.Function<String, byte[]> twelve = name -> "net/example/Builder.class".equals(name) ? constructing(type, 12) : null;
		MixinFit.Result mismatch = MixinFit.evaluate(wrappingNew(type, 11), twelve);
		// The selector itself resolves (build exists); only the NEW anchor misses → PARTIAL, kept by default.
		assertEquals(MixinFit.Verdict.PARTIAL, mismatch.verdict(), mismatch.unresolved().toString());
		assertTrue(mismatch.unresolved().get(0).contains("handler wraps a 11-arg constructor, the call site constructs with 12"),
				mismatch.unresolved().toString());

		MixinFit.Result match = MixinFit.evaluate(wrappingNew(type, 12), twelve);
		assertEquals(MixinFit.Verdict.FIT, match.verdict(), match.unresolved().toString());

		java.util.function.Function<String, byte[]> none = name -> "net/example/Builder.class".equals(name) ? emptyClass("net/example/Builder") : null;
		MixinFit.Result noMethod = MixinFit.evaluate(wrappingNew(type, 11), none);
		assertEquals(MixinFit.Verdict.UNFIT, noMethod.verdict(), "no `build` method at all: the selector misses, as before");
		assertEquals(1, noMethod.unresolved().size(), "and no NEW anchor is added for a selector that bound nowhere: " + noMethod.unresolved());
	}

	/**
	 * A sugar parameter after the Operation (fabric-resource-conditions' {@code @Local(argsOnly=true) Resource}) is the
	 * target method's, not the constructor's: the handler still wraps the constructor it names.
	 */
	@Test
	void aSugarParameterIsNotCountedAsAConstructorArgument() {
		String type = "net/example/Snippet";
		java.util.function.Function<String, byte[]> three = name -> "net/example/Builder.class".equals(name) ? constructing(type, 3) : null;
		org.objectweb.asm.tree.ClassNode mixin = MixinFit.parse(wrappingNew(type, 3));
		org.objectweb.asm.tree.MethodNode wrap = mixin.methods.stream().filter(m -> m.name.equals("wrap")).findFirst().orElseThrow();
		wrap.desc = wrap.desc.replace("Operation;)", "Operation;I)");
		@SuppressWarnings("unchecked")
		java.util.List<org.objectweb.asm.tree.AnnotationNode>[] params = new java.util.List[5];
		params[4] = new java.util.ArrayList<>(java.util.List.of(new org.objectweb.asm.tree.AnnotationNode("Lcom/llamalad7/mixinextras/sugar/Local;")));
		wrap.invisibleParameterAnnotations = params;
		org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(0);
		mixin.accept(writer);
		MixinFit.Result result = MixinFit.evaluate(writer.toByteArray(), three);
		assertEquals(MixinFit.Verdict.FIT, result.verdict(), result.unresolved().toString());
	}

	/** An {@code @Accessor} names a field by name AND descriptor; the merge re-typed AttributeSupplier$Builder.builder. */
	@Test
	void anAccessorOnAReTypedFieldIsAnUnresolvedAnchor() {
		String target = "net/example/AttributeBuilder";
		org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
		cw.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC, target, null, "java/lang/Object", null);
		cw.visitField(org.objectweb.asm.Opcodes.ACC_PRIVATE, "builder", "Ljava/util/Map;", null, null).visitEnd();
		cw.visitEnd();
		byte[] targetBytes = cw.toByteArray();

		org.objectweb.asm.ClassWriter mw = new org.objectweb.asm.ClassWriter(0);
		mw.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_INTERFACE | org.objectweb.asm.Opcodes.ACC_ABSTRACT,
				"test/BuilderAccessor", null, "java/lang/Object", null);
		org.objectweb.asm.AnnotationVisitor mixin = mw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		org.objectweb.asm.AnnotationVisitor targets = mixin.visitArray("targets");
		targets.visit(null, target);
		targets.visitEnd();
		mixin.visitEnd();
		org.objectweb.asm.MethodVisitor mv = mw.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_ABSTRACT,
				"getBuilder", "()Lcom/google/common/collect/ImmutableMap$Builder;", null, null);
		mv.visitAnnotation("Lorg/spongepowered/asm/mixin/gen/Accessor;", false).visitEnd();
		mv.visitEnd();
		mw.visitEnd();

		MixinFit.Result r = MixinFit.evaluate(mw.toByteArray(), name -> (target + ".class").equals(name) ? targetBytes : null);
		assertEquals(1, r.unresolved().size(), r.unresolved().toString());
		assertTrue(r.unresolved().get(0).contains("@Accessor field") && r.unresolved().get(0).contains("builder:Lcom/google/common/collect/ImmutableMap$Builder;"),
				r.unresolved().toString());
	}

	/** A mixin with one @Inject(method="run") HEAD on the given target — every member anchor resolves. */
	private static byte[] injectRun(String target) {
		org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		cw.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC, "test/TheMixin", null, "java/lang/Object", null);
		org.objectweb.asm.AnnotationVisitor mixin = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		org.objectweb.asm.AnnotationVisitor targets = mixin.visitArray("targets");
		targets.visit(null, target);
		targets.visitEnd();
		mixin.visitEnd();
		org.objectweb.asm.MethodVisitor mv = cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PRIVATE, "handler",
				"(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, null);
		org.objectweb.asm.AnnotationVisitor inject = mv.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", true);
		org.objectweb.asm.AnnotationVisitor method = inject.visitArray("method");
		method.visit(null, "run");
		method.visitEnd();
		org.objectweb.asm.AnnotationVisitor ats = inject.visitArray("at");
		org.objectweb.asm.AnnotationVisitor at = ats.visitAnnotation(null, "Lorg/spongepowered/asm/mixin/injection/At;");
		at.visit("value", "HEAD");
		at.visitEnd();
		ats.visitEnd();
		inject.visitEnd();
		mv.visitCode();
		mv.visitInsn(org.objectweb.asm.Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] withRun(String name) {
		org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		cw.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
		org.objectweb.asm.MethodVisitor mv = cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "run", "()V", null, null);
		mv.visitCode();
		mv.visitInsn(org.objectweb.asm.Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/**
	 * A renumbered anonymous class: every member anchor resolves, and the mixin still binds to the wrong class.
	 * The soft anchor makes that PARTIAL (listed, kept) — never UNFIT, so nothing that works today is dropped.
	 */
	@Test
	void aMixinOnARenumberedAnonymousClassIsPartialNeverUnfit() {
		String relocated = "net/minecraft/network/codec/ByteBufCodecs$13";
		MixinFit.Result r = MixinFit.evaluate(injectRun(relocated), name -> (relocated + ".class").equals(name) ? withRun(relocated) : null);
		assertEquals(MixinFit.Verdict.PARTIAL, r.verdict(), r.unresolved().toString());
		assertTrue(r.unresolved().get(0).startsWith("@Mixin target") && r.unresolved().get(0).contains("ByteBufCodecs$12"), r.unresolved().toString());
		assertTrue(!r.shouldSuppress(), "PARTIAL is kept by default");

		// With NO other anchor at all it is still PARTIAL: a soft miss can never make a mixin UNFIT.
		MixinFit.Result alone = MixinFit.evaluate(fieldOnlyMixin(relocated), name -> (relocated + ".class").equals(name) ? withRun(relocated) : null);
		assertEquals(MixinFit.Verdict.PARTIAL, alone.verdict(), alone.unresolved().toString());

		// A capture-only drift (chat_heads' ChatComponent$1) is not flagged.
		String captureOnly = "net/minecraft/client/gui/components/ChatComponent$1";
		assertEquals(MixinFit.Verdict.FIT, MixinFit.evaluate(injectRun(captureOnly), name -> (captureOnly + ".class").equals(name) ? withRun(captureOnly) : null).verdict());
		// And another mod's class of a drifted-looking name is not the game's: no soft anchor.
		String foreign = "com/example/Thing$13";
		assertEquals(MixinFit.Verdict.FIT, MixinFit.evaluate(injectRun(foreign), name -> (foreign + ".class").equals(name) ? withRun(foreign) : null, name -> false).verdict());
	}

	/**
	 * A mixin that is only its constructor: Mixin applies it and nothing changes, on whichever class it lands. Polymer
	 * ships two such ({@code ByteBufCodecsHolderSetMixin}) aimed at drifted codecs; a soft "@Mixin target" anchor made
	 * each PARTIAL, a warning that "its injections bind to unrelated code" and a SUSPECTED required row — about a mixin
	 * with no injections.
	 */
	@Test
	void aMixinThatAddsNothingIsNotFlaggedOnADriftedTarget() {
		String relocated = "net/minecraft/network/codec/ByteBufCodecs$13";
		MixinFit.Result empty = MixinFit.evaluate(constructorOnlyMixin(relocated),
				name -> (relocated + ".class").equals(name) ? withRun(relocated) : null);
		assertEquals(MixinFit.Verdict.FIT, empty.verdict(), empty.unresolved().toString());
		MixinFit.Result bare = MixinFit.evaluate(shadowlessMixin(relocated),
				name -> (relocated + ".class").equals(name) ? withRun(relocated) : null);
		assertEquals(MixinFit.Verdict.FIT, bare.verdict(), bare.unresolved().toString());
		// Anything it adds is something that can land on the wrong class: a field, an interface, a method.
		MixinFit.Result field = MixinFit.evaluate(fieldOnlyMixin(relocated),
				name -> (relocated + ".class").equals(name) ? withRun(relocated) : null);
		assertEquals(MixinFit.Verdict.PARTIAL, field.verdict(), field.unresolved().toString());
		// Even for a Fabric mixin aimed at a RESHAPED target (no home to move to), an empty mixin still fits while a
		// contributing one is PARTIAL.
		String reshaped = "net/minecraft/data/recipes/RecipeProvider$Runner$1";
		try {
			MixinStubRebind.noteEcosystem("test/TheMixin", net.forbric.api.Ecosystem.FABRIC);
			assertEquals(MixinFit.Verdict.FIT, MixinFit.evaluate(constructorOnlyMixin(reshaped),
					name -> (reshaped + ".class").equals(name) ? withRun(reshaped) : null).verdict());
			assertEquals(MixinFit.Verdict.PARTIAL, MixinFit.evaluate(injectRun(reshaped),
					name -> (reshaped + ".class").equals(name) ? withRun(reshaped) : null).verdict());
		} finally {
			MixinStubRebind.forget();
		}
	}

	/**
	 * A NeoForge mod's mixin was compiled against NeoForge's game, this base: the class at the number it names is the
	 * class it means, so "not the class vanilla compiled at that name" is not a finding about it.
	 */
	@Test
	void aMixinCompiledAgainstThisBaseIsNotFlaggedOnARenumberedName() {
		String relocated = "net/minecraft/network/codec/ByteBufCodecs$13";
		try {
			MixinStubRebind.noteEcosystem("test/TheMixin", net.forbric.api.Ecosystem.NEOFORGE);
			MixinFit.Result r = MixinFit.evaluate(injectRun(relocated), name -> (relocated + ".class").equals(name) ? withRun(relocated) : null);
			assertEquals(MixinFit.Verdict.FIT, r.verdict(), r.unresolved().toString());
		} finally {
			MixinStubRebind.forget();
		}
	}

	/**
	 * A Fabric mod's mixin on {@code ItemStack$1} was compiled against vanilla's optional codec, which this base compiled
	 * at {@code $2}; the verdict is about {@code $2}, the class the rewrite will apply it to.
	 */
	@Test
	void aFabricMixinOnASwappedCodecIsJudgedWhereItWillBeApplied() {
		String declared = "net/minecraft/world/item/ItemStack$1";
		String home = "net/minecraft/world/item/ItemStack$2";
		try {
			MixinStubRebind.noteEcosystem("test/TheMixin", net.forbric.api.Ecosystem.FABRIC);
			MixinFit.Result r = MixinFit.evaluate(injectRun(declared), name -> (home + ".class").equals(name) ? withRun(home)
					: (declared + ".class").equals(name) ? shadowlessTarget(declared) : null);
			assertEquals(MixinFit.Verdict.FIT, r.verdict(), r.unresolved().toString());
		} finally {
			MixinStubRebind.forget();
		}
	}

	/** A mixin whose only member is its constructor, as javac compiles an empty abstract class. */
	private static byte[] constructorOnlyMixin(String target) {
		org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		cw.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_ABSTRACT,
				"test/TheMixin", null, "java/lang/Object", null);
		org.objectweb.asm.AnnotationVisitor mixin = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		org.objectweb.asm.AnnotationVisitor targets = mixin.visitArray("targets");
		targets.visit(null, target);
		targets.visitEnd();
		mixin.visitEnd();
		org.objectweb.asm.MethodVisitor init = cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 0);
		init.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitInsn(org.objectweb.asm.Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** A mixin that adds one field and nothing else: no anchor, but something that lands on whichever class it targets. */
	private static byte[] fieldOnlyMixin(String target) {
		org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		cw.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC, "test/TheMixin", null, "java/lang/Object", null);
		org.objectweb.asm.AnnotationVisitor mixin = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		org.objectweb.asm.AnnotationVisitor targets = mixin.visitArray("targets");
		targets.visit(null, target);
		targets.visitEnd();
		mixin.visitEnd();
		cw.visitField(org.objectweb.asm.Opcodes.ACC_PRIVATE, "added", "I", null, null).visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** A target class without the {@code run} method {@link #injectRun} injects into. */
	private static byte[] shadowlessTarget(String name) {
		org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		cw.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** A mixin with no members at all — only the @Mixin annotation. */
	private static byte[] shadowlessMixin(String target) {
		org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		cw.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC, "test/TheMixin", null, "java/lang/Object", null);
		org.objectweb.asm.AnnotationVisitor mixin = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		org.objectweb.asm.AnnotationVisitor targets = mixin.visitArray("targets");
		targets.visit(null, target);
		targets.visitEnd();
		mixin.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	@Test
	void aWildcardIsNotOursToJudge() {
		assertNull(MixinFit.parseMember("render*"), "a wildcard target must stay unjudged, not resolve to nothing");
	}

	/**
	 * What an interface leaves to its implementer: the abstract methods and the defaults that can only throw. A default
	 * with a guard throw before a real body works on its own; counted, a future pinned-contract row would drop mixins
	 * over a method nothing needs to supply.
	 */
	@Test
	void onlyAThrowOnlyDefaultIsLeftToTheImplementer() {
		String duck = "test/Duck";
		org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_FRAMES
				| org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		int itf = org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_ABSTRACT | org.objectweb.asm.Opcodes.ACC_INTERFACE;
		cw.visit(org.objectweb.asm.Opcodes.V21, itf, duck, null, "java/lang/Object", null);
		// Fabric's shape: throw new AssertionError("Implemented by mixin").
		org.objectweb.asm.MethodVisitor mixinOnly = cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "page", "()I", null, null);
		mixinOnly.visitCode();
		mixinOnly.visitTypeInsn(org.objectweb.asm.Opcodes.NEW, "java/lang/AssertionError");
		mixinOnly.visitInsn(org.objectweb.asm.Opcodes.DUP);
		mixinOnly.visitLdcInsn("Implemented by mixin");
		mixinOnly.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESPECIAL, "java/lang/AssertionError", "<init>", "(Ljava/lang/Object;)V", false);
		mixinOnly.visitInsn(org.objectweb.asm.Opcodes.ATHROW);
		mixinOnly.visitMaxs(0, 0);
		mixinOnly.visitEnd();
		// if (page < 0) throw new IllegalArgumentException(); return page;
		org.objectweb.asm.MethodVisitor guarded = cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "checked", "(I)I", null, null);
		guarded.visitCode();
		org.objectweb.asm.Label ok = new org.objectweb.asm.Label();
		guarded.visitVarInsn(org.objectweb.asm.Opcodes.ILOAD, 1);
		guarded.visitJumpInsn(org.objectweb.asm.Opcodes.IFGE, ok);
		guarded.visitTypeInsn(org.objectweb.asm.Opcodes.NEW, "java/lang/IllegalArgumentException");
		guarded.visitInsn(org.objectweb.asm.Opcodes.DUP);
		guarded.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESPECIAL, "java/lang/IllegalArgumentException", "<init>", "()V", false);
		guarded.visitInsn(org.objectweb.asm.Opcodes.ATHROW);
		guarded.visitLabel(ok);
		guarded.visitVarInsn(org.objectweb.asm.Opcodes.ILOAD, 1);
		guarded.visitInsn(org.objectweb.asm.Opcodes.IRETURN);
		guarded.visitMaxs(0, 0);
		guarded.visitEnd();
		cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_ABSTRACT, "count", "()I", null, null).visitEnd();
		cw.visitEnd();

		assertEquals(java.util.Set.of("page()I", "count()I"), MixinFit.implementerSupplies(MixinFit.parse(cw.toByteArray())));
	}

	// -----------------------------------------------------------------------------------------------------------------
	// Member names as Mixin reads them: a @Shadow method's prefix (MixinPreProcessorStandard.prepareShadow strips it,
	// "shadow$" unless the annotation says otherwise) and a @Shadow/@Overwrite's aliases (MixinTargetContext tries each);
	// an implicit @Accessor/@Invoker's name (AccessorInfo.AccessorName: an all-capitals name keeps its case, a "_$md"
	// suffix is dropped) and its binding (an exact name first, else the one member of that descriptor whose name matches
	// ignoring case).
	// -----------------------------------------------------------------------------------------------------------------

	private static final String MEMBERS_TARGET = "test/MemberTarget";

	/** A class with the given fields ({@code name:desc}, static when the name is all capitals) and methods ({@code name+desc}). */
	private static byte[] declaring(List<String> fields, List<String> methods) {
		org.objectweb.asm.tree.ClassNode n = new org.objectweb.asm.tree.ClassNode();
		n.version = org.objectweb.asm.Opcodes.V21;
		n.access = org.objectweb.asm.Opcodes.ACC_PUBLIC;
		n.name = MEMBERS_TARGET;
		n.superName = "java/lang/Object";
		for (String field : fields) {
			String name = field.substring(0, field.indexOf(':'));
			int access = org.objectweb.asm.Opcodes.ACC_PUBLIC
					| (name.equals(name.toUpperCase(java.util.Locale.ROOT)) ? org.objectweb.asm.Opcodes.ACC_STATIC : 0);
			n.fields.add(new org.objectweb.asm.tree.FieldNode(access, name, field.substring(field.indexOf(':') + 1), null, null));
		}
		for (String method : methods) {
			org.objectweb.asm.tree.MethodNode m = new org.objectweb.asm.tree.MethodNode(org.objectweb.asm.Opcodes.ACC_PUBLIC,
					method.substring(0, method.indexOf('(')), method.substring(method.indexOf('(')), null, null);
			m.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.ACONST_NULL));
			m.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.ATHROW));
			n.methods.add(m);
		}
		org.objectweb.asm.ClassWriter w = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		n.accept(w);
		return w.toByteArray();
	}

	/** An (abstract, or interface when {@code itf}) mixin on {@link #MEMBERS_TARGET} with the given members. */
	private static org.objectweb.asm.tree.ClassNode memberMixin(boolean itf) {
		org.objectweb.asm.tree.ClassNode n = new org.objectweb.asm.tree.ClassNode();
		n.version = org.objectweb.asm.Opcodes.V21;
		n.access = org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_ABSTRACT
				| (itf ? org.objectweb.asm.Opcodes.ACC_INTERFACE : 0);
		n.name = "test/MemberMixin";
		n.superName = "java/lang/Object";
		org.objectweb.asm.tree.AnnotationNode mixin = new org.objectweb.asm.tree.AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		mixin.values = new java.util.ArrayList<>(List.of("targets", List.of(MEMBERS_TARGET)));
		n.invisibleAnnotations = new java.util.ArrayList<>(List.of(mixin));
		return n;
	}

	/** {@code annotation} with {@code values} (alternating key, value). */
	private static org.objectweb.asm.tree.AnnotationNode annotated(String annotation, Object... values) {
		org.objectweb.asm.tree.AnnotationNode a = new org.objectweb.asm.tree.AnnotationNode(annotation);
		if (values.length > 0) a.values = new java.util.ArrayList<>(List.of(values));
		return a;
	}

	private static org.objectweb.asm.tree.MethodNode abstractMember(String name, String desc, org.objectweb.asm.tree.AnnotationNode a) {
		org.objectweb.asm.tree.MethodNode m = new org.objectweb.asm.tree.MethodNode(
				org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_ABSTRACT, name, desc, null, null);
		m.visibleAnnotations = new java.util.ArrayList<>(List.of(a));
		return m;
	}

	private static org.objectweb.asm.tree.FieldNode shadowField(String name, String desc, org.objectweb.asm.tree.AnnotationNode a) {
		org.objectweb.asm.tree.FieldNode f = new org.objectweb.asm.tree.FieldNode(org.objectweb.asm.Opcodes.ACC_PRIVATE, name, desc, null, null);
		f.visibleAnnotations = new java.util.ArrayList<>(List.of(a));
		return f;
	}

	private static MixinFit.Result judgeMembers(org.objectweb.asm.tree.ClassNode mixin, byte[] target) {
		org.objectweb.asm.ClassWriter w = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		mixin.accept(w);
		return MixinFit.evaluate(w.toByteArray(), name -> (MEMBERS_TARGET + ".class").equals(name) ? target : null);
	}

	private static final String SHADOW = "Lorg/spongepowered/asm/mixin/Shadow;";

	@Test
	void aShadowMethodResolvesByTheNameMixinStripsItsPrefixTo() {
		byte[] target = declaring(List.of(), List.of("getRawMessage()Ljava/lang/String;", "bar()V"));
		// adventure-platform's CommandSyntaxExceptionMixin: `@Shadow abstract Message shadow$getRawMessage()`.
		org.objectweb.asm.tree.ClassNode byDefault = memberMixin(false);
		byDefault.methods.add(abstractMember("shadow$getRawMessage", "()Ljava/lang/String;", annotated(SHADOW)));
		MixinFit.Result r = judgeMembers(byDefault, target);
		assertEquals(MixinFit.Verdict.FIT, r.verdict(), r.reason());

		org.objectweb.asm.tree.ClassNode ownPrefix = memberMixin(false);
		ownPrefix.methods.add(abstractMember("foo$bar", "()V", annotated(SHADOW, "prefix", "foo$")));
		assertEquals(MixinFit.Verdict.FIT, judgeMembers(ownPrefix, target).verdict());

		// Stripped, the name must still be there: a missing member stays a miss, named as Mixin looks for it.
		org.objectweb.asm.tree.ClassNode missing = memberMixin(false);
		missing.methods.add(abstractMember("shadow$getMissing", "()V", annotated(SHADOW)));
		MixinFit.Result miss = judgeMembers(missing, target);
		assertEquals(MixinFit.Verdict.UNFIT, miss.verdict());
		assertTrue(miss.reason().contains("getMissing()V") && !miss.reason().contains("shadow$"), miss.reason());
		// Another prefix than the one declared is the name itself.
		org.objectweb.asm.tree.ClassNode otherPrefix = memberMixin(false);
		otherPrefix.methods.add(abstractMember("shadow$bar", "()V", annotated(SHADOW, "prefix", "foo$")));
		assertEquals(MixinFit.Verdict.UNFIT, judgeMembers(otherPrefix, target).verdict());
	}

	@Test
	void aShadowOrOverwriteResolvesByAnyOfItsAliases() {
		byte[] target = declaring(List.of("y:I"), List.of("b()V"));
		org.objectweb.asm.tree.ClassNode method = memberMixin(false);
		method.methods.add(abstractMember("a", "()V", annotated(SHADOW, "aliases", List.of("z", "b"))));
		assertEquals(MixinFit.Verdict.FIT, judgeMembers(method, target).verdict());

		org.objectweb.asm.tree.ClassNode field = memberMixin(false);
		field.fields.add(shadowField("x", "I", annotated(SHADOW, "aliases", List.of("y"))));
		assertEquals(MixinFit.Verdict.FIT, judgeMembers(field, target).verdict());

		org.objectweb.asm.tree.ClassNode overwrite = memberMixin(false);
		org.objectweb.asm.tree.MethodNode body = new org.objectweb.asm.tree.MethodNode(org.objectweb.asm.Opcodes.ACC_PUBLIC, "a", "()V", null, null);
		body.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.RETURN));
		body.visibleAnnotations = new java.util.ArrayList<>(List.of(annotated("Lorg/spongepowered/asm/mixin/Overwrite;", "aliases", List.of("b"))));
		overwrite.methods.add(body);
		assertEquals(MixinFit.Verdict.FIT, judgeMembers(overwrite, target).verdict());

		// A field is never stripped: Mixin rejects a @Shadow field that carries the prefix.
		org.objectweb.asm.tree.ClassNode prefixedField = memberMixin(false);
		prefixedField.fields.add(shadowField("shadow$y", "I", annotated(SHADOW)));
		assertEquals(MixinFit.Verdict.UNFIT, judgeMembers(prefixedField, target).verdict());
	}

	@Test
	void anAliasedShadowFieldIsJudgedOrphanedByTheFieldItBinds() {
		// `y` is private, declared and never assigned: the shadow binds it by its alias, and that is the hazard.
		org.objectweb.asm.tree.ClassNode t = new org.objectweb.asm.tree.ClassNode();
		t.version = org.objectweb.asm.Opcodes.V21;
		t.access = org.objectweb.asm.Opcodes.ACC_PUBLIC;
		t.name = MEMBERS_TARGET;
		t.superName = "java/lang/Object";
		t.fields.add(new org.objectweb.asm.tree.FieldNode(org.objectweb.asm.Opcodes.ACC_PRIVATE, "y", "Ljava/lang/Object;", null, null));
		org.objectweb.asm.ClassWriter w = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		t.accept(w);
		byte[] target = w.toByteArray();

		org.objectweb.asm.tree.ClassNode direct = memberMixin(false);
		direct.fields.add(shadowField("y", "Ljava/lang/Object;", annotated(SHADOW)));
		assertEquals(MixinFit.Verdict.HAZARD, judgeMembers(direct, target).verdict());
		org.objectweb.asm.tree.ClassNode aliased = memberMixin(false);
		aliased.fields.add(shadowField("x", "Ljava/lang/Object;", annotated(SHADOW, "aliases", List.of("y"))));
		MixinFit.Result r = judgeMembers(aliased, target);
		assertEquals(MixinFit.Verdict.HAZARD, r.verdict(), r.reason());
	}

	@Test
	void anImplicitAccessorNameFollowsMixinsInflection() {
		assertEquals("DATA_ITEM", MixinFit.derived("getDATA_ITEM", "get", "is"));
		assertEquals("ALL_BLOCKS", MixinFit.derived("setALL_BLOCKS", "set"));
		assertEquals("foo", MixinFit.derived("getFoo", "get"));
		assertEquals("fooBar", MixinFit.derived("isFooBar", "get", "is"));
		assertEquals("X", MixinFit.derived("isX", "is"), "a one-letter name is all capitals");
		assertEquals("FOO", MixinFit.derived("getFOO_$md$1a2b$0", "get"), "the _$md suffix is not part of the name");
		assertEquals("foo", MixinFit.derived("invokeFoo_$md$1a2b$0", "invoke", "call"));
		assertEquals("URL", MixinFit.derived("callURL", "invoke", "call"));
		assertNull(MixinFit.derived("getfoo", "get"), "no capital after the prefix: not an accessor name");
		assertNull(MixinFit.derived("setFoo", "get", "is"), "a prefix the caller did not ask for");
	}

	@Test
	void anImplicitAccessorBindsAsMixinBindsIt() {
		String list = "Ljava/util/List;";
		// fabric-registry-sync's DebugLevelSourceAccessor: setALL_BLOCKS on the static ALL_BLOCKS.
		org.objectweb.asm.tree.ClassNode setter = memberMixin(true);
		setter.methods.add(abstractMember("setALL_BLOCKS", "(" + list + ")V", annotated("Lorg/spongepowered/asm/mixin/gen/Accessor;")));
		MixinFit.Result r = judgeMembers(setter, declaring(List.of("ALL_BLOCKS:" + list), List.of()));
		assertEquals(MixinFit.Verdict.FIT, r.verdict(), r.reason());

		// getX inflects to X, and binds x, the one field of that descriptor whose name matches ignoring case.
		org.objectweb.asm.tree.ClassNode getX = memberMixin(true);
		getX.methods.add(abstractMember("getX", "()D", annotated("Lorg/spongepowered/asm/mixin/gen/Accessor;")));
		assertEquals(MixinFit.Verdict.FIT, judgeMembers(getX, declaring(List.of("x:D"), List.of())).verdict());
		// An exact name wins over the others.
		assertEquals(MixinFit.Verdict.FIT, judgeMembers(getX, declaring(List.of("x:D", "X:D"), List.of())).verdict());
		// Only fields of the accessor's descriptor are candidates.
		assertEquals(MixinFit.Verdict.UNFIT, judgeMembers(getX, declaring(List.of("x:I"), List.of())).verdict());
		// Two candidates and no exact name: Mixin's "Multiple candidates", a miss.
		org.objectweb.asm.tree.ClassNode getAB = memberMixin(true);
		getAB.methods.add(abstractMember("getAB", "()I", annotated("Lorg/spongepowered/asm/mixin/gen/Accessor;")));
		assertEquals(MixinFit.Verdict.UNFIT, judgeMembers(getAB, declaring(List.of("aB:I", "Ab:I"), List.of())).verdict());

		org.objectweb.asm.tree.ClassNode invoker = memberMixin(true);
		invoker.methods.add(abstractMember("callFOO", "()V", annotated("Lorg/spongepowered/asm/mixin/gen/Invoker;")));
		invoker.methods.add(abstractMember("invokeBar_$md$00$1", "()V", annotated("Lorg/spongepowered/asm/mixin/gen/Invoker;")));
		MixinFit.Result invoked = judgeMembers(invoker, declaring(List.of(), List.of("FOO()V", "bar()V")));
		assertEquals(MixinFit.Verdict.FIT, invoked.verdict(), invoked.reason());
	}

	@Test
	void anAllCapitalsAccessorBesideAnInjectorDoesNotMakeTheMixinPartial() {
		org.objectweb.asm.tree.ClassNode mixin = memberMixin(false);
		mixin.methods.add(abstractMember("getDATA_ITEM", "()Ljava/lang/Object;", annotated("Lorg/spongepowered/asm/mixin/gen/Accessor;")));
		org.objectweb.asm.tree.MethodNode handler = new org.objectweb.asm.tree.MethodNode(org.objectweb.asm.Opcodes.ACC_PRIVATE, "onRun",
				"(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, null);
		handler.visibleAnnotations = new java.util.ArrayList<>(List.of(annotated("Lorg/spongepowered/asm/mixin/injection/Inject;",
				"method", List.of("run"), "at", List.of(annotated("Lorg/spongepowered/asm/mixin/injection/At;", "value", "HEAD")))));
		handler.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.RETURN));
		mixin.methods.add(handler);
		MixinFit.Result r = judgeMembers(mixin, declaring(List.of("DATA_ITEM:Ljava/lang/Object;"), List.of("run()V")));
		assertEquals(MixinFit.Verdict.FIT, r.verdict(), r.reason());
	}
}
