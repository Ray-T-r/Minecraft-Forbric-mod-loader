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

package net.forbric.kernel.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.api.ModPresence;
import net.forbric.kernel.LoggingStandIns;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import net.forbric.kernel.discovery.ForbricModDiscoverer;

/**
 * Every mod descriptor the kernel hands a NeoForge mod is the concrete FML class the carrier's API promises.
 *
 * <p>NeoForge's public API narrows its SPI interfaces with covariant returns ({@code javap} on the staged
 * {@code neoforge-runtime.jar}): {@code ModInfo.getOwningFile()} returns {@code ModFileInfo}, {@code ModFileInfo.getFile()}
 * returns {@code ModFile}, {@code ModList.fileById} is a {@code Map<String, ModFileInfo>} and {@code ModList.fileToLine}
 * casts to {@code ModFileInfo}. Natively every {@code IModInfo} a mod meets through {@code ModList} is a {@code ModInfo},
 * so a mod may — and does — {@code checkcast} its way down. The kernel's own {@code KernelModInfo}/{@code KernelModFileInfo}
 * /{@code KernelModFile} implemented the interfaces only: an unguarded cast threw {@code ClassCastException} out of the
 * mod's constructor (Better ModList's {@code NeoforgeMod.<init>}), and a guarded one took its "not FML" branch and
 * silently lost the mod's issue tracker (architectury's {@code PlatformImpl$ModImpl.getIssueTracker}).
 *
 * <p>The probe classes below are generated with exactly the instruction shapes those mods compile to, so what is
 * judged is the JVM's own {@code checkcast} and {@code instanceof}, not a reflective approximation of them.
 */
class KernelContainersConcreteTypesTest {
	private static final String MOD_INFO = "net/neoforged/fml/loading/moddiscovery/ModInfo";
	private static final String MOD_FILE_INFO = "net/neoforged/fml/loading/moddiscovery/ModFileInfo";
	private static final String MOD_FILE = "net/neoforged/fml/loading/moddiscovery/ModFile";
	private static final String I_MOD_INFO = "net/neoforged/neoforgespi/language/IModInfo";
	private static final String I_MOD_FILE_INFO = "net/neoforged/neoforgespi/language/IModFileInfo";
	private static final String ATTRIBUTES = "net/neoforged/neoforgespi/locating/ModFileDiscoveryAttributes";
	private static final String SCAN_DATA = "net/neoforged/neoforgespi/language/ModFileScanData";
	private static final String MOD_ANNOTATION = "Lnet/neoforged/fml/common/Mod;";
	private static final String PROBE = "forbrictest/ConcreteDescriptorProbe";

	@TempDir Path temp;

	@AfterEach
	void clear() {
		ModPresence.publishForgeFamily(List.of());
		ModPresence.publishFabric(List.of());
	}

