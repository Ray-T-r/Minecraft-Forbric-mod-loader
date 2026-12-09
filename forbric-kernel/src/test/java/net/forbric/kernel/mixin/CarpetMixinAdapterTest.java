package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.zip.ZipFile;
import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;
import net.forbric.api.Ecosystem;
import net.forbric.api.ModCatalog;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;

/** Reads the exact released Carpet handlers and real carrier bytecode; none of the injector bodies is a mock. */
@ResourceLock("system-properties")
@ResourceLock("ModCatalog")
class CarpetMixinAdapterTest {
	static final List<String> NAMES=List.of("Level_fillUpdatesMixin","ServerGamePacketListenerImpl_scarpetEventsMixin",
			"ServerPlayerGameMode_scarpetEventsMixin","LiquidBlock_renewableBlackstoneMixin","LiquidBlock_renewableDeepslateMixin");
	static final Path CARPET=Path.of("build/compat-inputs/carpet/mods/fabric-carpet-26.2+v260616.jar");
	static final String PACKETS="net/minecraft/server/network/ServerGamePacketListenerImpl";
	static final String SWAP_HOST="handlePlayerAction(Lnet/minecraft/network/protocol/game/ServerboundPlayerActionPacket;)V";
	static final String BREAK_HOST="destroyBlock("+MixinPlayerWorldCallbackAdapter.POS+")Z";
	/** A released Carpet mixin, recorded as a Fabric mod's, as the service records a mixin its Fabric config lists. */
	static ClassNode mixin(String name)throws Exception {
		ClassNode c=from(Fixture.THIRD_PARTY,CARPET,"carpet/mixins/"+name);
		MixinStubRebind.noteEcosystem(c.name,Ecosystem.FABRIC);
		return c;
	}
	static Path jarOf(String name) {
		Path root=TestFixtures.stagedRoot();
		return root.resolve(name.startsWith("net/neoforged/")?TestFixtures.NEO_CARRIER_JAR:TestFixtures.BASE_JAR);
	}
	/**
	 * A staged game class as {@code ForbricMixinService} hands it to the adapters: the pre-Mixin view
	 * ({@link net.forbric.kernel.transform.PreMixinView}), so a member the vanilla twins add back on the genuine base is there.
	 */
	static ClassNode target(String name) {
        try{
            if(name.startsWith("java/")){try(var resource=ClassLoader.getSystemResourceAsStream(name+".class")){if(resource==null)return null;ClassNode node=new ClassNode();new ClassReader(resource).accept(node,0);return node;}}
            TestFixtures.requireFiles(Fixture.STAGED,"current callback target declarations",jarOf(name));
            try(ZipFile zip=new ZipFile(jarOf(name).toFile())){if(zip.getEntry(name+".class")==null)return null;}
            // As the adapters see it in the game: the pre-Mixin bytes, after the vanilla member twins and the compat repairs.
            return net.forbric.kernel.transform.PreMixinView.node(name,staged(name+".class"),0);
        }
		catch(org.opentest4j.TestAbortedException e){throw e;}
		catch(Exception e){throw new AssertionError(e);}
	}
	/** A staged game class exactly as its jar holds it, before any transformer: for a premise about NeoForge's own bytes. */
	static ClassNode raw(String name) {
		try{return from(Fixture.STAGED,jarOf(name),name);}
		catch(org.opentest4j.TestAbortedException e){throw e;}
		catch(Exception e){throw new AssertionError(e);}
	}
	/** MixinFit's resolver over the staged jars ("net/…/Foo.class"); null for a class none of them carries. */
	static byte[] staged(String path) {
		if(!path.endsWith(".class"))return null;
		String name=path.substring(0,path.length()-".class".length());
		try(ZipFile zip=new ZipFile(jarOf(name).toFile())){var e=zip.getEntry(path);return e==null?null:zip.getInputStream(e).readAllBytes();}
		catch(Exception e){throw new AssertionError(e);}
	}
	static ClassNode from(Fixture kind,Path jar,String name)throws Exception {
		TestFixtures.require(kind,Files.isRegularFile(jar),"real fixture required: "+jar);
		try(ZipFile zip=new ZipFile(jar.toFile())){ClassNode c=new ClassNode();new ClassReader(zip.getInputStream(zip.getEntry(name+".class"))).accept(c,0);return c;}
	}
	static byte[] bytes(ClassNode c){ClassWriter w=new ClassWriter(0);c.accept(w);return w.toByteArray();}
	static int adapt(ClassNode c){return MixinPlayerWorldCallbackAdapter.adapt(c,CarpetMixinAdapterTest::target)+MixinFluidReactionAdapter.adapt(c,CarpetMixinAdapterTest::target);}
	static MethodNode method(ClassNode c,String n){return MixinPlayerWorldCallbackAdapter.named(c,n);}
	static void verify(ClassNode c)throws Exception {for(MethodNode m:c.methods)if((m.access&Opcodes.ACC_ABSTRACT)==0)new Analyzer<>(new BasicVerifier()).analyze(c.name,m);}
	static void withAdapters(String value,Runnable body){String old=System.setProperty(MixinPlayerWorldCallbackAdapter.PROPERTY,value);
		try{body.run();}finally{if(old==null)System.clearProperty(MixinPlayerWorldCallbackAdapter.PROPERTY);else System.setProperty(MixinPlayerWorldCallbackAdapter.PROPERTY,old);}}

