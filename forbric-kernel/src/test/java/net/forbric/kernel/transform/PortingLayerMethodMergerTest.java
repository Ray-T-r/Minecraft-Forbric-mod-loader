/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.transform;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

class PortingLayerMethodMergerTest {
	@AfterEach
	void reset() {
		System.clearProperty(PortingLayerMethodMerger.PROPERTY);
		System.clearProperty(PortingLayerMethodMerger.CTORS_PROPERTY);
	}

	@Test
	@SuppressWarnings("unchecked")
	void graftsValidMethodRejectsInvalidAndPreservesStaticMapBeforeAndAfterInit() throws Exception {
		String owner = "pkg/SampleCarrierRegistry";
		byte[] carrierBytes = buildCarrierClass(owner);
		byte[] portBytes = buildPortingClass(owner);

		PortingLayerMethodMerger merger = new PortingLayerMethodMerger(Map.of(owner, List.of(portBytes)));
		byte[] merged = merger.transform(owner.replace('/', '.'), carrierBytes, null);
		assertNotSame(carrierBytes, merged);

		ClassLoader cl = new ClassLoader(getClass().getClassLoader()) {
			@Override
			protected Class<?> findClass(String name) throws ClassNotFoundException {
				if (name.equals(owner.replace('/', '.'))) {
					return defineClass(name, merged, 0, merged.length);
				}
				throw new ClassNotFoundException(name);
			}
		};
		Class<?> cls = cl.loadClass(owner.replace('/', '.'));

		// Invalid method referencing nonexistent field was rejected.
		assertThrows(NoSuchMethodException.class, () -> cls.getMethod("brokenHelper"));

		// Valid grafted method registers an entry BEFORE carrier initData().
		cls.getMethod("registerExtra", String.class, String.class).invoke(null, "k1", "v1");
		// Carrier initData() overwrites dataMaps with Collections.unmodifiableMap(new HashMap(carrierEntry)).
		cls.getMethod("initData").invoke(null);
		// Valid grafted method registers another entry AFTER carrier initData().
		cls.getMethod("registerExtra", String.class, String.class).invoke(null, "k2", "v2");

		Map<String, String> live = (Map<String, String>) cls.getMethod("getData").invoke(null);
		assertEquals("v1", live.get("k1"), "entry registered before carrier init survives re-assignment");
		assertEquals("carrierVal", live.get("carrierKey"), "carrier's own entry is present");
		assertEquals("v2", live.get("k2"), "entry registered after carrier init lands (unmodifiableMap stripped)");

		// Negative control: switch off leaves carrier bytes unchanged.
		System.setProperty(PortingLayerMethodMerger.PROPERTY, "off");
		assertSame(carrierBytes, merger.transform(owner.replace('/', '.'), carrierBytes, null));
	}

	@Test
	void graftsNonConflictingInstanceFieldChainedCtorAndHelperReadingIt() throws Exception {
		String base = "pkg/SampleReloadBase";
		String owner = "pkg/SampleDataMapLoader";
		byte[] baseBytes = buildBaseClass(base);
		byte[] carrierBytes = buildCarrierExtendingBase(owner, base);
		byte[] portBytes = buildPortingWithFieldAndCtor(owner);

		PortingLayerMethodMerger merger = new PortingLayerMethodMerger(Map.of(owner, List.of(portBytes)));
		byte[] merged = merger.transform(owner.replace('/', '.'), carrierBytes, null);
		assertNotSame(carrierBytes, merged);

		ClassLoader cl = defineAll(Map.of(base, baseBytes, owner, merged));
		Class<?> cls = cl.loadClass(owner.replace('/', '.'));

		// Grafted 1-arg constructor chains to this() (initializing SampleReloadBase.baseReady = true)
		// AND populates the grafted non-conflicting instance field `access`.
		Object inst = cls.getConstructor(String.class).newInstance("live-access");
		assertEquals(Boolean.TRUE, cls.getMethod("isBaseReady").invoke(inst),
				"rewritten super() -> this() must initialize carrier superclass state");
		assertEquals("applied:live-access", cls.getMethod("applyNoArg").invoke(inst),
				"grafted helper method reading grafted instance field must work");

		// Existing carrier 0-arg constructor still works cleanly without assigning grafted field.
		Object carrierInst = cls.getConstructor().newInstance();
		assertEquals(Boolean.TRUE, cls.getMethod("isBaseReady").invoke(carrierInst));

		// Negative control: -Dforbric.portingLayerMethodMerge.ctors=off skips constructor grafting while still grafting helper.
		System.setProperty(PortingLayerMethodMerger.CTORS_PROPERTY, "off");
		byte[] noCtorMerged = merger.transform(owner.replace('/', '.'), carrierBytes, null);
		ClassLoader clNoCtor = defineAll(Map.of(base, baseBytes, owner, noCtorMerged));
		Class<?> clsNoCtor = clNoCtor.loadClass(owner.replace('/', '.'));
		assertThrows(NoSuchMethodException.class, () -> clsNoCtor.getConstructor(String.class));
		assertNotNull(clsNoCtor.getMethod("applyNoArg"));
	}

