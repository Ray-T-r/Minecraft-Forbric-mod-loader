/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import net.forbric.kernel.boot.DefinedMethodContracts.MethodContract;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.Type;

/** Definition witnesses for a native-source tag view fed by current physical samples. */
public final class KernelTagSourceContracts {
	/**
	 * A field the copied source touches, as natively declared. {@code finalImmaterial}: the injector proved that whether
	 * the field is final cannot change what the copy reads (see {@link #sameFieldShape}); otherwise every flag must match.
	 */
	public record FieldShape(String owner,String name,String descriptor,int flags,boolean finalImmaterial){
		public FieldShape(String owner,String name,String descriptor,int flags){this(owner,name,descriptor,flags,false);}
	}
	/**
	 * {@code freshTrackers}: the live constructor makes no tracker of its own (NeoForge's fills its map by fluid type, lazily),
	 * so the copied native constructor body makes the view's, one per constructor tag; otherwise it takes over the trackers
	 * the live constructor made for its tags, and the view stands only while each of them is there.
	 */
	public record Schema(String owner,String mapField,String readyField,String tracker,String tag,
			MethodContract update,List<MethodContract>definitions,List<MethodContract>vectorMethods,
			Map<String,Integer>accessFlags,List<FieldShape>fields,MethodContract fluidQuery,MethodContract fluidTypeGetter,boolean freshTrackers){
		public Schema{definitions=List.copyOf(definitions);vectorMethods=List.copyOf(vectorMethods);accessFlags=Map.copyOf(accessFlags);fields=List.copyOf(fields);}
		/** A view that takes over the live constructor's trackers. */
		public Schema(String owner,String mapField,String readyField,String tracker,String tag,MethodContract update,List<MethodContract>definitions,
				List<MethodContract>vectorMethods,Map<String,Integer>accessFlags,List<FieldShape>fields,MethodContract fluidQuery,MethodContract fluidTypeGetter){
			this(owner,mapField,readyField,tracker,tag,update,definitions,vectorMethods,accessFlags,fields,fluidQuery,fluidTypeGetter,false);
		}
	}
	private record FieldSets(Set<String>all,Set<String>mutableOwner){ }
	private static final Map<String,Schema>SCHEMAS=new ConcurrentHashMap<>();
	private static final Set<String>DIAGNOSTICS=ConcurrentHashMap.newKeySet(),BESIDE=ConcurrentHashMap.newKeySet();
	private static final Map<String,FieldSets>FIELD_KEYS=new ConcurrentHashMap<>();
	private KernelTagSourceContracts(){ }
	public static void register(String key,Schema schema){Schema old=SCHEMAS.putIfAbsent(key,schema);if(old!=null&&!old.equals(schema))throw new Caught.Invariant("Ambiguous native source tag schema "+key);}
	public static Schema schema(String key){return SCHEMAS.get(key);}
	/** Constructor and update guards do not invoke a game query. */
	public static boolean validates(Object receiver,String key){
		Schema schema=SCHEMAS.get(key);if(schema==null||receiver==null)return false;
		try{
			ClassLoader loader=receiver.getClass().getClassLoader();Class<?>owner=Class.forName(schema.owner().replace('/','.'),false,loader);
			Field map=owner.getDeclaredField(schema.mapField()),ready=owner.getDeclaredField(schema.readyField());
			if(!owner.isInstance(receiver)||!Modifier.isFinal(map.getModifiers())||Modifier.isStatic(map.getModifiers())||map.getType()!=Map.class||ready.getType()!=boolean.class||Modifier.isStatic(ready.getModifiers()))return decline(receiver,key,"source fields are unavailable or changed",false);
			// The native update as registered, or as registered beside observing callbacks other mixins wove into it -- the kernel's
			// carrier adapters move Fabric mods' callbacks on the vanilla update exactly there. A handler that writes a field the
			// copied source touches, reads a mutable map/owner field, calls into a tracker, or lets the tracker or controller escape
			// to an external helper is not proved harmless to it and keeps the view declined.
			List<DefinedMethodContracts.Observer>beside=DefinedMethodContracts.validatesBeside(receiver,schema.update());
			if(beside==null){List<String>merged=DefinedMethodContracts.mergedCalls(receiver,schema.update());return decline(receiver,key,"native update dispatch/final hash is unavailable or changed"+(merged.isEmpty()?"":"; it calls handlers other mixins merged: "+String.join(", ",merged)),false);}
			for(DefinedMethodContracts.Observer observer:beside){String touched=touches(key,schema,observer);if(touched!=null)return decline(receiver,key,"native update calls "+observer.id()+", which "+touched,false);}
			for(MethodContract method:schema.definitions()){
				Class<?>declaration=Class.forName(method.owner(),false,loader);if(!DefinedMethodContracts.observed(declaration.getClassLoader(),method))return decline(receiver,key,"final source dependency is unavailable or changed: "+method.owner()+"."+method.name()+method.descriptor(),false);
				Integer expected=schema.accessFlags().get(method.owner()+"#"+method.name()+method.descriptor());if(expected!=null&&!sameAccess(declaration,method,expected))return decline(receiver,key,"source method synchronization/native/static flags changed: "+method.owner()+"."+method.name()+method.descriptor(),false);
			}
			for(FieldShape shape:schema.fields()){
				Class<?>declaration=Class.forName(shape.owner().replace('/','.'),false,loader);Field field=declaration.getDeclaredField(shape.name());
				// The finalImmaterial window proof assumed no guest callbacks run in the flow window; only relax final when update is exact.
				if(!Type.getDescriptor(field.getType()).equals(shape.descriptor())||!sameFieldShape(field.getModifiers(),shape.flags(),shape.finalImmaterial()&&beside.isEmpty()))return decline(receiver,key,"source field shape changed: "+shape.owner()+"."+shape.name(),false);
			}
			if(!beside.isEmpty()&&BESIDE.add(key+":"+receiver.getClass().getName()+"@"+System.identityHashCode(loader)))ForbricLog.info("[Forbric/Mixin] source tag view stands beside %d observing callback(s) other mixins wove into the native update: %s (source=%s)",beside.size(),String.join(", ",beside.stream().map(DefinedMethodContracts.Observer::id).toList()),key);
			return true;
		}catch(ReflectiveOperationException|RuntimeException|LinkageError unknown){Caught.warn(unknown,"[Forbric/Mixin] source tag view was not updated; native type queries retained: source field/definition proof is unavailable (source=%s)",key);return false;}
	}
	/**
	 * What an observing callback's handler does to the view's own state: writes a field the copied source touches, reads a
	 * mutable owner/map field, calls into a tracker, or lets the tracker or controller escape to an external method or
	 * storage; null for none of those.
	 */
	private static String touches(String key,Schema schema,DefinedMethodContracts.Observer observer){
		// Asked at every update: the schema's field names are spelled once.
		FieldSets fields=FIELD_KEYS.computeIfAbsent(key,k->{
			Set<String>all=new HashSet<>(),mutableOwner=new HashSet<>();
			for(FieldShape field:schema.fields()){
				String name=field.owner()+"."+field.name();all.add(name);
				if("Ljava/util/Map;".equals(field.descriptor())||field.owner().equals(schema.owner())&&(field.descriptor().startsWith("L")||field.descriptor().startsWith("[")))mutableOwner.add(name);
			}
			return new FieldSets(Set.copyOf(all),Set.copyOf(mutableOwner));
		});
		for(String write:observer.writes())if(fields.all().contains(write))return "writes "+write;
		for(String read:observer.reads())if(fields.mutableOwner().contains(read))return "reads "+read;
		String tracker=schema.tracker(),owner=schema.owner();
		for(String call:observer.calls()){
			int dot=call.indexOf('.'),paren=dot<0?-1:call.indexOf('(',dot+1);
			if(dot<0||paren<0)return "calls "+call;
			String callOwner=call.substring(0,dot);
			if(callOwner.equals(tracker))return "calls "+call;
			if(!callOwner.equals(owner)){
				for(Type arg:Type.getArgumentTypes(call.substring(paren))){
					Type base=arg.getSort()==Type.ARRAY?arg.getElementType():arg;
					if(base.getSort()==Type.OBJECT&&(base.getInternalName().equals(tracker)||base.getInternalName().equals(owner)))return "passes "+base.getInternalName()+" to "+call;
				}
			}
		}
		if(observer.escapes().contains(tracker))return "lets "+tracker+" escape";
		if(observer.escapes().contains(owner))return "lets "+owner+" escape";
		return null;
	}
	/**
	 * Whether a field the copied source reads or writes still means to it what it meant natively.
	 *
	 * <p>Access, static-ness, volatility and transience must always match: each changes what a field instruction links
	 * to or how it reads. So must {@code final}, unless the injector proved it immaterial for this field. Then only one
	 * direction declines: a field that became final would make a copied write outside a constructor illegal. One that
	 * is no longer final -- a mixin's {@code @Mutable} shadow strips the flag, as one making {@code Vec3}'s coordinates
	 * writable does -- leaves every copied read and write as legal and as meaningful as it was. The proof is about time:
	 * the copy reads the sampled vector later than native code does, and what lies between is only method bodies
	 * proved unchanged that write no field of the vector's class; native code runs beside the same mixin, so whatever
	 * else changes such a field changes it for both.
	 */
	static boolean sameFieldShape(int runtime,int nativeFlags,boolean finalImmaterial){
		int exact=Modifier.PUBLIC|Modifier.PRIVATE|Modifier.PROTECTED|Modifier.STATIC|Modifier.VOLATILE|Modifier.TRANSIENT|(finalImmaterial?0:Modifier.FINAL);
		if((runtime&exact)!=(nativeFlags&exact))return false;
		return (runtime&Modifier.FINAL)==0||(nativeFlags&Modifier.FINAL)!=0;
	}
	public static boolean validatesVector(Object receiver,Object vector,String key){
		Schema schema=SCHEMAS.get(key);if(schema==null||vector==null)return vector==null;
		for(MethodContract method:schema.vectorMethods())if(!DefinedMethodContracts.validates(vector,method))return decline(receiver,key,"native concrete or changed vector dispatch takes precedence: "+method.owner()+"."+method.name()+method.descriptor(),true);
		return true;
	}
	private static boolean sameAccess(Class<?>owner,MethodContract contract,int expected){
		int flags=Modifier.SYNCHRONIZED|Modifier.STATIC|Modifier.NATIVE|Modifier.ABSTRACT;
		// JVM class initialization has no reflective Method; its final bytecode was already witnessed above.
		if(contract.name().equals("<clinit>"))return(expected&Modifier.STATIC)!=0&&(expected&(Modifier.NATIVE|Modifier.ABSTRACT))==0;
		if(contract.name().equals("<init>")){for(Constructor<?>constructor:owner.getDeclaredConstructors())if(Type.getConstructorDescriptor(constructor).equals(contract.descriptor()))return(constructor.getModifiers()&flags)==(expected&flags);return false;}
		for(Method method:owner.getDeclaredMethods())if(method.getName().equals(contract.name())&&Type.getMethodDescriptor(method).equals(contract.descriptor()))return(method.getModifiers()&flags)==(expected&flags);return false;
	}
	public static boolean validatesFluid(Object receiver,Object fluid,String key){
		Schema schema=SCHEMAS.get(key);if(schema==null||fluid==null)return false;
		if(!DefinedMethodContracts.validates(fluid,schema.fluidQuery())||!DefinedMethodContracts.validates(fluid,schema.fluidTypeGetter())){
			try{Class<?>query=declaring(fluid,schema.fluidQuery()),getter=declaring(fluid,schema.fluidTypeGetter());boolean concrete=query!=null&&!query.getName().equals(schema.fluidQuery().owner())||getter!=null&&!getter.getName().equals(schema.fluidTypeGetter().owner());
				return decline(receiver,key,concrete?"native concrete fluid dispatch takes precedence":"fluid dispatch/final hash is unavailable or changed",concrete);
			}catch(RuntimeException|LinkageError unknown){Caught.warn(unknown,"[Forbric/Mixin] source tag view was not updated; native type queries retained: fluid dispatch proof is unavailable (source=%s)",key);return false;}
		}return true;
	}
	private static Class<?>declaring(Object object,MethodContract contract){for(Method m:object.getClass().getMethods())if(m.getName().equals(contract.name())&&Type.getMethodDescriptor(m).equals(contract.descriptor())&&!Modifier.isStatic(m.getModifiers()))return m.getDeclaringClass();return null;}
	public static boolean decline(Object receiver,String key,String reason,boolean concrete){String id=key+":"+(receiver==null?"null":receiver.getClass().getName()+"@"+System.identityHashCode(receiver.getClass().getClassLoader()))+":"+reason;
		if(DIAGNOSTICS.add(id)){String text="[Forbric/Mixin] source tag view was not updated; native type queries retained: "+reason+" (source="+key+")";if(concrete)ForbricLog.info(text);else ForbricLog.warn(text);}return false;
	}
	public static void resetForTests(){SCHEMAS.clear();DIAGNOSTICS.clear();BESIDE.clear();FIELD_KEYS.clear();}
}
