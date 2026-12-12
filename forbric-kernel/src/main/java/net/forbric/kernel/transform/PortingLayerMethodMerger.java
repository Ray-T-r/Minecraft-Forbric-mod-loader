/*
 * Copyright 2026 The Forbric Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.forbric.kernel.transform;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.BasicVerifier;

import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;
import net.forbric.kernel.util.ForbricSwitches;

/**
 * Structurally grafts extra helper methods shipped by a Fabric porting-layer copy of a {@code net.neoforged.*} class
 * onto the carrier's winning class when every self-class member reference resolves with matching descriptor and
 * static-ness and the grafted method passes ASM's {@link BasicVerifier}.
 *
 * <p>When a grafted method mutates a static {@code java.util.Map} field of the carrier class, this also keeps that
 * field's outer and inner maps mutable and merges pre-existing entries across subsequent re-assignments so entries
 * registered either before or after the carrier's own initialization survive.
 *
 * <p>{@code -Dforbric.portingLayerMethodMerge=off} disables grafting.
 */
public final class PortingLayerMethodMerger implements ClassTransformer {
	public static final String PROPERTY = "forbric.portingLayerMethodMerge";
	public static final String CTORS_PROPERTY = "forbric.portingLayerMethodMerge.ctors";
	private static final String MERGE_HELPER = "forbric$mergeExistingMap";
	private static final String MERGE_HELPER_DESC = "(Ljava/util/Map;Ljava/util/Map;)Ljava/util/Map;";
	private static final Set<String> MAP_MUTATORS = Set.of("put", "putAll", "computeIfAbsent", "compute", "merge");

	private final Map<String, List<byte[]>> candidates;
	private final Function<String, byte[]> classBytes;

	public PortingLayerMethodMerger(Map<String, List<byte[]>> candidates) {
		this(candidates, null);
	}

	public PortingLayerMethodMerger(Map<String, List<byte[]>> candidates, Function<String, byte[]> classBytes) {
		this.candidates = candidates == null ? Map.of() : Map.copyOf(candidates);
		this.classBytes = classBytes;
	}

	public static boolean enabled() {
		return !"off".equalsIgnoreCase(ForbricSwitches.get(PROPERTY, "on"));
	}

	public static boolean ctorsEnabled() {
		return enabled() && !"off".equalsIgnoreCase(ForbricSwitches.get(CTORS_PROPERTY, "on"));
	}

	@Override
	public String name() {
		return "forbric:porting-layer-method-merge";
	}

	@Override
	public AnchorSet anchors() {
		if (!enabled() || candidates.isEmpty()) return AnchorSet.scanned("no porting-layer method candidates");
		List<AnchorSet.Anchor> list = new ArrayList<>();
		for (String internal : candidates.keySet()) {
			list.add(new AnchorSet.Anchor(internal.replace('/', '.'), AnchorSet.Severity.HEDGE,
					"porting-layer extra helper methods grafted onto carrier class"));
		}
		return AnchorSet.of(list.toArray(new AnchorSet.Anchor[0]));
	}

