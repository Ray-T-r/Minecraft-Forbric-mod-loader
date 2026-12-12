/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;

import net.fabricmc.api.EnvType;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.transform.FabricRegistryWindowInjector;
import net.forbric.kernel.transform.TransformContext;

class KernelForeignShimRegistriesTest {
	@AfterEach
	void reset() {
		KernelForeignShimContext.reset();
		System.clearProperty(KernelForeignShimContext.SWITCH);
		System.clearProperty(KernelForeignShimContext.REGISTRIES_SWITCH);
		System.clearProperty(FabricRegistryWindowInjector.ON_DEMAND_PROPERTY);
	}

	@Test
	void fabricRegistryWindowInjectorTransformsDeferredRegisterAndDeferredHolderCleanly() throws Exception {
		Path neoCarrier = TestFixtures.neoCarrier();
		TestFixtures.requireFiles(TestFixtures.Fixture.STAGED, "NeoForge carrier", neoCarrier);
		byte[] drRaw;
		byte[] dhRaw;
		try (ZipFile z = new ZipFile(neoCarrier.toFile())) {
			ZipEntry drEntry = z.getEntry("net/neoforged/neoforge/registries/DeferredRegister.class");
			ZipEntry dhEntry = z.getEntry("net/neoforged/neoforge/registries/DeferredHolder.class");
			assertNotNull(drEntry);
			assertNotNull(dhEntry);
			try (InputStream in = z.getInputStream(drEntry)) { drRaw = in.readAllBytes(); }
			try (InputStream in = z.getInputStream(dhEntry)) { dhRaw = in.readAllBytes(); }
		}

		FabricRegistryWindowInjector injector = new FabricRegistryWindowInjector();
		TransformContext ctx = new TransformContext(EnvType.SERVER, false, "named");
		byte[] drOut = injector.transform(FabricRegistryWindowInjector.DEFERRED_REGISTER, drRaw, ctx);
		byte[] dhOut = injector.transform(FabricRegistryWindowInjector.DEFERRED_HOLDER, dhRaw, ctx);
		assertNotSame(drRaw, drOut, "DeferredRegister must be hooked for on-demand tracking and duplicate-skip");
		assertNotSame(dhRaw, dhOut, "DeferredHolder must be hooked for on-demand binding");
		assertSame(drOut, injector.transform(FabricRegistryWindowInjector.DEFERRED_REGISTER, drOut, ctx), "idempotent");
		assertSame(dhOut, injector.transform(FabricRegistryWindowInjector.DEFERRED_HOLDER, dhOut, ctx), "idempotent");

		verifyAllMethods(drOut);
		verifyAllMethods(dhOut);

		// Negative control: -Dforbric.foreignShimRegistries.onDemandBind=off leaves both classes untouched.
		System.setProperty(FabricRegistryWindowInjector.ON_DEMAND_PROPERTY, "off");
		assertSame(drRaw, injector.transform(FabricRegistryWindowInjector.DEFERRED_REGISTER, drRaw, ctx));
		assertSame(dhRaw, injector.transform(FabricRegistryWindowInjector.DEFERRED_HOLDER, dhRaw, ctx));
	}