	@Test
	void synthesizesSubtypeWidenedForwardingCtorAndRejectsIncompatibleCarriers() throws Exception {
		String iface = "pkg/SamplePacketListener";
		String impl = "pkg/SamplePacketListenerImpl";
		String owner = "pkg/SampleNegotiation";

		byte[] ifaceBytes = buildInterface(iface);
		byte[] implBytes = buildImpl(impl, iface);
		byte[] carrierBytes = buildCarrierWithSingleArgCtor(owner, "L" + iface + ";");
		byte[] portBytes = buildPortWithSingleArgCtor(owner, "L" + impl + ";");

		Map<String, byte[]> lookup = Map.of(iface, ifaceBytes, impl, implBytes);
		PortingLayerMethodMerger merger = new PortingLayerMethodMerger(Map.of(owner, List.of(portBytes)), lookup::get);
		byte[] merged = merger.transform(owner.replace('/', '.'), carrierBytes, null);
		assertNotSame(carrierBytes, merged);

		ClassLoader cl = defineAll(Map.of(iface, ifaceBytes, impl, implBytes, owner, merged));
		Class<?> implCls = cl.loadClass(impl.replace('/', '.'));
		Class<?> ownerCls = cl.loadClass(owner.replace('/', '.'));
		Object implObj = implCls.getConstructor().newInstance();
		Object neg = ownerCls.getConstructor(implCls).newInstance(implObj);
		assertSame(implObj, ownerCls.getMethod("getListener").invoke(neg),
				"forwarding constructor delegates Impl -> Interface supertype constructor");

		// Negative control: incompatible parameter type (String vs SamplePacketListener) with no <init>()V is rejected.
		byte[] badPortBytes = buildPortWithSingleArgCtor(owner, "Ljava/lang/String;");
		PortingLayerMethodMerger badMerger = new PortingLayerMethodMerger(Map.of(owner, List.of(badPortBytes)), lookup::get);
		assertSame(carrierBytes, badMerger.transform(owner.replace('/', '.'), carrierBytes, null),
				"incompatible constructor on carrier without <init>()V must be rejected");
	}

	@Test
	void computeFramesUsesClassBytesWithoutParentClassForName() throws Exception {
		String common = "pkg/SampleCommonBase";
		String subA = "pkg/SampleSubA";
		String subB = "pkg/SampleSubB";
		String owner = "pkg/SampleBranchCarrier";

		byte[] commonBytes = buildEmptyClass(common, "java/lang/Object");
		byte[] subABytes = buildEmptyClass(subA, common);
		byte[] subBBytes = buildEmptyClass(subB, common);
		byte[] carrierBytes = buildEmptyClass(owner, "java/lang/Object");
		byte[] portBytes = buildPortWithBranchMerge(owner, common, subA, subB);

		Map<String, byte[]> lookup = Map.of(common, commonBytes, subA, subABytes, subB, subBBytes);
		PortingLayerMethodMerger merger = new PortingLayerMethodMerger(Map.of(owner, List.of(portBytes)), lookup::get);
		byte[] merged = merger.transform(owner.replace('/', '.'), carrierBytes, null);
		assertNotSame(carrierBytes, merged);

		ClassLoader cl = defineAll(Map.of(common, commonBytes, subA, subABytes, subB, subBBytes, owner, merged));
		Class<?> ownerCls = cl.loadClass(owner.replace('/', '.'));
		Class<?> commonCls = cl.loadClass(common.replace('/', '.'));
		Object a = ownerCls.getMethod("pick", boolean.class).invoke(null, true);
		Object b = ownerCls.getMethod("pick", boolean.class).invoke(null, false);
		assertTrue(commonCls.isInstance(a));
		assertTrue(commonCls.isInstance(b));
		assertEquals(subA.replace('/', '.'), a.getClass().getName());
		assertEquals(subB.replace('/', '.'), b.getClass().getName());
	}