	@Override
	public byte[] transform(String className, byte[] bytes, TransformContext context) {
		if (!enabled() || bytes == null || bytes.length == 0 || className == null) return bytes;
		String internal = className.replace('.', '/');
		List<byte[]> portCopies = candidates.get(internal);
		if (portCopies == null || portCopies.isEmpty()) return bytes;

		ClassNode carrier = new ClassNode();
		new ClassReader(bytes).accept(carrier, ClassReader.EXPAND_FRAMES);
		List<String> graftedNames = new ArrayList<>();
		Set<String> graftedFields = new LinkedHashSet<>();
		Set<String> mutatedStaticMaps = new LinkedHashSet<>();

		for (byte[] portBytes : portCopies) {
			ClassNode port = new ClassNode();
			try {
				new ClassReader(portBytes).accept(port, ClassReader.EXPAND_FRAMES);
			} catch (RuntimeException unreadable) {
				Caught.expected(unreadable);
				continue;
			}
			Map<String, FieldNode> candidatePortFields = collectCandidatePortFields(carrier, port);
			boolean progress;
			do {
				progress = false;
				for (MethodNode m : port.methods) {
					if ("<clinit>".equals(m.name)) continue;
					if ((m.access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
						continue;
					}
					if (findMethod(carrier, m.name, m.desc) != null) continue;

					if ("<init>".equals(m.name)) {
						if (!ctorsEnabled()) continue;
						if (tryGraftConstructor(carrier, port, m, candidatePortFields, graftedNames, graftedFields)) {
							progress = true;
						}
						continue;
					}

					List<MethodNode> batch = new ArrayList<>();
					Map<String, String> renamedLambdas = new HashMap<>();
					if (!collectWithLambdas(carrier, port, m, m.name, batch, renamedLambdas, new LinkedHashSet<>())) {
						continue;
					}
					Map<String, FieldNode> neededPortFields = new LinkedHashMap<>();
					if (!allSelfMembersValid(carrier, candidatePortFields, batch, neededPortFields)
							|| !allVerify(carrier.name, batch)) {
						continue;
					}
					materializePortFields(carrier, neededPortFields, graftedFields);
					carrier.methods.addAll(batch);
					graftedNames.add(m.name + m.desc);
					collectMutatedStaticMapFields(carrier, batch, mutatedStaticMaps);
					progress = true;
				}
			} while (progress);
		}

		if (graftedNames.isEmpty()) return bytes;
		if (!mutatedStaticMaps.isEmpty()) {
			preserveStaticMaps(carrier, mutatedStaticMaps);
		}
		ForbricLog.info("[Forbric/PortMerge] %s: grafted %d porting-layer helper member(s) %s%s%s (-D%s=off to disable)",
				className, graftedNames.size(), graftedNames,
				graftedFields.isEmpty() ? "" : " (with non-conflicting field(s) " + graftedFields + ")",
				mutatedStaticMaps.isEmpty() ? "" : " (preserving mutable static map field(s) " + mutatedStaticMaps + ")",
				PROPERTY);
		ClassWriter cw = computeFramesWriter();
		carrier.accept(cw);
		return cw.toByteArray();
	}

	/**
	 * Builds a {@code COMPUTE_FRAMES} writer whose {@code getCommonSuperClass} reads raw class headers through
	 * {@link #classBytes} instead of calling {@code Class.forName} on ASM's parent classloader, avoiding
	 * {@code TypeNotPresentException} for game/mod/rescue classes not visible to the boot loader.
	 */
	private ClassWriter computeFramesWriter() {
		return new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
			@Override
			protected String getCommonSuperClass(String type1, String type2) {
				if (type1.equals(type2)) return type1;
				if ("java/lang/Object".equals(type1) || "java/lang/Object".equals(type2)) return "java/lang/Object";
				if (classBytes != null) {
					if (isSubtypeOf(type1, type2, classBytes)) return type2;
					if (isSubtypeOf(type2, type1, classBytes)) return type1;
					if (isInterfaceType(type1, classBytes) || isInterfaceType(type2, classBytes)) {
						return "java/lang/Object";
					}
					Set<String> seen = new LinkedHashSet<>();
					String cur = superNameOf(type1, classBytes);
					while (cur != null && !"java/lang/Object".equals(cur) && seen.add(cur)) {
						if (isSubtypeOf(type2, cur, classBytes)) return cur;
						cur = superNameOf(cur, classBytes);
					}
					return "java/lang/Object";
				}
				try {
					return super.getCommonSuperClass(type1, type2);
				} catch (RuntimeException missing) {
					Caught.expected(missing);
					return "java/lang/Object";
				}
			}
		};
	}

	private static boolean isInterfaceType(String internal, Function<String, byte[]> lookup) {
		ClassNode node = readHeader(internal, lookup);
		return node != null && (node.access & Opcodes.ACC_INTERFACE) != 0;
	}

	private static String superNameOf(String internal, Function<String, byte[]> lookup) {
		ClassNode node = readHeader(internal, lookup);
		return node == null ? null : node.superName;
	}

	private static ClassNode readHeader(String internal, Function<String, byte[]> lookup) {
		byte[] raw = lookup.apply(internal);
		if (raw == null || raw.length == 0) return null;
		ClassNode node = new ClassNode();
		try {
			new ClassReader(raw).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
			return node;
		} catch (RuntimeException unreadable) {
			Caught.expected(unreadable);
			return null;
		}
	}