	/**
	 * Every way the kernel builds a descriptor: a NeoForge mod's info, its container's, the {@code "minecraft"}
	 * container's, a presence alias with no jar, and the Fabric mod a universal jar's other half is described as.
	 */
	@Test
	void everyDescriptorTheKernelBuildsIsFmlsConcreteTypeAllTheWayDown() throws Exception {
		Path jar = neoJar("concrete.jar", "concretemod");
		Path universal = universalJar("universal.jar", "fabricside", "neoside");
		ModPresence.publishForgeFamily(new ForbricModDiscoverer().discoverJar(jar));
		try (URLClassLoader runtime = runtimeLoader()) {
			Map<String, Object> infos = new LinkedHashMap<>();
			infos.put("KernelContainers.modInfo", modInfo(runtime, "concretemod", jar));
			infos.put("KernelContainers.container(...).getModInfo()",
					call(container(runtime, "concretemod", jar), "getModInfo"));
			infos.put("KernelContainers.minecraftContainer().getModInfo()",
					call(gameSide(runtime).getMethod("minecraftContainer").invoke(null), "getModInfo"));
			infos.put("a presence alias", modInfo(runtime, "aliasmod", null));
			infos.put("a Fabric declarer", fabricInfo(runtime, "fabricside", universal,
					declared(universal, Ecosystem.FABRIC)));

			Class<?> modInfo = type(runtime, MOD_INFO), fileInfo = type(runtime, MOD_FILE_INFO), file = type(runtime, MOD_FILE);
			List<String> wrong = new ArrayList<>();
			for (Map.Entry<String, Object> entry : infos.entrySet()) {
				Object info = entry.getValue();
				Object owning = call(info, "getOwningFile");
				Object modFile = call(owning, "getFile");
				if (!modInfo.isInstance(info)) wrong.add(entry.getKey() + ": " + info.getClass().getName() + " is no ModInfo");
				if (!fileInfo.isInstance(owning)) wrong.add(entry.getKey() + ": its owning file " + owning.getClass().getName()
						+ " is no ModFileInfo");
				if (!file.isInstance(modFile)) wrong.add(entry.getKey() + ": its file " + modFile.getClass().getName()
						+ " is no ModFile");
				if (call(modFile, "getDiscoveryAttributes") == null) wrong.add(entry.getKey()
						+ ": its file's getDiscoveryAttributes() is null, which no FML-discovered file answers");
			}
			assertEquals(List.of(), wrong);

			// The game's own container describes the game, as NeoForge's MinecraftModInfo does.
			Object minecraft = infos.get("KernelContainers.minecraftContainer().getModInfo()");
			assertEquals("Minecraft", call(minecraft, "getDisplayName"));
			assertEquals("Mojang Studios, All Rights Reserved", call(call(minecraft, "getOwningFile"), "getLicense"));
		}
	}

	/**
	 * Better ModList's {@code NeoforgeMod.<init>}, instruction for instruction: {@code getModInfo().getOwningFile()},
	 * {@code checkcast ModFileInfo}, {@code getFile():ModFile}, {@code getDiscoveryAttributes().parent()}, then the
	 * file's own {@code @Mod} classes out of {@code getScanResult()}. It threw {@code ClassCastException} at the cast.
	 */
	@Test
	void aModThatCastsItsContainersDescriptorsDownReachesItsOwnModClass() throws Exception {
		Path jar = neoJar("concrete.jar", "concretemod");
		ModPresence.publishForgeFamily(new ForbricModDiscoverer().discoverJar(jar));
		try (URLClassLoader runtime = runtimeLoader()) {
			Object container = container(runtime, "concretemod", jar);
			List<?> annotated = (List<?>) probe(runtime, "modClassesOf", container);
			assertEquals(1, annotated.size(), "the jar's one @Mod class: " + annotated);
			assertEquals("probe.concrete.ConcreteMod", String.valueOf(call(call(annotated.get(0), "clazz"), "getClassName")));
		}
	}

	/**
	 * architectury's {@code PlatformImpl$ModImpl.getIssueTracker}: {@code getOwningFile() instanceof ModFileInfo ?
	 * ((ModFileInfo) file).getIssueURL() : null}. It took the second branch on every kernel mod; natively the first, with
	 * the URL the file's top-level {@code issueTrackerURL} declares.
	 */
	@Test
	void aModGuardingItsCastWithInstanceofReadsTheDeclaredIssueTracker() throws Exception {
		Path jar = neoJar("concrete.jar", "concretemod");
		ModPresence.publishForgeFamily(new ForbricModDiscoverer().discoverJar(jar));
		try (URLClassLoader runtime = runtimeLoader()) {
			Object url = probe(runtime, "issueTrackerOf", modInfo(runtime, "concretemod", jar));
			assertEquals("https://tracker.test/concrete/issues", String.valueOf(url));
		}
	}

