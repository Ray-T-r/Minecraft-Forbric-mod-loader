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

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.api.ModCatalog;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;

/**
 * The "Mod List" section NeoForge adds to every crash report names the mods this instance runs.
 *
 * <p>NeoForge registers it in {@code ModList}'s constructor ({@code CrashReportCallables.registerCrashCallable("Mod List",
 * this::crashReport)}), and the supplier lists {@code ModList.modFiles}, one line per file. The kernel leaves that field
 * empty on purpose (it feeds NeoForge's own resource-pack path; see {@code KernelModLoader.publishModInfos}), so every crash
 * report a Forbric instance wrote said {@code Mod List:} and then a blank line. The supplier now answers from the kernel's
 * catalogue of every running mod, in NeoForge's own line layout, whenever NeoForge's own answer lists nothing.
 */
@ExecutesInjector(ModListCrashReportInjector.class)
class ModListCrashReportInjectorTest {
	private static final String MOD_LIST = "net.neoforged.fml.ModList";
	private static final String HOOK = "net/forbric/kernel/runtime/KernelModListCrashReport";

	// The catalogue is the process's: another test class in this JVM may have published one and left it.
	@BeforeEach
	@AfterEach
	void clearCatalogue() {
		ModCatalog.publish(List.of());
	}

	/** The real carrier's {@code ModList}, rewritten, defined and asked for its crash-report section as CrashReport asks. */
	@Test
	void theCrashReportsModListNamesTheModsTheCatalogueHolds(@TempDir Path work) throws Exception {
		ModCatalog.publish(List.of(
				new ModCatalog.Entry(Ecosystem.NEOFORGE, "crashtest_neo", "Crash Test Neo", "1.2.3", "", List.of(),
						"crashtest-neo-1.2.3.jar", "", ""),
				new ModCatalog.Entry(Ecosystem.FABRIC, "crashtest_fabric", "Crash Test Fabric", "4.5.6", "", List.of(),
						"crashtest-fabric-4.5.6.jar", "", "", ModCatalog.Status.DEGRADED, "a setup phase threw")));

		String section = modListSection(game(work));

		assertTrue(section.contains("crashtest-neo-1.2.3.jar") && section.contains("crashtest_neo"),
				"the NeoForge mod's jar and id are in the crash report's Mod List: [" + section + "]");
		assertTrue(section.contains("crashtest-fabric-4.5.6.jar") && section.contains("crashtest_fabric"),
				"and so is the Fabric mod's — the catalogue is every mod this instance runs: [" + section + "]");
		List<String> lines = section.lines().filter(line -> !line.isBlank()).toList();
		assertEquals(2, lines.size(), "one line per mod: [" + section + "]");
		assertEquals(String.format(java.util.Locale.ENGLISH, "\t\t%-50.50s|%-30.30s|%-30.30s|%-20.20s|%s",
				"crashtest-fabric-4.5.6.jar", "Crash Test Fabric", "crashtest_fabric", "4.5.6", "Fabric DEGRADED"), lines.get(0),
				"NeoForge's own column layout (file, name, id, version), name-sorted as NeoForge sorts it, and what became of "
						+ "the mod where NeoForge prints the file's signature");
		assertTrue(lines.get(1).contains("|NeoForge OK"), lines.get(1));
		assertTrue(section.startsWith("\n\t\t"), "the same frame NeoForge's own answer has: a new line, then the rows");
	}

	/** With nothing to name, the section is NeoForge's own answer, not an invented one. */
	@Test
	void anEmptyCatalogueLeavesNeoForgesOwnAnswer(@TempDir Path work) throws Exception {
		assertEquals("\n\t\t", modListSection(game(work)),
				"NeoForge's own answer over an empty modFiles: the frame with no rows");
	}