	@Test void fillHooksMoveTogetherToTheActualNotificationBody()throws Exception {
		ClassNode c=mixin(NAMES.get(0));assertEquals(2,adapt(c));
		for(String name:List.of("addFillUpdatesInt","updateNeighborsMaybe"))assertEquals(List.of(MixinPlayerWorldCallbackAdapter.LIVE_FILL),MixinFit.value(MixinFit.injectorOf(method(c,name)),"method"));
		verify(c);assertEquals(0,adapt(c));
	}
	@Test void handSwapRunsBeforeTheNativeEventReadsTheHands()throws Exception {
		ClassNode c=mixin(NAMES.get(1));assertEquals(1,adapt(c));
		AnnotationNode inject=MixinFit.injectorOf(method(c,"onHandSwap")),a=MixinFit.atNodes(inject).getFirst();
		assertEquals(MixinPlayerWorldCallbackAdapter.SWAP_EVENT,MixinFit.value(a,"target"));assertEquals(0,MixinFit.value(a,"ordinal"));
		assertEquals(true,MixinFit.value(inject,"cancellable"));verify(c);assertEquals(0,adapt(c));
	}
	@Test void breakRunsAfterPlayerWillDestroyOnTheLocalsVanillaCaptured()throws Exception {
		// The premise of the indexes: NeoForge's destroyBlock keeps vanilla's captured blockEntity, block and
		// adjustedState (vanilla slots 2, 3, 4) in slots 4, 5 and 6.
		MethodNode host=MixinPlayerWorldCallbackAdapter.selector(target(MixinPlayerWorldCallbackAdapter.GAME_MODE),BREAK_HOST);
		assertEquals(List.of("blockEntity","block","adjustedState"),List.of(4,5,6).stream().map(slot->host.localVariables.stream()
				.filter(v->v.index==slot).findFirst().orElseThrow().name).toList());
		ClassNode c=mixin(NAMES.get(2));assertEquals(1,adapt(c));MethodNode handler=method(c,"onBlockBroken");AnnotationNode inject=MixinFit.injectorOf(handler);
		assertNull(MixinFit.value(inject,"locals"));assertEquals(true,MixinFit.value(inject,"cancellable"));
		assertEquals(MixinPlayerWorldCallbackAdapter.DROPS,MixinFit.value(MixinFit.atNodes(inject).getFirst(),"target"));
		assertNull(handler.invisibleParameterAnnotations[0]);assertNull(handler.invisibleParameterAnnotations[1]);
		assertEquals(List.of(4,5,6),List.of(2,3,4).stream().map(p->MixinFit.value(handler.invisibleParameterAnnotations[p].getFirst(),"index")).toList());
		assertEquals(1,c.methods.stream().filter(m->m.name.startsWith("onBlockBroken")).count(),"the authored handler itself, no wrapper");
		verify(c);assertEquals(0,adapt(c));
	}
	/** NeoForge's liquid block as staged: placement asks vanilla's shouldSpreadLiquid, a neighbour change NeoForge's registry. */
	static MethodNode neighborChanged(){return method(target(MixinFluidReactionAdapter.LIQUID),"neighborChanged");}
	static void assertTheBaseSplitsPlacementFromANeighbourChange(){
		MethodNode onPlace=method(target(MixinFluidReactionAdapter.LIQUID),"onPlace"),changed=neighborChanged();
		String spread="L"+MixinFluidReactionAdapter.LIQUID+";"+MixinFluidReactionAdapter.SPREAD,ask="L"+MixinFluidReactionAdapter.REGISTRIES.get(0)+";canInteract"+MixinFluidReactionAdapter.INTERACT;
		assertEquals(List.of(1,0),List.of(MixinPlayerWorldCallbackAdapter.count(onPlace,spread),MixinPlayerWorldCallbackAdapter.count(onPlace,ask)),"premise: placement asks vanilla's method");
		assertEquals(List.of(0,1),List.of(MixinPlayerWorldCallbackAdapter.count(changed,spread),MixinPlayerWorldCallbackAdapter.count(changed,ask)),"premise: a neighbour change asks NeoForge's registry");
	}
	/** The handler keeps its injector, so it runs on placement as compiled; a copy runs from the neighbour change's wrap. */
	static MethodNode assertKeptAndCopied(ClassNode c,String handler)throws Exception {
		MethodNode kept=method(c,handler),copy=method(c,handler+"$forbricOriginal"),wrap=method(c,"forbric$neighbourFluidReaction");
		assertNotNull(MixinFit.injectorOf(kept),"placement keeps the handler where vanilla's method binds it");
		assertEquals(List.of(MixinFluidReactionAdapter.LIQUID),MixinFit.mixinTargets(c),"the rule stays on the liquid block");
		assertNull(MixinFit.injectorOf(copy));assertEquals(0,copy.access&Opcodes.ACC_STATIC,"the copy keeps its shadows");
		assertTrue(copy.visibleAnnotations.stream().anyMatch(a->a.desc.equals("Lorg/spongepowered/asm/mixin/Unique;")));
		assertEquals(opcodes(kept),opcodes(copy),"the copy runs the released rule body");
		AnnotationNode inject=MixinFit.injectorOf(wrap);
		assertEquals(List.of(neighborChanged().name+neighborChanged().desc),MixinFit.value(inject,"method"));
		assertEquals("L"+MixinFluidReactionAdapter.REGISTRIES.get(0)+";canInteract"+MixinFluidReactionAdapter.INTERACT,MixinFit.value(MixinFit.atNodes(inject).getFirst(),"target"));
		assertEquals(1,MixinFit.value(inject,"require"));
		return wrap;
	}
	static List<Integer> opcodes(MethodNode m){List<Integer> out=new java.util.ArrayList<>();for(var i:m.instructions)if(i.getOpcode()>=0)out.add(i.getOpcode());return out;}
	static int at(MethodNode m,java.util.function.Predicate<MethodInsnNode> call){for(var i:m.instructions)if(i instanceof MethodInsnNode c&&call.test(c))return m.instructions.indexOf(i);return -1;}
	/** Exception-throwing test body. */
	interface Body{void run()throws Exception;}
	/** {@code body} with the adapter's replay off: the per-handler wraps ({@link MixinFluidReactionAdapter#REPLAY_PROPERTY}). */
	static void perHandlerWraps(Body body)throws Exception {String old=System.setProperty(MixinFluidReactionAdapter.REPLAY_PROPERTY,"off");
		try{body.run();}finally{if(old==null)System.clearProperty(MixinFluidReactionAdapter.REPLAY_PROPERTY);else System.setProperty(MixinFluidReactionAdapter.REPLAY_PROPERTY,old);}}
	/** The per-handler TAIL wrap (the replay off; with it on, {@link MixinFluidReactionReplayTest#carpetsRulesAreReplayedToo}). */
	@Test void blackstoneRunsOnlyAfterTheNativeRegistryDeclinesAnInteraction()throws Exception {perHandlerWraps(()->{
		assertTheBaseSplitsPlacementFromANeighbourChange();
		ClassNode c=mixin(NAMES.get(3));assertEquals(1,adapt(c));
		MethodNode m=assertKeptAndCopied(c,"receiveFluidToBlackstone");int nativeCall=-1,callback=-1,guard=-1;
		for(var i:m.instructions){int index=m.instructions.indexOf(i);if(i instanceof MethodInsnNode call){if(call.name.equals("call"))nativeCall=index;if(call.name.endsWith("$forbricOriginal"))callback=index;}if(i.getOpcode()==Opcodes.IFNE)guard=index;}
		assertTrue(nativeCall<guard&&guard<callback,"the registry first, the rule only where it declined");
		verify(c);assertEquals(0,adapt(c));
	});}
	/** The per-handler reaction-point wrap (the replay off; with it on, {@link MixinFluidReactionReplayTest#carpetsRulesAreReplayedToo}). */
	@Test void deepslateUsesTheSelectedWaterInteractionAndPreservesTheOriginalRuleBody()throws Exception {perHandlerWraps(()->{
		assertTheBaseSplitsPlacementFromANeighbourChange();
		ClassNode c=mixin(NAMES.get(4));assertEquals(1,adapt(c));
		MethodNode m=assertKeptAndCopied(c,"receiveFluidToDeepslate");
		int reaches=at(m,call->call.owner.equals(MixinFluidReactionAdapter.RUNTIME)&&call.name.equals("reachesWaterReaction")&&call.desc.equals(MixinFluidReactionAdapter.REACHES)),
				rule=at(m,call->call.name.equals("receiveFluidToDeepslate$forbricOriginal")),cancelled=at(m,call->call.name.equals("isCancelled")),
				registry=at(m,call->call.name.equals("call"));
		assertTrue(0<=reaches&&reaches<rule&&rule<cancelled&&cancelled<registry,"vanilla's walk, the rule, its veto, then the registry: "+List.of(reaches,rule,cancelled,registry));
		assertNotNull(method(c,"fizz"),"the shadow stays: the rule runs in the liquid block");
		verify(c);assertEquals(0,adapt(c));
	});}
	/**
	 * The neighbour-change wrap asks the registry as a whole and never reads its body: a registry whose neighbour local
	 * moved is served the same. (On the merged base this rule moved into the registries' interaction and refused such a
	 * registry; that relocation needs MinecraftForge's registry, which NeoForge's base does not have.)
	 */
	@Test void theNeighbourChangeWrapDoesNotReadTheRegistrysBody()throws Exception {
		ClassNode c=mixin(NAMES.get(4));
		assertEquals(1,MixinFluidReactionAdapter.adapt(c,name->{ClassNode t=target(name);if(MixinFluidReactionAdapter.REGISTRIES.contains(name))for(var m:t.methods)for(var i:m.instructions)if(i instanceof VarInsnNode v&&v.getOpcode()==Opcodes.ASTORE&&v.var==5)v.var=9;return t;}));
		verify(c);
	}

