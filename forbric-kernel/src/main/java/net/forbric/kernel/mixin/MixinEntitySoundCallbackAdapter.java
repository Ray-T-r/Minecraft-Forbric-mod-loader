/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;
import java.util.*;import java.util.function.BiFunction;import java.util.function.Function;
import org.objectweb.asm.*;import org.objectweb.asm.tree.*;
import net.forbric.api.Ecosystem;

/**
 * Carry an authored sound-group or sound-playback callback into native playback, with lazy native lookup and the captures
 * it was written for.
 *
 * <p>A guest hooks vanilla's {@code state.getSoundType()}, or the {@code this.playSound(...)} that plays what it answered,
 * in a method that plays a block's sound. The native platform hands that playback to the block
 * ({@code BlockState.playStepSound}/{@code playFallSound}), whose implementation asks the state for its sound group and
 * plays it on the entity it is handed itself; KernelBoot's BlockSoundQueryInjector makes that ask consult
 * {@code BlockSoundCallbackScope}'s query frames and that playback its playback frames (opened for that entity). So the
 * hook becomes a wrap of the native playback call in the methods its own selectors bind, which opens a frame around it,
 * and the handler answers from inside the native query or playback, handed the native call (for whatever its handler
 * passes on) as its original. Only the methods the selectors bind: a step wrap written for {@code playStepSound} is not a
 * wrap of the muffled or combination steps, which vanilla plays without calling it.
 *
 * <p>The query may be wrapped ({@code @WrapOperation}), its value modified ({@code @ModifyExpressionValue}) or the call
 * redirected ({@code @Redirect}); the playback wrapped or redirected. Each frame calls the handler the way its injector
 * would have: a wrap with the next frame inward as its {@code Operation}, a value modifier with that frame's answer, a
 * redirect alone, the call it replaced never made. One hook of one call per mixin: two would be told apart only by
 * guessing.
 *
 * <p>Each {@code @Local} the handler captures is read where the wrap now stands, in the same method, at the slot holding
 * the value it captured at the vanilla call ({@link MixinLocalCapture}), never by the position it was declared in; a
 * target argument Mixin appends after the operands is the {@code @Local(argsOnly = true)} it stands for
 * ({@link MixinHandlerShape#of(MethodNode, String, MethodNode)}) and is read the same way. Any other extra —
 * {@code @Share}, other sugar — is not served, and the handler is left as written. The point is read as Mixin reads its
 * target: whitespace and a dotted owner name the same call, and a target without an owner or descriptor names it where
 * vanilla's method makes no other such call ({@link MixinCallbackShape#names}).
 */
