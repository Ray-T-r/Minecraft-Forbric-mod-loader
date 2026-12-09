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

package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;

/**
 * {@code showAsResourcePack=true} in a NeoForge mod's {@code META-INF/neoforge.mods.toml} must emit that jar as a
 * standalone, visible, optional top-level resource pack under NeoForge's {@code mod/<modids>} id — never as a hidden
 * child of {@code forbric/mod_resources}. Jars with {@code showAsResourcePack=false} or omitting it stay grouped in
 * {@code forbric/mod_resources}.
 */
@ResourceLock("system-properties")
class KernelClientPacksShowAsResourcePackTest {
	private static final Path STAGED = TestFixtures.stagedRoot();
	private static final Path MERGED_BASE = STAGED.resolve(TestFixtures.BASE_JAR);
	private static final Path NEO_CARRIER = STAGED.resolve(TestFixtures.NEO_CARRIER_JAR);
	private static final Path RUNTIME = Path.of(System.getProperty("forbric.testRuntimeClasses", "build/classes/java/runtime"));
	private static final Path MC = TestFixtures.minecraftDir();
	private static final String FML_ENVIRONMENT = "net/neoforged/fml/loading/FMLEnvironment";
	private static final String FEATURE_FLAG_LOADER = "net/neoforged/neoforge/common/util/flag/FeatureFlagLoader";
	private static final String COMPONENT_SERIALIZATION = "net/minecraft/network/chat/ComponentSerialization";
	private static final String COMPONENT_FROM_STRING = "net/minecraft/network/chat/ComponentSerialization$FromString";
	private static final String COMPONENT_TO_STRING = "net/minecraft/network/chat/ComponentSerialization$ToString";

	private static final String VALID_PACK_MCMETA = "{\n"
			+ "  \"pack\": {\n"
			+ "    \"description\": \"Boat Item View resources\",\n"
			+ "    \"min_format\": 88,\n"
			+ "    \"max_format\": 101.1\n"
			+ "  }\n"
			+ "}\n";

	@TempDir
	Path temp;

	@AfterEach
	void reset() {
		System.clearProperty("forbric.multiLoaderPreference");
		System.clearProperty(KernelClientPacks.VANILLA_READER);
		MultiLoaderArbiter.reset();
		StubSink.reset();
	}

	// ---- Boot-side policy tests (no staged jars required) ---------------------------------------------------

	/** Shared recording sink for the boot-side stub {@code KernelClientPackSource}. */
	public static final class StubSink {
		static final List<String> childPackCalls = new ArrayList<>();
		static final List<String> flatPackCalls = new ArrayList<>();
		static final List<String> standaloneCalls = new ArrayList<>();
		static final List<String> parentChildren = new ArrayList<>();
		static final List<Object> addedPacks = new ArrayList<>();
		static String describedAs;
		static boolean failParent;
		static boolean failStandalone;

		static void reset() {
			childPackCalls.clear();
			flatPackCalls.clear();
			standaloneCalls.clear();
			parentChildren.clear();
			addedPacks.clear();
			describedAs = null;
			failParent = false;
			failStandalone = false;
		}

		public static Object buildPack(String id, Path jar, boolean asChild, boolean vanillaReader) {
			if (asChild) childPackCalls.add(id);
			else flatPackCalls.add(id);
			return (asChild ? "child:" : "flat:") + id;
		}

		public static Object buildStandalonePack(String id, Path jar, String firstModId, String versions) {
			standaloneCalls.add(id + "|" + firstModId + "|" + versions);
			if (failStandalone) return null;
			return "standalone:" + id;
		}

		public static Object buildParentPack(String parentId, List<Object> children) {
			if (failParent) return null;
			for (Object c : children) parentChildren.add(String.valueOf(c));
			return "parent:" + parentId;
		}

		public static int withOverlays(List<Object> packs) {
			return 0;
		}

		public static int readByVanilla(List<Object> packs) {
			return 0;
		}

