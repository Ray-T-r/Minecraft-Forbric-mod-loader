/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.Map;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Interpreter;
import org.objectweb.asm.tree.analysis.Value;

import net.forbric.kernel.mixin.MixinInstructionFingerprint;
import net.forbric.kernel.util.Caught;

/**
 * Final-defined method contracts, scoped to the actual defining class loader. Raw jar bytes are not a runtime
 * witness: a guest can change a default before it is defined, and a concrete receiver can override that default.
 * This ledger stores only code fingerprints and symbols, never class ASTs. Unknown definitions fail closed.
 */
public final class DefinedMethodContracts {
    /** A body contract derived from bytecode, rather than a table of known owners or methods. */
    public record MethodContract(String owner, String name, String descriptor, String fingerprint) {
        public MethodContract {
            owner = Objects.requireNonNull(owner).replace('/', '.');
            Objects.requireNonNull(name);
            Objects.requireNonNull(descriptor);
            Objects.requireNonNull(fingerprint);
        }
    }

    /**
     * An observing callback another mixin wove into a final-defined method: the handler Mixin merged into the class, as
     * its {@code @MixinMerged} names the mixin, and -- over the handler and every method of the class it reaches -- the
     * fields it writes ({@code owner.name}), the fields it reads ({@code owner.name}), the members it calls
     * ({@code owner.name descriptor}), and the internal names of non-{@code Object} types that escape to external calls,
     * field/array stores, or widening same-class calls/returns. Calls out of the class are listed, not followed.
     */
    public record Observer(String mixin, String handler, Set<String> writes, Set<String> reads, Set<String> calls, Set<String> escapes) {
        public Observer { writes = Set.copyOf(writes); reads = Set.copyOf(reads); calls = Set.copyOf(calls); escapes = Set.copyOf(escapes); }
        public String id() { return mixin + "#" + handler; }
    }

    /**
     * A final-defined method that calls a handler another mixin merged into its class: its fingerprint with the observing
     * callbacks left out, those callbacks in the order it runs them, and every merged handler it calls
     * ({@code mixin#handler}), observing or not.
     */
    public record Woven(String fingerprint, List<Observer> observers, List<String> merged) {
        public Woven { observers = List.copyOf(observers); merged = List.copyOf(merged); }
    }

    private static final String MERGED = "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;";
    private static final String INFO = "org/spongepowered/asm/mixin/injection/callback/CallbackInfo",
            RETURNABLE = "org/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable";
    private static final ReferenceQueue<ClassLoader> COLLECTED = new ReferenceQueue<>();
    private record TransparentShape(int kind,String owner,String name,String descriptor) { }
    private record Observed(Observer observer,boolean overridable) { }
    private record WovenEntry(Woven woven,boolean overridable) { }
    private record Observation(Set<MethodContract> methods,Map<MethodContract,TransparentShape> transparent,Map<String,WovenEntry> woven) { }
    private static final ConcurrentHashMap<LoaderIdentity, ConcurrentHashMap<String, Observation>> LOADERS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Observation> BOOTSTRAP = new ConcurrentHashMap<>();
    private static final ClassValue<ConcurrentHashMap<MethodContract, Optional<Class<?>>>> RESOLUTIONS = new ClassValue<>() {
        @Override protected ConcurrentHashMap<MethodContract, Optional<Class<?>>> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };

    private DefinedMethodContracts() { }

    /** The same instruction/control-flow hash used by the final mixin application evidence. */
    public static String fingerprint(MethodNode method) { return MixinInstructionFingerprint.hash(method); }

