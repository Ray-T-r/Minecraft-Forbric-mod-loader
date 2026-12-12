/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.nio.file.Files;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

class EarlyModListSeedingTest {
	@TempDir
	Path tempDir;

	@AfterEach
	void reset() {
		KernelModLoader.clearPreSeeded();
		MultiLoaderArbiter.reset();
		System.clearProperty(KernelModLoader.EARLY_MODLIST_SWITCH);
	}

	@Test
	void preSeedModListReusesPreparedIdentityOnceAndRespectsSwitch() throws Exception {
		Path jar = buildDummyNeoModJar("samplemod");
		List<Path> jars = List.of(jar);
		ClassLoader cl = fakeModLoaderRuntime();

		KernelModLoader.preSeedModList(cl, jars);
		KernelModLoader.Prepared first = KernelModLoader.prepareMods(cl, jars);
		assertTrue(first.publishedNeo().containsKey("samplemod"), "pre-seeded container is present");
		// Calling prepareMods again after cache consumption rebuilds a fresh Prepared.
		KernelModLoader.Prepared second = KernelModLoader.prepareMods(cl, jars);
		assertNotSame(first, second, "cache is consumed on first prepareMods call");

		// Pre-seeding again makes prepareMods return the exact same identity objects.
		KernelModLoader.preSeedModList(cl, jars);
		KernelModLoader.NeoIdentity expectedIdentity = KernelModLoader.publishedNeoMods().get("samplemod");
		assertNotNull(expectedIdentity);
		KernelModLoader.Prepared reused = KernelModLoader.prepareMods(cl, jars);
		assertSame(expectedIdentity, reused.publishedNeo().get("samplemod"),
				"exact NeoIdentity (bus + container) is reused across pre-Bootstrap and mod loading");

		// Negative control: -Dforbric.earlyModListContainers=off skips pre-seeding.
		System.setProperty(KernelModLoader.EARLY_MODLIST_SWITCH, "off");
		KernelModLoader.preSeedModList(cl, jars);
		KernelModLoader.Prepared third = KernelModLoader.prepareMods(cl, jars);
		assertNotSame(reused, third);
	}

	private Path buildDummyNeoModJar(String modId) throws Exception {
		Path jar = tempDir.resolve(modId + ".jar");
		String toml = """
				modLoader="javafml"
				loaderVersion="[4,)"
				license="MIT"
				[[mods]]
				modId="%s"
				version="1.0.0"
				displayName="Sample"
				""".formatted(modId);
		try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
			out.putNextEntry(new JarEntry("META-INF/neoforge.mods.toml"));
			out.write(toml.getBytes(StandardCharsets.UTF_8));
			out.closeEntry();
		}
		return jar;
	}

	private static ClassLoader fakeModLoaderRuntime() {
		return new ClassLoader(EarlyModListSeedingTest.class.getClassLoader()) {
			@Override
			protected Class<?> findClass(String name) throws ClassNotFoundException {
				if (name.equals("net.neoforged.bus.api.BusBuilder")) {
					byte[] b = busBuilderBytes();
					return defineClass(name, b, 0, b.length);
				}
				if (name.equals("net.neoforged.fml.event.IModBusEvent")) {
					byte[] b = interfaceBytes("net/neoforged/fml/event/IModBusEvent");
					return defineClass(name, b, 0, b.length);
				}
				if (name.equals("net.forbric.kernel.runtime.KernelContainers")) {
					byte[] b = containersBytes();
					return defineClass(name, b, 0, b.length);
				}
				throw new ClassNotFoundException(name);
			}
		};
	}

	private static byte[] interfaceBytes(String internal) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE, internal, null, "java/lang/Object", null);
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] busBuilderBytes() {
		String self = "net/neoforged/bus/api/BusBuilder";
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, self, null, "java/lang/Object", null);
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();

		MethodVisitor builder = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "builder", "()L" + self + ";", null, null);
		builder.visitCode();
		builder.visitTypeInsn(Opcodes.NEW, self);
		builder.visitInsn(Opcodes.DUP);
		builder.visitMethodInsn(Opcodes.INVOKESPECIAL, self, "<init>", "()V", false);
		builder.visitInsn(Opcodes.ARETURN);
		builder.visitMaxs(0, 0);
		builder.visitEnd();

		MethodVisitor marker = cw.visitMethod(Opcodes.ACC_PUBLIC, "markerType", "(Ljava/lang/Class;)L" + self + ";", null, null);
		marker.visitCode();
		marker.visitVarInsn(Opcodes.ALOAD, 0);
		marker.visitInsn(Opcodes.ARETURN);
		marker.visitMaxs(0, 0);
		marker.visitEnd();

		MethodVisitor perPhase = cw.visitMethod(Opcodes.ACC_PUBLIC, "allowPerPhasePost", "()L" + self + ";", null, null);
		perPhase.visitCode();
		perPhase.visitVarInsn(Opcodes.ALOAD, 0);
		perPhase.visitInsn(Opcodes.ARETURN);
		perPhase.visitMaxs(0, 0);
		perPhase.visitEnd();

		MethodVisitor build = cw.visitMethod(Opcodes.ACC_PUBLIC, "build", "()Ljava/lang/Object;", null, null);
		build.visitCode();
		build.visitTypeInsn(Opcodes.NEW, "java/lang/Object");
		build.visitInsn(Opcodes.DUP);
		build.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		build.visitInsn(Opcodes.ARETURN);
		build.visitMaxs(0, 0);
		build.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] containersBytes() {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "net/forbric/kernel/runtime/KernelContainers", null, "java/lang/Object", null);
		for (String desc : new String[] {
				"(Ljava/lang/String;Ljava/lang/Object;Ljava/nio/file/Path;)Ljava/lang/Object;",
				"(Ljava/lang/String;Ljava/lang/Object;Ljava/nio/file/Path;Ljava/lang/Object;)Ljava/lang/Object;" }) {
			MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "container", desc, null, null);
			m.visitCode();
			m.visitTypeInsn(Opcodes.NEW, "java/lang/Object");
			m.visitInsn(Opcodes.DUP);
			m.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
			m.visitInsn(Opcodes.ARETURN);
			m.visitMaxs(0, 0);
			m.visitEnd();
		}
		cw.visitEnd();
		return cw.toByteArray();
	}
}
