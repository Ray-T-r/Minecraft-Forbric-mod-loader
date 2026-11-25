/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.transform;
import java.util.ArrayList;import java.util.List;
import org.objectweb.asm.*;import org.objectweb.asm.tree.*;import org.objectweb.asm.tree.analysis.*;
import net.forbric.kernel.util.Caught;

/**
 * Restore the original group query and the original playback inside the native block sound implementation, without
 * replacing sound playback.
 *
 * <p>Vanilla's entity asked the state for its sound group and played the sound on itself ({@code this.playSound}); NeoForge
 * hands both to the block, whose default step and landing methods ask the state in context and play the sound on the
 * entity they are handed. The query is routed through {@code KernelBlockSoundQuery} and the playback through
 * {@code KernelBlockSoundPlayback}, so the guest wraps MixinEntitySoundCallbackAdapter opens around those methods answer
 * where vanilla's calls were. Each edit is made only where it finds its shape in both methods — one query, one
 * {@code playSound(SoundEvent, float, float)} on the entity parameter — and the other edit does not depend on it.
 */
public final class BlockSoundQueryInjector implements ClassTransformer {
	public static final String TARGET="net.neoforged.neoforge.common.extensions.IBlockExtension";
	private static final String STATE="net/minecraft/world/level/block/state/BlockState",QUERY="(Lnet/minecraft/world/level/LevelReader;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/world/level/block/SoundType;";
	/** The entity types the native methods are handed: the step's {@code Entity}, the landing's {@code LivingEntity}. */
	private static final List<String> ENTITIES=List.of("net/minecraft/world/entity/Entity","net/minecraft/world/entity/LivingEntity");
	private static final String PLAY="playSound",PLAY_DESC="(Lnet/minecraft/sounds/SoundEvent;FF)V";
	@Override public AnchorSet anchors(){return AnchorSet.of(new AnchorSet.Anchor(TARGET,AnchorSet.Severity.REQUIRED,"guest step and landing sound groups are lost in the native block sound methods"));}
	@Override public byte[] transform(String name,byte[] bytes,TransformContext context){if(!TARGET.equals(name))return bytes;ClassNode node=new ClassNode();new ClassReader(bytes).accept(node,0);
		List<MethodInsnNode> queries=new ArrayList<>(),plays=new ArrayList<>();
		for(MethodNode method:node.methods)if(method.name.equals("playStepSound")||method.name.equals("playFallSound")){
			for(var i:method.instructions)if(i instanceof MethodInsnNode call&&call.owner.equals(STATE)&&call.name.equals("getSoundType")&&call.desc.equals(QUERY))queries.add(call);
			MethodInsnNode play=played(node.name,method);if(play!=null)plays.add(play);
		}
		boolean query=queries.size()==2,play=plays.size()==2;
		if(!query&&!play)return bytes;
		if(query)for(MethodInsnNode call:queries){call.setOpcode(Opcodes.INVOKESTATIC);call.owner="net/forbric/kernel/runtime/KernelBlockSoundQuery";call.name="sound";call.desc="(L"+STATE+";"+QUERY.substring(1);call.itf=false;}
		// Vanilla's entity played on itself; here the block plays on the entity it is handed, which is a vanilla Entity.
		if(play)for(MethodInsnNode call:plays){call.setOpcode(Opcodes.INVOKESTATIC);call.owner="net/forbric/kernel/runtime/KernelBlockSoundPlayback";call.name="play";call.desc="(Lnet/minecraft/world/entity/Entity;"+PLAY_DESC.substring(1);call.itf=false;}
		ClassWriter writer=new ClassWriter(0);node.accept(writer);return writer.toByteArray();}
	/**
	 * The method's one {@code playSound(SoundEvent, float, float)} call on its entity parameter: owned by the parameter's
	 * own type, its receiver that parameter as handed in (never stored over). Null where the method makes none, or more.
	 */
	private static MethodInsnNode played(String owner,MethodNode method){
		Type[] params=Type.getArgumentTypes(method.desc);int slot=(method.access&Opcodes.ACC_STATIC)==0?1:0,entity=-1;String type=null;
		for(Type param:params){if(param.getSort()==Type.OBJECT&&ENTITIES.contains(param.getInternalName())){if(entity>=0)return null;entity=slot;type=param.getInternalName();}slot+=param.getSize();}
		if(entity<0)return null;
		MethodInsnNode found=null;
		for(var i:method.instructions){
			if(i instanceof VarInsnNode store&&store.var==entity&&store.getOpcode()==Opcodes.ASTORE)return null;
			if(i instanceof MethodInsnNode call&&call.name.equals(PLAY)&&call.desc.equals(PLAY_DESC)){if(found!=null||call.getOpcode()!=Opcodes.INVOKEVIRTUAL||!call.owner.equals(type))return null;found=call;}
		}
		if(found==null)return null;
		Frame<SourceValue>[] frames;
		try{frames=new Analyzer<>(new SourceInterpreter()).analyze(owner,method);}
		catch(AnalyzerException unreadable){Caught.warn(unreadable,"%s.%s%s could not be read; its sound playback is left as it is",owner,method.name,method.desc);return null;}
		Frame<SourceValue> frame=frames[method.instructions.indexOf(found)];if(frame==null)return null;
		SourceValue receiver=frame.getStack(frame.getStackSize()-1-Type.getArgumentTypes(PLAY_DESC).length);
		return receiver.insns.size()==1&&receiver.insns.iterator().next() instanceof VarInsnNode load&&load.getOpcode()==Opcodes.ALOAD&&load.var==entity?found:null;
	}
}