    /** Call only after a successful definition, with its exact final bytes and actual defining loader. */
    public static void observe(ClassLoader definingLoader, String binary, byte[] bytes) {
        String owner = Objects.requireNonNull(binary).replace('/', '.');
        ConcurrentHashMap<String, Observation> ledger = ledger(definingLoader, true);
        try {
            ClassNode node = new ClassNode();
            new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            if (!node.name.replace('/', '.').equals(owner)) { ledger.remove(owner); return; }
            Set<MethodContract> contracts = new HashSet<>();
            Map<MethodContract,TransparentShape> transparent=new HashMap<>();
            Map<String,WovenEntry> woven=new HashMap<>();
            Map<String,String> mergedIndex=mergedIndex(node);
            for (MethodNode method : node.methods) {
                if ((method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) continue;
                MethodContract contract=new MethodContract(owner, method.name, method.desc, fingerprint(method));
                contracts.add(contract);TransparentShape shape=transparent(method);if(shape!=null)transparent.put(contract,shape);
                if(!mergedIndex.isEmpty()&&!mergedCalls(mergedIndex,node.name,method).isEmpty()){
                    // Told apart from the exact witness: a body whose callbacks cannot be told stands as it is, alone.
                    try{woven.put(method.name+method.desc,wovenEntry(node,method));}
                    catch(RuntimeException untold){Caught.warn(untold,"[Forbric/MethodContracts] could not tell the observing callbacks woven into %s.%s%s; only its exact body counts as observed",owner,method.name,method.desc);}
                }
            }
            ledger.put(owner, new Observation(Set.copyOf(contracts),Map.copyOf(transparent),Map.copyOf(woven)));
        } catch (RuntimeException malformed) {
            Caught.warn(malformed, "[Forbric/MethodContracts] could not read the defined bytes of %s; none of its "
                    + "method bodies count as observed", owner);
            ledger.remove(owner);
        }
    }

    /** Checks a helper/projection body witness without making a claim about virtual dispatch. */
    public static boolean observed(ClassLoader loader, MethodContract contract) {
        if (contract == null) return false;
        ConcurrentHashMap<String, Observation> ledger = ledger(loader, false);
        if (ledger == null) return false;
        Observation observation = ledger.get(contract.owner());
        return observation != null && observation.methods().contains(contract);
    }

    /**
     * The receiver must dispatch this exact public instance signature to the contract's declaring owner, and that
     * owner's final-defined body must still match. A same-named subclass override or a transformed default fails.
     * Reflection resolution is cached per receiver class; the final body witness is checked fresh on every call.
     */
    public static boolean validates(Object receiver, MethodContract contract) {
        if (receiver == null || contract == null) return false;
        Optional<Class<?>> declaring = RESOLUTIONS.get(receiver.getClass())
                .computeIfAbsent(contract, expected -> resolve(receiver.getClass(), expected));
        return declaring.isPresent() && observed(declaring.get().getClassLoader(), contract);
    }

    /**
     * {@link #validates}, or else: the receiver dispatches the contract to its owner, whose final-defined body is the
     * contract's once the observing callbacks other mixins wove into it are left out ({@link #woven}). Those callbacks
     * then; empty when the body matches as it is; null when neither holds. Whether a callback's handler may touch what the
     * caller relies on is the caller's to judge, from what each {@link Observer} writes and calls.
     */
    public static List<Observer> validatesBeside(Object receiver, MethodContract contract) {
        if (receiver == null || contract == null) return null;
        Optional<Class<?>> declaring = RESOLUTIONS.get(receiver.getClass())
                .computeIfAbsent(contract, expected -> resolve(receiver.getClass(), expected));
        if (declaring.isEmpty()) return null;
        ClassLoader loader = declaring.get().getClassLoader();
        if (observed(loader, contract)) return List.of();
        WovenEntry entry = wovenEntry(loader, contract);
        if (entry == null || entry.overridable() && receiver.getClass() != declaring.get()) return null;
        Woven weave = entry.woven();
        return !weave.observers().isEmpty() && weave.fingerprint().equals(contract.fingerprint())
                ? weave.observers() : null;
    }

    /** The handlers other mixins merged that the receiver's final-defined body of the contract's method calls; empty when none or unknown. */
    public static List<String> mergedCalls(Object receiver, MethodContract contract) {
        if (receiver == null || contract == null) return List.of();
        Optional<Class<?>> declaring = RESOLUTIONS.get(receiver.getClass())
                .computeIfAbsent(contract, expected -> resolve(receiver.getClass(), expected));
        WovenEntry entry = declaring.isEmpty() ? null : wovenEntry(declaring.get().getClassLoader(), contract);
        return entry == null ? List.of() : entry.woven().merged();
    }

    private static WovenEntry wovenEntry(ClassLoader loader, MethodContract contract) {
        Observation observation = observation(loader, contract.owner());
        return observation == null ? null : observation.woven().get(contract.name() + contract.descriptor());
    }

    /**
     * {@code method} of {@code owner} as it was before Mixin wove other mixins' observing callbacks into it: its
     * {@link #fingerprint} with each such callback left out, the callbacks, and every merged handler it calls.
     *
     * <p>An observing callback is what Mixin weaves for an {@code @Inject} that cannot cancel: a straight, stack-balanced
     * run of instructions -- loads of locals (the method's arguments, or locals a handler captures), a copy of the value
     * on top of the stack (a return value it reports), stores into locals that nothing outside such runs touches, and its
     * {@code CallbackInfo}: null, or made with its cancellable flag the constant false, in the run or once into a local
     * only such made ones are stored to -- ending in a call to a void handler Mixin merged into the class
     * ({@code @MixinMerged}) that takes one {@code CallbackInfo}. Left out, the method's stack, the locals it uses and
     * its control flow are what they were, and the handler can neither cancel nor change a value (a non-cancellable
     * {@code CallbackInfo} throws instead). A cancellable callback, a redirect, a {@code @ModifyVariable}, a MixinExtras
     * reference written back, a jump into the run, a callback inside an enclosing {@code tryCatchBlock} (where an exception
     * from the handler would be caught and alter control flow), or a native/abstract handler (or one reaching a same-class
     * native/abstract helper): none is such a run, so each stays in the fingerprint. Nothing is told by a mixin's or a
     * handler's name.
     */
    public static Woven woven(ClassNode owner, MethodNode method) { return wovenEntry(owner, method).woven(); }

    private static WovenEntry wovenEntry(ClassNode owner, MethodNode method) {
        List<String> merged = mergedCalls(mergedIndex(owner), owner.name, method);
        if (merged.isEmpty()) return new WovenEntry(new Woven(fingerprint(method), List.of(), merged), false);
        Map<String,MethodNode> handlers = new HashMap<>();
        Map<MethodNode,Observed> analyzed = new IdentityHashMap<>();
        for (MethodNode candidate : owner.methods) {
            if ((candidate.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                    || merged(candidate) == null || Type.getReturnType(candidate.desc).getSort() != Type.VOID || infos(candidate.desc) != 1) continue;
            Observed observed = observer(owner, candidate);
            if (observed == null) continue;
            handlers.put(candidate.name + candidate.desc, candidate);
            analyzed.put(candidate, observed);
        }
        if (handlers.isEmpty()) return new WovenEntry(new Woven(fingerprint(method), List.of(), merged), false);
        List<AbstractInsnNode> code = new ArrayList<>();
        for (AbstractInsnNode instruction : method.instructions) if (instruction.getOpcode() >= 0) code.add(instruction);
        Set<LabelNode> targets = Collections.newSetFromMap(new IdentityHashMap<>());
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof JumpInsnNode jump) targets.add(jump.label);
            if (instruction instanceof TableSwitchInsnNode table) { targets.add(table.dflt); targets.addAll(table.labels); }
            if (instruction instanceof LookupSwitchInsnNode lookup) { targets.add(lookup.dflt); targets.addAll(lookup.labels); }
        }
        Set<AbstractInsnNode> guarded = Collections.newSetFromMap(new IdentityHashMap<>());
        for (TryCatchBlockNode block : method.tryCatchBlocks) {
            targets.add(block.start); targets.add(block.end); targets.add(block.handler);
            for (AbstractInsnNode instruction = block.start; instruction != null && instruction != block.end; instruction = instruction.getNext())
                if (instruction.getOpcode() >= 0) guarded.add(instruction);
        }
        int parameters = words(method.desc) + ((method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0);
        // A CallbackInfo made once into a local of its own: NEW; DUP; LDC id; ICONST_0; INVOKESPECIAL <init>(String, boolean);
        // ASTORE. Its local holds a made, non-cancellable one wherever it is read, when no other code stores to it.
        Map<Integer,List<int[]>> made = new HashMap<>();
        Set<AbstractInsnNode> preludeStores = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int at = 0; at + 5 < code.size(); at++) {
            int slot = prelude(code, at);
            if (slot >= parameters && !guarded.contains(code.get(at)) && straight(code.get(at), code.get(at + 5), targets)) { made.computeIfAbsent(slot, k -> new ArrayList<>()).add(new int[]{at, at + 5}); preludeStores.add(code.get(at + 5)); }
        }
        for (AbstractInsnNode instruction : code) if (store(instruction) && !preludeStores.contains(instruction)) made.keySet().removeAll(slots(instruction));
        List<int[]> runs = new ArrayList<>();
        for (int end = 0; end < code.size(); end++) {
            if (handler(code.get(end), owner, handlers) == null) continue;
            int start = start(code, end, owner, handlers);
            // The run grows back over a balanced block just before it that stores a local it reads before storing it itself:
            // the CallbackInfo made for it, or the return value it reports, kept in a local of the callback's own.
            while (start > 0) {
                Set<Integer> free = freeReads(code, start, end);
                int prior = free.isEmpty() ? -1 : block(code, start, owner, handlers);
                if (prior < 0) break;
                Set<Integer> stored = new HashSet<>();
                for (AbstractInsnNode instruction : code.subList(prior, start)) if (store(instruction)) stored.addAll(slots(instruction));
                if (Collections.disjoint(stored, free)) break;
                start = prior;
            }
            if (start < 0 || guarded.contains(code.get(end)) || !straight(code.get(start), code.get(end), targets) || !observes(code, start, end, made.keySet(), owner, handlers)) continue;
            int from = start;
            if (runs.stream().anyMatch(run -> run[0] < from && run[1] >= from)) continue;
            runs.removeIf(run -> run[0] >= from);
            runs.add(new int[]{start, end});
        }
        // A local a run or a made CallbackInfo stores is theirs alone: one the method itself touches anywhere else keeps that
        // run (and so the fingerprint) in, which may leave another one's local in use outside them too.
        List<int[]> removed = new ArrayList<>(runs);
        for (List<int[]> preludes : made.values()) removed.addAll(preludes);
        for (boolean changed = true; changed; ) {
            changed = false;
            Set<AbstractInsnNode> inside = inside(code, removed);
            Set<Integer> outside = new HashSet<>();
            for (int p = 0; p < parameters; p++) outside.add(p);
            for (AbstractInsnNode instruction : code) if (!inside.contains(instruction)) outside.addAll(slots(instruction));
            for (var iterator = removed.iterator(); iterator.hasNext(); ) {
                int[] range = iterator.next();
                for (AbstractInsnNode instruction : code.subList(range[0], range[1] + 1))
                    if (store(instruction) && !Collections.disjoint(slots(instruction), outside)) { iterator.remove(); changed = true; break; }
            }
        }
        removed.sort((a, b) -> Integer.compare(a[0], b[0]));
        List<Observer> observers = new ArrayList<>();
        boolean overridable = false;
        for (int[] range : removed)
            for (AbstractInsnNode instruction : code.subList(range[0], range[1] + 1)) {
                MethodNode called = handler(instruction, owner, handlers);
                if (called != null && runs.contains(range)) {
                    Observed observed = analyzed.get(called);
                    if (canOverride(owner, (MethodInsnNode) instruction, called) || observed.overridable()) overridable = true;
                    observers.add(observed.observer());
                }
            }
        if (observers.isEmpty()) return new WovenEntry(new Woven(fingerprint(method), List.of(), merged), false);
        Set<AbstractInsnNode> left = inside(code, removed);
        MethodNode remaining = new MethodNode(method.access, method.name, method.desc, null, null);
        Map<LabelNode,LabelNode> labels = new IdentityHashMap<>();
        for (AbstractInsnNode instruction : method.instructions) if (instruction instanceof LabelNode label) labels.put(label, new LabelNode());
        for (AbstractInsnNode instruction : method.instructions) if (!left.contains(instruction)) remaining.instructions.add(instruction.clone(labels));
        for (TryCatchBlockNode block : method.tryCatchBlocks)
            remaining.tryCatchBlocks.add(new TryCatchBlockNode(labels.get(block.start), labels.get(block.end), labels.get(block.handler), block.type));
        return new WovenEntry(new Woven(fingerprint(remaining), observers, merged), overridable);
    }

