package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.util.*;
import net.forbric.api.*;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

/**
 * A {@code @Redirect} that re-issues the call it replaces as the same-named wider overload, passing the original operands on in
 * order and adding only what it computes from the target instance, is no loss where the base already makes that wider call at
 * every site the mod's own game made the narrow one, with an equal added value. The ledger reads the actual base for it.
 */
@ResourceLock("ModCatalog") @ResourceLock("native-game-references")
class MixinWidenedRedirectEquivalenceTest {
 private static final String CONFIG="qzx-weather.mixins.json",MIXIN="qzx/guest/WeatherHooks",HANDLER="keepRainInItsLevel";
 private static final String LEVEL="net/minecraft/server/level/ServerLevel",CACHE="net/minecraft/server/level/ServerChunkCache",WORLD="net/minecraft/world/level/Level",
   LIST="net/minecraft/server/players/PlayerList",PACKET="net/minecraft/network/protocol/Packet",KEY="net/minecraft/resources/ResourceKey";
 private static final String NARROW="(L"+PACKET+";)V",WIDE="(L"+PACKET+";L"+KEY+";)V";

 @BeforeEach @AfterEach void reset(){MixinCompatibility.reset();CompatibilityFindings.reset();MixinStubRebind.forget();
  MixinConfigOwners.publish(List.of(new MixinConfigOwners.Owned(CONFIG,"qzxweather",Ecosystem.FABRIC)));}

 // ---- synthetic classes sharing no name with the game ---------------------------------------------------------------
 //
 // qzx/game/World (base) declares key(), a final field. qzx/game/Place extends World; its constructor builds a
 // qzx/game/Store handed `this`, kept in a final field; store() returns it, and Store.place() returns the final field its
 // constructor stored that argument in. Place.tick() sends three packets through a qzx/game/Sink: natively the first with
 // this.key(), the other two without; the current base sends all three with this.key().

 private static final String WORLD_S="qzx/game/World",PLACE="qzx/game/Place",STORE="qzx/game/Store",SINK="qzx/game/Sink",PACKET_S="qzx/game/Packet",KEY_S="qzx/game/Key",
   HOOKS="qzx/guest/PlaceHooks";
 private static final String SEND_NARROW="(L"+PACKET_S+";)V",SEND_WIDE="(L"+PACKET_S+";L"+KEY_S+";)V";

 /** What a test changes about the synthetic pair. */
 private record Shape(boolean storeFinal,boolean storeTwice,boolean placeFinal,boolean storeHandsThis,boolean keepsANarrowCall,
   boolean currentPassesOtherKey,boolean nativeHasNoNarrowCall,boolean currentDropsASend) {
  static Shape plain(){return new Shape(true,false,true,true,false,false,false,false);}
 }
 /** What the handler adds in place of {@code this.store().place().key()}. */
 private enum Added { BACK_REFERENCE, CONSTANT, OTHER_FIELD, BRANCHED, EXTRA_CALL }

 @Test void aWideningRedirectTheBaseAlreadyMakesIsProved(){
  assertNotNull(proof(Shape.plain(),Added.BACK_REFERENCE));
 }

 /** Fails closed on every shape the rule does not cover. */
 @Test void anythingLessIsNoProof(){
  Shape p=Shape.plain();
  assertNull(proof(p,Added.CONSTANT),"the added value is a constant");
  assertNull(proof(p,Added.OTHER_FIELD),"the added value is another field's");
  assertNull(proof(p,Added.BRANCHED),"the handler branches");
  assertNull(proof(p,Added.EXTRA_CALL),"the handler makes another call");
  assertNull(proof(new Shape(true,false,true,true,true,false,false,false),Added.BACK_REFERENCE),"the base still makes one narrow call");
  assertNull(proof(new Shape(true,false,true,true,false,true,false,false),Added.BACK_REFERENCE),"the base adds another value");
  assertNull(proof(new Shape(true,false,true,true,false,false,true,false),Added.BACK_REFERENCE),"nothing natively made the narrow call");
  assertNull(proof(new Shape(true,false,true,true,false,false,false,true),Added.BACK_REFERENCE),"one native site has no counterpart");
  assertNull(proof(new Shape(false,false,true,true,false,false,false,false),Added.BACK_REFERENCE),"the target's field is not final");
  assertNull(proof(new Shape(true,true,true,true,false,false,false,false),Added.BACK_REFERENCE),"the target's field is assigned twice");
  assertNull(proof(new Shape(true,false,false,true,false,false,false,false),Added.BACK_REFERENCE),"the back field is not final");
  assertNull(proof(new Shape(true,false,true,false,false,false,false,false),Added.BACK_REFERENCE),"the store is not handed this");
 }

