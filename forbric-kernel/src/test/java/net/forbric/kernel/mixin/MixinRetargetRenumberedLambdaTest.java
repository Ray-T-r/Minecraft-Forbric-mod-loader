/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

import net.forbric.api.Ecosystem;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;

/**
 * A Fabric mod's selector that names a vanilla lambda javac renumbered on the base, because a carrier patch put a lambda of
 * its own in front of it in the same method: MixinRetarget moves the selector to the number vanilla's body has now, along a
 * row of {@code lambda-renumbers.txt}, re-checked on the live class and the native reference.
 *
 * <p>The live case is {@code MushroomCow.shear}: NeoForge's patch creates a {@code canLivingConvert(..., timer -> {})}
 * lambda before vanilla's, so the empty {@code static lambda$shear$0(Integer)} is NeoForge's and vanilla's body
 * {@code lambda$shear$0(ServerLevel, ItemStack, Cow)} is {@code lambda$shear$1} here. Subtle Effects wraps the
 * {@code sendParticles} call in it by the bare name {@code lambda$shear$0}; Mixin bound NeoForge's lambda, found no call,
 * and the required injector attached nowhere. The classes carry the real names because only a row authorizes a move;
 * their bodies are reduced to the calls that matter.
 */
class MixinRetargetRenumberedLambdaTest {
	private static final String COW = "net/minecraft/world/entity/animal/cow/MushroomCow";
	private static final String SHEAR = "(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/item/ItemStack;"
			+ "Lnet/minecraft/world/entity/animal/cow/Cow;)V";
	private static final String TIMER = "(Ljava/lang/Integer;)V";
	private static final String SEND = "Lnet/minecraft/server/level/ServerLevel;sendParticles(Lnet/minecraft/core/particles/ParticleOptions;DDDIDDDD)I";
	private static final String EXPLOSION = "Lnet/minecraft/core/particles/ParticleTypes;EXPLOSION:Lnet/minecraft/core/particles/SimpleParticleType;";
	private static final String GET_X = "L" + COW + ";getX()D";
	private static final String DROP = "L" + COW + ";dropFromShearingLootTable(Lnet/minecraft/server/level/ServerLevel;"
			+ "Lnet/minecraft/resources/ResourceKey;Lnet/minecraft/world/item/ItemInstance;Ljava/util/function/BiConsumer;)V";
	private static final String CONVERT = "Lnet/neoforged/neoforge/event/EventHooks;onLivingConvert(Lnet/minecraft/world/entity/LivingEntity;"
			+ "Lnet/minecraft/world/entity/LivingEntity;)V";
	private static final String WRAP = "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
	private static final String HANDLER = "(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/particles/ParticleOptions;DDDIDDDD"
			+ "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;)I";
	private static final String MIXIN = "test/RenumberedLambdaMixin";

	/** Vanilla's {@code lambda$shear$0}, as the reference has it: the particles and the loot drop. */
	private static final Lambda VANILLA = new Lambda("lambda$shear$0", SHEAR, false, EXPLOSION, GET_X, SEND, DROP);
	/** NeoForge's inserted conversion timer, empty, which took vanilla's number. */
	private static final Lambda TIMER_LAMBDA = new Lambda("lambda$shear$0", TIMER, true);
	/** Vanilla's body under its new number, with NeoForge's conversion event in front of it. */
	private static final Lambda RENUMBERED = new Lambda("lambda$shear$1", SHEAR, false, CONVERT, EXPLOSION, GET_X, SEND, DROP);

	@AfterEach
	void reset() {
		System.clearProperty(MixinRetarget.RENUMBERED_LAMBDA_PROPERTY);
		MixinRetarget.reset();
		MixinStubRebind.forget();
	}

	@Test
	void aBareLambdaSelectorFollowsVanillasBodyToItsNewNumber() {
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		Function<String, byte[]> resolver = resolver(owner(COW, TIMER_LAMBDA, RENUMBERED));
		byte[] mixin = wrap("lambda$shear$0", SEND);
		assertEquals(MixinFit.Verdict.PARTIAL, MixinFit.evaluate(mixin, resolver).verdict(), "premise: Mixin binds NeoForge's timer");

		MixinRetarget.Plan plan = MixinRetarget.plan(MixinFit.parse(mixin), resolver, reference(owner(COW, VANILLA)));
		assertEquals(1, plan.rewrites().size(), "rewrites = " + plan.rewrites());
		MixinRetarget.Rewrite move = plan.rewrites().get(0);
		assertEquals(MixinRetarget.Element.SELECTOR, move.element());
		assertEquals("lambda$shear$0", move.from());
		assertEquals("lambda$shear$1" + SHEAR, move.to());
		assertTrue(move.why().contains("renumbered"), move.why());
		assertEquals(MixinFit.Verdict.FIT, MixinFit.evaluate(MixinRetarget.rewritten(mixin, plan), resolver).verdict(),
				"the rewritten mixin binds vanilla's body");
	}

