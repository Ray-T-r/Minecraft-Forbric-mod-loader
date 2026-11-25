/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;
import java.util.*;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
/** Executable instructions and control-flow only; debug, frames, access and max-stack metadata are excluded. */
public final class MixinInstructionFingerprint {
 private static final String MERGED="Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;";
 private static final String INFO="org/spongepowered/asm/mixin/injection/callback/CallbackInfo",RETURNABLE="org/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable";
 private MixinInstructionFingerprint() { }
 public static String hash(MethodNode original) {return hash(original,Set.of());}
 private static String hash(MethodNode original,Set<AbstractInsnNode> left) {
  MethodNode method=new MethodNode(original.access&Opcodes.ACC_STATIC,"body",original.desc,null,null);
  var labels=new java.util.IdentityHashMap<LabelNode,LabelNode>();for(var instruction:original.instructions)if(instruction instanceof LabelNode label)labels.put(label,new LabelNode());
  for(var instruction:original.instructions)if((instruction.getOpcode()>=0||instruction instanceof LabelNode)&&!left.contains(instruction))method.instructions.add(instruction.clone(labels));
  for(var t:original.tryCatchBlocks)method.tryCatchBlocks.add(new TryCatchBlockNode(labels.get(t.start),labels.get(t.end),labels.get(t.handler),t.type));
  org.objectweb.asm.ClassWriter writer=new org.objectweb.asm.ClassWriter(0);writer.visit(Opcodes.V21,Opcodes.ACC_PUBLIC,"audit/Method",null,"java/lang/Object",null);method.accept(writer);writer.visitEnd();
  try{return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(writer.toByteArray()));}
  catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}

 }

 /**
  * A method's {@link #hash} with the observing callbacks other mixins wove into it left out.
  *
  * @param observers each callback left out, as {@code <mixin>#<handler>} in the order the method runs them; empty when
  *                  nothing was left out and {@code hash} is {@link #hash}'s
  */
 public record Observed(String hash,List<String> observers) {}

 /**
  * {@link #hash} of {@code method} of {@code owner} as it was before Mixin wove other mixins' observing callbacks into it.
  *
  * <p>An observing callback is what Mixin weaves for an {@code @Inject} that cannot cancel: a straight run of instructions
  * that ends in a call to a handler Mixin merged into the class ({@code @MixinMerged}, returning nothing, taking one
  * {@code CallbackInfo}), and before it only loads of locals, the {@code CallbackInfo} — {@code null}, or one made with its
  * cancellable flag the constant {@code false} — and stores into locals nothing outside such runs ever touches, a copy of
  * the value on top of the stack (a return value it reports) excepted. It leaves the stack, every local the method itself
  * uses and its control flow as they were, and its handler cannot cancel or change a return value (a non-cancellable
  * {@code CallbackInfo} throws instead); so the method does what it did, and calls the handler. A cancellable callback, a
  * redirect, a {@code @ModifyVariable}, a MixinExtras local reference written back, a jump into the run: none is such a run,
  * so it stays in the hash. Nothing is told by a mixin's or a handler's name.
  */
 public static Observed hashIgnoringObservers(ClassNode owner,MethodNode method) {
  Map<String,MethodNode> handlers=new HashMap<>();
  for(MethodNode m:owner.methods)if(merged(m)!=null&&Type.getReturnType(m.desc).getSort()==Type.VOID&&infos(m.desc)==1)handlers.put(m.name+m.desc,m);
  if(handlers.isEmpty())return new Observed(hash(method),List.of());
  List<AbstractInsnNode> code=new ArrayList<>();for(AbstractInsnNode i:method.instructions)if(i.getOpcode()>=0)code.add(i);
  Set<LabelNode> targets=Collections.newSetFromMap(new IdentityHashMap<>());
  for(AbstractInsnNode i:method.instructions){if(i instanceof JumpInsnNode j)targets.add(j.label);if(i instanceof TableSwitchInsnNode t){targets.add(t.dflt);targets.addAll(t.labels);}if(i instanceof LookupSwitchInsnNode l){targets.add(l.dflt);targets.addAll(l.labels);}}
  for(TryCatchBlockNode t:method.tryCatchBlocks){targets.add(t.start);targets.add(t.end);targets.add(t.handler);}
  // A CallbackInfo Mixin makes once, before anything else, for an injector it calls at several points: its own straight block
  // storing a non-cancellable one into a local. Its local holds that CallbackInfo wherever it is read when no other code stores it.
  List<int[]> made=new ArrayList<>();Set<Integer> infoSlots=new HashSet<>();
  for(int p=0;p+5<code.size();p++){int slot=prelude(code,p);if(slot>=0&&straight(code.get(p),code.get(p+5),targets)){made.add(new int[]{p,p+5});infoSlots.add(slot);}}
  Set<AbstractInsnNode> preludes=Collections.newSetFromMap(new IdentityHashMap<>());for(int[] r:made)preludes.addAll(code.subList(r[0],r[1]+1));
  for(AbstractInsnNode i:method.instructions)if(store(i)&&!preludes.contains(i))infoSlots.removeAll(slots(i));
  Weave weave=new Weave(code,owner,handlers,infoSlots);
  List<int[]> runs=new ArrayList<>();
  for(int e=0;e<code.size();e++){
   if(weave.handler(code.get(e))==null)continue;
   int s=weave.run(e);if(s<0||!straight(code.get(s),code.get(e),targets)||runs.stream().anyMatch(r->r[0]<s&&r[1]>=s))continue;
   // A run that took in the callback before it replaces that one's own run.
   runs.removeIf(r->r[0]>=s);runs.add(new int[]{s,e});
  }
  // A local a run or a made CallbackInfo stores belongs to them alone: one the method itself loads, stores or increments anywhere
  // else leaves that run in the hash, and that may leave another one's local in use outside them too.
  List<int[]> removed=new ArrayList<>(runs);removed.addAll(made);
  for(boolean changed=true;changed;){
   changed=false;Set<AbstractInsnNode> inside=Collections.newSetFromMap(new IdentityHashMap<>());for(int[] r:removed)inside.addAll(code.subList(r[0],r[1]+1));
   Set<Integer> outside=new HashSet<>();for(AbstractInsnNode i:method.instructions)if(!inside.contains(i))outside.addAll(slots(i));
   for(Iterator<int[]> it=removed.iterator();it.hasNext();){int[] r=it.next();for(AbstractInsnNode i:code.subList(r[0],r[1]+1))if(store(i)&&!Collections.disjoint(slots(i),outside)){it.remove();changed=true;break;}}
  }
  Set<AbstractInsnNode> left=Collections.newSetFromMap(new IdentityHashMap<>());List<String> observers=new ArrayList<>();
  removed.sort(Comparator.comparingInt(r->r[0]));
  for(int[] r:removed)for(AbstractInsnNode i:code.subList(r[0],r[1]+1))if(left.add(i)&&weave.handler(i) instanceof MethodNode h)observers.add(merged(h)+"#"+h.name);
  return observers.isEmpty()?new Observed(hash(method),List.of()):new Observed(hash(method,left),List.copyOf(observers));
 }
 /** {@code NEW CallbackInfo; DUP; LDC id; ICONST_0; INVOKESPECIAL <init>(String, boolean); ASTORE slot} at {@code p}: the slot, else -1. */
 private static int prelude(List<AbstractInsnNode> code,int p){
  if(!(code.get(p) instanceof TypeInsnNode made&&made.getOpcode()==Opcodes.NEW&&info(made.desc))||code.get(p+1).getOpcode()!=Opcodes.DUP)return -1;
  if(!(code.get(p+2) instanceof LdcInsnNode id&&id.cst instanceof String)||code.get(p+3).getOpcode()!=Opcodes.ICONST_0)return -1;
  if(!(code.get(p+4) instanceof MethodInsnNode init&&infoConstructor(init)&&init.owner.equals(made.desc)&&Type.getArgumentTypes(init.desc).length==2))return -1;
  return code.get(p+5) instanceof VarInsnNode kept&&kept.getOpcode()==Opcodes.ASTORE?kept.var:-1;
 }
 /** One woven method's code, the handlers Mixin merged into its class, and the locals that hold a made non-cancellable CallbackInfo. */
 private record Weave(List<AbstractInsnNode> code,ClassNode owner,Map<String,MethodNode> handlers,Set<Integer> infoSlots) {
  /** The start of the observing run that ends in the handler call {@code code[end]}; -1 when there is none. */
  int run(int end){
   int[] block=block(end+1);if(block==null)return -1;int start=block[0];boolean below=block[1]!=0;
   // The shortest run first. It grows back over the balanced block before it to take in a local it reads that the block stores
   // (the CallbackInfo, or the return value it reports), and, while its CallbackInfo is not yet accounted for, another
   // callback's run beside it. Taking in the method's own code instead only leaves the run out (see the locals rule above).
   while(true){
    boolean observes=observes(start,end);
    int[] prior=below?null:block(start);
    if(prior!=null){
     Set<Integer> stored=new HashSet<>();for(AbstractInsnNode i:code.subList(prior[0],start))if(store(i))stored.addAll(slots(i));
     if(!Collections.disjoint(stored,freeReads(code,start,end))||!observes&&handler(code.get(start-1))!=null){start=prior[0];below=prior[1]!=0;continue;}
    }
    return observes?start:-1;
   }
  }
  /**
   * The shortest run of the allowed instructions ending before {@code end} that leaves the stack as it found it, as {start,
   * 1 when it begins by copying the value on top of the stack, else 0}; null for none.
   */
  int[] block(int end){
   int need=0;
   for(int i=end-1;i>=0;i--){
    int[] effect=effect(code.get(i));if(effect==null)return null;int opcode=code.get(i).getOpcode();
    if(effect[1]>need)return opcode==Opcodes.DUP&&need==1||opcode==Opcodes.DUP2&&need==2?new int[]{i,1}:null;
    need+=effect[0]-effect[1];if(need==0)return new int[]{i,0};
   }
   return null;
  }
  /** {words popped, words pushed} of an instruction an observing run may hold; null for any other. */
  int[] effect(AbstractInsnNode i){
   int opcode=i.getOpcode();
   switch(opcode){
    case Opcodes.ILOAD,Opcodes.FLOAD,Opcodes.ALOAD,Opcodes.ACONST_NULL,Opcodes.ICONST_0:return new int[]{0,1};
    case Opcodes.LLOAD,Opcodes.DLOAD:return new int[]{0,2};
    case Opcodes.ISTORE,Opcodes.FSTORE,Opcodes.ASTORE:return new int[]{1,0};
    case Opcodes.LSTORE,Opcodes.DSTORE:return new int[]{2,0};
    case Opcodes.DUP:return new int[]{1,2};
    case Opcodes.DUP2:return new int[]{2,4};
    default:break;
   }
   if(i instanceof LdcInsnNode constant&&constant.cst instanceof String)return new int[]{0,1};
   if(i instanceof TypeInsnNode type&&opcode==Opcodes.NEW&&info(type.desc))return new int[]{0,1};
   if(i instanceof MethodInsnNode call&&infoConstructor(call))return new int[]{1+words(call.desc),0};
   if(i instanceof MethodInsnNode call&&handler(call)!=null)return new int[]{words(call.desc)+(opcode==Opcodes.INVOKESTATIC?0:1),0};
   return null;
  }
  /**
   * Whether {@code code[start..end]} hands each handler it calls a {@code CallbackInfo} that is null, made in the run itself as
   * not cancellable, or read from a local that only ever holds a made non-cancellable one — told by following the values
   * through the run's stack and the locals it stores.
   */
  boolean observes(int start,int end){
   Object below=new Object(),host=new Object(),none=new Object(),zero=new Object(),text=new Object(),info=new Object();
   Deque<Object> stack=new ArrayDeque<>();Map<Integer,Object> locals=new HashMap<>();Map<Object,Boolean> made=new IdentityHashMap<>();made.put(info,true);
   for(AbstractInsnNode i:code.subList(start,end+1)){
    int opcode=i.getOpcode();
    switch(opcode){
     case Opcodes.ILOAD,Opcodes.FLOAD,Opcodes.ALOAD->{int slot=((VarInsnNode)i).var;stack.push(locals.containsKey(slot)?locals.get(slot):infoSlots.contains(slot)?info:host);}
     case Opcodes.LLOAD,Opcodes.DLOAD->{Object v=locals.getOrDefault(((VarInsnNode)i).var,host);stack.push(v);stack.push(v);}
     case Opcodes.ISTORE,Opcodes.FSTORE,Opcodes.ASTORE->locals.put(((VarInsnNode)i).var,pop(stack,below));
     case Opcodes.LSTORE,Opcodes.DSTORE->{pop(stack,below);Object v=pop(stack,below);locals.put(((VarInsnNode)i).var,v);locals.remove(((VarInsnNode)i).var+1);}
     case Opcodes.ACONST_NULL->stack.push(none);
     case Opcodes.ICONST_0->stack.push(zero);
     case Opcodes.DUP->{Object v=pop(stack,below);stack.push(v);stack.push(v);}
     case Opcodes.DUP2->{Object a=pop(stack,below),b=pop(stack,below);stack.push(b);stack.push(a);stack.push(b);stack.push(a);}
     case Opcodes.LDC->stack.push(text);
     case Opcodes.NEW->{Object fresh=new Object();made.put(fresh,false);stack.push(fresh);}
     default->{
      MethodInsnNode call=(MethodInsnNode)i;Type[] args=Type.getArgumentTypes(call.desc);List<Object> values=new ArrayList<>();
      for(int k=args.length-1;k>=0;k--){Object v=pop(stack,below);if(args[k].getSize()==2)pop(stack,below);values.addFirst(v);}
      if(infoConstructor(call)){Object fresh=pop(stack,below);if(!Boolean.FALSE.equals(made.get(fresh))||values.get(0)!=text||values.get(1)!=zero)return false;made.put(fresh,true);}
      else{if(opcode!=Opcodes.INVOKESTATIC)pop(stack,below);for(int k=0;k<args.length;k++)if(info(args[k].getInternalName())&&values.get(k)!=none&&!Boolean.TRUE.equals(made.get(values.get(k))))return false;}
     }
    }
   }
   return true;
  }
  /** The handler {@code i} calls when it calls one of {@code handlers} on its own class, the way its staticness allows. */
  MethodNode handler(AbstractInsnNode i){
   if(!(i instanceof MethodInsnNode call)||!call.owner.equals(owner.name))return null;
   MethodNode h=handlers.get(call.name+call.desc);if(h==null)return null;
   boolean isStatic=(h.access&Opcodes.ACC_STATIC)!=0;
   return isStatic==(call.getOpcode()==Opcodes.INVOKESTATIC)?h:null;
  }
 }
 private static Object pop(Deque<Object> stack,Object below){return stack.isEmpty()?below:stack.pop();}
 /** The locals {@code code[start..end]} loads before storing them itself. */
 private static Set<Integer> freeReads(List<AbstractInsnNode> code,int start,int end){
  Set<Integer> stored=new HashSet<>(),free=new HashSet<>();
  for(AbstractInsnNode i:code.subList(start,end+1)){if(store(i))stored.addAll(slots(i));else for(int slot:slots(i))if(!stored.contains(slot))free.add(slot);}
  return free;
 }
 /** Whether no jump, switch or exception range reaches into {@code first..last}: control enters the run only at its start. */
 private static boolean straight(AbstractInsnNode first,AbstractInsnNode last,Set<LabelNode> targets){
  for(AbstractInsnNode i=first.getNext();i!=null&&i!=last;i=i.getNext())if(i instanceof LabelNode label&&targets.contains(label))return false;
  return true;
 }
 private static boolean store(AbstractInsnNode i){return i.getOpcode()>=Opcodes.ISTORE&&i.getOpcode()<=Opcodes.ASTORE||i instanceof IincInsnNode;}
 /** The local slots an instruction loads, stores or increments; both halves of a wide one. */
 private static Set<Integer> slots(AbstractInsnNode i){
  if(i instanceof IincInsnNode inc)return Set.of(inc.var);
  if(!(i instanceof VarInsnNode v)||v.getOpcode()==Opcodes.RET)return Set.of();
  int opcode=v.getOpcode();boolean wide=opcode==Opcodes.LLOAD||opcode==Opcodes.DLOAD||opcode==Opcodes.LSTORE||opcode==Opcodes.DSTORE;
  return wide?Set.of(v.var,v.var+1):Set.of(v.var);
 }
 /** {@code CallbackInfo.<init>} or {@code CallbackInfoReturnable.<init>}: an id, the cancellable flag, and at most the value returned. */
 private static boolean infoConstructor(MethodInsnNode call){
  if(call.getOpcode()!=Opcodes.INVOKESPECIAL||!call.name.equals("<init>")||!info(call.owner))return false;
  Type[] args=Type.getArgumentTypes(call.desc);
  return args.length>=2&&args.length<=(call.owner.equals(RETURNABLE)?3:2)&&args[0].getDescriptor().equals("Ljava/lang/String;")&&args[1].getSort()==Type.BOOLEAN;
 }
 private static boolean info(String internalName){return INFO.equals(internalName)||RETURNABLE.equals(internalName);}
 private static int infos(String desc){int n=0;for(Type t:Type.getArgumentTypes(desc))if(t.getSort()==Type.OBJECT&&info(t.getInternalName()))n++;return n;}
 private static int words(String desc){return (Type.getArgumentsAndReturnSizes(desc)>>2)-1;}
 /** The mixin {@code @MixinMerged} says {@code m} was merged from, or null. */
 private static String merged(MethodNode m){
  List<AnnotationNode> all=new ArrayList<>();if(m.visibleAnnotations!=null)all.addAll(m.visibleAnnotations);if(m.invisibleAnnotations!=null)all.addAll(m.invisibleAnnotations);
  for(AnnotationNode a:all)if(a.desc.equals(MERGED)){if(a.values!=null)for(int k=0;k+1<a.values.size();k+=2)if("mixin".equals(a.values.get(k))&&a.values.get(k+1) instanceof String mixin)return mixin;return "?";}
  return null;
 }
}
