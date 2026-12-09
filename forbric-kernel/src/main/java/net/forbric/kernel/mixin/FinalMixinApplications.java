/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.tree.*;
import org.spongepowered.asm.mixin.transformer.ClassInfo;
import net.forbric.kernel.util.Caught;

/** Observes successful class definitions, after all adapters and Mixin. Zero standard-handler references
 * prove that handler was not attached. A reference proves attachment, not runtime execution of the feature. */
public final class FinalMixinApplications {
 private static final String PREFIX = "Lorg/spongepowered/asm/mixin/injection/";
 private static final String EXTRAS = "Lcom/llamalad7/mixinextras/";
 /** Mixin's own injectors. Every successful injection emits a direct call to the merged handler in the target class,
  * and the kernel's anchor repairs and replacement proofs are audited against them, so an unproved miss is a
  * confirmed loss. */
 private static final Set<String> STANDARD = Set.of(PREFIX+"Inject;", PREFIX+"Redirect;", PREFIX+"ModifyArg;",
   PREFIX+"ModifyArgs;", PREFIX+"ModifyConstant;", PREFIX+"ModifyVariable;");
 /** MixinExtras' injectors are built on Mixin's InjectionInfo, so require/defaultRequire mean the same thing, and
  * each successful injection is a direct call to the merged handler too: zero references still proves the handler
  * did not attach. Left out, the kernel's defaultRequire relaxation made their misses silent. What zero references
  * does not settle is whether the feature is lost. Stock fabric-api misses this way on the base in many
  * places, and the kernel supplies some of those features outside any mixin (a fuel or hopper bridge, a tooltip bridge
  * over NeoForge's appenders). None of those replacements is a
  * structural proof here yet. Confirming them would stop every dedicated server carrying fabric-api at boot, so an
  * unproved miss stays SUSPECTED. */
 private static final Set<String> EXTRAS_INJECTORS = Set.of(
   EXTRAS+"injector/ModifyExpressionValue;", EXTRAS+"injector/ModifyReturnValue;", EXTRAS+"injector/ModifyReceiver;",
   EXTRAS+"injector/WrapWithCondition;", EXTRAS+"injector/v2/WrapWithCondition;",
   EXTRAS+"injector/wrapoperation/WrapOperation;", EXTRAS+"injector/wrapmethod/WrapMethod;");
 private static final String MERGED = "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;";
 private static final String OVERWRITE = "Lorg/spongepowered/asm/mixin/Overwrite;";
 private record Config(String name, boolean required, int minimum) { }
 private record PointSpec(List<String> selectors, boolean staticHandler, String atValue, String atTarget, int ordinal, int opcode, boolean shifted) { }
 private record Injector(String name, String desc, int minimum, boolean understood, boolean grouped, boolean audited, String bodyHash, PointSpec point) {
  String symbol() { return name+desc; }
 }
 private record Overwrite(String name, String desc) {
  String symbol() { return name+desc; }
 }
 private record Plan(String mixin, Config config, List<String> targets, List<Injector> injectors, List<Overwrite> overwrites, boolean complete) { }
 record Renamed(String name, String desc) { }
 interface Renames { List<Renamed> find(String mixin, String name, String desc); }
 /** NEVER_RUNS: attached, but only in methods nothing in the game calls (MergedBaseUncalledMethods). */
 private enum Outcome { ATTACHED, OPTIONAL, EQUIVALENT, MISSING, NEVER_RUNS, UNKNOWN }
 private static final Map<String, Set<Config>> CONFIGS = new ConcurrentHashMap<>();
 private static final Map<String, Plan> PLANS = new ConcurrentHashMap<>();
 private static final Map<String, Set<String>> TARGETS = new ConcurrentHashMap<>();
 private static final Map<String, Map<String, Outcome>> OUTCOMES = new ConcurrentHashMap<>();
 private static final Map<String, Set<String>> OBSERVED_TARGETS = new ConcurrentHashMap<>();
 private static final Set<String> MERGED_SEEN = ConcurrentHashMap.newKeySet();
 /** Mixins whose every modelled injector was seen attached, optional or replaced on every target. Kept because a
  * plugin config's preflight row is only written when the load report settles it, often after the definition. */
 private static final Set<String> DISCHARGED = ConcurrentHashMap.newKeySet();
 static final String DISCHARGE = "all modelled injectors are attached, originally optional or verified as replaced across all observed targets";
 private FinalMixinApplications() { }
 public static void reset() { CONFIGS.clear(); PLANS.clear(); TARGETS.clear(); OUTCOMES.clear(); OBSERVED_TARGETS.clear(); MERGED_SEEN.clear(); DISCHARGED.clear(); MixinNativeEquivalence.reset();MixinDelegationEquivalence.reset();MixinWidenedRedirectEquivalence.reset();NativeHookOverrides.reset();NativeOccurrencePoint.reset(); }

 /** Whether the final classes already discharged a whole-mixin preflight suspicion about {@code mixin}. */
 static boolean discharged(String mixin) { return DISCHARGED.contains(mixin); }

 static void config(String name, com.electronwill.nightconfig.core.UnmodifiableConfig json) {
  String pkg=json.getOrElse("package", "");
  Number minimum=json.getOrElse(List.of("injectors","defaultRequire"), Integer.valueOf(0));
  Config declaration=new Config(name,Boolean.TRUE.equals(json.get("required")),Math.max(0,minimum.intValue()));
  for(String part:List.of("mixins","client","server")) {
   Object value=json.get(part);if(!(value instanceof List<?> entries))continue;
   for(Object entry:entries)if(entry instanceof String mixin) {
    String binary=(pkg.isBlank()?mixin:pkg+"."+mixin).replace('/','.');
    CONFIGS.computeIfAbsent(binary,k->ConcurrentHashMap.newKeySet()).add(declaration);
   }
  }
 }