	/**
	 * The kernel's subclasses are allocated without running FML's constructors, so every private field of the FML class
	 * stays null; a public method of it that the kernel class does not answer itself would run on those nulls. This
	 * holds every public instance method each FML class declares — a carrier upgrade that adds one fails here, not in a
	 * player's game.
	 */
	@Test
	void everyPublicMethodOfTheConcreteTypesIsAnsweredByTheKernelsOwnClass() throws Exception {
		try (URLClassLoader runtime = runtimeLoader()) {
			List<String> unanswered = new ArrayList<>();
			for (String[] pair : new String[][] {
					{"net.forbric.kernel.runtime.KernelModInfo", MOD_INFO},
					{"net.forbric.kernel.runtime.KernelModFileInfo", MOD_FILE_INFO},
					{"net.forbric.kernel.runtime.KernelModFile", MOD_FILE}}) {
				Class<?> kernel = Class.forName(pair[0], false, runtime);
				Class<?> concrete = type(runtime, pair[1]);
				if (!concrete.isAssignableFrom(kernel)) {
					unanswered.add(kernel.getSimpleName() + " is no " + concrete.getSimpleName());
					continue;
				}
				for (Method method : concrete.getDeclaredMethods()) {
					int modifiers = method.getModifiers();
					if (!Modifier.isPublic(modifiers) || Modifier.isStatic(modifiers) || method.isSynthetic()) continue;
					boolean answered = Arrays.stream(kernel.getDeclaredMethods()).anyMatch(own -> !own.isBridge()
							&& own.getName().equals(method.getName())
							&& Arrays.equals(own.getParameterTypes(), method.getParameterTypes()));
					if (!answered) unanswered.add(kernel.getSimpleName() + " leaves " + concrete.getSimpleName() + "."
							+ method.getName() + Arrays.toString(method.getParameterTypes()) + " to FML's unset fields");
				}
			}
			assertEquals(List.of(), unanswered);
		}
	}

	// --- the probe: a mod's bytecode, generated --------------------------------------------------------------------

	private static Object probe(ClassLoader runtime, String method, Object argument) throws Exception {
		byte[] bytes = probeClass();
		ClassLoader mod = new ClassLoader(runtime) {
			@Override
			protected Class<?> findClass(String name) throws ClassNotFoundException {
				if (!name.equals(PROBE.replace('/', '.'))) throw new ClassNotFoundException(name);
				return defineClass(name, bytes, 0, bytes.length);
			}
		};
		Method entry = mod.loadClass(PROBE.replace('/', '.')).getMethod(method, Object.class);
		try {
			return entry.invoke(null, argument);
		} catch (InvocationTargetException thrown) {
			throw new AssertionError("the mod's own bytecode threw " + thrown.getCause(), thrown.getCause());
		}
	}