	private static void verifyAllMethods(byte[] bytes) throws Exception {
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, ClassReader.EXPAND_FRAMES);
		for (MethodNode m : node.methods) {
			if (m.instructions == null || m.instructions.size() == 0) continue;
			new Analyzer<>(new BasicVerifier()).analyze(node.name, m);
		}
	}

	@Test
	void foreignShimContextWrapsBusWhenEnabledAndSkipsWhenSwitchedOff() throws Exception {
		AtomicInteger wrapCalls = new AtomicInteger();
		ClassLoader fakeGame = fakeRuntimeLoader(wrapCalls);

		KernelModLoader.NeoIdentity wrapped = KernelForeignShimContext.identityFor(fakeGame, "mod_a");
		assertNotNull(wrapped);
		assertEquals("wrapped-bus", wrapped.bus());
		assertEquals(1, wrapCalls.get(), "wrapBus is called for a new foreign-shim bus");

		// Negative control: -Dforbric.foreignShimRegistries=off leaves raw bus unwrapped.
		KernelForeignShimContext.reset();
		System.setProperty(KernelForeignShimContext.REGISTRIES_SWITCH, "off");
		KernelModLoader.NeoIdentity raw = KernelForeignShimContext.identityFor(fakeGame, "mod_b");
		assertNotNull(raw);
		assertEquals("raw-bus", raw.bus());
		assertEquals(1, wrapCalls.get(), "wrapBus is not called when switched off");
	}

	public static final class StubLoader extends ClassLoader {
		private final AtomicInteger wrapCalls;

		StubLoader(AtomicInteger wrapCalls) {
			super(KernelForeignShimRegistriesTest.class.getClassLoader());
			this.wrapCalls = wrapCalls;
		}

		@Override
		protected Class<?> findClass(String name) throws ClassNotFoundException {
			if (name.equals("net.neoforged.bus.api.BusBuilder")) {
				byte[] bytes = busBuilderBytes();
				return defineClass(name, bytes, 0, bytes.length);
			}
			if (name.equals("net.neoforged.fml.event.IModBusEvent")) {
				byte[] bytes = interfaceBytes("net/neoforged/fml/event/IModBusEvent");
				return defineClass(name, bytes, 0, bytes.length);
			}
			if (name.equals("net.forbric.kernel.runtime.KernelContainers")) {
				byte[] bytes = containersBytes();
				return defineClass(name, bytes, 0, bytes.length);
			}
			if (name.equals("net.forbric.kernel.runtime.KernelForeignShimRegistries")) {
				byte[] bytes = shimRegistriesBytes();
				return defineClass(name, bytes, 0, bytes.length);
			}
			throw new ClassNotFoundException(name);
		}

		public Object onWrap(Object bus) {
			wrapCalls.incrementAndGet();
			return "wrapped-bus";
		}
	}

	private static ClassLoader fakeRuntimeLoader(AtomicInteger wrapCalls) {
		return new StubLoader(wrapCalls);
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
		build.visitLdcInsn("raw-bus");
		build.visitInsn(Opcodes.ARETURN);
		build.visitMaxs(0, 0);
		build.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] containersBytes() {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "net/forbric/kernel/runtime/KernelContainers", null, "java/lang/Object", null);
		MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "container",
				"(Ljava/lang/String;Ljava/lang/Object;Ljava/nio/file/Path;)Ljava/lang/Object;", null, null);
		m.visitCode();
		m.visitVarInsn(Opcodes.ALOAD, 1);
		m.visitInsn(Opcodes.ARETURN);
		m.visitMaxs(0, 0);
		m.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] shimRegistriesBytes() {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "net/forbric/kernel/runtime/KernelForeignShimRegistries", null, "java/lang/Object", null);
		MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "wrapBus",
				"(Ljava/lang/Object;)Ljava/lang/Object;", null, null);
		m.visitCode();
		m.visitLdcInsn(org.objectweb.asm.Type.getObjectType("net/forbric/kernel/runtime/KernelForeignShimRegistries"));
		m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getClassLoader", "()Ljava/lang/ClassLoader;", false);
		m.visitInsn(Opcodes.DUP);
		m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Object", "getClass", "()Ljava/lang/Class;", false);
		m.visitLdcInsn("onWrap");
		m.visitInsn(Opcodes.ICONST_1);
		m.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class");
		m.visitInsn(Opcodes.DUP);
		m.visitInsn(Opcodes.ICONST_0);
		m.visitLdcInsn(org.objectweb.asm.Type.getObjectType("java/lang/Object"));
		m.visitInsn(Opcodes.AASTORE);
		m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getMethod",
				"(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", false);
		m.visitInsn(Opcodes.SWAP);
		m.visitInsn(Opcodes.ICONST_1);
		m.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
		m.visitInsn(Opcodes.DUP);
		m.visitInsn(Opcodes.ICONST_0);
		m.visitVarInsn(Opcodes.ALOAD, 0);
		m.visitInsn(Opcodes.AASTORE);
		m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method", "invoke",
				"(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
		m.visitInsn(Opcodes.ARETURN);
		m.visitMaxs(0, 0);
		m.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}
}
