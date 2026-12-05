/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.*;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.mixin.MixinInstructionFingerprint;

/**
 * {@link MixinInstructionFingerprint#hashIgnoringObservers} over what the real Mixin weaves: every non-cancellable
 * {@code @Inject} — at the head or at a return, with its CallbackInfo passed as null (the handler never reads it) or made in
 * a local, one or two on a method, on a static or an instance method, with wide arguments or a wide return value — is left out,
 * and the method's fingerprint is its fingerprint before weaving. A cancellable callback, a MixinExtras shared or written-back
 * local reference, a redirect and a {@code @ModifyVariable} each change what the method does, and keep the fingerprint changed.
 */
class MixinObserverFingerprintWeaveTest {
    private static final String HOST="fixture/observed/Host";
    @TempDir static Path work;
    private static WeaveHarness.Result run;
    private static ClassNode original,woven;

    @BeforeAll static void weave()throws Exception{
        Path src=Files.createDirectories(work.resolve("src"));List<Path> files=new ArrayList<>();
        files.add(write(src,"fixture/observed/Probe.java","package fixture.observed;public class Probe{public static final java.util.List<String> seen=new java.util.ArrayList<>();"
                +"public static String run(){Host h=new Host();h.instance(\"ab\");h.voidTail(\"c\");return Host.reload(null,\"b\",3)+\"|\"+Host.twice(1,\"x\")+\"|\"+Host.twiceUsed(\"u\")+\"|\"+Host.wide(2L,3.0)+\"|\"+Host.wideReturn(4L)+\"|\"+Host.returned(null)+\"|\"+Host.onlyInfo(\"o\")+\"|\"+Host.untouched(\"t\")"
                +"+\"|\"+Host.cancellable(null)+\"|\"+Host.shared(\"s\")+\"|\"+Host.argRef(\"r\")+\"|\"+Host.redirected(\"d\")+\"|\"+Host.modified(\"m\")+\"|count=\"+h.count+\"|seen=\"+seen;}}"));
        files.add(write(src,"fixture/observed/Host.java","""
            package fixture.observed;
            public class Host {
              public int count;
              public static Object reload(Object a,String b,int c){Object r=a==null?b:a;return String.valueOf(r)+c;}
              public static Object twice(Object a,String b){return b+a;}
              public static Object twiceUsed(Object a){return a;}
              public static long wide(long x,double y){return x+(long)y;}
              public static long wideReturn(long x){return x*2;}
              public void instance(String s){count+=s.length();}
              public void voidTail(String s){if(s.isEmpty())return;count+=1;}
              public static Object returned(Object a){if(a==null)return "none";return a;}
              public static Object onlyInfo(Object a){return a;}
              public static Object untouched(Object a){return a;}
              public static Object cancellable(Object a){return a;}
              public static Object shared(Object a){return a;}
              public static Object argRef(Object a){return a;}
              public static Object redirected(Object a){return String.valueOf(a);}
              public static Object modified(Object a){return a;}
            }
            """));
        files.add(write(src,"fixture/observed/mixin/Observer.java","""
            package fixture.observed.mixin;import fixture.observed.*;import org.spongepowered.asm.mixin.Mixin;import org.spongepowered.asm.mixin.injection.*;
            import org.spongepowered.asm.mixin.injection.callback.*;
            @Mixin(Host.class)public class Observer{
              @Inject(method="reload",at=@At("HEAD"))private static void head(Object a,String b,int c,CallbackInfoReturnable<Object> cir){Probe.seen.add("reload:"+b);}
              @Inject(method="twice",at=@At("HEAD"))private static void first(Object a,String b,CallbackInfoReturnable<Object> cir){Probe.seen.add("first");}
              @Inject(method="twiceUsed",at=@At("HEAD"))private static void firstUsed(Object a,CallbackInfoReturnable<Object> cir){Probe.seen.add(cir.getId());}
              @Inject(method="wide",at=@At("HEAD"))private static void wide(long x,double y,CallbackInfoReturnable<Long> cir){Probe.seen.add("wide");}
              @Inject(method="wideReturn",at=@At("RETURN"))private static void wideReturn(long x,CallbackInfoReturnable<Long> cir){Probe.seen.add("wideReturn:"+cir.getReturnValueJ());}
              @Inject(method="instance",at=@At("HEAD"))private void inst(String s,CallbackInfo ci){Probe.seen.add("inst");}
              @Inject(method="voidTail",at=@At("RETURN"))private void tail(String s,CallbackInfo ci){Probe.seen.add("tail:"+ci.getId());}
              @Inject(method="returned",at=@At("RETURN"))private static void ret(Object a,CallbackInfoReturnable<Object> cir){Probe.seen.add("ret:"+cir.getReturnValue());}
              @Inject(method="onlyInfo",at=@At("HEAD"))private static void only(CallbackInfoReturnable<Object> cir){Probe.seen.add("only");}
            }
            """));
        files.add(write(src,"fixture/observed/mixin/Second.java","""
            package fixture.observed.mixin;import fixture.observed.*;import org.spongepowered.asm.mixin.Mixin;import org.spongepowered.asm.mixin.injection.*;
            import org.spongepowered.asm.mixin.injection.callback.*;
            @Mixin(Host.class)public class Second{
              @Inject(method="twice",at=@At("HEAD"))private static void second(Object a,String b,CallbackInfoReturnable<Object> cir){Probe.seen.add("second");}
              @Inject(method="twiceUsed",at=@At("HEAD"))private static void secondUsed(Object a,CallbackInfoReturnable<Object> cir){Probe.seen.add("second:"+cir.getId());}
            }
            """));
        files.add(write(src,"fixture/observed/mixin/Changer.java","""
            package fixture.observed.mixin;import fixture.observed.*;import org.spongepowered.asm.mixin.Mixin;import org.spongepowered.asm.mixin.injection.*;
            import org.spongepowered.asm.mixin.injection.callback.*;import com.llamalad7.mixinextras.sugar.*;import com.llamalad7.mixinextras.sugar.ref.*;
            @Mixin(Host.class)public class Changer{
              @Inject(method="cancellable",at=@At("HEAD"),cancellable=true)private static void cancel(Object a,CallbackInfoReturnable<Object> cir){if(a==null)cir.setReturnValue("cancelled");}
              @Inject(method="shared",at=@At("HEAD"))private static void share(Object a,CallbackInfoReturnable<Object> cir,@Share("s")LocalRef<String> ref){ref.set("x");}
              @Inject(method="argRef",at=@At("HEAD"))private static void argRef(CallbackInfoReturnable<Object> cir,@Local(argsOnly=true)LocalRef<Object> a){a.set("rewritten");}
              @Redirect(method="redirected",at=@At(value="INVOKE",target="Ljava/lang/String;valueOf(Ljava/lang/Object;)Ljava/lang/String;"))private static String redirect(Object o){return "redirected";}
              @ModifyVariable(method="modified",at=@At("HEAD"),argsOnly=true)private static Object modify(Object a){return a+"!";}
            }
            """));
        Path json=work.resolve("observed.mixins.json");Files.writeString(json,"{\"required\":true,\"package\":\"fixture.observed.mixin\",\"mixins\":[\"Observer\",\"Second\",\"Changer\"]}");
        Path fixture=WeaveHarness.fixture(work,"observed",files,Map.of("observed.mixins.json",json));
        run=WeaveHarness.run(work,"on",fixture,List.of(new WeaveHarness.Config("observed.mixins.json","observed",Ecosystem.FABRIC)),List.of(),EnvType.SERVER,"fixture.observed.Probe","run",Map.of());
        try(var jar=new java.util.zip.ZipFile(fixture.toFile())){original=node(jar.getInputStream(jar.getEntry(HOST+".class")).readAllBytes());}
        woven=node(run.defined(HOST));
    }