    /** The methods Mixin merged into {@code owner}, by name and descriptor, each as {@code mixin#method}. */
    private static Map<String,String> mergedIndex(ClassNode owner) {
        Map<String,String> index = new HashMap<>();
        for (MethodNode method : owner.methods) { String mixin = merged(method); if (mixin != null) index.put(method.name + method.desc, mixin + "#" + method.name); }
        return index;
    }
    /** The methods of {@code index} (merged into {@code owner}) that {@code method} calls, in the order it calls them. */
    private static List<String> mergedCalls(Map<String,String> index, String owner, MethodNode method) {
        List<String> merged = new ArrayList<>();
        for (AbstractInsnNode instruction : method.instructions)
            if (instruction instanceof MethodInsnNode call && call.owner.equals(owner)) { String id = index.get(call.name + call.desc); if (id != null) merged.add(id); }
        return merged;
    }

    /** {@code NEW CallbackInfo; DUP; LDC id; ICONST_0; INVOKESPECIAL <init>(String, boolean); ASTORE slot} at {@code at}: the slot, else -1. */
    private static int prelude(List<AbstractInsnNode> code, int at) {
        if (!(code.get(at) instanceof TypeInsnNode made && made.getOpcode() == Opcodes.NEW && made.desc.equals(INFO)) || code.get(at + 1).getOpcode() != Opcodes.DUP) return -1;
        if (!(code.get(at + 2) instanceof LdcInsnNode id && id.cst instanceof String) || code.get(at + 3).getOpcode() != Opcodes.ICONST_0) return -1;
        if (!(code.get(at + 4) instanceof MethodInsnNode init && infoConstructor(init) && init.owner.equals(INFO))) return -1;
        return code.get(at + 5) instanceof VarInsnNode kept && kept.getOpcode() == Opcodes.ASTORE ? kept.var : -1;
    }

    /**
     * Where the run ending in the handler call {@code code[end]} starts: the nearest instruction before it from which the
     * instructions a callback may hold leave on the stack exactly what the call takes; or a copy of the value below them
     * (a reported return value). -1 when anything else comes first.
     */
    private static int start(List<AbstractInsnNode> code, int end, ClassNode owner, Map<String,MethodNode> handlers) {
        int need = effect(code.get(end), owner, handlers)[0];
        for (int at = end - 1; at >= 0; at--) {
            int[] effect = effect(code.get(at), owner, handlers);
            if (effect == null) return -1;
            int opcode = code.get(at).getOpcode();
            if (effect[1] > need) return opcode == Opcodes.DUP && need == 1 || opcode == Opcodes.DUP2 && need == 2 ? at : -1;
            need += effect[0] - effect[1];
            if (need == 0) return at;
        }
        return -1;
    }

    /**
     * The start of the balanced block of instructions a callback may hold that ends just before {@code end}: one that leaves
     * the stack as it found it, or that begins by copying the value on top of it. -1 when there is none.
     */
    private static int block(List<AbstractInsnNode> code, int end, ClassNode owner, Map<String,MethodNode> handlers) {
        int need = 0;
        for (int at = end - 1; at >= 0; at--) {
            int[] effect = effect(code.get(at), owner, handlers);
            if (effect == null) return -1;
            int opcode = code.get(at).getOpcode();
            if (effect[1] > need) return opcode == Opcodes.DUP && need == 1 || opcode == Opcodes.DUP2 && need == 2 ? at : -1;
            need += effect[0] - effect[1];
            if (need == 0) return at;
        }
        return -1;
    }

    /** The locals {@code code[start..end]} loads before it stores them itself. */
    private static Set<Integer> freeReads(List<AbstractInsnNode> code, int start, int end) {
        Set<Integer> stored = new HashSet<>(), free = new HashSet<>();
        for (AbstractInsnNode instruction : code.subList(start, end + 1)) {
            if (store(instruction)) stored.addAll(slots(instruction));
            else for (int slot : slots(instruction)) if (!stored.contains(slot)) free.add(slot);
        }
        return free;
    }

