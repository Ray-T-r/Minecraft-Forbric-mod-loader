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
@org.junit.jupiter.api.extension.ExtendWith(net.forbric.kernel.mixin.VanillaLambdaReference.class)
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
 /** Part B: when every target of a remembered Plan has been defined and none carries any @MixinMerged from that mixin,
  * the ledger records a SUSPECTED 'did not apply' row rather than staying silent. */
 @Test void aRememberedMixinThatNeverMergedIntoItsObservedTargetsIsSuspected() {
  setup(1,-1,false,List.of(TARGET));
  observe(target(false,false,"handler$000$probe","()V"));
  CompatibilityFinding row=CompatibilityFindings.all().stream()
    .filter(f->f.id().equals(MixinCompatibility.id(CONFIG,MIXIN))).findFirst()
    .orElseThrow(()->new AssertionError("expected did-not-apply finding; got "+CompatibilityFindings.all()));
  assertEquals(CompatibilityFinding.Confidence.SUSPECTED,row.confidence(),row.toString());
  assertTrue(row.detail().contains("did not apply"),row.detail());
  assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());
 }
 /** Part C: an @Overwrite whose target method does not carry @MixinMerged from this mixin is reported as SUSPECTED,
  * including pure @Overwrite mixins (no fake helper), superseded @Overwrites, multi-target misses, and uncalled @Overwrites. */
 @Test void anUnappliedOrUncalledOverwriteIsRecordedInTheLedger() {
  config(1);ClassNode m=new ClassNode();m.name=MIXIN.replace('.','/');
  m.visibleAnnotations=List.of(annotation("Lorg/spongepowered/asm/mixin/Mixin;","targets",List.of(TARGET)));
  MethodNode ow=new MethodNode(Opcodes.ACC_PUBLIC,"compute","()I",null,null);
  ow.visibleAnnotations=new ArrayList<>(List.of(new AnnotationNode("Lorg/spongepowered/asm/mixin/Overwrite;")));
  ow.instructions.add(new InsnNode(Opcodes.ICONST_1));ow.instructions.add(new InsnNode(Opcodes.IRETURN));
  m.methods.add(ow);
  FinalMixinApplications.remember(m);
  // Pure @Overwrite failure: target has NO @MixinMerged at all (no fake helper$000).
  ClassNode t=new ClassNode();t.version=Opcodes.V21;t.access=Opcodes.ACC_PUBLIC;t.name=TARGET.replace('.','/');t.superName="java/lang/Object";
  MethodNode plain=new MethodNode(Opcodes.ACC_PUBLIC,"compute","()I",null,null);
  plain.instructions.add(new InsnNode(Opcodes.ICONST_0));plain.instructions.add(new InsnNode(Opcodes.IRETURN));
  t.methods.add(plain);
  observe(t);
  CompatibilityFinding row=CompatibilityFindings.all().stream()
    .filter(f->f.id().startsWith("mixin-overwrite:")).findFirst()
    .orElseThrow(()->new AssertionError("expected pure @Overwrite finding; got "+CompatibilityFindings.all()));
  assertEquals(CompatibilityFinding.Confidence.SUSPECTED,row.confidence(),row.toString());
  assertFalse(row.required());
  assertTrue(row.detail().contains("did not replace"),row.detail());
  assertTrue(CompatibilityFindings.confirmedRequired().isEmpty());

  // Pure @Overwrite superseded by another mixin (still no fake helper$000).
  reset();config(1);FinalMixinApplications.remember(m);
  ClassNode superseded=new ClassNode();superseded.version=Opcodes.V21;superseded.access=Opcodes.ACC_PUBLIC;superseded.name=TARGET.replace('.','/');superseded.superName="java/lang/Object";
  MethodNode otherOw=new MethodNode(Opcodes.ACC_PUBLIC,"compute","()I",null,null);
  otherOw.visibleAnnotations=List.of(annotation("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;","mixin","other.WinnerMixin"));
  otherOw.instructions.add(new InsnNode(Opcodes.ICONST_2));otherOw.instructions.add(new InsnNode(Opcodes.IRETURN));
  superseded.methods.add(otherOw);
  observe(superseded);
  CompatibilityFinding supRow=CompatibilityFindings.all().stream()
    .filter(f->f.id().startsWith("mixin-overwrite:")).findFirst()
    .orElseThrow(()->new AssertionError("expected superseded @Overwrite finding; got "+CompatibilityFindings.all()));
  assertEquals(CompatibilityFinding.Confidence.SUSPECTED,supRow.confidence(),supRow.toString());
  assertTrue(supRow.detail().contains("superseded by other.WinnerMixin"),supRow.detail());
  assertTrue(supRow.evidence().contains("overwritten instead by other.WinnerMixin"),supRow.evidence().toString());

  // Multi-target @Overwrite [TARGET, game.SecondTarget]: merges on TARGET first, then superseded on game.SecondTarget.
  reset();config(1);
  String secondTarget="game.SecondTarget";
  ClassNode multi=new ClassNode();multi.name=MIXIN.replace('.','/');
  multi.visibleAnnotations=List.of(annotation("Lorg/spongepowered/asm/mixin/Mixin;","targets",List.of(TARGET,secondTarget)));
  multi.methods.add(ow);
  FinalMixinApplications.remember(multi);
  ClassNode firstMerged=new ClassNode();firstMerged.version=Opcodes.V21;firstMerged.access=Opcodes.ACC_PUBLIC;firstMerged.name=TARGET.replace('.','/');firstMerged.superName="java/lang/Object";
  MethodNode firstOw=new MethodNode(Opcodes.ACC_PUBLIC,"compute","()I",null,null);
  firstOw.visibleAnnotations=List.of(annotation("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;","mixin",MIXIN));
  firstOw.instructions.add(new InsnNode(Opcodes.ICONST_1));firstOw.instructions.add(new InsnNode(Opcodes.IRETURN));
  firstMerged.methods.add(firstOw);
  observe(firstMerged);
  ClassNode secondLost=new ClassNode();secondLost.version=Opcodes.V21;secondLost.access=Opcodes.ACC_PUBLIC;secondLost.name=secondTarget.replace('.','/');secondLost.superName="java/lang/Object";
  MethodNode secondOther=new MethodNode(Opcodes.ACC_PUBLIC,"compute","()I",null,null);
  secondOther.visibleAnnotations=List.of(annotation("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;","mixin","other.WinnerMixin"));
  secondOther.instructions.add(new InsnNode(Opcodes.ICONST_3));secondOther.instructions.add(new InsnNode(Opcodes.IRETURN));
  secondLost.methods.add(secondOther);
  ClassWriter sw=new ClassWriter(0);secondLost.accept(sw);
  FinalMixinApplications.observe(secondTarget,sw.toByteArray(),(mx,name,desc)->List.of(new FinalMixinApplications.Renamed(name,desc)));
  CompatibilityFinding secondRow=CompatibilityFindings.all().stream()
    .filter(f->f.id().startsWith("mixin-overwrite:")&&f.id().endsWith("@"+secondTarget)).findFirst()
    .orElseThrow(()->new AssertionError("expected multi-target @Overwrite finding on "+secondTarget+"; got "+CompatibilityFindings.all()));
  assertEquals(CompatibilityFinding.Confidence.SUSPECTED,secondRow.confidence(),secondRow.toString());
  assertTrue(secondRow.detail().contains("superseded by other.WinnerMixin"),secondRow.detail());

  // Positive control: compute()I carries @MixinMerged(mixin=MIXIN) -> no overwrite finding.
  reset();config(1);FinalMixinApplications.remember(m);suspect();
  ClassNode replaced=target(false,false,"helper$000","()V");replaced.methods.clear();
  MethodNode mergedOw=new MethodNode(Opcodes.ACC_PUBLIC,"compute","()I",null,null);
  mergedOw.visibleAnnotations=List.of(annotation("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;","mixin",MIXIN));
  mergedOw.instructions.add(new InsnNode(Opcodes.ICONST_1));mergedOw.instructions.add(new InsnNode(Opcodes.IRETURN));
  replaced.methods.add(mergedOw);
  observe(replaced);
  assertTrue(CompatibilityFindings.all().stream().noneMatch(f->f.id().startsWith("mixin-overwrite:")),CompatibilityFindings.all().toString());
  assertEquals(CompatibilityFinding.Confidence.RESOLVED,whole().confidence());

  // Uncalled @Overwrite: Hud.extractHotbarAndDecorations overwritten by this mixin, nothing calls it.
  reset();
  String hud="net.minecraft.client.gui.Hud",hudDesc="(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/client/DeltaTracker;)V";
  config(1);ClassNode hudMixin=new ClassNode();hudMixin.name=MIXIN.replace('.','/');
  hudMixin.visibleAnnotations=List.of(annotation("Lorg/spongepowered/asm/mixin/Mixin;","targets",List.of(hud)));
  MethodNode hudOw=new MethodNode(Opcodes.ACC_PUBLIC,"extractHotbarAndDecorations",hudDesc,null,null);
  hudOw.visibleAnnotations=new ArrayList<>(List.of(new AnnotationNode("Lorg/spongepowered/asm/mixin/Overwrite;")));
  hudOw.instructions.add(new InsnNode(Opcodes.RETURN));
  hudMixin.methods.add(hudOw);
  FinalMixinApplications.remember(hudMixin);
  ClassNode hudNode=new ClassNode();hudNode.version=Opcodes.V21;hudNode.access=Opcodes.ACC_PUBLIC;hudNode.name=hud.replace('.','/');hudNode.superName="java/lang/Object";
  MethodNode hudMerged=new MethodNode(Opcodes.ACC_PUBLIC,"extractHotbarAndDecorations",hudDesc,null,null);
  hudMerged.visibleAnnotations=List.of(annotation("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;","mixin",MIXIN));
  hudMerged.instructions.add(new InsnNode(Opcodes.RETURN));
  hudNode.methods.add(hudMerged);
  ClassWriter hw=new ClassWriter(0);hudNode.accept(hw);
  FinalMixinApplications.observe(hud,hw.toByteArray(),(mx,name,desc)->List.of(new FinalMixinApplications.Renamed(name,desc)));
  CompatibilityFinding deadOw=CompatibilityFindings.all().stream()
    .filter(f->f.id().startsWith("mixin-overwrite:")).findFirst()
    .orElseThrow(()->new AssertionError("expected uncalled @Overwrite finding; got "+CompatibilityFindings.all()));
  assertEquals(CompatibilityFinding.Confidence.SUSPECTED,deadOw.confidence(),deadOw.toString());
  assertTrue(deadOw.detail().contains("never runs"),deadOw.detail());
 }
 /** Part D: an understood injector whose @At finds 2 INVOKE sites natively and only 1 here is reported as SUSPECTED
  * even though its handler attached once; and a name-only selector binding a different overload is reported too. */
 @Test void pointSetCardinalityAndOverloadMismatchAreReportedAsSuspected(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temporary) throws Exception {
  String targetInternal=TARGET.replace('.','/');
  ClassNode nativeClass=pingTarget(targetInternal,2);
  byte[] currentBytes=classBytes(pingTarget(targetInternal,1));
  java.nio.file.Path jar=temporary.resolve("current-point.jar");
  try(var out=new java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(jar))){
   out.putNextEntry(new java.util.zip.ZipEntry(targetInternal+".class"));out.write(currentBytes);out.closeEntry();
  }
  try(var loader=new net.forbric.kernel.classloading.ForbricClassLoader(new java.net.URL[]{jar.toUri().toURL()},getClass().getClassLoader())){
   NativeGameReferences.bind(loader);
   NativeGameReferences.referenceForTest((eco,owner)->targetInternal.equals(owner)?nativeClass:null);
   config(1);
   ClassNode m=new ClassNode();m.name=MIXIN.replace('.','/');
   m.visibleAnnotations=List.of(annotation("Lorg/spongepowered/asm/mixin/Mixin;","targets",List.of(TARGET)));
   MethodNode h=new MethodNode(Opcodes.ACC_PRIVATE|Opcodes.ACC_STATIC,"probe","(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",null,null);
   AnnotationNode at=new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
   at.values=new ArrayList<>(List.of("value","INVOKE","target","Lgame/Helper;ping()V","ordinal",0));
   AnnotationNode inj=new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");
   inj.values=new ArrayList<>(List.of("method",List.of("run()V"),"at",List.of(at)));
   h.visibleAnnotations=new ArrayList<>(List.of(inj));
   m.methods.add(h);
   FinalMixinApplications.remember(m);
   ClassNode woven=target(true,true,"handler$000$probe",h.desc);
   ClassWriter w=new ClassWriter(0);woven.accept(w);
   FinalMixinApplications.observe(TARGET,w.toByteArray(),(mx,name,desc)->List.of(new FinalMixinApplications.Renamed("handler$000$probe",desc)));
   CompatibilityFinding row=CompatibilityFindings.all().stream()
     .filter(f->f.id().startsWith("mixin-injector:")).findFirst()
     .orElseThrow(()->new AssertionError("expected point-set divergence finding; got "+CompatibilityFindings.all()));
   assertEquals(CompatibilityFinding.Confidence.SUSPECTED,row.confidence(),row.toString());
   assertFalse(row.required());
   assertTrue(row.detail().contains("binds 2 sites natively, 1 here"),row.detail());

   // Name-only selector binding another overload: native has work(I)V first, current has work(Ljava/lang/String;)V first.
   reset();
   ClassNode nativeOverload=overloadTarget(targetInternal,"(I)V","(Ljava/lang/String;)V");
   byte[] currentOverload=classBytes(overloadTarget(targetInternal,"(Ljava/lang/String;)V","(I)V"));
   java.nio.file.Path jar2=temporary.resolve("current-overload.jar");
   try(var out=new java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(jar2))){
    out.putNextEntry(new java.util.zip.ZipEntry(targetInternal+".class"));out.write(currentOverload);out.closeEntry();
   }
   try(var loader2=new net.forbric.kernel.classloading.ForbricClassLoader(new java.net.URL[]{jar2.toUri().toURL()},getClass().getClassLoader())){
    NativeGameReferences.bind(loader2);
    NativeGameReferences.referenceForTest((eco,owner)->targetInternal.equals(owner)?nativeOverload:null);
    config(1);
    ClassNode m2=new ClassNode();m2.name=MIXIN.replace('.','/');
    m2.visibleAnnotations=List.of(annotation("Lorg/spongepowered/asm/mixin/Mixin;","targets",List.of(TARGET)));
    MethodNode h2=new MethodNode(Opcodes.ACC_PRIVATE|Opcodes.ACC_STATIC,"probe","(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",null,null);
    AnnotationNode at2=new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
    at2.values=new ArrayList<>(List.of("value","HEAD"));
    AnnotationNode inj2=new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");
    inj2.values=new ArrayList<>(List.of("method",List.of("work"),"at",List.of(at2)));
    h2.visibleAnnotations=new ArrayList<>(List.of(inj2));
    m2.methods.add(h2);
    FinalMixinApplications.remember(m2);
    ClassNode woven2=target(true,true,"handler$000$probe",h2.desc);
    ClassWriter w2=new ClassWriter(0);woven2.accept(w2);
    FinalMixinApplications.observe(TARGET,w2.toByteArray(),(mx,name,desc)->List.of(new FinalMixinApplications.Renamed("handler$000$probe",desc)));
    CompatibilityFinding row2=CompatibilityFindings.all().stream()
      .filter(f->f.id().startsWith("mixin-injector:")).findFirst()
      .orElseThrow(()->new AssertionError("expected overload-mismatch finding; got "+CompatibilityFindings.all()));
    assertEquals(CompatibilityFinding.Confidence.SUSPECTED,row2.confidence(),row2.toString());
    assertTrue(row2.detail().contains("name-only selector binds another overload"),row2.detail());
   }

   // Positive controls: (a) matching native/current counts (2 vs 2) -> ATTACHED, zero findings;
   // (b) a point already marked by CurrentBodyOrdinals -> treated as consistent, zero findings.
   reset();
   byte[] matchingBytes=classBytes(pingTarget(targetInternal,2));
   java.nio.file.Path jar3=temporary.resolve("current-match.jar");
   try(var out=new java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(jar3))){
    out.putNextEntry(new java.util.zip.ZipEntry(targetInternal+".class"));out.write(matchingBytes);out.closeEntry();
   }
   try(var loader3=new net.forbric.kernel.classloading.ForbricClassLoader(new java.net.URL[]{jar3.toUri().toURL()},getClass().getClassLoader())){
    NativeGameReferences.bind(loader3);
    NativeGameReferences.referenceForTest((eco,owner)->targetInternal.equals(owner)?nativeClass:null);
    config(1);FinalMixinApplications.remember(m);
    FinalMixinApplications.observe(TARGET,w.toByteArray(),(mx,name,desc)->List.of(new FinalMixinApplications.Renamed("handler$000$probe",desc)));
    assertTrue(CompatibilityFindings.all().isEmpty(),"matching 2-vs-2 site count must stay ATTACHED: "+CompatibilityFindings.all());
   }
   reset();
   NativeGameReferences.bind(loader);
   NativeGameReferences.referenceForTest((eco,owner)->targetInternal.equals(owner)?nativeClass:null);
   config(1);CurrentBodyOrdinals.mark(h);FinalMixinApplications.remember(m);
   FinalMixinApplications.observe(TARGET,w.toByteArray(),(mx,name,desc)->List.of(new FinalMixinApplications.Renamed("handler$000$probe",desc)));
   assertTrue(CompatibilityFindings.all().isEmpty(),"CurrentBodyOrdinals-repaired point must stay ATTACHED: "+CompatibilityFindings.all());
  } finally {
   NativeGameReferences.referenceForTest(null);
   NativeGameReferences.bind(null);
  }
 }
 /** Major #1a: a single method whose descriptor changed (e.g., NeoForge added a parameter to a lambda) is NOT an
  * overload misbind, whereas prepending a second overload while the native descriptor still exists IS one. */
 @Test void singleMethodWithChangedDescriptorIsNotAnOverloadMismatch(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temporary) throws Exception {
  String targetInternal=TARGET.replace('.','/');
  ClassNode nativeSingle=singleMethodTarget(targetInternal,"lambda$addMainPass$0","(I)V");
  byte[] currentSingle=classBytes(singleMethodTarget(targetInternal,"lambda$addMainPass$0","(IZ)V"));
  java.nio.file.Path jar=temporary.resolve("single-desc-change.jar");
  try(var out=new java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(jar))){
   out.putNextEntry(new java.util.zip.ZipEntry(targetInternal+".class"));out.write(currentSingle);out.closeEntry();
  }
  try(var loader=new net.forbric.kernel.classloading.ForbricClassLoader(new java.net.URL[]{jar.toUri().toURL()},getClass().getClassLoader())){
   NativeGameReferences.bind(loader);
   NativeGameReferences.referenceForTest((eco,owner)->targetInternal.equals(owner)?nativeSingle:null);
   config(1);
   ClassNode m=new ClassNode();m.name=MIXIN.replace('.','/');
   m.visibleAnnotations=List.of(annotation("Lorg/spongepowered/asm/mixin/Mixin;","targets",List.of(TARGET)));
   MethodNode h=new MethodNode(Opcodes.ACC_PRIVATE|Opcodes.ACC_STATIC,"probe","(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",null,null);
   AnnotationNode at=new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");at.values=new ArrayList<>(List.of("value","HEAD"));
   AnnotationNode inj=new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");inj.values=new ArrayList<>(List.of("method",List.of("lambda$addMainPass$0"),"at",List.of(at)));
   h.visibleAnnotations=new ArrayList<>(List.of(inj));m.methods.add(h);
   FinalMixinApplications.remember(m);
   ClassNode woven=target(true,true,"handler$000$probe",h.desc);
   ClassWriter w=new ClassWriter(0);woven.accept(w);
   FinalMixinApplications.observe(TARGET,w.toByteArray(),(mx,name,desc)->List.of(new FinalMixinApplications.Renamed("handler$000$probe",desc)));
   assertTrue(CompatibilityFindings.all().isEmpty(),"single method with changed descriptor must not be reported as overload misbind: "+CompatibilityFindings.all());
  } finally {
   NativeGameReferences.referenceForTest(null);
   NativeGameReferences.bind(null);
  }

  // VANILLA_BODY twin appended by VanillaMemberTwinInjector beside NeoForge's live method (GuiRenderer.preparePictureInPictureState).
  reset();
  String guiInternal="net/minecraft/client/gui/render/GuiRenderer",guiDotted=guiInternal.replace('/','.');
  String pipNat="(Lnet/minecraft/client/renderer/state/gui/pip/PictureInPictureRenderState;I)V";
  String pipLive="(Lnet/minecraft/client/renderer/state/gui/pip/PictureInPictureRenderState;IZ)Z";
  ClassNode guiNative=singleMethodTarget(guiInternal,"preparePictureInPictureState",pipNat);
  ClassNode guiCurrent=singleMethodTarget(guiInternal,"preparePictureInPictureState",pipLive);
  MethodNode twinCopy=new MethodNode(Opcodes.ACC_PRIVATE,"preparePictureInPictureState",pipNat,null,null);
  twinCopy.instructions.add(new InsnNode(Opcodes.RETURN));guiCurrent.methods.add(twinCopy);
  java.nio.file.Path jarTwin=temporary.resolve("gui-twin.jar");
  try(var out=new java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(jarTwin))){
   out.putNextEntry(new java.util.zip.ZipEntry(guiInternal+".class"));out.write(classBytes(guiCurrent));out.closeEntry();
  }
  try(var loaderTwin=new net.forbric.kernel.classloading.ForbricClassLoader(new java.net.URL[]{jarTwin.toUri().toURL()},getClass().getClassLoader())){
   NativeGameReferences.bind(loaderTwin);
   NativeGameReferences.referenceForTest((eco,owner)->guiInternal.equals(owner)?guiNative:null);
   config(1);
   ClassNode mGui=new ClassNode();mGui.name=MIXIN.replace('.','/');
   mGui.visibleAnnotations=List.of(annotation("Lorg/spongepowered/asm/mixin/Mixin;","targets",List.of(guiDotted)));
   MethodNode hGui=new MethodNode(Opcodes.ACC_PRIVATE|Opcodes.ACC_STATIC,"probe","(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",null,null);
   AnnotationNode atGui=new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");atGui.values=new ArrayList<>(List.of("value","HEAD"));
   AnnotationNode injGui=new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");injGui.values=new ArrayList<>(List.of("method",List.of("preparePictureInPictureState"),"at",List.of(atGui)));
   hGui.visibleAnnotations=new ArrayList<>(List.of(injGui));mGui.methods.add(hGui);
   FinalMixinApplications.remember(mGui);
   ClassNode wovenGui=targetFor(guiInternal,true,true,"handler$000$probe",hGui.desc);
   ClassWriter wg=new ClassWriter(0);wovenGui.accept(wg);
   FinalMixinApplications.observe(guiDotted,wg.toByteArray(),(mx,name,desc)->List.of(new FinalMixinApplications.Renamed("handler$000$probe",desc)));
   assertTrue(CompatibilityFindings.all().isEmpty(),"live method beside VanillaMemberTwinInjector VANILLA_BODY twin must not be flagged as overload misbind: "+CompatibilityFindings.all());
  } finally {
   NativeGameReferences.referenceForTest(null);
   NativeGameReferences.bind(null);
  }
 }
 /** Major #1b: VanillaEarlyReturns splits (with or without MixinNativeTail) and kernel guard returns produce no Part D false positives. */
 @Test void vanillaEarlyReturnsAndKernelGuardReturnProduceNoPointSetDivergence(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temporary) throws Exception {
  String foldedInternal="net/forbric/kernel/transform/VanillaEarlyReturnsTest$Folded";
  String foldedDotted=foldedInternal.replace('/','.');
  ClassNode nativeFolded=readClassResource(foldedInternal);
  ClassNode splitCurrent=readClassResource(foldedInternal);
  ClassNode vanillaRef=readClassResource("net/forbric/kernel/transform/VanillaEarlyReturnsTest$Vanilla");
  Map<String,Map<String,List<String>>> rows=new HashMap<>();
  var labelsMethod=net.forbric.kernel.transform.VanillaEarlyReturns.class.getDeclaredMethod("labels",MethodNode.class);
  labelsMethod.setAccessible(true);
  for(MethodNode vm:vanillaRef.methods) {
   if("<init>".equals(vm.name)&&"()V".equals(vm.desc))continue;
   @SuppressWarnings("unchecked") Map<String,List<String>> l=(Map<String,List<String>>)labelsMethod.invoke(null,vm);
   rows.put(vm.name+vm.desc,l);
  }
  var restoreMethod=net.forbric.kernel.transform.VanillaEarlyReturns.class.getDeclaredMethod("restore",ClassNode.class,Map.class);
  restoreMethod.setAccessible(true);
  restoreMethod.invoke(null,splitCurrent,rows);

  byte[] splitBytes=classBytes(splitCurrent);
  // Also build a class with a kernel guard early return (like DeferredStateCacheInjector on initCache()V).
  String guardInternal="game/GuardTarget";
  ClassNode nativeGuard=singleMethodTarget(guardInternal,"initCache","()V");
  ClassNode currentGuard=new ClassNode();currentGuard.visit(Opcodes.V21,Opcodes.ACC_PUBLIC,guardInternal,null,"java/lang/Object",null);
  MethodNode gm=new MethodNode(Opcodes.ACC_PUBLIC,"initCache","()V",null,null);
  LabelNode compute=new LabelNode();
  gm.instructions.add(new VarInsnNode(Opcodes.ALOAD,0));
  gm.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,"net/forbric/kernel/util/KernelDeferredStateCaches","defer","(Ljava/lang/Object;)Z",false));
  gm.instructions.add(new JumpInsnNode(Opcodes.IFEQ,compute));
  gm.instructions.add(new InsnNode(Opcodes.RETURN));
  gm.instructions.add(compute);
  gm.instructions.add(new InsnNode(Opcodes.RETURN));
  currentGuard.methods.add(gm);

  java.nio.file.Path jar=temporary.resolve("early-returns.jar");
  try(var out=new java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(jar))){
   out.putNextEntry(new java.util.zip.ZipEntry(foldedInternal+".class"));out.write(splitBytes);out.closeEntry();
   out.putNextEntry(new java.util.zip.ZipEntry(guardInternal+".class"));out.write(classBytes(currentGuard));out.closeEntry();
  }
  try(var loader=new net.forbric.kernel.classloading.ForbricClassLoader(new java.net.URL[]{jar.toUri().toURL()},getClass().getClassLoader())){
   NativeGameReferences.bind(loader);
   NativeGameReferences.referenceForTest((eco,owner)->foldedInternal.equals(owner)?nativeFolded:guardInternal.equals(owner)?nativeGuard:null);
   MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned(CONFIG,"probe",Ecosystem.NEOFORGE)));
   config(1);
   // Plain @At("RETURN") on a VanillaEarlyReturns-split NeoForge target (e.g., lambdynlights / lithium / balm).
   ClassNode m=new ClassNode();m.name=MIXIN.replace('.','/');
   m.visibleAnnotations=List.of(annotation("Lorg/spongepowered/asm/mixin/Mixin;","targets",List.of(foldedDotted)));
   MethodNode h=new MethodNode(Opcodes.ACC_PRIVATE|Opcodes.ACC_STATIC,"probe","(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",null,null);
   AnnotationNode at=new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");at.values=new ArrayList<>(List.of("value","RETURN"));
   AnnotationNode inj=new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");inj.values=new ArrayList<>(List.of("method",List.of("guard"),"at",List.of(at)));
   h.visibleAnnotations=new ArrayList<>(List.of(inj));m.methods.add(h);
   FinalMixinApplications.remember(m);
   ClassNode woven=targetFor(foldedInternal,true,true,"handler$000$probe",h.desc);
   woven.methods.getLast().instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC,foldedInternal,"handler$000$probe",h.desc,false));
   ClassWriter w=new ClassWriter(0);woven.accept(w);
   FinalMixinApplications.observe(foldedDotted,w.toByteArray(),(mx,name,desc)->List.of(new FinalMixinApplications.Renamed("handler$000$probe",desc)));
   assertTrue(CompatibilityFindings.all().isEmpty(),"VanillaEarlyReturns split must not produce Part D finding: "+CompatibilityFindings.all());

   // Kernel guard early return (DeferredStateCacheInjector shape) with plain @At("RETURN").
   reset();
   MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned(CONFIG,"probe",Ecosystem.NEOFORGE)));
   config(1);
   ClassNode mGuard=new ClassNode();mGuard.name=MIXIN.replace('.','/');
   mGuard.visibleAnnotations=List.of(annotation("Lorg/spongepowered/asm/mixin/Mixin;","targets",List.of("game.GuardTarget")));
   MethodNode hGuard=new MethodNode(Opcodes.ACC_PRIVATE|Opcodes.ACC_STATIC,"probe","(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",null,null);
   AnnotationNode atGuard=new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");atGuard.values=new ArrayList<>(List.of("value","RETURN"));
   AnnotationNode injGuard=new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");injGuard.values=new ArrayList<>(List.of("method",List.of("initCache()V"),"at",List.of(atGuard)));
   hGuard.visibleAnnotations=new ArrayList<>(List.of(injGuard));mGuard.methods.add(hGuard);
   FinalMixinApplications.remember(mGuard);
   ClassNode wovenGuard=targetFor(guardInternal,true,true,"handler$000$probe",hGuard.desc);
   wovenGuard.methods.getLast().instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC,guardInternal,"handler$000$probe",hGuard.desc,false));
   ClassWriter wg=new ClassWriter(0);wovenGuard.accept(wg);
   FinalMixinApplications.observe("game.GuardTarget",wg.toByteArray(),(mx,name,desc)->List.of(new FinalMixinApplications.Renamed("handler$000$probe",desc)));
   assertTrue(CompatibilityFindings.all().isEmpty(),"kernel guard early return must not produce Part D finding: "+CompatibilityFindings.all());
  } finally {
   NativeGameReferences.referenceForTest(null);
   NativeGameReferences.bind(null);
  }
 }
 /** Minor #1 & #3: MixinCompatibility.reset() clears PluginDeclinedMixins config plugins, and MixinFit.pointCount rejects regex/quantified targets. */
 @Test void resetClearsPluginDeclinedConfigMappingAndPointCountRejectsPatternTargets() {
  Object declining=new Object(){ @SuppressWarnings("unused") public boolean shouldApplyMixin(String t,String m){return false;} };
  String pluginName=declining.getClass().getName();
  String json="{\"required\":true,\"package\":\"example\",\"plugin\":\""+pluginName+"\",\"mixins\":[\"ProbeMixin\"]}";
  MixinCompatibility.rememberOriginalConfig(CONFIG,json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  PluginDeclinedMixins.rememberPlugin(declining);
  assertTrue(PluginDeclinedMixins.declinesAll(CONFIG,MIXIN,List.of(TARGET)));
  MixinCompatibility.reset();
  // Even if the plugin instance is re-registered in a new session, the old config->plugin mapping must be gone.
  PluginDeclinedMixins.rememberPlugin(declining);
  assertFalse(PluginDeclinedMixins.declinesAll(CONFIG,MIXIN,List.of(TARGET)),"MixinCompatibility.reset() must clear PluginDeclinedMixins");
  PluginDeclinedMixins.reset();

  MethodNode m=pingTarget(TARGET.replace('.','/'),2).methods.getFirst();
  assertEquals(2,MixinFit.pointCount(m,"INVOKE","Lgame/Helper;ping()V",-1));
  assertEquals(-1,MixinFit.pointCount(m,"INVOKE","/ping/",-1),"regex @At target is unmodelled");
  assertEquals(-1,MixinFit.pointCount(m,"INVOKE","Lgame/Helper;ping{2}()V",-1),"quantified @At target is unmodelled");
 }
 private static ClassNode singleMethodTarget(String internal,String name,String desc){
  ClassNode n=new ClassNode();n.visit(Opcodes.V21,Opcodes.ACC_PUBLIC,internal,null,"java/lang/Object",null);
  MethodNode m=new MethodNode(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,name,desc,null,null);m.instructions.add(new InsnNode(Opcodes.RETURN));n.methods.add(m);return n;
 }
 private static ClassNode readClassResource(String internal) throws Exception {
  try(var in=FinalMixinApplicationsTest.class.getResourceAsStream("/"+internal+".class")){
   assertNotNull(in,internal);ClassNode n=new ClassNode();new ClassReader(in.readAllBytes()).accept(n,0);return n;
  }
 }
 private static ClassNode pingTarget(String internal,int pings){
  ClassNode n=new ClassNode();n.visit(Opcodes.V21,Opcodes.ACC_PUBLIC,internal,null,"java/lang/Object",null);
  MethodNode run=new MethodNode(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,"run","()V",null,null);
  for(int i=0;i<pings;i++)run.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,"game/Helper","ping","()V",false));
  run.instructions.add(new InsnNode(Opcodes.RETURN));n.methods.add(run);return n;
 }
 private static ClassNode overloadTarget(String internal,String firstDesc,String secondDesc){
  ClassNode n=new ClassNode();n.visit(Opcodes.V21,Opcodes.ACC_PUBLIC,internal,null,"java/lang/Object",null);
  for(String d:List.of(firstDesc,secondDesc)){MethodNode m=new MethodNode(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,"work",d,null,null);m.instructions.add(new InsnNode(Opcodes.RETURN));n.methods.add(m);}
  return n;
 }
 private static byte[] classBytes(ClassNode n){ClassWriter w=new ClassWriter(ClassWriter.COMPUTE_MAXS);n.accept(w);return w.toByteArray();}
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
 private ClassNode target(boolean call,boolean merged,String name,String desc){return targetFor(TARGET.replace('.','/'),call,merged,name,desc);}
 private ClassNode targetFor(String owner,boolean call,boolean merged,String name,String desc){ClassNode n=new ClassNode();n.version=Opcodes.V21;n.name=owner;n.superName="java/lang/Object";n.access=Opcodes.ACC_PUBLIC;MethodNode h=new MethodNode(Opcodes.ACC_PRIVATE|Opcodes.ACC_STATIC,name,desc,null,null);h.instructions.add(new InsnNode(Opcodes.RETURN));if(merged)h.visibleAnnotations=List.of(annotation("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;","mixin",MIXIN));n.methods.add(h);if(call){MethodNode m=new MethodNode(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,"caller","()V",null,null);m.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,n.name,name,desc,false));m.instructions.add(new InsnNode(Opcodes.RETURN));n.methods.add(m);}return n;}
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
