/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * The fit verdict reads an injector's selectors and its points in Mixin's own grammar, and says nothing where that
 * grammar leaves the answer to Mixin's apply.
 *
 * <p>A dynamic selector ({@code @Id}, {@code @Namespace:Id}) is bound by the resolver a library registers under that id,
 * when Mixin applies the mixin: MixinSquared's {@code @MixinSquared:Handler} binds a handler another mixin merged into the
 * target, which no class read beforehand declares. Read as "binds no method", AsyncParticles' handler-of-handler mixins
 * were left out as {@code UNFIT (no anchor resolves (@Inject target SingleQuadParticle.@MixinSquared:Handler))} and C2ME's
 * {@code MixinChunkLevelManager} was reported half-applied. A nested selection ({@code a -> b}) is not modelled either.
 *
 * <p>A point's target Mixin reads as a pattern or a quantified member ({@code /baz/}, {@code name=/^baz$/ owner=/Other$/},
 * {@code baz{2}}, {@code baz+}) selects the instructions Mixin's selector matches; read literally, its slashes and braces
 * became part of a method name no call has, and Essential's {@code owner=/^kotlin\/UByteArray$/ name=/^get-impl$/} point
 * read as a mismatch with another mod. The counts below are what Mixin 0.8.7's own selector selects in {@code host}.
 */
class MixinFitSelectorGrammarTest {
	private static final String TARGET = "probe/Target";
	private static final String CALLBACK = "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V";

	/** {@code host()V} calls {@code probe/Other.baz()V} twice and reads the static {@code probe/Other.size:I}; {@code render()V} is empty. */
	private static byte[] target() {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, TARGET, null, "java/lang/Object", null);
		MethodVisitor host = cw.visitMethod(Opcodes.ACC_PUBLIC, "host", "()V", null, null);
		host.visitCode();
		host.visitMethodInsn(Opcodes.INVOKESTATIC, "probe/Other", "baz", "()V", false);
		host.visitMethodInsn(Opcodes.INVOKESTATIC, "probe/Other", "baz", "()V", false);
		host.visitFieldInsn(Opcodes.GETSTATIC, "probe/Other", "size", "I");
		host.visitInsn(Opcodes.POP);
		host.visitInsn(Opcodes.RETURN);
		host.visitMaxs(0, 0);
		host.visitEnd();
		MethodVisitor render = cw.visitMethod(Opcodes.ACC_PUBLIC, "render", "()V", null, null);
		render.visitCode();
		render.visitInsn(Opcodes.RETURN);
		render.visitMaxs(0, 0);
		render.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** One {@code @Inject}: its {@code method} selectors, and one {@code @At} — {@code HEAD} when {@code atTarget} is null. */
	private record Injector(List<String> selectors, String atValue, String atTarget) {
		static Injector head(String... selectors) {
			return new Injector(List.of(selectors), "HEAD", null);
		}
	}

