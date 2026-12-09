/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;
import java.util.*;import java.util.concurrent.ConcurrentHashMap;import java.lang.reflect.Modifier;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;
/** A source fallback can use a composite's absent result only while the final record contract is unchanged. */
public final class KernelCompositeCallbacks {
 public record FieldContract(String owner,String name,String descriptor,int modifiers){public FieldContract{owner=owner.replace('/','.');}}
 private record Plan(String owner,List<DefinedMethodContracts.MethodContract> methods,List<DefinedMethodContracts.MethodContract> helpers,List<FieldContract> fields){ }
 private static final Map<String,Plan> PLANS=new ConcurrentHashMap<>();
 private record Caller(DefinedMethodContracts.MethodContract outer,DefinedMethodContracts.MethodContract host,List<DefinedMethodContracts.MethodContract> guest){}
 private static final Map<String,Set<Caller>> CALLERS=new ConcurrentHashMap<>();
 private static final StackWalker WALKER=StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
 /** Hosts whose own fallback asks {@link #owns} at each call, by the key it asks about. */
 private static final Map<String,Set<String>> FALLBACKS=new ConcurrentHashMap<>();
 private static final ClassValue<Set<String>> REPORTED=new ClassValue<>(){@Override protected Set<String>computeValue(Class<?> type){return ConcurrentHashMap.newKeySet();}};
 private KernelCompositeCallbacks(){ }
 public static String register(String owner,List<DefinedMethodContracts.MethodContract>methods){
  return register(owner,methods,List.of());
 }
 public static String register(String owner,List<DefinedMethodContracts.MethodContract>methods,List<DefinedMethodContracts.MethodContract>helpers){
  return register(owner,methods,helpers,List.of());
 }
 public static String register(String owner,List<DefinedMethodContracts.MethodContract>methods,List<DefinedMethodContracts.MethodContract>helpers,List<FieldContract>fields){
  Plan plan=new Plan(owner.replace('/','.'),List.copyOf(methods),List.copyOf(helpers),List.copyOf(fields));
  try{String key=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(plan.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));PLANS.putIfAbsent(key,plan);return key;}
  catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
 }
 public static boolean provesShape(String key,String owner,List<DefinedMethodContracts.MethodContract>methods){Plan plan=PLANS.get(key);return plan!=null&&plan.owner.equals(owner.replace('/','.'))&&plan.methods.equals(methods)&&!plan.helpers.isEmpty();}
 /**
  * A host whose own fallback asks {@link #owns} about {@code key} at each call (HopperFabricStorageInjector writes them
  * where it stands an older fallback down for a source callback). When {@link #permits} refuses that callback in that host
  * because the contract changed and {@link #owns} says no there too -- a body or field the proof was made over has changed,
  * such as a helper of the lookup another mod's mixin rewrote -- the branch is left to the fallback's own decision. That is
  * a hand-over, said at INFO with what changed, not a loss; a refusal for another reason (wrong record, uncertified caller)
  * or with no fallback noted is still a warning.
  */
 public static void noteFallback(String key,String hostBinary){if(key!=null&&hostBinary!=null)FALLBACKS.computeIfAbsent(key,ignored->ConcurrentHashMap.newKeySet()).add(hostBinary.replace('/','.'));}
 public static void certify(String key,DefinedMethodContracts.MethodContract outer,DefinedMethodContracts.MethodContract host,List<DefinedMethodContracts.MethodContract>guest){if(PLANS.containsKey(key))CALLERS.computeIfAbsent(key,ignored->ConcurrentHashMap.newKeySet()).add(new Caller(outer,host,List.copyOf(guest)));}
 public static boolean permits(Object record,String key){
  Plan plan=PLANS.get(key);boolean valid=record!=null&&plan!=null&&record.getClass().getName().equals(plan.owner)&&record.getClass().isRecord()&&Modifier.isFinal(record.getClass().getModifiers());
  String refused=!valid?(plan==null?"no proof is registered for it":"the record is not the proved "+plan.owner):null;
  if(valid&&!plan.helpers.isEmpty()){var frame=WALKER.walk(frames->frames.skip(1).findFirst()).orElseThrow();valid=certifiedCaller(key,frame.getDeclaringClass(),c->c.outer.name().equals(frame.getMethodName())&&c.outer.descriptor().equals(frame.getDescriptor()));
   if(!valid)refused="it was not asked from a certified caller ("+frame.getClassName()+"."+frame.getMethodName()+")";}
  String changed=valid?changed(plan,record.getClass().getClassLoader()):null;
  if(changed!=null){valid=false;refused=changed+" is not as the proof saw it";}
  if(!valid&&record!=null&&REPORTED.get(record.getClass()).add(key)){
   // Where the refusal is a changed contract and this caller's host has a fallback asking the same question (owns)
   // whose answer is no as well, the branch is handed to that fallback's decision: INFO, not a lost operation.
   Class<?> host=WALKER.walk(frames->frames.skip(1).findFirst()).map(StackWalker.StackFrame::getDeclaringClass).orElse(null);
   if(changed!=null&&host!=null&&FALLBACKS.getOrDefault(key,Set.of()).contains(host.getName())&&!owns(key,host))ForbricLog.info("[Forbric/Mixin] composite lookup final contract refused the source callback (%s); it stands aside (%s), leaving this branch to the kernel fallback in its host %s, which asks the same question at each call",refused,record.getClass().getName(),host.getName());
   else ForbricLog.warn("[Forbric/Mixin] composite lookup final contract is unavailable or changed (%s); the source fallback callback was not executed and the native operation is retained (%s)",refused,record.getClass().getName());
  }
  return valid;
 }
 /**
  * Whether a source callback certified for {@code key} in {@code host} is permitted now: {@link #permits}' own test,
  * for any of host's certified callers, with no record in hand. An older fallback that stood down for that callback
  * asks this at every call, so the two never stand aside together: a mod whose mixin changes one of the lookup's
  * helper bodies (lithium's cached hopper lookup) makes permits refuse the source callback, and the fallback then
  * does the work instead of nothing doing it.
  */
 public static boolean owns(String key,Class<?> host){
  Plan plan=PLANS.get(key);if(plan==null||host==null)return false;
  try{Class<?> record=Class.forName(plan.owner,false,host.getClassLoader());
   if(!record.isRecord()||!Modifier.isFinal(record.getModifiers()))return false;
   return (plan.helpers.isEmpty()||certifiedCaller(key,host,caller->true))&&changed(plan,record.getClassLoader())==null;}
  catch(ReflectiveOperationException|RuntimeException|LinkageError unproved){Caught.warn(unproved,"[Forbric/Mixin] composite lookup record %s could not be checked from %s; the older fallback is not stood down for it",plan.owner,host.getName());return false;}
 }
 /** A caller certified for {@code key} whose outer is in {@code host}, matches {@code outer}, and whose outer, host and guest bodies are still the defined ones. */
 private static boolean certifiedCaller(String key,Class<?> host,java.util.function.Predicate<Caller> outer){
  ClassLoader loader=host.getClassLoader();
  return CALLERS.getOrDefault(key,Set.of()).stream().anyMatch(c->c.outer.owner().equals(host.getName())&&outer.test(c)&&DefinedMethodContracts.observed(loader,c.outer)&&DefinedMethodContracts.observed(loader,c.host)&&c.guest.stream().allMatch(g->DefinedMethodContracts.observed(loader,g)));
 }
 /**
  * The first element of the contract that is no longer as the proof saw it -- one of the record's methods, one of the
  * lookup's helper bodies, or the fields of a class they read -- or null while all of them are. Any one of them changed
  * refuses the callback, exactly as before this named it.
  */
 private static String changed(Plan plan,ClassLoader loader){
  for(var method:plan.methods)if(!DefinedMethodContracts.observed(loader,method))return "the body of "+method.owner()+"."+method.name()+method.descriptor();
  for(var helper:plan.helpers){try{Class<?> owner=Class.forName(helper.owner(),false,loader);if(!DefinedMethodContracts.observed(owner.getClassLoader(),helper))return "the body of "+helper.owner()+"."+helper.name()+helper.descriptor();}catch(ReflectiveOperationException|RuntimeException|LinkageError unproved){Caught.warn(unproved,"[Forbric/Mixin] composite lookup helper %s of %s could not be checked; the source fallback callback is not executed",helper.owner(),plan.owner);return "the body of "+helper.owner()+"."+helper.name()+helper.descriptor()+" (unreadable)";}}
  for(String binary:plan.fields.stream().map(FieldContract::owner).distinct().toList()){try{Class<?> owner=Class.forName(binary,false,loader);List<FieldContract> actual=Arrays.stream(owner.getDeclaredFields()).map(f->new FieldContract(binary,f.getName(),org.objectweb.asm.Type.getDescriptor(f.getType()),f.getModifiers())).sorted(Comparator.comparing(FieldContract::name).thenComparing(FieldContract::descriptor)).toList();List<FieldContract> expected=plan.fields.stream().filter(f->f.owner.equals(binary)).sorted(Comparator.comparing(FieldContract::name).thenComparing(FieldContract::descriptor)).toList();if(!actual.equals(expected))return "the fields of "+binary;}catch(ReflectiveOperationException|RuntimeException|LinkageError unproved){Caught.warn(unproved,"[Forbric/Mixin] composite lookup field owner %s of %s could not be checked; the source fallback callback is not executed",binary,plan.owner);return "the fields of "+binary+" (unreadable)";}}
  return null;
 }
}