		public static void addSource(Object repo, List<Object> packs, String desc) {
			addedPacks.addAll(packs);
			describedAs = desc;
		}
	}

	@Test
	void showAsResourcePackTrueIsEmittedStandaloneWhileFalseAndOmittedStayGroupedInParent() throws Exception {
		Path showTrue = neoJar("boatiview-0.0.9.jar", "showAsResourcePack=true\n",
				List.of(new ModDecl("boatiview", "0.0.9")), null, VALID_PACK_MCMETA, true);
		Path showFalse = neoJar("falsemod-1.0.jar", "showAsResourcePack=false\n",
				List.of(new ModDecl("falsemod", "1.0.0")), null, VALID_PACK_MCMETA, true);
		Path omitted = neoJar("omittedmod-1.0.jar", "",
				List.of(new ModDecl("omittedmod", "1.0.0")), null, VALID_PACK_MCMETA, true);

		KernelClientPacks.addTo(new Object(), stubClassLoader(), List.of(showTrue, showFalse, omitted), List.of());

		assertEquals(List.of("mod/boatiview|boatiview|0.0.9"), StubSink.standaloneCalls,
				"showAsResourcePack=true jar must be built as a standalone pack under mod/<id>");
		assertEquals(List.of("forbric/falsemod-1.0", "forbric/omittedmod-1.0"), StubSink.childPackCalls,
				"showAsResourcePack=false and omitted jars stay hidden children");
		assertEquals(List.of("child:forbric/falsemod-1.0", "child:forbric/omittedmod-1.0"), StubSink.parentChildren,
				"forbric/mod_resources must exclude the showAsResourcePack=true jar");
		assertTrue(StubSink.addedPacks.contains("parent:forbric/mod_resources"), "parent pack emitted: " + StubSink.addedPacks);
		assertTrue(StubSink.addedPacks.contains("standalone:mod/boatiview"), "standalone pack emitted: " + StubSink.addedPacks);
		assertEquals(2, StubSink.addedPacks.size(), "only parent + standalone: " + StubSink.addedPacks);
		assertNotNull(StubSink.describedAs);
		assertTrue(StubSink.describedAs.startsWith("ForbricKernelClientPackSource["), StubSink.describedAs);
		assertTrue(StubSink.describedAs.contains("forbric/mod_resources"), StubSink.describedAs);
		assertTrue(StubSink.describedAs.contains("mod/boatiview"), StubSink.describedAs);
	}

	@Test
	void multiModJarUsesCommaJoinedModIdsAndResolvesJarVersion() throws Exception {
		Path multi = neoJar("multi-2.5.jar", "showAsResourcePack=true\n",
				List.of(new ModDecl("alpha", "${file.jarVersion}"), new ModDecl("beta", "2.0.0")),
				"2.5.0", VALID_PACK_MCMETA, true);

		KernelClientPacks.addTo(new Object(), stubClassLoader(), List.of(multi), List.of());

		assertEquals(List.of("mod/alpha,beta|alpha|2.5.0,2.0.0"), StubSink.standaloneCalls);
		assertTrue(StubSink.childPackCalls.isEmpty(), "no grouped children when only standalone jar is present");
		assertTrue(StubSink.parentChildren.isEmpty(), "must not create an empty forbric/mod_resources parent");
		assertEquals(List.of("standalone:mod/alpha,beta"), StubSink.addedPacks);
		assertEquals("ForbricKernelClientPackSource[mod/alpha,beta]", StubSink.describedAs);
	}

