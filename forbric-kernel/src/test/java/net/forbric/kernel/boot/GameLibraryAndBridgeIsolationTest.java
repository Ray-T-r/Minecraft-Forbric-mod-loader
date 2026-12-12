/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import net.forbric.kernel.discovery.LoaderPluginJudge;

class GameLibraryAndBridgeIsolationTest {
	@TempDir
	Path tempDir;

	@AfterEach
	void reset() {
		System.clearProperty("forbric.gameLibraryManifestMixins");
		System.clearProperty(LoaderPluginJudge.ISOLATE_BRIDGE_PROPERTY);
	}

	@Test
	void gameLibraryManifestMixinConfigsCollectedAndPlainJarIgnored() throws Exception {
		Path gameLib = tempDir.resolve("gamelib-helper.jar");
		Manifest mf = new Manifest();
		mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
		mf.getMainAttributes().putValue("FMLModType", "GAMELIBRARY");
		mf.getMainAttributes().putValue("MixinConfigs", "helper.init.mixins.json, missing.mixins.json");
		mf.getMainAttributes().putValue("Automatic-Module-Name", "sample.gamelib");
		try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(gameLib), mf)) {
			out.putNextEntry(new JarEntry("helper.init.mixins.json"));
			out.write("{\"package\":\"pkg\",\"mixins\":[]}".getBytes(StandardCharsets.UTF_8));
			out.closeEntry();
		}

		// Plain jar without FMLModType must still ignore manifest MixinConfigs.
		Path plain = tempDir.resolve("plain.jar");
		Manifest plainMf = new Manifest();
		plainMf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
		plainMf.getMainAttributes().putValue("MixinConfigs", "plain.mixins.json");
		try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(plain), plainMf)) {
			out.putNextEntry(new JarEntry("plain.mixins.json"));
			out.write("{\"package\":\"pkg\",\"mixins\":[]}".getBytes(StandardCharsets.UTF_8));
			out.closeEntry();
		}

		List<KernelForgeFamilyMixins.ForgeMixinConfig> found =
				KernelBoot.discoverForgeMixinConfigs(List.of(gameLib, plain), "test jar");
		assertEquals(1, found.size(), "only GAMELIBRARY manifest MixinConfig present in jar is collected");
		assertEquals("helper.init.mixins.json", found.getFirst().config());
		assertEquals("sample.gamelib", found.getFirst().modId());

		// Negative control: switch off disables GAMELIBRARY manifest MixinConfigs.
		System.setProperty("forbric.gameLibraryManifestMixins", "off");
		assertTrue(KernelBoot.discoverForgeMixinConfigs(List.of(gameLib), "test jar").isEmpty());
	}

	@Test
	void isolatesForeignFabricBridgeEarlyServiceEvenWithNeoForgeToml() throws Exception {
		Path bridge = tempDir.resolve("foreign-bridge.jar");
		try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(bridge))) {
			out.putNextEntry(new JarEntry("META-INF/neoforge.mods.toml"));
			out.write("modLoader=\"javafml\"\nloaderVersion=\"[4,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"bridge\"\nversion=\"1.0\"\n"
					.getBytes(StandardCharsets.UTF_8));
			out.closeEntry();
			out.putNextEntry(new JarEntry("META-INF/services/net.neoforged.neoforgespi.locating.IModFileCandidateLocator"));
			out.write("pkg.BridgeLocator\n".getBytes(StandardCharsets.UTF_8));
			out.closeEntry();
			out.putNextEntry(new JarEntry("pkg/BridgeLocator.class"));
			out.write(classReferencingFabricLoaderImpl("pkg/BridgeLocator"));
			out.closeEntry();
		}

		assertFalse(LoaderPluginJudge.pluginServices(bridge).isEmpty(),
				"early-service locator referencing FabricLoaderImpl is structurally refused");

		// Negative control: switch off stops isolating it.
		System.setProperty(LoaderPluginJudge.ISOLATE_BRIDGE_PROPERTY, "off");
		assertTrue(LoaderPluginJudge.pluginServices(bridge).isEmpty());
	}

	private static byte[] classReferencingFabricLoaderImpl(String internalName) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "boot", "()V", null, null);
		mv.visitCode();
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, "net/fabricmc/loader/impl/FabricLoaderImpl", "getInstance",
				"()Lnet/fabricmc/loader/impl/FabricLoaderImpl;", false);
		mv.visitInsn(Opcodes.POP);
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(1, 1);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}
}