    /** {words popped, words pushed} by an instruction an observing callback may hold; null for any other. */
    private static int[] effect(AbstractInsnNode instruction, ClassNode owner, Map<String,MethodNode> handlers) {
        switch (instruction.getOpcode()) {
            case Opcodes.ILOAD, Opcodes.FLOAD, Opcodes.ALOAD, Opcodes.ACONST_NULL, Opcodes.ICONST_0: return new int[]{0, 1};
            case Opcodes.LLOAD, Opcodes.DLOAD: return new int[]{0, 2};
            case Opcodes.ISTORE, Opcodes.FSTORE, Opcodes.ASTORE: return new int[]{1, 0};
            case Opcodes.LSTORE, Opcodes.DSTORE: return new int[]{2, 0};
            case Opcodes.DUP: return new int[]{1, 2};
            case Opcodes.DUP2: return new int[]{2, 4};
            default: break;
        }
        if (instruction instanceof LdcInsnNode constant && constant.cst instanceof String) return new int[]{0, 1};
        if (instruction instanceof TypeInsnNode type && type.getOpcode() == Opcodes.NEW && info(type.desc)) return new int[]{0, 1};
        if (instruction instanceof MethodInsnNode call && infoConstructor(call)) return new int[]{1 + words(call.desc), 0};
        if (instruction instanceof MethodInsnNode call && handler(call, owner, handlers) != null)
            return new int[]{words(call.desc) + (call.getOpcode() == Opcodes.INVOKESTATIC ? 0 : 1), 0};
        return null;
    }

    /**
     * Whether every handler {@code code[start..end]} calls is handed a CallbackInfo that is null, made in the run with the
     * constant false as its cancellable flag, or read from a local only such made ones are stored to -- told by following
     * each value through the run's stack and the locals it stores.
     */
    private static boolean observes(List<AbstractInsnNode> code, int start, int end, Set<Integer> madeSlots, ClassNode owner, Map<String,MethodNode> handlers) {
        Object host = new Object(), none = new Object(), zero = new Object(), text = new Object(), kept = new Object();
        Deque<Object> stack = new ArrayDeque<>();
        Map<Integer,Object> locals = new HashMap<>();
        Map<Object,Boolean> made = new IdentityHashMap<>();
        made.put(kept, true);
        for (AbstractInsnNode instruction : code.subList(start, end + 1)) {
            int opcode = instruction.getOpcode();
            switch (opcode) {
                case Opcodes.ILOAD, Opcodes.FLOAD, Opcodes.ALOAD -> {
                    int slot = ((VarInsnNode) instruction).var;
                    stack.push(locals.containsKey(slot) ? locals.get(slot) : madeSlots.contains(slot) ? kept : host);
                }
                case Opcodes.LLOAD, Opcodes.DLOAD -> { stack.push(host); stack.push(host); }
                case Opcodes.ISTORE, Opcodes.FSTORE, Opcodes.ASTORE -> locals.put(((VarInsnNode) instruction).var, pop(stack, host));
                case Opcodes.LSTORE, Opcodes.DSTORE -> { pop(stack, host); pop(stack, host); locals.put(((VarInsnNode) instruction).var, host); locals.put(((VarInsnNode) instruction).var + 1, host); }
                case Opcodes.ACONST_NULL -> stack.push(none);
                case Opcodes.ICONST_0 -> stack.push(zero);
                case Opcodes.DUP -> { Object value = pop(stack, host); stack.push(value); stack.push(value); }
                case Opcodes.DUP2 -> { Object a = pop(stack, host), b = pop(stack, host); stack.push(b); stack.push(a); stack.push(b); stack.push(a); }
                case Opcodes.LDC -> stack.push(text);
                case Opcodes.NEW -> { Object fresh = new Object(); made.put(fresh, false); stack.push(fresh); }
                default -> {
                    if (!(instruction instanceof MethodInsnNode call)) return false;
                    Type[] arguments = Type.getArgumentTypes(call.desc);
                    List<Object> values = new ArrayList<>();
                    for (int k = arguments.length - 1; k >= 0; k--) { Object value = pop(stack, host); if (arguments[k].getSize() == 2) pop(stack, host); values.addFirst(value); }
                    if (infoConstructor(call)) {
                        Object fresh = pop(stack, host);
                        if (!Boolean.FALSE.equals(made.get(fresh)) || values.get(0) != text || values.get(1) != zero) return false;
                        made.put(fresh, true);
                    } else {
                        if (handler(call, owner, handlers) == null) return false;
                        if (opcode != Opcodes.INVOKESTATIC) pop(stack, host);
                        for (int k = 0; k < arguments.length; k++)
                            if (arguments[k].getSort() == Type.OBJECT && info(arguments[k].getInternalName()) && values.get(k) != none && !Boolean.TRUE.equals(made.get(values.get(k)))) return false;
                    }
                }
            }
        }
        return true;
    }

    /** The handler {@code instruction} calls when it calls one of {@code handlers} on its own class, the way its staticness allows. */
    private static MethodNode handler(AbstractInsnNode instruction, ClassNode owner, Map<String,MethodNode> handlers) {
        if (!(instruction instanceof MethodInsnNode call) || !call.owner.equals(owner.name)) return null;
        MethodNode handler = handlers.get(call.name + call.desc);
        if (handler == null) return null;
        return ((handler.access & Opcodes.ACC_STATIC) != 0) == (call.getOpcode() == Opcodes.INVOKESTATIC) ? handler : null;
    }