 /** Only what was remembered, for the method it binds: a handler never remembered, or under another name, proves nothing. */
 @Test void aHandlerNeverRememberedProvesNothing(){
  MixinWidenedRedirectEquivalence.reset();
  Map<String,ClassNode> current=classes(Shape.plain(),false);ClassNode natives=place(Shape.plain(),true);
  assertNull(MixinWidenedRedirectEquivalence.proof(HOOKS,"widen","(L"+SINK+";L"+PACKET_S+";)V",current.get(PLACE),current::get,o->o.equals(PLACE)?natives:null));
 }

 private static String proof(Shape shape,Added added){
  MixinWidenedRedirectEquivalence.reset();
  ClassNode mixin=hooks(added);MixinWidenedRedirectEquivalence.remember(mixin);
  Map<String,ClassNode> current=classes(shape,false);ClassNode natives=place(shape,true);
  MethodNode handler=StagedFabricMixinFixture.method(mixin,"widen");
  return MixinWidenedRedirectEquivalence.proof(HOOKS.replace('/','.'),handler.name,handler.desc,current.get(PLACE),current::get,o->o.equals(PLACE)?natives:null);
 }

 private static Map<String,ClassNode> classes(Shape shape,boolean natively){
  Map<String,ClassNode> out=new HashMap<>();
  ClassNode world=type(WORLD_S,"java/lang/Object");world.fields.add(new FieldNode(Opcodes.ACC_PRIVATE|Opcodes.ACC_FINAL,"key","L"+KEY_S+";",null,null));
  world.fields.add(new FieldNode(Opcodes.ACC_PRIVATE|Opcodes.ACC_FINAL,"other","L"+KEY_S+";",null,null));
  world.methods.add(getter(WORLD_S,"key","key",KEY_S));world.methods.add(getter(WORLD_S,"other","other",KEY_S));out.put(WORLD_S,world);
  ClassNode store=type(STORE,"java/lang/Object");
  store.fields.add(new FieldNode(Opcodes.ACC_PUBLIC|(shape.placeFinal()?Opcodes.ACC_FINAL:0),"place","L"+PLACE+";",null,null));
  MethodNode init=new MethodNode(Opcodes.ACC_PUBLIC,"<init>","(Ljava/lang/String;L"+PLACE+";)V",null,null);var c=init.instructions;
  c.add(new VarInsnNode(Opcodes.ALOAD,0));c.add(new MethodInsnNode(Opcodes.INVOKESPECIAL,"java/lang/Object","<init>","()V",false));
  c.add(new VarInsnNode(Opcodes.ALOAD,0));c.add(new VarInsnNode(Opcodes.ALOAD,2));c.add(new FieldInsnNode(Opcodes.PUTFIELD,STORE,"place","L"+PLACE+";"));c.add(new InsnNode(Opcodes.RETURN));
  store.methods.add(init);store.methods.add(getter(STORE,"place","place",WORLD_S,PLACE));out.put(STORE,store);
  out.put(PLACE,place(shape,natively));
  out.replaceAll((k,v)->maxed(v));
  return out;
 }