	@Test
	void universalJarOnlyFollowsShowAsResourcePackWhenOwnedByNeoForge() throws Exception {
		Path universalFabricOwned = universalJar("uni-fabric.jar", "showAsResourcePack=true\n", "unimod");
		System.setProperty("forbric.multiLoaderPreference", "fabric");

		KernelClientPacks.addTo(new Object(), stubClassLoader(), List.of(universalFabricOwned), List.of());
		assertTrue(StubSink.standaloneCalls.isEmpty(),
				"Fabric-owned universal jar must not treat neoforge.mods.toml showAsResourcePack as active");
		assertEquals(List.of("forbric/uni-fabric"), StubSink.childPackCalls);

		StubSink.reset();
		MultiLoaderArbiter.reset();
		System.setProperty("forbric.multiLoaderPreference", "neoforge");

		KernelClientPacks.addTo(new Object(), stubClassLoader(), List.of(universalFabricOwned), List.of());
		assertEquals(List.of("mod/unimod|unimod|1.0.0"), StubSink.standaloneCalls,
				"NeoForge-owned universal jar follows neoforge.mods.toml showAsResourcePack=true");
		assertTrue(StubSink.childPackCalls.isEmpty());
	}

	@Test
	void failedStandaloneBuildDoesNotFallBackIntoHiddenParentPack() throws Exception {
		Path broken = neoJar("broken-rp.jar", "showAsResourcePack=true\n",
				List.of(new ModDecl("brokenmod", "1.0.0")), null, null, true);
		Path normal = neoJar("normal.jar", "",
				List.of(new ModDecl("normalmod", "1.0.0")), null, VALID_PACK_MCMETA, true);
		StubSink.failStandalone = true;

		KernelClientPacks.addTo(new Object(), stubClassLoader(), List.of(broken, normal), List.of());

		assertEquals(List.of("mod/brokenmod|brokenmod|1.0.0"), StubSink.standaloneCalls);
		assertEquals(List.of("forbric/normal"), StubSink.childPackCalls,
				"failed standalone pack must not be put into forbric/mod_resources");
		assertEquals(List.of("parent:forbric/mod_resources"), StubSink.addedPacks);
		assertEquals("ForbricKernelClientPackSource[forbric/mod_resources]", StubSink.describedAs);
	}

	@Test
	void duplicateStandalonePackIdIsNotEmittedTwice() throws Exception {
		Path first = neoJar("dup-a.jar", "showAsResourcePack=true\n",
				List.of(new ModDecl("dupmod", "1.0.0")), null, VALID_PACK_MCMETA, true);
		Path second = neoJar("dup-b.jar", "showAsResourcePack=true\n",
				List.of(new ModDecl("dupmod", "1.0.0")), null, VALID_PACK_MCMETA, true);

		KernelClientPacks.addTo(new Object(), stubClassLoader(), List.of(first, second), List.of());

		assertEquals(1, StubSink.standaloneCalls.size(), "duplicate mod/<id> must be de-duped: " + StubSink.standaloneCalls);
		assertEquals(List.of("standalone:mod/dupmod"), StubSink.addedPacks);
	}

	@Test
	void parentFallbackRebuildsOnlyGroupedJarsAndKeepsStandalonePacksStandalone() throws Exception {
		Path showTrue = neoJar("standalone.jar", "showAsResourcePack=true\n",
				List.of(new ModDecl("standalone", "1.0.0")), null, VALID_PACK_MCMETA, true);
		Path grouped = neoJar("grouped.jar", "",
				List.of(new ModDecl("grouped", "1.0.0")), null, VALID_PACK_MCMETA, true);
		StubSink.failParent = true;

		KernelClientPacks.addTo(new Object(), stubClassLoader(), List.of(showTrue, grouped), List.of());

		assertEquals(List.of("forbric/grouped"), StubSink.flatPackCalls,
				"only grouped jars fall back to flat required+fixed packs");
		assertTrue(StubSink.addedPacks.contains("flat:forbric/grouped"), StubSink.addedPacks.toString());
		assertTrue(StubSink.addedPacks.contains("standalone:mod/standalone"), StubSink.addedPacks.toString());
		assertEquals(2, StubSink.addedPacks.size(), StubSink.addedPacks.toString());
	}

	// ---- Staged end-to-end tests against real Minecraft PackRepository & Pack.readMetaAndCreate -------------