	/** Written with vanilla's descriptor, the selector binds nothing here; it moves the same way. */
	@Test
	void aSelectorWithVanillasDescriptorMovesToo() {
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		MixinRetarget.Plan plan = MixinRetarget.plan(MixinFit.parse(wrap("lambda$shear$0" + SHEAR, SEND)),
				resolver(owner(COW, TIMER_LAMBDA, RENUMBERED)), reference(owner(COW, VANILLA)));
		assertEquals(List.of("lambda$shear$1" + SHEAR), targets(plan));
	}

	/** A NeoForge mod was compiled against the base's numbering: its lambda$shear$0 is the timer, and it stays. */
	@Test
	void aNeoForgeModsSelectorStays() {
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.NEOFORGE);
		assertEquals(List.of(), targets(MixinRetarget.plan(MixinFit.parse(wrap("lambda$shear$0", SEND)),
				resolver(owner(COW, TIMER_LAMBDA, RENUMBERED)), reference(owner(COW, VANILLA)))));
	}

	@Test
	void theSwitchTurnsItOff() {
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		System.setProperty(MixinRetarget.RENUMBERED_LAMBDA_PROPERTY, "off");
		assertEquals(List.of(), targets(MixinRetarget.plan(MixinFit.parse(wrap("lambda$shear$0", SEND)),
				resolver(owner(COW, TIMER_LAMBDA, RENUMBERED)), reference(owner(COW, VANILLA)))));
	}

	/** Two lambdas of the method carry vanilla's body: which one is the renumbered one would be a guess. */
	@Test
	void twoCandidatesAreRefused() {
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		Lambda copy = new Lambda("lambda$shear$2", SHEAR, false, EXPLOSION, GET_X, SEND, DROP);
		assertEquals(List.of(), targets(MixinRetarget.plan(MixinFit.parse(wrap("lambda$shear$0", SEND)),
				resolver(owner(COW, TIMER_LAMBDA, RENUMBERED, copy)), reference(owner(COW, VANILLA)))));
	}

	/**
	 * The anchor is a call vanilla's lambda never made, only the carrier's: on the mod's own game the injector misses too,
	 * and moving it would bind it where it never bound.
	 */
	@Test
	void anAnchorTheNativeLambdaNeverMadeStays() {
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		assertEquals(List.of(), targets(MixinRetarget.plan(MixinFit.parse(wrap("lambda$shear$0", CONVERT)),
				resolver(owner(COW, TIMER_LAMBDA, RENUMBERED)), reference(owner(COW, VANILLA)))));
	}

	/**
	 * goldenpotions' lesson: vanilla itself declares two lambdas of one shape in the method, and the base did not move
	 * them. The mod's anchor is not in the lambda it names, natively either; the other lambda of that shape is vanilla's
	 * own, not this one renumbered.
	 */
	@Test
	void vanillasOwnSameShapedLambdaIsNoRenumbering() {
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		Lambda first = new Lambda("lambda$shear$0", SHEAR, false, EXPLOSION, GET_X, DROP);
		Lambda second = new Lambda("lambda$shear$1", SHEAR, false, EXPLOSION, GET_X, SEND, DROP);
		assertEquals(List.of(), targets(MixinRetarget.plan(MixinFit.parse(wrap("lambda$shear$0", SEND)),
				resolver(owner(COW, first, second)), reference(owner(COW, first, second)))));
	}

	/** Nothing in the class creates the lambda any more: there is no live body to move to. */
	@Test
	void aLambdaNothingCreatesIsNoDestination() {
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		Lambda orphan = new Lambda("lambda$shear$1", SHEAR, false, CONVERT, EXPLOSION, GET_X, SEND, DROP).uncreated();
		assertEquals(List.of(), targets(MixinRetarget.plan(MixinFit.parse(wrap("lambda$shear$0", SEND)),
				resolver(owner(COW, TIMER_LAMBDA, orphan)), reference(owner(COW, VANILLA)))));
	}

	/** Without the native reference there is no witness that the anchor was in vanilla's lambda: nothing moves. */
	@Test
	void noReferenceNoMove() {
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		assertEquals(List.of(), targets(MixinRetarget.plan(MixinFit.parse(wrap("lambda$shear$0", SEND)),
				resolver(owner(COW, TIMER_LAMBDA, RENUMBERED)), (ecosystem, owner) -> null)));
	}

	/**
	 * A value shared with a handler that stays in the lambda the selector binds (a HEAD point, which no anchor witnesses)
	 * would be a fresh one in the moved handler: it stays too. Shared only with a handler that moves along, both move.
	 */
	@Test
	void aSharedValueMovesOnlyWithEverySharer() {
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		Function<String, byte[]> resolver = resolver(owner(COW, TIMER_LAMBDA, RENUMBERED));
		BiFunction<Ecosystem, String, ClassNode> reference = reference(owner(COW, VANILLA));
		assertEquals(List.of(), targets(MixinRetarget.plan(MixinFit.parse(sharing(false)), resolver, reference)), "a HEAD sharer stays");
		assertEquals(List.of("lambda$shear$1" + SHEAR, "lambda$shear$1" + SHEAR),
				targets(MixinRetarget.plan(MixinFit.parse(sharing(true)), resolver, reference)), "both sharers follow");
	}

	/** The same shape in a class no row names: the table, not the bytes alone, authorizes a move. */
	@Test
	void aClassWithoutARowIsLeftAlone() {
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		String other = "net/minecraft/world/entity/animal/cow/Cow";
		assertEquals(List.of(), targets(MixinRetarget.plan(MixinFit.parse(wrap(other, "lambda$shear$0", SEND)),
				resolver(owner(other, TIMER_LAMBDA, RENUMBERED)), reference(owner(other, VANILLA)))));
	}

	/**
	 * The real {@code MushroomCow} of the staged base, with vanilla's as the reference, and Subtle Effects'
	 * {@code FabricCommonMooshroomMixin.replaceShearingParticles} replayed as its jar declares it.
	 */
	@Test
	void subtleEffectsShearingParticlesFollowVanillasLambdaOnTheStagedBase() throws Exception {
		Path base = TestFixtures.stagedBase();
		Path vanilla = TestFixtures.vanillaJar();
		TestFixtures.requireFile(Fixture.STAGED, base, "staged base required");
		TestFixtures.requireFile(Fixture.MC_LIBRARIES, vanilla, "vanilla jar required");
		MixinStubRebind.noteEcosystem(MIXIN, Ecosystem.FABRIC);
		Function<String, byte[]> resolver = jar(base);
		Function<String, byte[]> vanillaClasses = jar(vanilla);
		BiFunction<Ecosystem, String, ClassNode> references = (ecosystem, owner) -> {
			byte[] bytes = ecosystem == Ecosystem.FABRIC ? vanillaClasses.apply(owner + ".class") : null;
			if (bytes == null) return null;
			ClassNode node = new ClassNode();
			new ClassReader(bytes).accept(node, ClassReader.SKIP_FRAMES);
			return node;
		};
		byte[] mixin = wrap("lambda$shear$0", SEND);
		assertEquals(MixinFit.Verdict.PARTIAL, MixinFit.evaluate(mixin, resolver).verdict(), "premise");
		MixinRetarget.Plan plan = MixinRetarget.plan(MixinFit.parse(mixin), resolver, references);
		assertEquals(List.of("lambda$shear$1" + SHEAR), targets(plan), "rewrites = " + plan.rewrites());
		assertEquals(MixinFit.Verdict.FIT, MixinFit.evaluate(MixinRetarget.rewritten(mixin, plan), resolver).verdict());
	}

	// ---------------------------------------------------------------------------------------------------------------

	private static List<String> targets(MixinRetarget.Plan plan) {
		List<String> out = new ArrayList<>();
		for (MixinRetarget.Rewrite rewrite : plan.rewrites()) if (rewrite.element() == MixinRetarget.Element.SELECTOR) out.add(rewrite.to());
		return out;
	}

	/** One lambda: its name, descriptor, static-ness and the calls or field accesses its body makes. */
	private record Lambda(String name, String desc, boolean isStatic, boolean created, String... members) {
		Lambda(String name, String desc, boolean isStatic, String... members) {
			this(name, desc, isStatic, true, members);
		}

		Lambda uncreated() {
			return new Lambda(name, desc, isStatic, false, members);
		}
	}

	/** {@code owner} with {@code shear}, creating every lambda that is created, and the lambdas. */
	private static byte[] owner(String owner, Lambda... lambdas) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
		Handle metafactory = new Handle(Opcodes.H_INVOKESTATIC, "java/lang/invoke/LambdaMetafactory", "metafactory",
				"(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
						+ "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)"
						+ "Ljava/lang/invoke/CallSite;", false);
		MethodVisitor shear = cw.visitMethod(Opcodes.ACC_PUBLIC, "shear", "(Lnet/minecraft/server/level/ServerLevel;)V", null, null);
		shear.visitCode();
		for (Lambda lambda : lambdas) {
			if (!lambda.created()) continue;
			Handle body = new Handle(lambda.isStatic() ? Opcodes.H_INVOKESTATIC : Opcodes.H_INVOKESPECIAL, owner, lambda.name(),
					lambda.desc(), false);
			if (!lambda.isStatic()) shear.visitVarInsn(Opcodes.ALOAD, 0);
			shear.visitInvokeDynamicInsn("run", lambda.isStatic() ? "()Ljava/lang/Runnable;" : "(L" + owner + ";)Ljava/lang/Runnable;",
					metafactory, Type.getType("()V"), body, Type.getType("()V"));
			shear.visitInsn(Opcodes.POP);
		}
		shear.visitInsn(Opcodes.RETURN);
		shear.visitMaxs(0, 0);
		shear.visitEnd();
		for (Lambda lambda : lambdas) {
			MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC | (lambda.isStatic() ? Opcodes.ACC_STATIC : 0),
					lambda.name(), lambda.desc(), null, null);
			mv.visitCode();
			for (String member : lambda.members()) {
				MixinFit.Member m = MixinFit.parseMember(member);
				if (member.contains(":")) {
					mv.visitFieldInsn(Opcodes.GETSTATIC, m.owner(), m.name(), m.desc());
					mv.visitInsn(Type.getType(m.desc()).getSize() == 2 ? Opcodes.POP2 : Opcodes.POP);
					continue;
				}
				for (Type arg : Type.getArgumentTypes(m.desc())) {
					switch (arg.getSort()) {
						case Type.OBJECT, Type.ARRAY -> mv.visitInsn(Opcodes.ACONST_NULL);
						case Type.LONG -> mv.visitInsn(Opcodes.LCONST_0);
						case Type.FLOAT -> mv.visitInsn(Opcodes.FCONST_0);
						case Type.DOUBLE -> mv.visitInsn(Opcodes.DCONST_0);
						default -> mv.visitInsn(Opcodes.ICONST_0);
					}
				}
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, m.owner(), m.name(), m.desc(), false);
				int size = Type.getReturnType(m.desc()).getSize();
				if (size > 0) mv.visitInsn(size == 2 ? Opcodes.POP2 : Opcodes.POP);
			}
			mv.visitInsn(Opcodes.RETURN);
			mv.visitMaxs(0, 0);
			mv.visitEnd();
		}
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] wrap(String selector, String anchor) {
		return wrap(COW, selector, anchor);
	}

	/** Subtle Effects' {@code replaceShearingParticles}: a {@code @WrapOperation} at INVOKE {@code anchor}, remap off. */
	private static byte[] wrap(String target, String selector, String anchor) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, MIXIN, null, "java/lang/Object", null);
		AnnotationVisitor mixin = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		AnnotationVisitor targets = mixin.visitArray("value");
		targets.visit(null, Type.getObjectType(target));
		targets.visitEnd();
		mixin.visitEnd();
		MethodVisitor handler = cw.visitMethod(Opcodes.ACC_PRIVATE, "replaceShearingParticles", HANDLER, null, null);
		AnnotationVisitor injector = handler.visitAnnotation(WRAP, true);
		AnnotationVisitor method = injector.visitArray("method");
		method.visit(null, selector);
		method.visitEnd();
		AnnotationVisitor points = injector.visitArray("at");
		AnnotationVisitor at = points.visitAnnotation(null, "Lorg/spongepowered/asm/mixin/injection/At;");
		at.visit("value", "INVOKE");
		at.visit("target", anchor);
		at.visitEnd();
		points.visitEnd();
		injector.visit("remap", false);
		injector.visitEnd();
		handler.visitCode();
		handler.visitInsn(Opcodes.ICONST_0);
		handler.visitInsn(Opcodes.IRETURN);
		handler.visitMaxs(1, 20);
		handler.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/**
	 * Two handlers selecting {@code lambda$shear$0} that {@code @Share("k")} a value: the particles wrap, and either a wrap of
	 * the loot drop ({@code partnerAnchored}) or an {@code @Inject} at HEAD.
	 */
	private static byte[] sharing(boolean partnerAnchored) {
		String ref = "Lcom/llamalad7/mixinextras/sugar/ref/LocalIntRef;";
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, MIXIN, null, "java/lang/Object", null);
		AnnotationVisitor mixin = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		AnnotationVisitor targets = mixin.visitArray("value");
		targets.visit(null, Type.getObjectType(COW));
		targets.visitEnd();
		mixin.visitEnd();
		String dropHandler = "(L" + COW + ";Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/resources/ResourceKey;"
				+ "Lnet/minecraft/world/item/ItemInstance;Ljava/util/function/BiConsumer;"
				+ "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;" + ref + ")V";
		String[][] handlers = {
				{"replaceShearingParticles", HANDLER.replace(")I", ref + ")I"), WRAP, "INVOKE", SEND},
				partnerAnchored ? new String[] {"wrapDrop", dropHandler, WRAP, "INVOKE", DROP}
						: new String[] {"atHead", "(" + ref + "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",
								MixinRetarget.INJECT, "HEAD", null}};
		for (String[] spec : handlers) {
			MethodVisitor handler = cw.visitMethod(Opcodes.ACC_PRIVATE, spec[0], spec[1], null, null);
			AnnotationVisitor injector = handler.visitAnnotation(spec[2], true);
			AnnotationVisitor method = injector.visitArray("method");
			method.visit(null, "lambda$shear$0");
			method.visitEnd();
			AnnotationVisitor points = injector.visitArray("at");
			AnnotationVisitor at = points.visitAnnotation(null, "Lorg/spongepowered/asm/mixin/injection/At;");
			at.visit("value", spec[3]);
			if (spec[4] != null) at.visit("target", spec[4]);
			at.visitEnd();
			points.visitEnd();
			injector.visitEnd();
			int shared = Type.getArgumentTypes(spec[1]).length - (spec[2].equals(MixinRetarget.INJECT) ? 2 : 1);
			AnnotationVisitor share = handler.visitParameterAnnotation(shared, "Lcom/llamalad7/mixinextras/sugar/Share;", true);
			share.visit("value", "k");
			share.visitEnd();
			handler.visitCode();
			Type returns = Type.getReturnType(spec[1]);
			if (returns.getSort() == Type.VOID) {
				handler.visitInsn(Opcodes.RETURN);
			} else {
				handler.visitInsn(Opcodes.ICONST_0);
				handler.visitInsn(Opcodes.IRETURN);
			}
			handler.visitMaxs(1, 24);
			handler.visitEnd();
		}
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static Function<String, byte[]> resolver(byte[] target) {
		ClassNode node = MixinFit.parse(target);
		return Map.of(node.name + ".class", target)::get;
	}

	private static BiFunction<Ecosystem, String, ClassNode> reference(byte[] bytes) {
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, ClassReader.SKIP_FRAMES);
		return (ecosystem, owner) -> ecosystem == Ecosystem.FABRIC && owner.equals(node.name) ? node : null;
	}

	/** A jar's entries by path, each read once. */
	private static Function<String, byte[]> jar(Path path) {
		Map<String, java.util.Optional<byte[]>> read = new HashMap<>();
		return name -> read.computeIfAbsent(name, entry -> {
			try (ZipFile zip = new ZipFile(path.toFile())) {
				ZipEntry found = zip.getEntry(entry);
				if (found == null) return java.util.Optional.empty();
				try (InputStream in = zip.getInputStream(found)) {
					return java.util.Optional.of(in.readAllBytes());
				}
			} catch (Exception unreadable) {
				return java.util.Optional.empty();
			}
		}).orElse(null);
	}
}
