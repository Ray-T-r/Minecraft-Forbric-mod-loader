package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import net.forbric.api.*;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

@ResourceLock("ModCatalog") @ResourceLock("system-properties") @ResourceLock("native-game-references")
class FinalMixinApplicationsTest {
 private static final String CONFIG="application-test.json", MIXIN="example.ProbeMixin", TARGET="game.Target";
 @BeforeEach @AfterEach void reset() {MixinCompatibility.reset();CompatibilityFindings.reset();MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned(CONFIG,"probe",Ecosystem.FABRIC)));}
 @Test void anUncalledSugarBridgeDoesNotPretendTheInjectorAttached() {
  setup(1,-1,false,List.of(TARGET));ClassNode node=target(false,true,"handler$000$probe","()V");
  MethodNode bridge=new MethodNode(Opcodes.ACC_PRIVATE|Opcodes.ACC_STATIC,"handler$000$probe$mixinextras$bridge$1","()V",null,null);
  bridge.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,node.name,"handler$000$probe","()V",false));bridge.instructions.add(new InsnNode(Opcodes.RETURN));node.methods.add(bridge);
  observe(node);assertEquals(1,CompatibilityFindings.confirmedRequired().size());
 }
 @Test void aCalledSugarBridgeStillProvesAnAttachment() {
  setup(1,-1,false,List.of(TARGET));ClassNode node=target(false,true,"handler$000$probe","()V");
  MethodNode bridge=new MethodNode(Opcodes.ACC_PRIVATE|Opcodes.ACC_STATIC,"handler$000$probe$mixinextras$bridge$1","()V",null,null);
  bridge.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,node.name,"handler$000$probe","()V",false));bridge.instructions.add(new InsnNode(Opcodes.RETURN));node.methods.add(bridge);
  MethodNode host=new MethodNode(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,"tick","()V",null,null);host.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,node.name,bridge.name,bridge.desc,false));host.instructions.add(new InsnNode(Opcodes.RETURN));node.methods.add(host);
  observe(node);assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
 }
 @Test void aCalledSugaredHandlerDischargesTheWholeMixinEvenWhenOrdinaryHelpersExist() {
  config(1);ClassNode mixin=sugared(MODIFY_EXPRESSION_VALUE);mixin.methods.add(new MethodNode(Opcodes.ACC_PRIVATE,"ordinary","()V",null,null));remember(mixin);suspect();
  observe(target(true,true,"handler$000$probe","()V"));assertEquals(CompatibilityFinding.Confidence.RESOLVED,whole().confidence());
 }
 @Test void silentlyRelaxedNecessaryInjectorIsConfirmedOnlyAfterFinalDefinition() {
  setup(1, -1, false, List.of(TARGET));suspect();
  assertEquals(0,CompatibilityFindings.confirmedRequired().size());observe(target(false,true,"handler$000$probe","()V"));
  assertEquals(1,CompatibilityFindings.confirmedRequired().size());assertTrue(CompatibilityFindings.confirmedRequired().getFirst().id().startsWith("mixin-injector:"));
 }
 /** Native Mixin throws InjectionError below require/defaultRequire whatever the config's `required` says. */
 @Test void aDefaultRequireMissInAnOptionalConfigIsStillANecessaryLoss() {
  config(1,false);remember(-1,false,List.of(TARGET));observe(target(false,true,"handler$000$probe","()V"));
  assertEquals(1,CompatibilityFindings.confirmedRequired().size());
  assertTrue(CompatibilityFindings.confirmedRequired().getFirst().evidence().contains("config required=false"));
 }
 @Test void anOptionalConfigsExplicitZeroStaysOptional() {
  config(1,false);remember(0,false,List.of(TARGET));observe(target(false,true,"handler$000$probe","()V"));
  assertTrue(CompatibilityFindings.all().stream().noneMatch(f->f.confidence()==CompatibilityFinding.Confidence.CONFIRMED));
 }
 /** A MixinExtras miss is recorded with the proof that its handler did not attach, but no audited replacement says
  * whether the feature is lost, so it is not a continue-or-quit question. The standard @Inject miss beside it
  * (silentlyRelaxedNecessaryInjectorIsConfirmedOnlyAfterFinalDefinition) is the negative control. */
 @Test void aMissedMixinExtrasInjectorIsRecordedButOnlySuspected() {
  config(1);remember(extras(WRAP_OPERATION));suspect();observe(target(false,true,"handler$000$probe","()V"));
  assertTrue(CompatibilityFindings.confirmedRequired().isEmpty(),CompatibilityFindings.all().toString());
  CompatibilityFinding injector=CompatibilityFindings.all().stream().filter(f->f.id().startsWith("mixin-injector:")).findFirst().orElseThrow();
  assertEquals(CompatibilityFinding.Confidence.SUSPECTED,injector.confidence());assertTrue(injector.required());
  assertTrue(injector.evidence().contains("final handler references=0"),injector.evidence().toString());
  assertEquals(CompatibilityFinding.Confidence.SUSPECTED,whole().confidence(),"a miss never discharges the whole-mixin suspicion");
 }
 /** The stock fabric-api jar every Fabric pack carries: ItemStackMixin's plain @WrapOperation on Item.useOn, in a
  * required config with defaultRequire 1, finds nothing in the merged ItemStack.useOn (the call moved into a
  * NeoForge lambda). Confirming it stopped every dedicated server at boot and asked every client to quit. */
 @Test void theStockFabricApiUseOnWrapThatMissesTheMergedBaseDoesNotStopTheLaunch() throws Exception {
  String config="fabric-events-interaction-v0.mixins.json",mixinName="net.fabricmc.fabric.mixin.event.interaction.ItemStackMixin";
  MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned(config,"fabric-events-interaction-v0",Ecosystem.FABRIC)));
  MixinCompatibility.rememberOriginalConfig(config,fabricApiResource("fabric-events-interaction-v0",config));
  ClassNode mixin=StagedFabricMixinFixture.mixin("fabric-events-interaction-v0",mixinName.replace('.','/'));FinalMixinApplications.remember(mixin);
  ClassNode stack=StagedFabricMixinFixture.game("net/minecraft/world/item/ItemStack",false);
  assertFalse(calls(StagedFabricMixinFixture.method(stack,"useOn"),"net/minecraft/world/item/Item","useOn"),"premise: the merged useOn no longer calls Item.useOn itself");
  assertTrue(calls(StagedFabricMixinFixture.method(stack,"use"),"net/minecraft/world/item/Item","use"),"premise: use still does");
  // What Mixin leaves behind: both handlers merged under their renamed names, only the use wrap called.
  MethodNode caller=new MethodNode(Opcodes.ACC_PRIVATE,"forbric$attachedUse","()V",null,null);
  for(String handler:List.of("handleUseEvent","handleUseOnEvent")) {
   MethodNode original=StagedFabricMixinFixture.method(mixin,handler),merged=new MethodNode(original.access,"wrapOperation$fbr000$"+handler,original.desc,null,null);
   merged.instructions.add(new InsnNode(Opcodes.ACONST_NULL));merged.instructions.add(new InsnNode(Opcodes.ARETURN));
   merged.visibleAnnotations=new ArrayList<>(List.of(annotation("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;","mixin",mixinName)));stack.methods.add(merged);
   if(handler.equals("handleUseEvent"))caller.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,stack.name,merged.name,merged.desc,false));
  }
  caller.instructions.add(new InsnNode(Opcodes.RETURN));stack.methods.add(caller);
  MixinCompatibility.record(config,mixinName,"3/4 anchors resolve, missing: @At(INVOKE) ItemStack.useOn in useOn",CompatibilityFinding.Confidence.SUSPECTED,true,List.of("preflight"));
  FinalMixinApplications.observe("net.minecraft.world.item.ItemStack",StagedFabricMixinFixture.bytes(stack),
    (m,name,desc)->List.of(new FinalMixinApplications.Renamed("wrapOperation$fbr000$"+name,desc)));
  assertTrue(CompatibilityFindings.confirmedRequired().isEmpty(),CompatibilityFindings.all().toString());
  CompatibilityFinding useOn=CompatibilityFindings.all().stream().filter(f->f.id().startsWith("mixin-injector:")&&f.id().contains("#handleUseOnEvent")).findFirst().orElseThrow();
  assertEquals(CompatibilityFinding.Confidence.SUSPECTED,useOn.confidence());assertTrue(useOn.required());
  assertTrue(useOn.evidence().contains("final handler references=0"),useOn.evidence().toString());
  assertTrue(CompatibilityFindings.all().stream().noneMatch(f->f.id().contains("#handleUseEvent")),"the attached wrap owes nothing");
  assertEquals(CompatibilityFinding.Confidence.SUSPECTED,CompatibilityFindings.all().stream().filter(f->f.id().equals(MixinCompatibility.id(config,mixinName))).findFirst().orElseThrow().confidence());
 }
 @Test void anAttachedMixinExtrasInjectorDischargesTheWholeMixinSuspicion() {
  config(1);remember(extras(MODIFY_EXPRESSION_VALUE));suspect();observe(target(true,true,"handler$000$probe","()V"));
  assertEquals(CompatibilityFinding.Confidence.RESOLVED,whole().confidence());assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
 }
 /** Sugar is still not modelled on a MixinExtras injector either. */
 @Test void aSugaredMixinExtrasHandlerWithNoVisibleAttachmentIsOnlySuspected() {
  config(1);remember(sugared(MODIFY_EXPRESSION_VALUE));observe(target(false,true,"handler$000$probe","()V"));
  assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
  assertEquals(CompatibilityFinding.Confidence.SUSPECTED,CompatibilityFindings.all().stream().filter(f->f.id().startsWith("mixin-injector:")).findFirst().orElseThrow().confidence());
 }
 /** Sugar is not modelled, so a zero-reference required handler cannot be CONFIRMED — but it must not vanish either. */
 @Test void anUnmodelledRequiredHandlerWithNoVisibleAttachmentIsSuspected() {
  config(1);remember(sugared(INJECT));observe(target(false,true,"handler$000$probe","()V"));
  assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
  CompatibilityFinding injector=CompatibilityFindings.all().stream().filter(f->f.id().startsWith("mixin-injector:")).findFirst().orElseThrow();
  assertEquals(CompatibilityFinding.Confidence.SUSPECTED,injector.confidence());assertTrue(injector.required());assertTrue(injector.evidence().contains("final handler references=0"),injector.evidence().toString());
 }
 /** An expression annotation changes where an @Inject lands, not that it calls its handler directly. */
 @Test void anExpressionPlacedInjectIsStillProvedMissing() {
  config(1);ClassNode n=mixin(-1,false,List.of(TARGET));n.methods.getFirst().visibleAnnotations.add(new AnnotationNode("Lcom/llamalad7/mixinextras/expression/Expression;"));
  remember(n);observe(target(false,true,"handler$000$probe","()V"));
  assertEquals(1,CompatibilityFindings.confirmedRequired().size());
 }
 /** Native InjectionInfo applies defaultRequire only outside a named @Group; the group counts its members. */
 @Test void aGroupMemberWithoutItsOwnRequireOwesNothingIndividually() {
  setup(1,-1,true,List.of(TARGET));observe(target(false,true,"handler$000$probe","()V"));
  assertTrue(CompatibilityFindings.all().stream().noneMatch(f->f.id().startsWith("mixin-injector:")),CompatibilityFindings.all().toString());
 }
 @Test void explicitOptionalZeroDoesNotBecomeNecessaryFailure() {
  setup(1,0,false,List.of(TARGET));suspect();observe(target(false,true,"handler$000$probe","()V"));
  assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());assertEquals(CompatibilityFinding.Confidence.RESOLVED,whole().confidence());
 }
 @Test void missingDefaultMeansZeroAsInNativeMixin() {
  config(null);remember(-1,false,List.of(TARGET));suspect();observe(target(false,true,"handler$000$probe","()V"));
  assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());assertEquals(CompatibilityFinding.Confidence.RESOLVED,whole().confidence());
 }
 @Test void finalAdapterAttachmentDischargesSuspicion() {
  setup(1,-1,false,List.of(TARGET));suspect();observe(target(true,true,"handler$000$probe","()V"));
  assertEquals(CompatibilityFinding.Confidence.RESOLVED,whole().confidence());assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
 }
 @Test void aPluginDecliningTheMixinDoesNotLookLikeZeroInjection() {
  setup(1,-1,false,List.of(TARGET));suspect();MixinCompatibility.resolve(CONFIG,MIXIN,"plugin deliberately declined");
  observe(target(false,false,"handler$000$probe","()V"));assertEquals(CompatibilityFinding.Confidence.RESOLVED,whole().confidence());assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
 }
 @Test void groupedAlternativesRemainUncertain() {
  setup(1,-1,true,List.of(TARGET));suspect();observe(target(false,true,"handler$000$probe","()V"));
  assertEquals(CompatibilityFinding.Confidence.SUSPECTED,whole().confidence());assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
 }
 @Test void unknownRenamingAndDifferentDescriptorsCannotProveLossOrRecovery() {
  setup(1,-1,false,List.of(TARGET));suspect();observe(target(true,true,"handler$000$probe","(I)V"));
  assertEquals(CompatibilityFinding.Confidence.SUSPECTED,whole().confidence());assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
 }
 /** A plugin config's preflight row is written at the load report, often after the target was already defined. */
 @Test void aHeldBackSuspicionArrivingAfterAFullyAttachedDefinitionIsDischarged() {
  setup(1,-1,false,List.of(TARGET));
  try {
   assertTrue(PluginDeclinedMixins.defer(CONFIG,"example.NoInstancePlugin","ProbeMixin",MIXIN,List.of(TARGET),"preflight unresolved anchors",
     CompatibilityFinding.Confidence.SUSPECTED,true,List.of("probe")));
   assertTrue(PluginDeclinedMixins.defer(MixinCompatibility.driftId(CONFIG,MIXIN),CONFIG,"example.NoInstancePlugin","ProbeMixin",MIXIN,
     List.of(TARGET),"drifted target",CompatibilityFinding.Confidence.SUSPECTED,true,List.of("@Mixin target Target")));
   observe(target(true,true,"handler$000$probe","()V"));
   PluginDeclinedMixins.resolve();
   assertEquals(CompatibilityFinding.Confidence.RESOLVED,whole().confidence());
   assertEquals(CompatibilityFinding.Confidence.SUSPECTED,CompatibilityFindings.all().stream()
     .filter(f->f.id().equals(MixinCompatibility.driftId(CONFIG,MIXIN))).findFirst().orElseThrow().confidence(),
     "attachment never answers a drifted target");
  } finally { PluginDeclinedMixins.reset(); }
 }
 @Test void aHeldBackSuspicionIsNotDischargedByAnIncompleteObservation() {
  setup(1,-1,false,List.of(TARGET,"game.Other"));
  try {
   assertTrue(PluginDeclinedMixins.defer(CONFIG,"example.NoInstancePlugin","ProbeMixin",MIXIN,List.of(TARGET,"game.Other"),
     "preflight unresolved anchors",CompatibilityFinding.Confidence.SUSPECTED,true,List.of("probe")));
   observe(target(true,true,"handler$000$probe","()V"));
   PluginDeclinedMixins.resolve();
   assertEquals(CompatibilityFinding.Confidence.SUSPECTED,whole().confidence());
  } finally { PluginDeclinedMixins.reset(); }
 }
 @Test void otherTargetsMustAlsoBeObservedBeforeResolvingWholeMixin() {
  setup(1,-1,false,List.of(TARGET,"game.Other"));suspect();observe(target(true,true,"handler$000$probe","()V"));
  assertEquals(CompatibilityFinding.Confidence.SUSPECTED,whole().confidence());
 }
 @Test void attachmentsDoNotEraseAnIndependentConfirmedApplyFailure() {
  setup(1,-1,false,List.of(TARGET));MixinCompatibility.record(CONFIG,MIXIN,"other apply failure",CompatibilityFinding.Confidence.CONFIRMED,true,List.of("failure"));
  observe(target(true,true,"handler$000$probe","()V"));assertEquals(CompatibilityFinding.Confidence.CONFIRMED,whole().confidence());
 }
 @Test void selfRecursionIsNotAnAttachmentAndMethodHandleIs() {
  setup(1,-1,false,List.of(TARGET));ClassNode target=target(false,true,"handler$000$probe","()V");
  target.methods.getFirst().instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC,"game/Target","handler$000$probe","()V",false));
  observe(target);assertEquals(1,CompatibilityFindings.confirmedRequired().size());
  MethodNode use=new MethodNode(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,"use","()V",null,null);
  use.instructions.add(new LdcInsnNode(new Handle(Opcodes.H_INVOKESTATIC,"game/Target","handler$000$probe","()V",false)));use.instructions.add(new InsnNode(Opcodes.POP));use.instructions.add(new InsnNode(Opcodes.RETURN));target.methods.add(use);
  observe(target);assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
 }
 @Test void aSecondNecessaryHandlerFailureCannotBeHiddenByTheFirstAttachment() {
  config(1);ClassNode m=mixin(-1,false,List.of(TARGET));MethodNode second=injector("second",-1,false);m.methods.add(second);FinalMixinApplications.remember(m);suspect();
  ClassNode target=target(true,true,"handler$000$probe","()V");MethodNode bad=new MethodNode(Opcodes.ACC_PRIVATE|Opcodes.ACC_STATIC,"handler$001$second","()V",null,null);bad.instructions.add(new InsnNode(Opcodes.RETURN));bad.visibleAnnotations=new ArrayList<>(List.of(annotation("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;","mixin",MIXIN)));target.methods.add(bad);
  observe(target);assertEquals(1,CompatibilityFindings.confirmedRequired().size());assertEquals(CompatibilityFinding.Confidence.SUSPECTED,whole().confidence());
 }
 @Test void aPartiallyObservedMinimumRemainsUnproven() {
  setup(2,-1,false,List.of(TARGET));suspect();observe(target(true,true,"handler$000$probe","()V"));
  assertEquals(CompatibilityFinding.Confidence.SUSPECTED,whole().confidence());assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
 }
 private static final String FUEL="net.minecraft.world.level.block.entity.FuelValues",
   BURN_STUB="(Lnet/minecraft/core/HolderLookup$Provider;Lnet/minecraft/world/flag/FeatureFlagSet;I)Lnet/minecraft/world/level/block/entity/FuelValues;",
   BURN_BODY="(Lnet/minecraft/world/level/block/entity/FuelValues$Builder;I)Lnet/minecraft/world/level/block/entity/FuelValues;";
 /** torrential's fuel hook stays on vanillaBurnTimes' stub, which only old-signature callers reach: attached, and reported as such. */
 @Test void anInjectorAttachedOnlyInsideACarrierStubIsSuspectedNotResolved() {
  config(1);remember(-1,false,List.of(FUEL));
  observeFuel(fuel(false));
  CompatibilityFinding row=injectorRow();assertEquals(CompatibilityFinding.Confidence.SUSPECTED,row.confidence(),row.toString());
  assertTrue(row.evidence().contains("stub=vanillaBurnTimes"+BURN_STUB),row.evidence().toString());assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
 }
 @Test void aStubAttachmentIsNativeForAModWhoseCarrierKeepsThatStubAndFineWhereTheBodyIsReachedToo() {
  MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned(CONFIG,"probe",Ecosystem.NEOFORGE)));
  config(1);remember(-1,false,List.of(FUEL));observeFuel(fuel(false));
  assertFalse(stubSuspected(),"NeoForge's own FuelValues has that stub: native");
  reset();config(1);remember(-1,false,List.of(FUEL));observeFuel(fuel(true));
  assertFalse(stubSuspected(),"the body references it too");
  reset();System.setProperty(FinalMixinApplications.STUB_HOST_PROPERTY,"off");
  try{config(1);remember(-1,false,List.of(FUEL));observeFuel(fuel(false));assertFalse(stubSuspected(),"the switch");}
  finally{System.clearProperty(FinalMixinApplications.STUB_HOST_PROPERTY);}
 }
 /**
  * The table names the method a carrier stub, but the class the pipeline handed Mixin carries a full body there (the kernel put
  * the native method back): the handler attached in it is attached where the native mod's would be, not inside a stub. Where the
  * pipeline's method still only forwards, it stays a stub host.
  */
 @Test void aTableStubThePipelineHandsOverAsAFullBodyIsNoStubHost(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temporary)throws Exception{
  for(boolean restored:new boolean[]{true,false}){
   reset();
   java.nio.file.Path jar=temporary.resolve("fuel-"+restored+".jar");
   try(var out=new java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(jar))){out.putNextEntry(new java.util.zip.ZipEntry(FUEL.replace('.','/')+".class"));out.write(currentFuel(restored));out.closeEntry();}
   try(var loader=new net.forbric.kernel.classloading.ForbricClassLoader(new java.net.URL[]{jar.toUri().toURL()},getClass().getClassLoader())){
    NativeGameReferences.bind(loader);
    config(1);remember(-1,false,List.of(FUEL));observeFuel(fuel(false));
    if(restored){assertFalse(stubSuspected(),CompatibilityFindings.all().toString());assertTrue(FinalMixinApplications.discharged(MIXIN),"every injector attached");}
    else{assertTrue(stubSuspected(),"a method the pipeline still hands over as a forwarder is a stub host");assertFalse(FinalMixinApplications.discharged(MIXIN));}
   }finally{NativeGameReferences.bind(null);}
  }
 }
 /** FuelValues as the pipeline hands it to Mixin: the old-signature method a full body ({@code restored}) or a forwarder to the new one. */
 private static byte[] currentFuel(boolean restored){
  String owner=FUEL.replace('.','/'),builder=owner+"$Builder";
  ClassNode n=new ClassNode();n.visit(Opcodes.V21,Opcodes.ACC_PUBLIC,owner,null,"java/lang/Object",null);
  MethodNode stub=new MethodNode(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,"vanillaBurnTimes",BURN_STUB,null,null);var c=stub.instructions;
  c.add(new TypeInsnNode(Opcodes.NEW,builder));c.add(new InsnNode(Opcodes.DUP));c.add(new VarInsnNode(Opcodes.ALOAD,0));c.add(new VarInsnNode(Opcodes.ALOAD,1));
  c.add(new MethodInsnNode(Opcodes.INVOKESPECIAL,builder,"<init>","(Lnet/minecraft/core/HolderLookup$Provider;Lnet/minecraft/world/flag/FeatureFlagSet;)V",false));
  if(restored){c.add(new InsnNode(Opcodes.ACONST_NULL));c.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,builder,"remove","(Lnet/minecraft/tags/TagKey;)L"+builder+";",false));
   c.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,builder,"build","()L"+owner+";",false));}
  else{c.add(new VarInsnNode(Opcodes.ILOAD,2));c.add(new MethodInsnNode(Opcodes.INVOKESTATIC,owner,"vanillaBurnTimes",BURN_BODY,false));}
  c.add(new InsnNode(Opcodes.ARETURN));n.methods.add(stub);
  MethodNode body=new MethodNode(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,"vanillaBurnTimes",BURN_BODY,null,null);body.instructions.add(new InsnNode(Opcodes.ACONST_NULL));body.instructions.add(new InsnNode(Opcodes.ARETURN));n.methods.add(body);
  ClassWriter w=new ClassWriter(ClassWriter.COMPUTE_MAXS);n.accept(w);return w.toByteArray();
 }
 /** The final FuelValues: vanillaBurnTimes' three-argument stub calls the merged handler; with {@code alsoBody}, so does the body. */
 private ClassNode fuel(boolean alsoBody){ClassNode n=target(false,true,"handler$000$probe","()V");n.name=FUEL.replace('.','/');
  for(String desc:alsoBody?List.of(BURN_STUB,BURN_BODY):List.of(BURN_STUB)){MethodNode m=new MethodNode(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,"vanillaBurnTimes",desc,null,null);
   m.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,n.name,"handler$000$probe","()V",false));m.instructions.add(new InsnNode(Opcodes.ACONST_NULL));m.instructions.add(new InsnNode(Opcodes.ARETURN));n.methods.add(m);}
  return n;}
 private void observeFuel(ClassNode n){ClassWriter w=new ClassWriter(0);n.accept(w);FinalMixinApplications.observe(FUEL,w.toByteArray(),(mixin,name,desc)->List.of(new FinalMixinApplications.Renamed("handler$000$probe",desc)));}
 private boolean stubSuspected(){return CompatibilityFindings.all().stream().anyMatch(f->f.id().startsWith("mixin-injector:")&&f.confidence()==CompatibilityFinding.Confidence.SUSPECTED);}
 private CompatibilityFinding injectorRow(){return CompatibilityFindings.all().stream().filter(f->f.id().startsWith("mixin-injector:")).findFirst().orElseThrow();}
 private void setup(Integer minimum,int require,boolean group,List<String> targets){config(minimum);remember(require,group,targets);}
 private void config(Integer minimum){config(minimum,true);}
 private void config(Integer minimum,boolean required){String json="{\"required\":"+required+",\"package\":\"example\",\"mixins\":[\"ProbeMixin\"]"+(minimum==null?"":",\"injectors\":{\"defaultRequire\":"+minimum+"}")+"}";MixinCompatibility.rememberOriginalConfig(CONFIG,json.getBytes(java.nio.charset.StandardCharsets.UTF_8));}
 private void remember(int require,boolean group,List<String> targets){FinalMixinApplications.remember(mixin(require,group,targets));}
 private static final String INJECT="Lorg/spongepowered/asm/mixin/injection/Inject;",WRAP_OPERATION="Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;",MODIFY_EXPRESSION_VALUE="Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;";
 private ClassNode extras(String desc){ClassNode n=mixin(-1,false,List.of(TARGET));n.methods.getFirst().visibleAnnotations=new ArrayList<>(List.of(new AnnotationNode(desc)));return n;}
 private void remember(ClassNode mixin){FinalMixinApplications.remember(mixin);}
 private ClassNode sugared(String desc){ClassNode n=mixin(-1,false,List.of(TARGET));MethodNode m=n.methods.getFirst();m.visibleAnnotations=new ArrayList<>(List.of(new AnnotationNode(desc)));
  m.invisibleParameterAnnotations=new List[]{new ArrayList<>(List.of(new AnnotationNode("Lcom/llamalad7/mixinextras/sugar/Local;")))};return n;}
 private ClassNode mixin(int require,boolean group,List<String> targets){ClassNode n=new ClassNode();n.name=MIXIN.replace('.','/');n.visibleAnnotations=List.of(annotation("Lorg/spongepowered/asm/mixin/Mixin;","targets",targets));n.methods.add(injector("probe",require,group));return n;}
 private MethodNode injector(String name,int require,boolean group){MethodNode m=new MethodNode(Opcodes.ACC_PRIVATE|Opcodes.ACC_STATIC,name,"()V",null,null);m.visibleAnnotations=new ArrayList<>(List.of(annotation("Lorg/spongepowered/asm/mixin/injection/Inject;","require",require)));if(group)m.visibleAnnotations.add(annotation("Lorg/spongepowered/asm/mixin/injection/Group;","name","alternatives"));return m;}
 private ClassNode target(boolean call,boolean merged,String name,String desc){ClassNode n=new ClassNode();n.version=Opcodes.V21;n.name=TARGET.replace('.','/');n.superName="java/lang/Object";n.access=Opcodes.ACC_PUBLIC;MethodNode h=new MethodNode(Opcodes.ACC_PRIVATE|Opcodes.ACC_STATIC,name,desc,null,null);h.instructions.add(new InsnNode(Opcodes.RETURN));if(merged)h.visibleAnnotations=List.of(annotation("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;","mixin",MIXIN));n.methods.add(h);if(call){MethodNode m=new MethodNode(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,"caller","()V",null,null);m.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,n.name,name,desc,false));m.instructions.add(new InsnNode(Opcodes.RETURN));n.methods.add(m);}return n;}
 private void observe(ClassNode n){ClassWriter w=new ClassWriter(0);n.accept(w);FinalMixinApplications.observe(TARGET,w.toByteArray(),(mixin,name,desc)->List.of(new FinalMixinApplications.Renamed(name.equals("second")?"handler$001$second":"handler$000$probe",desc)));}
 private void suspect(){MixinCompatibility.record(CONFIG,MIXIN,"preflight unresolved anchors",CompatibilityFinding.Confidence.SUSPECTED,true,List.of("probe"));}
 private CompatibilityFinding whole(){return CompatibilityFindings.all().stream().filter(f->f.id().equals(MixinCompatibility.id(CONFIG,MIXIN))).findFirst().orElseThrow();}
 private static boolean calls(MethodNode method,String owner,String name){for(AbstractInsnNode i:method.instructions)if(i instanceof MethodInsnNode c&&c.owner.equals(owner)&&c.name.equals(name))return true;return false;}
 private static byte[] fabricApiResource(String module,String name)throws Exception{
  java.nio.file.Path api=TestFixtures.fabricApi();TestFixtures.require(Fixture.STAGED,java.nio.file.Files.isRegularFile(api),"actual Fabric API fixture required");
  try(java.util.zip.ZipFile z=new java.util.zip.ZipFile(api.toFile())){
   java.util.zip.ZipEntry e=z.stream().filter(x->x.getName().startsWith("META-INF/jars/"+module+"-")).findFirst().orElseThrow();
   try(java.util.zip.ZipInputStream inner=new java.util.zip.ZipInputStream(z.getInputStream(e))){for(java.util.zip.ZipEntry entry;(entry=inner.getNextEntry())!=null;)if(entry.getName().equals(name))return inner.readAllBytes();}
  }
  throw new AssertionError("actual resource not found: "+name);
 }
 private static AnnotationNode annotation(String desc,String key,Object value){AnnotationNode a=new AnnotationNode(desc);a.values=new ArrayList<>(List.of(key,value));return a;}
}