	private static Map<String, FieldNode> collectCandidatePortFields(ClassNode carrier, ClassNode port) {
		Map<String, FieldNode> out = new LinkedHashMap<>();
		for (FieldNode f : port.fields) {
			if ((f.access & Opcodes.ACC_STATIC) != 0) continue;
			if (hasFieldNamed(carrier, f.name)) continue;
			out.put(f.name, f);
		}
		return out;
	}

	private static boolean hasFieldNamed(ClassNode node, String name) {
		for (FieldNode f : node.fields) if (f.name.equals(name)) return true;
		return false;
	}

	private static void materializePortFields(ClassNode carrier, Map<String, FieldNode> needed, Set<String> graftedFields) {
		for (FieldNode pf : needed.values()) {
			if (hasFieldNamed(carrier, pf.name)) continue;
			carrier.fields.add(new FieldNode(pf.access & ~Opcodes.ACC_FINAL, pf.name, pf.desc, pf.signature, pf.value));
			graftedFields.add(pf.name + ":" + pf.desc);
		}
	}

	private boolean tryGraftConstructor(ClassNode carrier, ClassNode port, MethodNode ctor,
			Map<String, FieldNode> candidatePortFields, List<String> graftedNames, Set<String> graftedFields) {
		// Path A: graft constructor body when it chains cleanly to carrier via this(...) or super() -> this().
		List<MethodNode> batch = new ArrayList<>();
		Map<String, String> renamedLambdas = new HashMap<>();
		if (collectWithLambdas(carrier, port, ctor, "<init>", batch, renamedLambdas, new LinkedHashSet<>())) {
			MethodNode copy = batch.get(0);
			MethodInsnNode chainCall = findThisOrSuperInitCall(copy, port.name, port.superName);
			boolean chained = false;
			if (chainCall != null) {
				if (chainCall.owner.equals(port.name) && findMethodInEither(carrier, batch, "<init>", chainCall.desc) != null) {
					chainCall.owner = carrier.name;
					chained = true;
				} else if (chainCall.owner.equals(port.superName) && "()V".equals(chainCall.desc)
						&& findMethod(carrier, "<init>", "()V") != null) {
					chainCall.owner = carrier.name;
					chained = true;
				}
			}
			if (chained) {
				Map<String, FieldNode> neededPortFields = new LinkedHashMap<>();
				if (allSelfMembersValid(carrier, candidatePortFields, batch, neededPortFields)
						&& allVerify(carrier.name, batch)) {
					materializePortFields(carrier, neededPortFields, graftedFields);
					carrier.methods.addAll(batch);
					graftedNames.add("<init>" + ctor.desc);
					return true;
				}
			}
		}

		// Path B: same-arity subtype-widened forwarding constructor when carrier has a unique compatible supertype ctor.
		if (classBytes == null) return false;
		Type[] portArgs = Type.getArgumentTypes(ctor.desc);
		MethodNode uniqueTarget = null;
		for (MethodNode c : carrier.methods) {
			if (!"<init>".equals(c.name) || (c.access & Opcodes.ACC_PRIVATE) != 0) continue;
			Type[] carrierArgs = Type.getArgumentTypes(c.desc);
			if (carrierArgs.length != portArgs.length) continue;
			boolean compatible = true;
			for (int i = 0; i < portArgs.length; i++) {
				if (portArgs[i].equals(carrierArgs[i])) continue;
				if (portArgs[i].getSort() != Type.OBJECT || carrierArgs[i].getSort() != Type.OBJECT
						|| !isSubtypeOf(portArgs[i].getInternalName(), carrierArgs[i].getInternalName(), classBytes)) {
					compatible = false;
					break;
				}
			}
			if (!compatible) continue;
			if (uniqueTarget != null) return false; // ambiguous
			uniqueTarget = c;
		}
		if (uniqueTarget == null) return false;

		MethodNode forward = new MethodNode(Opcodes.ASM9,
				ctor.access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_PRIVATE),
				"<init>", ctor.desc, null, null);
		forward.visitCode();
		forward.visitVarInsn(Opcodes.ALOAD, 0);
		int slot = 1;
		for (Type arg : portArgs) {
			forward.visitVarInsn(arg.getOpcode(Opcodes.ILOAD), slot);
			slot += arg.getSize();
		}
		forward.visitMethodInsn(Opcodes.INVOKESPECIAL, carrier.name, "<init>", uniqueTarget.desc, false);
		forward.visitInsn(Opcodes.RETURN);
		forward.visitMaxs(Math.max(2, slot), slot);
		forward.visitEnd();
		if (!allVerify(carrier.name, List.of(forward))) return false;
		carrier.methods.add(forward);
		graftedNames.add("<init>" + ctor.desc);
		return true;
	}

	private static MethodInsnNode findThisOrSuperInitCall(MethodNode ctor, String portName, String portSuperName) {
		if (ctor.instructions == null) return null;
		int newDepth = 0;
		for (AbstractInsnNode insn = ctor.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() == Opcodes.NEW) {
				newDepth++;
			} else if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESPECIAL
					&& "<init>".equals(call.name)) {
				if (newDepth > 0) {
					newDepth--;
				} else if (call.owner.equals(portName) || call.owner.equals(portSuperName)) {
					return call;
				} else {
					return null;
				}
			}
		}
		return null;
	}

	private static boolean isSubtypeOf(String subInternal, String targetInternal, Function<String, byte[]> lookup) {
		if (subInternal.equals(targetInternal) || "java/lang/Object".equals(targetInternal)) return true;
		Set<String> visited = new LinkedHashSet<>();
		Deque<String> queue = new ArrayDeque<>();
		queue.add(subInternal);
		visited.add(subInternal);
		while (!queue.isEmpty()) {
			String cur = queue.poll();
			byte[] raw = lookup.apply(cur);
			if (raw == null || raw.length == 0) continue;
			ClassNode node = new ClassNode();
			try {
				new ClassReader(raw).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
			} catch (RuntimeException unreadable) {
				Caught.expected(unreadable);
				continue;
			}
			if (node.superName != null) {
				if (node.superName.equals(targetInternal)) return true;
				if (visited.add(node.superName)) queue.add(node.superName);
			}
			if (node.interfaces != null) {
				for (String itf : node.interfaces) {
					if (itf.equals(targetInternal)) return true;
					if (visited.add(itf)) queue.add(itf);
				}
			}
		}
		return false;
	}

	private static boolean collectWithLambdas(ClassNode carrier, ClassNode port, MethodNode method, String targetName,
			List<MethodNode> out, Map<String, String> renamed, Set<String> seen) {
		String key = method.name + method.desc;
		if (!seen.add(key)) return true;
		MethodNode copy = copyMethod(method, targetName);
		out.add(copy);
		if (copy.instructions == null) return true;
		for (AbstractInsnNode insn = copy.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (!(insn instanceof InvokeDynamicInsnNode indy) || indy.bsmArgs == null) continue;
			for (int i = 0; i < indy.bsmArgs.length; i++) {
				if (!(indy.bsmArgs[i] instanceof Handle h) || !h.getOwner().equals(port.name)) continue;
				MethodNode lambda = findMethod(port, h.getName(), h.getDesc());
				if (lambda == null || (lambda.access & Opcodes.ACC_SYNTHETIC) == 0) continue;
				String lambdaKey = h.getName() + h.getDesc();
				String mapped = renamed.get(lambdaKey);
				if (mapped == null) {
					mapped = findMethod(carrier, h.getName(), h.getDesc()) == null
							? h.getName() : "forbric$port$" + h.getName();
					if (findMethod(carrier, mapped, h.getDesc()) != null) return false;
					renamed.put(lambdaKey, mapped);
					if (!collectWithLambdas(carrier, port, lambda, mapped, out, renamed, seen)) return false;
				}
				indy.bsmArgs[i] = new Handle(h.getTag(), carrier.name, mapped, h.getDesc(), h.isInterface());
			}
		}
		return true;
	}

	private static boolean allSelfMembersValid(ClassNode carrier, Map<String, FieldNode> candidatePortFields,
			List<MethodNode> batch, Map<String, FieldNode> neededPortFields) {
		for (MethodNode m : batch) {
			if (m.instructions == null) continue;
			for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof FieldInsnNode f && f.owner.equals(carrier.name)) {
					boolean wantStatic = f.getOpcode() == Opcodes.GETSTATIC || f.getOpcode() == Opcodes.PUTSTATIC;
					FieldNode target = findField(carrier, f.name, f.desc);
					if (target != null) {
						if (wantStatic != ((target.access & Opcodes.ACC_STATIC) != 0)) return false;
					} else if (!wantStatic) {
						FieldNode portField = candidatePortFields.get(f.name);
						if (portField == null || !portField.desc.equals(f.desc)) return false;
						neededPortFields.putIfAbsent(portField.name, portField);
					} else {
						return false;
					}
				} else if (insn instanceof MethodInsnNode c && c.owner.equals(carrier.name)) {
					MethodNode target = findMethodInEither(carrier, batch, c.name, c.desc);
					if (target == null) return false;
					boolean wantStatic = c.getOpcode() == Opcodes.INVOKESTATIC;
					if (wantStatic != ((target.access & Opcodes.ACC_STATIC) != 0)) return false;
				} else if (insn instanceof InvokeDynamicInsnNode indy && indy.bsmArgs != null) {
					for (Object arg : indy.bsmArgs) {
						if (arg instanceof Handle h && h.getOwner().equals(carrier.name)) {
							if (findMethodInEither(carrier, batch, h.getName(), h.getDesc()) == null) return false;
						}
					}
				}
			}
		}
		return true;
	}

	private boolean allVerify(String owner, List<MethodNode> batch) {
		BasicVerifier verifier = new BasicVerifier(Opcodes.ASM9) {
			@Override
			protected boolean isSubTypeOf(BasicValue value, BasicValue expected) {
				if (super.isSubTypeOf(value, expected)) return true;
				Type vt = value == null ? null : value.getType();
				Type et = expected == null ? null : expected.getType();
				return classBytes != null && vt != null && et != null
						&& vt.getSort() == Type.OBJECT && et.getSort() == Type.OBJECT
						&& isSubtypeOf(vt.getInternalName(), et.getInternalName(), classBytes);
			}
		};
		for (MethodNode m : batch) {
			try {
				new Analyzer<>(verifier).analyze(owner, m);
			} catch (AnalyzerException | RuntimeException e) {
				Caught.expected(e);
				return false;
			}
		}
		return true;
	}

	/** Finds static {@code Ljava/util/Map;} fields of {@code carrier} that a grafted method reads and mutates. */
	private static void collectMutatedStaticMapFields(ClassNode carrier, List<MethodNode> batch, Set<String> out) {
		for (MethodNode m : batch) {
			if (m.instructions == null) continue;
			boolean callsMapMutator = false;
			Set<String> readStaticMaps = new LinkedHashSet<>();
			for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETSTATIC
						&& f.owner.equals(carrier.name) && "Ljava/util/Map;".equals(f.desc)) {
					readStaticMaps.add(f.name);
				} else if (insn instanceof MethodInsnNode c
						&& "java/util/Map".equals(c.owner) && MAP_MUTATORS.contains(c.name)) {
					callsMapMutator = true;
				}
			}
			if (callsMapMutator) out.addAll(readStaticMaps);
		}
	}

	/**
	 * Keeps each static {@code Map} field in {@code mapFields} mutable (replacing {@code Map.of()} initializers with
	 * {@code new HashMap<>()} and removing {@code Collections.unmodifiableMap} wrappers in methods touching those fields)
	 * and merges pre-existing entries whenever a non-{@code <clinit>} method re-assigns the field.
	 */
	private static void preserveStaticMaps(ClassNode carrier, Set<String> mapFields) {
		boolean needMergeHelper = false;
		for (MethodNode m : carrier.methods) {
			if (m.instructions == null || MERGE_HELPER.equals(m.name)) continue;
			boolean touchesField = false;
			for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof FieldInsnNode f && f.owner.equals(carrier.name) && mapFields.contains(f.name)) {
					touchesField = true;
					break;
				}
			}
			if (!touchesField) continue;

			boolean isClinit = "<clinit>".equals(m.name);
			for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; ) {
				AbstractInsnNode next = insn.getNext();
				// Map.of() -> new HashMap<>() when stored into a preserved static map field
				if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
						&& "java/util/Map".equals(call.owner) && "of".equals(call.name) && "()Ljava/util/Map;".equals(call.desc)
						&& next instanceof FieldInsnNode put && put.getOpcode() == Opcodes.PUTSTATIC
						&& put.owner.equals(carrier.name) && mapFields.contains(put.name)) {
					InsnList replacement = new InsnList();
					replacement.add(new TypeInsnNode(Opcodes.NEW, "java/util/HashMap"));
					replacement.add(new InsnNode(Opcodes.DUP));
					replacement.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/util/HashMap", "<init>", "()V", false));
					m.instructions.insertBefore(insn, replacement);
					m.instructions.remove(insn);
					insn = next;
					continue;
				}
				// Drop Collections.unmodifiableMap(Map) wrapper inside methods that write/initialize the preserved map
				if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
						&& "java/util/Collections".equals(call.owner) && "unmodifiableMap".equals(call.name)
						&& "(Ljava/util/Map;)Ljava/util/Map;".equals(call.desc)) {
					m.instructions.remove(insn);
					insn = next;
					continue;
				}
				// Before non-<clinit> PUTSTATIC carrier.field, merge any pre-existing entries from carrier.field into newMap
				if (!isClinit && insn instanceof FieldInsnNode put && put.getOpcode() == Opcodes.PUTSTATIC
						&& put.owner.equals(carrier.name) && mapFields.contains(put.name)) {
					InsnList merge = new InsnList();
					merge.add(new FieldInsnNode(Opcodes.GETSTATIC, carrier.name, put.name, put.desc));
					merge.add(new InsnNode(Opcodes.SWAP));
					merge.add(new MethodInsnNode(Opcodes.INVOKESTATIC, carrier.name, MERGE_HELPER, MERGE_HELPER_DESC, false));
					m.instructions.insertBefore(put, merge);
					needMergeHelper = true;
				}
				insn = next;
			}
		}
		if (needMergeHelper && findMethod(carrier, MERGE_HELPER, MERGE_HELPER_DESC) == null) {
			carrier.methods.add(buildMergeHelper());
		}
	}

	/**
	 * {@code private static Map forbric$mergeExistingMap(Map prev, Map next)}: copies entries from {@code prev} into
	 * {@code next} (recursively merging nested {@code Map} values) without overwriting keys already present in
	 * {@code next}, and returns {@code next}.
	 */
	private static MethodNode buildMergeHelper() {
		MethodNode mv = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
				MERGE_HELPER, MERGE_HELPER_DESC, null, null);
		mv.visitCode();
		Label done = new Label();
		// if (prev == null || next == null || prev == next || prev.isEmpty()) return next;
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		mv.visitJumpInsn(Opcodes.IFNULL, done);
		mv.visitVarInsn(Opcodes.ALOAD, 1);
		mv.visitJumpInsn(Opcodes.IFNULL, done);
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		mv.visitVarInsn(Opcodes.ALOAD, 1);
		mv.visitJumpInsn(Opcodes.IF_ACMPEQ, done);
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Map", "isEmpty", "()Z", true);
		mv.visitJumpInsn(Opcodes.IFNE, done);

		// Iterator it = prev.entrySet().iterator();
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Map", "entrySet", "()Ljava/util/Set;", true);
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Set", "iterator", "()Ljava/util/Iterator;", true);
		mv.visitVarInsn(Opcodes.ASTORE, 2);

		Label loop = new Label();
		Label loopNext = new Label();
		Label putDirect = new Label();
		mv.visitLabel(loop);
		mv.visitVarInsn(Opcodes.ALOAD, 2);
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Iterator", "hasNext", "()Z", true);
		mv.visitJumpInsn(Opcodes.IFEQ, done);

		mv.visitVarInsn(Opcodes.ALOAD, 2);
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Iterator", "next", "()Ljava/lang/Object;", true);
		mv.visitTypeInsn(Opcodes.CHECKCAST, "java/util/Map$Entry");
		mv.visitVarInsn(Opcodes.ASTORE, 3);
		// k = e.getKey(); v = e.getValue();
		mv.visitVarInsn(Opcodes.ALOAD, 3);
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Map$Entry", "getKey", "()Ljava/lang/Object;", true);
		mv.visitVarInsn(Opcodes.ASTORE, 4);
		mv.visitVarInsn(Opcodes.ALOAD, 3);
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Map$Entry", "getValue", "()Ljava/lang/Object;", true);
		mv.visitVarInsn(Opcodes.ASTORE, 5);

		// existing = next.get(k);
		mv.visitVarInsn(Opcodes.ALOAD, 1);
		mv.visitVarInsn(Opcodes.ALOAD, 4);
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
		mv.visitVarInsn(Opcodes.ASTORE, 6);

		mv.visitVarInsn(Opcodes.ALOAD, 6);
		mv.visitJumpInsn(Opcodes.IFNULL, putDirect);

		// if (existing instanceof Map && v instanceof Map) { putAll missing }
		mv.visitVarInsn(Opcodes.ALOAD, 6);
		mv.visitTypeInsn(Opcodes.INSTANCEOF, "java/util/Map");
		mv.visitJumpInsn(Opcodes.IFEQ, loopNext);
		mv.visitVarInsn(Opcodes.ALOAD, 5);
		mv.visitTypeInsn(Opcodes.INSTANCEOF, "java/util/Map");
		mv.visitJumpInsn(Opcodes.IFEQ, loopNext);

		// Build fresh HashMap(v) then putAll(existing) and store in next under k so existing wins and stays mutable.
		mv.visitTypeInsn(Opcodes.NEW, "java/util/HashMap");
		mv.visitInsn(Opcodes.DUP);
		mv.visitVarInsn(Opcodes.ALOAD, 5);
		mv.visitTypeInsn(Opcodes.CHECKCAST, "java/util/Map");
		mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/HashMap", "<init>", "(Ljava/util/Map;)V", false);
		mv.visitInsn(Opcodes.DUP);
		mv.visitVarInsn(Opcodes.ALOAD, 6);
		mv.visitTypeInsn(Opcodes.CHECKCAST, "java/util/Map");
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Map", "putAll", "(Ljava/util/Map;)V", true);
		mv.visitVarInsn(Opcodes.ALOAD, 1);
		mv.visitInsn(Opcodes.SWAP);
		mv.visitVarInsn(Opcodes.ALOAD, 4);
		mv.visitInsn(Opcodes.SWAP);
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Map", "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true);
		mv.visitInsn(Opcodes.POP);
		mv.visitJumpInsn(Opcodes.GOTO, loopNext);

		mv.visitLabel(putDirect);
		mv.visitVarInsn(Opcodes.ALOAD, 1);
		mv.visitVarInsn(Opcodes.ALOAD, 4);
		mv.visitVarInsn(Opcodes.ALOAD, 5);
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Map", "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true);
		mv.visitInsn(Opcodes.POP);

		mv.visitLabel(loopNext);
		mv.visitJumpInsn(Opcodes.GOTO, loop);

		mv.visitLabel(done);
		mv.visitVarInsn(Opcodes.ALOAD, 1);
		mv.visitInsn(Opcodes.ARETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		return mv;
	}

	private static MethodNode copyMethod(MethodNode m, String name) {
		MethodNode copy = new MethodNode(Opcodes.ASM9, m.access, name, m.desc, m.signature,
				m.exceptions == null ? null : m.exceptions.toArray(new String[0]));
		m.accept(copy);
		return copy;
	}

	private static FieldNode findField(ClassNode node, String name, String desc) {
		for (FieldNode f : node.fields) if (f.name.equals(name) && f.desc.equals(desc)) return f;
		return null;
	}

	private static MethodNode findMethod(ClassNode node, String name, String desc) {
		for (MethodNode m : node.methods) if (m.name.equals(name) && m.desc.equals(desc)) return m;
		return null;
	}

	private static MethodNode findMethodInEither(ClassNode carrier, List<MethodNode> batch, String name, String desc) {
		MethodNode m = findMethod(carrier, name, desc);
		if (m != null) return m;
		for (MethodNode b : batch) if (b.name.equals(name) && b.desc.equals(desc)) return b;
		return null;
	}
}