    /** Whether a call on {@code owner} can dispatch to a subclass override whose body this class's observation never saw. */
    private static boolean canOverride(ClassNode owner, int opcode, MethodNode target) {
        if ((owner.access & Opcodes.ACC_FINAL) != 0) return false;
        if (opcode != Opcodes.INVOKEVIRTUAL && opcode != Opcodes.INVOKEINTERFACE) return false;
        return target == null || (target.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL | Opcodes.ACC_STATIC)) == 0;
    }
    private static boolean canOverride(ClassNode owner, MethodInsnNode call, MethodNode target) { return canOverride(owner, call.getOpcode(), target); }

    /**
     * What {@code handler}, and every method of its class it reaches, writes, reads, calls, and lets escape. Returns null
     * (fail-closed) when {@code handler} or any reachable same-class method is {@code abstract}/{@code native} or cannot
     * be analyzed.
     */
    private static Observed observer(ClassNode owner, MethodNode handler) {
        Set<String> writes = new HashSet<>(), reads = new HashSet<>(), calls = new HashSet<>(), escapes = new HashSet<>();
        Deque<MethodNode> pending = new ArrayDeque<>(List.of(handler));
        Set<MethodNode> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        boolean overridable = false;
        while (!pending.isEmpty()) {
            MethodNode body = pending.pop();
            if (!seen.add(body)) continue;
            if ((body.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) return null;
            for (AbstractInsnNode instruction : body.instructions) {
                if (instruction instanceof FieldInsnNode field) {
                    int op = field.getOpcode();
                    if (op == Opcodes.PUTFIELD || op == Opcodes.PUTSTATIC) writes.add(field.owner + "." + field.name);
                    else if (op == Opcodes.GETFIELD || op == Opcodes.GETSTATIC) reads.add(field.owner + "." + field.name);
                } else if (instruction instanceof MethodInsnNode call) {
                    calls.add(call.owner + "." + call.name + call.desc);
                    if (call.owner.equals(owner.name)) {
                        MethodNode reached = find(owner, call.name, call.desc);
                        if (canOverride(owner, call, reached)) overridable = true;
                        if (reached != null) pending.add(reached);
                        else if (owner.superName != null) calls.add(owner.superName + "." + call.name + call.desc);
                    }
                } else if (instruction instanceof InvokeDynamicInsnNode dynamic) {
                    for (Object argument : dynamic.bsmArgs) if (argument instanceof Handle handle) {
                        int tag = handle.getTag();
                        if (tag == Opcodes.H_PUTFIELD || tag == Opcodes.H_PUTSTATIC) writes.add(handle.getOwner() + "." + handle.getName());
                        else if (tag == Opcodes.H_GETFIELD || tag == Opcodes.H_GETSTATIC) reads.add(handle.getOwner() + "." + handle.getName());
                        else {
                            calls.add(handle.getOwner() + "." + handle.getName() + handle.getDesc());
                            if (handle.getOwner().equals(owner.name)) {
                                MethodNode reached = find(owner, handle.getName(), handle.getDesc());
                                if (tag == Opcodes.H_INVOKEVIRTUAL || tag == Opcodes.H_INVOKEINTERFACE) {
                                    if (canOverride(owner, Opcodes.INVOKEVIRTUAL, reached)) overridable = true;
                                }
                                if (reached != null) pending.add(reached);
                                else if (owner.superName != null) calls.add(owner.superName + "." + handle.getName() + handle.getDesc());
                            }
                        }
                    }
                }
            }
            if (!collectEscapes(owner, body, escapes)) return null;
        }
        return new Observed(new Observer(merged(handler), handler.name, writes, reads, calls, escapes), overridable);
    }

    /** Tracks non-{@code Object} types that escape {@code body} to external calls, field/array stores, or widening same-class edges. */
    private static boolean collectEscapes(ClassNode owner, MethodNode body, Set<String> escapes) {
        Analyzer<TypeSet> analyzer = new Analyzer<>(new EscapeInterpreter(owner, escapes));
        int neededLocals = words(body.desc) + ((body.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0);
        try {
            if (body.maxLocals < neededLocals || body.maxStack == 0) {
                int oldLocals = body.maxLocals, oldStack = body.maxStack;
                try { analyzer.analyzeAndComputeMaxs(owner.name, body); }
                finally { body.maxLocals = oldLocals; body.maxStack = oldStack; }
            } else {
                analyzer.analyze(owner.name, body);
            }
            return true;
        } catch (AnalyzerException | RuntimeException unreadable) {
            Caught.warn(unreadable, "[Forbric/MethodContracts] could not analyze observer body %s.%s%s; it will not count as an observer", owner.name, body.name, body.desc);
            return false;
        }
    }

    /** Finite-height join-semilattice of internal reference types a stack/local slot may hold, with zero classloading. */
    private record TypeSet(int size, boolean conflict, Set<String> types) implements Value {
        static final TypeSet ONE = new TypeSet(1, false, Set.of()), TWO = new TypeSet(2, false, Set.of());
        @Override public int getSize() { return size; }
        static TypeSet of(Type type) {
            if (type == null || type.getSort() == Type.VOID) return null;
            if (type.getSize() == 2) return TWO;
            Type base = type.getSort() == Type.ARRAY ? type.getElementType() : type;
            if (base.getSort() != Type.OBJECT) return ONE;
            String name = base.getInternalName();
            return "java/lang/Object".equals(name) ? ONE : new TypeSet(1, false, Set.of(name));
        }
        TypeSet merge(TypeSet other) {
            if (this.equals(other)) return this;
            boolean nextConflict = conflict || other.conflict || size != other.size;
            Set<String> both = types.isEmpty() ? other.types : other.types.isEmpty() ? types : union(types, other.types);
            return new TypeSet(nextConflict ? 1 : size, nextConflict, both);
        }
        private static Set<String> union(Set<String> a, Set<String> b) {
            if (a.containsAll(b)) return a;
            if (b.containsAll(a)) return b;
            Set<String> merged = new HashSet<>(a); merged.addAll(b);
            return Set.copyOf(merged);
        }
    }

    private static final class EscapeInterpreter extends Interpreter<TypeSet> {
        private final ClassNode owner;
        private final Set<String> escapes;
        EscapeInterpreter(ClassNode owner, Set<String> escapes) { super(Opcodes.ASM9); this.owner = owner; this.escapes = escapes; }
        @Override public TypeSet newValue(Type type) { return type == null ? TypeSet.ONE : TypeSet.of(type); }
        @Override public TypeSet newOperation(AbstractInsnNode insn) {
            return switch (insn.getOpcode()) {
                case Opcodes.LCONST_0, Opcodes.LCONST_1, Opcodes.DCONST_0, Opcodes.DCONST_1 -> TypeSet.TWO;
                case Opcodes.LDC -> {
                    Object cst = ((LdcInsnNode) insn).cst;
                    if (cst instanceof Long || cst instanceof Double) yield TypeSet.TWO;
                    if (cst instanceof ConstantDynamic cd) yield TypeSet.of(Type.getType(cd.getDescriptor()));
                    yield TypeSet.ONE;
                }
                case Opcodes.GETSTATIC -> TypeSet.of(Type.getType(((FieldInsnNode) insn).desc));
                case Opcodes.NEW -> TypeSet.of(Type.getObjectType(((TypeInsnNode) insn).desc));
                default -> TypeSet.ONE;
            };
        }
        @Override public TypeSet copyOperation(AbstractInsnNode insn, TypeSet value) { return value; }
        @Override public TypeSet unaryOperation(AbstractInsnNode insn, TypeSet value) {
            return switch (insn.getOpcode()) {
                case Opcodes.LNEG, Opcodes.DNEG, Opcodes.I2L, Opcodes.I2D, Opcodes.F2L, Opcodes.F2D, Opcodes.L2D, Opcodes.D2L -> TypeSet.TWO;
                case Opcodes.INEG, Opcodes.FNEG, Opcodes.IINC, Opcodes.I2F, Opcodes.L2I, Opcodes.L2F, Opcodes.F2I, Opcodes.D2I, Opcodes.D2F,
                     Opcodes.I2B, Opcodes.I2C, Opcodes.I2S, Opcodes.NEWARRAY, Opcodes.ARRAYLENGTH, Opcodes.INSTANCEOF -> TypeSet.ONE;
                case Opcodes.GETFIELD -> TypeSet.of(Type.getType(((FieldInsnNode) insn).desc));
                case Opcodes.ANEWARRAY -> TypeSet.of(Type.getObjectType(((TypeInsnNode) insn).desc));
                case Opcodes.CHECKCAST -> value.merge(TypeSet.of(Type.getObjectType(((TypeInsnNode) insn).desc)));
                case Opcodes.PUTSTATIC -> { escapes.addAll(value.types()); yield null; }
                default -> null;
            };
        }
        @Override public TypeSet binaryOperation(AbstractInsnNode insn, TypeSet v1, TypeSet v2) {
            return switch (insn.getOpcode()) {
                case Opcodes.LALOAD, Opcodes.DALOAD, Opcodes.LADD, Opcodes.LSUB, Opcodes.LMUL, Opcodes.LDIV, Opcodes.LREM,
                     Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR, Opcodes.LAND, Opcodes.LOR, Opcodes.LXOR,
                     Opcodes.DADD, Opcodes.DSUB, Opcodes.DMUL, Opcodes.DDIV, Opcodes.DREM -> TypeSet.TWO;
                case Opcodes.AALOAD -> v1;
                case Opcodes.PUTFIELD -> { escapes.addAll(v2.types()); yield null; }
                case Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT, Opcodes.IF_ICMPGE, Opcodes.IF_ICMPGT,
                     Opcodes.IF_ICMPLE, Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE -> null;
                default -> TypeSet.ONE;
            };
        }
        @Override public TypeSet ternaryOperation(AbstractInsnNode insn, TypeSet v1, TypeSet v2, TypeSet v3) {
            if (insn.getOpcode() == Opcodes.AASTORE) escapes.addAll(v3.types());
            return null;
        }
        @Override public TypeSet naryOperation(AbstractInsnNode insn, List<? extends TypeSet> values) {
            if (insn instanceof MultiANewArrayInsnNode multi) return TypeSet.of(Type.getType(multi.desc));
            if (insn instanceof MethodInsnNode call) {
                boolean internal = call.owner.equals(owner.name) && find(owner, call.name, call.desc) != null;
                if (!internal) {
                    for (TypeSet v : values) escapes.addAll(v.types());
                } else {
                    recordWidened(values, call.getOpcode() != Opcodes.INVOKESTATIC, owner.name, Type.getArgumentTypes(call.desc));
                }
                return TypeSet.of(Type.getReturnType(call.desc));
            }
            if (insn instanceof InvokeDynamicInsnNode dyn) {
                Handle localTarget = localLambdaTarget(owner, dyn);
                if (localTarget == null) {
                    for (TypeSet v : values) escapes.addAll(v.types());
                } else {
                    recordWidened(values, localTarget.getTag() != Opcodes.H_INVOKESTATIC, owner.name, Type.getArgumentTypes(localTarget.getDesc()));
                }
                return TypeSet.of(Type.getReturnType(dyn.desc));
            }
            return TypeSet.ONE;
        }
        @Override public void returnOperation(AbstractInsnNode insn, TypeSet value, TypeSet expected) {
            if (insn.getOpcode() == Opcodes.ARETURN && expected != null)
                for (String t : value.types()) if (!expected.types().contains(t)) escapes.add(t);
        }
        @Override public TypeSet merge(TypeSet v1, TypeSet v2) { return v1.merge(v2); }
        private void recordWidened(List<? extends TypeSet> values, boolean hasReceiver, String receiverType, Type[] args) {
            int offset = hasReceiver ? 1 : 0;
            if (hasReceiver && !values.isEmpty())
                for (String t : values.get(0).types()) if (!t.equals(receiverType)) escapes.add(t);
            for (int k = 0; k + offset < values.size() && k < args.length; k++) {
                TypeSet expected = TypeSet.of(args[k]);
                Set<String> expectedTypes = expected == null ? Set.of() : expected.types();
                for (String t : values.get(k + offset).types()) if (!expectedTypes.contains(t)) escapes.add(t);
            }
        }
        private static Handle localLambdaTarget(ClassNode owner, InvokeDynamicInsnNode dyn) {
            if (!"java/lang/invoke/LambdaMetafactory".equals(dyn.bsm.getOwner())) return null;
            Handle target = null;
            for (Object arg : dyn.bsmArgs) if (arg instanceof Handle h) {
                int tag = h.getTag();
                if (tag != Opcodes.H_INVOKEVIRTUAL && tag != Opcodes.H_INVOKESTATIC && tag != Opcodes.H_INVOKESPECIAL && tag != Opcodes.H_INVOKEINTERFACE) return null;
                if (!h.getOwner().equals(owner.name) || find(owner, h.getName(), h.getDesc()) == null) return null;
                if (target != null) return null;
                target = h;
            }
            return target;
        }
    }

    private static Set<AbstractInsnNode> inside(List<AbstractInsnNode> code, List<int[]> ranges) {
        Set<AbstractInsnNode> inside = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int[] range : ranges) inside.addAll(code.subList(range[0], range[1] + 1));
        return inside;
    }
    private static Object pop(Deque<Object> stack, Object below) { return stack.isEmpty() ? below : stack.pop(); }
    /** Whether no jump, switch or exception range reaches strictly inside {@code first..last}: control enters only at its start. */
    private static boolean straight(AbstractInsnNode first, AbstractInsnNode last, Set<LabelNode> targets) {
        for (AbstractInsnNode instruction = first.getNext(); instruction != null && instruction != last; instruction = instruction.getNext())
            if (instruction instanceof LabelNode label && targets.contains(label)) return false;
        return true;
    }
    private static boolean store(AbstractInsnNode instruction) {
        return instruction.getOpcode() >= Opcodes.ISTORE && instruction.getOpcode() <= Opcodes.ASTORE || instruction instanceof IincInsnNode;
    }
    /** The local slots an instruction loads, stores or increments; both halves of a wide one. */
    private static Set<Integer> slots(AbstractInsnNode instruction) {
        if (instruction instanceof IincInsnNode increment) return Set.of(increment.var);
        if (!(instruction instanceof VarInsnNode variable) || variable.getOpcode() == Opcodes.RET) return Set.of();
        int opcode = variable.getOpcode();
        boolean wide = opcode == Opcodes.LLOAD || opcode == Opcodes.DLOAD || opcode == Opcodes.LSTORE || opcode == Opcodes.DSTORE;
        return wide ? Set.of(variable.var, variable.var + 1) : Set.of(variable.var);
    }
    /** {@code CallbackInfo.<init>} or {@code CallbackInfoReturnable.<init>}: an id, the cancellable flag, and at most the value returned. */
    private static boolean infoConstructor(MethodInsnNode call) {
        if (call.getOpcode() != Opcodes.INVOKESPECIAL || !call.name.equals("<init>") || !info(call.owner)) return false;
        Type[] arguments = Type.getArgumentTypes(call.desc);
        return arguments.length >= 2 && arguments.length <= (call.owner.equals(RETURNABLE) ? 3 : 2)
                && arguments[0].getDescriptor().equals("Ljava/lang/String;") && arguments[1].getSort() == Type.BOOLEAN;
    }
    private static boolean info(String internalName) { return INFO.equals(internalName) || RETURNABLE.equals(internalName); }
    private static int infos(String descriptor) {
        int count = 0;
        for (Type argument : Type.getArgumentTypes(descriptor)) if (argument.getSort() == Type.OBJECT && info(argument.getInternalName())) count++;
        return count;
    }
    private static int words(String descriptor) { return (Type.getArgumentsAndReturnSizes(descriptor) >> 2) - 1; }
    private static MethodNode find(ClassNode owner, String name, String descriptor) {
        for (MethodNode method : owner.methods) if (method.name.equals(name) && method.desc.equals(descriptor)) return method;
        return null;
    }
    /** The mixin {@code @MixinMerged} says {@code method} was merged from, or null. */
    private static String merged(MethodNode method) {
        List<AnnotationNode> annotations = new ArrayList<>();
        if (method.visibleAnnotations != null) annotations.addAll(method.visibleAnnotations);
        if (method.invisibleAnnotations != null) annotations.addAll(method.invisibleAnnotations);
        for (AnnotationNode annotation : annotations)
            if (annotation.desc.equals(MERGED)) {
                if (annotation.values != null)
                    for (int k = 0; k + 1 < annotation.values.size(); k += 2)
                        if ("mixin".equals(annotation.values.get(k)) && annotation.values.get(k + 1) instanceof String mixin) return mixin;
                return "?";
            }
        return null;
    }

    /** Opt-in for a pure interface-default forwarder, or a return-this identity with covariant bridges.
     * Every actual dispatch body is checked in its defining loader. The ordinary contract remains owner-strict. */
    public static boolean validatesTransparentDispatch(Object receiver,MethodContract contract){
        if(receiver==null||contract==null)return false;
        try{
            Class<?> expected=Class.forName(contract.owner(),false,receiver.getClass().getClassLoader());
            if(!expected.isInstance(receiver)||!observed(expected.getClassLoader(),contract))return false;
            Method sourceMethod=declared(expected,contract.name(),contract.descriptor());if(!publicInstance(sourceMethod))return false;
            TransparentShape source=shape(expected.getClassLoader(),contract);if(source==null)return false;
            Method actual=dispatch(receiver.getClass(),contract.name(),contract.descriptor());if(actual==null)return false;
            if(source.kind()==1){
                MethodContract witness=new MethodContract(actual.getDeclaringClass().getName(),actual.getName(),Type.getMethodDescriptor(actual),contract.fingerprint());
                if(!source.equals(shape(actual.getDeclaringClass().getClassLoader(),witness))||!observed(actual.getDeclaringClass().getClassLoader(),witness))return false;
                // Identical symbolic owners can denote different interfaces in different defining loaders.
                // Resolve both constant-pool targets in their callers' loaders and witness the actual default.
                Class<?> before=Class.forName(source.owner().replace('/','.'),false,expected.getClassLoader()),after=Class.forName(source.owner().replace('/','.'),false,actual.getDeclaringClass().getClassLoader());
                if(before!=after||!before.isInterface()||!before.isAssignableFrom(expected)||!after.isAssignableFrom(actual.getDeclaringClass()))return false;
                Method target=symbolic(before,source.name(),source.descriptor());
                return publicInstance(target)&&target.isDefault()&&observedMethod(target);
            }
            return source.kind()==2&&identity(receiver,actual,new HashSet<>());
        }catch(RuntimeException|ReflectiveOperationException|LinkageError unknown){
            Caught.warn(unknown,"[Forbric/MethodContracts] could not check the transparent dispatch of %s on %s; it counts "
                    +"as unproven",contract,receiver.getClass().getName());
            return false;
        }
    }

    /** Opt-in only: an actual pure invokespecial interface-default forwarder may delegate to this exact
     * final observed default, whose own body can contain branches. Concrete overrides remain rejected. */
    public static boolean validatesDefaultDispatch(Object receiver,MethodContract expected){
        if(receiver==null||expected==null)return false;try{
            Class<?>source=Class.forName(expected.owner(),false,receiver.getClass().getClassLoader());if(!source.isInterface()||!source.isInstance(receiver)||!observed(source.getClassLoader(),expected))return false;Method original=declared(source,expected.name(),expected.descriptor());if(!publicInstance(original)||!original.isDefault())return false;Method actual=dispatch(receiver.getClass(),expected.name(),expected.descriptor());if(!publicInstance(actual))return false;if(actual.getDeclaringClass()==source)return true;
            Observation finalDefinition=observation(actual.getDeclaringClass().getClassLoader(),actual.getDeclaringClass().getName());if(finalDefinition==null)return false;TransparentShape forwarding=null;for(var entry:finalDefinition.transparent().entrySet()){var witness=entry.getKey();if(witness.name().equals(actual.getName())&&witness.descriptor().equals(Type.getMethodDescriptor(actual))&&observed(actual.getDeclaringClass().getClassLoader(),witness)){if(forwarding!=null)return false;forwarding=entry.getValue();}}
            if(forwarding==null||forwarding.kind()!=1||!forwarding.name().equals(expected.name())||!forwarding.descriptor().equals(expected.descriptor()))return false;Class<?>symbolicOwner=Class.forName(forwarding.owner().replace('/','.'),false,actual.getDeclaringClass().getClassLoader());if(!symbolicOwner.isInterface()||!symbolicOwner.isAssignableFrom(actual.getDeclaringClass()))return false;Method callee=symbolic(symbolicOwner,forwarding.name(),forwarding.descriptor());return publicInstance(callee)&&callee.isDefault()&&callee.getDeclaringClass()==source&&Type.getMethodDescriptor(callee).equals(expected.descriptor())&&observed(source.getClassLoader(),expected);
        }catch(RuntimeException|ReflectiveOperationException|LinkageError unavailable){
            Caught.warn(unavailable,"[Forbric/MethodContracts] could not check the default dispatch of %s on %s; it counts "
                    +"as unproven",expected,receiver.getClass().getName());
            return false;
        }
    }

    private static boolean identity(Object receiver,Method method,Set<String> active)throws ReflectiveOperationException{
        String descriptor=Type.getMethodDescriptor(method),key=method.getDeclaringClass().getName()+"#"+method.getName()+descriptor;
        if(!active.add(key)||method.getParameterCount()!=0||!method.getReturnType().isInstance(receiver))return false;
        Observation observation=observation(method.getDeclaringClass().getClassLoader(),method.getDeclaringClass().getName());if(observation==null)return false;
        for(var entry:observation.transparent().entrySet()){
            MethodContract witness=entry.getKey();if(!witness.name().equals(method.getName())||!witness.descriptor().equals(descriptor)||!observed(method.getDeclaringClass().getClassLoader(),witness))continue;
            TransparentShape shape=entry.getValue();if(shape.kind()==2)return true;if(shape.kind()!=3)return false;
            Class<?> calleeOwner=Class.forName(shape.owner().replace('/','.'),false,method.getDeclaringClass().getClassLoader());
            if(!calleeOwner.isInstance(receiver))return false;
            // invokevirtual/interface resolves its symbolic member first. A private same-named member is
            // nonvirtual even when a subclass exposes an identical public signature.
            Method resolved=symbolic(calleeOwner,shape.name(),shape.descriptor());if(resolved==null||!Modifier.isPublic(resolved.getModifiers())||Modifier.isStatic(resolved.getModifiers()))return false;
            Method callee=dispatch(receiver.getClass(),shape.name(),shape.descriptor());
            return callee!=null&&resolved.getReturnType()==callee.getReturnType()&&java.util.Arrays.equals(resolved.getParameterTypes(),callee.getParameterTypes())&&method.getReturnType().isAssignableFrom(callee.getReturnType())&&method.getReturnType()!=callee.getReturnType()&&identity(receiver,callee,active);
        }return false;
    }

    private static Method dispatch(Class<?> receiver,String name,String descriptor){
        Method found=null;for(Method method:receiver.getMethods()){
            if(!method.getName().equals(name)||!Type.getMethodDescriptor(method).equals(descriptor)||Modifier.isStatic(method.getModifiers())||Modifier.isAbstract(method.getModifiers())||Modifier.isNative(method.getModifiers())||Modifier.isSynchronized(method.getModifiers()))continue;
            if(found!=null)return null;found=method;
        }return found;
    }
    private static Method declared(Class<?> owner,String name,String descriptor){Method found=null;for(Method method:owner.getDeclaredMethods())if(method.getName().equals(name)&&Type.getMethodDescriptor(method).equals(descriptor)){if(found!=null)return null;found=method;}return found;}
    private static boolean publicInstance(Method method){return method!=null&&Modifier.isPublic(method.getModifiers())&&!Modifier.isStatic(method.getModifiers())&&!Modifier.isAbstract(method.getModifiers())&&!Modifier.isNative(method.getModifiers())&&!Modifier.isSynchronized(method.getModifiers());}
    private static Method symbolic(Class<?> owner,String name,String descriptor){for(Class<?> type=owner;type!=null;type=type.getSuperclass()){Method found=declared(type,name,descriptor);if(found!=null)return found;}return dispatch(owner,name,descriptor);}
    private static boolean observedMethod(Method method){Observation observation=observation(method.getDeclaringClass().getClassLoader(),method.getDeclaringClass().getName());return observation!=null&&observation.methods().stream().anyMatch(c->c.name().equals(method.getName())&&c.descriptor().equals(Type.getMethodDescriptor(method)));}
    private static TransparentShape shape(ClassLoader loader,MethodContract contract){Observation observation=observation(loader,contract.owner());return observation==null?null:observation.transparent().get(contract);}
    private static Observation observation(ClassLoader loader,String owner){var ledger=ledger(loader,false);return ledger==null?null:ledger.get(owner);}
    private static TransparentShape transparent(MethodNode method){
        if((method.access&Opcodes.ACC_PUBLIC)==0||(method.access&(Opcodes.ACC_STATIC|Opcodes.ACC_SYNCHRONIZED|Opcodes.ACC_NATIVE|Opcodes.ACC_ABSTRACT))!=0||!method.tryCatchBlocks.isEmpty())return null;
        List<AbstractInsnNode> code=new java.util.ArrayList<>();for(var instruction:method.instructions)if(instruction.getOpcode()>=0)code.add(instruction);
        Type[] arguments=Type.getArgumentTypes(method.desc);Type result=Type.getReturnType(method.desc);
        if(code.isEmpty()||!(code.getFirst()instanceof VarInsnNode self)||self.getOpcode()!=Opcodes.ALOAD||self.var!=0)return null;
        if(arguments.length==0&&(result.getSort()==Type.OBJECT||result.getSort()==Type.ARRAY)){
            if(code.size()==2&&code.getLast().getOpcode()==Opcodes.ARETURN)return new TransparentShape(2,"","","");
            if(code.size()==3&&code.get(1)instanceof org.objectweb.asm.tree.TypeInsnNode cast&&cast.getOpcode()==Opcodes.CHECKCAST&&result.getSort()==Type.OBJECT&&cast.desc.equals(result.getInternalName())&&code.getLast().getOpcode()==Opcodes.ARETURN)return new TransparentShape(2,"","","");
            if(code.size()==3&&code.get(1)instanceof MethodInsnNode call&&(call.getOpcode()==Opcodes.INVOKEVIRTUAL||call.getOpcode()==Opcodes.INVOKEINTERFACE)&&call.name.equals(method.name)&&Type.getArgumentTypes(call.desc).length==0&&(Type.getReturnType(call.desc).getSort()==Type.OBJECT||Type.getReturnType(call.desc).getSort()==Type.ARRAY)&&code.getLast().getOpcode()==Opcodes.ARETURN)return new TransparentShape(3,call.owner,call.name,call.desc);
        }
        if(code.size()!=arguments.length+3||!(code.get(code.size()-2)instanceof MethodInsnNode call)||call.getOpcode()!=Opcodes.INVOKESPECIAL||!call.itf||!call.name.equals(method.name)||!call.desc.equals(method.desc)||code.getLast().getOpcode()!=result.getOpcode(Opcodes.IRETURN))return null;
        int slot=1;for(int i=0;i<arguments.length;i++){if(!(code.get(i+1)instanceof VarInsnNode load)||load.var!=slot||load.getOpcode()!=arguments[i].getOpcode(Opcodes.ILOAD))return null;slot+=arguments[i].getSize();}
        return new TransparentShape(1,call.owner,call.name,call.desc);
    }

    private static Optional<Class<?>> resolve(Class<?> receiver, MethodContract contract) {
        try {
            Method found = null;
            for (Method method : receiver.getMethods()) {
                if (!method.getName().equals(contract.name()) || Modifier.isStatic(method.getModifiers())
                        || Modifier.isAbstract(method.getModifiers())
                        || !Type.getMethodDescriptor(method).equals(contract.descriptor())) continue;
                if (found != null) return Optional.empty();
                found = method;
            }
            return found != null && found.getDeclaringClass().getName().equals(contract.owner())
                    ? Optional.of(found.getDeclaringClass()) : Optional.empty();
        } catch (RuntimeException | LinkageError unavailable) {
            Caught.warn(unavailable, "[Forbric/MethodContracts] could not list the methods of %s to find %s; it counts "
                    + "as unproven", receiver.getName(), contract);
            return Optional.empty();
        }
    }

    /** Tests may replace an observation to verify that stale witnesses do not survive a mutation. */
    public static void resetForTests() {
        LOADERS.clear(); BOOTSTRAP.clear();
        while (COLLECTED.poll() != null) { /* discard collected loader keys */ }
    }

    private static ConcurrentHashMap<String, Observation> ledger(ClassLoader loader, boolean create) {
        LoaderIdentity expired;
        while ((expired = (LoaderIdentity) COLLECTED.poll()) != null) LOADERS.remove(expired);
        if (loader == null) return BOOTSTRAP;
        LoaderIdentity lookup = new LoaderIdentity(loader, null);
        ConcurrentHashMap<String, Observation> found = LOADERS.get(lookup);
        if (found != null || !create) return found;
        ConcurrentHashMap<String, Observation> made = new ConcurrentHashMap<>();
        ConcurrentHashMap<String, Observation> existing = LOADERS.putIfAbsent(new LoaderIdentity(loader, COLLECTED), made);
        return existing == null ? made : existing;
    }

    /** A class loader's equals/hashCode override cannot make another loader's definition look like this one's. */
    private static final class LoaderIdentity extends WeakReference<ClassLoader> {
        private final int hash;
        LoaderIdentity(ClassLoader loader, ReferenceQueue<ClassLoader> queue) {
            super(loader, queue); hash = System.identityHashCode(loader);
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            if (this == other) return true;
            return other instanceof LoaderIdentity identity && get() != null && get() == identity.get();
        }
    }
}