 /** A mixin {@code configName}'s plugin added from {@code getMixins()} ({@code binary} dotted): owned by that config, as a
  * listed one is, with the config's declaration as the mod wrote it. A binary another config also lists stays ambiguous. */
 static void pluginAdded(String binary,String configName,boolean required,int minimum) {
  if(binary==null||configName==null)return;
  CONFIGS.computeIfAbsent(binary,k->ConcurrentHashMap.newKeySet()).add(new Config(configName,required,Math.max(0,minimum)));
 }

 /** Whether {@code desc} is an injector annotation this ledger counts (Mixin's own and MixinExtras'). */
 static boolean isInjector(String desc) { return STANDARD.contains(desc)||EXTRAS_INJECTORS.contains(desc); }

 /** The configs that declare {@code binary} (dotted), as read from their original JSON; empty when unknown. */
 static Set<String> configNames(String binary) {
  Set<Config> configs=CONFIGS.get(binary);if(configs==null)return Set.of();
  Set<String> names=new java.util.LinkedHashSet<>();for(Config c:configs)names.add(c.name());return names;
 }

 /** Called on the final adapter output handed to Mixin; no guessed pre-adapter descriptors. */
 static void remember(ClassNode mixin) {
  MixinNativeEquivalence.remember(mixin);
  MixinDelegationEquivalence.remember(mixin);
  MixinWidenedRedirectEquivalence.remember(mixin);
  NativeHookOverrides.remember(mixin);
  String binary=mixin.name.replace('/','.');Set<Config> configs=CONFIGS.get(binary);
  if(configs==null || configs.size()!=1)return; // Dynamic/ambiguous ownership is not a proved contract.
  Config config=configs.iterator().next();List<String> targets=MixinFit.mixinTargets(mixin).stream().map(n->n.replace('/','.')).toList();
  if(targets.isEmpty())return;
  List<Injector> injectors=new ArrayList<>();List<Overwrite> overwrites=new ArrayList<>();boolean complete=true;
  for(MethodNode method:mixin.methods) {
   List<AnnotationNode> annotations=annotations(method);
   if(annotations.stream().anyMatch(a->a.desc.equals(OVERWRITE))) {
    overwrites.add(new Overwrite(method.name,method.desc));
    continue;
   }
   boolean grouped=annotations.stream().anyMatch(a->a.desc.equals(PREFIX+"Group;"));
   boolean sugar=hasSugar(method.visibleParameterAnnotations)||hasSugar(method.invisibleParameterAnnotations);
   List<AnnotationNode> injecting=annotations.stream().filter(a->STANDARD.contains(a.desc)||EXTRAS_INJECTORS.contains(a.desc)).toList();
   // A MixinExtras form this does not model leaves the whole-mixin verdict open; the handler's own attachment
   // is still a direct call and still counted.
   boolean extension=annotations.stream().anyMatch(a->a.desc.startsWith(EXTRAS)&&!EXTRAS_INJECTORS.contains(a.desc));
   if(extension)complete=false;
   if(injecting.isEmpty())continue; // Constructors, shadows and ordinary helpers declare no injection contract.
   for(AnnotationNode annotation:injecting) {
    // As InjectionInfo.readInjectionPoints: an explicit require wins; otherwise defaultRequire applies only
    // outside a named @Group, whose members are counted by the group and individually require nothing.
    Object declared=value(annotation,"require");int minimum=declared instanceof Number n?n.intValue():-1;
    if(minimum<0)minimum=grouped?0:config.minimum();
    boolean understood=!grouped&&!sugar&&injecting.size()==1;
    PointSpec spec=understood&&!CurrentBodyOrdinals.counted(method)?pointSpec(method,annotation):null;
    injectors.add(new Injector(method.name,method.desc,minimum,understood,grouped,STANDARD.contains(annotation.desc),
      MixinEquivalentImplementations.needsFingerprint(binary,method)?MixinInstructionFingerprint.hash(method):"",spec));
   if(grouped||extension||injecting.size()!=1)complete=false;
   }
  }
  if(injectors.isEmpty()&&overwrites.isEmpty())return;
  Plan plan=new Plan(binary,config,List.copyOf(targets),List.copyOf(injectors),List.copyOf(overwrites),complete);
  PLANS.put(binary,plan);
  for(String target:targets)TARGETS.computeIfAbsent(target,k->ConcurrentHashMap.newKeySet()).add(binary);
 }