    /** Premise: every injector wove and ran, so each method below is really the woven one. */
    @Test void everyInjectorWoveAndRan(){
        assertTrue(run.printed(WeaveHarnessMain.DONE+" b3|x1|u|5|8|none|o|t|cancelled|s|rewritten|redirected|m!|count=3|seen=[inst, tail:voidTail, reload:b, first, second, twiceUsed, second:twiceUsed, wide, wideReturn:8, ret:none, only]"),run.describe());
    }

    @Test void observingCallbacksAreLeftOutAndNamed(){
        Map<String,List<String>> expected=new LinkedHashMap<>();
        expected.put("reload",List.of("Observer#head"));
        expected.put("twice",List.of("Observer#first","Second#second"));
        expected.put("twiceUsed",List.of("Observer#firstUsed","Second#secondUsed"));
        expected.put("wide",List.of("Observer#wide"));
        expected.put("wideReturn",List.of("Observer#wideReturn"));
        expected.put("instance",List.of("Observer#inst"));
        expected.put("voidTail",List.of("Observer#tail","Observer#tail"));
        expected.put("returned",List.of("Observer#ret","Observer#ret"));
        expected.put("onlyInfo",List.of("Observer#only"));
        expected.put("untouched",List.of());
        Map<String,List<String>> actual=new LinkedHashMap<>();
        for(String name:expected.keySet()){
            MethodNode before=method(original,name),after=method(woven,name);
            if(!expected.get(name).isEmpty())assertNotEquals(MixinInstructionFingerprint.hash(before),MixinInstructionFingerprint.hash(after),"premise: "+name+" was woven");
            var observed=MixinInstructionFingerprint.hashIgnoringObservers(woven,after);
            assertEquals(MixinInstructionFingerprint.hash(before),observed.hash(),name+" without its observing callbacks is the method as compiled");
            actual.put(name,observed.observers().stream().map(o->o.substring("fixture.observed.mixin.".length(),o.indexOf('#'))+"#"+o.substring(o.lastIndexOf('$')+1)).toList());
        }
        assertEquals(expected,actual);
    }

