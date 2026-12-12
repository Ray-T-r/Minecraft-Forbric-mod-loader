/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.*;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import net.forbric.api.Ecosystem;
import net.forbric.api.ModCatalog;
import net.forbric.kernel.ExpectCaught;
import net.forbric.kernel.mixin.NativeAbsentTargets;
import net.forbric.kernel.transform.VanillaMemberTwinInjector;

/**
 * The audit of Fabric jars calling a vanilla method NeoForge's game lacks, over synthetic jars and the shipped censuses:
 * a call of one no twin gives back is named, with what the base declares under its name; a call a twin serves, a method
 * the native-only census does not list, and one this launch's base declares after all are not.
 */
@ResourceLock("ModCatalog")
class NativeOnlyMemberAuditTest {
	/** Vanilla's six-argument item-group constructor: now given back by VanillaMemberTwinInjector's builder-ctor twin. */
	private static final String TAB = "net/minecraft/world/item/CreativeModeTab";
	private static final String TAB_VANILLA = "(Lnet/minecraft/world/item/CreativeModeTab$Row;ILnet/minecraft/world/item/CreativeModeTab$Type;"
			+ "Lnet/minecraft/network/chat/Component;Ljava/util/function/Supplier;"
			+ "Lnet/minecraft/world/item/CreativeModeTab$DisplayItemsGenerator;)V";
	/** An un-twinned vanilla constructor absent from NeoForge's base. */
	private static final String UNTWINNED = "com/mojang/blaze3d/vulkan/VulkanRenderPass";
	private static final String UNTWINNED_DESC = "(Lcom/mojang/blaze3d/vulkan/VulkanDevice;Lcom/mojang/blaze3d/vulkan/VulkanCommandEncoder;"
			+ "Lorg/lwjgl/vulkan/VkCommandBuffer;Lcom/mojang/blaze3d/vulkan/checkpoints/CheckpointExtension$CheckpointStorage;"
			+ "Lcom/mojang/blaze3d/systems/RenderPass$RenderArea;IIZLjava/util/function/Supplier;)V";
	/** Vanilla's five-argument loot-pool constructor: NeoForge appended an Optional, so a census twin gives it back. */
	private static final String POOL = "net/minecraft/world/level/storage/loot/LootPool";
	private static final String POOL_VANILLA = "(Ljava/util/List;Ljava/util/List;Ljava/util/List;"
			+ "Lnet/minecraft/world/level/storage/loot/providers/number/NumberProvider;"
			+ "Lnet/minecraft/world/level/storage/loot/providers/number/NumberProvider;)V";
	/** A hand-written twin's: vanilla's payload codec. */
	private static final String[] CODEC = {"net/minecraft/network/protocol/common/custom/CustomPacketPayload", "codec",
			"(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$FallbackProvider;Ljava/util/List;)"
					+ "Lnet/minecraft/network/codec/StreamCodec;"};

	private List<ModCatalog.Entry> previous;

	@AfterEach
	void forget() {
		NativeOnlyMemberAudit.reset();
		System.clearProperty(NativeOnlyMemberAudit.SWITCH);
		if (previous != null) ModCatalog.publish(previous);
	}

	@Test
	void premisesTheShippedCensusesHold() {
		assertTrue(NativeAbsentTargets.vanillaOnly(TAB, "<init>", TAB_VANILLA), "the base lacks vanilla's item-group constructor");
		assertTrue(VanillaMemberTwinInjector.twinsMethod(TAB, "<init>", TAB_VANILLA), "builder-backed census twin gives it back");
		assertTrue(NativeAbsentTargets.vanillaOnly(UNTWINNED, "<init>", UNTWINNED_DESC), "the base lacks this vanilla constructor");
		assertFalse(VanillaMemberTwinInjector.twinsMethod(UNTWINNED, "<init>", UNTWINNED_DESC), "and no twin gives it back");
		assertTrue(NativeAbsentTargets.vanillaOnly(POOL, "<init>", POOL_VANILLA), "the base lacks vanilla's loot-pool constructor");
		assertTrue(VanillaMemberTwinInjector.twinsMethod(POOL, "<init>", POOL_VANILLA), "a census twin gives it back");
		assertTrue(NativeAbsentTargets.vanillaOnly(CODEC[0], CODEC[1], CODEC[2]));
		assertTrue(VanillaMemberTwinInjector.twinsMethod(CODEC[0], CODEC[1], CODEC[2]), "a hand-written twin gives it back");
	}