	@Test
	void realPackRepositoryReceivesVisibleOptionalStandalonePackAndExcludesItFromParent() throws Exception {
		Path showTrue = neoJar("boatiview-neoforge-0.0.9-26.2.jar", "showAsResourcePack=true\n",
				List.of(new ModDecl("boatiview", "0.0.9")), null, VALID_PACK_MCMETA, true);
		Path showFalse = neoJar("falsemod-1.0.jar", "showAsResourcePack=false\n",
				List.of(new ModDecl("falsemod", "1.0.0")), null, VALID_PACK_MCMETA, true);
		Path omitted = neoJar("defaultmod-1.0.jar", "",
				List.of(new ModDecl("defaultmod", "1.0.0")), null, VALID_PACK_MCMETA, true);

		try (StagedGame game = stagedGame()) {
			Object repo = game.newPackRepository();
			KernelClientPacks.addTo(repo, game.loader, List.of(showTrue, showFalse, omitted), List.of());
			game.reload(repo);

			Collection<?> availableIds = (Collection<?>) call(repo, "getAvailableIds");
			assertTrue(availableIds.contains("mod/boatiview"),
					"showAsResourcePack=true jar must appear as top-level mod/boatiview: " + availableIds);
			assertTrue(availableIds.contains("forbric/mod_resources"),
					"grouped jars must stay in forbric/mod_resources: " + availableIds);

			Object standalone = call(repo, "getPack", new Class<?>[] {String.class}, "mod/boatiview");
			assertNotNull(standalone, "mod/boatiview pack must exist in repository");
			assertFalse((boolean) call(standalone, "isRequired"), "standalone showAsResourcePack pack must be optional");
			assertFalse((boolean) call(standalone, "isFixedPosition"), "standalone showAsResourcePack pack must be movable");
			assertEquals("TOP", String.valueOf(call(standalone, "getDefaultPosition")));
			assertFalse((boolean) call(standalone, "isHidden"), "standalone showAsResourcePack pack must be visible");
			assertEquals(game.defaultPackSource(), call(standalone, "getPackSource"),
					"native ResourcePackLoader uses PackSource.DEFAULT");
			Object desc = call(standalone, "getDescription");
			assertEquals("Boat Item View resources", call(desc, "getString"));

			Object loc = call(standalone, "location");
			Optional<?> known = (Optional<?>) call(loc, "knownPackInfo");
			assertTrue(known.isPresent(), "native ResourcePackLoader attaches KnownPack(neoforge, mod/<id>, versions)");
			assertEquals("neoforge", call(known.get(), "namespace"));
			assertEquals("mod/boatiview", call(known.get(), "id"));
			assertEquals("0.0.9", call(known.get(), "version"));

			Object parent = call(repo, "getPack", new Class<?>[] {String.class}, "forbric/mod_resources");
			assertNotNull(parent);
			assertTrue((boolean) call(parent, "isRequired"));
			List<String> childIds = new ArrayList<>();
			for (Object child : (List<?>) call(parent, "getChildren")) {
				childIds.add((String) call(child, "getId"));
			}
			assertEquals(List.of("forbric/falsemod-1.0", "forbric/defaultmod-1.0"), childIds,
					"parent must hold only non-standalone jars as hidden children");

			// With nothing explicitly selected, required parent is selected and optional standalone pack is NOT selected.
			call(repo, "setSelected", new Class<?>[] {Collection.class}, List.of());
			Collection<?> selectedIds = (Collection<?>) call(repo, "getSelectedIds");
			assertTrue(selectedIds.contains("forbric/mod_resources"), "required parent is auto-selected: " + selectedIds);
			assertFalse(selectedIds.contains("mod/boatiview"), "optional standalone pack is off by default: " + selectedIds);
		}
	}

