package net.forbric.kernel.mixin;
import static org.junit.jupiter.api.Assertions.*;import java.util.*;import org.junit.jupiter.api.Test;import org.objectweb.asm.*;import org.objectweb.asm.tree.*;
class MixinSelfAddedTargetTest {
 @Test void selfAddedConcreteUniqueTargetIsCheckedFromItsBodyRatherThanItsName() {
  ClassNode target=target(),mixin=mixin();MethodNode helper=helper();mixin.methods.add(helper);MethodNode handler=handler();mixin.methods.add(handler);
  assertEquals(MixinFit.Verdict.FIT,MixinFit.evaluate(bytes(mixin),p->p.equals(target.name+".class")?bytes(target):null).verdict());
  ClassNode view=MixinFit.withSelfAddedMethods(mixin,target);assertNotSame(target,view);assertEquals(1,view.methods.size());assertTrue(target.methods.isEmpty());
  assertNull(MixinFit.stillRejected(mixin,handler,n->target));
 }
 @Test void aMissingMemberInsideAUniqueHelperStillFailsAndAnInjectorCannotFabricateItsOwnTarget(){
  ClassNode target=target(),mixin=mixin();MethodNode helper=helper();helper.instructions.clear();helper.instructions.add(new InsnNode(Opcodes.RETURN));mixin.methods.add(helper);mixin.methods.add(handler());
  assertEquals(MixinFit.Verdict.PARTIAL,MixinFit.evaluate(bytes(mixin),p->bytes(target)).verdict());
  mixin=mixin();MethodNode handler=handler();handler.name="sourcePiece";handler.visibleAnnotations.add(new AnnotationNode("Lorg/spongepowered/asm/mixin/Unique;"));mixin.methods.add(handler);
  assertSame(target,MixinFit.withSelfAddedMethods(mixin,target));
 }
 @Test void anExistingNativeMethodWinsOverSameNamedUniqueCode(){ClassNode target=target(),mixin=mixin();target.methods.add(new MethodNode(Opcodes.ACC_PRIVATE|Opcodes.ACC_STATIC,"sourcePiece","()V",null,null));mixin.methods.add(helper());assertSame(target,MixinFit.withSelfAddedMethods(mixin,target));}
 static ClassNode target(){ClassNode n=new ClassNode();n.version=Opcodes.V21;n.access=Opcodes.ACC_PUBLIC;n.name="fixture/Target";n.superName="java/lang/Object";return n;}
 static ClassNode mixin(){ClassNode n=target();n.name="fixture/Guest";AnnotationNode a=new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");a.values=new ArrayList<>(List.of("value",List.of(Type.getObjectType("fixture/Target"))));n.invisibleAnnotations=new ArrayList<>(List.of(a));return n;}
 static MethodNode helper(){MethodNode h=new MethodNode(Opcodes.ACC_PRIVATE|Opcodes.ACC_STATIC,"sourcePiece","()V",null,null);h.visibleAnnotations=new ArrayList<>(List.of(new AnnotationNode("Lorg/spongepowered/asm/mixin/Unique;")));h.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,"fixture/Action","run","()V",false));h.instructions.add(new InsnNode(Opcodes.RETURN));return h;}
 static MethodNode handler(){MethodNode h=new MethodNode(Opcodes.ACC_PRIVATE|Opcodes.ACC_STATIC,"callback","(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",null,null);AnnotationNode at=new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");at.values=new ArrayList<>(List.of("value","INVOKE","target","Lfixture/Action;run()V"));AnnotationNode a=new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");a.values=new ArrayList<>(List.of("method",List.of("sourcePiece"),"at",List.of(at)));h.visibleAnnotations=new ArrayList<>(List.of(a));h.instructions.add(new InsnNode(Opcodes.RETURN));h.maxLocals=1;return h;}
 static byte[] bytes(ClassNode n){ClassWriter w=new ClassWriter(ClassWriter.COMPUTE_MAXS);n.accept(w);return w.toByteArray();}

	// -----------------------------------------------------------------------------------------------------------------
	// What Mixin merges is not what @Unique marks. MixinApplicatorStandard.mergeMethod adds every concrete method of the
	// mixin the target lacks -- @Unique, @Intrinsic or plain -- and all MAIN passes run before INJECT_PREPARE, so an
	// injector may name a method the same mixin merges. `@Intrinsic public void tick() { super.tick(); }` beside
	// `@Inject(method = "tick", at = @At("TAIL"))` is the standard way to inject into an inherited method.
	// -----------------------------------------------------------------------------------------------------------------

	private static final String BASE = "fixture/Base";
	private static final String TICK = "()V";
	private static final String INTRINSIC = "Lorg/spongepowered/asm/mixin/Intrinsic;";

	/** {@code fixture/Base} declares {@code tick()V}; {@code fixture/Target extends Base} does not. */
	private static ClassNode inheritingTarget() {
		ClassNode n = target();
		n.superName = BASE;
		return n;
	}

	private static ClassNode base() {
		ClassNode n = target();
		n.name = BASE;
		MethodNode tick = new MethodNode(Opcodes.ACC_PUBLIC, "tick", TICK, null, null);
		tick.instructions.add(new InsnNode(Opcodes.RETURN));
		n.methods.add(tick);
		return n;
	}

	/** {@code public void tick() { super.tick(); }} in the mixin, with the given access and annotation (null: none). */
	private static MethodNode override(int access, String annotation, boolean visible) {
		MethodNode m = new MethodNode(access, "tick", TICK, null, null);
		if (annotation != null) {
			List<AnnotationNode> table = new ArrayList<>(List.of(new AnnotationNode(annotation)));
			if (visible) m.visibleAnnotations = table; else m.invisibleAnnotations = table;
		}
		if ((access & Opcodes.ACC_ABSTRACT) == 0) {
			m.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
			m.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, BASE, "tick", TICK, false));
			m.instructions.add(new InsnNode(Opcodes.RETURN));
		}
		return m;
	}

	/** {@code @Inject(method = {"tick", "method_5773"}, at = @At("TAIL"), remap = false) private void tick(CallbackInfo)}. */
	private static MethodNode tailOfTick() {
		MethodNode h = new MethodNode(Opcodes.ACC_PRIVATE, "tick", "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, null);
		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new ArrayList<>(List.of("value", "TAIL"));
		AnnotationNode inject = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");
		inject.values = new ArrayList<>(List.of("method", List.of("tick", "method_5773"), "at", List.of(at), "remap", false));
		h.visibleAnnotations = new ArrayList<>(List.of(inject));
		h.instructions.add(new InsnNode(Opcodes.RETURN));
		return h;
	}

	private static MixinFit.Result judge(ClassNode mixin, ClassNode target) {
		ClassNode base = base();
		return MixinFit.evaluate(bytes(mixin), p -> p.equals(target.name + ".class") ? bytes(target)
				: p.equals(BASE + ".class") ? bytes(base) : null);
	}

	private static ClassNode guestWith(MethodNode... methods) {
		ClassNode mixin = mixin();
		mixin.superName = BASE;
		mixin.methods.addAll(List.of(methods));
		return mixin;
	}

	@Test
	void anIntrinsicOrPlainOverrideTheMixinAddsIsAnInjectorTarget() {
		// PlayerAnimationLib's AvatarMixin: the @Intrinsic is the only annotation the override carries (it is CLASS-retained).
		MixinFit.Result intrinsic = judge(guestWith(override(Opcodes.ACC_PUBLIC, INTRINSIC, false), tailOfTick()), inheritingTarget());
		assertEquals(MixinFit.Verdict.FIT, intrinsic.verdict(), intrinsic.reason());
		MixinFit.Result plain = judge(guestWith(override(Opcodes.ACC_PUBLIC, null, false), tailOfTick()), inheritingTarget());
		assertEquals(MixinFit.Verdict.FIT, plain.verdict(), plain.reason());
		MixinFit.Result unique = judge(guestWith(override(Opcodes.ACC_PUBLIC, "Lorg/spongepowered/asm/mixin/Unique;", true), tailOfTick()),
				inheritingTarget());
		assertEquals(MixinFit.Verdict.FIT, unique.verdict(), unique.reason());

		// The copy is Mixin's merged method: marked as such, so a selector allowed several matches still passes it over.
		ClassNode mixin = guestWith(override(Opcodes.ACC_PUBLIC, INTRINSIC, false), tailOfTick());
		ClassNode view = MixinFit.withSelfAddedMethods(mixin, inheritingTarget());
		MethodNode merged = view.methods.stream().filter(m -> m.name.equals("tick") && m.desc.equals(TICK)).findFirst().orElseThrow();
		assertTrue(merged.visibleAnnotations.stream().anyMatch(a -> a.desc.endsWith("/MixinMerged;")), "carries @MixinMerged");
	}

	@Test
	void aMethodMixinDoesNotMergeUnderItsNameCannotFabricateTheTarget() {
		// A lambda (renamed when merged), an abstract or @Shadow declaration, an @Overwrite of what the target lacks, a
		// handler: none becomes a method of the target that a selector can bind.
		List<MethodNode> notMerged = new ArrayList<>(List.of(
				override(Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC, null, false),
				override(Opcodes.ACC_PUBLIC | Opcodes.ACC_BRIDGE, null, false),
				override(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, null, false),
				override(Opcodes.ACC_PUBLIC, "Lorg/spongepowered/asm/mixin/Shadow;", true),
				override(Opcodes.ACC_PUBLIC, "Lorg/spongepowered/asm/mixin/Overwrite;", true),
				override(Opcodes.ACC_PUBLIC, "Lorg/spongepowered/asm/mixin/injection/Surrogate;", true)));
		// Merged, but Mixin refuses to inject into a merged @Final method (TargetSelectors.checkTarget).
		notMerged.add(override(Opcodes.ACC_PUBLIC, "Lorg/spongepowered/asm/mixin/Final;", true));
		for (MethodNode tick : notMerged) {
			ClassNode target = inheritingTarget();
			MixinFit.Result r = judge(guestWith(tick, tailOfTick()), target);
			// (The @Shadow's own anchor resolves, against Base: the injector's target is what must stay missing.)
			assertTrue(r.unresolved().contains("@Inject target Target.tick|method_5773"),
					tick.access + " " + (tick.visibleAnnotations == null ? "" : tick.visibleAnnotations.get(0).desc) + ": " + r.reason());
			assertSame(target, MixinFit.withSelfAddedMethods(guestWith(tick, tailOfTick()), target));
		}
	}

	@Test
	void theTargetsOwnMethodWinsOverThePlainOverride() {
		ClassNode target = inheritingTarget();
		MethodNode own = new MethodNode(Opcodes.ACC_PUBLIC, "tick", TICK, null, null);
		own.instructions.add(new InsnNode(Opcodes.RETURN));
		target.methods.add(own);
		ClassNode mixin = guestWith(override(Opcodes.ACC_PUBLIC, null, false), tailOfTick());
		assertSame(target, MixinFit.withSelfAddedMethods(mixin, target));
		assertEquals(MixinFit.Verdict.FIT, judge(mixin, target).verdict());
	}

	@Test
	void aMergedBodysCallsOfItsOwnClassAreTheTargetsAsMixinMergesThem() {
		// MixinTargetContext.transformMethod rewrites what the merged method says of the mixin class to the target class,
		// so an @At(INVOKE) naming the target's helper finds the call the mixin wrote as a call of its own.
		MethodNode tick = override(Opcodes.ACC_PUBLIC, "Lorg/spongepowered/asm/mixin/Unique;", true);
		tick.instructions.clear();
		tick.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		tick.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "fixture/Guest", "helper", TICK, false));
		tick.instructions.add(new InsnNode(Opcodes.RETURN));
		MethodNode helper = new MethodNode(Opcodes.ACC_PRIVATE, "helper", TICK, null, null);
		helper.instructions.add(new InsnNode(Opcodes.RETURN));
		MethodNode handler = tailOfTick();
		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new ArrayList<>(List.of("value", "INVOKE", "target", "Lfixture/Target;helper()V"));
		handler.visibleAnnotations.get(0).values.set(3, List.of(at));
		MixinFit.Result r = judge(guestWith(tick, helper, handler), inheritingTarget());
		assertEquals(MixinFit.Verdict.FIT, r.verdict(), r.reason());
	}
}
