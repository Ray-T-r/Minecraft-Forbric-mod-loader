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

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/**
 * Direct unit tests for {@link NeoGuestClassProcessors.ResourceClassWriter} supertype resolution: array dimensions,
 * component supertypes, interface assignability, and termination on cyclic or overly deep hierarchies.
 */
class NeoGuestClassProcessorsTest {

	@Test
	void resourceClassWriterResolvesArrayDimensionsAndElementSuperTypes() {
		Map<String, byte[]> classes = new HashMap<>();
		classes.put("probe/Base.class", stubClass("probe/Base", "java/lang/Object", false));
		classes.put("probe/SubA.class", stubClass("probe/SubA", "probe/Base", false));
		classes.put("probe/SubB.class", stubClass("probe/SubB", "probe/Base", false));
		classes.put("probe/Iface.class", stubClass("probe/Iface", "java/lang/Object", true));
		classes.put("probe/Impl.class", stubClass("probe/Impl", "java/lang/Object", false, "probe/Iface"));

		ClassLoader loader = resourceLoader(classes, NeoGuestClassProcessorsTest.class.getClassLoader());
		NeoGuestClassProcessors.ResourceClassWriter writer =
				new NeoGuestClassProcessors.ResourceClassWriter(ClassWriter.COMPUTE_FRAMES, loader);

		assertEquals("[Ljava/lang/Object;", writer.getCommonSuperClass("[Ljava/lang/String;", "[Ljava/lang/Object;"));
		assertEquals("[Ljava/lang/Object;", writer.getCommonSuperClass("[Ljava/lang/String;", "[Ljava/lang/Integer;"));
		assertEquals("[Lprobe/Base;", writer.getCommonSuperClass("[Lprobe/SubA;", "[Lprobe/SubB;"));
		assertEquals("[Lprobe/Base;", writer.getCommonSuperClass("[Lprobe/SubA;", "[Lprobe/Base;"));
		assertEquals("[[Lprobe/Base;", writer.getCommonSuperClass("[[Lprobe/SubA;", "[[Lprobe/SubB;"));
		assertEquals("[Ljava/lang/Object;", writer.getCommonSuperClass("[[Ljava/lang/String;", "[Ljava/lang/Object;"));
		assertEquals("[Ljava/lang/Object;", writer.getCommonSuperClass("[[I", "[[J"));
		assertEquals("java/lang/Object", writer.getCommonSuperClass("[I", "[J"));
		assertEquals("java/lang/Object", writer.getCommonSuperClass("[I", "[Ljava/lang/String;"));
		assertEquals("java/lang/Cloneable", writer.getCommonSuperClass("[Ljava/lang/String;", "java/lang/Cloneable"));
		assertEquals("java/io/Serializable", writer.getCommonSuperClass("[I", "java/io/Serializable"));
		assertEquals("java/lang/Object", writer.getCommonSuperClass("[Ljava/lang/String;", "java/lang/Runnable"));
		assertEquals("[Lprobe/Iface;", writer.getCommonSuperClass("[Lprobe/Impl;", "[Lprobe/Iface;"));
		assertEquals("[Ljava/lang/Object;", writer.getCommonSuperClass("[Lprobe/SubA;", "[Lprobe/Iface;"));
	}

	@Test
	void resourceClassWriterBoundsCyclicAndDeepHierarchies() {
		Map<String, byte[]> classes = new HashMap<>();
		// Cyclic class hierarchy: CycleA -> CycleB -> CycleA
		classes.put("probe/CycleA.class", stubClass("probe/CycleA", "probe/CycleB", false));
		classes.put("probe/CycleB.class", stubClass("probe/CycleB", "probe/CycleA", false));
		classes.put("probe/Other.class", stubClass("probe/Other", "java/lang/Object", false));
		// Cyclic interface hierarchy: ICycle1 -> ICycle2 -> ICycle1
		classes.put("probe/ICycle1.class", stubClass("probe/ICycle1", "java/lang/Object", true, "probe/ICycle2"));
		classes.put("probe/ICycle2.class", stubClass("probe/ICycle2", "java/lang/Object", true, "probe/ICycle1"));
		// Deep class chain exceeding MAX_HIERARCHY_DEPTH (64)
		String parent = "java/lang/Object";
		for (int i = 0; i < 80; i++) {
			String name = "probe/Deep" + i;
			classes.put(name + ".class", stubClass(name, parent, false));
			parent = name;
		}

		ClassLoader loader = resourceLoader(classes, NeoGuestClassProcessorsTest.class.getClassLoader());
		NeoGuestClassProcessors.ResourceClassWriter writer =
				new NeoGuestClassProcessors.ResourceClassWriter(ClassWriter.COMPUTE_FRAMES, loader);

		assertEquals("java/lang/Object", writer.getCommonSuperClass("probe/CycleA", "probe/Other"));
		assertEquals("java/lang/Object", writer.getCommonSuperClass("probe/CycleA", "probe/CycleB"));
		assertEquals("java/lang/Object", writer.getCommonSuperClass("probe/ICycle1", "probe/Other"));
		assertEquals("java/lang/Object", writer.getCommonSuperClass("probe/Deep79", "probe/Other"));
		assertEquals("probe/Deep70", writer.getCommonSuperClass("probe/Deep79", "probe/Deep70"));
	}

	private static byte[] stubClass(String internalName, String superName, boolean isInterface, String... interfaces) {
		ClassWriter cw = new ClassWriter(0);
		int access = Opcodes.ACC_PUBLIC | (isInterface ? Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT : 0);
		cw.visit(Opcodes.V21, access, internalName, null, superName, interfaces.length == 0 ? null : interfaces);
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static ClassLoader resourceLoader(Map<String, byte[]> resources, ClassLoader parent) {
		return new ClassLoader(parent) {
			@Override
			public InputStream getResourceAsStream(String name) {
				byte[] bytes = resources.get(name);
				if (bytes != null) return new ByteArrayInputStream(bytes);
				return super.getResourceAsStream(name);
			}
		};
	}
}
