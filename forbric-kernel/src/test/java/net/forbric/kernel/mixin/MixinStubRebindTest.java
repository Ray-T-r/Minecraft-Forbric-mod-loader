package net.forbric.kernel.mixin;

import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;

import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;
import net.forbric.api.Ecosystem;

/** Fabric mods' injectors on the staged base's stubs, as shipped, against the real staged classes. */
@ResourceLock("system-properties")
@ResourceLock("ModCatalog")
class MixinStubRebindTest {
	private static final Path MERGED = TestFixtures.stagedBase();
	private static final Path POPULAR = Path.of("run/client-popular/mods");
	private static final Path MERGED_PACK = Path.of("run/client-merged-pack/mods");

	@AfterEach void reset() {
		CompatibilityFindings.reset();
		System.clearProperty(MixinStubRebind.STUB_FINDING_PROPERTY);
		System.clearProperty(MixinStubRebind.PROPERTY);
		System.clearProperty(MixinStubRebind.MODIFY_VARIABLE_PROPERTY);
		System.clearProperty(MixinStubRebind.CAPTURES_PROPERTY);
		System.clearProperty(MixinStubRebind.SUGAR_BOUNDARY_PROPERTY);
		System.clearProperty(MixinStubRebind.FORGE_FAMILY_PROPERTY);
		System.clearProperty(MixinStubRebind.TYPED_LOCAL_PROPERTY);
		System.clearProperty(MixinStubRebind.SHARED_PROPERTY);
		System.clearProperty(MixinStubRebind.ALLOW_PROPERTY);
		System.clearProperty(MixinStubRebind.UNREAD_ARGS_PROPERTY);
		System.clearProperty(MixinStubRebind.WRAP_METHOD_PROPERTY);
		System.clearProperty(MixinStubRebind.WIDENED_PROPERTY);
		System.clearProperty(MixinAtWidenedCall.SHORT_FORM_REDIRECT_PROPERTY);
		MixinStubRebind.forget();
	}

	@Test void architecturysBreakSpeedMovesToTheBodyAndStillReceivesTheState() throws Exception {
		ClassNode mixin = fromJar(POPULAR.resolve("architectury-fabric-21.1.10.jar"), "dev/architectury/mixin/fabric/MixinPlayer");
		ClassNode player = merged("net/minecraft/world/entity/player/Player");
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
		assertEquals(1, MixinStubRebind.adapt(mixin, name -> player));
		MethodNode outer = mixin.methods.stream().filter(m -> m.name.equals("breakSpeed")).findFirst().orElseThrow();
		assertEquals(List.of("getDestroySpeed(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;)F"),
				MixinFit.stringList(MixinFit.value(MixinFit.injectorOf(outer), "method")));
		assertTrue(outer.desc.startsWith("(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;"
				+ "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;"), outer.desc);
		assertNull(MixinFit.injectorOf(mixin.methods.stream().filter(m -> m.name.equals(MixinHandlerShim.asideName(mixin.name, "breakSpeed", MixinHandlerShim.INNER_SUFFIX))).findFirst().orElseThrow()));
		List<Integer> loads = Arrays.stream(outer.instructions.toArray()).filter(VarInsnNode.class::isInstance).map(i -> ((VarInsnNode) i).var).toList();
		assertEquals(List.of(0, 1, 3), loads, "this, the state (the stub passes its only argument first), the callback");
		new Analyzer<>(new BasicVerifier()).analyze(mixin.name, outer);
		assertEquals(0, MixinStubRebind.adapt(mixin, name -> player), "a second pass changes nothing");
	}

	/**
	 * MixinOverloadPin and this rebind, composed (issue #56's pin meeting a carrier stub). The merged {@code AxeItem}
	 * declares the carrier's five-argument {@code evaluateNewBlockState} body FIRST and keeps vanilla's four-argument
	 * signature after it, as a stub forwarding to it. A Fabric mod's bare-name HEAD hook written for vanilla's four
	 * arguments binds the body and fails the whole mixin; nothing here moves it, because a bare name lands on the body.
	 * The pin names vanilla's stub, and the rebind then carries it onto the body that runs, handing over the stub's
	 * arguments.
	 */
	@Test void aBareNameThePinPointsAtAStubThenMovesOntoTheBody() throws Exception {
		ClassNode axe = merged("net/minecraft/world/item/AxeItem");
		String args = "Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;"
				+ "Lnet/minecraft/world/level/block/state/BlockState;";
		String stub = "evaluateNewBlockState(" + args + ")Ljava/util/Optional;";
		String body = "evaluateNewBlockState(" + args + "Lnet/minecraft/world/item/context/UseOnContext;)Ljava/util/Optional;";
		String handler = "(" + args + "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;)V";

		ClassNode alone = synthetic("com/example/AxeStripMixin", "net/minecraft/world/item/AxeItem", "onStrip", handler, false,
				injector("Lorg/spongepowered/asm/mixin/injection/Inject;", "evaluateNewBlockState", at("HEAD")));
		MixinStubRebind.noteEcosystem(alone.name, Ecosystem.FABRIC);
		assertEquals(0, MixinStubRebind.adapt(alone, name -> axe), "a bare name binds the body, so there is no stub to leave");

		ClassNode mixin = synthetic("com/example/AxeStripMixin", "net/minecraft/world/item/AxeItem", "onStrip", handler, false,
				injector("Lorg/spongepowered/asm/mixin/injection/Inject;", "evaluateNewBlockState", at("HEAD")));
		assertEquals(1, MixinOverloadPin.pin(mixin, name -> axe));
		assertEquals(List.of(stub), selectors(mixin, "onStrip"));
		assertEquals(1, MixinStubRebind.adapt(mixin, name -> axe));
		assertEquals(List.of(body), selectors(mixin, "onStrip"));
	}

	/**
	 * The same composition as MixinFit judges it, before anything is applied: an anchor in the body counts. Asked
	 * about the bare name, the rebind sees the body Mixin binds first, moves nothing, and the anchor read as missing
	 * in vanilla's stub -- a one-injector mixin would have been removed as UNFIT before the pin and the rebind could
	 * repair it.
	 */
	@Test void mixinFitJudgesThePinnedThenRebasedInjectorInTheBody() throws Exception {
		ClassNode axe = merged("net/minecraft/world/item/AxeItem");
		org.objectweb.asm.ClassWriter axeWriter = new org.objectweb.asm.ClassWriter(0);
		axe.accept(axeWriter);
		byte[] axeBytes = axeWriter.toByteArray();
		String args = "Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;"
				+ "Lnet/minecraft/world/level/block/state/BlockState;";
		ClassNode mixin = synthetic("com/example/AxeStripSoundMixin", "net/minecraft/world/item/AxeItem", "onStripSound",
				"(" + args + "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;)V", false,
				injector("Lorg/spongepowered/asm/mixin/injection/Inject;", "evaluateNewBlockState", at("INVOKE", "target",
						"Lnet/minecraft/world/level/Level;playSound(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/core/BlockPos;"
								+ "Lnet/minecraft/sounds/SoundEvent;Lnet/minecraft/sounds/SoundSource;FF)V")));
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
		org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(0);
		mixin.accept(writer);
		MixinFit.Result fit = MixinFit.evaluate(writer.toByteArray(),
				name -> name.equals("net/minecraft/world/item/AxeItem.class") ? axeBytes : null);
		assertEquals(MixinFit.Verdict.FIT, fit.verdict(), fit.toString());
	}

	@Test void fabricApisElytraCheckMovesWhereItsFieldReadIs() throws Exception {
		ClassNode mixin = StagedFabricMixinFixture.mixin("fabric-entity-events-v1", "net/fabricmc/fabric/mixin/entity/event/elytra/LivingEntityMixin");
		ClassNode living = merged("net/minecraft/world/entity/LivingEntity");
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
		assertEquals(1, MixinStubRebind.adapt(mixin, name -> living));
		MethodNode handler = mixin.methods.stream().filter(m -> m.name.equals("injectElytraCheck")).findFirst().orElseThrow();
		assertEquals(List.of("canGlide(Z)Z"), MixinFit.stringList(MixinFit.value(MixinFit.injectorOf(handler), "method")));
	}

	@Test void aPairVanillaAlreadyHasStaysWhereTheModPutIt() throws Exception {
		TestFixtures.requireDirectory(Fixture.THIRD_PARTY, "local merged mod pack", MERGED_PACK);
		Path xaero;
		try (var files = Files.list(MERGED_PACK)) {
			xaero = files.filter(p -> p.getFileName().toString().contains("xaerominimap-fabric")).findFirst().orElse(null);
		}
		TestFixtures.require(Fixture.THIRD_PARTY, xaero != null, "Xaero's Minimap (Fabric) fixture absent");
		ClassNode mixin = fromJar(xaero, "xaero/common/mixin/MixinFabricMinecraftClient");
		ClassNode minecraft = merged("net/minecraft/client/Minecraft");
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
		assertEquals(0, MixinStubRebind.adapt(mixin, name -> minecraft),
				"vanilla's own disconnect(Screen, boolean) forwards to its three-argument overload: the mod chose it");
	}