public final class MixinEntitySoundCallbackAdapter {
	public static final String PROPERTY="forbric.entitySoundCallbacks";
	private static final String STATE="net/minecraft/world/level/block/state/BlockState", SOUND="net/minecraft/world/level/block/SoundType", EVENT="net/minecraft/sounds/SoundEvent", OP=MixinWrapOperationShim.OPERATION, SCOPE="net/forbric/kernel/interop/BlockSoundCallbackScope", FUNCTION="java/util/function/Function";
	private static final MixinFit.Member VANILLA=new MixinFit.Member(STATE,"getSoundType","()L"+SOUND+";");
	/**
	 * A native playback call whose block implementation asks the scope (BlockSoundQueryInjector's two methods), and the
	 * playback vanilla made where it now stands: the entity's own {@code playSound}, owned by the type the native method is
	 * handed the entity as.
	 */
	private record Seam(MixinFit.Member playback,MixinFit.Member played){}
	private static final List<Seam> SEAMS=List.of(
			new Seam(new MixinFit.Member(STATE,"playStepSound","(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/Entity;FF)V"),
					new MixinFit.Member("net/minecraft/world/entity/Entity","playSound","(L"+EVENT+";FF)V")),
			new Seam(new MixinFit.Member(STATE,"playFallSound","(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/LivingEntity;)V"),
					new MixinFit.Member("net/minecraft/world/entity/LivingEntity","playSound","(L"+EVENT+";FF)V")));
	/** The calls a hook may name: the query, and each seam's playback. */
	private static final List<MixinFit.Member> HOOKED;
	static{List<MixinFit.Member> hooked=new ArrayList<>(List.of(VANILLA));for(Seam seam:SEAMS)hooked.add(seam.played());HOOKED=List.copyOf(hooked);}
	private static final List<String> KINDS=List.of("WrapOperation","ModifyExpressionValue","Redirect");
	/** The injector values a wrap carries over; a hook with any other ({@code @Redirect}'s constraints) is left as written. */
	private static final Set<String> CARRIED=Set.of("method","at","remap","require","expect","allow","order");
	private static final String WRAP="Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
	private MixinEntitySoundCallbackAdapter() { }
	public static int adapt(ClassNode mixin,Function<String,ClassNode> targets){return adapt(mixin,targets,NativeGameReferences::reference);}
	public static int adapt(ClassNode mixin,Function<String,ClassNode> targets,BiFunction<Ecosystem,String,ClassNode> references){
		if(mixin==null||"off".equalsIgnoreCase(net.forbric.kernel.util.ForbricSwitches.get(PROPERTY))||MixinFit.mixinTargets(mixin).size()!=1)return 0;
		String owner=MixinFit.mixinTargets(mixin).getFirst();ClassNode target=targets.apply(owner);if(target==null)return 0;
		Map<MethodNode,Set<MixinFit.Member>> hooks=new LinkedHashMap<>();
		for(MethodNode method:mixin.methods)if(kind(method)!=null){Set<MixinFit.Member> named=new HashSet<>();for(MixinFit.Member call:HOOKED)if(at(method,call))named.add(call);if(!named.isEmpty())hooks.put(method,named);}
		int adapted=0;
		for(var hook:hooks.entrySet()){
			// One hook of one call per mixin: two would be told apart only by guessing.
			if(hooks.entrySet().stream().anyMatch(other->other.getKey()!=hook.getKey()&&!Collections.disjoint(other.getValue(),hook.getValue())))continue;
			adapted+=adapt(mixin,hook.getKey(),owner,target,references);
		}
		return adapted;
	}
	private static int adapt(ClassNode mixin,MethodNode original,String owner,ClassNode target,BiFunction<Ecosystem,String,ClassNode> references){
		String kind=kind(original);AnnotationNode injector=MixinFit.injectorOf(original);
		if(injector.values==null)return 0;for(int i=0;i+1<injector.values.size();i+=2)if(!CARRIED.contains(injector.values.get(i)))return 0;
		List<MethodNode> hosts=MixinTargetSelectors.bound(original,target);if(hosts==null||hosts.isEmpty())return 0;
		ClassNode nativeClass=references==null?null:references.apply(MixinStubRebind.ecosystemOf(mixin.name),owner);
		List<MethodNode> natives=nativeClass==null?null:MixinTargetSelectors.bound(original,nativeClass);
		Seam seam=null;MixinFit.Member hooked=null;Map<Integer,Integer> captures=null;List<MixinHandlerShape.Extra> extras=null;
		for(MethodNode host:hosts){
			if(host.instructions==null)return 0;
			Seam found=null;for(Seam each:SEAMS)if(!calls(host,each.playback()).isEmpty()){if(found!=null)return 0;found=each;}
			if(found==null||seam!=null&&!seam.equals(found))return 0;seam=found;
			// The call the hook names: the query, or the playback vanilla made where the native method now plays.
			MixinFit.Member call=at(original,VANILLA)?VANILLA:at(original,found.played())?found.played():null;
			if(call==null||!calls(host,call).isEmpty())return 0;   // the call is here: the hook binds as written
			hooked=call;
			MethodNode nativeHost=null;
			if(natives!=null){List<MethodNode> paired=natives.stream().filter(m->m.name.equals(host.name)).toList();if(paired.size()!=1)return 0;nativeHost=paired.getFirst();
				// One playback call where vanilla made the hooked call once: the occurrences pair in order.
				if(calls(nativeHost,call).size()!=calls(host,found.playback()).size()||!selectsOnly(original,nativeHost,call))return 0;}
			else if(!spelled(original,call))return 0;   // a point without owner or descriptor names the call only where vanilla's body says so
			// The operands and captures, read against the method the hook was written for: a target argument it appends is an implicit @Local.
			MethodNode written=nativeHost!=null?nativeHost:host;
			MixinHandlerShape read=MixinHandlerShape.of(original,written.desc,written);String operands=operands(kind,call);
			if(read==null||operands==null||!read.operands(operands)||read.extras().stream().anyMatch(e->e.role()!=MixinHandlerShape.Role.LOCAL))return 0;
			if(extras==null)extras=read.extras();
			List<MethodInsnNode> at=calls(host,found.playback());
			for(int i=0;i<at.size();i++){
				Map<Integer,Integer> proved=MixinLocalCapture.slots(original,target.name,nativeHost,nativeHost==null?null:calls(nativeHost,call).get(i),host,at.get(i));
				if(proved==null||captures!=null&&!captures.equals(proved))return 0;   // one annotation must read the same slot everywhere
				captures=proved;
			}
		}
		if(seam==null||captures==null||extras==null)return 0;
		MixinFit.Member playback=seam.playback();boolean played=hooked!=VANILLA,stat=(original.access&Opcodes.ACC_STATIC)!=0;
		// The wrap of the playback call carries the hook's own values over, in the methods its selectors bind.
		AnnotationNode point=MixinFit.atNodes(injector).getFirst();
		AnnotationNode wrap=new AnnotationNode(WRAP);wrap.values=new ArrayList<>();
		for(int i=0;i+1<injector.values.size();i+=2){wrap.values.add(injector.values.get(i));wrap.values.add("at".equals(injector.values.get(i))?new ArrayList<>(List.of(point)):injector.values.get(i+1));}
		List<String> methods=new ArrayList<>();for(MethodNode host:hosts)methods.add(host.name+host.desc);
		MixinPlayerWorldCallbackAdapter.set(wrap,"method",methods);MixinPlayerWorldCallbackAdapter.set(point,"target","L"+playback.owner()+";"+playback.name()+playback.desc());
		// The wrapper: (state, playback arguments, Operation, the handler's captures at their proven slots) → void.
		Type[] playArgs=Type.getArgumentTypes(playback.desc());
		List<Type> wrapperParams=new ArrayList<>();wrapperParams.add(Type.getObjectType(STATE));wrapperParams.addAll(List.of(playArgs));wrapperParams.add(Type.getObjectType(OP));for(var extra:extras)wrapperParams.add(extra.type());
		String name=original.name;
		MethodNode wrapper=new MethodNode(Opcodes.ACC_PRIVATE|(stat?Opcodes.ACC_STATIC:0),name,Type.getMethodDescriptor(Type.VOID_TYPE,wrapperParams.toArray(Type[]::new)),null,null);wrapper.visibleAnnotations=new ArrayList<>(List.of(wrap));
		@SuppressWarnings("unchecked") List<AnnotationNode>[] sugar=new List[wrapperParams.size()];int firstExtra=playArgs.length+2;
		for(int j=0;j<extras.size();j++)sugar[firstExtra+j]=new ArrayList<>(List.of(MixinLocalCapture.at(extras.get(j).sugar(),captures.get(extras.get(j).parameter()))));
		wrapper.invisibleParameterAnnotations=sugar;wrapper.invisibleAnnotableParameterCount=wrapperParams.size();
		original.name+="$forbricOriginal";MixinCarrierCallbackAdapters.removeInjector(original,injector);original.invisibleParameterAnnotations=null;original.visibleParameterAnnotations=null;
		MethodNode callback=callback(mixin,original,name+"$forbricSound",stat,extras,kind,hooked);mixin.methods.add(callback);
		int[] slots=new int[wrapperParams.size()];int slot=stat?0:1;for(int i=0;i<wrapperParams.size();i++){slots[i]=slot;slot+=wrapperParams.get(i).getSize();}
		int op=playArgs.length+1,prev=slot;
		InsnList c=wrapper.instructions;
		// A playback frame is opened for the entity this playback is handed: the native method plays on it.
		if(played){int entity=-1;for(int i=0;i<playArgs.length;i++)if(playArgs[i].getInternalName().equals(hooked.owner()))entity=i;c.add(new VarInsnNode(Opcodes.ALOAD,slots[1+entity]));}
		// The frame's callback captures the handler's own values, read here where the wrap stands.
		List<Type> captured=new ArrayList<>();if(!stat){c.add(new VarInsnNode(Opcodes.ALOAD,0));captured.add(Type.getObjectType(mixin.name));}
		for(int j=0;j<extras.size();j++){c.add(new VarInsnNode(extras.get(j).type().getOpcode(Opcodes.ILOAD),slots[firstExtra+j]));captured.add(extras.get(j).type());}
		c.add(new InvokeDynamicInsnNode("apply",Type.getMethodDescriptor(Type.getType(Function.class),captured.toArray(Type[]::new)),new Handle(Opcodes.H_INVOKESTATIC,"java/lang/invoke/LambdaMetafactory","metafactory","(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",false),Type.getMethodType("(Ljava/lang/Object;)Ljava/lang/Object;"),new Handle(stat?Opcodes.H_INVOKESTATIC:Opcodes.H_INVOKEVIRTUAL,mixin.name,callback.name,callback.desc,false),Type.getMethodType("([Ljava/lang/Object;)Ljava/lang/Object;")));
		c.add(played?new MethodInsnNode(Opcodes.INVOKESTATIC,SCOPE,"enterPlayback","(Ljava/lang/Object;L"+FUNCTION+";)Ljava/lang/Object;",false):new MethodInsnNode(Opcodes.INVOKESTATIC,SCOPE,"enter","(L"+FUNCTION+";)Ljava/lang/Object;",false));
		c.add(new VarInsnNode(Opcodes.ASTORE,prev));LabelNode start=new LabelNode(),end=new LabelNode(),fail=new LabelNode();c.add(start);
		// original.call(state, playback arguments...): the native playback, which asks the open frames.
		c.add(new VarInsnNode(Opcodes.ALOAD,slots[op]));pushInt(c,op);c.add(new TypeInsnNode(Opcodes.ANEWARRAY,"java/lang/Object"));
		for(int i=0;i<op;i++){c.add(new InsnNode(Opcodes.DUP));pushInt(c,i);Type type=wrapperParams.get(i);c.add(new VarInsnNode(type.getOpcode(Opcodes.ILOAD),slots[i]));box(c,type);c.add(new InsnNode(Opcodes.AASTORE));}
		c.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE,OP,"call","([Ljava/lang/Object;)Ljava/lang/Object;",true));c.add(new InsnNode(Opcodes.POP));c.add(end);leave(c,prev,played);c.add(new InsnNode(Opcodes.RETURN));c.add(fail);
		List<Object> locals=new ArrayList<>();if(!stat)locals.add(mixin.name);for(Type type:wrapperParams)locals.add(frameType(type));locals.add("java/lang/Object");
		c.add(new FrameNode(Opcodes.F_FULL,locals.size(),locals.toArray(),1,new Object[]{"java/lang/Throwable"}));c.add(new VarInsnNode(Opcodes.ASTORE,prev+1));leave(c,prev,played);c.add(new VarInsnNode(Opcodes.ALOAD,prev+1));c.add(new InsnNode(Opcodes.ATHROW));
		wrapper.tryCatchBlocks.add(new TryCatchBlockNode(start,end,fail,null));wrapper.maxStack=9+captured.size()*2;wrapper.maxLocals=prev+2;mixin.methods.add(wrapper);
		return 1;
	}
	/** The injector kind a hook is written with, among those served; null for any other. */
	private static String kind(MethodNode method){for(String kind:KINDS)if(MixinCallbackShape.kind(method,kind))return kind;return null;}
	/**
	 * The operands a {@code kind} hook of {@code call} takes, as a method descriptor: a wrap the call's receiver and
	 * arguments then its {@code Operation}, a value modifier the value, a redirect the receiver and arguments. Null where
	 * the kind cannot hook the call (a value modifier of a playback, which has none).
	 */
	private static String operands(String kind,MixinFit.Member call){
		String receiver="L"+call.owner()+";",arguments=call.desc().substring(1,call.desc().indexOf(')')),returns=call.desc().substring(call.desc().indexOf(')')+1);
		return switch(kind){
			case "WrapOperation"->"("+receiver+arguments+"L"+OP+";)"+returns;
			case "ModifyExpressionValue"->"V".equals(returns)?null:"("+returns+")"+returns;
			default->"("+receiver+arguments+")"+returns;
		};
	}
	/**
	 * Whether the handler's one point is an INVOKE that may name {@code member}, on every occurrence, however the target
	 * is spelled: whitespace, a dotted owner, and — told apart per method by {@link #selectsOnly} — no owner or no descriptor.
	 */
	private static boolean at(MethodNode handler,MixinFit.Member member){
		AnnotationNode injector=MixinFit.injectorOf(handler);if(injector==null||MixinFit.atNodes(injector).size()!=1)return false;
		AnnotationNode point=MixinFit.atNodes(injector).getFirst();
		if(!"INVOKE".equals(MixinFit.value(point,"value"))||MixinFit.value(point,"shift")!=null||MixinFit.value(point,"by")!=null||MixinFit.value(point,"opcode")!=null||MixinFit.value(point,"args")!=null)return false;
		Object ordinal=MixinFit.value(point,"ordinal");if(ordinal!=null&&!Integer.valueOf(-1).equals(ordinal))return false;
		return MixinCallbackShape.covers(point,member(member));
	}
	/** Whether the handler's point selects, in the vanilla body {@code nativeHost}, exactly the calls of {@code member}. */
	private static boolean selectsOnly(MethodNode handler,MethodNode nativeHost,MixinFit.Member member){
		return MixinCallbackShape.names(MixinFit.atNodes(MixinFit.injectorOf(handler)).getFirst(),member(member),nativeHost);
	}
	/** Whether the handler's point spells {@code member} with its owner and descriptor, so no body is needed to read it. */
	private static boolean spelled(MethodNode handler,MixinFit.Member member){
		return MixinCallbackShape.names(MixinFit.atNodes(MixinFit.injectorOf(handler)).getFirst(),member(member),null);
	}
	private static String member(MixinFit.Member member){return "L"+member.owner()+";"+member.name()+member.desc();}
	private static List<MethodInsnNode> calls(MethodNode method,MixinFit.Member member){List<MethodInsnNode> found=new ArrayList<>();for(var i:method.instructions)if(i instanceof MethodInsnNode call&&call.owner.equals(member.owner())&&call.name.equals(member.name())&&call.desc.equals(member.desc()))found.add(call);return found;}
	private static void leave(InsnList c,int slot,boolean played){c.add(new VarInsnNode(Opcodes.ALOAD,slot));c.add(new MethodInsnNode(Opcodes.INVOKESTATIC,SCOPE,played?"leavePlayback":"leave","(Ljava/lang/Object;)V",false));}
	/**
	 * {@code (captures..., Object[] args) → the handler's answer}: for the query {@code args} is {@code [state, pos, original]}
	 * and the answer the sound group; for a playback {@code [entity, sound, volume, pitch, original]} and null. The handler
	 * is called as its injector calls it, its original (when it takes one) the next frame inward.
	 */
	private static MethodNode callback(ClassNode mixin,MethodNode original,String name,boolean stat,List<MixinHandlerShape.Extra> extras,String kind,MixinFit.Member hooked){
		List<Type> params=new ArrayList<>();for(var extra:extras)params.add(extra.type());params.add(Type.getType(Object[].class));
		MethodNode fn=new MethodNode(Opcodes.ACC_PRIVATE|(stat?Opcodes.ACC_STATIC:0),name,Type.getMethodDescriptor(Type.getType(Object.class),params.toArray(Type[]::new)),null,null);InsnList c=fn.instructions;
		int slot=stat?0:1;int[] slots=new int[params.size()];for(int i=0;i<params.size();i++){slots[i]=slot;slot+=params.get(i).getSize();}int args=slots[params.size()-1];
		if(!stat)c.add(new VarInsnNode(Opcodes.ALOAD,0));
		if(hooked==VANILLA){
			switch(kind){
				case "WrapOperation"->{element(c,args,0,STATE);element(c,args,2,FUNCTION);c.add(new MethodInsnNode(Opcodes.INVOKESTATIC,MixinWrapOperationShim.RUNTIME,"applied","(L"+FUNCTION+";)L"+OP+";",false));}
				// The value: the next frame inward (or the native query) on the state the frame was asked about.
				case "ModifyExpressionValue"->{element(c,args,2,FUNCTION);c.add(new VarInsnNode(Opcodes.ALOAD,args));pushInt(c,0);c.add(new InsnNode(Opcodes.AALOAD));c.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE,FUNCTION,"apply","(Ljava/lang/Object;)Ljava/lang/Object;",true));c.add(new TypeInsnNode(Opcodes.CHECKCAST,SOUND));}
				default->element(c,args,0,STATE);   // a redirect answers alone: the query it replaced is not made
			}
		}else{
			element(c,args,0,hooked.owner());Type[] arguments=Type.getArgumentTypes(hooked.desc());
			for(int i=0;i<arguments.length;i++)unboxed(c,args,i+1,arguments[i]);
			if("WrapOperation".equals(kind)){element(c,args,arguments.length+1,FUNCTION);c.add(new MethodInsnNode(Opcodes.INVOKESTATIC,MixinWrapOperationShim.RUNTIME,"called","(L"+FUNCTION+";)L"+OP+";",false));}
		}
		for(int j=0;j<extras.size();j++)c.add(new VarInsnNode(extras.get(j).type().getOpcode(Opcodes.ILOAD),slots[j]));
		c.add(MixinHandlerShim.callOwn(mixin,stat,original.name,original.desc));
		if(Type.getReturnType(original.desc).getSort()==Type.VOID)c.add(new InsnNode(Opcodes.ACONST_NULL));
		c.add(new InsnNode(Opcodes.ARETURN));fn.maxStack=8+extras.size()*2;fn.maxLocals=slot;MixinCallbackShape.uniqueMember(fn);return fn;
	}
	private static void element(InsnList c,int array,int index,String type){c.add(new VarInsnNode(Opcodes.ALOAD,array));pushInt(c,index);c.add(new InsnNode(Opcodes.AALOAD));c.add(new TypeInsnNode(Opcodes.CHECKCAST,type));}
	/** Element {@code index} of {@code array} as a value of {@code type}: a primitive read off the boxed number it was passed as. */
	private static void unboxed(InsnList c,int array,int index,Type type){
		if(type.getSort()==Type.OBJECT||type.getSort()==Type.ARRAY){element(c,array,index,type.getInternalName());return;}
		if(type.getSort()==Type.BOOLEAN){element(c,array,index,"java/lang/Boolean");c.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,"java/lang/Boolean","booleanValue","()Z",false));return;}
		if(type.getSort()==Type.CHAR){element(c,array,index,"java/lang/Character");c.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,"java/lang/Character","charValue","()C",false));return;}
		String value=switch(type.getSort()){case Type.BYTE->"byteValue";case Type.SHORT->"shortValue";case Type.INT->"intValue";case Type.LONG->"longValue";case Type.FLOAT->"floatValue";default->"doubleValue";};
		element(c,array,index,"java/lang/Number");c.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,"java/lang/Number",value,"()"+type.getDescriptor(),false));
	}
	private static void pushInt(InsnList c,int value){if(value>=-1&&value<=5)c.add(new InsnNode(Opcodes.ICONST_0+value));else c.add(new IntInsnNode(Opcodes.BIPUSH,value));}
	private static void box(InsnList c,Type type){
		String wrapper=switch(type.getSort()){case Type.BOOLEAN->"java/lang/Boolean";case Type.BYTE->"java/lang/Byte";case Type.CHAR->"java/lang/Character";case Type.SHORT->"java/lang/Short";case Type.INT->"java/lang/Integer";case Type.LONG->"java/lang/Long";case Type.FLOAT->"java/lang/Float";case Type.DOUBLE->"java/lang/Double";default->null;};
		if(wrapper!=null)c.add(new MethodInsnNode(Opcodes.INVOKESTATIC,wrapper,"valueOf","("+type.getDescriptor()+")L"+wrapper+";",false));
	}
	private static Object frameType(Type t){return switch(t.getSort()){case Type.BOOLEAN,Type.BYTE,Type.CHAR,Type.SHORT,Type.INT->Opcodes.INTEGER;case Type.FLOAT->Opcodes.FLOAT;case Type.LONG->Opcodes.LONG;case Type.DOUBLE->Opcodes.DOUBLE;default->t.getInternalName();};}
}