	private static byte[] buildEmptyClass(String name, String superName) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name, null, superName, null);
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] buildPortWithBranchMerge(String owner, String common, String subA, String subB) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
		MethodVisitor pick = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "pick",
				"(Z)L" + common + ";", null, null);
		pick.visitCode();
		org.objectweb.asm.Label elseLbl = new org.objectweb.asm.Label();
		org.objectweb.asm.Label endLbl = new org.objectweb.asm.Label();
		pick.visitVarInsn(Opcodes.ILOAD, 0);
		pick.visitJumpInsn(Opcodes.IFEQ, elseLbl);
		pick.visitTypeInsn(Opcodes.NEW, subA);
		pick.visitInsn(Opcodes.DUP);
		pick.visitMethodInsn(Opcodes.INVOKESPECIAL, subA, "<init>", "()V", false);
		pick.visitJumpInsn(Opcodes.GOTO, endLbl);
		pick.visitLabel(elseLbl);
		pick.visitTypeInsn(Opcodes.NEW, subB);
		pick.visitInsn(Opcodes.DUP);
		pick.visitMethodInsn(Opcodes.INVOKESPECIAL, subB, "<init>", "()V", false);
		pick.visitLabel(endLbl);
		pick.visitInsn(Opcodes.ARETURN);
		pick.visitMaxs(2, 1);
		pick.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private ClassLoader defineAll(Map<String, byte[]> classes) {
		return new ClassLoader(getClass().getClassLoader()) {
			@Override
			protected Class<?> findClass(String name) throws ClassNotFoundException {
				byte[] raw = classes.get(name.replace('.', '/'));
				if (raw != null) return defineClass(name, raw, 0, raw.length);
				throw new ClassNotFoundException(name);
			}
		};
	}

	private static byte[] buildBaseClass(String base) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, base, null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PROTECTED, "baseReady", "Z", null, null);
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitInsn(Opcodes.ICONST_1);
		init.visitFieldInsn(Opcodes.PUTFIELD, base, "baseReady", "Z");
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();
		MethodVisitor ready = cw.visitMethod(Opcodes.ACC_PUBLIC, "isBaseReady", "()Z", null, null);
		ready.visitCode();
		ready.visitVarInsn(Opcodes.ALOAD, 0);
		ready.visitFieldInsn(Opcodes.GETFIELD, base, "baseReady", "Z");
		ready.visitInsn(Opcodes.IRETURN);
		ready.visitMaxs(0, 0);
		ready.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] buildCarrierExtendingBase(String owner, String base) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, base, null);
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, base, "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] buildPortingWithFieldAndCtor(String owner) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "access", "Ljava/lang/String;", null, null);

		// public SampleDataMapLoader(String access) { super(); this.access = access; }
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Ljava/lang/String;)V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitVarInsn(Opcodes.ALOAD, 1);
		init.visitFieldInsn(Opcodes.PUTFIELD, owner, "access", "Ljava/lang/String;");
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();

		// public String applyNoArg() { return format(this.access); } calling private helper defined AFTER it
		MethodVisitor apply = cw.visitMethod(Opcodes.ACC_PUBLIC, "applyNoArg", "()Ljava/lang/String;", null, null);
		apply.visitCode();
		apply.visitVarInsn(Opcodes.ALOAD, 0);
		apply.visitVarInsn(Opcodes.ALOAD, 0);
		apply.visitFieldInsn(Opcodes.GETFIELD, owner, "access", "Ljava/lang/String;");
		apply.visitMethodInsn(Opcodes.INVOKESPECIAL, owner, "format", "(Ljava/lang/String;)Ljava/lang/String;", false);
		apply.visitInsn(Opcodes.ARETURN);
		apply.visitMaxs(0, 0);
		apply.visitEnd();

		MethodVisitor fmt = cw.visitMethod(Opcodes.ACC_PRIVATE, "format", "(Ljava/lang/String;)Ljava/lang/String;", null, null);
		fmt.visitCode();
		fmt.visitLdcInsn("applied:");
		fmt.visitVarInsn(Opcodes.ALOAD, 1);
		fmt.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "concat", "(Ljava/lang/String;)Ljava/lang/String;", false);
		fmt.visitInsn(Opcodes.ARETURN);
		fmt.visitMaxs(0, 0);
		fmt.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] buildInterface(String iface) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE, iface, null, "java/lang/Object", null);
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] buildImpl(String impl, String iface) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, impl, null, "java/lang/Object", new String[] { iface });
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] buildCarrierWithSingleArgCtor(String owner, String paramDesc) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "listener", paramDesc, null, null);
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(" + paramDesc + ")V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitVarInsn(Opcodes.ALOAD, 1);
		init.visitFieldInsn(Opcodes.PUTFIELD, owner, "listener", paramDesc);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();
		MethodVisitor get = cw.visitMethod(Opcodes.ACC_PUBLIC, "getListener", "()Ljava/lang/Object;", null, null);
		get.visitCode();
		get.visitVarInsn(Opcodes.ALOAD, 0);
		get.visitFieldInsn(Opcodes.GETFIELD, owner, "listener", paramDesc);
		get.visitInsn(Opcodes.ARETURN);
		get.visitMaxs(0, 0);
		get.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] buildPortWithSingleArgCtor(String owner, String paramDesc) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "listener", paramDesc, null, null);
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(" + paramDesc + ")V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitVarInsn(Opcodes.ALOAD, 1);
		init.visitFieldInsn(Opcodes.PUTFIELD, owner, "listener", paramDesc);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] buildCarrierClass(String owner) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "dataMaps", "Ljava/util/Map;", null, null);

		// <clinit>: dataMaps = Map.of();
		MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
		clinit.visitCode();
		clinit.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/Map", "of", "()Ljava/util/Map;", true);
		clinit.visitFieldInsn(Opcodes.PUTSTATIC, owner, "dataMaps", "Ljava/util/Map;");
		clinit.visitInsn(Opcodes.RETURN);
		clinit.visitMaxs(0, 0);
		clinit.visitEnd();

		// public static void initData() { Map m = new HashMap(); m.put("carrierKey", "carrierVal"); dataMaps = Collections.unmodifiableMap(m); }
		MethodVisitor initData = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "initData", "()V", null, null);
		initData.visitCode();
		initData.visitTypeInsn(Opcodes.NEW, "java/util/HashMap");
		initData.visitInsn(Opcodes.DUP);
		initData.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/HashMap", "<init>", "()V", false);
		initData.visitInsn(Opcodes.DUP);
		initData.visitLdcInsn("carrierKey");
		initData.visitLdcInsn("carrierVal");
		initData.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Map", "put",
				"(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true);
		initData.visitInsn(Opcodes.POP);
		initData.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/Collections", "unmodifiableMap",
				"(Ljava/util/Map;)Ljava/util/Map;", false);
		initData.visitFieldInsn(Opcodes.PUTSTATIC, owner, "dataMaps", "Ljava/util/Map;");
		initData.visitInsn(Opcodes.RETURN);
		initData.visitMaxs(0, 0);
		initData.visitEnd();

		// public static Map getData() { return dataMaps; }
		MethodVisitor getData = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "getData", "()Ljava/util/Map;", null, null);
		getData.visitCode();
		getData.visitFieldInsn(Opcodes.GETSTATIC, owner, "dataMaps", "Ljava/util/Map;");
		getData.visitInsn(Opcodes.ARETURN);
		getData.visitMaxs(0, 0);
		getData.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] buildPortingClass(String owner) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "dataMaps", "Ljava/util/Map;", null, null);
		cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "missingField", "I", null, null);

		// Valid extra helper: public static void registerExtra(String k, String v) { dataMaps.put(k, v); }
		MethodVisitor reg = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "registerExtra",
				"(Ljava/lang/String;Ljava/lang/String;)V", null, null);
		reg.visitCode();
		reg.visitFieldInsn(Opcodes.GETSTATIC, owner, "dataMaps", "Ljava/util/Map;");
		reg.visitVarInsn(Opcodes.ALOAD, 0);
		reg.visitVarInsn(Opcodes.ALOAD, 1);
		reg.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Map", "put",
				"(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true);
		reg.visitInsn(Opcodes.POP);
		reg.visitInsn(Opcodes.RETURN);
		reg.visitMaxs(0, 0);
		reg.visitEnd();

		// Invalid extra helper referencing missingField -> must be rejected cleanly.
		MethodVisitor broken = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "brokenHelper", "()I", null, null);
		broken.visitCode();
		broken.visitFieldInsn(Opcodes.GETSTATIC, owner, "missingField", "I");
		broken.visitInsn(Opcodes.IRETURN);
		broken.visitMaxs(0, 0);
		broken.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}
}