	@Test void aNeoForgeModsMixinIsLeftAsNeoForgeWouldHaveIt() throws Exception {
		ClassNode mixin = fromJar(POPULAR.resolve("architectury-fabric-21.1.10.jar"), "dev/architectury/mixin/fabric/MixinPlayer");
		ClassNode player = merged("net/minecraft/world/entity/player/Player");
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.NEOFORGE);
		assertEquals(0, MixinStubRebind.adapt(mixin, name -> player), "compiled against the stub-first shape: native behaviour");
		MixinStubRebind.forget();
		assertEquals(0, MixinStubRebind.adapt(mixin, name -> player), "no known owner: no move");
	}

	// --- fusion's ModelManager hooks: a mod compiled against vanilla's body, moved off NeoForge's stub ---
	// (fusion is a MinecraftForge mod, which Forbric refuses; its mixin is judged here as one a Fabric mod owns, the one
	// ecosystem whose mods move along every row. While MinecraftForge mods loaded, its forge= column moved it.)

	private static final Path SWEEP = Path.of("build/compat-inputs/sweep90/mods");
	private static final String MODEL_MANAGER = "net/minecraft/client/resources/model/ModelManager";
	private static final String LOAD_MODELS_BODY = "loadModels(Lnet/minecraft/client/renderer/texture/SpriteLoader$Preparations;"
			+ "Lnet/minecraft/client/renderer/texture/SpriteLoader$Preparations;Lnet/minecraft/client/resources/model/ModelBakery;"
			+ "Lnet/minecraft/client/renderer/block/LoadedBlockModels;Lit/unimi/dsi/fastutil/objects/Object2IntMap;"
			+ "Lnet/minecraft/client/model/geom/EntityModelSet;Ljava/util/concurrent/Executor;"
			+ "Lnet/neoforged/neoforge/client/entity/animation/json/AnimationLoader$PendingAnimations;)Ljava/util/concurrent/CompletableFuture;";

	/**
	 * fusion is a MinecraftForge mod. MinecraftForge's ModelManager has one loadModels, the body; NeoForge added an
	 * overload and left the seven-argument one as a stub nothing calls. fusion's name-only HEAD capture of the block
	 * atlas bound that stub, its static stayed null, and every model bake threw on it (35,845 "Unable to bake model").
	 */
	@Test void fusionsSpriteCaptureMovesToTheBodyMinecraftForgeRan() throws Exception {
		ClassNode mixin = fromJar(SWEEP.resolve("fusion-1.3.15a-forge-mc26.2.jar"), "com/supermartijn642/fusion/mixin/ModelManagerMixin");
		ClassNode manager = merged(MODEL_MANAGER);
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
		MixinStubRebind.adapt(mixin, name -> manager);
		MethodNode outer = mixin.methods.stream().filter(m -> m.name.equals("captureBlockItemSprites")).findFirst().orElseThrow();
		assertEquals(List.of(LOAD_MODELS_BODY), MixinFit.stringList(MixinFit.value(MixinFit.injectorOf(outer), "method")));
		assertNull(MixinFit.injectorOf(mixin.methods.stream().filter(m -> m.name.equals(MixinHandlerShim.asideName(mixin.name, "captureBlockItemSprites", MixinHandlerShim.INNER_SUFFIX)))
				.findFirst().orElseThrow()));
		List<Integer> loads = Arrays.stream(outer.instructions.toArray()).filter(VarInsnNode.class::isInstance).map(i -> ((VarInsnNode) i).var).toList();
		assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 8), loads, "the stub's seven arguments, then the callback past the pending animations");
		new Analyzer<>(new BasicVerifier()).analyze(mixin.name, outer);

		ClassNode again = fromJar(SWEEP.resolve("fusion-1.3.15a-forge-mc26.2.jar"), "com/supermartijn642/fusion/mixin/ModelManagerMixin");
		MixinStubRebind.noteEcosystem(again.name, Ecosystem.NEOFORGE);
		MixinStubRebind.adapt(again, name -> manager);
		assertEquals(List.of("loadModels"), selectors(again, "captureBlockItemSprites"), "a NeoForge mod was compiled against that very stub");
	}

	private static final String DISCOVER_STUB = "discoverModelDependencies(Ljava/util/Map;Lnet/minecraft/client/resources/model/BlockStateModelLoader$LoadedModels;"
			+ "Lnet/minecraft/client/resources/model/ClientItemInfoLoader$LoadedClientInfos;)Lnet/minecraft/client/resources/model/ModelManager$ResolvedModels;";
	private static final String DISCOVER_BODY = "discoverModelDependencies(Ljava/util/Map;Lnet/minecraft/client/resources/model/BlockStateModelLoader$LoadedModels;"
			+ "Lnet/minecraft/client/resources/model/ClientItemInfoLoader$LoadedClientInfos;"
			+ "Lnet/neoforged/neoforge/client/model/standalone/StandaloneModelLoader$LoadedModels;)Lnet/minecraft/client/resources/model/ModelManager$ResolvedModels;";

	/**
	 * fusion's overlay models are added as discovery roots through the ModelDiscovery the method builds, taken by a
	 * @Local with nothing but its type. The ResolvedModels construction it anchors on is only in NeoForge's overload,
	 * where `result` is the one ModelDiscovery live there.
	 */
	@Test void fusionsOverlayHookMovesWithTheOnlyModelDiscoveryInTheBody() throws Exception {
		ClassNode manager = merged(MODEL_MANAGER);
		ClassNode mixin = fromJar(SWEEP.resolve("fusion-1.3.15a-forge-mc26.2.jar"), "com/supermartijn642/fusion/mixin/ModelManagerMixin");
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
		assertEquals(2, MixinStubRebind.adapt(mixin, name -> manager), "the sprite capture and the overlay hook");
		assertEquals(List.of(DISCOVER_BODY), selectors(mixin, "registerBlockModelOverlays"));

		System.setProperty(MixinStubRebind.TYPED_LOCAL_PROPERTY, "off");
		ClassNode off = fromJar(SWEEP.resolve("fusion-1.3.15a-forge-mc26.2.jar"), "com/supermartijn642/fusion/mixin/ModelManagerMixin");
		MixinStubRebind.adapt(off, name -> manager);
		assertEquals(List.of(DISCOVER_STUB), selectors(off, "registerBlockModelOverlays"), "the switch");
	}

	/**
	 * supermartijn642corelib (Fabric) hooks the same method before ModelDiscovery.missingModel, capturing the stub's
	 * three arguments and the ModelDiscovery by type: wrapped, the @Local stays on the outer's last parameter.
	 */
	@Test void coreLibsModelHookMovesWrappedWithItsByTypeLocal() throws Exception {
		ClassNode manager = merged(MODEL_MANAGER);
		ClassNode mixin = fromJar(SWEEP.resolve("supermartijn642corelib-1.1.24b-fabric-mc26.2.jar"), "com/supermartijn642/core/mixin/ModelManagerMixin");
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
		assertEquals(1, MixinStubRebind.adapt(mixin, name -> manager));
		MethodNode outer = mixin.methods.stream().filter(m -> m.name.equals("discoverModelDependencies")).findFirst().orElseThrow();
		assertEquals(List.of(DISCOVER_BODY), MixinFit.stringList(MixinFit.value(MixinFit.injectorOf(outer), "method")));
		Type[] params = Type.getArgumentTypes(outer.desc);
		assertEquals("Lnet/minecraft/client/resources/model/ModelDiscovery;", params[params.length - 1].getDescriptor());
		assertTrue(MixinStubRebind.annotated(outer, params.length - 1), "the @Local moved with its parameter");
		new Analyzer<>(new BasicVerifier()).analyze(mixin.name, outer);
	}

	/** A second ModelDiscovery live at the anchor, or the one there unnamed by the table: MixinExtras' pick is not the proof's. */
	@Test void aByTypeLocalIsLeftWhereTheBodyDoesNotDecideIt() throws Exception {
		String discovery = "Lnet/minecraft/client/resources/model/ModelDiscovery;";
		for (String why : List.of("a second ModelDiscovery slot", "the one slot unnamed", "no local variable table")) {
			ClassNode manager = merged(MODEL_MANAGER);
			MethodNode body = manager.methods.stream().filter(m -> DISCOVER_BODY.equals(m.name + m.desc)).findFirst().orElseThrow();
			switch (why) {
				case "a second ModelDiscovery slot" -> {
					int slot = body.maxLocals;
					body.maxLocals++;
					org.objectweb.asm.tree.LabelNode start = new org.objectweb.asm.tree.LabelNode(), end = new org.objectweb.asm.tree.LabelNode();
					body.instructions.insert(start);
					body.instructions.insert(new VarInsnNode(Opcodes.ASTORE, slot));
					body.instructions.insert(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.CHECKCAST, "net/minecraft/client/resources/model/ModelDiscovery"));
					body.instructions.insert(new org.objectweb.asm.tree.InsnNode(Opcodes.ACONST_NULL));
					body.instructions.add(end);
					body.localVariables.add(new org.objectweb.asm.tree.LocalVariableNode("other", discovery, null, start, end, slot));
				}
				case "the one slot unnamed" -> body.localVariables.removeIf(l -> l.desc.equals(discovery));
				default -> body.localVariables = null;
			}
			ClassNode mixin = fromJar(SWEEP.resolve("fusion-1.3.15a-forge-mc26.2.jar"), "com/supermartijn642/fusion/mixin/ModelManagerMixin");
			MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
			MixinStubRebind.adapt(mixin, name -> manager);
			assertEquals(List.of(DISCOVER_STUB), selectors(mixin, "registerBlockModelOverlays"), why);
		}
	}

	/**
	 * What MixinExtras' implicit @Local counts, as Mixin's own Locals.getLocalsAt reports it on these javac shapes: each
	 * slot typed by its table entry and carried down the method from above. {@code List x = new ArrayList()} beside
	 * {@code List y} is two Lists to it, and so is an x a block, a loop or a catch above left behind; on two it fails
	 * the injection, and the mixin with it. The data flow at the anchor saw only y in each. An argument counts, never
	 * read or not; {@code this} never does: an instance method's own class is no candidate there, and one copy of it is
	 * the only one.
	 */
	@Test void aByTypeLocalCountsWhatMixinExtrasCounts() throws Exception {
		ClassNode shapes = new ClassNode();
		try (java.io.InputStream in = TypedLocals.class.getResourceAsStream("MixinStubRebindTest$TypedLocals.class")) {
			new ClassReader(in).accept(shapes, 0);
		}
		List<AnnotationNode> yield = List.of(at("INVOKE", "target", "Ljava/lang/Thread;yield()V"));
		java.util.Map<String, Boolean> decided = new java.util.TreeMap<>();
		for (MethodNode shape : shapes.methods) {
			if (shape.name.startsWith("<")) continue;
			Type wanted = Type.getType((shape.access & Opcodes.ACC_STATIC) != 0 ? List.class : TypedLocals.class);
			decided.put(shape.name, MixinStubRebind.theOnlyLocalOfItsType(shapes, shape, wanted, yield));
		}
		assertEquals(java.util.Map.of("twoLists", false, "anArrayListAndAList", true, "aBlockAbove", false, "aLoopAbove", false,
				"aCatchAbove", false, "aSlotReused", true, "onlyItself", false, "itselfAndACopy", true, "anArgument", true,
				"anArgumentAndALocal", false), decided);
	}

	/** javac's shapes around a {@code Thread.yield()} anchor, for a by-type {@code @Local List} (or TypedLocals, in its own methods). */
	@SuppressWarnings({"rawtypes", "unused"})
	private static final class TypedLocals {
		static void twoLists() { List x = new java.util.ArrayList(); List y = List.of(); Thread.yield(); x.size(); y.size(); }
		static void anArrayListAndAList() { java.util.ArrayList x = new java.util.ArrayList(); List y = List.of(); Thread.yield(); x.size(); y.size(); }
		static void aBlockAbove() { List y = List.of(); { List x = new java.util.ArrayList(); x.size(); } Thread.yield(); y.size(); }
		static void aLoopAbove() { List y = List.of(); for (int i = 0; i < 3; i++) { List x = new java.util.ArrayList(); x.size(); } Thread.yield(); y.size(); }
		static void aCatchAbove() { List y = List.of(); try { y.size(); } catch (RuntimeException e) { List x = new java.util.ArrayList(); x.size(); } Thread.yield(); y.size(); }
		static void aSlotReused() { { List x = new java.util.ArrayList(); x.size(); } List y = List.of(); Thread.yield(); y.size(); }
		static void anArgument(List a) { Thread.yield(); }
		static void anArgumentAndALocal(List a) { List y = List.of(); Thread.yield(); y.size(); }
		void onlyItself() { Thread.yield(); }
		void itselfAndACopy() { TypedLocals y = this; Thread.yield(); y.hashCode(); }
	}

	/**
	 * How Mixin sizes each frame between a by-type {@code @Local}'s last access and the anchor decides whether it still
	 * holds it there: an {@code APPEND} frame (a loop head adding its index) keeps every local above it, a {@code CHOP}
	 * frame is sized as removing at least the method's arguments' worth. C2ME's watchdog report reads the dump's
	 * {@code StringBuilder} by type at a call inside the thread loop: natively and on the merged body the builder was
	 * stored before the loop and is held through its head, so the handler moves to the body with the rest of its mixin.
	 */
	@Test void aByTypeLocalHeldThroughALoopHeadIsDecidedAndOneAChopMayDropIsNot() throws Exception {
		ClassNode shapes = new ClassNode();
		try (java.io.InputStream in = LoopLocals.class.getResourceAsStream("MixinStubRebindTest$LoopLocals.class")) {
			new ClassReader(in).accept(shapes, 0);
		}
		List<AnnotationNode> yield = List.of(at("INVOKE", "target", "Ljava/lang/Thread;yield()V"));
		Type list = Type.getType(List.class);
		java.util.Map<String, Boolean> decided = new java.util.TreeMap<>();
		java.util.Map<String, java.util.Set<Integer>> frames = new java.util.TreeMap<>();
		for (MethodNode shape : shapes.methods) {
			if (shape.name.startsWith("<")) continue;
			decided.put(shape.name, MixinStubRebind.theOnlyLocalOfItsType(shapes, shape, list, yield));
			java.util.Set<Integer> types = new java.util.TreeSet<>();
			for (var insn : shape.instructions) if (insn instanceof org.objectweb.asm.tree.FrameNode frame) types.add(frame.type);
			frames.put(shape.name, types);
		}
		assertTrue(frames.get("insideALoop").contains(Opcodes.F_APPEND), "javac writes the loop head as an APPEND frame: " + frames);
		assertTrue(frames.get("afterALoopWithArguments").contains(Opcodes.F_CHOP), "and the loop's exit as a CHOP frame: " + frames);
		assertTrue(frames.get("insideAnArrayLoop").contains(Opcodes.F_FULL), "an array loop's head is a FULL frame listing the List: " + frames);
		assertEquals(java.util.Map.of("insideALoop", true, "insideAnArrayLoop", true, "afterALoopWithArguments", false, "afterALoopReadAgain", true), decided);
	}

	/**
	 * Architectury's ExplosionEvent.DETONATE hook injects at the entity list's iterator in vanilla's
	 * {@code ServerExplosion.hurtEntities()}, taking that list by type. On the merged base vanilla's signature is a stub
	 * forwarding to NeoForge's {@code hurtEntities(List)}, whose new argument (the affected blocks) is a List too, so the
	 * implicit pick is two Lists there and the handler stayed on the stub nothing calls: the event never fired. A value
	 * the carrier added as an argument is never one of vanilla's locals, so beside it the entity list is decided, and the
	 * handler moves with its @Local pinned to that slot.
	 */
	@Test void aByTypeLocalDecidedOnlyBesideTheCarriersAddedArgumentIsPinned() throws Exception {
		ClassNode explosion = merged("net/minecraft/world/level/ServerExplosion");
		ClassNode mixin = fromJar(POPULAR.resolve("architectury-fabric-21.1.10.jar"), "dev/architectury/mixin/fabric/MixinServerExplosion");
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
		MethodNode body = explosion.methods.stream().filter(m -> m.name.equals("hurtEntities") && m.desc.equals("(Ljava/util/List;)V")).findFirst().orElseThrow();
		Type list = Type.getType(List.class);
		List<AnnotationNode> iterator = List.of(at("INVOKE", "target", "Ljava/util/List;iterator()Ljava/util/Iterator;", "ordinal", 0));
		assertFalse(MixinStubRebind.theOnlyLocalOfItsType(explosion, body, list, iterator), "two Lists to MixinExtras' implicit pick");
		assertTrue(MixinStubRebind.adapt(mixin, name -> explosion) >= 1);
		assertEquals(List.of("hurtEntities(Ljava/util/List;)V"), selectors(mixin, "explodePost"));
		MethodNode handler = mixin.methods.stream().filter(m -> m.name.equals("explodePost")).findFirst().orElseThrow();
		Object index = null;
		for (AnnotationNode local : handler.invisibleParameterAnnotations[1]) if (local.desc.endsWith("sugar/Local;")) index = MixinFit.value(local, "index");
		assertInstanceOf(Integer.class, index, "the @Local is pinned");
		int slot = (Integer) index;
		assertNotEquals(1, slot, "never the affected-blocks argument");
		assertTrue(body.localVariables.stream().anyMatch(l -> l.index == slot && l.desc.equals("Ljava/util/List;")), "a List the body declares in that slot");
	}

	/** javac's loop shapes around a {@code Thread.yield()} anchor, for a by-type {@code @Local List}. */
	@SuppressWarnings({"rawtypes", "unused"})
	private static final class LoopLocals {
		static void insideALoop(int n) { List y = List.of(); for (int i = 0; i < n; i++) { Thread.yield(); } y.size(); }
		static void insideAnArrayLoop(Object[] all) { List y = List.of(); for (Object o : all) { Thread.yield(); o.hashCode(); } y.size(); }
		static void afterALoopWithArguments(Object a, Object b, Object c) { List y = List.of(); for (int i = 0; i < 3; i++) { a.hashCode(); } Thread.yield(); y.size(); }
		static void afterALoopReadAgain(Object a, Object b, Object c) { List y = List.of(); for (int i = 0; i < 3; i++) { a.hashCode(); } y.size(); Thread.yield(); y.size(); }
	}

	/**
	 * Mixin's walk can lose a live slot at a frame: right after Player.doSweepAttack's entity loop it holds no
	 * ServerLevel, though {@code serverLevel} is live and the table names it, so MixinExtras finds none at that
	 * getYRot and fails the injection. In the loop, and past the next read of it, Mixin holds it again.
	 */
	@Test void aByTypeLocalMixinLosesAtALoopsExitIsLeft() throws Exception {
		ClassNode player = merged("net/minecraft/world/entity/player/Player");
		MethodNode sweep = player.methods.stream().filter(m -> m.name.equals("doSweepAttack") && m.desc.equals("(Lnet/minecraft/world/entity/"
				+ "Entity;FLnet/minecraft/world/damagesource/DamageSource;FLnet/minecraft/world/phys/AABB;)V")).findFirst().orElseThrow();
		Type level = Type.getType("Lnet/minecraft/server/level/ServerLevel;");
		assertFalse(MixinStubRebind.theOnlyLocalOfItsType(player, sweep, level, List.of(at("INVOKE", "target",
				"Lnet/minecraft/world/entity/player/Player;getYRot()F"))), "one of its getYRot calls follows the loop's exit");
		assertTrue(MixinStubRebind.theOnlyLocalOfItsType(player, sweep, level, List.of(at("INVOKE", "target",
				"Lnet/minecraft/world/entity/LivingEntity;hurtServer(Lnet/minecraft/server/level/ServerLevel;"
						+ "Lnet/minecraft/world/damagesource/DamageSource;F)Z"))), "in the loop");
		assertTrue(MixinStubRebind.theOnlyLocalOfItsType(player, sweep, level, List.of(at("INVOKE", "target",
				"Lnet/minecraft/server/level/ServerLevel;sendParticles(Lnet/minecraft/core/particles/ParticleOptions;DDDIDDDD)I"))),
				"read again after it");
	}

	/** MixinFit asks the same rule: the ResolvedModels anchor reads found for the MinecraftForge mod, missing otherwise. */
	@Test void fusionsVerdictFindsTheAnchorWhereTheRebindPutsIt() throws Exception {
		Path jar = SWEEP.resolve("fusion-1.3.15a-forge-mc26.2.jar");
		TestFixtures.requireFile(Fixture.STAGED, MERGED, "fusion and the staged base required");
		TestFixtures.require(Fixture.THIRD_PARTY, Files.isRegularFile(jar), "fusion and the staged base required");
		byte[] mixin, manager;
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			mixin = zip.getInputStream(zip.getEntry("com/supermartijn642/fusion/mixin/ModelManagerMixin.class")).readAllBytes();
		}
		try (ZipFile zip = new ZipFile(MERGED.toFile())) {
			manager = zip.getInputStream(zip.getEntry(MODEL_MANAGER + ".class")).readAllBytes();
		}
		java.util.function.Function<String, byte[]> resolver = name -> name.equals(MODEL_MANAGER + ".class") ? manager : null;
		java.util.function.Predicate<MixinFit.Result> resolvedModelsMissing =
				fit -> fit.unresolved().stream().anyMatch(u -> u.contains("<init>") && u.contains("discoverModelDependencies"));
		MixinStubRebind.noteEcosystem("com/supermartijn642/fusion/mixin/ModelManagerMixin", Ecosystem.NEOFORGE);
		assertTrue(resolvedModelsMissing.test(MixinFit.evaluate(mixin, resolver)), "premise: bound to the stub");
		MixinStubRebind.noteEcosystem("com/supermartijn642/fusion/mixin/ModelManagerMixin", Ecosystem.FABRIC);
		MixinFit.Result fit = MixinFit.evaluate(mixin, resolver);
		assertFalse(resolvedModelsMissing.test(fit), fit.toString());
	}

	// --- @Share groups and argsOnly locals: owo's lang hooks ---

	private static final String LANGUAGE = "net/minecraft/locale/Language";
	private static final String LOAD_FROM_JSON_BODY = "loadFromJson(Ljava/io/InputStream;Ljava/util/function/BiConsumer;Ljava/util/function/BiConsumer;)V";
	private static final String LOAD_FROM_JSON_STUB = "loadFromJson(Ljava/io/InputStream;Ljava/util/function/BiConsumer;)V";
	private static final List<String> OWO_HOOKS = List.of("deNestNestedKeys", "handleRichTranslationsAndErrors", "doSkip");

	private static ClassNode owoLanguageMixin() throws Exception {
		return fromJar(SWEEP.resolve("owo-lib-0.13.1+26.2.jar"), "io/wispforest/owo/mixin/text/LanguageMixin");
	}

	/**
	 * owo's three lang hooks pass flags through @Share and read the InputStream as an argsOnly @Local. On the stub none
	 * attached, NeoForge's body parsed owo's nested '.{}' keys as components and dropped owo's whole lang file.
	 */
	@Test void owosLangHooksMoveTogetherToTheBodyClientLanguageCalls() throws Exception {
		ClassNode language = merged(LANGUAGE);
		ClassNode mixin = owoLanguageMixin();
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
		for (String hook : OWO_HOOKS) {
			MethodNode handler = mixin.methods.stream().filter(m -> m.name.equals(hook)).findFirst().orElseThrow();
			assertEquals(LOAD_FROM_JSON_BODY, describe(MixinStubRebind.destination(mixin, handler, language)), hook);
		}
		assertEquals(3, MixinStubRebind.adapt(mixin, name -> language));
		for (String hook : OWO_HOOKS) assertEquals(List.of(LOAD_FROM_JSON_BODY), selectors(mixin, hook), hook);
		assertEquals(0, MixinStubRebind.adapt(mixin, name -> language), "a second pass changes nothing");

		System.setProperty(MixinStubRebind.SHARED_PROPERTY, "off");
		ClassNode off = owoLanguageMixin();
		assertEquals(0, MixinStubRebind.adapt(off, name -> language), "the switch");
	}

	/** One sharer that cannot move holds its whole group — and, through the keys they share, every group linked to it. */
	@Test void aShareGroupMovesWholeOrNotAtAll() throws Exception {
		ClassNode language = merged(LANGUAGE);
		// doSkip allows one BiConsumer.accept; NeoForge's body has three. It stays, so does the handler it shares the
		// skip flag with, and so does the one sharing the other two flags with that.
		ClassNode bounded = owoLanguageMixin();
		MixinStubRebind.noteEcosystem(bounded.name, Ecosystem.FABRIC);
		MixinFit.injectorOf(bounded.methods.stream().filter(m -> m.name.equals("doSkip")).findFirst().orElseThrow()).values.addAll(List.of("allow", 1));
		assertEquals(0, MixinStubRebind.adapt(bounded, name -> language));
		for (String hook : OWO_HOOKS) assertEquals(List.of(LOAD_FROM_JSON_STUB), selectors(bounded, hook), hook);

		// An explicit namespace can be shared with injectors elsewhere: that handler stays. It is its own key, so the other
		// two, which now share only with each other, still move.
		ClassNode named = owoLanguageMixin();
		MixinStubRebind.noteEcosystem(named.name, Ecosystem.FABRIC);
		MethodNode deNest = named.methods.stream().filter(m -> m.name.equals("deNestNestedKeys")).findFirst().orElseThrow();
		for (List<AnnotationNode> parameter : deNest.invisibleParameterAnnotations == null ? List.<List<AnnotationNode>>of() : Arrays.asList(deNest.invisibleParameterAnnotations)) {
			if (parameter != null) for (AnnotationNode a : parameter) if (a.desc.endsWith("/Share;")) a.values.addAll(List.of("namespace", "elsewhere"));
		}
		for (List<AnnotationNode> parameter : deNest.visibleParameterAnnotations == null ? List.<List<AnnotationNode>>of() : Arrays.asList(deNest.visibleParameterAnnotations)) {
			if (parameter != null) for (AnnotationNode a : parameter) if (a.desc.endsWith("/Share;")) a.values.addAll(List.of("namespace", "elsewhere"));
		}
		assertEquals(2, MixinStubRebind.adapt(named, name -> language));
		assertEquals(List.of(LOAD_FROM_JSON_STUB), selectors(named, "deNestNestedKeys"));
		assertEquals(List.of(LOAD_FROM_JSON_BODY), selectors(named, "doSkip"));
	}

	/**
	 * A sharer whose injector MixinFit does not read (MixinExtras' @ModifyReceiver, a library's own) or whose selector it
	 * cannot resolve (a wildcard, a @Desc) is still injected into the stub, and would keep a flag of its own there: its
	 * group stays with it.
	 */
	@Test void aShareGroupWithASharerThisCannotReadStays() throws Exception {
		ClassNode language = merged(LANGUAGE);
		for (String why : List.of("an injector MixinFit does not know", "a wildcard selector", "a @Desc target")) {
			ClassNode mixin = owoLanguageMixin();
			MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
			AnnotationNode injector = MixinFit.injectorOf(mixin.methods.stream().filter(m -> m.name.equals("doSkip")).findFirst().orElseThrow());
			int method = injector.values.indexOf("method");
			if (why.startsWith("an injector")) injector.desc = "Lcom/llamalad7/mixinextras/injector/ModifyReceiver;";
			else if (why.startsWith("a wildcard")) injector.values.set(method + 1, new java.util.ArrayList<>(List.of("loadFromJson*")));
			else injector.values.subList(method, method + 2).clear();
			if (why.startsWith("a @Desc")) injector.values.addAll(List.of("target", new java.util.ArrayList<>(List.of(
					new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Desc;")))));
			assertEquals(0, MixinStubRebind.adapt(mixin, name -> language), why);
			for (String hook : List.of("deNestNestedKeys", "handleRichTranslationsAndErrors")) {
				assertEquals(List.of(LOAD_FROM_JSON_STUB), selectors(mixin, hook), why + ": " + hook);
			}
		}
	}

	/**
	 * fabric-renderer-api's chunk-meshing takeover: an @Inject sets the FRAPI renderer up through @Share, a @Redirect hands
	 * it every block. On NeoForge's compile overload the redirected call is NeoForge's own per-block renderer, so the
	 * group stays on the stub — switching chunk meshing is not this rule's to decide.
	 */
	@Test void aShareGroupWithARedirectStays() throws Exception {
		ClassNode mixin = StagedFabricMixinFixture.mixin("fabric-renderer-api-v1", "net/fabricmc/fabric/mixin/client/renderer/block/render/SectionCompilerMixin");
		ClassNode compiler = merged("net/minecraft/client/renderer/chunk/SectionCompiler");
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
		assertEquals(0, MixinStubRebind.adapt(mixin, name -> compiler));
		assertEquals(List.of("compile"), selectors(mixin, "beforeLoopCompile"));
		assertEquals(List.of("compile"), selectors(mixin, "tesselateBlockProxy"));
	}

	/** MixinFit asks the same group rule: owo's lang mixin reads FIT where the three move, PARTIAL where they cannot. */
	@Test void owosVerdictFollowsTheGroup() throws Exception {
		Path jar = SWEEP.resolve("owo-lib-0.13.1+26.2.jar");
		TestFixtures.requireFile(Fixture.STAGED, MERGED, "owo and the staged base required");
		TestFixtures.require(Fixture.THIRD_PARTY, Files.isRegularFile(jar), "owo and the staged base required");
		byte[] mixin, language;
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			mixin = zip.getInputStream(zip.getEntry("io/wispforest/owo/mixin/text/LanguageMixin.class")).readAllBytes();
		}
		try (ZipFile zip = new ZipFile(MERGED.toFile())) {
			language = zip.getInputStream(zip.getEntry(LANGUAGE + ".class")).readAllBytes();
		}
		java.util.function.Function<String, byte[]> resolver = name -> name.equals(LANGUAGE + ".class") ? language : null;
		assertEquals(MixinFit.Verdict.PARTIAL, MixinFit.evaluate(mixin, resolver).verdict(), "premise: bound to the stub");
		MixinStubRebind.noteEcosystem("io/wispforest/owo/mixin/text/LanguageMixin", Ecosystem.FABRIC);
		MixinFit.Result fit = MixinFit.evaluate(mixin, resolver);
		assertEquals(MixinFit.Verdict.FIT, fit.verdict(), fit.toString());
		System.setProperty(MixinStubRebind.SHARED_PROPERTY, "off");
		assertEquals(MixinFit.Verdict.PARTIAL, MixinFit.evaluate(mixin, resolver).verdict(), "the switch");
	}

	/** An argsOnly @Local reads the argument its type (and ordinal) picks: the stub must pass that one through to the one it picks there. */
	@Test void anArgsOnlyLocalMovesOnlyWhereTheStubPassesItsArgumentThrough() {
		MethodNode stub = new MethodNode(Opcodes.ACC_STATIC, "f", "(IILjava/io/InputStream;)V", null, null);
		MethodNode body = new MethodNode(Opcodes.ACC_STATIC, "f", "(IILjava/io/InputStream;Z)V", null, null);
		Type in = Type.getType("Ljava/io/InputStream;");
		MixinStubRebind.Delegation straight = new MixinStubRebind.Delegation(body, new int[] { 0, 1, 2 }, false);
		MixinStubRebind.Delegation swapped = new MixinStubRebind.Delegation(body, new int[] { 1, 0, 2 }, false);
		assertTrue(MixinStubRebind.argumentSurvives(in, null, stub, straight));
		assertTrue(MixinStubRebind.argumentSurvives(Type.INT_TYPE, 1, stub, straight));
		assertFalse(MixinStubRebind.argumentSurvives(Type.INT_TYPE, 0, stub, swapped), "the stub hands its first int over as the second");
		assertFalse(MixinStubRebind.argumentSurvives(Type.INT_TYPE, null, stub, straight), "two ints and no ordinal: Mixin's own pick fails");
		assertFalse(MixinStubRebind.argumentSurvives(in, null, stub, new MixinStubRebind.Delegation(body, new int[] { 0, 1, -1 }, false)),
				"the stream is not passed through");
	}

	private static String describe(MethodNode method) {
		return method == null ? null : method.name + method.desc;
	}

	/**
	 * PackDetector's two-argument detectPackResources: the merged base carried it as MinecraftForge's stub, so a NeoForge
	 * mod's bare-name hook was moved onto the body. Genuine NeoForge kept it as the body, so the hook binds where it was
	 * written and nothing moves, for a NeoForge mod as for a Fabric one.
	 */
	@Test void aHookOnTheDetectorBodyNeoForgeKeptStaysThere() throws Exception {
		String owner = "net/minecraft/server/packs/repository/PackDetector";
		ClassNode detector = merged(owner);
		for (Ecosystem ecosystem : List.of(Ecosystem.NEOFORGE, Ecosystem.FABRIC)) {
			ClassNode mixin = synthetic("com/example/PackDetectorMixin", owner, "onDetect", "(" + CALLBACK_INFO_RETURNABLE + ")V", false,
					injector(INJECT, "detectPackResources", List.of(at("HEAD"))));
			MixinStubRebind.noteEcosystem(mixin.name, ecosystem);
			assertEquals(0, MixinStubRebind.adapt(mixin, name -> detector), ecosystem.name());
			assertEquals(List.of("detectPackResources"), selectors(mixin, "onDetect"), ecosystem.name());
		}
	}

	/** Each native shape moves the selector forms that ran on code there, for a NeoForge mod; a Fabric mod moves on every row. */
	@Test void aRowMovesTheSelectorFormsThatRanOnCodeOnTheModsOwnPlatform() {
		String stub = "(I)V", overload = "(IZ)V";
		assertEquals(MixinStubRebind.Shape.BODY, MixinStubRebind.Shape.of(platform(m("f", stub, false), m("g", "()V", false)), "f", stub, overload));
		assertEquals(MixinStubRebind.Shape.DESCRIPTOR_BODY, MixinStubRebind.Shape.of(platform(m("f", "()V", false), m("f", stub, false)), "f", stub, overload));
		assertEquals(MixinStubRebind.Shape.OVERLOAD_BODY, MixinStubRebind.Shape.of(platform(m("f", overload, false)), "f", stub, overload));
		assertEquals(MixinStubRebind.Shape.STUB, MixinStubRebind.Shape.of(platform(m("f", stub, true), m("f", overload, false)), "f", stub, overload));
		assertEquals(MixinStubRebind.Shape.ABSENT, MixinStubRebind.Shape.of(platform(m("f", "()V", false), m("f", overload, false)), "f", stub, overload),
				"another overload binds the name first, and nothing has the descriptor");
		assertEquals(MixinStubRebind.Shape.ABSENT, MixinStubRebind.Shape.of(null, "f", stub, overload));

		MixinStubRebind.Row neoStub = new MixinStubRebind.Row(MixinStubRebind.Shape.STUB);
		assertTrue(neoStub.moves(Ecosystem.FABRIC, true));
		assertTrue(neoStub.moves(Ecosystem.FABRIC, false));
		assertFalse(neoStub.moves(Ecosystem.NEOFORGE, true), "NeoForge keeps the same stub");
		MixinStubRebind.Row body = new MixinStubRebind.Row(MixinStubRebind.Shape.BODY);
		assertTrue(body.moves(Ecosystem.NEOFORGE, true));
		assertTrue(body.moves(Ecosystem.NEOFORGE, false));
		MixinStubRebind.Row late = new MixinStubRebind.Row(MixinStubRebind.Shape.OVERLOAD_BODY);
		assertTrue(late.moves(Ecosystem.NEOFORGE, true), "the AxeItem twin's row: NeoForge's own class has the overload alone");
		assertFalse(late.moves(Ecosystem.NEOFORGE, false), "natively that descriptor bound nothing");
		MixinStubRebind.Row descriptor = new MixinStubRebind.Row(MixinStubRebind.Shape.DESCRIPTOR_BODY);
		assertFalse(descriptor.moves(Ecosystem.NEOFORGE, true), "natively the name bound the other overload");
		assertTrue(descriptor.moves(Ecosystem.NEOFORGE, false));
		MixinStubRebind.Row absent = new MixinStubRebind.Row(MixinStubRebind.Shape.ABSENT);
		assertTrue(absent.moves(Ecosystem.FABRIC, false));
		assertFalse(absent.moves(Ecosystem.NEOFORGE, true));
		System.setProperty(MixinStubRebind.FORGE_FAMILY_PROPERTY, "off");
		assertFalse(body.moves(Ecosystem.NEOFORGE, true), "the switch: Fabric mods only");
		assertTrue(neoStub.moves(Ecosystem.FABRIC, true));
	}

	private static ClassNode platform(MethodNode... methods) {
		ClassNode node = new ClassNode();
		node.name = "p/C";
		node.methods = new java.util.ArrayList<>(List.of(methods));
		return node;
	}

	/** A static method: a body ({@code return}), or a stub forwarding its int to {@code f(IZ)V}. */
	private static MethodNode m(String name, String desc, boolean forwards) {
		MethodNode method = new MethodNode(Opcodes.ACC_STATIC, name, desc, null, null);
		if (forwards) {
			method.instructions.add(new VarInsnNode(Opcodes.ILOAD, 0));
			method.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_0));
			method.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "p/C", name, "(IZ)V", false));
		}
		method.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
		return method;
	}

	/**
	 * FinalMixinApplications asks, for every attached injector, whether it sits only inside a carrier stub; a class that
	 * heads no row answers no before any of its methods is read. The filter is the table's owners exactly.
	 */
	@Test void theOwnersThatHeadARowAreTheTablesOwners() {
		java.util.Set<String> owners = new java.util.TreeSet<>();
		for (String row : MixinStubRebind.carrierStubs().keySet()) owners.add(row.substring(0, row.indexOf('#')));
		assertFalse(owners.isEmpty());
		for (String owner : owners) assertTrue(MixinStubRebind.ownsCarrierStub(owner), owner);
		for (String owner : List.of("net/minecraft/client/Minecraft", "net/minecraft/world/level/Level", "game/Target")) {
			assertFalse(MixinStubRebind.ownsCarrierStub(owner), owner);
		}
		assertTrue(MixinStubRebind.ownsCarrierStub("net/minecraft/world/level/block/entity/FuelValues"), "torrential's fuel hook's host");
	}

	@Test void theSwitchMovesNothing() throws Exception {
		System.setProperty(MixinStubRebind.PROPERTY, "off");
		ClassNode mixin = fromJar(POPULAR.resolve("architectury-fabric-21.1.10.jar"), "dev/architectury/mixin/fabric/MixinPlayer");
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
		ClassNode player = merged("net/minecraft/world/entity/player/Player");
		assertEquals(0, MixinStubRebind.adapt(mixin, name -> player));
	}

	/**
	 * malilib keeps its mods' number formats (%d, %02d, %.2f) out of vanilla's rewrite with a @ModifyArgs on
	 * Language.loadFromJson(InputStream, BiConsumer) — on the merged base a stub passing a no-op lambda to NeoForge's
	 * three-argument body, which is the one ClientLanguage calls. The handler's @Local entry is in the body's table.
	 */
	@Test void malilibsFormatRestoreMovesToTheBodyClientLanguageCalls() throws Exception {
		Path jar = MERGED_PACK.resolve("malilib-fabric-26.2-0.29.3.jar");
		TestFixtures.require(Fixture.THIRD_PARTY, Files.isRegularFile(jar), "malilib absent from the merged pack");
		ClassNode mixin = fromJar(jar, "fi/dy/masa/malilib/mixin/client/MixinLanguage");
		ClassNode language = merged("net/minecraft/locale/Language");
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
		MethodNode handler = mixin.methods.stream().filter(m -> m.name.equals("malilib_onLoadCustomText")).findFirst().orElseThrow();
		String desc = handler.desc;
		assertEquals(1, MixinStubRebind.adapt(mixin, name -> language));
		handler = mixin.methods.stream().filter(m -> m.name.equals("malilib_onLoadCustomText")).findFirst().orElseThrow();
		assertEquals(List.of("loadFromJson(Ljava/io/InputStream;Ljava/util/function/BiConsumer;Ljava/util/function/BiConsumer;)V"),
				MixinFit.stringList(MixinFit.value(MixinFit.injectorOf(handler), "method")));
		assertEquals(desc, handler.desc, "a @ModifyArgs handler keeps its own signature");
		assertTrue(mixin.methods.stream().noneMatch(m -> m.name.contains(MixinHandlerShim.INNER_SUFFIX)));
		assertEquals(0, MixinStubRebind.adapt(mixin, name -> language), "a second pass changes nothing");
		MixinStubRebind.forget();
		ClassNode neo = fromJar(jar, "fi/dy/masa/malilib/mixin/client/MixinLanguage");
		MixinStubRebind.noteEcosystem(neo.name, Ecosystem.NEOFORGE);
		assertEquals(0, MixinStubRebind.adapt(neo, name -> language), "not a Fabric mod's mixin");
	}

	/** MixinFit asks the rebind: malilib's hook reads FIT for a Fabric mod (where it moves), PARTIAL otherwise. */
	@Test void theVerdictFollowsTheRebind() throws Exception {
		Path jar = MERGED_PACK.resolve("malilib-fabric-26.2-0.29.3.jar");
		TestFixtures.require(Fixture.THIRD_PARTY, Files.isRegularFile(jar), "malilib absent from the merged pack");
		byte[] mixin;
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			mixin = zip.getInputStream(zip.getEntry("fi/dy/masa/malilib/mixin/client/MixinLanguage.class")).readAllBytes();
		}
		byte[] language;
		try (ZipFile zip = new ZipFile(MERGED.toFile())) {
			language = zip.getInputStream(zip.getEntry("net/minecraft/locale/Language.class")).readAllBytes();
		}
		java.util.function.Function<String, byte[]> resolver = name -> name.equals("net/minecraft/locale/Language.class") ? language : null;
		assertEquals(MixinFit.Verdict.PARTIAL, MixinFit.evaluate(mixin, resolver).verdict(), "premise: bound to the stub");
		MixinStubRebind.noteEcosystem("fi/dy/masa/malilib/mixin/client/MixinLanguage", Ecosystem.FABRIC);
		MixinFit.Result fit = MixinFit.evaluate(mixin, resolver);
		assertEquals(MixinFit.Verdict.FIT, fit.verdict(), fit.toString());
		System.setProperty(MixinStubRebind.PROPERTY, "off");
		assertEquals(MixinFit.Verdict.PARTIAL, MixinFit.evaluate(mixin, resolver).verdict(), "the rebind's switch");
	}

	/**
	 * A non-capturing lambda is a constant; a capturing one is an argument the stub works out (a stub, but a computed
	 * one, which the census keeps only where nothing calls it); a string concatenation is work of another kind.
	 */
	@Test void aLambdaStubIsAStubAndACapturingOneAComputedStub() throws Exception {
		ClassNode language = merged("net/minecraft/locale/Language");
		MethodNode stub = language.methods.stream().filter(m -> m.name.equals("loadFromJson")
				&& m.desc.equals("(Ljava/io/InputStream;Ljava/util/function/BiConsumer;)V")).findFirst().orElseThrow();
		assertFalse(MixinStubRebind.delegation(language, stub).computed());
		org.objectweb.asm.tree.InvokeDynamicInsnNode indy = Arrays.stream(stub.instructions.toArray())
				.filter(org.objectweb.asm.tree.InvokeDynamicInsnNode.class::isInstance).map(org.objectweb.asm.tree.InvokeDynamicInsnNode.class::cast)
				.findFirst().orElseThrow();
		String nonCapturing = indy.desc;
		indy.desc = "(Ljava/lang/Object;)Ljava/util/function/BiConsumer;";
		stub.instructions.insertBefore(indy, new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.ACONST_NULL));
		assertTrue(MixinStubRebind.delegation(language, stub).computed(), "a capturing lambda");
		indy.desc = nonCapturing;
		stub.instructions.remove(indy.getPrevious());
		indy.bsm = new org.objectweb.asm.Handle(org.objectweb.asm.Opcodes.H_INVOKESTATIC, "java/lang/invoke/StringConcatFactory",
				"makeConcatWithConstants", indy.bsm.getDesc(), false);
		assertNull(MixinStubRebind.delegation(language, stub), "a string concatenation");
	}

	/**
	 * A stub handing its overload a method reference bound to a field: javac null-checks the receiver first (JLS 15.13.3)
	 * with {@code dup; Objects.requireNonNull; pop}, which leaves the stack as it was. That is still a stub, and a computed
	 * one; javac before 9 wrote the same check as {@code dup; getClass; pop}. A call of the stub's own whose result is
	 * popped is not that idiom and still keeps the method from being a stub.
	 */
	@Test void aBoundReceiversNullCheckLeavesAStubAStub(@org.junit.jupiter.api.io.TempDir Path work) throws Exception {
		Path source = work.resolve("Decorator.java"), classes = Files.createDirectories(work.resolve("classes"));
		Files.writeString(source, """
				package probe;
				public class Decorator {
					interface Provider { String state(int at); }
					interface StateProvider { String get(int at); }
					private final Provider provider;
					Decorator(Provider provider) { this.provider = provider; }
					private void placeAt(Object context, Object pos) { placeAt(context, pos, provider::state); }
					private void placeAt(Object context, Object pos, StateProvider states) { System.out.println(states.get(1) + context + pos); }
					private void checked(Object context, Object pos) { java.util.Objects.requireNonNull(context); checked(context, pos, null); }
					private void checked(Object context, Object pos, StateProvider states) { System.out.println(context); }
				}
				""");
		assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none", "--release", "21",
				"-d", classes.toString(), source.toString()));
		ClassNode owner = new ClassNode();
		new ClassReader(Files.readAllBytes(classes.resolve("probe/Decorator.class"))).accept(owner, 0);
		String two = "(Ljava/lang/Object;Ljava/lang/Object;)V", three = "(Ljava/lang/Object;Ljava/lang/Object;Lprobe/Decorator$StateProvider;)V";
		MethodNode stub = owner.methods.stream().filter(m -> m.name.equals("placeAt") && m.desc.equals(two)).findFirst().orElseThrow();
		MethodInsnNode check = Arrays.stream(stub.instructions.toArray()).filter(MethodInsnNode.class::isInstance).map(MethodInsnNode.class::cast)
				.filter(m -> m.name.equals("requireNonNull")).findFirst().orElse(null);
		assertNotNull(check, "premise: javac null-checks the bound receiver");
		assertEquals(Opcodes.DUP, check.getPrevious().getOpcode(), "premise: on a copy");
		assertEquals(Opcodes.POP, check.getNext().getOpcode(), "premise: and drops the result");

		MixinStubRebind.Delegation delegation = MixinStubRebind.delegation(owner, stub);
		assertNotNull(delegation, "the null check leaves the stack as it was");
		assertEquals(three, delegation.delegate().desc);
		assertArrayEquals(new int[] { 0, 1 }, delegation.positions());
		assertTrue(delegation.computed(), "a lambda over a field");
		assertArrayEquals(new int[] { 0, 1, MixinStubRebind.COMPUTED }, delegation.sources());

		check.owner = "java/lang/Object";
		check.name = "getClass";
		check.desc = "()Ljava/lang/Class;";
		check.setOpcode(Opcodes.INVOKEVIRTUAL);
		check.itf = false;
		assertNotNull(MixinStubRebind.delegation(owner, stub), "the check as javac 8 wrote it");
		assertEquals(three, MixinStubRebind.delegation(owner, stub).delegate().desc);

		check.owner = "probe/Decorator";
		check.name = "remember";
		check.desc = "(Ljava/lang/Object;)Ljava/lang/Object;";
		check.setOpcode(Opcodes.INVOKESTATIC);
		assertNull(MixinStubRebind.delegation(owner, stub), "another call on the copy, its result dropped: the stub does something else");

		MethodNode checked = owner.methods.stream().filter(m -> m.name.equals("checked") && m.desc.equals(two)).findFirst().orElseThrow();
		assertNull(MixinStubRebind.delegation(owner, checked), "a null check of the method's own, not on a copy: a popped result");
	}

	/**
	 * NeoForge's AlterGroundDecorator stubs hand their overloads {@code this.provider::getState}, null-checked as javac does;
	 * nothing in the game calls either stub. A Fabric mod's HEAD hook on vanilla's {@code placeBlockAt(Context, BlockPos)}
	 * (terraform-dirt's podzol placement) moves to the body the game runs, and a NeoForge mod's stays on the stub NeoForge
	 * keeps itself.
	 */
	@Test void aHeadHookOnAStubThatNullChecksItsBoundReceiverMovesToTheBody() throws Exception {
		String decorator = "net/minecraft/world/level/levelgen/feature/treedecorators/AlterGroundDecorator";
		String context = "Lnet/minecraft/world/level/levelgen/feature/treedecorators/TreeDecorator$Context;";
		String states = "Lnet/neoforged/neoforge/event/level/AlterGroundEvent$StateProvider;";
		ClassNode target = merged(decorator);
		for (String name : List.of("placeBlockAt", "placeCircle")) {
			MethodNode stub = target.methods.stream().filter(m -> m.name.equals(name) && m.desc.equals("(" + context + POS + ")V"))
					.findFirst().orElseThrow();
			MixinStubRebind.Delegation delegation = MixinStubRebind.delegation(target, stub);
			assertNotNull(delegation, name);
			assertEquals("(" + context + POS + states + ")V", delegation.delegate().desc, name);
			assertArrayEquals(new int[] { 0, 1 }, delegation.positions(), name);
			assertTrue(delegation.computed(), name);
			assertTrue(MixinStubRebind.isCarrierStub(target, stub), name + " heads a carrier-stubs.txt row");

			ClassNode mixin = headHook("com/example/" + name + "/AlterGroundMixin", decorator, name + "(" + context + POS + ")V", context);
			MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
			assertEquals(delegation.delegate(), MixinStubRebind.destination(mixin, mixin.methods.getFirst(), target), name);
			assertEquals(1, MixinStubRebind.adapt(mixin, n -> target), name);
			assertEquals(List.of(name + "(" + context + POS + states + ")V"), selectors(mixin, "allowCustomPlacement"), name);
			assertEquals(0, MixinStubRebind.adapt(mixin, n -> target), "a second pass changes nothing");

			ClassNode neo = headHook("com/example/" + name + "/NeoAlterGroundMixin", decorator, name + "(" + context + POS + ")V", context);
			MixinStubRebind.noteEcosystem(neo.name, Ecosystem.NEOFORGE);
			assertEquals(0, MixinStubRebind.adapt(neo, n -> target), "NeoForge keeps the same stub: " + name);
		}
	}

	/** A cancellable {@code @Inject} at HEAD of {@code selector}, taking the stub's two arguments and the callback. */
	private static ClassNode headHook(String name, String target, String selector, String context) {
		AnnotationNode inject = injector(INJECT, selector, List.of(at("HEAD")));
		inject.values.addAll(List.of("cancellable", true));
		ClassNode mixin = synthetic(name, target, "allowCustomPlacement",
				"(" + context + POS + "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", false, inject);
		MethodNode handler = mixin.methods.getFirst();
		handler.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
		handler.maxLocals = 4;
		return mixin;
	}

	/** An interface default forwarding to an abstract overload has nowhere to inject: no stub. */
	@Test void aDefaultForwardingToAnAbstractOverloadIsNoStub() throws Exception {
		ClassNode loader = merged("net/minecraft/client/renderer/texture/atlas/SpriteResourceLoader");
		MethodNode forwarding = loader.methods.stream().filter(m -> m.name.equals("loadSprite")
				&& Type.getArgumentTypes(m.desc).length == 2 && m.instructions.size() > 0).findFirst().orElse(null);
		assertNotNull(forwarding, "SpriteResourceLoader.loadSprite reshaped in the staged base");
		assertNull(MixinStubRebind.delegation(loader, forwarding));
	}

	// --- trailing captures of the target's arguments on the @At-driven kinds ---

	private static final String FUEL = "net/minecraft/world/level/block/entity/FuelValues";
	private static final String FUEL_VALUES = "L" + FUEL + ";";
	private static final String PROVIDER = "Lnet/minecraft/core/HolderLookup$Provider;";
	private static final String FLAGS = "Lnet/minecraft/world/flag/FeatureFlagSet;";
	private static final String BUILDER = "L" + FUEL + "$Builder;";
	private static final String STUB_BURN = "vanillaBurnTimes(" + PROVIDER + FLAGS + "I)" + FUEL_VALUES;
	private static final String BODY_BURN = "vanillaBurnTimes(" + BUILDER + "I)" + FUEL_VALUES;
	private static final String STATE = "Lnet/minecraft/world/level/block/state/BlockState;";
	private static final String POS = "Lnet/minecraft/core/BlockPos;";
	private static final String MODIFY_RETURN = "Lcom/llamalad7/mixinextras/injector/ModifyReturnValue;";
	private static final String WRAP_OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
	private static final String OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";
	private static final String MODIFY_VARIABLE = "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;";
	private static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";
	private static final String COERCE = "Lorg/spongepowered/asm/mixin/injection/Coerce;";
	private static final String NOT_NULL = "Lorg/jetbrains/annotations/NotNull;";
	private static final String CALLBACK_INFO_RETURNABLE = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;";

	/**
	 * torrential's fuel modifier captures all three of the stub's arguments after the value it modifies. Two of them
	 * go into a Builder and never reach the body, so on the body MixinExtras rejects the handler — it stays on the
	 * stub, where it binds, and both adapters and the verdict say so.
	 */
	@Test void aReturnModifierCapturingTheStubsArgumentsStaysOnTheStub() throws Exception {
		ClassNode fuel = merged(FUEL);
		ClassNode mixin = synthetic("sircow/torrential/mixin/FuelValuesMixin", FUEL, "torrential$modifyFuelValues",
				"(" + FUEL_VALUES + PROVIDER + FLAGS + "I)" + FUEL_VALUES, true, injector(MODIFY_RETURN, STUB_BURN, List.of(at("RETURN"))));
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC, "torrential.mixins.json");
		MethodNode handler = mixin.methods.getFirst();
		assertNull(MixinStubRebind.destination(mixin, handler, fuel));
		assertTrue(CompatibilityFindings.all().isEmpty(), "asking where it would go reports nothing");
		assertEquals(0, MixinStubRebind.adapt(mixin, name -> fuel));
		assertEquals(List.of(STUB_BURN), selectors(mixin, "torrential$modifyFuelValues"));
		// It binds on the stub and runs only where the stub is called (the merged server reaches it only through the
		// kernel's fuel bridge, KernelFabricFuel.throughVanillaReturnHooks).
		List<CompatibilityFinding> stays = CompatibilityFindings.all();
		assertEquals(1, stays.size(), stays.toString());
		assertEquals(CompatibilityFinding.Confidence.SUSPECTED, stays.getFirst().confidence());
		assertFalse(stays.getFirst().required());
		assertTrue(stays.getFirst().id().startsWith("mixin-stub-bound:torrential.mixins.json:"), stays.getFirst().id());
		assertTrue(stays.getFirst().detail().contains("torrential$modifyFuelValues stays on "
				+ "net.minecraft.world.level.block.entity.FuelValues." + STUB_BURN), stays.getFirst().detail());
		CompatibilityFindings.reset();
		System.setProperty(MixinStubRebind.STUB_FINDING_PROPERTY, "off");
		assertEquals(0, MixinStubRebind.adapt(mixin, name -> fuel));
		assertTrue(CompatibilityFindings.all().isEmpty(), "its switch drops the finding and moves nothing");
		System.clearProperty(MixinStubRebind.STUB_FINDING_PROPERTY);

		MethodNode stub = fuel.methods.stream().filter(m -> STUB_BURN.equals(m.name + m.desc)).findFirst().orElseThrow();
		MethodNode body = fuel.methods.stream().filter(m -> BODY_BURN.equals(m.name + m.desc)).findFirst().orElseThrow();
		assertFalse(MixinRetarget.handlerFits(handler, MixinFit.injectorOf(handler), fuel, stub, body), "R1 agrees");

		System.setProperty(MixinStubRebind.CAPTURES_PROPERTY, "off");
		assertTrue(MixinRetarget.handlerFits(handler, MixinFit.injectorOf(handler), fuel, stub, body), "the A/B switch: R1 as before");
		assertEquals(1, MixinStubRebind.adapt(mixin, name -> fuel), "the A/B switch: the move that made MixinExtras reject it");
		assertEquals(List.of(BODY_BURN), selectors(mixin, "torrential$modifyFuelValues"));
		System.clearProperty(MixinStubRebind.CAPTURES_PROPERTY);

		ClassNode plain = synthetic("sircow/torrential/mixin/FuelValuesMixin", FUEL, "modify",
				"(" + FUEL_VALUES + ")" + FUEL_VALUES, true, injector(MODIFY_RETURN, STUB_BURN, List.of(at("RETURN"))));
		assertEquals(1, MixinStubRebind.adapt(plain, name -> fuel), "no capture: the move it always made");
		assertEquals(List.of(BODY_BURN), selectors(plain, "modify"));
		assertTrue(CompatibilityFindings.all().isEmpty(), "a handler that moves is nothing to report");
	}

	/** puzzleslib's break-speed modifier captures the state, which the stub passes through first: it still moves. */
	@Test void aCaptureTheStubPassesThroughInPlaceStillMoves() throws Exception {
		ClassNode player = merged("net/minecraft/world/entity/player/Player");
		ClassNode mixin = synthetic("fuzs/puzzleslib/fabric/mixin/PlayerFabricMixin", "net/minecraft/world/entity/player/Player",
				"getDestroySpeed", "(F" + STATE + ")F", false, injector(MODIFY_RETURN, "getDestroySpeed", List.of(at("TAIL"))));
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
		assertEquals(1, MixinStubRebind.adapt(mixin, name -> player));
		assertEquals(List.of("getDestroySpeed(" + STATE + POS + ")F"), selectors(mixin, "getDestroySpeed"));

		ClassNode wrongPrefix = synthetic("fuzs/puzzleslib/fabric/mixin/PlayerFabricMixin", "net/minecraft/world/entity/player/Player",
				"getDestroySpeed", "(F" + POS + ")F", false, injector(MODIFY_RETURN, "getDestroySpeed", List.of(at("TAIL"))));
		assertEquals(0, MixinStubRebind.adapt(wrongPrefix, name -> player), "not a prefix of the stub's arguments");
	}

	/** A wrap whose trailing capture is an argument the stub consumes stays; the same wrap without it moves. */
	@Test void aWrapCapturingAnArgumentTheStubConsumesStays() throws Exception {
		ClassNode fuel = merged(FUEL);
		String add = "L" + FUEL + "$Builder;add(Lnet/minecraft/world/level/ItemLike;I)" + BUILDER;
		String wrap = "(" + BUILDER + "Lnet/minecraft/world/level/ItemLike;I" + OPERATION;
		ClassNode capturing = synthetic("com/example/FuelWrap", FUEL, "wrapAdd", wrap + PROVIDER + ")" + BUILDER, true,
				injector(WRAP_OPERATION, STUB_BURN, List.of(at("INVOKE", "target", add))));
		MixinStubRebind.noteEcosystem(capturing.name, Ecosystem.FABRIC);
		assertEquals(0, MixinStubRebind.adapt(capturing, name -> fuel));
		ClassNode plain = synthetic("com/example/FuelWrap", FUEL, "wrapAdd", wrap + ")" + BUILDER, true,
				injector(WRAP_OPERATION, STUB_BURN, List.of(at("INVOKE", "target", add))));
		assertEquals(1, MixinStubRebind.adapt(plain, name -> fuel));
		assertEquals(List.of(BODY_BURN), selectors(plain, "wrapAdd"));
	}

	/**
	 * Only MixinExtras sugar ends a handler's call part. A {@code @Coerce} receiver is the call's own, and the invisible
	 * {@code @NotNull} Kotlin puts on every handler parameter is nothing at all; read as the boundary, or as a reason to
	 * refuse, either left the injector on the stub, where its anchor is missing. R1 reads the same rule.
	 */
	@Test void aParameterAnnotationThatIsNotSugarDoesNotKeepTheInjectorOnTheStub() throws Exception {
		ClassNode fuel = merged(FUEL);
		MethodNode stub = fuel.methods.stream().filter(m -> STUB_BURN.equals(m.name + m.desc)).findFirst().orElseThrow();
		MethodNode body = fuel.methods.stream().filter(m -> BODY_BURN.equals(m.name + m.desc)).findFirst().orElseThrow();
		String add = "L" + FUEL + "$Builder;add(Lnet/minecraft/world/level/ItemLike;I)" + BUILDER;
		String wrap = "(" + BUILDER + "Lnet/minecraft/world/level/ItemLike;I" + OPERATION + ")" + BUILDER;
		for (String annotation : List.of(COERCE, NOT_NULL)) {
			ClassNode mixin = synthetic("com/example/FuelWrap", FUEL, "wrapAdd", wrap, true,
					injector(WRAP_OPERATION, STUB_BURN, List.of(at("INVOKE", "target", add))));
			MethodNode handler = annotate(mixin, annotation);
			MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
			assertTrue(MixinRetarget.handlerFits(handler, MixinFit.injectorOf(handler), fuel, stub, body), annotation + ": R1 agrees");
			assertEquals(1, MixinStubRebind.adapt(mixin, name -> fuel), annotation);
			assertEquals(List.of(BODY_BURN), selectors(mixin, "wrapAdd"), annotation);
		}

		ClassNode player = merged("net/minecraft/world/entity/player/Player");
		ClassNode inject = synthetic("com/example/BreakSpeed", "net/minecraft/world/entity/player/Player", "onSpeed",
				"(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;)V", false,
				injector(INJECT, "getDestroySpeed", List.of(at("RETURN"))));
		annotate(inject, NOT_NULL);
		MixinStubRebind.noteEcosystem(inject.name, Ecosystem.FABRIC);
		assertEquals(1, MixinStubRebind.adapt(inject, name -> player), "an @Inject whose callback Kotlin marked @NotNull");
		assertEquals(List.of("getDestroySpeed(" + STATE + POS + ")F"), selectors(inject, "onSpeed"));

		System.setProperty(MixinStubRebind.SUGAR_BOUNDARY_PROPERTY, "off");
		for (String annotation : List.of(COERCE, NOT_NULL)) {
			ClassNode mixin = synthetic("com/example/FuelWrap", FUEL, "wrapAdd", wrap, true,
					injector(WRAP_OPERATION, STUB_BURN, List.of(at("INVOKE", "target", add))));
			MethodNode handler = annotate(mixin, annotation);
			assertFalse(MixinRetarget.handlerFits(handler, MixinFit.injectorOf(handler), fuel, stub, body), annotation + ": R1 agrees");
			assertEquals(0, MixinStubRebind.adapt(mixin, name -> fuel), annotation + ": switched off, it stays on the stub again");
		}
		ClassNode offInject = synthetic("com/example/BreakSpeed", "net/minecraft/world/entity/player/Player", "onSpeed",
				"(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;)V", false,
				injector(INJECT, "getDestroySpeed", List.of(at("RETURN"))));
		annotate(offInject, NOT_NULL);
		assertEquals(0, MixinStubRebind.adapt(offInject, name -> player), "switched off, the @Inject stays too");
	}

	/** Marks the only handler's receiver {@code @Coerce} (visible), or every parameter {@code @NotNull} (invisible). */
	@SuppressWarnings("unchecked")
	private static MethodNode annotate(ClassNode mixin, String annotation) {
		MethodNode handler = mixin.methods.getFirst();
		int count = Type.getArgumentTypes(handler.desc).length;
		List<AnnotationNode>[] parameters = new List[count];
		for (int i = 0; i < count; i++) {
			if (i == 0 || annotation.equals(NOT_NULL)) parameters[i] = new java.util.ArrayList<>(List.of(new AnnotationNode(annotation)));
		}
		if (annotation.equals(COERCE)) handler.visibleParameterAnnotations = parameters;
		else handler.invisibleParameterAnnotations = parameters;
		return handler;
	}

	/** The injector's own part, per kind: the value, or the receiver and arguments of the access, or declined. */
	@Test void theContractsOwnSizeIsReadFromTheAccessOrDeclined() {
		MethodNode body = new MethodNode(Opcodes.ACC_STATIC, "m", "()V", null, null);
		body.instructions.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETFIELD, "p/O", "f", "I"));
		body.instructions.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETSTATIC, "p/O", "s", "I"));
		body.instructions.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.PUTFIELD, "p/O", "w", "I"));
		body.instructions.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.PUTSTATIC, "p/O", "t", "I"));
		body.instructions.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETFIELD, "p/O", "both", "I"));
		body.instructions.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.PUTFIELD, "p/O", "both", "I"));
		body.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "p/O", "st", "(IJ)V", false));
		body.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "p/O", "vi", "(I)V", false));
		String redirect = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
		Type[] many = Type.getArgumentTypes("(IIIIIII)V");
		assertEquals(1, MixinStubRebind.intrinsicArity(injector(redirect, "m", at("FIELD", "target", "Lp/O;f:I")), many, 7, body));
		assertEquals(0, MixinStubRebind.intrinsicArity(injector(redirect, "m", at("FIELD", "target", "Lp/O;s:I")), many, 7, body));
		assertEquals(2, MixinStubRebind.intrinsicArity(injector(redirect, "m", at("FIELD", "target", "Lp/O;w:I")), many, 7, body));
		assertEquals(1, MixinStubRebind.intrinsicArity(injector(redirect, "m", at("FIELD", "target", "Lp/O;t:I")), many, 7, body));
		assertEquals(-1, MixinStubRebind.intrinsicArity(injector(redirect, "m", at("FIELD", "target", "Lp/O;both:I")), many, 7, body),
				"a read and a write: no one shape");
		assertEquals(2, MixinStubRebind.intrinsicArity(injector(redirect, "m", at("INVOKE", "target", "Lp/O;st(IJ)V")), many, 7, body));
		assertEquals(2, MixinStubRebind.intrinsicArity(injector(redirect, "m", at("INVOKE", "target", "Lp/O;vi(I)V")), many, 7, body));
		assertEquals(-1, MixinStubRebind.intrinsicArity(injector(redirect, "m", at("INVOKE", "target", "Lp/O;gone()V")), many, 7, body));
		assertEquals(3, MixinStubRebind.intrinsicArity(injector(redirect, "m", at("NEW", "target", "(IJI)Lp/T;")), many, 7, body));
		assertEquals(-1, MixinStubRebind.intrinsicArity(injector(redirect, "m", at("NEW", "target", "Lp/T;")), many, 7, body));
		assertEquals(1, MixinStubRebind.intrinsicArity(injector(MODIFY_RETURN, "m", at("RETURN")), many, 7, body));
		assertEquals(-1, MixinStubRebind.intrinsicArity(injector(WRAP_OPERATION, "m", at("INVOKE", "target", "Lp/O;vi(I)V")), many, 7, body),
				"a wrap whose third parameter is not the Operation");
		Type[] wrapped = Type.getArgumentTypes("(Lp/O;I" + OPERATION + "J)V");
		assertEquals(3, MixinStubRebind.intrinsicArity(injector(WRAP_OPERATION, "m", at("INVOKE", "target", "Lp/O;vi(I)V")), wrapped, 4, body));
	}

	// --- @ModifyVariable by name ---

	/** torrential's Conduit Power bonus: `speed` is only in the body, stored first right after the tool's speed. */
	@Test void aModifyVariableByNameMovesToTheBodyThatHasTheLocal() throws Exception {
		ClassNode player = merged("net/minecraft/world/entity/player/Player");
		ClassNode mixin = conduit("(F" + STATE + ")F", "speed", 0);
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
		assertEquals("getDestroySpeed", MixinStubRebind.destination(mixin, mixin.methods.getFirst(), player).name);
		assertEquals(1, MixinStubRebind.adapt(mixin, name -> player));
		assertEquals(List.of("getDestroySpeed(" + STATE + POS + ")F"), selectors(mixin, "torrential$applyConduitModifier"));
		assertEquals(0, MixinStubRebind.adapt(mixin, name -> player), "a second pass changes nothing");

		ClassNode noTable = new ClassNode();
		try (ZipFile zip = new ZipFile(MERGED.toFile())) {
			new ClassReader(zip.getInputStream(zip.getEntry("net/minecraft/world/entity/player/Player.class")).readAllBytes())
					.accept(noTable, ClassReader.SKIP_DEBUG);
		}
		ClassNode again = conduit("(F" + STATE + ")F", "speed", 0);
		assertNull(MixinStubRebind.destination(again, again.methods.getFirst(), noTable),
				"no local variable table, no proof (MixinFit re-reads with it)");
	}

	@Test void aModifyVariableIsLeftWhereNothingProvesTheLocal() throws Exception {
		String[] why = { "by ordinal, not by name", "a name the body does not have", "the name in another type",
				"the name in two slots", "a capture that is not the stub's first argument", "an ordinal past the body's stores",
				"the switch", "a NeoForge mod's mixin" };
		for (int mode = 0; mode < why.length; mode++) {
			ClassNode player = merged("net/minecraft/world/entity/player/Player");
			ClassNode mixin = switch (mode) {
				case 1 -> conduit("(F" + STATE + ")F", "velocity", 0);
				case 2 -> conduit("(I" + STATE + ")I", "speed", 0);
				case 4 -> conduit("(F" + POS + ")F", "speed", 0);
				case 5 -> conduit("(F" + STATE + ")F", "speed", 40);
				default -> conduit("(F" + STATE + ")F", "speed", 0);
			};
			AnnotationNode injector = MixinFit.injectorOf(mixin.methods.getFirst());
			if (mode == 0) {
				injector.values.set(injector.values.indexOf("name"), "ordinal");
				injector.values.set(injector.values.indexOf("ordinal") + 1, 0);
			}
			if (mode == 3) {
				MethodNode body = player.methods.stream().filter(m -> m.name.equals("getDestroySpeed") && m.desc.equals("(" + STATE + POS + ")F"))
						.findFirst().orElseThrow();
				org.objectweb.asm.tree.LocalVariableNode speed = body.localVariables.stream().filter(l -> l.name.equals("speed")).findFirst().orElseThrow();
				body.localVariables.add(new org.objectweb.asm.tree.LocalVariableNode("speed", "F", null, speed.start, speed.end, 9));
			}
			if (mode == 6) System.setProperty(MixinStubRebind.MODIFY_VARIABLE_PROPERTY, "off");
			MixinStubRebind.noteEcosystem(mixin.name, mode == 7 ? Ecosystem.NEOFORGE : Ecosystem.FABRIC);
			assertEquals(0, MixinStubRebind.adapt(mixin, name -> player), why[mode]);
			assertEquals(List.of("getDestroySpeed"), selectors(mixin, "torrential$applyConduitModifier"), why[mode]);
			System.clearProperty(MixinStubRebind.MODIFY_VARIABLE_PROPERTY);
		}
	}

	/**
	 * An allow bounds a @ModifyVariable by what its name can match in the body — torrential's first store of `speed` is
	 * one, every store of it as many as the body makes (eight where the merged body posts one break-speed event, nine
	 * where it keeps both ecosystems') — and an INVOKE_STRING point by every call of its member: they still move within it.
	 */
	@Test void anAllowIsCountedForLocalAndStringPointsToo() throws Exception {
		ClassNode player = merged("net/minecraft/world/entity/player/Player");
		ClassNode first = conduit("(F" + STATE + ")F", "speed", 0);
		MixinFit.injectorOf(first.methods.getFirst()).values.addAll(List.of("allow", 1));
		MixinStubRebind.noteEcosystem(first.name, Ecosystem.FABRIC);
		assertEquals(1, MixinStubRebind.adapt(first, name -> player), "the first store of speed");

		// Every store of speed, counted off the body the point is read in: one fewer than that is too few, that many is enough.
		MethodNode host = player.methods.stream().filter(m -> m.name.equals("getDestroySpeed") && m.desc.equals("(" + STATE + POS + ")F"))
				.findFirst().orElseThrow();
		java.util.Set<Integer> named = new java.util.HashSet<>();
		for (org.objectweb.asm.tree.LocalVariableNode local : host.localVariables) if (local.name.equals("speed")) named.add(local.index);
		int stores = 0;
		for (var instruction : host.instructions)
			if (instruction instanceof org.objectweb.asm.tree.VarInsnNode store && store.getOpcode() == Opcodes.FSTORE && named.contains(store.var)) stores++;
		assertTrue(stores > 1, "premise: speed is stored more than once");
		ClassNode every = conduit("(F" + STATE + ")F", "speed", 0);
		AnnotationNode variable = MixinFit.injectorOf(every.methods.getFirst());
		variable.values.set(variable.values.indexOf("at") + 1, at("STORE"));
		variable.values.addAll(List.of("allow", stores - 1));
		assertEquals(0, MixinStubRebind.adapt(every, name -> player), "every store of speed: " + stores);
		variable.values.set(variable.values.indexOf("allow") + 1, stores);
		assertEquals(1, MixinStubRebind.adapt(every, name -> player), "within " + stores);

		ClassNode string = synthetic("com/example/PlayerStringMixin", "net/minecraft/world/entity/player/Player", "onAttribute",
				"(" + CALLBACK_INFO_RETURNABLE + ")V", false, injector(INJECT, "getDestroySpeed", List.of(at("INVOKE_STRING", "target",
						"Lnet/minecraft/world/entity/player/Player;getAttributeValue(Lnet/minecraft/core/Holder;)D"))));
		AnnotationNode inject = MixinFit.injectorOf(string.methods.getFirst());
		inject.values.addAll(List.of("allow", 1));
		MixinStubRebind.noteEcosystem(string.name, Ecosystem.FABRIC);
		assertEquals(0, MixinStubRebind.adapt(string, name -> player), "two calls of it in the body");
		inject.values.set(inject.values.indexOf("allow") + 1, 2);
		assertEquals(1, MixinStubRebind.adapt(string, name -> player), "within two");
	}

	// --- a captured stub argument the handler never reads; a @WrapMethod on a stub ---

	private static final String FLUID = "net/minecraft/world/entity/EntityFluidInteraction";
	private static final String ENTITY = "Lnet/minecraft/world/entity/Entity;";
	private static final String TRACKER = "L" + FLUID + "$Tracker;";
	private static final String FLUID_STATE = "Lnet/minecraft/world/level/material/FluidState;";
	private static final String CALLBACK_INFO = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";
	private static final String UPDATE_BODY = "update(" + ENTITY + "Ljava/util/function/Predicate;)V";
	private static final String ACCUMULATE = TRACKER + "accumulateCurrent(Lnet/minecraft/world/phys/Vec3;)V";
	private static final String WRAP_METHOD = "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;";
	private static final String LOCAL = "Lcom/llamalad7/mixinextras/sugar/Local;";

	/**
	 * An {@code @Inject} written for vanilla's {@code EntityFluidInteraction.update(Entity, boolean)} — the shape of
	 * subtle-effects' fluid-height hook: it captures both arguments and two locals by name, anchored on
	 * {@code accumulateCurrent}. On NeoForge's base that signature is a stub wrapping the flag in the {@code Predicate}
	 * the body takes, so the flag never reaches the body as itself. The handler never loads it, so nothing it does
	 * depends on it: it moves to the body with the body's arguments, handed its type's zero for the flag. One that
	 * loads the flag stays where it was.
	 */
	@Test void anInjectCapturingAStubArgumentItNeverReadsMovesWithTheBody() throws Exception {
		ClassNode fluid = merged(FLUID);
		MethodNode stub = fluid.methods.stream().filter(m -> m.name.equals("update") && m.desc.equals("(" + ENTITY + "Z)V")).findFirst().orElseThrow();
		MixinStubRebind.Delegation delegation = MixinStubRebind.delegation(fluid, stub);
		assertNotNull(delegation, "premise: the staged update(Entity, boolean) forwards");
		assertEquals(UPDATE_BODY, delegation.delegate().name + delegation.delegate().desc);
		assertEquals(-1, delegation.positions()[1], "premise: the flag does not reach the body as itself");

		ClassNode mixin = fluidPairMixin(false);
		MethodNode handler = mixin.methods.getFirst();
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
		MethodNode destination = MixinStubRebind.destination(mixin, handler, fluid);
		assertNotNull(destination, "the flag is never read: nothing keeps the handler on the stub");
		assertEquals(UPDATE_BODY, destination.name + destination.desc);
		assertEquals(1, MixinStubRebind.adapt(mixin, name -> fluid));
		assertEquals(List.of(UPDATE_BODY), selectors(mixin, "updateFluidPairHeight"));
		MethodNode outer = mixin.methods.stream().filter(m -> m.name.equals("updateFluidPairHeight")).findFirst().orElseThrow();
		assertEquals("(" + ENTITY + "Ljava/util/function/Predicate;" + CALLBACK_INFO + FLUID_STATE + TRACKER + ")V", outer.desc);
		assertNotNull(MixinStubRebind.sugar(outer, 3, LOCAL), "the @Local fluidState moved with its parameter");
		assertNotNull(MixinStubRebind.sugar(outer, 4, LOCAL), "the @Local tracker moved with its parameter");
		// this, the entity, the flag's zero, the callback and the two locals, in the handler's order.
		List<Integer> opcodes = new java.util.ArrayList<>();
		for (var insn : outer.instructions) if (insn.getOpcode() >= 0) opcodes.add(insn.getOpcode());
		assertEquals(List.of(Opcodes.ALOAD, Opcodes.ALOAD, Opcodes.ICONST_0, Opcodes.ALOAD, Opcodes.ALOAD, Opcodes.ALOAD,
				Opcodes.INVOKESPECIAL, Opcodes.RETURN), opcodes);
		new Analyzer<>(new BasicVerifier()).analyze(mixin.name, outer);
		assertEquals(0, MixinStubRebind.adapt(mixin, name -> fluid), "a second pass changes nothing");

		ClassNode reads = fluidPairMixin(true);
		MixinStubRebind.noteEcosystem(reads.name, Ecosystem.FABRIC);
		assertNull(MixinStubRebind.destination(reads, reads.methods.getFirst(), fluid), "a handler that loads the flag");
		assertEquals(0, MixinStubRebind.adapt(reads, name -> fluid));

		System.setProperty(MixinStubRebind.UNREAD_ARGS_PROPERTY, "off");
		ClassNode off = fluidPairMixin(false);
		MixinStubRebind.noteEcosystem(off.name, Ecosystem.FABRIC);
		assertEquals(0, MixinStubRebind.adapt(off, name -> fluid), "the switch keeps it on the stub, as before");
	}

	/** The fluid-height hook's shape; {@code readsFlag}: its body also loads the captured flag. */
	private static ClassNode fluidPairMixin(boolean readsFlag) {
		ClassNode mixin = synthetic("com/example/FluidPairHeightMixin", FLUID, "updateFluidPairHeight",
				"(" + ENTITY + "Z" + CALLBACK_INFO + FLUID_STATE + TRACKER + ")V", false,
				injector(INJECT, "update", List.of(at("INVOKE", "target", ACCUMULATE))));
		MethodNode handler = mixin.methods.getFirst();
		@SuppressWarnings("unchecked")
		List<AnnotationNode>[] parameters = new List[5];
		parameters[3] = new java.util.ArrayList<>(List.of(named(LOCAL, "fluidState")));
		parameters[4] = new java.util.ArrayList<>(List.of(named(LOCAL, "tracker")));
		handler.invisibleParameterAnnotations = parameters;
		if (readsFlag) {
			handler.instructions.add(new VarInsnNode(Opcodes.ILOAD, 2));
			handler.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.POP));
		}
		handler.instructions.add(new VarInsnNode(Opcodes.ALOAD, 4));
		handler.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.POP));
		handler.instructions.add(new VarInsnNode(Opcodes.ALOAD, 5));
		handler.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.POP));
		handler.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
		handler.maxLocals = 6;
		handler.maxStack = 1;
		return mixin;
	}

	private static AnnotationNode named(String desc, String name) {
		AnnotationNode annotation = new AnnotationNode(desc);
		annotation.values = new java.util.ArrayList<>(List.of("name", new java.util.ArrayList<>(List.of(name))));
		return annotation;
	}

	private static final String GENERATOR = "net/minecraft/client/resources/model/cuboid/ItemModelGenerator";
	private static final String SIDE_FACES = "(Lnet/minecraft/client/resources/model/geometry/QuadCollection$Builder;"
			+ "Lnet/minecraft/client/resources/model/ModelBaker$Interner;Lnet/minecraft/client/renderer/block/dispatch/ModelState;"
			+ "Lnet/minecraft/client/resources/model/geometry/BakedQuad$MaterialInfo;";
	private static final String FACE_DATA = "Lnet/neoforged/neoforge/client/model/ExtraFaceData;";
	private static final String SIDE_FACES_BODY = "bakeSideFaces" + SIDE_FACES + FACE_DATA + ")V";
	private static final String SODIUM_GENERATOR_MIXIN = "net/caffeinemc/mods/sodium/mixin/features/render/model/ItemModelGeneratorMixin";

	/**
	 * Sodium's {@code @WrapMethod} on vanilla's {@code ItemModelGenerator.bakeSideFaces}, written against the one method of
	 * that name. Mixin binds the name to NeoForge's four-argument stub, which nothing calls: NeoForge's
	 * {@code bakeExtrudedSprite} calls the five-argument body. The wrap moves there: the outer takes the body's arguments
	 * and its {@code Operation}, and hands the handler vanilla's four with an {@code Operation} that puts back the
	 * {@code ExtraFaceData} it was called with. Sodium's handler never calls its original — it replaces the method — so
	 * the outer first checks that the call passed what the stub passes, {@code ExtraFaceData.DEFAULT}; a call with
	 * other face data is NeoForge's own and runs the body as it is.
	 */
	@Test void sodiumsSideFaceWrapMovesToTheBodyTheGameCalls() throws Exception {
		ClassNode generator = merged(GENERATOR);
		ClassNode mixin = fromJar(POPULAR.resolve("sodium-fabric-0.9.2+mc26.2.jar"), SODIUM_GENERATOR_MIXIN);
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
		MethodNode handler = mixin.methods.stream().filter(m -> m.name.equals("improvedBakeSideFaces")).findFirst().orElseThrow();
		MethodNode destination = MixinStubRebind.destination(mixin, handler, generator);
		assertNotNull(destination, "a @WrapMethod on a pure stub moves to its body");
		assertEquals(SIDE_FACES_BODY, destination.name + destination.desc);
		assertEquals(1, MixinStubRebind.adapt(mixin, name -> generator));
		assertEquals(List.of(SIDE_FACES_BODY), selectors(mixin, "improvedBakeSideFaces"));
		MethodNode outer = mixin.methods.stream().filter(m -> m.name.equals("improvedBakeSideFaces")).findFirst().orElseThrow();
		assertEquals(SIDE_FACES + FACE_DATA + OPERATION + ")V", outer.desc);
		assertEquals(WRAP_METHOD, MixinFit.injectorOf(outer).desc);
		MethodNode inner = mixin.methods.stream().filter(m -> m.name.equals(MixinHandlerShim.asideName(mixin.name,
				"improvedBakeSideFaces", MixinHandlerShim.INNER_SUFFIX))).findFirst().orElseThrow();
		assertNull(MixinFit.injectorOf(inner), "the handler's own body is a plain method now");
		assertEquals(handler.desc, inner.desc, "and keeps the signature it was written with");
		assertTrue(calls(outer, "java/util/Objects", "equals"), "a replacing handler runs only for calls that pass the stub's constant");
		assertTrue(Arrays.stream(outer.instructions.toArray()).anyMatch(i -> i instanceof org.objectweb.asm.tree.FieldInsnNode f
				&& f.name.equals("DEFAULT") && f.desc.equals(FACE_DATA)), "compared against the stub's own constant");
		assertTrue(calls(outer, "net/forbric/kernel/runtime/KernelWrapOperations", "reordered"));
		new Analyzer<>(new BasicVerifier()).analyze(mixin.name, outer);
		assertEquals(0, MixinStubRebind.adapt(mixin, name -> generator), "a second pass changes nothing");

		System.setProperty(MixinStubRebind.WRAP_METHOD_PROPERTY, "off");
		ClassNode off = fromJar(POPULAR.resolve("sodium-fabric-0.9.2+mc26.2.jar"), SODIUM_GENERATOR_MIXIN);
		MixinStubRebind.noteEcosystem(off.name, Ecosystem.FABRIC);
		assertEquals(0, MixinStubRebind.adapt(off, name -> generator), "the switch leaves it on the stub");
		System.clearProperty(MixinStubRebind.WRAP_METHOD_PROPERTY);

		MixinStubRebind.forget();
		ClassNode neo = fromJar(POPULAR.resolve("sodium-fabric-0.9.2+mc26.2.jar"), SODIUM_GENERATOR_MIXIN);
		MixinStubRebind.noteEcosystem(neo.name, Ecosystem.NEOFORGE);
		assertEquals(0, MixinStubRebind.adapt(neo, name -> generator), "the row is neo=stub: a NeoForge mod's stays");
	}

	/** MixinFit asks the rebind: Sodium's wrap reads FIT where it moves, and PARTIAL (it never runs) where it stays. */
	@Test void sodiumsWrapVerdictFollowsTheRebind() throws Exception {
		Path jar = POPULAR.resolve("sodium-fabric-0.9.2+mc26.2.jar");
		TestFixtures.require(Fixture.THIRD_PARTY, Files.isRegularFile(jar), jar + " absent");
		byte[] mixin;
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			mixin = zip.getInputStream(zip.getEntry(SODIUM_GENERATOR_MIXIN + ".class")).readAllBytes();
		}
		TestFixtures.requireFile(Fixture.STAGED, MERGED, "actual game required");
		byte[] generator;
		try (ZipFile zip = new ZipFile(MERGED.toFile())) {
			generator = zip.getInputStream(zip.getEntry(GENERATOR + ".class")).readAllBytes();
		}
		java.util.function.Function<String, byte[]> resolver = name -> name.equals(GENERATOR + ".class") ? generator : null;
		MixinStubRebind.noteEcosystem(SODIUM_GENERATOR_MIXIN, Ecosystem.FABRIC);
		MixinFit.Result fit = MixinFit.evaluate(mixin, resolver);
		assertEquals(MixinFit.Verdict.FIT, fit.verdict(), fit.toString());
		System.setProperty(MixinStubRebind.WRAP_METHOD_PROPERTY, "off");
		MixinFit.Result off = MixinFit.evaluate(mixin, resolver);
		assertEquals(MixinFit.Verdict.PARTIAL, off.verdict(), off.toString());
	}

	/**
	 * Iris' two wraps on carrier stubs both call their original: the weather toggle on {@code WeatherEffectRenderer.render}
	 * (NeoForge's caller passes a {@code LevelRenderState} the stub passes as {@code null}) and the glyph render type on
	 * {@code GlyphRenderTypes.select}. A wrap that hands the call on passes the carrier's argument through with it, so it
	 * moves without a guard, as an {@code @Inject} moves: it then runs for every call of the body.
	 */
	@Test void irisWrapsThatCallTheirOriginalMoveUnguarded() throws Exception {
		Path jar = POPULAR.resolve("iris-fabric-1.11.4+mc26.2.jar");
		ClassNode weather = merged("net/minecraft/client/renderer/WeatherEffectRenderer");
		ClassNode weatherMixin = fromJar(jar, "net/irisshaders/iris/mixin/MixinWeatherRenderer");
		MixinStubRebind.noteEcosystem(weatherMixin.name, Ecosystem.FABRIC);
		assertEquals(1, MixinStubRebind.adapt(weatherMixin, name -> weather), "the render wrap; the particle one is on no stub");
		assertEquals(List.of("render(Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/client/renderer/state/level/WeatherRenderState;"
				+ "Lnet/minecraft/client/renderer/state/level/LevelRenderState;)V"), selectors(weatherMixin, "iris$disableWeather"));
		MethodNode weatherOuter = weatherMixin.methods.stream().filter(m -> m.name.equals("iris$disableWeather")).findFirst().orElseThrow();
		assertFalse(calls(weatherOuter, "java/util/Objects", "equals"), "a wrap that calls its original is not guarded");
		new Analyzer<>(new BasicVerifier()).analyze(weatherMixin.name, weatherOuter);

		ClassNode glyphs = merged("net/minecraft/client/gui/font/GlyphRenderTypes");
		ClassNode glyphMixin = fromJar(jar, "net/irisshaders/iris/mixin/entity_render_context/MixinGlyphRenderType");
		MixinStubRebind.noteEcosystem(glyphMixin.name, Ecosystem.FABRIC);
		assertEquals(1, MixinStubRebind.adapt(glyphMixin, name -> glyphs));
		assertEquals(List.of("select(Lnet/minecraft/client/gui/Font$DisplayMode;Z)Lnet/minecraft/client/renderer/rendertype/RenderType;"),
				selectors(glyphMixin, "iris$select"));
		MethodNode glyphOuter = glyphMixin.methods.stream().filter(m -> m.name.equals("iris$select")).findFirst().orElseThrow();
		assertEquals("(Lnet/minecraft/client/gui/Font$DisplayMode;Z" + OPERATION + ")Lnet/minecraft/client/renderer/rendertype/RenderType;",
				glyphOuter.desc);
		new Analyzer<>(new BasicVerifier()).analyze(glyphMixin.name, glyphOuter);
	}

	/**
	 * What keeps a {@code @WrapMethod} on its stub: a stub that works an argument out (the flag's {@code Predicate}), a
	 * handler with sugar other than {@code @Share}, and a replacing handler where the stub passes a constant that cannot
	 * be compared (Language's no-op lambda) — the body could not tell a carrier's own call from vanilla's. The same wrap
	 * calling its original moves.
	 */
	@Test void aWrapMethodMovesOnlyWhereTheCallItStandsForIsKnown() throws Exception {
		ClassNode fluid = merged(FLUID);
		ClassNode computed = wrapMethod("com/example/FluidWrap", FLUID, "update", "(" + ENTITY + "Z" + OPERATION + ")V", false, true);
		MixinStubRebind.noteEcosystem(computed.name, Ecosystem.FABRIC);
		assertEquals(0, MixinStubRebind.adapt(computed, name -> fluid), "a computed stub");

		ClassNode language = merged("net/minecraft/locale/Language");
		String load = "(Ljava/io/InputStream;Ljava/util/function/BiConsumer;" + OPERATION + ")V";
		ClassNode replacing = wrapMethod("com/example/LanguageWrap", "net/minecraft/locale/Language", "loadFromJson", load, true, false);
		MixinStubRebind.noteEcosystem(replacing.name, Ecosystem.FABRIC);
		assertEquals(0, MixinStubRebind.adapt(replacing, name -> language), "a replacing wrap where the stub passes a lambda");
		ClassNode passing = wrapMethod("com/example/LanguageWrap", "net/minecraft/locale/Language", "loadFromJson", load, true, true);
		MixinStubRebind.noteEcosystem(passing.name, Ecosystem.FABRIC);
		assertEquals(1, MixinStubRebind.adapt(passing, name -> language), "the same wrap calling its original");
		assertEquals(List.of("loadFromJson(Ljava/io/InputStream;Ljava/util/function/BiConsumer;Ljava/util/function/BiConsumer;)V"),
				selectors(passing, "wrap"));

		ClassNode local = wrapMethod("com/example/LanguageWrap", "net/minecraft/locale/Language", "loadFromJson",
				"(Ljava/io/InputStream;Ljava/util/function/BiConsumer;" + OPERATION + "Ljava/lang/String;)V", true, true);
		@SuppressWarnings("unchecked")
		List<AnnotationNode>[] parameters = new List[4];
		parameters[3] = new java.util.ArrayList<>(List.of(named(LOCAL, "string")));
		local.methods.getFirst().invisibleParameterAnnotations = parameters;
		MixinStubRebind.noteEcosystem(local.name, Ecosystem.FABRIC);
		assertEquals(0, MixinStubRebind.adapt(local, name -> language), "a @Local on a @WrapMethod");
	}

	/** A {@code @WrapMethod} handler; {@code callsOriginal}: its body loads its {@code Operation} (and returns). */
	private static ClassNode wrapMethod(String name, String target, String selector, String desc, boolean isStatic, boolean callsOriginal) {
		AnnotationNode injector = new AnnotationNode(WRAP_METHOD);
		injector.values = new java.util.ArrayList<>(List.of("method", new java.util.ArrayList<>(List.of(selector))));
		ClassNode mixin = synthetic(name, target, "wrap", desc, isStatic, injector);
		MethodNode handler = mixin.methods.getFirst();
		Type[] params = Type.getArgumentTypes(desc);
		int slot = isStatic ? 0 : 1, operation = -1;
		for (Type param : params) {
			if (param.getDescriptor().equals(OPERATION)) operation = slot;
			slot += param.getSize();
		}
		if (callsOriginal) {
			handler.instructions.add(new VarInsnNode(Opcodes.ALOAD, operation));
			handler.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.POP));
		}
		handler.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
		handler.maxLocals = slot;
		handler.maxStack = 1;
		return mixin;
	}

	private static boolean calls(MethodNode method, String owner, String name) {
		return Arrays.stream(method.instructions.toArray()).anyMatch(i -> i instanceof MethodInsnNode call
				&& call.owner.equals(owner) && call.name.equals(name));
	}

	private static final String CLIENT_LANGUAGE = "net/minecraft/client/resources/language/ClientLanguage";
	private static final String APPEND_STUB = "(Ljava/lang/String;Ljava/util/List;Ljava/util/Map;)V";
	private static final String APPEND_BODY = "(Ljava/lang/String;Ljava/util/List;Ljava/util/Map;Ljava/util/Map;)V";
	private static final String LOAD_SHORT = "(Ljava/io/InputStream;Ljava/util/function/BiConsumer;)V";
	private static final String LOAD_WIDE = "(Ljava/io/InputStream;Ljava/util/function/BiConsumer;Ljava/util/function/BiConsumer;)V";

	/**
	 * A Fabric {@code @Redirect} on a carrier stub ({@code ClientLanguage.appendFrom(3) -> appendFrom(4)}) whose
	 * {@code @At(INVOKE)} targets a widened static call ({@code Language.loadFromJson(2) -> loadFromJson(3)}) where the
	 * short form is itself a constant-appending stub and the handler calls the short form directly: the redirect moves
	 * onto {@code appendFrom(4)}, widens onto {@code loadFromJson(3)}, keeps its trailing {@code String} capture, and
	 * rewrites the aside handler to forward the appended consumer into both short-form calls.
	 */
	@Test void aRedirectOfAWidenedStaticCallInsideAStubsDelegateMovesAndForwardsAppendedArguments() throws Exception {
		ClassNode clientLanguage = syntheticClientLanguage();
		ClassNode language = syntheticLanguage();
		java.util.function.Function<String, ClassNode> targets = name -> name.equals(CLIENT_LANGUAGE) ? clientLanguage
				: name.equals(LANGUAGE) ? language : null;
		byte[] clBytes = classBytes(clientLanguage), langBytes = classBytes(language);
		java.util.function.Function<String, byte[]> resolver = name -> name.equals(CLIENT_LANGUAGE + ".class") ? clBytes
				: name.equals(LANGUAGE + ".class") ? langBytes : null;

		ClassNode mixin = syntheticWidenedRedirectMixin();
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);
		MethodNode handler = mixin.methods.getFirst();
		MethodNode destination = MixinStubRebind.destination(mixin, handler, clientLanguage, targets);
		assertNotNull(destination, "stub-bound @Redirect on a widened constant-appending static call moves to the delegate");
		assertEquals("appendFrom" + APPEND_BODY, destination.name + destination.desc);

		// MixinFit agrees before adapt runs.
		MixinFit.Result verdict = MixinFit.evaluate(classBytes(mixin), resolver);
		assertEquals(MixinFit.Verdict.FIT, verdict.verdict(), verdict.toString());

		assertEquals(1, MixinStubRebind.adapt(mixin, targets));
		MethodNode outer = mixin.methods.stream().filter(m -> m.name.equals("onAppendFrom")).findFirst().orElseThrow();
		assertEquals(List.of("appendFrom" + APPEND_BODY), selectors(mixin, "onAppendFrom"));
		assertEquals("L" + LANGUAGE + ";loadFromJson" + LOAD_WIDE,
				MixinFit.value(MixinFit.atNodes(MixinFit.injectorOf(outer)).getFirst(), "target"));
		assertEquals("(Ljava/io/InputStream;Ljava/util/function/BiConsumer;Ljava/util/function/BiConsumer;Ljava/lang/String;)V",
				outer.desc, "outer takes the widened call's arguments followed by the captured language code");
		String asideName = MixinHandlerShim.asideName(mixin.name, "onAppendFrom", MixinAtWidenedCall.REDIRECT_SUFFIX);
		MethodNode aside = mixin.methods.stream().filter(m -> m.name.equals(asideName)).findFirst().orElseThrow();
		assertEquals("(Ljava/io/InputStream;Ljava/util/function/BiConsumer;Ljava/lang/String;Ljava/util/function/BiConsumer;)V",
				aside.desc, "aside receives the appended consumer at its end");
		assertNull(MixinFit.injectorOf(aside));
		long wideCalls = Arrays.stream(aside.instructions.toArray())
				.filter(i -> i instanceof MethodInsnNode m && m.owner.equals(LANGUAGE) && m.name.equals("loadFromJson") && m.desc.equals(LOAD_WIDE))
				.count();
		assertEquals(2, wideCalls, "both internal short-form calls are widened");
		new Analyzer<>(new BasicVerifier()).analyze(mixin.name, outer);
		new Analyzer<>(new BasicVerifier()).analyze(mixin.name, aside);
		assertEquals(0, MixinStubRebind.adapt(mixin, targets), "a second pass is a no-op");

		// Off switch leaves the redirect on the stub and MixinFit PARTIAL.
		System.setProperty(MixinStubRebind.WIDENED_PROPERTY, "off");
		try {
			ClassNode off = syntheticWidenedRedirectMixin();
			MixinStubRebind.noteEcosystem(off.name, Ecosystem.FABRIC);
			assertNull(MixinStubRebind.destination(off, off.methods.getFirst(), clientLanguage, targets));
			assertEquals(MixinFit.Verdict.PARTIAL, MixinFit.evaluate(classBytes(off), resolver).verdict());
			assertEquals(0, MixinStubRebind.adapt(off, targets));
		} finally {
			System.clearProperty(MixinStubRebind.WIDENED_PROPERTY);
		}

		// NeoForge mod on neo=stub stays on the stub.
		MixinStubRebind.forget();
		ClassNode neo = syntheticWidenedRedirectMixin();
		MixinStubRebind.noteEcosystem(neo.name, Ecosystem.NEOFORGE);
		assertEquals(0, MixinStubRebind.adapt(neo, targets));

		// A trailing capture that does NOT match the stub's leading parameter keeps the redirect on the stub and reports it.
		MixinStubRebind.forget();
		ClassNode wrongCapture = syntheticWidenedRedirectMixin();
		wrongCapture.methods.getFirst().desc = "(Ljava/io/InputStream;Ljava/util/function/BiConsumer;Ljava/util/List;)V";
		MixinStubRebind.noteEcosystem(wrongCapture.name, Ecosystem.FABRIC, "wrong.mixins.json");
		assertEquals(0, MixinStubRebind.adapt(wrongCapture, targets));
		assertTrue(CompatibilityFindings.all().stream()
				.anyMatch(f -> f.id().startsWith("mixin-stub-bound:wrong.mixins.json:")),
				"a stub-bound widened redirect whose trailing capture does not survive reports staysOnStub");
	}

	/** An argument-blind {@code @Inject} capturing stub arguments at a widened call in the delegate moves too. */
	@Test void anInjectAtAWidenedCallInsideAStubsDelegateMovesWithItsCaptureShim() throws Exception {
		ClassNode clientLanguage = syntheticClientLanguage();
		ClassNode language = syntheticLanguage();
		java.util.function.Function<String, ClassNode> targets = name -> name.equals(CLIENT_LANGUAGE) ? clientLanguage
				: name.equals(LANGUAGE) ? language : null;
		AnnotationNode at = at("INVOKE", "target", "L" + LANGUAGE + ";loadFromJson" + LOAD_SHORT);
		ClassNode mixin = synthetic("com/example/ClientLangInjectMixin", CLIENT_LANGUAGE, "onAppend",
				"(Ljava/lang/String;Ljava/util/List;Ljava/util/Map;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",
				true, injector("Lorg/spongepowered/asm/mixin/injection/Inject;", "appendFrom" + APPEND_STUB, new java.util.ArrayList<>(List.of(at))));
		mixin.methods.getFirst().instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
		MixinStubRebind.noteEcosystem(mixin.name, Ecosystem.FABRIC);

		assertEquals(1, MixinStubRebind.adapt(mixin, targets));
		MethodNode outer = mixin.methods.stream().filter(m -> m.name.equals("onAppend")).findFirst().orElseThrow();
		assertEquals(List.of("appendFrom" + APPEND_BODY), selectors(mixin, "onAppend"));
		assertEquals("L" + LANGUAGE + ";loadFromJson" + LOAD_WIDE,
				MixinFit.value(MixinFit.atNodes(MixinFit.injectorOf(outer)).getFirst(), "target"));
		assertEquals("(Ljava/lang/String;Ljava/util/List;Ljava/util/Map;Ljava/util/Map;"
				+ "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", outer.desc);
		new Analyzer<>(new BasicVerifier()).analyze(mixin.name, outer);
		assertEquals(0, MixinStubRebind.adapt(mixin, targets));
	}

	private static ClassNode syntheticClientLanguage() {
		ClassNode node = new ClassNode();
		node.version = Opcodes.V21;
		node.access = Opcodes.ACC_PUBLIC;
		node.name = CLIENT_LANGUAGE;
		node.superName = LANGUAGE;
		// Caller so MixinFit's neverRuns knows appendFrom(4) runs and appendFrom(3) does not.
		MethodNode loadFrom = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "loadFrom", "()V", null, null);
		loadFrom.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ACONST_NULL));
		loadFrom.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ACONST_NULL));
		loadFrom.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ACONST_NULL));
		loadFrom.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ACONST_NULL));
		loadFrom.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, CLIENT_LANGUAGE, "appendFrom", APPEND_BODY, false));
		loadFrom.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
		loadFrom.maxStack = 4;
		// Stub appendFrom(3) -> appendFrom(4) with new HashMap()
		MethodNode stub = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "appendFrom", APPEND_STUB, null, null);
		stub.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		stub.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
		stub.instructions.add(new VarInsnNode(Opcodes.ALOAD, 2));
		stub.instructions.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.NEW, "java/util/HashMap"));
		stub.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.DUP));
		stub.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/util/HashMap", "<init>", "()V", false));
		stub.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, CLIENT_LANGUAGE, "appendFrom", APPEND_BODY, false));
		stub.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
		stub.maxLocals = 3;
		stub.maxStack = 5;
		// Body appendFrom(4) calling Language.loadFromJson(3)
		MethodNode body = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "appendFrom", APPEND_BODY, null, null);
		body.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ACONST_NULL));
		body.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ACONST_NULL));
		body.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ACONST_NULL));
		body.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, LANGUAGE, "loadFromJson", LOAD_WIDE, false));
		body.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
		body.maxLocals = 4;
		body.maxStack = 3;
		node.methods = new java.util.ArrayList<>(List.of(loadFrom, stub, body));
		return node;
	}

	private static ClassNode syntheticLanguage() {
		ClassNode node = new ClassNode();
		node.version = Opcodes.V21;
		node.access = Opcodes.ACC_PUBLIC;
		node.name = LANGUAGE;
		node.superName = "java/lang/Object";
		MethodNode stub = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "loadFromJson", LOAD_SHORT, null, null);
		stub.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		stub.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
		stub.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ACONST_NULL));
		stub.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, LANGUAGE, "loadFromJson", LOAD_WIDE, false));
		stub.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
		stub.maxLocals = 2;
		stub.maxStack = 3;
		MethodNode body = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "loadFromJson", LOAD_WIDE, null, null);
		body.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
		body.maxLocals = 3;
		body.maxStack = 0;
		node.methods = new java.util.ArrayList<>(List.of(stub, body));
		return node;
	}

	private static ClassNode syntheticWidenedRedirectMixin() {
		AnnotationNode at = at("INVOKE", "target", "L" + LANGUAGE + ";loadFromJson" + LOAD_SHORT);
		ClassNode mixin = synthetic("com/example/ClientLangRedirectMixin", CLIENT_LANGUAGE, "onAppendFrom",
				"(Ljava/io/InputStream;Ljava/util/function/BiConsumer;Ljava/lang/String;)V", true,
				injector("Lorg/spongepowered/asm/mixin/injection/Redirect;", "appendFrom" + APPEND_STUB, at));
		MethodNode handler = mixin.methods.getFirst();
		org.objectweb.asm.tree.LabelNode elseBranch = new org.objectweb.asm.tree.LabelNode();
		org.objectweb.asm.tree.LabelNode end = new org.objectweb.asm.tree.LabelNode();
		handler.instructions.add(new VarInsnNode(Opcodes.ALOAD, 2));
		handler.instructions.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.IFNULL, elseBranch));
		handler.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		handler.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
		handler.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, LANGUAGE, "loadFromJson", LOAD_SHORT, false));
		handler.instructions.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.GOTO, end));
		handler.instructions.add(elseBranch);
		handler.instructions.add(new org.objectweb.asm.tree.FrameNode(Opcodes.F_SAME, 0, null, 0, null));
		handler.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		handler.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
		handler.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, LANGUAGE, "loadFromJson", LOAD_SHORT, false));
		handler.instructions.add(end);
		handler.instructions.add(new org.objectweb.asm.tree.FrameNode(Opcodes.F_SAME, 0, null, 0, null));
		handler.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
		handler.maxLocals = 3;
		handler.maxStack = 2;
		return mixin;
	}

	private static byte[] classBytes(ClassNode node) {
		org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
		node.accept(writer);
		return writer.toByteArray();
	}

	private static ClassNode conduit(String desc, String local, int ordinal) {
		AnnotationNode injector = injector(MODIFY_VARIABLE, "getDestroySpeed", at("STORE", "ordinal", ordinal));
		injector.values.addAll(List.of("name", new java.util.ArrayList<>(List.of(local))));
		return synthetic("sircow/torrential/mixin/FabricPlayerMixin", "net/minecraft/world/entity/player/Player",
				"torrential$applyConduitModifier", desc, false, injector);
	}

	private static ClassNode synthetic(String name, String target, String handlerName, String desc, boolean isStatic, AnnotationNode injector) {
		ClassNode mixin = new ClassNode();
		mixin.version = Opcodes.V21;
		mixin.name = name;
		mixin.superName = "java/lang/Object";
		AnnotationNode type = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		type.values = new java.util.ArrayList<>(List.of("value", new java.util.ArrayList<>(List.of(Type.getObjectType(target)))));
		mixin.invisibleAnnotations = new java.util.ArrayList<>(List.of(type));
		MethodNode handler = new MethodNode(Opcodes.ACC_PRIVATE | (isStatic ? Opcodes.ACC_STATIC : 0), handlerName, desc, null, null);
		handler.visibleAnnotations = new java.util.ArrayList<>(List.of(injector));
		mixin.methods = new java.util.ArrayList<>(List.of(handler));
		return mixin;
	}

	private static AnnotationNode injector(String desc, String selector, Object at) {
		AnnotationNode injector = new AnnotationNode(desc);
		injector.values = new java.util.ArrayList<>(List.of("method", new java.util.ArrayList<>(List.of(selector)), "at", at));
		return injector;
	}

	private static AnnotationNode at(String value, Object... more) {
		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new java.util.ArrayList<>(List.of("value", value));
		at.values.addAll(List.of(more));
		return at;
	}

	private static List<String> selectors(ClassNode mixin, String handler) {
		return MixinFit.stringList(MixinFit.value(MixinFit.injectorOf(mixin.methods.stream()
				.filter(m -> m.name.equals(handler)).findFirst().orElseThrow()), "method"));
	}

	/**
	 * A game class as the adapters see it in the game: the pre-Mixin view ({@link net.forbric.kernel.transform.PreMixinView}),
	 * where the vanilla twins have given the genuine {@code AxeItem} back vanilla's four-argument stub.
	 */
	private static ClassNode merged(String name) throws Exception {
		TestFixtures.requireFile(Fixture.STAGED, MERGED, "actual game required");
		try (ZipFile zip = new ZipFile(MERGED.toFile())) {
			return net.forbric.kernel.transform.PreMixinView.node(name, zip.getInputStream(zip.getEntry(name + ".class")).readAllBytes(), 0);
		}
	}

	private static ClassNode fromJar(Path jar, String name) throws Exception {
		TestFixtures.require(Fixture.THIRD_PARTY, Files.isRegularFile(jar), jar + " absent");
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			ZipEntry entry = zip.getEntry(name + ".class");
			assertNotNull(entry, name);
			return MixinFit.parse(zip.getInputStream(entry).readAllBytes());
		}
	}
}