	@Test
	void missingOrCorruptPackMcmetaOnShowAsResourcePackReportsBrokenResourcesAndOmitsPack() throws Exception {
		Path missingMeta = neoJar("missing-meta.jar", "showAsResourcePack=true\n",
				List.of(new ModDecl("missingmeta", "1.0.0")), null, null, true);
		Path corruptMeta = neoJar("corrupt-meta.jar", "showAsResourcePack=true\n",
				List.of(new ModDecl("corruptmeta", "1.0.0")), null, "{not valid json", true);
		Path normal = neoJar("healthy.jar", "",
				List.of(new ModDecl("healthy", "1.0.0")), null, VALID_PACK_MCMETA, true);

		try (StagedGame game = stagedGame()) {
			Object repo = game.newPackRepository();
			KernelClientPacks.addTo(repo, game.loader, List.of(missingMeta, corruptMeta, normal), List.of());
			game.reload(repo);

			assertNull(call(repo, "getPack", new Class<?>[] {String.class}, "mod/missingmeta"),
					"missing pack.mcmeta must not produce a standalone pack");
			assertNull(call(repo, "getPack", new Class<?>[] {String.class}, "mod/corruptmeta"),
					"corrupt pack.mcmeta must not produce a standalone pack");

			Object parent = call(repo, "getPack", new Class<?>[] {String.class}, "forbric/mod_resources");
			assertNotNull(parent);
			List<String> childIds = new ArrayList<>();
			for (Object child : (List<?>) call(parent, "getChildren")) {
				childIds.add((String) call(child, "getId"));
			}
			assertEquals(List.of("forbric/healthy"), childIds,
					"broken showAsResourcePack jars must not be silently added to forbric/mod_resources");

			List<String> warningKeys = game.loadingWarningKeys();
			long brokenCount = warningKeys.stream().filter("fml.modloadingissue.brokenresources"::equals).count();
			assertEquals(2, brokenCount, "both broken standalone packs must report fml.modloadingissue.brokenresources: "
					+ warningKeys);
		}
	}

	// ---- Helpers --------------------------------------------------------------------------------------------

	private record ModDecl(String modId, String version) {}