    @Test void callbacksThatChangeTheMethodKeepItsFingerprintChanged(){
        for(String name:List.of("cancellable","shared","argRef","redirected","modified")){
            MethodNode before=method(original,name),after=method(woven,name);
            assertNotEquals(MixinInstructionFingerprint.hash(before),MixinInstructionFingerprint.hashIgnoringObservers(woven,after).hash(),name);
        }
    }

    /** The same callback with its CallbackInfo made cancellable, or written into a local the method reads, is no observer. */
    @Test void aCancellableInfoOrAWrittenMethodLocalIsNoObserver()throws Exception{
        MethodNode before=method(original,"twiceUsed");
        ClassNode cancellable=node(run.defined(HOST));for(AbstractInsnNode i:method(cancellable,"twiceUsed").instructions)if(i.getOpcode()==org.objectweb.asm.Opcodes.ICONST_0){method(cancellable,"twiceUsed").instructions.set(i,new InsnNode(org.objectweb.asm.Opcodes.ICONST_1));break;}
        assertNotEquals(MixinInstructionFingerprint.hash(before),MixinInstructionFingerprint.hashIgnoringObservers(cancellable,method(cancellable,"twiceUsed")).hash());
        // returned's first callback keeps its CallbackInfo in a local of its own: kept in the argument's slot instead, which the
        // method reads afterwards, it would hand the method the CallbackInfo.
        ClassNode overwrites=node(run.defined(HOST));MethodNode m=method(overwrites,"returned");
        AbstractInsnNode made=Arrays.stream(m.instructions.toArray()).filter(i->i instanceof MethodInsnNode c&&c.name.equals("<init>")).findFirst().orElseThrow();
        VarInsnNode kept=(VarInsnNode)next(made),handed=(VarInsnNode)next(next(kept));assertEquals(kept.var,handed.var,"premise: the CallbackInfo is kept and handed on");kept.var=0;handed.var=0;
        assertNotEquals(MixinInstructionFingerprint.hash(method(original,"returned")),MixinInstructionFingerprint.hashIgnoringObservers(overwrites,m).hash());
        ClassNode unmerged=node(run.defined(HOST));for(MethodNode handler:unmerged.methods)handler.visibleAnnotations=null;
        assertNotEquals(MixinInstructionFingerprint.hash(before),MixinInstructionFingerprint.hashIgnoringObservers(unmerged,method(unmerged,"twiceUsed")).hash(),"only a handler Mixin merged is an observer");
    }

    private static AbstractInsnNode next(AbstractInsnNode i){do i=i.getNext();while(i.getOpcode()<0);return i;}
    private static MethodNode method(ClassNode n,String name){return n.methods.stream().filter(m->m.name.equals(name)).findFirst().orElseThrow();}
    private static Path write(Path root,String path,String text)throws Exception{Path file=root.resolve(path);Files.createDirectories(file.getParent());Files.writeString(file,text);return file;}
    private static ClassNode node(byte[] bytes){ClassNode n=new ClassNode();new ClassReader(bytes).accept(n,ClassReader.EXPAND_FRAMES);return n;}
}
