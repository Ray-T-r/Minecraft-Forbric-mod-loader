/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.function.Function;
import com.electronwill.nightconfig.core.UnmodifiableConfig;
import org.objectweb.asm.tree.*;

/** Source-discovered SDK protocol conflicts. A configuration, package or handler name never decides policy. */
public final class MergedBaseMixinCompat {
    private MergedBaseMixinCompat() { }
    public static boolean enabled(){return !"off".equalsIgnoreCase(System.getProperty("forbric.mergedBaseCompat","on"));}
    /** Discovered entries are identities used for attribution after their contents have been judged. */
    public static final List<String> SUPPRESSED_MIXINS=new CopyOnWriteArrayList<>();
    public static final List<String> SUPPRESSED_UNLESS_PRUNED=List.of();
    public static final List<String> KEPT_MIXINS=List.of();
    public static final Set<String> DISABLED_CONFIGS=Set.of();
    public record PinnedContract(String pin,String target,String contract) { }
    public static final List<PinnedContract> PINNED_CONTRACTS=new CopyOnWriteArrayList<>();
    private static final Map<String,String> SOURCES=new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String,String> REASONS=new java.util.concurrent.ConcurrentHashMap<>();

    private static boolean indexed;
    static synchronized void discoverAll(Function<String,byte[]> resources) {
        if(indexed)return;indexed=true;
        for(String config:ForbricMixinService.registeredConfigNames())discover(config,resources.apply(config),resources);
    }
    /** {@link #discover(String,byte[],Function,net.fabricmc.api.EnvType)} on the side the Mixin service is bound to. */
    static synchronized void discover(String configName,byte[] configBytes,Function<String,byte[]> resources) {
        discover(configName,configBytes,resources,ForbricMixinService.side());
    }
    /**
     * Reads the entries of the config Mixin prepares on {@code side} ({@link KernelGuestMixinAdapter#appliedEntries}: the
     * {@code mixins} array, and {@code client} or {@code server} for that side; every array where the side is not known).
     * The other side's entries are never applied here, and reading one runs it through this side's class pipeline, where
     * a class marked for the other environment is reported as loaded on the wrong side although nothing loads it.
     */
    static synchronized void discover(String configName,byte[] configBytes,Function<String,byte[]> resources,net.fabricmc.api.EnvType side) {
        if(configName==null||configBytes==null||resources==null)return;
        SUPPRESSED_MIXINS.removeIf(entry->entry.startsWith(configName+":"));
        FabricRegistryInitializationMixinAdapter.forgetDeferredFreezes(configName);
        net.forbric.kernel.transform.RegistryRemapContracts.forgetMixins(configName);
        PINNED_CONTRACTS.removeIf(row->row.pin().startsWith(configName+":"));
        REASONS.keySet().removeIf(entry->entry.startsWith(configName+":"));
        SOURCES.keySet().removeIf(entry->entry.startsWith(configName+":"));
        try(var reader=new InputStreamReader(new ByteArrayInputStream(configBytes),StandardCharsets.UTF_8)) {
            UnmodifiableConfig config=MixinConfigJson.parse(reader);
            Object packageValue=config.get(List.of("package"));if(!(packageValue instanceof String pkg))return;
            // The class each mixin was compiled against, where the adapters read a point written without its owner or
            // descriptor: the declaring mod's family, published before any config is read, since a mixin's own family is
            // noted only after this runs.
            net.forbric.api.Ecosystem family=MixinConfigOwners.ecosystemOf(configName);
            BiFunction<net.forbric.api.Ecosystem,String,ClassNode> natives=(asked,owner)->NativeGameReferences.reference(asked!=null?asked:family,owner);
            for(String entry:KernelGuestMixinAdapter.appliedEntries(config,side)) {
                byte[] bytes=resources.apply(pkg.replace('.','/')+"/"+entry.replace('.','/')+".class");if(bytes==null)continue;
                ClassNode node=new ClassNode();new org.objectweb.asm.ClassReader(bytes).accept(node,org.objectweb.asm.ClassReader.EXPAND_FRAMES);
                String identity=configName+":"+entry;SOURCES.put(identity,node.name.replace('/','.'));
                FabricRegistryInitializationMixinAdapter.noteDeferredFreeze(configName,node,family,natives);
                net.forbric.kernel.transform.RegistryRemapContracts.noteMixin(configName,node,resources);
                FabricCreativePagerMixinAdapter.noteSelectionHooks(node);
                if(FabricCreativePagerMixinAdapter.matches(node))FabricCreativePagerMixinAdapter.noteGuestControls(node,
                        withCode(resources.apply(FabricCreativePagerMixinAdapter.TARGET+".class")),
                        net.forbric.api.ModPresence.forgeFamilyMods().size());
                SupersededMixins.noteMixin(node,resources);
                if(!enabled()||explicitlyKept(identity))continue;
                String reason=refusal(node,resources,natives);
                if(reason==null)continue;
                SUPPRESSED_MIXINS.add(identity);REASONS.put(identity,reason);
                for(String target:MixinFit.mixinTargets(node))for(String contract:MixinFit.contributedInterfaces(node)) {
                    PinnedContract row=new PinnedContract(identity,target,contract);if(!PINNED_CONTRACTS.contains(row))PINNED_CONTRACTS.add(row);
                }
            }
        }catch(Exception unreadable){net.forbric.kernel.util.Caught.warn(unreadable,"[Forbric/Mixin] cannot inspect source protocols in %s; its remaining mixins are not checked",configName);}
    }
    /** A class with its code, from raw bytes, or null. */
    private static ClassNode withCode(byte[] bytes) {
        if(bytes==null)return null;
        ClassNode node=new ClassNode();new org.objectweb.asm.ClassReader(bytes).accept(node,0);return node;
    }
    /**
     * Why the source mixin is refused, or null. {@code natives} gives the class the mod was compiled against: each gate
     * recognises a protocol with the same reading of its points as the adapter it guards, so a point written without its
     * owner or descriptor is recognised — and refused when it cannot be adapted — exactly where the adapter would serve it.
     */
    static String refusal(ClassNode node,Function<String,byte[]> resources,BiFunction<net.forbric.api.Ecosystem,String,ClassNode> natives) {
        Function<String,ClassNode> classes=name->parse(resources.apply(name+".class"));
        // The pair is proved through the host's local variable table (the callback's @Local names the Reader), which
        // MixinFit.parse drops; read the host whole, as the pruner's own lookup does, or the check never fires.
        if(!net.forbric.kernel.transform.GuestInjectorPruner.enabled()&&net.forbric.kernel.transform.GuestInjectorPruner.unsafeWithoutPruning(node,name->whole(resources.apply(name+".class")),owner->natives==null?null:natives.apply(null,owner)))
            return "source has a closed consuming-Reader callback pair which cannot remain half-applied while pruning is disabled";
        if(FabricRegistryInitializationMixinAdapter.conflicts(node,natives)&&FabricRegistryInitializationMixinAdapter.adapt(copy(node),classes,natives)==0)
            return "source callback repeats or defers the kernel-owned registry freeze; its tracker protocol could not be adapted";
        if(FabricRegistryLoaderMixinAdapter.wrapsDeadCall(node,classes,natives)&&FabricRegistryLoaderMixinAdapter.adapt(copy(node),classes,natives)==0)
            return "registry-loader: source wraps a loader call the carrier left dead, and the wrap does not fit the widened overloads that replaced it";
        if(FabricCreativePagerMixinAdapter.matches(node)&&FabricCreativePagerMixinAdapter.adapt(copy(node),name->parse(resources.apply(name+".class")))==0)
            return "source implements a second creative pager, and its keyboard callback could not share the carrier pager";
        // A callback group that is all of its mixin supersedes the mixin; one that is only part of it has its role injectors
        // taken out where Mixin reads the class (LootSourceCallbacks.stripPartialGroup), and the rest of the mixin applies.
        if(ForbricMixinService.registerSourceCallbacks(node)&&net.forbric.kernel.boot.LootSourceCallbacks.whole(node.name))
            return "the complete original callback group is registered on its proved current caller/bridge contract; final definitions witness its retained bodies";
        String loot=bridgedLootDispatch(node,resources);
        if(loot!=null)return loot;
        return null;
    }
    /**
     * A source that fires the loot reload's public events itself, from the class whose reload the kernel's loot bridge
     * fires them for, and whose callback group was not proved for the generated helper (another build, a fork, a
     * recompile). The bridge then asks fabric-loot-api's public events itself, so they still fire once: a source left in
     * would fire them a second time, or half-apply on the reordered current lambdas. Decided by what the source dispatches,
     * never by which build of which module it is; the injectors that neither dispatch nor share the dispatchers' state
     * are named in the reason, since they go with it.
     */
    private static String bridgedLootDispatch(ClassNode node,Function<String,byte[]> resources) {
        String seam=net.forbric.kernel.transform.LootTableEventBridgeInjector.TARGET_INTERNAL;
        if(!net.forbric.kernel.transform.LootTableEventBridgeInjector.enabled()||!MixinFit.mixinTargets(node).contains(seam))return null;
        Map<MethodNode,Set<String>> dispatchers=net.forbric.kernel.transform.LootTableEventBridgeInjector.dispatchers(node);
        if(dispatchers.isEmpty())return null;
        if(!net.forbric.kernel.transform.LootTableEventBridgeInjector.routable(parse(resources.apply(seam+".class"))))return null;
        Set<String> events=new TreeSet<>();for(Set<String> fired:dispatchers.values())events.addAll(fired);
        List<String> outside=net.forbric.kernel.transform.LootTableEventBridgeInjector.outsideDispatchGroup(node,dispatchers.keySet(),m->MixinFit.injectorOf(m)!=null)
                .stream().map(m->m.name).toList();
        return "source dispatches LootTableEvents "+events+" on the loot reload the kernel's loot bridge dispatches them from; its "
                +"callback group is not proved equivalent, so the bridge asks fabric-loot-api's public events once instead"
                +(outside.isEmpty()?"":"; left out with it, outside that group: "+outside);
    }
    private static ClassNode copy(ClassNode node){org.objectweb.asm.ClassWriter writer=new org.objectweb.asm.ClassWriter(0);node.accept(writer);return MixinFit.parse(writer.toByteArray());}
    private static ClassNode parse(byte[] bytes){return bytes==null?null:MixinFit.parse(bytes);}
    private static ClassNode whole(byte[] bytes){if(bytes==null)return null;ClassNode node=new ClassNode();new org.objectweb.asm.ClassReader(bytes).accept(node,0);return node;}
    private static boolean explicitlyKept(String identity){for(String value:System.getProperty("forbric.keepMixins","").split(","))if(value.trim().equals(identity))return true;return false;}
    public static boolean sourceMayBeClaimed(String name){return enabled()&&SOURCES.entrySet().stream().anyMatch(entry->entry.getValue().equals(name.replace('/','.'))&&!explicitlyKept(entry.getKey()));}
    static String reason(String config,String entry){return REASONS.get(config+":"+entry);}
    public static boolean pinInForce(String pin){int colon=pin==null?-1:pin.indexOf(':');return colon>0&&ForbricMixinService.suppressedMixinsFor(pin.substring(0,colon)).contains(pin.substring(colon+1));}
    public static boolean contractSuppressed(String target,String contract){return PINNED_CONTRACTS.stream().anyMatch(row->row.target().equals(target)&&row.contract().equals(contract)&&pinInForce(row.pin()));}
    public static boolean targetSuppressed(String target){return SUPPRESSED_MIXINS.stream().anyMatch(pin->PINNED_CONTRACTS.stream().anyMatch(row->row.pin().equals(pin)&&row.target().equals(target))&&pinInForce(pin));}
    public static boolean protocolSuppressed(String protocol){return REASONS.entrySet().stream().anyMatch(entry->entry.getValue().startsWith(protocol+":")&&pinInForce(entry.getKey()));}
    static void reset(){indexed=false;SUPPRESSED_MIXINS.clear();PINNED_CONTRACTS.clear();REASONS.clear();SOURCES.clear();SupersededMixins.forgetClaims();}
}
