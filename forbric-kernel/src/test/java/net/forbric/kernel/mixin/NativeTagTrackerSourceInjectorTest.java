package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.function.Function;
import java.util.zip.*;
import java.net.*;
import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import net.forbric.kernel.boot.DefinedMethodContracts;
import net.forbric.kernel.boot.KernelTagSourceContracts;
import net.forbric.kernel.runtime.StagedGameClassLoader;
import net.forbric.kernel.transform.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

/** Executes the copied actual native metric region and verifies the whole transformed actual controller. */
@ExecutesInjector(NativeTagTrackerSourceInjector.class)
@ResourceLock("system-properties")
class NativeTagTrackerSourceInjectorTest {
	private static final String OWNER="net/minecraft/world/entity/EntityFluidInteraction",TRACKER=OWNER+"$Tracker";
	private final List<URLClassLoader>parents=new ArrayList<>();
	@AfterEach void reset()throws Exception{System.clearProperty(NativeTagTrackerSourceInjector.PROPERTY);for(var parent:parents)parent.close();parents.clear();}
	@Test void actualNativeMetricInstructionsUseTheSameProvedPhysicalOrigins()throws Throwable{
		Inputs input=inputs();var template=NativeTagMetricTemplate.derive(input.original().apply(OWNER),input.classes().apply(OWNER),TRACKER,"metric");assertNotNull(template);
		ClassNode host=minimum(template.metric());ClassNode tracker=input.classes().apply(TRACKER);byte[]trackerBytes=bytes(tracker);ClassLoader loader=load(Map.of(OWNER,bytes(host),TRACKER,trackerBytes));
		Object actual=InjectorExecution.construct(loader.loadClass(TRACKER.replace('/','.')));Class<?>vec=loader.loadClass(template.vector().replace('/','.'));Object raw=InjectorExecution.construct(vec,1.0,0.0,0.0);
		Class<?>controller=loader.loadClass(OWNER.replace('/','.'));InjectorExecution.invokeStatic(controller,"metric",actual,2,2,3,3,0.8,0.0,1.0,0.0,0,raw);
		assertEquals(1.0,field(actual,"height"));assertEquals(true,field(actual,"eyesInside"));assertEquals(1,field(actual,"currentCount"));Object accumulated=field(actual,"accumulatedCurrent");assertEquals(1.0,accumulated.getClass().getField("x").get(accumulated));
		// Source height aggregation, flow scaling and contribution count remain the actual native instructions.
		Object shallow=InjectorExecution.construct(loader.loadClass(TRACKER.replace('/','.')));InjectorExecution.invokeStatic(controller,"metric",shallow,2,2,3,3,0.8,0.0,0.2,0.0,0,raw);
		assertEquals(0.2,field(shallow,"height"));assertEquals(false,field(shallow,"eyesInside"));assertEquals(0.2,field(shallow,"accumulatedCurrent").getClass().getField("x").get(field(shallow,"accumulatedCurrent")));
		Object stopped=InjectorExecution.construct(loader.loadClass(TRACKER.replace('/','.')));InjectorExecution.invokeStatic(controller,"metric",stopped,2,2,3,3,0.8,0.0,1.0,0.0,1,null);assertEquals(0,field(stopped,"currentCount"));
		InjectorExecution.invokeStatic(controller,"metric",null,2,2,3,3,0.8,0.0,1.0,0.0,0,null);
	}
	@Test void theActualCollectorTransformsAndVerifiesWhileOffAndMissingSourceDoNot()throws Exception{
		Inputs input=inputs();byte[]original=bytes(input.classes().apply(OWNER));NativeTagTrackerSourceInjector injector=new NativeTagTrackerSourceInjector(input.original(),input.classes());byte[]output=InjectorExecution.transform(injector,OWNER.replace('/','.'),original,EnvType.SERVER);assertNotSame(original,output);
		ClassLoader loader=load(Map.of(OWNER,output));assertEquals("",InjectorExecution.verify(output,loader));
		assertSame(original,InjectorExecution.transform(new NativeTagTrackerSourceInjector(name->null,input.classes()),OWNER.replace('/','.'),original,EnvType.SERVER));System.setProperty(NativeTagTrackerSourceInjector.PROPERTY,"off");assertSame(original,InjectorExecution.transform(injector,OWNER.replace('/','.'),original,EnvType.SERVER));
	}
	/**
	 * Where the live constructor makes a native tracker per tag itself and keys it by the tag -- the merged base's shape,
	 * here the actual class with its native constructor body (NeoForge's own makes none: see the next test) -- the view
	 * takes over exactly those trackers, in order, and leaves none of them behind.
	 */
	@Test void theActualConstructorExtractionKeepsOrderAndReusesEveryAllocatedTracker(@TempDir Path work)throws Throwable{
		Inputs input=inputs();Function<String,ClassNode>prebuilt=prebuilding(input);assertTrue(makes(prebuilt.apply(OWNER),TRACKER),"premise: this constructor makes the trackers");
		byte[]output=InjectorExecution.transform(new NativeTagTrackerSourceInjector(input.original(),prebuilt),OWNER.replace('/','.'),bytes(prebuilt.apply(OWNER)),EnvType.SERVER);
		Map<String,byte[]>classes=new HashMap<>(InjectorExecution.compile(work,Map.of("net.forbric.kernel.runtime.KernelFabricFluidBehaviors","package net.forbric.kernel.runtime;public class KernelFabricFluidBehaviors{public static boolean enabled(){return true;}public static boolean ownsNeoType(net.neoforged.neoforge.fluids.FluidType type){return false;}}"),dependencies()));
		classes.put(OWNER,output);classes.put(TRACKER,bytes(input.classes().apply(TRACKER)));classes.put("net/forbric/kernel/runtime/KernelFabricTagViews",resource("net/forbric/kernel/runtime/KernelFabricTagViews.class"));ClassLoader loader=load(classes);
		Class<?>controller=loader.loadClass(OWNER.replace('/','.')),tracker=loader.loadClass(TRACKER.replace('/','.'));DefinedMethodContracts.observe(loader,controller.getName(),output);DefinedMethodContracts.observe(loader,tracker.getName(),classes.get(TRACKER));
		Class<?>vec=loader.loadClass("net.minecraft.world.phys.Vec3");DefinedMethodContracts.observe(vec.getClassLoader(),vec.getName(),input.resources().apply("net/minecraft/world/phys/Vec3.class"));
		Object firstTag=tag(loader,"alpha"),secondTag=tag(loader,"beta"),first=InjectorExecution.construct(tracker),second=InjectorExecution.construct(tracker);Set<Object>tags=new LinkedHashSet<>(List.of(secondTag,firstTag));Map<Object,Object>existing=new LinkedHashMap<>();existing.put(secondTag,second);existing.put(firstTag,first);
		Object unsafe;Class<?>unsafeClass=Class.forName("sun.misc.Unsafe");Field singleton=unsafeClass.getDeclaredField("theUnsafe");singleton.setAccessible(true);unsafe=singleton.get(null);Object interaction=unsafeClass.getMethod("allocateInstance",Class.class).invoke(unsafe,controller);
		Method extract=Arrays.stream(controller.getDeclaredMethods()).filter(m->m.getName().endsWith("Extract")&&m.getParameterCount()==2).findFirst().orElseThrow();extract.setAccessible(true);@SuppressWarnings("unchecked")Map<Object,Object>view=(Map<Object,Object>)extract.invoke(interaction,tags,existing);
		assertNotNull(view);assertEquals(List.of(secondTag,firstTag),new ArrayList<>(view.keySet()));assertSame(second,view.get(secondTag));assertSame(first,view.get(firstTag));assertTrue(existing.isEmpty());
		// The actual final field declaration is independently guarded even when all method bodies still match.
		ClassNode changedTracker=input.classes().apply(TRACKER);FieldNode scalar=changedTracker.fields.stream().filter(f->f.desc.equals("D")).findFirst().orElseThrow();scalar.access|=Opcodes.ACC_VOLATILE;
		Map<String,byte[]>changedClasses=new HashMap<>(classes);changedClasses.put(TRACKER,bytes(changedTracker));ClassLoader changedLoader=load(changedClasses);Class<?>changedController=changedLoader.loadClass(OWNER.replace('/','.')),changedTrackerType=changedLoader.loadClass(TRACKER.replace('/','.'));
		DefinedMethodContracts.observe(changedLoader,changedController.getName(),output);DefinedMethodContracts.observe(changedLoader,changedTrackerType.getName(),changedClasses.get(TRACKER));Class<?>changedVec=changedLoader.loadClass("net.minecraft.world.phys.Vec3");DefinedMethodContracts.observe(changedVec.getClassLoader(),changedVec.getName(),input.resources().apply("net/minecraft/world/phys/Vec3.class"));
		Object changedInteraction=unsafeClass.getMethod("allocateInstance",Class.class).invoke(unsafe,changedController);Method changedExtract=changedController.getDeclaredMethod(extract.getName(),Set.class,Map.class);changedExtract.setAccessible(true);assertNull(changedExtract.invoke(changedInteraction,Set.of(),new LinkedHashMap<>()));
		// A final-defined vector mutation invalidates the view; recording a current default is not proof of source equivalence.
		ClassNode emitted=parse(output);MethodNode emittedExtract=emitted.methods.stream().filter(m->m.name.equals(extract.getName())).findFirst().orElseThrow();String key=null;for(var instruction:emittedExtract.instructions)if(instruction instanceof LdcInsnNode ldc&&ldc.cst instanceof String value)key=value;var vectorContract=KernelTagSourceContracts.schema(key).vectorMethods().getFirst();
		ClassNode changedVector=input.classes().apply("net/minecraft/world/phys/Vec3");MethodNode vectorMethod=changedVector.methods.stream().filter(m->m.name.equals(vectorContract.name())&&m.desc.equals(vectorContract.descriptor())).findFirst().orElseThrow();InsnList sideEffect=new InsnList();sideEffect.add(new MethodInsnNode(Opcodes.INVOKESTATIC,"java/lang/System","nanoTime","()J",false));sideEffect.add(new InsnNode(Opcodes.POP2));vectorMethod.instructions.insert(sideEffect);
		DefinedMethodContracts.observe(vec.getClassLoader(),vec.getName(),bytes(changedVector));assertNull(extract.invoke(interaction,Set.of(),new LinkedHashMap<>()));DefinedMethodContracts.observe(vec.getClassLoader(),vec.getName(),input.resources().apply("net/minecraft/world/phys/Vec3.class"));
	}
	/**
	 * A mixin's {@code @Mutable} shadow of the vector's coordinates (one that adds a setter to {@code Vec3}) strips their
	 * {@code final}. Native code reads the sampled flow where it sampled it; the copy reads it at the cell's end, and the
	 * real merged cell's code in between only calls proved-unchanged bodies that write no vector field. So the view is
	 * kept with the flag gone -- and declining there was the defect, every launch with such a mixin -- while a field
	 * shape without that proof still declines on the same runtime class.
	 */
	@Test void aVectorWhoseCoordinatesLostFinalKeepsTheViewOnlyWhereTheWindowIsProved(@TempDir Path work)throws Throwable{
		Inputs input=inputs();byte[]output=InjectorExecution.transform(new NativeTagTrackerSourceInjector(input.original(),input.classes()),OWNER.replace('/','.'),bytes(input.classes().apply(OWNER)),EnvType.SERVER);
		ClassNode emitted=parse(output);String key=null;for(MethodNode method:emitted.methods)if(method.name.endsWith("Extract"))for(var instruction:method.instructions)if(instruction instanceof LdcInsnNode ldc&&ldc.cst instanceof String value)key=value;assertNotNull(key);
		var schema=KernelTagSourceContracts.schema(key);assertNotNull(schema);String vector="net/minecraft/world/phys/Vec3";
		List<String>proved=new ArrayList<>(),strict=new ArrayList<>();for(var shape:schema.fields())(shape.finalImmaterial()?proved:strict).add(shape.owner()+"."+shape.name());
		assertTrue(proved.containsAll(List.of(vector+".x",vector+".y",vector+".z")),"the vector's coordinates carry the window proof: "+schema.fields());
		assertTrue(proved.stream().allMatch(name->name.startsWith(vector+".")),"only the sampled vector's instance fields are relaxed: "+proved);
		assertTrue(strict.stream().anyMatch(name->name.startsWith(OWNER+".")),"the controller's own fields stay exact: "+strict);
		// The runtime class as such a mixin leaves it: the same bodies, x/y/z no longer final.
		ClassNode mutable=input.classes().apply(vector);int stripped=0;for(FieldNode field:mutable.fields)if((field.access&Opcodes.ACC_STATIC)==0&&field.desc.equals("D")){field.access&=~Opcodes.ACC_FINAL;stripped++;}assertEquals(3,stripped);
		Map<String,byte[]>classes=new HashMap<>(InjectorExecution.compile(work,Map.of("net.forbric.kernel.runtime.KernelFabricFluidBehaviors","package net.forbric.kernel.runtime;public class KernelFabricFluidBehaviors{public static boolean enabled(){return true;}public static boolean ownsNeoType(net.neoforged.neoforge.fluids.FluidType type){return false;}}"),dependencies()));
		classes.put(OWNER,output);classes.put(TRACKER,bytes(input.classes().apply(TRACKER)));classes.put(vector,bytes(mutable));classes.put("net/forbric/kernel/runtime/KernelFabricTagViews",resource("net/forbric/kernel/runtime/KernelFabricTagViews.class"));ClassLoader loader=load(classes);
		Class<?>controller=loader.loadClass(OWNER.replace('/','.')),tracker=loader.loadClass(TRACKER.replace('/','.')),vec=loader.loadClass(vector.replace('/','.'));assertSame(loader,vec.getClassLoader(),"premise: the stripped vector is the one the controller links");assertFalse(Modifier.isFinal(vec.getField("x").getModifiers()));
		DefinedMethodContracts.observe(loader,controller.getName(),output);DefinedMethodContracts.observe(loader,tracker.getName(),classes.get(TRACKER));DefinedMethodContracts.observe(loader,vec.getName(),classes.get(vector));
		Object unsafe;Class<?>unsafeClass=Class.forName("sun.misc.Unsafe");Field singleton=unsafeClass.getDeclaredField("theUnsafe");singleton.setAccessible(true);unsafe=singleton.get(null);Object interaction=unsafeClass.getMethod("allocateInstance",Class.class).invoke(unsafe,controller);
		assertTrue(KernelTagSourceContracts.validates(interaction,key),"the window proof makes the stripped flag immaterial");
		List<KernelTagSourceContracts.FieldShape>unproved=new ArrayList<>();for(var shape:schema.fields())unproved.add(new KernelTagSourceContracts.FieldShape(shape.owner(),shape.name(),shape.descriptor(),shape.flags()));
		KernelTagSourceContracts.register(key+":unproved",new KernelTagSourceContracts.Schema(schema.owner(),schema.mapField(),schema.readyField(),schema.tracker(),schema.tag(),schema.update(),schema.definitions(),schema.vectorMethods(),schema.accessFlags(),unproved,schema.fluidQuery(),schema.fluidTypeGetter(),schema.freshTrackers()));
		assertFalse(KernelTagSourceContracts.validates(interaction,key+":unproved"),"without the proof a stripped final still declines");
		// The other direction is never immaterial: a field that BECAME final would forbid a copied write.
		List<KernelTagSourceContracts.FieldShape>hardened=new ArrayList<>();for(var shape:schema.fields())hardened.add(shape.finalImmaterial()?new KernelTagSourceContracts.FieldShape(shape.owner(),shape.name(),shape.descriptor(),shape.flags()&~Opcodes.ACC_FINAL,true):shape);
		classes.put(vector,bytes(input.classes().apply(vector)));ClassLoader finalLoader=load(classes);Class<?>finalController=finalLoader.loadClass(OWNER.replace('/','.'));DefinedMethodContracts.observe(finalLoader,finalController.getName(),output);DefinedMethodContracts.observe(finalLoader,TRACKER.replace('/','.'),classes.get(TRACKER));DefinedMethodContracts.observe(finalLoader,vector.replace('/','.'),classes.get(vector));
		KernelTagSourceContracts.register(key+":hardened",new KernelTagSourceContracts.Schema(schema.owner(),schema.mapField(),schema.readyField(),schema.tracker(),schema.tag(),schema.update(),schema.definitions(),schema.vectorMethods(),schema.accessFlags(),hardened,schema.fluidQuery(),schema.fluidTypeGetter(),schema.freshTrackers()));
		Object finalInteraction=unsafeClass.getMethod("allocateInstance",Class.class).invoke(unsafe,finalController);
		assertTrue(KernelTagSourceContracts.validates(finalInteraction,key),"premise: the native vector passes as before");
		assertFalse(KernelTagSourceContracts.validates(finalInteraction,key+":hardened"),"a field final at run time but not natively declines");
	}
	/** The window proof itself, on a vector class of no game's: what makes a later read the same read, and what does not. */
	@Test void theWindowProofAcceptsOnlyProvedCallsThatWriteNoVectorField(){
		String arrow="fixture/geo/Arrow",other="fixture/geo/Other";ClassNode vector=new ClassNode();vector.name=arrow;vector.superName="java/lang/Object";vector.fields.add(new FieldNode(Opcodes.ACC_PUBLIC|Opcodes.ACC_FINAL,"len","D",null,null));
		MethodNode init=new MethodNode(Opcodes.ACC_PUBLIC,"<init>","(D)V",null,null);init.instructions.add(new VarInsnNode(Opcodes.ALOAD,0));init.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL,"java/lang/Object","<init>","()V",false));init.instructions.add(new VarInsnNode(Opcodes.ALOAD,0));init.instructions.add(new VarInsnNode(Opcodes.DLOAD,1));init.instructions.add(new FieldInsnNode(Opcodes.PUTFIELD,arrow,"len","D"));init.instructions.add(new InsnNode(Opcodes.RETURN));
		MethodNode stretch=new MethodNode(Opcodes.ACC_PUBLIC,"stretch","(D)L"+arrow+";",null,null);stretch.instructions.add(new TypeInsnNode(Opcodes.NEW,arrow));stretch.instructions.add(new InsnNode(Opcodes.DUP));stretch.instructions.add(new VarInsnNode(Opcodes.ALOAD,0));stretch.instructions.add(new FieldInsnNode(Opcodes.GETFIELD,arrow,"len","D"));stretch.instructions.add(new VarInsnNode(Opcodes.DLOAD,1));stretch.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,"java/lang/Math","max","(DD)D",false));stretch.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL,arrow,"<init>","(D)V",false));stretch.instructions.add(new InsnNode(Opcodes.ARETURN));
		MethodNode nudge=new MethodNode(Opcodes.ACC_PUBLIC,"nudge","()V",null,null);nudge.instructions.add(new VarInsnNode(Opcodes.ALOAD,0));nudge.instructions.add(new InsnNode(Opcodes.DCONST_1));nudge.instructions.add(new FieldInsnNode(Opcodes.PUTFIELD,arrow,"len","D"));nudge.instructions.add(new InsnNode(Opcodes.RETURN));
		vector.methods.addAll(List.of(init,stretch,nudge));ClassNode host=new ClassNode();host.name="fixture/geo/Host";host.superName="java/lang/Object";
		Function<String,ClassNode>classes=name->name.equals(arrow)?vector:null;
		List<DefinedMethodContracts.MethodContract>proved=new ArrayList<>();for(MethodNode m:vector.methods)proved.add(new DefinedMethodContracts.MethodContract(arrow,m.name,m.desc,DefinedMethodContracts.fingerprint(m)));
		LabelNode end=new LabelNode();InsnList after=new InsnList();after.add(end);after.add(new IincInsnNode(4,1));
		java.util.function.Function<AbstractInsnNode[],List<AbstractInsnNode>>window=code->{List<AbstractInsnNode>list=new ArrayList<>(List.of(code));return list;};
		AbstractInsnNode cellEnd=after.getLast();
		assertTrue(NativeTagTrackerSourceInjector.vectorWindowWritesNone(window.apply(new AbstractInsnNode[]{new VarInsnNode(Opcodes.ALOAD,1),new InsnNode(Opcodes.DCONST_1),new MethodInsnNode(Opcodes.INVOKEVIRTUAL,arrow,"stretch","(D)L"+arrow+";",false),new VarInsnNode(Opcodes.ASTORE,1)}),cellEnd,arrow,proved,host,classes),
				"a proved method that only builds a new vector leaves the sampled one alone");
		assertFalse(NativeTagTrackerSourceInjector.vectorWindowWritesNone(window.apply(new AbstractInsnNode[]{new VarInsnNode(Opcodes.ALOAD,1),new MethodInsnNode(Opcodes.INVOKEVIRTUAL,arrow,"nudge","()V",false)}),cellEnd,arrow,proved,host,classes),
				"a proved method that writes an existing vector's field outside its constructor");
		assertFalse(NativeTagTrackerSourceInjector.vectorWindowWritesNone(window.apply(new AbstractInsnNode[]{new VarInsnNode(Opcodes.ALOAD,1),new MethodInsnNode(Opcodes.INVOKEVIRTUAL,other,"hit","()V",false)}),cellEnd,arrow,proved,host,classes),
				"a call whose body nothing proved could do anything");
		assertFalse(NativeTagTrackerSourceInjector.vectorWindowWritesNone(window.apply(new AbstractInsnNode[]{new VarInsnNode(Opcodes.ALOAD,1),new InsnNode(Opcodes.DCONST_0),new FieldInsnNode(Opcodes.PUTFIELD,arrow,"len","D")}),cellEnd,arrow,proved,host,classes),
				"the window writing the field itself");
		LabelNode elsewhere=new LabelNode();
		assertFalse(NativeTagTrackerSourceInjector.vectorWindowWritesNone(window.apply(new AbstractInsnNode[]{new JumpInsnNode(Opcodes.GOTO,elsewhere)}),cellEnd,arrow,proved,host,classes),
				"a jump that leaves the window runs code the proof never read");
		assertTrue(NativeTagTrackerSourceInjector.vectorWindowWritesNone(window.apply(new AbstractInsnNode[]{new JumpInsnNode(Opcodes.GOTO,end)}),cellEnd,arrow,proved,host,classes),
				"a jump to the cell's end is the window's own exit");
		assertFalse(NativeTagTrackerSourceInjector.vectorWindowWritesNone(window.apply(new AbstractInsnNode[]{new InvokeDynamicInsnNode("run","()Ljava/lang/Runnable;",new Handle(Opcodes.H_INVOKESTATIC,"java/lang/invoke/LambdaMetafactory","metafactory","()V",false))}),cellEnd,arrow,proved,host,classes),
				"a dynamic call");
	}
	@Test void currentTrackerAndVectorSideEffectsCannotAuthorizeCopiedSourceMetrics()throws Exception{
		Inputs input=inputs();ClassNode vector=input.classes().apply("net/minecraft/world/phys/Vec3");var template=NativeTagMetricTemplate.derive(input.original().apply(OWNER),input.classes().apply(OWNER),TRACKER,"metric");MethodInsnNode dependency=null;for(var instruction:template.metric().instructions)if(instruction instanceof MethodInsnNode call&&call.owner.equals(vector.name)){dependency=call;break;}assertNotNull(dependency);
		MethodInsnNode selected=dependency;MethodNode body=vector.methods.stream().filter(m->m.name.equals(selected.name)&&m.desc.equals(selected.desc)).findFirst().orElseThrow();InsnList sideEffect=new InsnList();sideEffect.add(new MethodInsnNode(Opcodes.INVOKESTATIC,"java/lang/System","nanoTime","()J",false));sideEffect.add(new InsnNode(Opcodes.POP2));body.instructions.insert(sideEffect);byte[]live=bytes(input.classes().apply(OWNER));
		assertSame(live,InjectorExecution.transform(new NativeTagTrackerSourceInjector(input.original(),name->name.equals(vector.name)?vector:input.classes().apply(name)),OWNER.replace('/','.'),live,EnvType.SERVER));
		ClassNode tracker=input.classes().apply(TRACKER);MethodNode reset=tracker.methods.stream().filter(m->m.desc.equals("()V")&&!m.name.startsWith("<")).findFirst().orElseThrow();sideEffect=new InsnList();sideEffect.add(new MethodInsnNode(Opcodes.INVOKESTATIC,"java/lang/System","nanoTime","()J",false));sideEffect.add(new InsnNode(Opcodes.POP2));reset.instructions.insert(sideEffect);
		assertSame(live,InjectorExecution.transform(new NativeTagTrackerSourceInjector(input.original(),name->name.equals(TRACKER)?tracker:input.classes().apply(name)),OWNER.replace('/','.'),live,EnvType.SERVER));
	}
	@Test void scalarOriginAndEyeBranchChangesAreNotTreatedAsACompatiblePhysicalSample()throws Exception{
		Inputs input=inputs();ClassNode source=input.original().apply(OWNER),current=input.classes().apply(OWNER);var template=NativeTagMetricTemplate.derive(source,current,TRACKER,"metric");assertNotNull(template);
		for(var instruction:template.current().instructions)if(instruction instanceof MethodInsnNode call&&call.name.equals("getEyeY")){call.name="getDifferentY";break;}
		assertNull(NativeTagMetricTemplate.derive(source,current,TRACKER,"metric"));
		current=input.classes().apply(OWNER);template=NativeTagMetricTemplate.derive(source,current,TRACKER,"metric");assertNotNull(template);for(var instruction:template.current().instructions)if(instruction instanceof FieldInsnNode field&&field.owner.equals(TRACKER)&&field.desc.equals("Z")&&field.getOpcode()==Opcodes.PUTFIELD){for(var before=instruction.getPrevious();before!=null;before=before.getPrevious())if(before instanceof JumpInsnNode branch&&branch.getOpcode()==Opcodes.IF_ICMPNE){branch.setOpcode(Opcodes.IF_ICMPEQ);break;}break;}
		assertNull(NativeTagMetricTemplate.derive(source,current,TRACKER,"metric"));
	}
	/** The same, through the real constructor: the trackers it made are the view's, and its own map keeps none of them. */
	@Test void aConstructorThatMakesTagTrackersHandsThemToTheView(@TempDir Path work)throws Throwable{
		Inputs input=inputs();Function<String,ClassNode>prebuilt=prebuilding(input);
		byte[]output=InjectorExecution.transform(new NativeTagTrackerSourceInjector(input.original(),prebuilt),OWNER.replace('/','.'),bytes(prebuilt.apply(OWNER)),EnvType.SERVER);
		ClassLoader loader=viewLoader(work,input,output,bytes(input.classes().apply(TRACKER)));Class<?>controller=loader.loadClass(OWNER.replace('/','.')),tracker=loader.loadClass(TRACKER.replace('/','.'));
		Object first=tag(loader,"alpha"),second=tag(loader,"beta");Object interaction=controller.getConstructor(Set.class).newInstance(new LinkedHashSet<>(List.of(second,first)));
		Map<?,?>view=(Map<?,?>)source(interaction,"Map");assertNotNull(view);assertEquals(List.of(second,first),new ArrayList<>(view.keySet()));for(Object made:view.values())assertSame(tracker,made.getClass());
		assertTrue(((Map<?,?>)field(interaction,"trackerByFluid")).isEmpty(),"every tracker the constructor made moved to the view");
	}
	/** The actual classes, the controller's {@code (Set)} constructor replaced by its native body, which makes and keys a tracker per tag. */
	private static Function<String,ClassNode>prebuilding(Inputs input){return name->{ClassNode node=input.classes().apply(name);if(!name.equals(OWNER))return node;
		MethodNode live=node.methods.stream().filter(m->m.name.equals("<init>")&&m.desc.equals("(Ljava/util/Set;)V")).findFirst().orElseThrow(),nativeBody=input.original().apply(OWNER).methods.stream().filter(m->m.name.equals("<init>")&&m.desc.equals("(Ljava/util/Set;)V")).findFirst().orElseThrow();
		live.instructions=nativeBody.instructions;live.tryCatchBlocks=nativeBody.tryCatchBlocks;live.localVariables=nativeBody.localVariables;live.maxLocals=nativeBody.maxLocals;live.maxStack=nativeBody.maxStack;return node;};}
	/**
	 * NeoForge's constructor makes no tracker: its map fills by fluid type, lazily, as update meets cells. A view that only
	 * took over the trackers the live constructor had made was therefore never built on this base -- every entity's source
	 * map stayed null, its ready flag false, and the first entity logged "missing constructor tag tracker". Built by the
	 * real constructor, the view holds one native tracker per constructor tag, in the tags' order, made by the copied native
	 * constructor body; the first begin readies it; and NeoForge's own map is left to NeoForge's code, so no tag is tracked
	 * by a tracker of each.
	 */
	@Test void theRealConstructorBuildsTheViewWhenItMakesNoTrackerItself(@TempDir Path work)throws Throwable{
		Inputs input=inputs();ClassNode live=input.classes().apply(OWNER);
		assertFalse(makes(live,TRACKER),"premise: the live constructor makes no tracker");
		byte[]output=InjectorExecution.transform(new NativeTagTrackerSourceInjector(input.original(),input.classes()),OWNER.replace('/','.'),bytes(live),EnvType.SERVER);
		ClassLoader loader=viewLoader(work,input,output,bytes(input.classes().apply(TRACKER)));Class<?>controller=loader.loadClass(OWNER.replace('/','.')),tracker=loader.loadClass(TRACKER.replace('/','.'));
		Object first=tag(loader,"alpha"),second=tag(loader,"beta");
		Object interaction=controller.getConstructor(Set.class).newInstance(new LinkedHashSet<>(List.of(second,first)));
		Map<?,?>view=(Map<?,?>)source(interaction,"Map");
		assertNotNull(view,"the real constructor builds the source view");
		assertEquals(List.of(second,first),new ArrayList<>(view.keySet()),"one tracker per constructor tag, in the tags' order");
		for(Object made:view.values())assertSame(tracker,made.getClass());assertNotSame(view.get(first),view.get(second));
		assertTrue(((Map<?,?>)field(interaction,"trackerByFluid")).isEmpty(),"NeoForge's type map is filled by NeoForge's code only");
		assertEquals(false,source(interaction,"Ready"));
		Method begin=Arrays.stream(controller.getDeclaredMethods()).filter(m->m.getName().endsWith("Begin")&&m.getParameterCount()==0).findFirst().orElseThrow();begin.setAccessible(true);begin.invoke(interaction);
		assertEquals(true,source(interaction,"Ready"),"the first update's begin readies the view");
		// When the view was declined at construction (source map stayed null), begin returns before asking the runtime gate.
		Class<?>unsafeClass=Class.forName("sun.misc.Unsafe");Field singleton=unsafeClass.getDeclaredField("theUnsafe");singleton.setAccessible(true);
		Object declined=unsafeClass.getMethod("allocateInstance",Class.class).invoke(singleton.get(null),controller);
		assertNull(source(declined,"Map"));begin.invoke(declined);assertEquals(false,source(declined,"Ready"),"a null source map never asks begin or becomes ready");
	}
	/**
	 * Another mod's mixin that only observes {@code update} -- a non-cancellable {@code @Inject} at its tail, or at a call
	 * inside the cell loop with the cell's tracker captured, each handed a null CallbackInfo, as Mixin weaves them --
	 * changes the final bytes the view's contract pins, and the kernel's own carrier adapters move exactly such callbacks
	 * from the vanilla stub into this method. The view stays proved beside them; one that writes or calls into the trackers'
	 * state, one handed a cancellable CallbackInfo, or a change that is no callback at all still declines it.
	 */
	@Test void anObservingCallbackInTheNativeUpdateLeavesTheViewStanding(@TempDir Path work)throws Throwable{
		Inputs input=inputs();byte[]output=InjectorExecution.transform(new NativeTagTrackerSourceInjector(input.original(),input.classes()),OWNER.replace('/','.'),bytes(input.classes().apply(OWNER)),EnvType.SERVER);
		String key=key(parse(output));assertNotNull(key);
		Map<String,Boolean>validates=new LinkedHashMap<>();
		validates.put("as transformed",validatesWoven(work.resolve("plain"),input,output,key));
		validates.put("tail and cell observers",validatesWoven(work.resolve("observers"),input,observed(output,false,Opcodes.ICONST_0,false,false),key));
		validates.put("a cell observer writing its tracker",validatesWoven(work.resolve("writes"),input,observed(output,true,Opcodes.ICONST_0,false,false),key));
		validates.put("a cell observer calling its tracker",validatesWoven(work.resolve("calls"),input,observed(output,false,Opcodes.ICONST_0,true,false),key));
		validates.put("a cancellable tail callback",validatesWoven(work.resolve("cancellable"),input,observed(output,false,Opcodes.ICONST_1,false,false),key));
		validates.put("a changed body beside the observers",validatesWoven(work.resolve("changed"),input,observed(output,false,Opcodes.ICONST_0,false,true),key));
		assertEquals(Map.of("as transformed",true,"tail and cell observers",true,"a cell observer writing its tracker",false,"a cell observer calling its tracker",false,"a cancellable tail callback",false,"a changed body beside the observers",false),validates);
	}
	/**
	 * An observing callback that hands the captured tracker or controller to an external helper (typed or upcasted to
	 * {@code Object}), or reads the controller's mutable tracker map, cannot be proved not to mutate the view's state from
	 * outside the class and must decline the view.
	 */
	@Test void anObserverThatEscapesTrackerOwnerOrMapDeclinesTheView(@TempDir Path work)throws Throwable{
		Inputs input=inputs();byte[]output=InjectorExecution.transform(new NativeTagTrackerSourceInjector(input.original(),input.classes()),OWNER.replace('/','.'),bytes(input.classes().apply(OWNER)),EnvType.SERVER);
		String key=key(parse(output));assertNotNull(key);
		Map<String,byte[]>helper=Map.of("probe/EscapeHelper",escapeHelperBytes());
		Map<String,Boolean>validates=new LinkedHashMap<>();
		validates.put("external helper taking tracker",validatesWoven(work.resolve("esc-tracker"),input,escaped(output,"tracker"),key,helper,null));
		validates.put("external helper taking owner",validatesWoven(work.resolve("esc-owner"),input,escaped(output,"owner"),key,helper,null));
		validates.put("external helper taking tracker as Object",validatesWoven(work.resolve("esc-object"),input,escaped(output,"object"),key,helper,null));
		validates.put("observer clearing owner tracker map",validatesWoven(work.resolve("esc-map"),input,escaped(output,"map"),key,helper,null));
		assertEquals(Map.of("external helper taking tracker",false,"external helper taking owner",false,"external helper taking tracker as Object",false,"observer clearing owner tracker map",false),validates);
	}
	/**
	 * The {@code finalImmaterial} window proof assumes no guest callback runs inside the flow window. Once an observing
	 * callback is woven into {@code update}, stripping {@code final} from {@code Vec3}'s coordinates (e.g. a
	 * {@code @Mutable} shadow) must decline the view instead of trusting the unwoven window proof.
	 */
	@Test void aVectorWhoseCoordinatesLostFinalDeclinesWhenAnObserverIsWoven(@TempDir Path work)throws Throwable{
		Inputs input=inputs();byte[]output=InjectorExecution.transform(new NativeTagTrackerSourceInjector(input.original(),input.classes()),OWNER.replace('/','.'),bytes(input.classes().apply(OWNER)),EnvType.SERVER);
		String key=key(parse(output));assertNotNull(key);
		byte[]woven=observed(output,false,Opcodes.ICONST_0,false,false);
		ClassNode mutable=input.classes().apply("net/minecraft/world/phys/Vec3");
		int stripped=0;for(FieldNode field:mutable.fields)if((field.access&Opcodes.ACC_STATIC)==0&&field.desc.equals("D")){field.access&=~Opcodes.ACC_FINAL;stripped++;}
		assertEquals(3,stripped);
		byte[]mutableVec=bytes(mutable);
		assertTrue(validatesWoven(work.resolve("final-vec-woven"),input,woven,key,Map.of(),null),"premise: woven observer passes with final Vec3");
		assertTrue(validatesWoven(work.resolve("mutable-vec-plain"),input,output,key,Map.of(),mutableVec),"premise: unwoven update passes with mutable Vec3");
		assertFalse(validatesWoven(work.resolve("mutable-vec-woven"),input,woven,key,Map.of(),mutableVec),"woven observer must not inherit the unwoven finalImmaterial relaxation");
	}
	private static final String MERGED="Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;",INFO="org/spongepowered/asm/mixin/injection/callback/CallbackInfo";
	/**
	 * {@code output} with two callbacks woven into its update the way Mixin weaves a non-cancellable {@code @Inject}: one at
	 * the tail, one before the cell's {@code accumulateCurrent} with the cell's tracker captured. The cell handler reads the
	 * tracker's height; {@code writes} makes it write it, {@code calls} makes it reset the tracker instead. {@code cancellable}
	 * is the constant the tail CallbackInfo is made with ({@code ICONST_0}: made not cancellable, as a null one would be);
	 * {@code changed} adds a call that is no callback beside them.
	 */
	private static byte[]observed(byte[]transformed,boolean writes,int cancellable,boolean calls,boolean changed)throws Exception{
		ClassNode node=parse(transformed);MethodNode update=node.methods.stream().filter(m->m.name.equals("update")&&m.desc.equals("(Lnet/minecraft/world/entity/Entity;Ljava/util/function/Predicate;)V")).findFirst().orElseThrow();
		String entity="Lnet/minecraft/world/entity/Entity;Ljava/util/function/Predicate;L"+INFO+";";
		MethodNode tail=handler("handler$zza000$probe$splash","("+entity+")V","probe.mixin.SplashMixin");
		node.fields.add(new FieldNode(Opcodes.ACC_PRIVATE,"probe$splashes","I",null,null));
		tail.instructions.add(new VarInsnNode(Opcodes.ALOAD,0));tail.instructions.add(new InsnNode(Opcodes.DUP));tail.instructions.add(new FieldInsnNode(Opcodes.GETFIELD,OWNER,"probe$splashes","I"));tail.instructions.add(new InsnNode(Opcodes.ICONST_1));tail.instructions.add(new InsnNode(Opcodes.IADD));tail.instructions.add(new FieldInsnNode(Opcodes.PUTFIELD,OWNER,"probe$splashes","I"));tail.instructions.add(new InsnNode(Opcodes.RETURN));
		MethodNode cell=handler("handler$zzb000$probe$height","("+entity+"L"+TRACKER+";)V","probe.mixin.HeightMixin");
		cell.instructions.add(new VarInsnNode(Opcodes.ALOAD,4));
		if(calls)cell.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,TRACKER,"reset","()V",false));
		else if(writes){cell.instructions.add(new InsnNode(Opcodes.DCONST_0));cell.instructions.add(new FieldInsnNode(Opcodes.PUTFIELD,TRACKER,"height","D"));}
		else{cell.instructions.add(new FieldInsnNode(Opcodes.GETFIELD,TRACKER,"height","D"));cell.instructions.add(new InsnNode(Opcodes.POP2));}
		cell.instructions.add(new InsnNode(Opcodes.RETURN));node.methods.add(tail);node.methods.add(cell);
		MethodInsnNode accumulate=null;for(var i:update.instructions)if(i instanceof MethodInsnNode call&&call.owner.equals(TRACKER)&&call.name.equals("accumulateCurrent"))accumulate=call;
		AbstractInsnNode receiver=accumulate.getPrevious();while(receiver.getOpcode()<0)receiver=receiver.getPrevious();receiver=receiver.getPrevious();while(receiver.getOpcode()<0)receiver=receiver.getPrevious();int trackerSlot=((VarInsnNode)receiver).var;
		InsnList inCell=new InsnList();for(int slot:new int[]{0,1,2})inCell.add(new VarInsnNode(Opcodes.ALOAD,slot));inCell.add(new InsnNode(Opcodes.ACONST_NULL));inCell.add(new VarInsnNode(Opcodes.ALOAD,trackerSlot));inCell.add(new MethodInsnNode(Opcodes.INVOKESPECIAL,OWNER,cell.name,cell.desc,false));update.instructions.insertBefore(accumulate,inCell);
		AbstractInsnNode last=update.instructions.getLast();while(last.getOpcode()!=Opcodes.RETURN)last=last.getPrevious();
		InsnList atTail=new InsnList();for(int slot:new int[]{0,1,2})atTail.add(new VarInsnNode(Opcodes.ALOAD,slot));
		if(cancellable==Opcodes.ICONST_0)atTail.add(new InsnNode(Opcodes.ACONST_NULL));else{atTail.add(new TypeInsnNode(Opcodes.NEW,INFO));atTail.add(new InsnNode(Opcodes.DUP));atTail.add(new LdcInsnNode("update"));atTail.add(new InsnNode(cancellable));atTail.add(new MethodInsnNode(Opcodes.INVOKESPECIAL,INFO,"<init>","(Ljava/lang/String;Z)V",false));}
		atTail.add(new MethodInsnNode(Opcodes.INVOKESPECIAL,OWNER,tail.name,tail.desc,false));update.instructions.insertBefore(last,atTail);
		if(changed){InsnList other=new InsnList();other.add(new MethodInsnNode(Opcodes.INVOKESTATIC,"java/lang/Thread","onSpinWait","()V",false));update.instructions.insertBefore(last,other);}
		return frames(node);
	}
	private static MethodNode handler(String name,String desc,String mixin){MethodNode handler=new MethodNode(Opcodes.ACC_PRIVATE,name,desc,null,null);AnnotationNode merged=new AnnotationNode(MERGED);merged.values=new ArrayList<>(List.of("mixin",mixin,"priority",1000,"sessionId","probe"));handler.visibleAnnotations=new ArrayList<>(List.of(merged));return handler;}
	private static byte[]escapeHelperBytes(){
		ClassNode node=new ClassNode();node.version=Opcodes.V21;node.access=Opcodes.ACC_PUBLIC;node.name="probe/EscapeHelper";node.superName="java/lang/Object";
		MethodNode t=new MethodNode(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,"touchTracker","(L"+TRACKER+";)V",null,null);t.instructions.add(new VarInsnNode(Opcodes.ALOAD,0));t.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,TRACKER,"reset","()V",false));t.instructions.add(new InsnNode(Opcodes.RETURN));
		MethodNode o=new MethodNode(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,"touchOwner","(L"+OWNER+";)V",null,null);o.instructions.add(new InsnNode(Opcodes.RETURN));
		MethodNode a=new MethodNode(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,"touchAny","(Ljava/lang/Object;)V",null,null);a.instructions.add(new InsnNode(Opcodes.RETURN));
		node.methods.addAll(List.of(t,o,a));return bytes(node);
	}
	/** {@code transformed} with an observing callback woven before {@code accumulateCurrent} that escapes a sensitive reference. */
	private static byte[]escaped(byte[]transformed,String mode)throws Exception{
		ClassNode node=parse(transformed);MethodNode update=node.methods.stream().filter(m->m.name.equals("update")&&m.desc.equals("(Lnet/minecraft/world/entity/Entity;Ljava/util/function/Predicate;)V")).findFirst().orElseThrow();
		String entity="Lnet/minecraft/world/entity/Entity;Ljava/util/function/Predicate;L"+INFO+";";
		MethodNode cell=handler("handler$zzc000$probe$escape","("+entity+"L"+TRACKER+";)V","probe.mixin.EscapeMixin");
		switch(mode){
			case "tracker" -> {cell.instructions.add(new VarInsnNode(Opcodes.ALOAD,4));cell.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,"probe/EscapeHelper","touchTracker","(L"+TRACKER+";)V",false));}
			case "owner" -> {cell.instructions.add(new VarInsnNode(Opcodes.ALOAD,0));cell.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,"probe/EscapeHelper","touchOwner","(L"+OWNER+";)V",false));}
			case "object" -> {cell.instructions.add(new VarInsnNode(Opcodes.ALOAD,4));cell.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,"probe/EscapeHelper","touchAny","(Ljava/lang/Object;)V",false));}
			case "map" -> {cell.instructions.add(new VarInsnNode(Opcodes.ALOAD,0));cell.instructions.add(new FieldInsnNode(Opcodes.GETFIELD,OWNER,"trackerByFluid","Ljava/util/Map;"));cell.instructions.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE,"java/util/Map","clear","()V",true));}
			default -> throw new IllegalArgumentException(mode);
		}
		cell.instructions.add(new InsnNode(Opcodes.RETURN));node.methods.add(cell);
		MethodInsnNode accumulate=null;for(var i:update.instructions)if(i instanceof MethodInsnNode call&&call.owner.equals(TRACKER)&&call.name.equals("accumulateCurrent"))accumulate=call;
		AbstractInsnNode receiver=accumulate.getPrevious();while(receiver.getOpcode()<0)receiver=receiver.getPrevious();receiver=receiver.getPrevious();while(receiver.getOpcode()<0)receiver=receiver.getPrevious();int trackerSlot=((VarInsnNode)receiver).var;
		InsnList inCell=new InsnList();for(int slot:new int[]{0,1,2})inCell.add(new VarInsnNode(Opcodes.ALOAD,slot));inCell.add(new InsnNode(Opcodes.ACONST_NULL));inCell.add(new VarInsnNode(Opcodes.ALOAD,trackerSlot));inCell.add(new MethodInsnNode(Opcodes.INVOKESPECIAL,OWNER,cell.name,cell.desc,false));update.instructions.insertBefore(accumulate,inCell);
		return frames(node);
	}
	/** Whether a {@code transformed} controller, defined as woven, keeps its view: observed as the game's loader observes it. */
	private boolean validatesWoven(Path work,Inputs input,byte[]controller,String key)throws Throwable{
		return validatesWoven(work,input,controller,key,Map.of(),null);
	}
	private boolean validatesWoven(Path work,Inputs input,byte[]controller,String key,Map<String,byte[]>extra,byte[]customVec)throws Throwable{
		ClassLoader loader=viewLoader(Files.createDirectories(work),input,controller,bytes(input.classes().apply(TRACKER)),extra,customVec);
		if(extra.isEmpty()&&customVec==null)assertEquals("",InjectorExecution.verify(controller,loader));
		Class<?>type=loader.loadClass(OWNER.replace('/','.'));Class<?>unsafeClass=Class.forName("sun.misc.Unsafe");Field singleton=unsafeClass.getDeclaredField("theUnsafe");singleton.setAccessible(true);
		Object interaction=unsafeClass.getMethod("allocateInstance",Class.class).invoke(singleton.get(null),type);
		return KernelTagSourceContracts.validates(interaction,key);
	}
	private static String key(ClassNode emitted){String key=null;for(MethodNode method:emitted.methods)if(method.name.endsWith("Extract"))for(var instruction:method.instructions)if(instruction instanceof LdcInsnNode ldc&&ldc.cst instanceof String value)key=value;return key;}
	private static byte[]frames(ClassNode node)throws Exception{try(URLClassLoader staged=new URLClassLoader(StagedGameClassLoader.urls().toArray(URL[]::new),NativeTagTrackerSourceInjectorTest.class.getClassLoader())){ClassWriter writer=new ClassWriter(ClassWriter.COMPUTE_FRAMES|ClassWriter.COMPUTE_MAXS){@Override protected ClassLoader getClassLoader(){return staged;}};node.accept(writer);return writer.toByteArray();}}
	private static final String BEHAVIORS="package net.forbric.kernel.runtime;public class KernelFabricFluidBehaviors{public static boolean enabled(){return true;}public static boolean ownsNeoType(net.neoforged.neoforge.fluids.FluidType type){return false;}}";
	/** The transformed controller and the tracker beside the real runtime gate, every definition observed as the game's loader observes it. */
	private ClassLoader viewLoader(Path work,Inputs input,byte[]controller,byte[]tracker)throws Exception{
		return viewLoader(work,input,controller,tracker,Map.of(),null);
	}
	private ClassLoader viewLoader(Path work,Inputs input,byte[]controller,byte[]tracker,Map<String,byte[]>extra,byte[]customVec)throws Exception{
		Map<String,byte[]>classes=new HashMap<>(InjectorExecution.compile(work,Map.of("net.forbric.kernel.runtime.KernelFabricFluidBehaviors",BEHAVIORS),dependencies()));
		classes.putAll(extra);classes.put(OWNER,controller);classes.put(TRACKER,tracker);classes.put("net/forbric/kernel/runtime/KernelFabricTagViews",resource("net/forbric/kernel/runtime/KernelFabricTagViews.class"));
		if(customVec!=null)classes.put("net/minecraft/world/phys/Vec3",customVec);
		ClassLoader loader=load(classes);
		DefinedMethodContracts.observe(loader,OWNER.replace('/','.'),controller);DefinedMethodContracts.observe(loader,TRACKER.replace('/','.'),tracker);
		Class<?>vec=loader.loadClass("net.minecraft.world.phys.Vec3");DefinedMethodContracts.observe(vec.getClassLoader(),vec.getName(),customVec!=null?customVec:input.resources().apply("net/minecraft/world/phys/Vec3.class"));
		return loader;
	}
	/** A field the injector added, by the suffix after its generated prefix. */
	private static Object source(Object receiver,String suffix)throws Exception{for(Field field:receiver.getClass().getDeclaredFields())if(field.getName().startsWith("$forbricTagSource$")&&field.getName().endsWith(suffix)){field.setAccessible(true);return field.get(receiver);}throw new AssertionError("no source field *"+suffix);}
	/** Whether the {@code (Set)} constructor of {@code owner} makes an instance of {@code type}. */
	private static boolean makes(ClassNode owner,String type){for(MethodNode method:owner.methods)if(method.name.equals("<init>")&&method.desc.equals("(Ljava/util/Set;)V"))for(var instruction:method.instructions)if(instruction instanceof TypeInsnNode allocation&&allocation.getOpcode()==Opcodes.NEW&&allocation.desc.equals(type))return true;return false;}
	private static ClassNode minimum(MethodNode metric){ClassNode host=new ClassNode();host.version=Opcodes.V25;host.access=Opcodes.ACC_PUBLIC;host.name=OWNER;host.superName="java/lang/Object";host.nestMembers=new ArrayList<>(List.of(TRACKER));metric.access=Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC;host.methods.add(metric);return host;}
	private static Object field(Object receiver,String name)throws Exception{Field field=receiver.getClass().getDeclaredField(name);field.setAccessible(true);return field.get(receiver);}
	private static Object tag(ClassLoader loader,String value)throws Exception{Class<?>id=loader.loadClass("net.minecraft.resources.Identifier"),key=loader.loadClass("net.minecraft.resources.ResourceKey"),tag=loader.loadClass("net.minecraft.tags.TagKey");Object registry=loader.loadClass("net.minecraft.core.registries.Registries").getField("FLUID").get(null);Object name=id.getMethod("fromNamespaceAndPath",String.class,String.class).invoke(null,"source_test",value);return tag.getMethod("create",key,id).invoke(null,registry,name);}
	private static byte[]resource(String name)throws Exception{Path compiled=Path.of(System.getProperty("user.dir"),"build","classes","java","runtime").resolve(name);if(Files.isRegularFile(compiled))return Files.readAllBytes(compiled);try(var in=NativeTagTrackerSourceInjectorTest.class.getClassLoader().getResourceAsStream(name)){assertNotNull(in,name);return in.readAllBytes();}}
	private ClassLoader load(Map<String,byte[]>classes)throws Exception{URLClassLoader parent=new URLClassLoader(StagedGameClassLoader.urls().toArray(URL[]::new),getClass().getClassLoader());parents.add(parent);return InjectorExecution.load(classes,parent);}
	private static List<Path>dependencies()throws Exception{List<Path>paths=new ArrayList<>();for(URL url:StagedGameClassLoader.urls())paths.add(Path.of(url.toURI()));return paths;}
	private record Inputs(Function<String,byte[]>resources,Function<String,ClassNode>original,Function<String,ClassNode>classes){ }
	private static Inputs inputs()throws Exception{
		Path base=Path.of(System.getProperty("forbric.predicateBase",TestFixtures.stagedBase().toString()));TestFixtures.requireFiles(Fixture.STAGED,"source-tag physical fixtures",base);TestFixtures.require(Fixture.JAVA_25,Runtime.version().feature()>=25,"actual physical class version requires Java 25");
		Set<Path>jars=new LinkedHashSet<>();jars.add(base);jars.addAll(dependencies());Function<String,byte[]>resources=name->{try{for(Path path:jars){if(Files.isDirectory(path)){Path file=path.resolve(name);if(Files.isRegularFile(file))return Files.readAllBytes(file);}else if(Files.isRegularFile(path))try(ZipFile jar=new ZipFile(path.toFile())){var entry=jar.getEntry(name);if(entry!=null)return jar.getInputStream(entry).readAllBytes();}}try(var in=NativeTagTrackerSourceInjectorTest.class.getResourceAsStream("/"+name)){return in==null?null:in.readAllBytes();}}catch(java.io.IOException unavailable){throw new RuntimeException(unavailable);}};
		NativeGameReferences reader=new NativeGameReferences(resources,null,TestFixtures.launchSources(base));Function<String,ClassNode>classes=name->{byte[]bytes=resources.apply(name+".class");if(bytes==null)return null;if(name.equals(OWNER))bytes=InjectorExecution.transform(new UntrackedFluidEyeQueryInjector(),name.replace('/','.'),bytes,EnvType.SERVER);if(name.equals("net/minecraft/world/level/material/Fluid"))bytes=InjectorExecution.transform(new ForeignFluidTypeInjector(),name.replace('/','.'),bytes,EnvType.SERVER);bytes=InjectorExecution.transform(new PredicateGetterResultRecorder(),name.replace('/','.'),bytes,EnvType.SERVER);return parse(bytes);};return new Inputs(resources,name->reader.get(Ecosystem.FABRIC,name),classes);
	}
	private static ClassNode parse(byte[]bytes){ClassNode node=new ClassNode();new ClassReader(bytes).accept(node,ClassReader.EXPAND_FRAMES);return node;}
	private static byte[]bytes(ClassNode node){ClassWriter writer=new ClassWriter(ClassWriter.COMPUTE_FRAMES|ClassWriter.COMPUTE_MAXS){@Override protected String getCommonSuperClass(String a,String b){return a.equals(b)?a:"java/lang/Object";}};node.accept(writer);return writer.toByteArray();}
}
