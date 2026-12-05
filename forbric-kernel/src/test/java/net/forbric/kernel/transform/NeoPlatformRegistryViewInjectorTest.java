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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;

import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;

/**
 * The base's datapack-registry load task keeps the manager the game side hands back for its registry. Real bytes from the
 * staged base where they exist; what the hook then does is {@code KernelEcosystemDataViewTest}'s, which runs the
 * transformed task.
 */
class NeoPlatformRegistryViewInjectorTest {
	private static final Path BASE = TestFixtures.stagedRoot().resolve(TestFixtures.BASE_JAR);
	private static final String TASK = "net/minecraft/resources/ResourceManagerRegistryLoadTask";
	private static final String TASK_CTOR = "(Lnet/minecraft/resources/RegistryDataLoader$RegistryData;"
			+ "Lcom/mojang/serialization/Lifecycle;Ljava/util/Map;Lnet/minecraft/server/packs/resources/ResourceManager;"
			+ "Ljava/util/List;)V";

	@AfterEach
	void reset() {
		System.clearProperty(NeoPlatformRegistryViewInjector.PROPERTY);
	}

	@Test
	void theBasesTaskKeepsTheManagerTheHookHandsBack() throws Exception {
		byte[] in = TestFixtures.requireEntry(Fixture.STAGED, BASE, TASK + ".class");
		byte[] out = transform(in);
		assertNotSame(in, out);

		ClassNode node = node(out);
		MethodNode keeping = method(node, TASK_CTOR);
		FieldInsnNode store = onlyStoreOfTheManager(node, keeping);
		AbstractInsnNode hook = store.getPrevious();
		assertTrue(hook instanceof MethodInsnNode call && NeoPlatformRegistryViewInjector.HOOK_OWNER.equals(call.owner)
				&& NeoPlatformRegistryViewInjector.HOOK.equals(call.name)
				&& NeoPlatformRegistryViewInjector.HOOK_DESC.equals(call.desc) && call.getOpcode() == Opcodes.INVOKESTATIC,
				"the manager passes through the hook right before it is kept");
		assertTrue(hook.getPrevious() instanceof VarInsnNode data && data.getOpcode() == Opcodes.ALOAD && data.var == 1,
				"with the registry's RegistryData, the constructor's first parameter");

		// The other constructor hands its manager on to this one and keeps nothing itself.
		for (MethodNode ctor : node.methods) {
			if (!"<init>".equals(ctor.name)) continue;
			new Analyzer<>(new BasicVerifier()).analyze(node.name, ctor);
			int hooks = count(ctor, NeoPlatformRegistryViewInjector.HOOK_OWNER);
			assertEquals(ctor == keeping ? 1 : 0, hooks, ctor.desc);
		}
		assertSame(out, transform(out), "a second pass must not view the manager twice");
	}

	@Test
	void switchedOffTheTaskStaysAsTheBaseHasIt() throws Exception {
		byte[] in = TestFixtures.requireEntry(Fixture.STAGED, BASE, TASK + ".class");
		System.setProperty(NeoPlatformRegistryViewInjector.PROPERTY, "off");
		assertSame(in, transform(in));
		assertTrue(new NeoPlatformRegistryViewInjector().anchors().anchors().isEmpty());
	}

	@Test
	void itsAnchorIsTheTask() {
		assertEquals(List.of(NeoPlatformRegistryViewInjector.TARGET),
				new NeoPlatformRegistryViewInjector().anchors().anchors().stream().map(AnchorSet.Anchor::binaryName).toList());
	}

	@Test
	void anyOtherClassIsUntouched() {
		byte[] other = task("net/minecraft/resources/NetworkRegistryLoadTask", false);
		assertSame(other, new NeoPlatformRegistryViewInjector().transform("net.minecraft.resources.NetworkRegistryLoadTask",
				other, null));
	}

	@Test
	void aConstructorThatRewritesItsRegistryDataBeforeKeepingTheManagerIsLeftAlone() {
		byte[] in = task(TASK, true);
		assertSame(in, transform(in));
	}

