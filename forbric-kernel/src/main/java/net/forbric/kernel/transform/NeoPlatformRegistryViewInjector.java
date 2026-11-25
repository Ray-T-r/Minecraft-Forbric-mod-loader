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

import java.util.ArrayList;
import java.util.List;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import net.forbric.kernel.util.ForbricLog;

/**
 * Hands the resource manager a datapack registry is read through to the game side before the registry's load task keeps
 * it, so the registries NeoForge declares for itself read no Fabric mod's pack ({@code KernelEcosystemDataView}).
 *
 * <p>The base reads every datapack registry from a resource manager through {@code ResourceManagerRegistryLoadTask}:
 * its constructor keeps the manager in a field, and its elements and its tags are both read through that field. Every
 * world creation, world load and {@code /reload} builds one per registry. The edit is in each constructor that takes the
 * registry's {@code RegistryData} and stores a {@code ResourceManager} into a field of its own class:
 * <pre>
 *   aload_0; aload &lt;manager&gt;                       // as compiled
 *   aload &lt;the RegistryData parameter&gt;
 *   invokestatic KernelEcosystemDataView.forRegistry(ResourceManager, RegistryData)ResourceManager
 *   putfield resourceManager                          // as compiled
 * </pre>
 * Which registries get a view is decided at run time from what NeoForge's own bus declared; for every other registry the
 * hook hands the same manager back. Straight-line code that leaves one reference where one was, so the frames hold;
 * {@code COMPUTE_MAXS} for the extra slot. The {@code RegistryData} parameter is found by the constructor's descriptor,
 * and a constructor that writes that slot is left alone.
 *
 * <p>{@code -Dforbric.ecosystemDataView=off} leaves the class as the base has it (and the hook, read per call, hands
 * every manager back).
 */
public final class NeoPlatformRegistryViewInjector implements ClassTransformer {
	public static final String PROPERTY = "forbric.ecosystemDataView";

	static final String TARGET = "net.minecraft.resources.ResourceManagerRegistryLoadTask";
	static final String RESOURCE_MANAGER = "Lnet/minecraft/server/packs/resources/ResourceManager;";
	static final String REGISTRY_DATA = "Lnet/minecraft/resources/RegistryDataLoader$RegistryData;";
	static final String HOOK_OWNER = "net/forbric/kernel/runtime/KernelEcosystemDataView";
	static final String HOOK = "forRegistry";
	static final String HOOK_DESC = "(" + RESOURCE_MANAGER + REGISTRY_DATA + ")" + RESOURCE_MANAGER;

	public static boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"));
	}

	@Override
	public String name() {
		return "forbric-neo-platform-registry-view";
	}

	@Override
	public AnchorSet anchors() {
		if (!enabled()) return AnchorSet.scanned("switched off by -D" + PROPERTY);
		return AnchorSet.of(new AnchorSet.Anchor(TARGET, AnchorSet.Severity.REQUIRED,
				"NeoForge's own biome and structure modifiers read a Fabric mod's NeoForge-only data on top of what its "
						+ "Fabric side adds through fabric-api — a feature added twice stops world creation on "
						+ "\"Feature order cycle found\""));
	}

	@Override
	public byte[] transform(String className, byte[] classBytes, TransformContext context) {
		if (!enabled() || classBytes == null || classBytes.length == 0 || !TARGET.equals(className)) return classBytes;

		ClassNode node = new ClassNode();
		new ClassReader(classBytes).accept(node, 0);

		int sites = 0;
		for (MethodNode ctor : node.methods) {
			if (!"<init>".equals(ctor.name)) continue;
			int data = parameterSlot(ctor, REGISTRY_DATA);
			if (data < 0) continue;
			List<FieldInsnNode> stores = new ArrayList<>();
			boolean rewritesData = false;
			for (AbstractInsnNode insn = ctor.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof MethodInsnNode call && HOOK_OWNER.equals(call.owner)) return classBytes; // done
				if (insn instanceof VarInsnNode store && store.getOpcode() == Opcodes.ASTORE && store.var == data) {
					rewritesData = true;
				}
				if (insn instanceof FieldInsnNode put && put.getOpcode() == Opcodes.PUTFIELD && node.name.equals(put.owner)
						&& RESOURCE_MANAGER.equals(put.desc)) {
					stores.add(put);
				}
			}
			if (stores.isEmpty()) continue;
			if (rewritesData) {
				ForbricLog.warn("[Forbric/EcoData] %s%s writes its RegistryData parameter before keeping its resource "
						+ "manager — NeoForge's own registries there still read every Fabric mod's pack", className, ctor.desc);
				continue;
			}
			for (FieldInsnNode put : stores) {
				InsnList viewed = new InsnList();
				viewed.add(new VarInsnNode(Opcodes.ALOAD, data));
				viewed.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK_OWNER, HOOK, HOOK_DESC, false));
				ctor.instructions.insertBefore(put, viewed);
				sites++;
			}
		}
		if (sites == 0) {
			ForbricLog.warn("[Forbric/EcoData] %s has no constructor that takes a RegistryData and keeps a ResourceManager "
					+ "— NeoForge's own biome and structure modifiers read every Fabric mod's pack; re-derive "
					+ "NeoPlatformRegistryViewInjector", className);
			return classBytes;
		}

		ForbricLog.info("[Forbric/EcoData] %s keeps its resource manager through the kernel (applied at %d site(s)) — the "
				+ "datapack registries NeoForge declares for itself read no Fabric mod's pack", className, sites);

		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		node.accept(writer);
		return writer.toByteArray();
	}

	/** The local slot of the first parameter of {@code method} whose descriptor is {@code desc}; -1 when none is. */
	static int parameterSlot(MethodNode method, String desc) {
		int slot = (method.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
		for (Type parameter : Type.getArgumentTypes(method.desc)) {
			if (desc.equals(parameter.getDescriptor())) return slot;
			slot += parameter.getSize();
		}
		return -1;
	}
}