	private static byte[] probeClass() {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES) {
			@Override
			protected String getCommonSuperClass(String first, String second) {
				return "java/lang/Object";
			}
		};
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, PROBE, null, "java/lang/Object", null);

		// NeoforgeMod.<init> 65-93, 824-834, 867-883.
		MethodVisitor walk = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "modClassesOf",
				"(Ljava/lang/Object;)Ljava/lang/Object;", null, null);
		walk.visitCode();
		walk.visitVarInsn(Opcodes.ALOAD, 0);
		walk.visitTypeInsn(Opcodes.CHECKCAST, "net/neoforged/fml/ModContainer");
		walk.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/neoforged/fml/ModContainer", "getModInfo",
				"()L" + I_MOD_INFO + ";", false);
		walk.visitMethodInsn(Opcodes.INVOKEINTERFACE, I_MOD_INFO, "getOwningFile", "()L" + I_MOD_FILE_INFO + ";", true);
		walk.visitTypeInsn(Opcodes.CHECKCAST, MOD_FILE_INFO);
		walk.visitVarInsn(Opcodes.ASTORE, 1);
		walk.visitVarInsn(Opcodes.ALOAD, 1);
		walk.visitMethodInsn(Opcodes.INVOKEVIRTUAL, MOD_FILE_INFO, "getFile", "()L" + MOD_FILE + ";", false);
		walk.visitMethodInsn(Opcodes.INVOKEVIRTUAL, MOD_FILE, "getDiscoveryAttributes", "()L" + ATTRIBUTES + ";", false);
		walk.visitMethodInsn(Opcodes.INVOKEVIRTUAL, ATTRIBUTES, "parent",
				"()Lnet/neoforged/neoforgespi/locating/IModFile;", false);
		walk.visitInsn(Opcodes.POP);
		walk.visitVarInsn(Opcodes.ALOAD, 1);
		walk.visitMethodInsn(Opcodes.INVOKEVIRTUAL, MOD_FILE_INFO, "getFile", "()L" + MOD_FILE + ";", false);
		walk.visitMethodInsn(Opcodes.INVOKEVIRTUAL, MOD_FILE, "getScanResult", "()L" + SCAN_DATA + ";", false);
		walk.visitLdcInsn(Type.getType(MOD_ANNOTATION));
		walk.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/annotation/ElementType", "TYPE",
				"Ljava/lang/annotation/ElementType;");
		walk.visitMethodInsn(Opcodes.INVOKEVIRTUAL, SCAN_DATA, "getAnnotatedBy",
				"(Ljava/lang/Class;Ljava/lang/annotation/ElementType;)Ljava/util/stream/Stream;", false);
		walk.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/stream/Stream", "toList", "()Ljava/util/List;", true);
		walk.visitInsn(Opcodes.ARETURN);
		walk.visitMaxs(0, 0);
		walk.visitEnd();

		// PlatformImpl$ModImpl.getIssueTracker.
		MethodVisitor issues = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "issueTrackerOf",
				"(Ljava/lang/Object;)Ljava/lang/Object;", null, null);
		issues.visitCode();
		issues.visitVarInsn(Opcodes.ALOAD, 0);
		issues.visitTypeInsn(Opcodes.CHECKCAST, I_MOD_INFO);
		issues.visitMethodInsn(Opcodes.INVOKEINTERFACE, I_MOD_INFO, "getOwningFile", "()L" + I_MOD_FILE_INFO + ";", true);
		issues.visitVarInsn(Opcodes.ASTORE, 1);
		issues.visitVarInsn(Opcodes.ALOAD, 1);
		issues.visitTypeInsn(Opcodes.INSTANCEOF, MOD_FILE_INFO);
		Label notFml = new Label();
		issues.visitJumpInsn(Opcodes.IFEQ, notFml);
		issues.visitVarInsn(Opcodes.ALOAD, 1);
		issues.visitTypeInsn(Opcodes.CHECKCAST, MOD_FILE_INFO);
		issues.visitMethodInsn(Opcodes.INVOKEVIRTUAL, MOD_FILE_INFO, "getIssueURL", "()Ljava/net/URL;", false);
		issues.visitInsn(Opcodes.ARETURN);
		issues.visitLabel(notFml);
		issues.visitInsn(Opcodes.ACONST_NULL);
		issues.visitInsn(Opcodes.ARETURN);
		issues.visitMaxs(0, 0);
		issues.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	// --- reflection over the runtime source set, which the test compile classpath does not carry ---------------

	private static Class<?> gameSide(ClassLoader runtime) throws Exception {
		return Class.forName("net.forbric.kernel.runtime.KernelContainers", true, runtime);
	}

	private static Object modInfo(ClassLoader runtime, String modId, Path jar) throws Exception {
		return gameSide(runtime).getMethod("modInfo", String.class, Path.class).invoke(null, modId, jar);
	}

	/** A container with no event bus: {@code KernelContainers} hands the bus over untyped, and none is read here. */
	private static Object container(ClassLoader runtime, String modId, Path jar) throws Exception {
		return gameSide(runtime).getMethod("container", String.class, Object.class, Path.class).invoke(null, modId, null, jar);
	}

	/** What {@code KernelDeclarationReaders} builds for each Fabric mod it describes: {@code KernelModInfo.of}. */
	private static Object fabricInfo(ClassLoader runtime, String modId, Path jar, DiscoveredMod declared) throws Exception {
		return Class.forName("net.forbric.kernel.runtime.KernelModInfo", true, runtime)
				.getMethod("of", String.class, Path.class, DiscoveredMod.class).invoke(null, modId, jar, declared);
	}

	private static Class<?> type(ClassLoader runtime, String internalName) throws ClassNotFoundException {
		return Class.forName(internalName.replace('/', '.'), false, runtime);
	}

	private static Object call(Object target, String method) throws Exception {
		Method found = target.getClass().getMethod(method);
		found.setAccessible(true);
		return found.invoke(target);
	}

	private static DiscoveredMod declared(Path jar, Ecosystem ecosystem) throws Exception {
		for (DiscoveredMod mod : new ForbricModDiscoverer().discoverJar(jar)) {
			if (mod.getEcosystem() == ecosystem) return mod;
		}
		throw new AssertionError("no " + ecosystem + " declaration in " + jar);
	}

	// --- fixtures ---------------------------------------------------------------------------------------------------

	/** A NeoForge jar declaring {@code modId}, an issue tracker, and one class annotated {@code @Mod(modId)}. */
	private Path neoJar(String name, String modId) throws Exception {
		String toml = "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "issueTrackerURL=\"https://tracker.test/concrete/issues\"\n"
				+ "[[mods]]\nmodId=\"" + modId + "\"\nversion=\"1.2.3\"\ndisplayName=\"Concrete Mod\"\n";
		Path path = temp.resolve(name);
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(path))) {
			put(zip, ForbricModDiscoverer.NEOFORGE_MANIFEST, toml.getBytes(StandardCharsets.UTF_8));
			put(zip, "probe/concrete/ConcreteMod.class", annotatedModClass("probe/concrete/ConcreteMod", modId));
		}
		return path;
	}

	private Path universalJar(String name, String fabricId, String neoId) throws Exception {
		String toml = "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"" + neoId
				+ "\"\nversion=\"1.0.0\"\n";
		Path path = temp.resolve(name);
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(path))) {
			put(zip, ForbricModDiscoverer.NEOFORGE_MANIFEST, toml.getBytes(StandardCharsets.UTF_8));
			put(zip, ForbricModDiscoverer.FABRIC_MANIFEST, ("{\"schemaVersion\":1,\"id\":\"" + fabricId
					+ "\",\"version\":\"3.0.0\"}").getBytes(StandardCharsets.UTF_8));
		}
		return path;
	}

	private static void put(ZipOutputStream zip, String entry, byte[] bytes) throws Exception {
		zip.putNextEntry(new ZipEntry(entry));
		zip.write(bytes);
		zip.closeEntry();
	}

	private static byte[] annotatedModClass(String internalName, String modId) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internalName, null, "java/lang/Object", null);
		AnnotationVisitor mod = cw.visitAnnotation(MOD_ANNOTATION, true);
		mod.visit("value", modId);
		mod.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/**
	 * The compiled game side over the staged carrier, plus what FML's classes initialise against: the logging stand-ins,
	 * and the log4j-api build.gradle hands every test run, which {@code FMLModContainer}'s logger is.
	 */
	private static URLClassLoader runtimeLoader() throws Exception {
		Path compiled = Path.of(System.getProperty("forbric.testRuntimeClasses", "build/classes/java/runtime"));
		Path carrier = TestFixtures.neoCarrier();
		TestFixtures.requireFile(Fixture.STAGED, carrier, "staged carrier absent");
		TestFixtures.require(Fixture.GAME_SIDE, Files.isDirectory(compiled), "staged runtime classes absent");
		List<URL> urls = new ArrayList<>(List.of(compiled.toUri().toURL(), carrier.toUri().toURL()));
		String log4j = System.getProperty("forbric.log4jApiForTests", "");
		if (!log4j.isEmpty() && Files.isRegularFile(Path.of(log4j))) urls.add(Path.of(log4j).toUri().toURL());
		else fail("log4j-api for FMLModContainer's logger absent: '" + log4j + "'");
		return new URLClassLoader(urls.toArray(URL[]::new),
				LoggingStandIns.over(KernelContainersConcreteTypesTest.class.getClassLoader()));
	}
}