	@Test
	void theSameShapeWithoutTheBaseIsEditedTheSameWay() throws Exception {
		byte[] in = task(TASK, false);
		byte[] out = transform(in);
		assertNotSame(in, out);
		ClassNode node = node(out);
		MethodNode ctor = method(node, "(" + NeoPlatformRegistryViewInjector.REGISTRY_DATA
				+ NeoPlatformRegistryViewInjector.RESOURCE_MANAGER + ")V");
		assertEquals(1, count(ctor, NeoPlatformRegistryViewInjector.HOOK_OWNER));
		new Analyzer<>(new BasicVerifier()).analyze(node.name, ctor);
	}

	@Test
	void theRegistryDataParameterIsFoundByItsDescriptor() {
		MethodNode wide = new MethodNode(0, "<init>", "(JD" + NeoPlatformRegistryViewInjector.REGISTRY_DATA + ")V", null, null);
		assertEquals(5, NeoPlatformRegistryViewInjector.parameterSlot(wide, NeoPlatformRegistryViewInjector.REGISTRY_DATA));
		MethodNode none = new MethodNode(0, "<init>", "(Ljava/lang/String;)V", null, null);
		assertEquals(-1, NeoPlatformRegistryViewInjector.parameterSlot(none, NeoPlatformRegistryViewInjector.REGISTRY_DATA));
	}

	private static byte[] transform(byte[] in) {
		return new NeoPlatformRegistryViewInjector().transform(NeoPlatformRegistryViewInjector.TARGET, in, null);
	}

	/**
	 * A stand-in task: {@code <init>(RegistryData, ResourceManager)} that keeps the manager in a field of its own, after
	 * first overwriting its RegistryData parameter when {@code rewritesData}.
	 */
	private static byte[] task(String internalName, boolean rewritesData) {
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES) {
			@Override
			protected String getCommonSuperClass(String a, String b) {
				return "java/lang/Object";
			}
		};
		writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		writer.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "resourceManager",
				NeoPlatformRegistryViewInjector.RESOURCE_MANAGER, null, null).visitEnd();
		MethodVisitor ctor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(" + NeoPlatformRegistryViewInjector.REGISTRY_DATA
				+ NeoPlatformRegistryViewInjector.RESOURCE_MANAGER + ")V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		if (rewritesData) {
			ctor.visitInsn(Opcodes.ACONST_NULL);
			ctor.visitVarInsn(Opcodes.ASTORE, 1);
		}
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitVarInsn(Opcodes.ALOAD, 2);
		ctor.visitFieldInsn(Opcodes.PUTFIELD, internalName, "resourceManager", NeoPlatformRegistryViewInjector.RESOURCE_MANAGER);
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(0, 0);
		ctor.visitEnd();
		writer.visitEnd();
		return writer.toByteArray();
	}

	private static ClassNode node(byte[] bytes) {
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, 0);
		return node;
	}

	private static MethodNode method(ClassNode node, String ctorDesc) {
		for (MethodNode m : node.methods) if ("<init>".equals(m.name) && ctorDesc.equals(m.desc)) return m;
		throw new AssertionError(node.name + " has no constructor " + ctorDesc);
	}

	private static FieldInsnNode onlyStoreOfTheManager(ClassNode node, MethodNode ctor) {
		List<FieldInsnNode> stores = new ArrayList<>();
		for (AbstractInsnNode insn : ctor.instructions) {
			if (insn instanceof FieldInsnNode put && put.getOpcode() == Opcodes.PUTFIELD && node.name.equals(put.owner)
					&& NeoPlatformRegistryViewInjector.RESOURCE_MANAGER.equals(put.desc)) {
				stores.add(put);
			}
		}
		assertEquals(1, stores.size(), "the base's task keeps its manager once — if that changed, re-derive the edit");
		return stores.get(0);
	}

	private static int count(MethodNode method, String owner) {
		int count = 0;
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof MethodInsnNode call && owner.equals(call.owner)) count++;
		}
		return count;
	}
}