 /** Place, with its constructor, store() and tick() as the native game ({@code natively}) or the current base has them. */
 private static ClassNode place(Shape shape,boolean natively){
  ClassNode place=type(PLACE,WORLD_S);
  place.fields.add(new FieldNode(Opcodes.ACC_PRIVATE|(shape.storeFinal()?Opcodes.ACC_FINAL:0),"store","L"+STORE+";",null,null));
  place.fields.add(new FieldNode(Opcodes.ACC_PRIVATE|Opcodes.ACC_FINAL,"sink","L"+SINK+";",null,null));
  place.fields.add(new FieldNode(Opcodes.ACC_PRIVATE,"flag","Z",null,null));
  MethodNode init=new MethodNode(Opcodes.ACC_PUBLIC,"<init>","()V",null,null);var c=init.instructions;
  c.add(new VarInsnNode(Opcodes.ALOAD,0));c.add(new MethodInsnNode(Opcodes.INVOKESPECIAL,WORLD_S,"<init>","()V",false));
  for(int i=0;i<(shape.storeTwice()?2:1);i++){
   c.add(new VarInsnNode(Opcodes.ALOAD,0));c.add(new TypeInsnNode(Opcodes.NEW,STORE));c.add(new InsnNode(Opcodes.DUP));c.add(new LdcInsnNode("store"));
   if(shape.storeHandsThis())c.add(new VarInsnNode(Opcodes.ALOAD,0));else c.add(new InsnNode(Opcodes.ACONST_NULL));
   c.add(new MethodInsnNode(Opcodes.INVOKESPECIAL,STORE,"<init>","(Ljava/lang/String;L"+PLACE+";)V",false));c.add(new FieldInsnNode(Opcodes.PUTFIELD,PLACE,"store","L"+STORE+";"));
  }
  c.add(new InsnNode(Opcodes.RETURN));place.methods.add(init);
  place.methods.add(getter(PLACE,"store","store",STORE));
  MethodNode tick=new MethodNode(Opcodes.ACC_PUBLIC,"tick","()V",null,null);var t=tick.instructions;
  for(int i=0;i<3;i++){
   LabelNode skip=new LabelNode();
   if(i==2){t.add(new VarInsnNode(Opcodes.ALOAD,0));t.add(new FieldInsnNode(Opcodes.GETFIELD,PLACE,"flag","Z"));t.add(new JumpInsnNode(Opcodes.IFEQ,skip));}
   boolean wide=i==0||!natively&&!(shape.keepsANarrowCall()&&i==1);
   if(natively&&shape.nativeHasNoNarrowCall())wide=true;
   if(!natively&&shape.currentDropsASend()&&i==2){t.add(skip);t.add(new FrameNode(Opcodes.F_SAME,0,null,0,null));continue;}
   t.add(new VarInsnNode(Opcodes.ALOAD,0));t.add(new FieldInsnNode(Opcodes.GETFIELD,PLACE,"sink","L"+SINK+";"));
   t.add(new TypeInsnNode(Opcodes.NEW,PACKET_S));t.add(new InsnNode(Opcodes.DUP));t.add(new IntInsnNode(Opcodes.BIPUSH,10+i));
   t.add(new MethodInsnNode(Opcodes.INVOKESPECIAL,PACKET_S,"<init>","(I)V",false));
   if(wide){t.add(new VarInsnNode(Opcodes.ALOAD,0));t.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,PLACE,!natively&&i>0&&shape.currentPassesOtherKey()?"other":"key","()L"+KEY_S+";",false));}
   t.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,SINK,"send",wide?SEND_WIDE:SEND_NARROW,false));
   if(i==2){t.add(skip);t.add(new FrameNode(Opcodes.F_SAME,0,null,0,null));}
  }
  t.add(new InsnNode(Opcodes.RETURN));place.methods.add(tick);
  return maxed(place);
 }

 /** The guest mixin on Place: a shadow of store(), and a redirect of the narrow send that adds this.store().place().key(). */
 private static ClassNode hooks(Added added){
  ClassNode mixin=type(HOOKS,"java/lang/Object");mixin.access|=Opcodes.ACC_ABSTRACT;
  mixin.invisibleAnnotations=new ArrayList<>(List.of(annotation("Lorg/spongepowered/asm/mixin/Mixin;","value",List.of(Type.getObjectType(PLACE)))));
  MethodNode shadow=new MethodNode(Opcodes.ACC_PUBLIC|Opcodes.ACC_ABSTRACT,"store","()L"+STORE+";",null,null);
  shadow.visibleAnnotations=new ArrayList<>(List.of(new AnnotationNode("Lorg/spongepowered/asm/mixin/Shadow;")));mixin.methods.add(shadow);
  MethodNode handler=new MethodNode(Opcodes.ACC_PRIVATE,"widen","(L"+SINK+";L"+PACKET_S+";)V",null,null);var c=handler.instructions;
  LabelNode join=new LabelNode();
  if(added==Added.BRANCHED){c.add(new VarInsnNode(Opcodes.ALOAD,2));c.add(new JumpInsnNode(Opcodes.IFNULL,join));}
  if(added==Added.EXTRA_CALL){c.add(new VarInsnNode(Opcodes.ALOAD,0));c.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,HOOKS,"store","()L"+STORE+";",false));c.add(new InsnNode(Opcodes.POP));}
  c.add(new VarInsnNode(Opcodes.ALOAD,1));c.add(new VarInsnNode(Opcodes.ALOAD,2));
  if(added==Added.CONSTANT)c.add(new InsnNode(Opcodes.ACONST_NULL));
  else{c.add(new VarInsnNode(Opcodes.ALOAD,0));c.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,HOOKS,"store","()L"+STORE+";",false));
   c.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,STORE,"place","()L"+WORLD_S+";",false));
   c.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,WORLD_S,added==Added.OTHER_FIELD?"other":"key","()L"+KEY_S+";",false));}
  c.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,SINK,"send",SEND_WIDE,false));
  if(added==Added.BRANCHED){c.add(join);c.add(new FrameNode(Opcodes.F_SAME,0,null,0,null));}
  c.add(new InsnNode(Opcodes.RETURN));
  handler.visibleAnnotations=new ArrayList<>(List.of(redirect("tick","L"+SINK+";send"+SEND_NARROW)));mixin.methods.add(handler);
  return maxed(mixin);
 }

 /** {@code node} written with its stack and local sizes computed, and read back, as a class file would hand it over. */
 private static ClassNode maxed(ClassNode node){ClassWriter w=new ClassWriter(ClassWriter.COMPUTE_MAXS);node.accept(w);ClassNode out=new ClassNode();new ClassReader(w.toByteArray()).accept(out,0);return out;}
 private static ClassNode type(String name,String superName){ClassNode n=new ClassNode();n.visit(Opcodes.V21,Opcodes.ACC_PUBLIC,name,null,superName,null);return n;}
 private static MethodNode getter(String owner,String name,String field,String type){return getter(owner,name,field,type,type);}
 /** {@code returned name(){return this.field;}}, the field of type {@code type}. */
 private static MethodNode getter(String owner,String name,String field,String returned,String type){
  MethodNode m=new MethodNode(Opcodes.ACC_PUBLIC,name,"()L"+returned+";",null,null);
  m.instructions.add(new VarInsnNode(Opcodes.ALOAD,0));m.instructions.add(new FieldInsnNode(Opcodes.GETFIELD,owner,field,"L"+type+";"));m.instructions.add(new InsnNode(Opcodes.ARETURN));
  return m;
 }

 // ---- the actual base: NeoForge already broadcasts every weather change to the level's own dimension -------------------

 /** The level's own weather redirect, as a Fabric mod writes it against vanilla, on the staged base's ServerLevel. */
 @Test void theLedgerResolvesAWeatherRedirectTheBaseAlreadyMakesPerDimension()throws Exception{
  CompatibilityFinding row=observeOnTheStagedBase(handlerOnTheBase(true));
  assertEquals(CompatibilityFinding.Confidence.RESOLVED,row.confidence(),row.toString());
  assertTrue(CompatibilityFindings.confirmedRequired().isEmpty(),CompatibilityFindings.all().toString());
 }

 /** The same redirect adding a value the base does not pass is still a confirmed loss. */
 @Test void onTheStagedBaseAnAddedValueTheBaseDoesNotPassStaysALoss()throws Exception{
  CompatibilityFinding row=observeOnTheStagedBase(handlerOnTheBase(false));
  assertEquals(CompatibilityFinding.Confidence.CONFIRMED,row.confidence(),row.toString());
 }

 private CompatibilityFinding observeOnTheStagedBase(ClassNode mixin)throws Exception{
  Path base=TestFixtures.stagedBase();
  TestFixtures.requireFiles(Fixture.STAGED,"the staged base",base);
  MixinCompatibility.rememberOriginalConfig(CONFIG,("{\"required\":true,\"package\":\"qzx.guest\",\"mixins\":[\"WeatherHooks\"],\"injectors\":{\"defaultRequire\":1}}")
    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
  MixinStubRebind.noteEcosystem(MIXIN,Ecosystem.FABRIC,CONFIG);
  try(var loader=new net.forbric.kernel.classloading.ForbricClassLoader(new java.net.URL[]{base.toUri().toURL()},getClass().getClassLoader())){
   NativeGameReferences.configure(TestFixtures.launchSources(base));NativeGameReferences.bind(loader);
   assertNotNull(MixinBindings.nativeClass(MIXIN,LEVEL),"premise: the launch's sidecar pins vanilla's ServerLevel");
   FinalMixinApplications.remember(mixin);
   ClassNode target=StagedFabricMixinFixture.game(LEVEL,false);
   MethodNode handler=StagedFabricMixinFixture.method(mixin,HANDLER),merged=new MethodNode(handler.access,"redirect$qzx$"+HANDLER,handler.desc,null,null);
   handler.accept(merged);merged.name="redirect$qzx$"+HANDLER;merged.visibleAnnotations=List.of(annotation("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;","mixin",MIXIN.replace('/','.')));
   merged.invisibleAnnotations=null;target.methods.add(merged);
   FinalMixinApplications.observe(LEVEL.replace('/','.'),StagedFabricMixinFixture.bytes(target),(m,n,d)->List.of(new FinalMixinApplications.Renamed(merged.name,merged.desc)));
  }finally{NativeGameReferences.bind(null);NativeGameReferences.configure(null);}
  return CompatibilityFindings.all().stream().filter(f->f.id().startsWith("mixin-injector:")&&f.id().contains("#"+HANDLER)).findFirst().orElseThrow();
 }

 /**
  * {@code instance.broadcastAll(packet, this.getChunkSource().getLevel().dimension())} through a shadow of {@code getChunkSource};
  * with {@code levelKey} false, a null key instead.
  */
 private static ClassNode handlerOnTheBase(boolean levelKey){
  ClassNode mixin=new ClassNode();mixin.visit(Opcodes.V21,Opcodes.ACC_PUBLIC|Opcodes.ACC_ABSTRACT,MIXIN,null,"java/lang/Object",null);
  mixin.invisibleAnnotations=new ArrayList<>(List.of(annotation("Lorg/spongepowered/asm/mixin/Mixin;","value",List.of(Type.getObjectType(LEVEL)))));
  MethodNode shadow=new MethodNode(Opcodes.ACC_PUBLIC|Opcodes.ACC_ABSTRACT,"getChunkSource","()L"+CACHE+";",null,null);
  shadow.visibleAnnotations=new ArrayList<>(List.of(new AnnotationNode("Lorg/spongepowered/asm/mixin/Shadow;")));mixin.methods.add(shadow);
  MethodNode handler=new MethodNode(Opcodes.ACC_PRIVATE,HANDLER,"(L"+LIST+";L"+PACKET+";)V",null,null);var c=handler.instructions;
  c.add(new VarInsnNode(Opcodes.ALOAD,1));c.add(new VarInsnNode(Opcodes.ALOAD,2));
  if(levelKey){c.add(new VarInsnNode(Opcodes.ALOAD,0));c.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,MIXIN,"getChunkSource","()L"+CACHE+";",false));
   c.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,CACHE,"getLevel","()L"+WORLD+";",false));c.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,WORLD,"dimension","()L"+KEY+";",false));}
  else c.add(new InsnNode(Opcodes.ACONST_NULL));
  c.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,LIST,"broadcastAll",WIDE,false));c.add(new InsnNode(Opcodes.RETURN));handler.maxStack=3;handler.maxLocals=3;
  handler.visibleAnnotations=new ArrayList<>(List.of(redirect("advanceWeatherCycle","L"+LIST+";broadcastAll"+NARROW)));mixin.methods.add(handler);
  return mixin;
 }

 static AnnotationNode redirect(String method,String target){
  AnnotationNode at=new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");at.values=new ArrayList<>(List.of("value","INVOKE","target",target));
  AnnotationNode redirect=new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Redirect;");redirect.values=new ArrayList<>(List.of("method",List.of(method),"at",at));
  return redirect;
 }
 static AnnotationNode annotation(String desc,String key,Object value){AnnotationNode a=new AnnotationNode(desc);a.values=new ArrayList<>(List.of(key,value));return a;}
}
