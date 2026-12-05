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

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import net.forbric.api.Ecosystem;
import net.forbric.api.ForeignType;
import net.forbric.kernel.util.ForbricLog;

/**
 * Hands the "Mod List" section of a crash report to {@code KernelModListCrashReport} before NeoForge's {@code ModList}
 * returns it, so a crash report names the mods this instance runs.
 *
 * <p>NeoForge's section reads {@code ModList.modFiles}, which the kernel leaves empty on purpose, so it said {@code Mod
 * List:} over a blank line in every crash report a Forbric instance wrote. The hook keeps NeoForge's answer when it names
 * anything and otherwise lists the kernel's catalogue in NeoForge's own columns; {@code modFiles} stays as it was.
 *
 * <p>The method is found by contract, not by name: the supplier {@code ModList}'s constructor registers with
 * {@code CrashReportCallables.registerCrashCallable("Mod List", ...)}, a method of {@code ModList} itself taking nothing and
 * returning a {@code String}. Before each of its returns the answer on the stack goes through
 * {@code KernelModListCrashReport.render(String)} and its result is returned: one instruction, no branch, the stack as deep
 * as before, so no frame or maximum changes.
 */
public final class ModListCrashReportInjector implements ClassTransformer {
	private static final String MOD_LIST = ForeignType.MOD_LIST.binary(Ecosystem.NEOFORGE);
	private static final String MOD_LIST_INTERNAL = MOD_LIST.replace('.', '/');
	static final String CALLABLES = "net/neoforged/fml/CrashReportCallables";
	static final String REGISTER = "registerCrashCallable";
	static final String REGISTER_DESC = "(Ljava/lang/String;Ljava/util/function/Supplier;)V";
	static final String LABEL = "Mod List";
	static final String SUPPLIER_DESC = "()Ljava/lang/String;";
	static final String HOOK_OWNER = "net/forbric/kernel/runtime/KernelModListCrashReport";
	static final String HOOK_NAME = "render";
	static final String HOOK_DESC = "(Ljava/lang/String;)Ljava/lang/String;";

	@Override
	public String name() {
		return "forbric-mod-list-crash-report";
	}

	@Override
	public AnchorSet anchors() {
		return AnchorSet.of(new AnchorSet.Anchor(MOD_LIST, AnchorSet.Severity.REQUIRED,
				"every crash report says \"Mod List:\" over a blank line: NeoForge lists ModList.modFiles there, which the "
						+ "kernel leaves empty, so a crash report names no mod at all"));
	}

	@Override
	public byte[] transform(String className, byte[] classBytes, TransformContext context) {
		if (classBytes == null || classBytes.length == 0) return classBytes;
		if (!MOD_LIST.equals(className) && !MOD_LIST_INTERNAL.equals(className)) return classBytes;

		ClassNode node = new ClassNode();
		new ClassReader(classBytes).accept(node, 0);
		String supplier = registeredSupplier(node);
		MethodNode target = null;
		if (supplier != null) {
			for (MethodNode m : node.methods) {
				if (m.name.equals(supplier) && SUPPLIER_DESC.equals(m.desc) && (m.access & Opcodes.ACC_STATIC) == 0
						&& m.instructions.size() > 0) {
					target = m;
				}
			}
		}
		if (target == null) {
			ForbricLog.warn("[Forbric/CrashReport] %s no longer registers a \"%s\" crash-report supplier of its own the kernel "
					+ "recognises — crash reports keep NeoForge's section, which names no mod here; re-derive "
					+ "ModListCrashReportInjector's anchor", className, LABEL);
			return classBytes;
		}

		int returns = 0;
		for (AbstractInsnNode insn = target.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() != Opcodes.ARETURN) continue;
			target.instructions.insertBefore(insn,
					new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK_OWNER, HOOK_NAME, HOOK_DESC, false));
			returns++;
		}
		if (returns == 0) return classBytes;
		ForbricLog.debug("[Forbric/CrashReport] %s.%s answers a crash report's \"%s\" section from the kernel's catalogue "
				+ "when NeoForge's own list names no mod", className, target.name, LABEL);

		ClassWriter writer = new ClassWriter(0);
		node.accept(writer);
		return writer.toByteArray();
	}

	/**
	 * The name of the {@code ()String} method of {@code ModList} its constructor hands to
	 * {@code CrashReportCallables.registerCrashCallable("Mod List", ...)} as a method reference, or null.
	 */
	static String registeredSupplier(ClassNode node) {
		for (MethodNode m : node.methods) {
			if (!"<init>".equals(m.name)) continue;
			boolean labelled = false;
			String candidate = null;
			for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String text) {
					labelled = LABEL.equals(text);
					candidate = null;
				} else if (insn instanceof InvokeDynamicInsnNode indy && labelled) {
					candidate = implementation(indy, node.name);
				} else if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
						&& CALLABLES.equals(call.owner) && REGISTER.equals(call.name) && REGISTER_DESC.equals(call.desc)) {
					if (labelled && candidate != null) return candidate;
					labelled = false;
					candidate = null;
				}
			}
		}
		return null;
	}

	/** The method a {@code Supplier} lambda or method reference is built over, when it is {@code owner}'s {@code ()String}. */
	private static String implementation(InvokeDynamicInsnNode indy, String owner) {
		if (!indy.desc.endsWith(")Ljava/util/function/Supplier;")) return null;
		for (Object arg : indy.bsmArgs) {
			if (arg instanceof Handle handle && owner.equals(handle.getOwner()) && SUPPLIER_DESC.equals(handle.getDesc())) {
				return handle.getName();
			}
		}
		return null;
	}
}