	private static byte[] mixin(Injector... injectors) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "probe/mixin/TheMixin", null, "java/lang/Object", null);
		AnnotationVisitor mixin = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		AnnotationVisitor targets = mixin.visitArray("targets");
		targets.visit(null, TARGET);
		targets.visitEnd();
		mixin.visitEnd();
		int i = 0;
		for (Injector injector : injectors) {
			MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE, "handler" + i++, CALLBACK, null, null);
			AnnotationVisitor inject = mv.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", true);
			AnnotationVisitor method = inject.visitArray("method");
			for (String selector : injector.selectors()) method.visit(null, selector);
			method.visitEnd();
			AnnotationVisitor ats = inject.visitArray("at");
			AnnotationVisitor at = ats.visitAnnotation(null, "Lorg/spongepowered/asm/mixin/injection/At;");
			at.visit("value", injector.atValue());
			if (injector.atTarget() != null) at.visit("target", injector.atTarget());
			at.visitEnd();
			ats.visitEnd();
			inject.visitEnd();
			mv.visitCode();
			mv.visitInsn(Opcodes.RETURN);
			mv.visitMaxs(0, 0);
			mv.visitEnd();
		}
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static MixinFit.Result judge(Injector... injectors) {
		byte[] target = target();
		Function<String, byte[]> resolver = name -> (TARGET + ".class").equals(name) ? target : null;
		return MixinFit.evaluate(mixin(injectors), resolver);
	}

	// --- dynamic selectors and nested selections ---------------------------------------------------------------------

	/** RED shape (AsyncParticles' compat handler mixins): the only injector selects through a dynamic selector. */
	@Test
	void anInjectorBoundOnlyByADynamicSelectorIsNotJudged() {
		for (String dynamic : List.of("@MixinSquared:Handler", "@Desc(x)", " @desc ")) {
			MixinFit.Result fit = judge(Injector.head(dynamic));
			assertEquals(MixinFit.Verdict.FIT, fit.verdict(), dynamic + ": " + fit.unresolved());
		}
	}

	/** Not counted, and named apart: the adapter's one line about it reads this list. */
	@Test
	void theUnjudgedInjectorIsListedApartAndCountedNowhere() {
		MixinFit.Result fit = judge(Injector.head("@MixinSquared:Handler"), Injector.head("host"));
		assertEquals(List.of("@Inject target Target.@MixinSquared:Handler"), fit.unjudged());
		assertEquals(1, fit.total(), "only the judged injector is an anchor");
		assertEquals(1, fit.resolved());
		assertEquals(List.of(), judge(Injector.head("host")).unjudged());
	}

	/**
	 * Beside a name that binds, the dynamic alternative may bind more: a point missing from the named method may be in the
	 * other, so it is not judged either — Mixin's require counts the injector's points over every method it binds.
	 */
	@Test
	void aDynamicAlternativeBesideABindingNameLeavesItsPointsUnjudged() {
		MixinFit.Result fit = judge(new Injector(List.of("host", "@MixinSquared:Handler"), "INVOKE", "Lprobe/Nowhere;gone()V"));
		assertEquals(MixinFit.Verdict.FIT, fit.verdict(), fit.unresolved().toString());
		MixinFit.Result named = judge(new Injector(List.of("host"), "INVOKE", "Lprobe/Nowhere;gone()V"));
		assertEquals(MixinFit.Verdict.PARTIAL, named.verdict(), "without it the same point is the miss it is");
	}

	/** C2ME's MixinChunkLevelManager shape: every other anchor resolves, so the dynamic one must not make it PARTIAL. */
	@Test
	void aDynamicSelectorBesideResolvingInjectorsLeavesTheMixinFit() {
		MixinFit.Result fit = judge(Injector.head("host"), Injector.head("@MixinSquared:Handler"));
		assertEquals(MixinFit.Verdict.FIT, fit.verdict(), fit.unresolved().toString());
	}

	/** Which methods it binds is decided when Mixin applies it, so whether its point is in one of them is too. */
	@Test
	void theDynamicInjectorsPointsAreNotJudged() {
		MixinFit.Result fit = judge(new Injector(List.of("@MixinSquared:Handler"), "INVOKE", "Lprobe/Nowhere;gone()V"));
		assertEquals(MixinFit.Verdict.FIT, fit.verdict(), fit.unresolved().toString());
	}

	/** A dynamic alternative beside a name the class lacks: the alternative may bind, so the injector is no miss. */
	@Test
	void aDynamicAlternativeIsNotAMiss() {
		MixinFit.Result fit = judge(Injector.head("gone", "@MixinSquared:Handler"));
		assertEquals(MixinFit.Verdict.FIT, fit.verdict(), fit.unresolved().toString());
	}

	/**
	 * Beside a real miss it keeps the mixin from UNFIT — it may bind, and native Mixin applies the mixin around the miss —
	 * but not from PARTIAL: the miss is still reported, and nothing else.
	 */
	@Test
	void aDynamicInjectorKeepsItsMixinFromUnfitButReportsTheRealMiss() {
		MixinFit.Result fit = judge(Injector.head("@MixinSquared:Handler"), Injector.head("gone"));
		assertEquals(MixinFit.Verdict.PARTIAL, fit.verdict(), fit.unresolved().toString());
		assertEquals(List.of("@Inject target Target.gone"), fit.unresolved());
	}

	/** Mixin refuses a selector starting with {@code @} in no dynamic shape whatever a library registers: still a miss. */
	@Test
	void aMalformedDynamicSelectorIsStillAMiss() {
		for (String malformed : List.of("@not a selector", "@1", "@a:b:c", "@Desc(x) y")) {
			MixinFit.Result fit = judge(Injector.head(malformed));
			assertEquals(MixinFit.Verdict.UNFIT, fit.verdict(), malformed + ": " + fit.unresolved());
		}
	}

	@Test
	void aNestedSelectionIsNotJudged() {
		MixinFit.Result fit = judge(Injector.head("host()V -> lambda$host$0"));
		assertEquals(MixinFit.Verdict.FIT, fit.verdict(), fit.unresolved().toString());
	}

	// --- @At targets Mixin reads as a pattern or a quantified member ------------------------------------------------

	/** Mixin selects both calls (or the field read, for FIELD) in {@code host} with each of these: FIT. */
	@Test
	void aPointPatternOrQuantifierSelectsWhatMixinSelects() {
		List<String> wrong = new ArrayList<>();
		for (String at : List.of("Lprobe/Other;baz{2}()V", "Lprobe/Other;baz+()V", "Lprobe/Other;baz{1,2}()V", "baz{2}",
				"Lprobe/Other;baz*()V", "Lprobe/Other;*()V", "/baz/", "/^baz$/", "name=/^baz$/ owner=/Other$/",
				"owner=/Other$/ name=/^baz$/ desc=/^\\(\\)V$/")) {
			MixinFit.Result fit = judge(new Injector(List.of("host"), "INVOKE", at));
			if (fit.verdict() != MixinFit.Verdict.FIT) wrong.add(at + " -> " + fit.verdict() + " " + fit.unresolved());
		}
		MixinFit.Result field = judge(new Injector(List.of("host"), "FIELD", "name=/^size$/ owner=/Other$/"));
		if (field.verdict() != MixinFit.Verdict.FIT) wrong.add("FIELD size -> " + field.verdict() + " " + field.unresolved());
		assertEquals(List.of(), wrong, "points Mixin's selector selects in host, judged missing");
	}

	/**
	 * Negative controls: Mixin selects nothing with these — no such name, a minimum above the two calls (Mixin fails the
	 * injector), a quantifier on a name no call has ({@code ba*} is the name {@code ba}, any number of times, not a prefix),
	 * a name pattern no call matches, and a field pattern at a call point. Each stays a miss.
	 */
	@Test
	void aPointPatternMixinSelectsNothingWithStaysAMiss() {
		List<String> wrong = new ArrayList<>();
		for (String at : List.of("/missing/", "Lprobe/Other;missing()V", "Lprobe/Other;baz{3}()V", "Lprobe/Other;ba*",
				"owner=/Other$/ name=/^nope$/", "name=/^size$/")) {
			MixinFit.Result fit = judge(new Injector(List.of("host"), "INVOKE", at));
			if (fit.verdict() != MixinFit.Verdict.PARTIAL) wrong.add(at + " -> " + fit.verdict());
		}
		assertEquals(List.of(), wrong, "points Mixin selects nothing with, judged present");
		assertTrue(judge(new Injector(List.of("host"), "INVOKE", "/missing/")).unresolved().getFirst().contains("/missing/"));
	}
}