 public static void onClassDefined(String binary,byte[] bytes) {
  if(!TARGETS.containsKey(binary))return;
  try { observe(binary,bytes,FinalMixinApplications::renamed); }
  catch(RuntimeException|LinkageError unavailable) {
   Caught.warn(unavailable,"[Forbric/Mixin] could not check which final injections reached %s; its mixins are recorded as suspected",binary);
   for(String mixin:TARGETS.getOrDefault(binary,Set.of())) {
    Plan plan=PLANS.get(mixin);if(plan==null)continue;
    MixinCompatibility.record(plan.config().name(),mixin,"Final injection attachment could not be established",
      CompatibilityFinding.Confidence.SUSPECTED,plan.config().required(),List.of(binary,unavailable.toString()));
   }
  }
 }
 static void observe(String binary,byte[] bytes,Renames names) {
  if(!TARGETS.containsKey(binary))return;
  ClassNode target=new ClassNode();new ClassReader(bytes).accept(target,ClassReader.SKIP_FRAMES);
  Map<String,List<MethodNode>> merged=new HashMap<>();
  for(MethodNode method:target.methods)for(AnnotationNode annotation:annotations(method))if(annotation.desc.equals(MERGED)) {
   Object owner=value(annotation,"mixin");if(owner instanceof String mixin)merged.computeIfAbsent(mixin.replace('/','.'),k->new ArrayList<>()).add(method);
  }
  for(String mixin:TARGETS.get(binary)) {
   Plan plan=PLANS.get(mixin);if(plan==null)continue;
   Set<String> seenTargets=OBSERVED_TARGETS.computeIfAbsent(mixin,k->ConcurrentHashMap.newKeySet());
   seenTargets.add(binary);
   if(!merged.containsKey(mixin)) {
    if(!plan.overwrites().isEmpty()&&!wholeSettled(plan)
      &&!KernelMixinBootstrap.pluginDeclinesAll(plan.config().name(),mixin,List.of(binary))) {
     boolean superseded=plan.overwrites().stream().anyMatch(ow->mergedOwnerOf(target,ow.name(),ow.desc(),mixin)!=null);
     if(superseded||MERGED_SEEN.contains(mixin)||plan.injectors().isEmpty()||plan.targets().size()>1) {
      Map<String,Outcome> observed=OUTCOMES.computeIfAbsent(mixin,k->new ConcurrentHashMap<>());
      observeOverwrites(plan,binary,target,merged,names,observed);
      DISCHARGED.remove(mixin);
      continue;
     }
    }
    if(!MERGED_SEEN.contains(mixin)&&seenTargets.containsAll(plan.targets())) recordNeverMerged(plan);
    continue;
   }
   MERGED_SEEN.add(mixin);
   Map<String,Outcome> observed=OUTCOMES.computeIfAbsent(mixin,k->new ConcurrentHashMap<>());
   for(Injector injector:plan.injectors()) {
    List<Renamed> rename=names.find(mixin,injector.name(),injector.desc());
    List<MethodNode> candidates=merged.get(mixin).stream().filter(m->rename.stream().anyMatch(n->n.name().equals(m.name)&&n.desc().equals(m.desc))).toList();
    Outcome state=Outcome.UNKNOWN;
    Map<MethodNode,Integer> hosts=candidates.size()==1?attachmentHosts(target,candidates.getFirst()):Map.of();
    int references=candidates.size()==1?hosts.values().stream().mapToInt(Integer::intValue).sum():-1;
    // Attached is not run: every call of the handler in a method nothing in the game calls. Judged whatever the
    // injector's shape, because a call in dead code is dead however it is counted; a mandatory one is then a loss.
    String dead=references>0?neverRuns(plan,target,hosts):null;
    if(dead!=null)
     state=injector.minimum()==0?Outcome.OPTIONAL:Outcome.NEVER_RUNS;
    else if(references>0&&references>=injector.minimum())state=Outcome.ATTACHED;
    else if(injector.understood()&&references>=0)
     state=references==0?(injector.minimum()==0?Outcome.OPTIONAL:Outcome.MISSING):Outcome.UNKNOWN;
    boolean lost=state==Outcome.MISSING||state==Outcome.NEVER_RUNS;
    // Optional means a miss may continue, not that it should disappear from the log. A named group's absent
    // alternative is not an independent miss, and an audited replacement is not a failed feature.
    boolean optionalMiss=injector.minimum()==0&&!injector.grouped()&&(references==0||dead!=null);
    String replacement=lost||optionalMiss||state==Outcome.UNKNOWN&&references==0
      ?MixinEquivalentImplementations.proof(mixin,injector.name(),injector.desc(),injector.bodyHash(),target):null;
    if(replacement!=null)state=Outcome.EQUIVALENT;
    // Attached, but only inside a forwarding stub the base kept for vanilla's signature, where the mod's own platform
    // ran code: it runs only when something still calls that old signature. Still a reference, so not a loss; not a
    // discharge either. A table row alone does not make the host a stub: where the class the pipeline handed Mixin no
    // longer only forwards there (FuelValues.vanillaBurnTimes, which NativeConstructorFacadeRestorer gives back its
    // native body), the handler sits where the mod's own platform runs it, and is attached like any other.
    String stub=references>0?stubOnlyHost(target,candidates.getFirst(),plan.config().name()):null;
    String pointDivergence=state==Outcome.ATTACHED&&stub==null&&injector.point()!=null
      ?pointSetDivergence(plan,injector,target,candidates.getFirst(),references):null;
    String nativeHook=state==Outcome.NEVER_RUNS&&hosts.size()==1
      ?NativeHookOverrides.evidence(plan.mixin(),injector.name(),injector.desc(),target,hosts.keySet().iterator().next(),
        candidates.getFirst(),MixinConfigOwners.ecosystemOf(plan.config().name())):null;
    observed.put(binary+"#"+injector.symbol(),stub!=null||pointDivergence!=null?Outcome.UNKNOWN:state);
    String id=id(plan,injector,binary),mod=owner(plan.config().name());
    // A mixin the kernel does the whole job of: its injector's miss is that job moving, not a loss, once the
    // replacement is seen; until then it is recorded as usual and resolved when SupersededMixins proves it.
    // An injector this does not model (sugar, a group) is still visibly unattached when nothing in the final class
    // calls its merged handler; that is the miss a superseding repair answers for, as much as a modelled one's.
    boolean unattached=lost||optionalMiss||state==Outcome.UNKNOWN&&references==0;
    String superseded=unattached?SupersededMixins.provedReplacement(mixin):null;
    // Natively an injector below its require/defaultRequire throws InjectionError, an Error no config-level
    // `required:false` catches: the author declared that injection mandatory whatever the config says.
    boolean required=plan.config().required()||injector.minimum()>=1;
    if(superseded!=null)CompatibilityFindings.record(new CompatibilityFinding(id,mod,
      "Mixin injection "+injector.name(),"mixin-application:"+plan.config().name(),CompatibilityFinding.Confidence.RESOLVED,
      plan.config().required()||injector.minimum()>=1,superseded,List.of("target="+binary,"handler="+injector.symbol(),superseded)));
    // Proved from the final class and the game's census, not observed: a guest mod calling the dead method itself
    // is outside both. So it marks the mod's row and never asks the player to quit or stops a STRICT server; the author's
    // requirement stays in the evidence. MixinExtras kinds stay SUSPECTED, as for MISSING (a kernel bridge serves some).
    else if(state==Outcome.NEVER_RUNS) {
     List<String> ev=new ArrayList<>(List.of("target="+binary,"mixin="+mixin,"handler="+injector.symbol(),"attached only in "+dead,
       "original minimum="+injector.minimum(),"config required="+plan.config().required(),"-D"+MixinFit.LIVENESS_PROPERTY+"=off counts it as attached"));
     if(nativeHook!=null)ev.add(nativeHook);
     CompatibilityFindings.record(new CompatibilityFinding(id,mod,
       "Mixin injection "+injector.name(),"mixin-application:"+plan.config().name(),
       injector.audited()&&injector.understood()?CompatibilityFinding.Confidence.CONFIRMED:CompatibilityFinding.Confidence.SUSPECTED,
       false,"injector "+injector.name()+" is attached only in "+dead+", so it never runs",List.copyOf(ev)));
    }
    else if(state==Outcome.MISSING&&!injector.audited())CompatibilityFindings.record(new CompatibilityFinding(id,mod,
      "Mixin injection "+injector.name(),"mixin-application:"+plan.config().name(),CompatibilityFinding.Confidence.SUSPECTED,
      required,"A required MixinExtras injector has no attachment in the actual defined class; no audited replacement says whether its feature is lost",
      List.of("target="+binary,"mixin="+mixin,"handler="+injector.symbol(),"original minimum="+injector.minimum(),"final handler references=0",
        "config required="+plan.config().required(),"MixinExtras injector: replacements unaudited")));
    else if(state==Outcome.MISSING)CompatibilityFindings.record(new CompatibilityFinding(id,mod,
      "Mixin injection "+injector.name(),"mixin-application:"+plan.config().name(),CompatibilityFinding.Confidence.CONFIRMED,
      required,"A required injector has no attachment in the actual defined class",
      List.of("target="+binary,"mixin="+mixin,"handler="+injector.symbol(),"original minimum="+injector.minimum(),"final handler references=0",
        "config required="+plan.config().required())));
    else if(state==Outcome.EQUIVALENT)CompatibilityFindings.record(new CompatibilityFinding(id,mod,
      "Mixin injection "+injector.name(),"mixin-application:"+plan.config().name(),CompatibilityFinding.Confidence.RESOLVED,
      required,"The missing injector is replaced by a verified implementation",List.of("target="+binary,replacement)));
    else if(stub!=null)CompatibilityFindings.record(new CompatibilityFinding(id,mod,
      "Mixin injection "+injector.name(),"mixin-application:"+plan.config().name(),CompatibilityFinding.Confidence.SUSPECTED,
      required,"Attached only inside a forwarding stub the base keeps for the old signature; it runs only when something still calls that signature",
      List.of("target="+binary,"mixin="+mixin,"handler="+injector.symbol(),"stub="+stub,"final handler references="+references)));
    else if(pointDivergence!=null)CompatibilityFindings.record(new CompatibilityFinding(id,mod,
      "Mixin injection "+injector.name(),"mixin-application:"+plan.config().name(),CompatibilityFinding.Confidence.SUSPECTED,
      false,pointDivergence,
      List.of("target="+binary,"mixin="+mixin,"handler="+injector.symbol(),pointDivergence,"final handler references="+references)));
    else if(state==Outcome.ATTACHED||state==Outcome.OPTIONAL)CompatibilityFindings.resolve(id,mod,
      state==Outcome.ATTACHED?"final defined class contains a reference to the exact merged handler":"original injector explicitly permits zero attachments");
    // Unproved either way, but an author-mandated count that the final class does not visibly meet is worth a
    // detail line: the relaxation made it silent, and otherwise nothing at all records it.
    else if(injector.minimum()>=1&&references<injector.minimum())CompatibilityFindings.record(new CompatibilityFinding(id,mod,
      "Mixin injection "+injector.name(),"mixin-application:"+plan.config().name(),CompatibilityFinding.Confidence.SUSPECTED,
      required,"A required injector's attachment in the actual defined class could not be established",
      List.of("target="+binary,"mixin="+mixin,"handler="+injector.symbol(),"original minimum="+injector.minimum(),
        references<0?"merged handler not identified ("+candidates.size()+" candidates)":"final handler references="+references,
        injector.understood()?"partial count":"grouped, sugar or several injector annotations")));
    // Register after the finding exists: a replacement witness arriving here must resolve this observation,
    // rather than resolve nothing and then leave a newly recorded loss behind.
    // Also when already proved (its witness can be this very class, observed first): awaitProof then resolves the
    // mixin-level row beside this one at once, which nothing else would.
    if(unattached&&SupersededMixins.replacementFor(mixin)!=null)SupersededMixins.awaitProof(plan.config().name(),mixin);
    if(SupersededMixins.provedReplacement(mixin)==null&&replacement==null
      &&(lost||optionalMiss||state==Outcome.UNKNOWN&&injector.minimum()>=1&&references<injector.minimum())) {
     String reason=dead!=null?"attached only in "+dead+", so the injector never runs"+(nativeHook!=null?"; "+nativeHook:"")
       :references==0?"did not attach (final handler references=0)"
       :references<0?"attachment could not be verified (merged handler candidates="+candidates.size()+")"
       :"only "+references+" final handler reference(s), below the original minimum";
     MixinCompatibility.warnInjection(plan.config().name(),mixin,injector.symbol(),binary,
       reason+"; original minimum="+injector.minimum()+(injector.minimum()==0?"; optional injection skipped"
         :state==Outcome.UNKNOWN?"; required injection could not be verified":"; required injection unavailable"));
    }
   }
   observeOverwrites(plan,binary,target,merged,names,observed);
   // An old whole-mixin suspicion may concern another handler or target. Discharge it only after every
   // understood declaration has been observed on every target, and never erase a confirmed apply failure.
   boolean all=plan.complete()&&plan.targets().stream().allMatch(t->plan.injectors().stream().allMatch(i->{
    Outcome o=observed.get(t+"#"+i.symbol());return o==Outcome.ATTACHED||o==Outcome.OPTIONAL||o==Outcome.EQUIVALENT;
   })&&plan.overwrites().stream().allMatch(ow->observed.get(t+"#@Overwrite:"+ow.symbol())==Outcome.ATTACHED));
   if(all)DISCHARGED.add(mixin);else DISCHARGED.remove(mixin);
   if(all&&CompatibilityFindings.all().stream().anyMatch(f->f.id().equals(MixinCompatibility.id(plan.config().name(),mixin))
      && f.modId().equals(owner(plan.config().name()))&&f.confidence()==CompatibilityFinding.Confidence.SUSPECTED))
    MixinCompatibility.resolve(plan.config().name(),mixin,DISCHARGE);
  }
 }
 private static List<Renamed> renamed(String mixin,String name,String desc) {
  ClassInfo info=ClassInfo.fromCache(mixin.replace('.','/'));if(info==null)return List.of();
  return info.getMethods().stream().filter(m->m.getOriginalName().equals(name)&&m.getOriginalDesc().equals(desc))
    .map(m->new Renamed(m.getName(),m.getDesc())).toList();
 }
 private static int references(ClassNode target,MethodNode handler) {
  return attachmentHosts(target,handler).values().stream().mapToInt(Integer::intValue).sum();
 }
 /** A sugar bridge's call is not an attachment unless something outside the bridge chain calls it. */
 private static Map<MethodNode,Integer> attachmentHosts(ClassNode target,MethodNode handler) {
  Map<MethodNode,Integer> hosts=new IdentityHashMap<>();Set<MethodNode> seen=Collections.newSetFromMap(new IdentityHashMap<>());
  Deque<MethodNode> pending=new ArrayDeque<>();pending.add(handler);
  while(!pending.isEmpty()){
   MethodNode callee=pending.removeFirst();if(!seen.add(callee))continue;
   for(MethodNode method:target.methods){if(method==callee||method==handler)continue;int count=references(target,method,callee);if(count==0)continue;
    if(method.name.contains("$mixinextras$bridge$"))pending.add(method);else hosts.merge(method,count,Integer::sum);
   }
  }
  return hosts;
 }
 private static int references(ClassNode target,MethodNode method,MethodNode handler) {
  int result=0;
  for(AbstractInsnNode instruction:method.instructions) {
   if(instruction instanceof MethodInsnNode call&&call.owner.equals(target.name)&&call.name.equals(handler.name)&&call.desc.equals(handler.desc))result++;
   else if(instruction instanceof InvokeDynamicInsnNode dynamic) { for(Object argument:dynamic.bsmArgs)if(argument instanceof Handle h&&same(target,handler,h))result++; }
   else if(instruction instanceof LdcInsnNode constant&&constant.cst instanceof Handle h&&same(target,handler,h))result++;
  }
  return result;
 }
 /** "Hud.extractHotbarAndDecorations (nothing in the game calls it; …)" when every method of the final class that
  * calls {@code handler} is one MergedBaseUncalledMethods lists for the config's ecosystem, or a body a carrier renamed
  * that nothing in the game calls (CarrierRenames: malilib's tooltip hook, which R3 moves where vanilla's
  * tooltip body is); null when any may run. */
 private static String neverRuns(Plan plan,ClassNode target,Map<MethodNode,Integer> hostMap) {
  if(!MixinFit.asksLiveness()||!MergedBaseUncalledMethods.lists(target.name)&&!CarrierRenames.listsUncalled(target.name))return null;
  net.forbric.api.Ecosystem ecosystem=MixinConfigOwners.ecosystemOf(plan.config().name());if(ecosystem==null)return null;
  List<String> hosts=new ArrayList<>();
  for(MethodNode method:hostMap.keySet()) {
   String why=MergedBaseUncalledMethods.neverRuns(target,method,ecosystem);
   if(why==null)why=CarrierRenames.neverRuns(target,method,ecosystem);
   if(why==null)return null;
   hosts.add(target.name.substring(target.name.lastIndexOf('/')+1)+"."+method.name+" ("+why+")");
  }
  return hosts.isEmpty()?null:String.join("; ",hosts);
 }
 /** Single-method liveness check for an {@code @Overwrite} method merged directly into {@code target}. */
 private static String neverRunsMethod(Plan plan,ClassNode target,MethodNode method) {
  if(!MixinFit.asksLiveness()||!MergedBaseUncalledMethods.lists(target.name)&&!CarrierRenames.listsUncalled(target.name))return null;
  net.forbric.api.Ecosystem ecosystem=MixinConfigOwners.ecosystemOf(plan.config().name());if(ecosystem==null)return null;
  String why=MergedBaseUncalledMethods.neverRuns(target,method,ecosystem);
  if(why==null)why=CarrierRenames.neverRuns(target,method,ecosystem);
  return why==null?null:target.name.substring(target.name.lastIndexOf('/')+1)+"."+method.name+" ("+why+")";
 }
 /** Whether the whole-mixin identity for {@code plan} is already settled as CONFIRMED or RESOLVED. */
 private static boolean wholeSettled(Plan plan) {
  String id=MixinCompatibility.id(plan.config().name(),plan.mixin());
  String mod=owner(plan.config().name());
  for(CompatibilityFinding f:CompatibilityFindings.all()) {
   if(f.id().equals(id)&&f.modId().equals(mod)&&(f.confidence()==CompatibilityFinding.Confidence.RESOLVED
     ||f.confidence()==CompatibilityFinding.Confidence.CONFIRMED))return true;
  }
  return false;
 }
 /** Part B: every declared target of {@code plan} has been defined without any {@code @MixinMerged} from this mixin. */
 private static void recordNeverMerged(Plan plan) {
  if(wholeSettled(plan))return;
  if(KernelMixinBootstrap.pluginDeclinesAll(plan.config().name(),plan.mixin(),plan.targets()))return;
  MixinCompatibility.record(plan.config().name(),plan.mixin(),
    "mixin did not apply to any observed target (no @MixinMerged found)",
    CompatibilityFinding.Confidence.SUSPECTED,false,
    List.of("did not apply","targets="+plan.targets(),"config required="+plan.config().required()));
 }
 /** Part C: verify each {@code @Overwrite} has a matching {@code @MixinMerged(mixin=...)} method that runs. */
 private static void observeOverwrites(Plan plan,String binary,ClassNode target,Map<String,List<MethodNode>> merged,
   Renames names,Map<String,Outcome> observed) {
  if(plan.overwrites().isEmpty())return;
  String mixin=plan.mixin(),mod=owner(plan.config().name());
  List<MethodNode> mine=merged.getOrDefault(mixin,List.of());
  for(Overwrite ow:plan.overwrites()) {
   List<Renamed> rename=names.find(mixin,ow.name(),ow.desc());
   MethodNode matched=mine.stream().filter(m->(m.name.equals(ow.name())&&m.desc.equals(ow.desc()))
     ||rename.stream().anyMatch(n->n.name().equals(m.name)&&n.desc().equals(m.desc))).findFirst().orElse(null);
   String id="mixin-overwrite:"+plan.config().name()+":"+mixin+"#"+ow.symbol()+"@"+binary;
   if(matched==null) {
    observed.put(binary+"#@Overwrite:"+ow.symbol(),Outcome.MISSING);
    String otherOwner=mergedOwnerOf(target,ow.name(),ow.desc(),mixin);
    List<String> ev=new ArrayList<>(List.of("target="+binary,"mixin="+mixin,"overwrite="+ow.symbol(),
      "config required="+plan.config().required()));
    if(otherOwner!=null)ev.add("overwritten instead by "+otherOwner);
    CompatibilityFindings.record(new CompatibilityFinding(id,mod,"Mixin @Overwrite "+ow.name(),
      "mixin-application:"+plan.config().name(),CompatibilityFinding.Confidence.SUSPECTED,false,
      otherOwner!=null?"@Overwrite "+ow.name()+" was superseded by "+otherOwner
        :"@Overwrite "+ow.name()+" did not replace the target method in the defined class",List.copyOf(ev)));
   } else {
    String dead=neverRunsMethod(plan,target,matched);
    if(dead!=null) {
     observed.put(binary+"#@Overwrite:"+ow.symbol(),Outcome.NEVER_RUNS);
     CompatibilityFindings.record(new CompatibilityFinding(id,mod,"Mixin @Overwrite "+ow.name(),
       "mixin-application:"+plan.config().name(),CompatibilityFinding.Confidence.SUSPECTED,false,
       "@Overwrite "+ow.name()+" is applied to "+dead+", so it never runs",
       List.of("target="+binary,"mixin="+mixin,"overwrite="+ow.symbol(),"applied to "+dead,
         "config required="+plan.config().required(),"-D"+MixinFit.LIVENESS_PROPERTY+"=off counts it as attached")));
    } else {
     observed.put(binary+"#@Overwrite:"+ow.symbol(),Outcome.ATTACHED);
     CompatibilityFindings.resolve(id,mod,"final defined class carries @MixinMerged @Overwrite from this mixin");
    }
   }
  }
 }
 private static String mergedOwnerOf(ClassNode target,String name,String desc,String selfMixin) {
  for(MethodNode m:target.methods) {
   if(!m.name.equals(name)||!m.desc.equals(desc))continue;
   for(AnnotationNode a:annotations(m))if(a.desc.equals(MERGED)&&value(a,"mixin") instanceof String s) {
    String dotted=s.replace('/','.');if(!dotted.equals(selfMixin))return dotted;
   }
  }
  return null;
 }
 /** Extracts an understood single-@At specification for native-vs-current point-set auditing; null if unmodelled. */
 private static PointSpec pointSpec(MethodNode method,AnnotationNode injector) {
  if(value(injector,"slice")!=null)return null;
  List<String> selectors=MixinFit.stringList(value(injector,"method"));
  if(selectors.isEmpty())return null;
  for(String s:selectors)if(MixinTargetSelectors.unmodelled(s))return null;
  List<AnnotationNode> ats=MixinFit.atNodes(injector);
  if(ats.size()!=1)return null;
  AnnotationNode at=ats.getFirst();
  if(value(at,"slice")!=null)return null;
  String atValue=MixinFit.asString(value(at,"value"));
  if(atValue==null)return null;
  String atTarget=MixinFit.asString(value(at,"target"));
  int ordinal=value(at,"ordinal") instanceof Number n?n.intValue():-1;
  int opcode=value(at,"opcode") instanceof Number n?n.intValue():-1;
  String shift=MixinFit.asString(value(at,"shift"));
  boolean shifted=shift!=null&&!"NONE".equals(shift);
  return new PointSpec(List.copyOf(selectors),(method.access&org.objectweb.asm.Opcodes.ACC_STATIC)!=0,
    atValue,atTarget,ordinal,opcode,shifted);
 }
 /** Part D: compares the selector and @At point set on native vs current pre-Mixin bytes for an attached injector. */
 private static String pointSetDivergence(Plan plan,Injector injector,ClassNode target,MethodNode mergedHandler,int references) {
  PointSpec spec=injector.point();if(spec==null)return null;
  net.forbric.api.Ecosystem ecosystem=MixinConfigOwners.ecosystemOf(plan.config().name());if(ecosystem==null)return null;
  ClassNode nativeClass=NativeGameReferences.reference(ecosystem,target.name);
  ClassNode currentClass=NativeGameReferences.current(target.name);
  if(nativeClass==null||currentClass==null)return null;
  List<MethodNode> nativeBound=MixinTargetSelectors.bound(spec.selectors(),nativeClass,spec.staticHandler());
  List<MethodNode> currentBound=MixinTargetSelectors.bound(spec.selectors(),currentClass,spec.staticHandler());
  if(nativeBound==null||currentBound==null||nativeBound.size()!=1||currentBound.size()!=1)return null;
  MethodNode nat=nativeBound.getFirst(),cur=currentBound.getFirst();
  if(spec.selectors().size()==1&&MixinTargetSelectors.byNameAlone(spec.selectors().getFirst(),currentClass)
    &&!nat.desc.equals(cur.desc)) {
   // A single method whose descriptor changed is not an overload misbind, nor is a live carrier method sitting
   // beside a dead VANILLA_BODY twin that VanillaMemberTwinInjector appended to the base.
   boolean nativeExistsInBase=hasMethod(currentClass,cur.name,nat.desc)
     &&!net.forbric.kernel.transform.VanillaMemberTwinInjector.isVanillaBodyTwin(target.name,cur.name,nat.desc);
   if(nativeExistsInBase||hasMethod(nativeClass,cur.name,cur.desc)) {
    return "name-only selector binds another overload ("+cur.name+cur.desc+" here, "+nat.name+nat.desc+" natively)";
   }
   return null;
  }
  if(!nat.desc.equals(cur.desc)||spec.shifted())return null;
  int nativeSites=MixinFit.pointCount(nat,spec.atValue(),spec.atTarget(),spec.opcode());
  int currentSites=MixinFit.pointCount(cur,spec.atValue(),spec.atTarget(),spec.opcode());
  if(nativeSites<=0||currentSites<=0||nativeSites==currentSites)return null;
  // Points aligned by NativeOccurrencePoint against the native body (including ordinal >= 0 and exclusive branches) are consistent.
  if(NativeOccurrencePoint.isAligned(plan.mixin(),injector.name(),injector.desc(),target.name)
    ||(mergedHandler!=null&&NativeOccurrencePoint.isAligned(plan.mixin(),mergedHandler.name,mergedHandler.desc,target.name)))return null;
  // Returns added by VanillaEarlyReturns (restoring equivalent early returns folded into the tail) and kernel guard
  // early returns (e.g. DeferredStateCacheInjector) are kernel-owned splits, not carrier point-set divergence.
  if("RETURN".equals(spec.atValue())||"TAIL".equals(spec.atValue())) {
   var split=net.forbric.kernel.transform.VanillaEarlyReturns.splitOf(target.name,cur.name,cur.desc);
   int splitBlocks=split!=null&&split.blocks()>0?split.blocks():0;
   int kernelGuards=kernelGuardReturns(cur);
   if(splitBlocks+kernelGuards>0&&currentSites==nativeSites+splitBlocks+kernelGuards) {
    if(spec.ordinal()<0||(kernelGuards==0&&split!=null&&spec.ordinal()<split.inlineReturns()))return null;
   }
  }
  // Unnumbered point aligned to the exact native site count is consistent.
  if(spec.ordinal()<0&&references==nativeSites)return null;
  return "binds "+nativeSites+" sites natively, "+currentSites+" here";
 }
 private static boolean hasMethod(ClassNode owner,String name,String desc) {
  if(owner==null||owner.methods==null)return false;
  for(MethodNode m:owner.methods)if(m.name.equals(name)&&m.desc.equals(desc))return true;
  return false;
 }
 /** Counts return instructions in {@code method} immediately guarded by a conditional branch on a {@code net/forbric/kernel/} call. */
 private static int kernelGuardReturns(MethodNode method) {
  if(method==null||method.instructions==null)return 0;
  int retOpcode=org.objectweb.asm.Type.getReturnType(method.desc).getOpcode(org.objectweb.asm.Opcodes.IRETURN);
  int count=0;
  for(AbstractInsnNode insn=method.instructions.getFirst();insn!=null;insn=insn.getNext()) {
   if(insn.getOpcode()!=retOpcode)continue;
   if(isKernelGuardReturn(insn))count++;
  }
  return count;
 }
 private static boolean isKernelGuardReturn(AbstractInsnNode ret) {
  AbstractInsnNode prev=ret.getPrevious();
  int pushes=0;
  while(prev!=null) {
   int op=prev.getOpcode();
   if(op<0||op==org.objectweb.asm.Opcodes.NOP) { prev=prev.getPrevious();continue; }
   if(prev instanceof JumpInsnNode jump&&op!=org.objectweb.asm.Opcodes.GOTO&&op!=org.objectweb.asm.Opcodes.JSR) {
    return followsKernelStaticCall(jump);
   }
   if(pushes<2&&isPureValuePush(prev)) { pushes++;prev=prev.getPrevious();continue; }
   return false;
  }
  return false;
 }
 private static boolean followsKernelStaticCall(JumpInsnNode jump) {
  AbstractInsnNode prev=jump.getPrevious();
  int shuffles=0;
  while(prev!=null) {
   int op=prev.getOpcode();
   if(op<0||op==org.objectweb.asm.Opcodes.NOP) { prev=prev.getPrevious();continue; }
   if(prev instanceof MethodInsnNode call) {
    return op==org.objectweb.asm.Opcodes.INVOKESTATIC&&call.owner.startsWith("net/forbric/kernel/");
   }
   if(shuffles<2&&(op==org.objectweb.asm.Opcodes.DUP||(op>=org.objectweb.asm.Opcodes.ISTORE&&op<=org.objectweb.asm.Opcodes.ASTORE)
     ||(op>=org.objectweb.asm.Opcodes.ILOAD&&op<=org.objectweb.asm.Opcodes.ALOAD))) {
    shuffles++;prev=prev.getPrevious();continue;
   }
   return false;
  }
  return false;
 }
 private static boolean isPureValuePush(AbstractInsnNode insn) {
  int op=insn.getOpcode();
  return (op>=org.objectweb.asm.Opcodes.ACONST_NULL&&op<=org.objectweb.asm.Opcodes.LDC)
    ||(op>=org.objectweb.asm.Opcodes.ILOAD&&op<=org.objectweb.asm.Opcodes.ALOAD);
 }
 /** {@code -Dforbric.mixinStubHostReport=off}: a handler attached only inside a carrier stub reads ATTACHED, as before. */
 static final String STUB_HOST_PROPERTY="forbric.mixinStubHostReport";
 /** The stub every reference to {@code handler} sits in, when each is a carrier stub over code the mod's own platform ran
  * (MixinStubRebind's table and the config owner's family) that the class the pipeline handed Mixin still only forwards in;
  * null when any reference is elsewhere or nothing says. */
 private static String stubOnlyHost(ClassNode target,MethodNode handler,String config) {
  if("off".equalsIgnoreCase(System.getProperty(STUB_HOST_PROPERTY,"on")))return null;
  if(!MixinStubRebind.ownsCarrierStub(target.name))return null; // no row here: no method of it could be the host
  net.forbric.api.Ecosystem ecosystem=MixinConfigOwners.ecosystemOf(config);if(ecosystem==null)return null;
  ClassNode current=null;boolean read=false;
  String host=null;
  for(MethodNode method:attachmentHosts(target,handler).keySet()) {
   if(!MixinStubRebind.isStubOverBody(target,method,ecosystem))return null;
   // The table names the base's method; the pipeline may have changed it since. The final method carries Mixin's own
   // code, so the shape is read in the pre-Mixin class; where that is not to be had, the table decides as before.
   if(!read){current=NativeGameReferences.current(target.name);read=true;}
   MethodNode before=current==null?null:NativeCallChanges.method(current,method.name+method.desc);
   if(before!=null&&MixinStubRebind.delegation(current,before)==null)return null;
   host=method.name+method.desc;
  }
  return host;
 }
 private static boolean same(ClassNode target,MethodNode handler,Handle handle) {return handle.getOwner().equals(target.name)&&handle.getName().equals(handler.name)&&handle.getDesc().equals(handler.desc);}
 private static String id(Plan plan,Injector injector,String target) {return "mixin-injector:"+plan.config().name()+":"+plan.mixin()+"#"+injector.symbol()+"@"+target;}
 private static String owner(String config) {String mod=MixinConfigOwners.modIdOf(config);return mod==null?"config:"+config:mod;}
 private static List<AnnotationNode> annotations(MethodNode method) {List<AnnotationNode> out=new ArrayList<>();if(method.visibleAnnotations!=null)out.addAll(method.visibleAnnotations);if(method.invisibleAnnotations!=null)out.addAll(method.invisibleAnnotations);return out;}
 private static boolean hasSugar(List<AnnotationNode>[] parameters) {if(parameters!=null)for(var parameter:parameters)if(parameter!=null)for(var a:parameter)if(a.desc.startsWith("Lcom/llamalad7/mixinextras/"))return true;return false;}
 private static Object value(AnnotationNode annotation,String key) {if(annotation.values!=null)for(int i=0;i<annotation.values.size();i+=2)if(key.equals(annotation.values.get(i)))return annotation.values.get(i+1);return null;}
}