	private Path neoJar(String name, String extraTopLevel, List<ModDecl> mods, String manifestVersion,
			String packMcmeta, boolean includeAssets) throws IOException {
		Path jar = Files.createDirectories(temp.resolve(name.replace(".jar", ""))).resolve(name);
		StringBuilder toml = new StringBuilder();
		toml.append("modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n");
		toml.append(extraTopLevel);
		for (ModDecl mod : mods) {
			toml.append("[[mods]]\nmodId=\"").append(mod.modId()).append("\"\n");
			if (mod.version() != null) toml.append("version=\"").append(mod.version()).append("\"\n");
		}
		try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(jar))) {
			if (manifestVersion != null) {
				put(out, "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nImplementation-Version: " + manifestVersion + "\n");
			}
			put(out, "META-INF/neoforge.mods.toml", toml.toString());
			if (packMcmeta != null) put(out, "pack.mcmeta", packMcmeta);
			if (includeAssets) put(out, "assets/" + mods.getFirst().modId() + "/lang/en_us.json", "{}");
		}
		return jar;
	}

	private Path universalJar(String name, String extraTopLevel, String modId) throws IOException {
		Path jar = Files.createDirectories(temp.resolve(name.replace(".jar", ""))).resolve(name);
		String toml = "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ extraTopLevel
				+ "[[mods]]\nmodId=\"" + modId + "\"\nversion=\"1.0.0\"\n";
		String fabric = "{\"schemaVersion\": 1, \"id\": \"" + modId + "\", \"version\": \"1.0.0\"}";
		try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(jar))) {
			put(out, "META-INF/neoforge.mods.toml", toml);
			put(out, "fabric.mod.json", fabric);
			put(out, "pack.mcmeta", VALID_PACK_MCMETA);
			put(out, "assets/" + modId + "/lang/en_us.json", "{}");
		}
		return jar;
	}

	private static void put(ZipOutputStream out, String entry, String content) throws IOException {
		out.putNextEntry(new ZipEntry(entry));
		out.write(content.getBytes(StandardCharsets.UTF_8));
		out.closeEntry();
	}

	/**
	 * A tiny classloader that defines {@code net.forbric.kernel.runtime.KernelClientPackSource} delegating every call
	 * to {@link StubSink}, letting boot-side tests exercise {@link KernelClientPacks#addTo} with zero game jars.
	 */
	private static ClassLoader stubClassLoader() {
		byte[] bytes = generateStubSource();
		return new ClassLoader(KernelClientPacksShowAsResourcePackTest.class.getClassLoader()) {
			@Override
			protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
				if ("net.forbric.kernel.runtime.KernelClientPackSource".equals(name)) {
					Class<?> loaded = findLoadedClass(name);
					if (loaded == null) loaded = defineClass(name, bytes, 0, bytes.length);
					if (resolve) resolveClass(loaded);
					return loaded;
				}
				return super.loadClass(name, resolve);
			}
		};
	}

	private static byte[] generateStubSource() {
		String owner = "net/forbric/kernel/runtime/KernelClientPackSource";
		String sink = StubSink.class.getName().replace('.', '/');
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, owner, null, "java/lang/Object", null);

		forward(cw, sink, "buildPack", "(Ljava/lang/String;Ljava/nio/file/Path;ZZ)Ljava/lang/Object;",
				new int[] {Opcodes.ALOAD, Opcodes.ALOAD, Opcodes.ILOAD, Opcodes.ILOAD}, Opcodes.ARETURN);
		forward(cw, sink, "buildStandalonePack", "(Ljava/lang/String;Ljava/nio/file/Path;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;",
				new int[] {Opcodes.ALOAD, Opcodes.ALOAD, Opcodes.ALOAD, Opcodes.ALOAD}, Opcodes.ARETURN);
		forward(cw, sink, "buildParentPack", "(Ljava/lang/String;Ljava/util/List;)Ljava/lang/Object;",
				new int[] {Opcodes.ALOAD, Opcodes.ALOAD}, Opcodes.ARETURN);
		forward(cw, sink, "withOverlays", "(Ljava/util/List;)I", new int[] {Opcodes.ALOAD}, Opcodes.IRETURN);
		forward(cw, sink, "readByVanilla", "(Ljava/util/List;)I", new int[] {Opcodes.ALOAD}, Opcodes.IRETURN);
		forward(cw, sink, "addSource", "(Ljava/lang/Object;Ljava/util/List;Ljava/lang/String;)V",
				new int[] {Opcodes.ALOAD, Opcodes.ALOAD, Opcodes.ALOAD}, Opcodes.RETURN);

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static void forward(ClassWriter cw, String sink, String name, String desc, int[] loads, int retOp) {
		var mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, name, desc, null, null);
		mv.visitCode();
		for (int i = 0; i < loads.length; i++) mv.visitVarInsn(loads[i], i);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, sink, name, desc, false);
		mv.visitInsn(retOp);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
	}

	private StagedGame stagedGame() throws Exception {
		TestFixtures.requireFiles(Fixture.STAGED, "staged game jars absent", MERGED_BASE, NEO_CARRIER);
		TestFixtures.require(Fixture.GAME_SIDE, Files.isDirectory(RUNTIME.resolve("net/forbric/kernel/runtime")),
				"game side not compiled");
		List<URL> urls = new ArrayList<>(List.of(RUNTIME.toUri().toURL(), MERGED_BASE.toUri().toURL(),
				NEO_CARRIER.toUri().toURL()));
		urls.addAll(minecraftLibraries());
		return new StagedGame(new StagedLoader(urls.toArray(URL[]::new), getClass().getClassLoader(),
				productionEnvironment(), noModdedFlags(), componentSerialization(),
				componentFromString(), componentToString()));
	}

	/**
	 * Minimal {@code ComponentSerialization} exposing a string-backed {@code CODEC} so {@code PackMetadataSection}
	 * can decode real JSON {@code pack.mcmeta} descriptions without bootstrapping Minecraft's full registry set.
	 */
	private static byte[] componentSerialization() {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, COMPONENT_SERIALIZATION, null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, "CODEC",
				"Lcom/mojang/serialization/Codec;", null, null).visitEnd();
		var clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
		clinit.visitCode();
		clinit.visitFieldInsn(Opcodes.GETSTATIC, "com/mojang/serialization/Codec", "STRING",
				"Lcom/mojang/serialization/codecs/PrimitiveCodec;");
		clinit.visitTypeInsn(Opcodes.NEW, COMPONENT_FROM_STRING);
		clinit.visitInsn(Opcodes.DUP);
		clinit.visitMethodInsn(Opcodes.INVOKESPECIAL, COMPONENT_FROM_STRING, "<init>", "()V", false);
		clinit.visitTypeInsn(Opcodes.NEW, COMPONENT_TO_STRING);
		clinit.visitInsn(Opcodes.DUP);
		clinit.visitMethodInsn(Opcodes.INVOKESPECIAL, COMPONENT_TO_STRING, "<init>", "()V", false);
		clinit.visitMethodInsn(Opcodes.INVOKEINTERFACE, "com/mojang/serialization/Codec", "xmap",
				"(Ljava/util/function/Function;Ljava/util/function/Function;)Lcom/mojang/serialization/Codec;", true);
		clinit.visitFieldInsn(Opcodes.PUTSTATIC, COMPONENT_SERIALIZATION, "CODEC", "Lcom/mojang/serialization/Codec;");
		clinit.visitInsn(Opcodes.RETURN);
		clinit.visitMaxs(0, 0);
		clinit.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] componentFromString() {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, COMPONENT_FROM_STRING, null, "java/lang/Object",
				new String[] {"java/util/function/Function"});
		var init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();
		var apply = cw.visitMethod(Opcodes.ACC_PUBLIC, "apply", "(Ljava/lang/Object;)Ljava/lang/Object;", null, null);
		apply.visitCode();
		apply.visitVarInsn(Opcodes.ALOAD, 1);
		apply.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/String");
		apply.visitMethodInsn(Opcodes.INVOKESTATIC, "net/minecraft/network/chat/Component", "literal",
				"(Ljava/lang/String;)Lnet/minecraft/network/chat/MutableComponent;", true);
		apply.visitInsn(Opcodes.ARETURN);
		apply.visitMaxs(0, 0);
		apply.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] componentToString() {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, COMPONENT_TO_STRING, null, "java/lang/Object",
				new String[] {"java/util/function/Function"});
		var init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();
		var apply = cw.visitMethod(Opcodes.ACC_PUBLIC, "apply", "(Ljava/lang/Object;)Ljava/lang/Object;", null, null);
		apply.visitCode();
		apply.visitVarInsn(Opcodes.ALOAD, 1);
		apply.visitTypeInsn(Opcodes.CHECKCAST, "net/minecraft/network/chat/Component");
		apply.visitMethodInsn(Opcodes.INVOKEINTERFACE, "net/minecraft/network/chat/Component", "getString",
				"()Ljava/lang/String;", true);
		apply.visitInsn(Opcodes.ARETURN);
		apply.visitMaxs(0, 0);
		apply.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] productionEnvironment() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, FML_ENVIRONMENT, null, "java/lang/Object", null);
		var isProduction = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "isProduction", "()Z", null, null);
		isProduction.visitCode();
		isProduction.visitInsn(Opcodes.ICONST_1);
		isProduction.visitInsn(Opcodes.IRETURN);
		isProduction.visitMaxs(1, 0);
		isProduction.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] noModdedFlags() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, FEATURE_FLAG_LOADER, null, "java/lang/Object", null);
		var load = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "loadModdedFlags",
				"(Lnet/minecraft/world/flag/FeatureFlagRegistry$Builder;)V", null, null);
		load.visitCode();
		load.visitInsn(Opcodes.RETURN);
		load.visitMaxs(0, 1);
		load.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static List<URL> minecraftLibraries() throws IOException {
		Path version = MC.resolve("versions/26.2/26.2.json");
		TestFixtures.require(Fixture.MC_LIBRARIES, Files.isRegularFile(version), "Minecraft 26.2 version json absent");
		var json = com.electronwill.nightconfig.json.JsonFormat.fancyInstance().createParser()
				.parse(Files.newBufferedReader(version));
		List<URL> urls = new ArrayList<>();
		List<? extends com.electronwill.nightconfig.core.UnmodifiableConfig> libraries = json.get("libraries");
		for (var library : libraries) {
			String name = library.get(List.of("downloads", "artifact", "path"));
			if (name != null && Files.isRegularFile(MC.resolve("libraries").resolve(name))) {
				urls.add(MC.resolve("libraries").resolve(name).toUri().toURL());
			}
		}
		return urls;
	}

	private static final class StagedLoader extends URLClassLoader {
		private final byte[] environment;
		private final byte[] flags;
		private final byte[] compSer;
		private final byte[] compFrom;
		private final byte[] compTo;

		StagedLoader(URL[] urls, ClassLoader parent, byte[] environment, byte[] flags,
				byte[] compSer, byte[] compFrom, byte[] compTo) {
			super(urls, parent);
			this.environment = environment;
			this.flags = flags;
			this.compSer = compSer;
			this.compFrom = compFrom;
			this.compTo = compTo;
		}

		@Override
		protected Class<?> findClass(String name) throws ClassNotFoundException {
			if (FML_ENVIRONMENT.replace('/', '.').equals(name)) return defineClass(name, environment, 0, environment.length);
			if (FEATURE_FLAG_LOADER.replace('/', '.').equals(name)) return defineClass(name, flags, 0, flags.length);
			if (COMPONENT_SERIALIZATION.replace('/', '.').equals(name)) return defineClass(name, compSer, 0, compSer.length);
			if (COMPONENT_FROM_STRING.replace('/', '.').equals(name)) return defineClass(name, compFrom, 0, compFrom.length);
			if (COMPONENT_TO_STRING.replace('/', '.').equals(name)) return defineClass(name, compTo, 0, compTo.length);
			return super.findClass(name);
		}
	}

	private static final class StagedGame implements AutoCloseable {
		final URLClassLoader loader;

		StagedGame(URLClassLoader loader) throws Exception {
			this.loader = loader;
			Class.forName("net.minecraft.SharedConstants", true, loader).getMethod("tryDetectVersion").invoke(null);
		}

		Object newPackRepository() throws Exception {
			Class<?> sourceCls = Class.forName("net.minecraft.server.packs.repository.RepositorySource", true, loader);
			Class<?> repoCls = Class.forName("net.minecraft.server.packs.repository.PackRepository", true, loader);
			Object emptySources = Array.newInstance(sourceCls, 0);
			return repoCls.getConstructor(emptySources.getClass()).newInstance(emptySources);
		}

		void reload(Object repo) throws Exception {
			call(repo, "reload");
		}

		Object defaultPackSource() throws Exception {
			return Class.forName("net.minecraft.server.packs.repository.PackSource", true, loader)
					.getField("DEFAULT").get(null);
		}

		List<String> loadingWarningKeys() throws Exception {
			Class<?> modLoader = Class.forName("net.neoforged.fml.ModLoader", true, loader);
			List<?> warnings = (List<?>) modLoader.getMethod("getLoadingWarnings").invoke(null);
			List<String> keys = new ArrayList<>();
			for (Object issue : warnings) {
				keys.add((String) call(issue, "translationKey"));
			}
			return keys;
		}

		@Override
		public void close() throws IOException {
			loader.close();
		}
	}

	private static Object call(Object target, String name) throws Exception {
		return call(target, name, new Class<?>[0]);
	}

	private static Object call(Object target, String name, Class<?>[] params, Object... args) throws Exception {
		Method m = target.getClass().getMethod(name, params);
		m.setAccessible(true);
		return m.invoke(target, args);
	}
}