	/** Exactly one call into the kernel per return of the supplier NeoForge registers, and the method still verifies. */
	@Test
	void onlyTheRegisteredSupplierIsRewritten() throws Exception {
		byte[] in = carrierModList();
		byte[] out = transform(in);
		assertNotSame(in, out, "the supplier NeoForge registers as \"Mod List\" was found and rewritten");

		ClassNode before = parse(in);
		ClassNode after = parse(out);
		List<String> rewritten = new ArrayList<>();
		for (MethodNode m : after.methods) {
			int hooks = 0;
			int returns = 0;
			for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof MethodInsnNode call && HOOK.equals(call.owner)) hooks++;
				if (insn.getOpcode() == Opcodes.ARETURN) returns++;
			}
			if (hooks == 0) continue;
			rewritten.add(m.name + m.desc);
			assertEquals(returns, hooks, "one call per return in " + m.name);
		}
		assertEquals(List.of("crashReport()Ljava/lang/String;"), rewritten,
				"the method registered as the crash callable, found from the registration, and no other");
		assertEquals(before.methods.size(), after.methods.size());
		// The rewritten method alone: the rest of the class names carrier and library types this loader cannot resolve.
		for (MethodNode m : after.methods) {
			if (m.name.equals("crashReport")) new Analyzer<>(new BasicVerifier()).analyze(after.name, m);
		}
	}

	/**
	 * Without game files: a stand-in {@code ModList} of the carrier's shape (a {@code ()String} supplier its constructor
	 * registers as "Mod List" by method reference, over an empty file list, beside another section's supplier), rewritten,
	 * defined and run with the real hook compiled from its source. The "Mod List" section names the catalogue's mods; the
	 * other section is left as it was.
	 */
	@Test
	void aStandInModListAnswersFromTheCatalogue(@TempDir Path work) throws Throwable {
		Map<String, String> sources = new java.util.HashMap<>(Map.of(
				"net.neoforged.fml.CrashReportCallables", """
						package net.neoforged.fml;
						public class CrashReportCallables {
							public static final java.util.Map<String, java.util.function.Supplier<String>> SECTIONS =
									new java.util.LinkedHashMap<>();
							public static void registerCrashCallable(String label, java.util.function.Supplier<String> section) {
								SECTIONS.put(label, section);
							}
						}
						""",
				MOD_LIST, """
						package net.neoforged.fml;
						public class ModList {
							private final java.util.List<String> modFiles = java.util.List.of();
							public ModList() {
								CrashReportCallables.registerCrashCallable("Other", this::other);
								CrashReportCallables.registerCrashCallable("Mod List", this::crashReport);
							}
							private String other() {
								return "";
							}
							private String crashReport() {
								return "\\n" + modFiles.stream().collect(java.util.stream.Collectors.joining("\\n\\t\\t", "\\t\\t", ""));
							}
						}
						"""));
		sources.put(HOOK + ".java", Files.readString(Path.of("src/runtime/java").resolve(HOOK + ".java")));
		Map<String, byte[]> classes = new java.util.HashMap<>(InjectorExecution.compile(work, sources));
		String internal = MOD_LIST.replace('.', '/');
		byte[] rewritten = transform(classes.get(internal));
		assertNotSame(classes.get(internal), rewritten, "the stand-in's Mod List supplier was found and rewritten");
		classes.put(internal, rewritten);
		ClassLoader loader = InjectorExecution.load(classes);
		assertEquals("", InjectorExecution.verify(rewritten, loader));

		ModCatalog.publish(List.of(new ModCatalog.Entry(Ecosystem.NEOFORGE, "standin_mod", "Stand-in Mod", "7.0", "", List.of(),
				"standin-7.0.jar", "", "")));
		loader.loadClass(MOD_LIST).getConstructor().newInstance();
		Map<?, ?> sections = (Map<?, ?>) loader.loadClass("net.neoforged.fml.CrashReportCallables").getField("SECTIONS").get(null);

		assertEquals("\n\t\t" + String.format(java.util.Locale.ENGLISH, "%-50.50s|%-30.30s|%-30.30s|%-20.20s|%s",
				"standin-7.0.jar", "Stand-in Mod", "standin_mod", "7.0", "NeoForge OK"),
				((Supplier<?>) sections.get("Mod List")).get(), "the catalogue's mod in NeoForge's own frame and columns");
		assertEquals("", ((Supplier<?>) sections.get("Other")).get(), "another section's supplier is not the Mod List's");
	}

	@Test
	void everyOtherClassIsHandedBackUntouched() {
		org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "net/example/ModList", null, "java/lang/Object", null);
		cw.visitEnd();
		byte[] in = cw.toByteArray();
		assertSame(in, new ModListCrashReportInjector().transform("net.example.ModList", in,
				new TransformContext(EnvType.SERVER, false, "named")), "only NeoForge's ModList is rewritten");
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	/**
	 * A loader over the kernel's runtime classes and the staged NeoForge carrier, with the rewritten {@code ModList} and the
	 * kernel's hook defined child-first in it, as the game's one loader defines both.
	 */
	private static ClassLoader game(Path work) throws Exception {
		Path compiled = Path.of(System.getProperty("forbric.testRuntimeClasses", "build/classes/java/runtime"));
		TestFixtures.require(Fixture.GAME_SIDE, Files.isDirectory(compiled), "staged runtime classes absent");
		Path carrier = TestFixtures.neoCarrier().normalize();
		byte[] rewritten = transform(carrierModList());
		Path hook = compiled.resolve(HOOK + ".class");
		TestFixtures.requireFile(Fixture.GAME_SIDE, hook, "the kernel's crash-report hook is not compiled");
		Path stubs = loggingStubs(work.resolve("stubs"));
		URLClassLoader game = new URLClassLoader(new URL[] {compiled.toUri().toURL(), stubs.toUri().toURL(),
				carrier.toUri().toURL()}, ModListCrashReportInjectorTest.class.getClassLoader());
		return InjectorExecution.load(Map.of("net/neoforged/fml/ModList", rewritten, HOOK, Files.readAllBytes(hook)), game);
	}

	/** Builds a {@code ModList} the way the kernel seeds it and reads the crash-report section it registered. */
	private static String modListSection(ClassLoader game) throws Exception {
		Class<?> modList = Class.forName(MOD_LIST, true, game);
		modList.getMethod("of", List.class, List.class).invoke(null, List.of(), List.of());
		Class<?> callables = Class.forName("net.neoforged.fml.CrashReportCallables", true, game);
		Object section = null;
		for (Object callable : (List<?>) callables.getMethod("allCrashCallables").invoke(null)) {
			java.lang.reflect.Method label = Class.forName("net.neoforged.fml.ISystemReportExtender", false, game)
					.getMethod("getLabel");
			if ("Mod List".equals(label.invoke(callable))) section = callable;
		}
		assertTrue(section != null, "ModList's constructor registered its crash-report section");
		return (String) ((Supplier<?>) section).get();
	}

	/**
	 * The two logging types the carrier's classes reach when they initialise, as stand-ins answering a null logger:
	 * {@code CrashReportCallables.<clinit>} asks {@code LogUtils.getLogger()}, which is the game's, not the carrier's.
	 */
	private static Path loggingStubs(Path dir) throws java.io.IOException {
		write(dir, "org/slf4j/Logger", stub("org/slf4j/Logger", true, null));
		write(dir, "com/mojang/logging/LogUtils", stub("com/mojang/logging/LogUtils", false, "()Lorg/slf4j/Logger;"));
		return dir;
	}

	private static void write(Path root, String internalName, byte[] bytes) throws java.io.IOException {
		Path out = root.resolve(internalName + ".class");
		Files.createDirectories(out.getParent());
		Files.write(out, bytes);
	}

	/** An empty interface, or a class with one static {@code getLogger} of {@code desc} returning null. */
	private static byte[] stub(String internalName, boolean anInterface, String desc) {
		org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | (anInterface ? Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE : 0),
				internalName, null, "java/lang/Object", null);
		if (desc != null) {
			org.objectweb.asm.MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "getLogger", desc,
					null, null);
			mv.visitCode();
			mv.visitInsn(Opcodes.ACONST_NULL);
			mv.visitInsn(Opcodes.ARETURN);
			mv.visitMaxs(1, 0);
			mv.visitEnd();
		}
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] carrierModList() {
		Path carrier = TestFixtures.neoCarrier().normalize();
		TestFixtures.requireFile(Fixture.STAGED, carrier, "staged NeoForge carrier absent");
		return TestFixtures.requireEntry(Fixture.STAGED, carrier, "net/neoforged/fml/ModList.class");
	}

	private static byte[] transform(byte[] in) {
		return InjectorExecution.transform(new ModListCrashReportInjector(), MOD_LIST, in, EnvType.SERVER);
	}

	private static ClassNode parse(byte[] bytes) {
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, 0);
		return node;
	}
}