	@Test
	void aCallNoTwinServesIsNamedWithWhatTheBaseDeclaresInstead(@TempDir Path dir) throws Exception {
		Path base = jar(dir, "base.jar", UNTWINNED, declaring(UNTWINNED, "<init>", "(I)V"));
		NativeOnlyMemberAudit.scan(List.of(jar(dir, "itemgroups.jar", "com/example/Calls", caller(UNTWINNED, "<init>", UNTWINNED_DESC, false))), base, "SERVER");
		assertEquals(Map.of("itemgroups.jar", Set.of(UNTWINNED + "#<init>" + UNTWINNED_DESC)), NativeOnlyMemberAudit.hits());
	}

	@Test
	void callsATwinServesOrTheCensusDoesNotListOrTheBaseDeclaresAreNotFindings(@TempDir Path dir) throws Exception {
		Path base = jar(dir, "base.jar", UNTWINNED, declaring(UNTWINNED, "<init>", UNTWINNED_DESC));
		NativeOnlyMemberAudit.scan(List.of(
				jar(dir, "pool.jar", "com/example/Calls", caller(POOL, "<init>", POOL_VANILLA, false)),
				jar(dir, "tab.jar", "com/example/Calls", caller(TAB, "<init>", TAB_VANILLA, false)),
				jar(dir, "codec.jar", "com/example/Calls", caller(CODEC[0], CODEC[1], CODEC[2], true)),
				jar(dir, "plain.jar", "com/example/Calls", caller("net/minecraft/world/item/Item", "toString", "()Ljava/lang/String;", false)),
				jar(dir, "declared.jar", "com/example/Calls", caller(UNTWINNED, "<init>", UNTWINNED_DESC, false))), base, "SERVER");
		assertEquals(Map.of(), NativeOnlyMemberAudit.hits(), "a census twin, a hand-written twin, a method the census does not "
				+ "list, and one this launch's base declares");
	}

	/**
	 * A call only code {@code @Environment} strips on this side makes never runs here: a client-only class on a dedicated
	 * server, or a client-only method of a common class. On the client both are named.
	 */
	@Test
	void aCallOnlyTheOtherSidesCodeMakesIsNotAFindingOnThisSide(@TempDir Path dir) throws Exception {
		byte[] clientClass = environment(caller(UNTWINNED, "<init>", UNTWINNED_DESC, false), true);
		byte[] clientMethod = environment(caller(UNTWINNED, "<init>", UNTWINNED_DESC, false), false);
		List<Path> jars = List.of(jar(dir, "clientclass.jar", "com/example/Calls", clientClass),
				jar(dir, "clientmethod.jar", "com/example/Calls", clientMethod));
		NativeOnlyMemberAudit.scan(jars, null, "SERVER");
		assertEquals(Map.of(), NativeOnlyMemberAudit.hits(), "stripped on a dedicated server");
		NativeOnlyMemberAudit.scan(jars, null, "CLIENT");
		assertEquals(Set.of("clientclass.jar", "clientmethod.jar"), NativeOnlyMemberAudit.hits().keySet(), "run on the client");
	}

	@Test
	void withoutABaseTheCensusIsTakenAsItIs(@TempDir Path dir) throws Exception {
		NativeOnlyMemberAudit.scan(List.of(jar(dir, "itemgroups.jar", "com/example/Calls", caller(UNTWINNED, "<init>", UNTWINNED_DESC, false))), null, "SERVER");
		assertEquals(Set.of("itemgroups.jar"), NativeOnlyMemberAudit.hits().keySet());
	}