	/**
	 * The neighbour-change wrap is for a Fabric mod's handler: the same released bytes under a name recorded as NeoForge's,
	 * or with no family recorded (a config two families claim), are left as written, as MixinShearsRelay and
	 * FabricItemDamageMixinAdapter leave them; recorded as Fabric's, the same rename is wrapped.
	 */
	@Test void onlyAFabricMixinGetsTheNeighbourChangeWrap()throws Exception {
		for(String name:NAMES.subList(3,5))for(Ecosystem family:new Ecosystem[]{Ecosystem.FABRIC,Ecosystem.NEOFORGE,null}){
			ClassNode c=mixin(name);c.name="forbric/test/fluidreaction/"+family+"/"+name;MixinStubRebind.noteEcosystem(c.name,family);
			byte[] before=bytes(c);int adapted=MixinFluidReactionAdapter.adapt(c,CarpetMixinAdapterTest::target);
			if(family==Ecosystem.FABRIC){assertEquals(1,adapted,"premise, the rename alone: "+name);continue;}
			assertEquals(0,adapted,name+" "+family);assertArrayEquals(before,bytes(c),name+" "+family);
		}
	}

	/** The staged classes, with one merged method edited before the adapters read it. */
	static Function<String,ClassNode> reshaped(String owner,String selector,Consumer<MethodNode> edit) {
		return name->{ClassNode t=target(name);if(name.equals(owner))edit.accept(Objects.requireNonNull(MixinPlayerWorldCallbackAdapter.selector(t,selector),selector));return t;};
	}
	/** Two calls of one invoke kind trade owner, name and descriptor: the same instructions, in the other order. */
	static void exchange(MethodNode m,String a,String b) {
		MethodInsnNode x=Objects.requireNonNull(MixinPlayerWorldCallbackAdapter.first(m,a),a),y=Objects.requireNonNull(MixinPlayerWorldCallbackAdapter.first(m,b),b);
		assertEquals(x.getOpcode(),y.getOpcode(),"premise: same invoke kind");
		String owner=x.owner,name=x.name,desc=x.desc;x.owner=y.owner;x.name=y.name;x.desc=y.desc;y.owner=owner;y.name=name;y.desc=desc;
	}
	static JumpInsnNode jumpBefore(MethodNode m,String member) {
		AbstractInsnNode i=MixinPlayerWorldCallbackAdapter.first(m,member);while(!(i instanceof JumpInsnNode))i=i.getPrevious();return (JumpInsnNode)i;
	}
	/** Each merged body moved out of the order or meaning a retarget relies on: nothing of the mixin is touched. */
	@Test void reshapedHostsRefuseTheWholeRetarget()throws Exception {
		String level=MixinPlayerWorldCallbackAdapter.LEVEL,mode=MixinPlayerWorldCallbackAdapter.GAME_MODE,player="L"+MixinPlayerWorldCallbackAdapter.PLAYER+";";
		String onPlace="onPlace("+MixinPlayerWorldCallbackAdapter.STATE+"L"+level+";"+MixinPlayerWorldCallbackAdapter.POS+MixinPlayerWorldCallbackAdapter.STATE+"Z)V";
		String neighbor=neighborChanged().name+neighborChanged().desc;
		String update="L"+level+";updateNeighborsAt("+MixinPlayerWorldCallbackAdapter.POS+"L"+MixinPlayerWorldCallbackAdapter.BLOCK+";)V";
		record Case(int mixin,String why,Function<String,ClassNode> targets) { }
		List<Case> cases=List.of(
			new Case(0,"16 is no longer the flags bit",reshaped(level,MixinPlayerWorldCallbackAdapter.LIVE_FILL,m->{for(var i:m.instructions)
				if(i instanceof IntInsnNode c&&c.operand==16)((VarInsnNode)MixinPlayerWorldCallbackAdapter.previous(c)).var=6;})),
			new Case(0,"neighbour update outside flags & 1",reshaped(level,MixinPlayerWorldCallbackAdapter.LIVE_FILL,m->jumpBefore(m,update).setOpcode(Opcodes.IFNE))),
			new Case(1,"a hand is read before the event",reshaped(PACKETS,SWAP_HOST,m->{
				AbstractInsnNode self=MixinPlayerWorldCallbackAdapter.previous(MixinPlayerWorldCallbackAdapter.previous(MixinPlayerWorldCallbackAdapter.first(m,MixinPlayerWorldCallbackAdapter.SWAP_EVENT)));
				InsnList read=new InsnList();read.add(new VarInsnNode(Opcodes.ALOAD,0));read.add(new FieldInsnNode(Opcodes.GETFIELD,PACKETS,"player",player));
				read.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,MixinPlayerWorldCallbackAdapter.PLAYER,"getMainHandItem","()"+MixinPlayerWorldCallbackAdapter.STACK,false));
				read.add(new InsnNode(Opcodes.POP));m.instructions.insertBefore(self,read);})),
			new Case(1,"the veto after the hand writes",reshaped(PACKETS,SWAP_HOST,m->exchange(m,MixinPlayerWorldCallbackAdapter.SWAP_VETO,player+"stopUsingItem()V"))),
			new Case(2,"NeoForge's break event after the callback",reshaped(mode,BREAK_HOST,m->exchange(m,MixinPlayerWorldCallbackAdapter.BREAK_EVENT,
				"Lnet/neoforged/neoforge/event/EventHooks;onPlayerDestroyItem(Lnet/minecraft/world/entity/player/Player;"+MixinPlayerWorldCallbackAdapter.STACK+"Lnet/minecraft/world/InteractionHand;)V"))),
			new Case(2,"durability before the callback",reshaped(mode,BREAK_HOST,m->exchange(m,MixinPlayerWorldCallbackAdapter.MINE,player+"canUseGameMasterBlocks()Z"))),
			new Case(2,"adjustedState's slot stored twice",reshaped(mode,BREAK_HOST,m->{for(var i:m.instructions)
				if(i instanceof VarInsnNode v&&v.getOpcode()==Opcodes.ASTORE&&v.var==7)v.var=6;})),
			new Case(3,"a neighbour change's answer no longer means handled",reshaped(MixinFluidReactionAdapter.LIQUID,neighbor,m->{
				JumpInsnNode j=(JumpInsnNode)MixinPlayerWorldCallbackAdapter.next(MixinPlayerWorldCallbackAdapter.first(m,"L"+MixinFluidReactionAdapter.REGISTRIES.get(0)+";canInteract"+MixinFluidReactionAdapter.INTERACT));
				j.setOpcode(Opcodes.IFEQ);})),
			new Case(4,"a neighbour change's answer no longer means handled",reshaped(MixinFluidReactionAdapter.LIQUID,neighbor,m->{
				JumpInsnNode j=(JumpInsnNode)MixinPlayerWorldCallbackAdapter.next(MixinPlayerWorldCallbackAdapter.first(m,"L"+MixinFluidReactionAdapter.REGISTRIES.get(0)+";canInteract"+MixinFluidReactionAdapter.INTERACT));
				j.setOpcode(Opcodes.IFEQ);})),
			new Case(4,"placement asks vanilla's method twice",reshaped(MixinFluidReactionAdapter.LIQUID,onPlace,m->{
				MethodInsnNode spread=MixinPlayerWorldCallbackAdapter.first(m,"L"+MixinFluidReactionAdapter.LIQUID+";"+MixinFluidReactionAdapter.SPREAD);
				InsnList again=new InsnList();again.add(new VarInsnNode(Opcodes.ALOAD,0));again.add(new VarInsnNode(Opcodes.ALOAD,2));again.add(new VarInsnNode(Opcodes.ALOAD,3));
				again.add(new VarInsnNode(Opcodes.ALOAD,1));again.add(new MethodInsnNode(spread.getOpcode(),spread.owner,spread.name,spread.desc,spread.itf));again.add(new InsnNode(Opcodes.POP));
				m.instructions.insert(again);})));
		for(Case k:cases){
			assertTrue(adapt(mixin(NAMES.get(k.mixin())))>0,"premise, as staged: "+k.why());
			ClassNode c=mixin(NAMES.get(k.mixin()));byte[] before=bytes(c);
			assertEquals(0,MixinPlayerWorldCallbackAdapter.adapt(c,k.targets())+MixinFluidReactionAdapter.adapt(c,k.targets()),k.why());
			assertArrayEquals(before,bytes(c),k.why());
		}
	}

	/** The preflight census reads a mixin before Mixin loads it; it must judge what the adapters will hand Mixin. */
	@Test void censusJudgesTheMixinsAsTheAdaptersHandThemToMixin()throws Exception {
		for(String name:List.of(NAMES.get(0),NAMES.get(2))){
			byte[] raw=bytes(mixin(name));
			assertEquals(MixinFit.Verdict.PARTIAL,MixinFit.evaluate(raw,CarpetMixinAdapterTest::staged).verdict(),"premise, as compiled: "+name);
			MixinFit.Result loaded=MixinFit.evaluate(MixinPlayerWorldCallbackAdapter.asLoaded(raw,CarpetMixinAdapterTest::staged),CarpetMixinAdapterTest::staged);
			assertEquals(MixinFit.Verdict.FIT,loaded.verdict(),name+": "+loaded.reason());
		}
		for(String name:NAMES){byte[] raw=bytes(mixin(name));assertNotSame(raw,MixinPlayerWorldCallbackAdapter.asLoaded(raw,CarpetMixinAdapterTest::staged),name);}
		withAdapters("off",()->{for(String name:NAMES)try{byte[] raw=bytes(mixin(name));assertSame(raw,MixinPlayerWorldCallbackAdapter.asLoaded(raw,CarpetMixinAdapterTest::staged));}catch(Exception e){throw new AssertionError(e);}});
	}
	/** End to end through the census over carpet.mixins.json: no stale suspicion with the adapters, the old ones without. */
	@Test void censusReportsNoRepairedAnchorAsMissing()throws Exception {
		TestFixtures.require(Fixture.THIRD_PARTY,Files.isRegularFile(CARPET),"real fixture required: "+CARPET);
		byte[] config;try(ZipFile zip=new ZipFile(CARPET.toFile())){config=zip.getInputStream(zip.getEntry("carpet.mixins.json")).readAllBytes();}
		Function<String,byte[]> resource=path->{if(!path.startsWith("carpet/"))return path.startsWith("net/")?staged(path):null;
			try(ZipFile zip=new ZipFile(CARPET.toFile())){var e=zip.getEntry(path);return e==null?null:zip.getInputStream(e).readAllBytes();}catch(Exception e){throw new AssertionError(e);}};
		List<ModCatalog.Entry> previous=ModCatalog.everything();
		Map<String,Map<String,CompatibilityFinding.Confidence>> seen=new HashMap<>();
		try{
			MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned("carpet.mixins.json","carpet",Ecosystem.FABRIC)));
			ModCatalog.publish(List.of(new ModCatalog.Entry(Ecosystem.FABRIC,"carpet","Carpet","26.2+v260616","",List.of(),CARPET.toString(),"","")));
			for(String state:List.of("on","off"))withAdapters(state,()->{
				CompatibilityFindings.reset();MixinCompatibility.reset();
				KernelGuestMixinAdapter.unfitMixins("carpet.mixins.json",config,resource);
				Map<String,CompatibilityFinding.Confidence> rows=new HashMap<>();
				for(String name:NAMES)CompatibilityFindings.all().stream().filter(f->f.id().equals(MixinCompatibility.id("carpet.mixins.json","carpet.mixins."+name)))
						.forEach(f->rows.put(name,f.confidence()));
				seen.put(state,rows);});
		}finally{CompatibilityFindings.reset();MixinCompatibility.reset();MixinConfigOwners.reset();ModCatalog.publish(previous);}
		assertEquals(Map.of(),seen.get("on"),"with the adapters no repaired Carpet mixin is suspected");
		assertEquals(CompatibilityFinding.Confidence.SUSPECTED,seen.get("off").get(NAMES.get(2)),"negative control: "+seen.get("off"));
		assertEquals(CompatibilityFinding.Confidence.SUSPECTED,seen.get("off").get(NAMES.get(0)),"negative control: "+seen.get("off"));
	}
	@Test void vanillaAndDisabledRepairLeaveAllReleasedHandlersUntouched()throws Exception {
		Path vanilla=TestFixtures.vanillaJar();
		for(String name:NAMES){ClassNode c=mixin(name);byte[] before=bytes(c);java.util.function.Function<String,ClassNode> resolver=n->{try{return n.startsWith("net/minecraft/")?from(Fixture.MC_LIBRARIES,vanilla,n):null;}catch(Exception e){throw new AssertionError(e);}};
			assertEquals(0,MixinPlayerWorldCallbackAdapter.adapt(c,resolver)+MixinFluidReactionAdapter.adapt(c,resolver));assertArrayEquals(before,bytes(c));}
		withAdapters("off",()->{for(String name:NAMES)try{assertEquals(0,adapt(mixin(name)));}catch(Exception e){throw new AssertionError(e);}});
		// The neighbour-change wrap's own switch: the fluid rules stay as compiled (they run on placement alone), nothing else changes.
		String old=System.setProperty(MixinFluidReactionAdapter.NEIGHBOUR_PROPERTY,"off");
		try{for(String name:NAMES.subList(3,5)){ClassNode c=mixin(name);byte[] before=bytes(c);assertEquals(0,adapt(c),name);assertArrayEquals(before,bytes(c),name);}
			assertEquals(2,adapt(mixin(NAMES.get(0))),"the fill hooks are another switch's");}
		finally{if(old==null)System.clearProperty(MixinFluidReactionAdapter.NEIGHBOUR_PROPERTY);else System.setProperty(MixinFluidReactionAdapter.NEIGHBOUR_PROPERTY,old);}
	}
}
