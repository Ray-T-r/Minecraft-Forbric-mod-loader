/*
 * Copyright 2026 The Forbric Project
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations under the License.
 */
package net.forbric.kernel;

import java.util.Map;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Empty stand-ins for the two logging types FML's own classes initialise against and the unit-test classpath does not
 * carry: {@code com.mojang.logging.LogUtils} and {@code org.slf4j}. Minecraft supplies both at runtime.
 *
 * <p>Only static initialisers need them ({@code private static final Logger LOGGER = LogUtils.getLogger()}), so a
 * {@code getLogger()} answering null is enough. A game-side test that initialises {@code ModInfo}, {@code ModFileInfo}
 * or {@code ModFile} — which every kernel-built mod descriptor now does, being a subclass of one — puts this loader
 * between its own class loader and the game side's. It defines nothing its parent can load, so a classpath that does
 * carry the real libraries keeps them.
 */
public final class LoggingStandIns extends ClassLoader {
	private static final Map<String, byte[]> CLASSES = Map.of(
			"org.slf4j.Logger", emptyInterface("org/slf4j/Logger"),
			"org.slf4j.Marker", emptyInterface("org/slf4j/Marker"),
			"org.slf4j.LoggerFactory", loggerFactory(),
			"com.mojang.logging.LogUtils", logUtils());

	private LoggingStandIns(ClassLoader parent) {
		super(parent);
	}

	/** A loader that answers as {@code parent} does, and with a stand-in for each logging type {@code parent} lacks. */
	public static ClassLoader over(ClassLoader parent) {
		return new LoggingStandIns(parent);
	}

	@Override
	protected Class<?> findClass(String name) throws ClassNotFoundException {
		byte[] bytes = CLASSES.get(name);
		if (bytes == null) throw new ClassNotFoundException(name);
		return defineClass(name, bytes, 0, bytes.length);
	}

	private static byte[] emptyInterface(String internalName) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE, internalName,
				null, "java/lang/Object", null);
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** {@code class LogUtils { public static Marker FATAL_MARKER; public static Logger getLogger(){ return null; } }} */
	private static byte[] logUtils() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "com/mojang/logging/LogUtils", null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "FATAL_MARKER", "Lorg/slf4j/Marker;", null, null)
				.visitEnd();
		nullLogger(cw, "getLogger", "()Lorg/slf4j/Logger;");
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** {@code class LoggerFactory { public static Logger getLogger(Class|String){ return null; } }} */
	private static byte[] loggerFactory() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "org/slf4j/LoggerFactory", null, "java/lang/Object", null);
		nullLogger(cw, "getLogger", "(Ljava/lang/Class;)Lorg/slf4j/Logger;");
		nullLogger(cw, "getLogger", "(Ljava/lang/String;)Lorg/slf4j/Logger;");
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static void nullLogger(ClassWriter cw, String name, String desc) {
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, name, desc, null, null);
		mv.visitCode();
		mv.visitInsn(Opcodes.ACONST_NULL);
		mv.visitInsn(Opcodes.ARETURN);
		mv.visitMaxs(1, 1);
		mv.visitEnd();
	}
}