	@ExpectCaught("could not parse a class in junk.jar")
	@Test
	void unreadableBytesNameNobody() {
		NativeOnlyMemberAudit.note("junk.jar", new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 1, 2, 3},
				new NativeOnlyMemberAudit.BaseClasses(null), "SERVER");
		assertTrue(NativeOnlyMemberAudit.hits().isEmpty());
	}

	@Test
	void reportMarksOnlyTheJarsModsAndLeavesFailedSticky(@TempDir Path dir) throws Exception {
		previous = ModCatalog.everything();
		ModCatalog.publish(List.of(
				new ModCatalog.Entry(Ecosystem.FABRIC, "itemgroups", "Item Groups", "1", "", List.of(), "itemgroups.jar", "", ""),
				new ModCatalog.Entry(Ecosystem.FABRIC, "other", "Other", "1", "", List.of(), "other.jar", "", ""),
				new ModCatalog.Entry(Ecosystem.FABRIC, "broken", "Broken", "1", "", List.of(), "broken.jar", "", "")));
		ModCatalog.mark("broken", ModCatalog.Status.FAILED, "its entrypoint threw");
		Path base = jar(dir, "base.jar", UNTWINNED, declaring(UNTWINNED, "<init>", "(I)V"));
		byte[] calls = caller(UNTWINNED, "<init>", UNTWINNED_DESC, false);
		NativeOnlyMemberAudit.scan(List.of(jar(dir, "itemgroups.jar", "com/example/Calls", calls),
				jar(dir, "other.jar", "com/example/Calls", caller(POOL, "<init>", POOL_VANILLA, false)),
				jar(dir, "broken.jar", "com/example/Calls", calls)), base, "SERVER");
		NativeOnlyMemberAudit.report();
		List<ModCatalog.Entry> failures = ModCatalog.failures();
		ModCatalog.Entry hit = failures.stream().filter(e -> e.modId().equals("itemgroups")).findFirst().orElse(null);
		assertTrue(hit != null && hit.status() == ModCatalog.Status.DEGRADED
				&& hit.statusDetail().startsWith("calls vanilla's VulkanRenderPass.<init>(")
				&& hit.statusDetail().contains("which NeoForge's game has only as VulkanRenderPass.<init>(int)"),
				String.valueOf(hit));
		assertTrue(failures.stream().noneMatch(e -> e.modId().equals("other")), "a call a twin serves marks nobody");
		ModCatalog.Entry broken = failures.stream().filter(e -> e.modId().equals("broken")).findFirst().orElse(null);
		assertTrue(broken != null && broken.status() == ModCatalog.Status.FAILED, "FAILED outranks DEGRADED: " + broken);
	}

	@Test
	void switchedOffItScansNothing(@TempDir Path dir) throws Exception {
		System.setProperty(NativeOnlyMemberAudit.SWITCH, "off");
		NativeOnlyMemberAudit.scan(List.of(jar(dir, "itemgroups.jar", "com/example/Calls", caller(TAB, "<init>", TAB_VANILLA, false))), null, "SERVER");
		assertTrue(NativeOnlyMemberAudit.hits().isEmpty());
	}

	/** A class whose one method calls {@code owner.name desc} (a constructor with invokespecial on a fresh instance). */
	private static byte[] caller(String owner, String name, String desc, boolean isStatic) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "com/example/Calls", null, "java/lang/Object", null);
		MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "call", "()V", null, null);
		m.visitCode();
		if (name.equals("<init>")) {
			m.visitTypeInsn(Opcodes.NEW, owner);
			m.visitMethodInsn(Opcodes.INVOKESPECIAL, owner, name, desc, false);
		} else {
			m.visitMethodInsn(isStatic ? Opcodes.INVOKESTATIC : Opcodes.INVOKEVIRTUAL, owner, name, desc, false);
		}
		m.visitInsn(Opcodes.RETURN);
		m.visitMaxs(8, 0);
		m.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** {@code classBytes} with Fabric's {@code @Environment(CLIENT)} on the class, or else on its {@code call} method. */
	private static byte[] environment(byte[] classBytes, boolean onTheClass) {
		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(classBytes).accept(node, 0);
		org.objectweb.asm.tree.AnnotationNode client = new org.objectweb.asm.tree.AnnotationNode("Lnet/fabricmc/api/Environment;");
		client.visitEnum("value", "Lnet/fabricmc/api/EnvType;", "CLIENT");
		if (onTheClass) node.invisibleAnnotations = new java.util.ArrayList<>(List.of(client));
		else node.methods.stream().filter(m -> m.name.equals("call")).findFirst().orElseThrow().invisibleAnnotations
				= new java.util.ArrayList<>(List.of(client));
		ClassWriter writer = new ClassWriter(0);
		node.accept(writer);
		return writer.toByteArray();
	}

	/** {@code owner} declaring one method {@code name desc}. */
	private static byte[] declaring(String owner, String name, String desc) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
		cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, name, desc, null, null).visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static Path jar(Path dir, String name, String className, byte[] classBytes) throws Exception {
		Path jar = dir.resolve(name);
		try (OutputStream out = Files.newOutputStream(jar); ZipOutputStream zip = new ZipOutputStream(out)) {
			zip.putNextEntry(new ZipEntry(className + ".class"));
			zip.write(classBytes);
			zip.closeEntry();
		}
		return jar;
	}
}
