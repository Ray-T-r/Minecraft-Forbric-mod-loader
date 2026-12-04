/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.fabric;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.impl.launch.FabricLauncher;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;
import net.forbric.kernel.classloading.DelegationPolicy;
import net.forbric.kernel.classloading.ForbricClassLoader;

/**
 * Fabric Loader's internal launcher, as a mod compiled against Fabric Loader calls it through
 * {@code FabricLauncherBase.getLauncher()}: every member answered from the kernel's game loader.
 *
 * <p>OneConfig, with no Mod Menu installed, unpacks a Mod Menu API stand-in, adds it with {@code addToClassPath} and
 * then {@code loadIntoTarget}s its own class that talks to it. The interface used to stop at the four members someone
 * had seen called, so that fifth call was a {@code NoSuchMethodError} OneConfig swallowed, and no other mod's config
 * screen ever reached its own.
 */
@ResourceLock("system-properties")
class FabricLauncherInternalsTest {
	private static final String TARGET = "launcherprobe.Target";
	private static final String PLAIN = "launcherprobe.Plain";

	@TempDir
	Path dir;

	private FabricLauncher before;
	private ForbricClassLoader loader;
	private Path jar;

	@BeforeEach
	void install() throws Exception {
		before = FabricLauncherBase.getLauncher();
		jar = dir.resolve("unpacked.jar");
		Manifest manifest = new Manifest();
		manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
		manifest.getMainAttributes().putValue("Implementation-Title", "launcher probe");
		try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
			put(out, TARGET.replace('.', '/') + ".class", throwingInitialiser(TARGET));
			put(out, PLAIN.replace('.', '/') + ".class", throwingInitialiser(PLAIN));
			put(out, "launcherprobe/data.txt", "payload".getBytes(StandardCharsets.UTF_8));
		}
		loader = new ForbricClassLoader(new URL[] { jar.toUri().toURL() }, getClass().getClassLoader());
		KernelFabricLauncher.install(loader, EnvType.SERVER);
	}

	@AfterEach
	void restore() throws Exception {
		FabricLauncherBase.setLauncher(before);
		loader.close();
		System.clearProperty("forbric.fabricImpl");
	}

	@Test
	void loadIntoTargetDefinesAModClassInTheGameLoaderWithoutInitialisingIt() throws Exception {
		FabricLauncher launcher = FabricLauncherBase.getLauncher();
		assertFalse(launcher.isClassLoaded(TARGET), "nothing has asked for it yet");

		// The class's initialiser throws: had loadIntoTarget run it, this call would have thrown.
		Class<?> loaded = launcher.loadIntoTarget(TARGET);

		assertSame(loader, loaded.getClassLoader(), "defined by the game's loader, through its pipeline");
		assertTrue(launcher.isClassLoaded(TARGET));
		assertSame(loaded, launcher.loadIntoTarget(TARGET), "the same class the second time");
		assertSame(String.class, launcher.loadIntoTarget("java.lang.String"), "a library class from the parent, as anywhere");
		assertThrows(ClassNotFoundException.class, () -> launcher.loadIntoTarget("launcherprobe.Absent"));
		assertFalse(launcher.isClassLoaded(PLAIN), "isClassLoaded only reports, it loads nothing");
	}

	@Test
	void classBytesComeRawOrAsMixinIsHandedThem() throws Exception {
		FabricLauncher launcher = FabricLauncherBase.getLauncher();
		byte[] raw = throwingInitialiser(TARGET);
		assertArrayEquals(raw, launcher.getClassByteArray(TARGET, false));
		assertArrayEquals(raw, launcher.getClassByteArray(TARGET.replace('.', '/'), false), "an internal name works too");
		// No transformer is installed on this loader, so the pre-Mixin pipeline hands the bytes back as they are.
		assertArrayEquals(raw, launcher.getClassByteArray(TARGET, true));
		assertNull(launcher.getClassByteArray("launcherprobe.Absent", false));
		assertFalse(launcher.isClassLoaded(TARGET), "reading bytes defines nothing");
	}

	/** Bytes offered to the loader (no jar holds them) are found the same way with or without transformers. */
	@Test
	void offeredClassBytesAreFoundBothWays() throws Exception {
		FabricLauncher launcher = FabricLauncherBase.getLauncher();
		String offered = "launcherprobe.Offered";
		byte[] bytes = throwingInitialiser(offered);
		loader.putGeneratedClass(offered.replace('.', '/'), bytes);
		assertArrayEquals(bytes, launcher.getClassByteArray(offered, true));
		assertArrayEquals(bytes, launcher.getClassByteArray(offered, false), "raw finds what the pipeline finds");
	}

	@Test
	void resourcesManifestsAndTheClassPathAreTheGameLoaders() throws Exception {
		FabricLauncher launcher = FabricLauncherBase.getLauncher();
		try (InputStream in = launcher.getResourceAsStream("launcherprobe/data.txt")) {
			assertEquals("payload", new String(in.readAllBytes(), StandardCharsets.UTF_8));
		}
		assertEquals("launcher probe", launcher.getManifest(jar).getMainAttributes().getValue("Implementation-Title"));
		Path exploded = Files.createDirectories(dir.resolve("exploded/META-INF"));
		try (OutputStream out = Files.newOutputStream(exploded.resolve("MANIFEST.MF"))) {
			out.write("Manifest-Version: 1.0\nImplementation-Title: exploded\n".getBytes(StandardCharsets.UTF_8));
		}
		assertEquals("exploded", launcher.getManifest(dir.resolve("exploded")).getMainAttributes().getValue("Implementation-Title"));
		assertNull(launcher.getManifest(Files.createDirectories(dir.resolve("bare"))), "a directory with no manifest has none");
		assertTrue(launcher.getClassPath().contains(jar.toAbsolutePath().normalize()), launcher.getClassPath().toString());
	}

	@Test
	void theLauncherIsAFabricLauncherBaseOnTheGamesSide() throws Exception {
		FabricLauncher launcher = FabricLauncherBase.getLauncher();
		assertInstanceOf(FabricLauncherBase.class, launcher, "Fabric Loader's launchers extend its base; mods may test for it");
		assertFalse(launcher.isDevelopment());
		assertEquals("net.minecraft.server.Main", launcher.getEntrypoint());
		KernelFabricLauncher.install(loader, EnvType.CLIENT);
		assertEquals("net.minecraft.client.main.Main", FabricLauncherBase.getLauncher().getEntrypoint());
		assertNotNull(FabricLauncherBase.getProperties());
		// Accepted and ignored: one loader, no per-jar package filter, no parent classpath for a mod to narrow.
		launcher.setAllowedPrefixes(jar, "launcherprobe");
		launcher.setValidParentClassPath(java.util.List.of(jar));
		assertSame(loader, FabricLauncherBase.getLauncher().getTargetClassLoader());
	}

	/** One copy, the kernel's, and one the switch never takes away: the launcher existed before it. */
	@Test
	void theLauncherIsPinnedAndNeverWithheld() throws Exception {
		assertTrue(DelegationPolicy.alwaysParent(FabricLauncher.class.getName()));
		assertTrue(DelegationPolicy.alwaysParent(FabricLauncherBase.class.getName()));
		System.setProperty("forbric.fabricImpl", "off");
		assertSame(FabricLauncherBase.class, loader.loadClass(FabricLauncherBase.class.getName()));
	}

	private static void put(JarOutputStream out, String name, byte[] bytes) throws Exception {
		out.putNextEntry(new JarEntry(name));
		out.write(bytes);
		out.closeEntry();
	}

	/** A class whose static initialiser throws, so running it is observable. */
	private static byte[] throwingInitialiser(String binaryName) {
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
		writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, binaryName.replace('.', '/'), null, "java/lang/Object", null);
		MethodVisitor clinit = writer.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
		clinit.visitCode();
		clinit.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException");
		clinit.visitInsn(Opcodes.DUP);
		clinit.visitLdcInsn("initialised");
		clinit.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "(Ljava/lang/String;)V", false);
		clinit.visitInsn(Opcodes.ATHROW);
		clinit.visitMaxs(0, 0);
		clinit.visitEnd();
		writer.visitEnd();
		return writer.toByteArray();
	}
}
