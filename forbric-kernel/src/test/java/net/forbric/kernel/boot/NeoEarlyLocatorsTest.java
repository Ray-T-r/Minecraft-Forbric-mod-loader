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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import net.fabricmc.api.EnvType;
import net.forbric.api.CompatibilityFindings;
import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.api.ModCatalog;
import net.forbric.api.ModPresence;
import net.forbric.api.Side;
import net.forbric.kernel.ExpectCaught;
import net.forbric.kernel.LoggingStandIns;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import net.forbric.kernel.classloading.ForbricClassLoader;
import net.forbric.kernel.discovery.EarlyServiceJars;
import net.forbric.kernel.discovery.ForbricModDiscoverer;
import net.forbric.kernel.discovery.MetadataFailures;
import net.forbric.kernel.transform.NeoGuestClassProcessors;
import net.forbric.kernel.transform.TransformChain;
import net.forbric.kernel.transform.TransformContext;

/**
 * Verifies NeoForge startup SPI execution:
 * <ul>
 *   <li>Stage 2 ({@link NeoEarlyLocators}): {@code IModFileCandidateLocator}, {@code IDependencyLocator},
 *       {@code IModFileReader} run in an isolated loader before arbitration and feed added jars into discovery;</li>
 *   <li>Stage 3 ({@link NeoGuestClassProcessors}): {@code ClassProcessorProvider} and {@code ClassProcessor} services
 *       transform classes in FML order (pre-Mixin in COREMOD and post-Mixin for LATE / {@code runsAfter(MIXIN)}), with
 *       exceptions caught and attributed;</li>
 *   <li>Language loader contract ({@link ModLanguageServices}): classless container eligibility,
 *       {@code IModFileInfo.requiredLanguageLoaders()}, and {@code IModInfo.getLoader()} thin view.</li>
 * </ul>
 */
@ResourceLock("ModCatalog")
@ResourceLock("system-properties")
class NeoEarlyLocatorsTest {
	private static final Pattern ARTIFACT_PATH = Pattern.compile("\"artifact\"\\s*:\\s*\\{[^}]*?\"path\"\\s*:\\s*\"([^\"]+)\"");
	private static final String CANDIDATE_LOCATOR_SPI = "net.neoforged.neoforgespi.locating.IModFileCandidateLocator";
	private static final String DEPENDENCY_LOCATOR_SPI = "net.neoforged.neoforgespi.locating.IDependencyLocator";
	private static final String FILE_READER_SPI = "net.neoforged.neoforgespi.locating.IModFileReader";
	private static final String PROCESSOR_PROVIDER_SPI = "net.neoforged.neoforgespi.transformation.ClassProcessorProvider";
	private static final String PROCESSOR_SPI = "net.neoforged.neoforgespi.transformation.ClassProcessor";
	private static final String LANGUAGE_LOADER_SPI = "net.neoforged.neoforgespi.language.IModLanguageLoader";

	private static final String INIT_PROP = "forbric.test.neoearlylocators.clinit";
	private static final String TARGET_PROP = "forbric.test.neoearlylocators.target";
	private static final String READER_PROP = "forbric.test.neoearlylocators.reader";
	private static final String ORDER_PROP = "forbric.test.neoclassproc.order";

	@TempDir
	Path root;

	@BeforeEach
	@AfterEach
	void reset() {
		DuplicateModArbiter.reset();
		MultiLoaderArbiter.reset();
		CompatibilityFindings.reset();
		MetadataFailures.reset();
		EarlyServiceJars.reset();
		ModLanguageServices.reset();
		NeoEarlyLocators.reset();
		NeoGuestClassProcessors.reset();
		ModPresence.publishForgeFamily(List.of());
		ModPresence.publishFabric(List.of());
		ModCatalog.publish(List.of());
		System.clearProperty(INIT_PROP);
		System.clearProperty(TARGET_PROP);
		System.clearProperty(READER_PROP);
		System.clearProperty(ORDER_PROP);
		System.clearProperty(NeoEarlyLocators.SWITCH);
		System.clearProperty(NeoGuestClassProcessors.SWITCH);
	}

	@Test
	void candidateLocatorAddsExtraNeoForgeModAndRunsStaticInit() throws Exception {
		Path carrier = requireCarrier();
		Path mods = Files.createDirectories(root.resolve("mods"));
		Path external = Files.createDirectories(root.resolve("external"));
		Path extraMod = Files.write(external.resolve("located-extra.jar"), neoModJar("located_extra", "1.0.0"));
		System.setProperty(TARGET_PROP, extraMod.toAbsolutePath().toString());

		Map<String, byte[]> wrapper = new LinkedHashMap<>();
		wrapper.put("META-INF/neoforge.mods.toml", toml("locator_wrapper", "1.0.0").getBytes(StandardCharsets.UTF_8));
		wrapper.put("META-INF/services/" + CANDIDATE_LOCATOR_SPI,
				"probe.TestCandidateLocator\n".getBytes(StandardCharsets.UTF_8));
		wrapper.put("probe/TestCandidateLocator.class", candidateLocatorClass("probe/TestCandidateLocator"));
		Path wrapperJar = Files.write(mods.resolve("locator-wrapper.jar"), zip(wrapper));

		NeoEarlyLocators.configure(List.of(carrier), mcLibrariesIfPresent(), root, Side.DEDICATED_SERVER, "26.2");
		DuplicateModArbiter.Decision decision = DuplicateModArbiter.arbitrate(mods, EnvType.SERVER);

		assertEquals("ran", System.getProperty(INIT_PROP),
				"IModFileCandidateLocator provider's static initializer must run during discovery");
		assertNotNull(DuplicateModArbiter.loadedClaimant("located_extra"),
				"mod jar added via IDiscoveryPipeline.addPath must enter candidates and arbitration");
		List<String> discoveredIds = PassiveSeeder.arbitratedForgeFamilyMods(mods).stream()
				.map(DiscoveredMod::getId).toList();
		assertTrue(discoveredIds.contains("located_extra"),
				"located_extra must be discovered as a Forge-family mod: " + discoveredIds);
		assertFalse(discoveredIds.contains("locator_wrapper"),
				"the locator jar's own launcher toml must not enter ModList: " + discoveredIds);
		assertTrue(KernelBoot.discoverForgeFamilyModJars(mods, decision).jars().contains(extraMod.toAbsolutePath().normalize()),
				"located_extra must enter KernelBoot's discovered Forge-family jars");
		assertEquals(List.of(), NeoStartupServiceAudit.report(List.of(wrapperJar), j -> true),
				"executed locator service must not be reported as unrun by NeoStartupServiceAudit");
	}

	@Test
	void dependencyLocatorAndFileReaderRunThroughDiscoveryPipeline() throws Exception {
		Path carrier = requireCarrier();
		Path mods = Files.createDirectories(root.resolve("mods"));
		Path external = Files.createDirectories(root.resolve("external"));
		Path depMod = Files.write(external.resolve("dep-located.jar"), neoModJar("dep_located", "2.0.0"));
		System.setProperty(TARGET_PROP, depMod.toAbsolutePath().toString());

		Map<String, byte[]> wrapper = new LinkedHashMap<>();
		wrapper.put("META-INF/neoforge.mods.toml", toml("dep_wrapper", "1.0.0").getBytes(StandardCharsets.UTF_8));
		wrapper.put("META-INF/services/" + DEPENDENCY_LOCATOR_SPI,
				"probe.TestDependencyLocator\n".getBytes(StandardCharsets.UTF_8));
		wrapper.put("META-INF/services/" + FILE_READER_SPI,
				"probe.TestFileReader\n".getBytes(StandardCharsets.UTF_8));
		wrapper.put("probe/TestDependencyLocator.class", dependencyLocatorClass("probe/TestDependencyLocator"));
		wrapper.put("probe/TestFileReader.class", fileReaderClass("probe/TestFileReader"));
		Path wrapperJar = Files.write(mods.resolve("dep-wrapper.jar"), zip(wrapper));

		NeoEarlyLocators.configure(List.of(carrier), mcLibrariesIfPresent(), root, Side.DEDICATED_SERVER, "26.2");
		DuplicateModArbiter.arbitrate(mods, EnvType.SERVER);

		assertEquals("read", System.getProperty(READER_PROP),
				"IModFileReader.read must be consulted by IDiscoveryPipeline when adding paths");
		assertNotNull(DuplicateModArbiter.loadedClaimant("dep_located"),
				"IDependencyLocator.scanMods must add dep_located into candidates");
		assertTrue(NeoEarlyLocators.executed(wrapperJar, DEPENDENCY_LOCATOR_SPI));
		assertTrue(NeoEarlyLocators.executed(wrapperJar, FILE_READER_SPI));
		assertEquals(List.of(), NeoStartupServiceAudit.report(List.of(wrapperJar), j -> true));
	}

	/**
	 * When an early-service wrapper carries its mod inside {@code META-INF/jarjar/} AND its own
	 * {@code IDependencyLocator} extracts and adds that exact jar to the pipeline, the wrapper must stay selected
	 * alongside the inner mod (so the inner mod can link against classes living in the wrapper jar).
	 */
	@Test
	void earlyServiceWrapperStaysSelectedWhenItsLocatorAddsItsOwnEmbeddedMod() throws Exception {
		Path carrier = requireCarrier();
		Path mods = Files.createDirectories(root.resolve("mods"));
		Path extracted = Files.createDirectories(root.resolve("extracted"));
		byte[] innerBytes = neoModJar("wrapped_mod", "1.0.0");
		Path extractedCopy = Files.write(extracted.resolve("wrapped-inner.jar"), innerBytes);
		System.setProperty(TARGET_PROP, extractedCopy.toAbsolutePath().toString());

		Map<String, byte[]> wrapper = new LinkedHashMap<>();
		wrapper.put("META-INF/neoforge.mods.toml", toml("wrapped_mod", "1.0.0").getBytes(StandardCharsets.UTF_8));
		wrapper.put("META-INF/services/" + DEPENDENCY_LOCATOR_SPI,
				"probe.TestDependencyLocator\n".getBytes(StandardCharsets.UTF_8));
		wrapper.put("probe/TestDependencyLocator.class", dependencyLocatorClass("probe/TestDependencyLocator"));
		wrapper.put("META-INF/jarjar/wrapped-inner.jar", innerBytes);
		Path wrapperJar = Files.write(mods.resolve("wrapped-outer.jar"), zip(wrapper));

		NeoEarlyLocators.configure(List.of(carrier), mcLibrariesIfPresent(), root, Side.DEDICATED_SERVER, "26.2");
		DuplicateModArbiter.Decision decision = DuplicateModArbiter.arbitrate(mods, EnvType.SERVER);

		assertFalse(decision.suppressed(wrapperJar),
				"wrapper jar must remain selected on the classpath when its carried mod loads");
		assertFalse(decision.suppressed(extractedCopy),
				"locator-added inner mod must remain selected");
		assertEquals(extractedCopy.toAbsolutePath().normalize(),
				DuplicateModArbiter.loadedClaimant("wrapped_mod").toAbsolutePath().normalize(),
				"wrapped_mod must load from the inner jar, not the outer wrapper");
		assertTrue(KernelBoot.discoverForgeFamilyModJars(mods, decision).jars().contains(wrapperJar),
				"wrapper jar stays on the game classpath");
	}

	@Test
	void switchedOffEarlyLocatorRemainsUnrunAndAuditReportsIt() throws Exception {
		Path carrier = requireCarrier();
		Path mods = Files.createDirectories(root.resolve("mods"));
		Path external = Files.createDirectories(root.resolve("external"));
		Path extraMod = Files.write(external.resolve("off-extra.jar"), neoModJar("off_extra", "1.0.0"));
		System.setProperty(TARGET_PROP, extraMod.toAbsolutePath().toString());
		System.setProperty(NeoEarlyLocators.SWITCH, "off");

		Map<String, byte[]> wrapper = new LinkedHashMap<>();
		wrapper.put("META-INF/neoforge.mods.toml", toml("off_wrapper", "1.0.0").getBytes(StandardCharsets.UTF_8));
		wrapper.put("META-INF/services/" + CANDIDATE_LOCATOR_SPI,
				"probe.TestCandidateLocator\n".getBytes(StandardCharsets.UTF_8));
		wrapper.put("probe/TestCandidateLocator.class", candidateLocatorClass("probe/TestCandidateLocator"));
		Path wrapperJar = Files.write(mods.resolve("off-wrapper.jar"), zip(wrapper));

		NeoEarlyLocators.configure(List.of(carrier), mcLibrariesIfPresent(), root, Side.DEDICATED_SERVER, "26.2");
		DuplicateModArbiter.arbitrate(mods, EnvType.SERVER);

		assertEquals(null, System.getProperty(INIT_PROP), "locator must not run when -Dforbric.neoEarlyLocators=off");
		assertEquals(null, DuplicateModArbiter.loadedClaimant("off_extra"));
		assertEquals(1, NeoStartupServiceAudit.report(List.of(wrapperJar), j -> true).size(),
				"unrun locator must still be reported by NeoStartupServiceAudit when disabled");
	}

	@Test
	void classProcessorProviderAndDirectProcessorRunPreAndPostMixinInFmlOrder() throws Exception {
		Path carrier = requireCarrier();
		Path mods = Files.createDirectories(root.resolve("mods"));

		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("META-INF/neoforge.mods.toml", toml("procmod", "1.0.0").getBytes(StandardCharsets.UTF_8));
		entries.put("META-INF/services/" + PROCESSOR_PROVIDER_SPI,
				"probe.TestProcessorProvider\n".getBytes(StandardCharsets.UTF_8));
		entries.put("META-INF/services/" + PROCESSOR_SPI,
				"probe.DirectLateProcessor\n".getBytes(StandardCharsets.UTF_8));
		entries.put("probe/EarlyProcessor.class",
				classProcessorClass("probe/EarlyProcessor", "test", "early", "EARLY", "early", false));
		entries.put("probe/DefaultProcessor.class",
				classProcessorClass("probe/DefaultProcessor", "test", "default", "DEFAULT", "default", false));
		entries.put("probe/DirectLateProcessor.class",
				classProcessorClass("probe/DirectLateProcessor", "test", "late", "LATE", "late", false));
		entries.put("probe/TestProcessorProvider.class",
				processorProviderClass("probe/TestProcessorProvider", "probe/DefaultProcessor", "probe/EarlyProcessor"));
		entries.put("probe/TargetBean.class", emptyClass("probe/TargetBean"));
		Path modJar = Files.write(mods.resolve("procmod.jar"), zip(entries));

		try (ForbricClassLoader loader = new ForbricClassLoader(
				new URL[] {modJar.toUri().toURL(), carrier.toUri().toURL()},
				LoggingStandIns.over(NeoEarlyLocatorsTest.class.getClassLoader()))) {
			NeoGuestClassProcessors discovered = NeoGuestClassProcessors.discover(loader, List.of(modJar), j -> true);
			assertEquals(2, discovered.preMixinTransformers().size(),
					"EARLY and DEFAULT processors go pre-Mixin in COREMOD");
			assertEquals(1, discovered.postMixinTransformers().size(),
					"LATE processor goes post-Mixin");
			assertEquals("forbric:neo-guest-processor:test:early", discovered.preMixinTransformers().get(0).name(),
					"EARLY must sort ahead of DEFAULT even when registered second");
			assertEquals("forbric:neo-guest-processor:test:default", discovered.preMixinTransformers().get(1).name());

			TransformChain chain = new TransformChain();
			discovered.registerPreMixin(chain);
			TransformContext ctx = new TransformContext(EnvType.SERVER, false, "named");
			loader.setTransformer((name, bytes) -> chain.applyBeforeMixin(name, bytes, ctx));
			loader.setMixinTransformer((name, bytes) -> {
				if ("probe.TargetBean".equals(name)) appendOrder("mixin");
				return bytes;
			});
			loader.setPostMixinTransformer(discovered.postMixinTransformer());

			Class<?> loaded = Class.forName("probe.TargetBean", false, loader);
			assertNotNull(loaded);
			assertEquals("early,default,mixin,late", System.getProperty(ORDER_PROP),
					"guest ClassProcessors must run in FML order: EARLY -> DEFAULT -> Mixin -> LATE");
			assertTrue(NeoGuestClassProcessors.executed(modJar, PROCESSOR_PROVIDER_SPI));
			assertTrue(NeoGuestClassProcessors.executed(modJar, PROCESSOR_SPI));
			assertEquals(List.of(), NeoStartupServiceAudit.report(List.of(modJar), j -> true));
		}
	}

	@ExpectCaught("ClassProcessor")
	@Test
	void throwingClassProcessorIsCaughtAttributedAndLeavesClassIntact() throws Exception {
		Path carrier = requireCarrier();
		Path mods = Files.createDirectories(root.resolve("mods"));

		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("META-INF/neoforge.mods.toml", toml("badproc", "1.0.0").getBytes(StandardCharsets.UTF_8));
		entries.put("META-INF/services/" + PROCESSOR_SPI,
				"probe.ThrowingProcessor\n".getBytes(StandardCharsets.UTF_8));
		entries.put("probe/ThrowingProcessor.class",
				classProcessorClass("probe/ThrowingProcessor", "bad", "boom", "DEFAULT", "boom", true));
		entries.put("probe/TargetBean.class", emptyClass("probe/TargetBean"));
		Path modJar = Files.write(mods.resolve("badproc.jar"), zip(entries));

		ModCatalog.publish(List.of(new ModCatalog.Entry(Ecosystem.NEOFORGE, "badproc", "badproc", "1.0.0", "",
				List.of(), "badproc.jar", "", "")));

		try (ForbricClassLoader loader = new ForbricClassLoader(
				new URL[] {modJar.toUri().toURL(), carrier.toUri().toURL()},
				LoggingStandIns.over(NeoEarlyLocatorsTest.class.getClassLoader()))) {
			NeoGuestClassProcessors discovered = NeoGuestClassProcessors.discover(loader, List.of(modJar), j -> true);
			TransformChain chain = new TransformChain();
			discovered.registerPreMixin(chain);
			TransformContext ctx = new TransformContext(EnvType.SERVER, false, "named");
			loader.setTransformer((name, bytes) -> chain.applyBeforeMixin(name, bytes, ctx));

			// TargetBean still loads cleanly despite the broken processor throwing.
			Class<?> loaded = Class.forName("probe.TargetBean", false, loader);
			assertNotNull(loaded);
		}
		NeoGuestClassProcessors.applyFailures();
		ModCatalog.Entry row = ModCatalog.everything().stream()
				.filter(e -> "badproc".equals(e.modId())).findFirst().orElseThrow();
		assertEquals(ModCatalog.Status.DEGRADED, row.status(),
				"a throwing guest ClassProcessor must attribute DEGRADED to its owning jar");
		assertTrue(row.statusDetail().contains("bad:boom"), row.statusDetail());
	}

	@Test
	void classlessModUnderNonPlatformLanguageGetsContainerOnlyWhenLanguageLoaderPresent() throws Exception {
		assertFalse(KernelModLoader.getsAContainer(Ecosystem.NEOFORGE, "klf"),
				"without a klf IModLanguageLoader jar present, classless klf mods must not get a container");

		Path mods = Files.createDirectories(root.resolve("mods"));
		Map<String, byte[]> langEntries = new LinkedHashMap<>();
		langEntries.put("META-INF/MANIFEST.MF",
				"Manifest-Version: 1.0\nFMLModType: LIBRARY\nImplementation-Version: 2.14.1\n"
						.getBytes(StandardCharsets.UTF_8));
		langEntries.put("META-INF/services/" + LANGUAGE_LOADER_SPI,
				"probe.FakeKlfLoader\n".getBytes(StandardCharsets.UTF_8));
		langEntries.put("probe/FakeKlfLoader.class", languageLoaderClass("probe/FakeKlfLoader", "klf"));
		Path langJar = Files.write(mods.resolve("fake-klf-lang.jar"), zip(langEntries));

		List<ModLanguageServices.Provider> discovered = ModLanguageServices.discover(null, List.of(langJar));
		assertEquals(1, discovered.size());
		assertEquals("klf", discovered.get(0).name());
		assertEquals("2.14.1", discovered.get(0).version());

		assertTrue(KernelModLoader.getsAContainer(Ecosystem.NEOFORGE, "klf"),
				"once a klf IModLanguageLoader provider is present, classless klf mods get a container");
		assertFalse(KernelModLoader.getsAContainer(Ecosystem.NEOFORGE, "unknownlang"),
				"languages with no provider still get no container");
	}

	@Test
	void kernelModInfoAndFileInfoReportLanguageSpecAndThinLoaderView() throws Exception {
		Path carrier = requireCarrier();
		Path compiled = Path.of(System.getProperty("forbric.testRuntimeClasses", "build/classes/java/runtime"));
		TestFixtures.require(Fixture.GAME_SIDE, Files.isDirectory(compiled), "compiled game side absent");

		ModLanguageServices.register(new ModLanguageServices.Provider("klf", "2.14.1", "probe.FakeKlfLoader",
				root.resolve("fake-klf-lang.jar")));

		Path klfMod = Files.write(root.resolve("klf-mod.jar"), zip(Map.of(
				"META-INF/neoforge.mods.toml",
				("modLoader=\"klf\"\nloaderVersion=\"[2,)\"\nlicense=\"MIT\"\n"
						+ "[[mods]]\nmodId=\"klfmod\"\nversion=\"1.0.0\"\n").getBytes(StandardCharsets.UTF_8))));
		ModPresence.publishForgeFamily(new ForbricModDiscoverer().discoverJar(klfMod));

		List<URL> urls = new ArrayList<>(List.of(compiled.toUri().toURL(), carrier.toUri().toURL()));
		String log4j = System.getProperty("forbric.log4jApiForTests", "");
		if (!log4j.isEmpty() && Files.isRegularFile(Path.of(log4j))) urls.add(Path.of(log4j).toUri().toURL());

		try (URLClassLoader runtime = new URLClassLoader(urls.toArray(URL[]::new),
				LoggingStandIns.over(NeoEarlyLocatorsTest.class.getClassLoader()))) {
			Object info = Class.forName("net.forbric.kernel.runtime.KernelContainers", true, runtime)
					.getMethod("modInfo", String.class, Path.class).invoke(null, "klfmod", klfMod);
			Object fileInfo = info.getClass().getMethod("getOwningFile").invoke(info);
			List<?> specs = (List<?>) fileInfo.getClass().getMethod("requiredLanguageLoaders").invoke(fileInfo);
			assertEquals(1, specs.size(), "requiredLanguageLoaders must report declared modLoader + loaderVersion");
			Object spec = specs.get(0);
			assertEquals("klf", spec.getClass().getMethod("languageName").invoke(spec));
			assertEquals("[2,)", String.valueOf(spec.getClass().getMethod("acceptedVersions").invoke(spec)));

			Object loaderView = info.getClass().getMethod("getLoader").invoke(info);
			assertNotNull(loaderView, "getLoader() must return a thin IModLanguageLoader view");
			Class<?> iLangLoader = Class.forName(LANGUAGE_LOADER_SPI, false, runtime);
			assertTrue(iLangLoader.isInstance(loaderView));
			assertEquals("klf", iLangLoader.getMethod("name").invoke(loaderView));
			assertEquals("2.14.1", iLangLoader.getMethod("version").invoke(loaderView));

			Class<?> iModInfoCls = Class.forName("net.neoforged.neoforgespi.language.IModInfo", false, runtime);
			Class<?> scanDataCls = Class.forName("net.neoforged.neoforgespi.language.ModFileScanData", false, runtime);
			Method loadMod = iLangLoader.getMethod("loadMod", iModInfoCls, scanDataCls, ModuleLayer.class);
			InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
					() -> loadMod.invoke(loaderView, info, null, null));
			assertTrue(thrown.getCause() instanceof UnsupportedOperationException,
					"loadMod must fail explicitly with UnsupportedOperationException: " + thrown.getCause());
		}
	}

	// --- helpers & ASM fixture generators --------------------------------------------------------------------

	private static Path requireCarrier() {
		Path carrier = TestFixtures.neoCarrier();
		TestFixtures.requireFile(Fixture.STAGED, carrier, "staged NeoForge carrier absent");
		return carrier;
	}

	private static List<Path> mcLibrariesIfPresent() throws Exception {
		Path root = TestFixtures.minecraftDir().resolve("libraries");
		Path version = root.resolveSibling("versions/26.2/26.2.json");
		if (!Files.isRegularFile(version)) return List.of();
		List<Path> libs = new ArrayList<>();
		Matcher artifact = ARTIFACT_PATH.matcher(Files.readString(version));
		while (artifact.find()) {
			Path jar = root.resolve(artifact.group(1));
			if (Files.isRegularFile(jar)) libs.add(jar);
		}
		return libs;
	}

	private static void appendOrder(String token) {
		String cur = System.getProperty(ORDER_PROP);
		System.setProperty(ORDER_PROP, cur == null || cur.isEmpty() ? token : cur + "," + token);
	}

	private static byte[] candidateLocatorClass(String internalName) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object",
				new String[] {"net/neoforged/neoforgespi/locating/IModFileCandidateLocator"});

		MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
		clinit.visitCode();
		clinit.visitLdcInsn(INIT_PROP);
		clinit.visitLdcInsn("ran");
		clinit.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
				"(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
		clinit.visitInsn(Opcodes.POP);
		clinit.visitInsn(Opcodes.RETURN);
		clinit.visitMaxs(0, 0);
		clinit.visitEnd();

		emitDefaultCtor(cw);

		MethodVisitor find = cw.visitMethod(Opcodes.ACC_PUBLIC, "findCandidates",
				"(Lnet/neoforged/neoforgespi/ILaunchContext;Lnet/neoforged/neoforgespi/locating/IDiscoveryPipeline;)V",
				null, null);
		find.visitCode();
		emitAddTargetPath(find, 2);
		find.visitInsn(Opcodes.RETURN);
		find.visitMaxs(0, 0);
		find.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] dependencyLocatorClass(String internalName) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object",
				new String[] {"net/neoforged/neoforgespi/locating/IDependencyLocator"});
		emitDefaultCtor(cw);

		MethodVisitor scan = cw.visitMethod(Opcodes.ACC_PUBLIC, "scanMods",
				"(Ljava/util/List;Lnet/neoforged/neoforgespi/locating/IDiscoveryPipeline;)V", null, null);
		scan.visitCode();
		emitAddTargetPath(scan, 2);
		scan.visitInsn(Opcodes.RETURN);
		scan.visitMaxs(0, 0);
		scan.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] fileReaderClass(String internalName) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object",
				new String[] {"net/neoforged/neoforgespi/locating/IModFileReader"});
		emitDefaultCtor(cw);

		MethodVisitor read = cw.visitMethod(Opcodes.ACC_PUBLIC, "read",
				"(Lnet/neoforged/fml/jarcontents/JarContents;Lnet/neoforged/neoforgespi/locating/ModFileDiscoveryAttributes;)"
						+ "Lnet/neoforged/neoforgespi/locating/IModFile;",
				null, null);
		read.visitCode();
		read.visitLdcInsn(READER_PROP);
		read.visitLdcInsn("read");
		read.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
				"(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
		read.visitInsn(Opcodes.POP);
		read.visitInsn(Opcodes.ACONST_NULL);
		read.visitInsn(Opcodes.ARETURN);
		read.visitMaxs(0, 0);
		read.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] processorProviderClass(String internalName, String firstProcInternal, String secondProcInternal) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object",
				new String[] {"net/neoforged/neoforgespi/transformation/ClassProcessorProvider"});
		emitDefaultCtor(cw);

		MethodVisitor create = cw.visitMethod(Opcodes.ACC_PUBLIC, "createProcessors",
				"(Lnet/neoforged/neoforgespi/transformation/ClassProcessorProvider$Context;"
						+ "Lnet/neoforged/neoforgespi/transformation/ClassProcessorProvider$Collector;)V",
				null, null);
		create.visitCode();
		for (String proc : List.of(firstProcInternal, secondProcInternal)) {
			create.visitVarInsn(Opcodes.ALOAD, 2);
			create.visitTypeInsn(Opcodes.NEW, proc);
			create.visitInsn(Opcodes.DUP);
			create.visitMethodInsn(Opcodes.INVOKESPECIAL, proc, "<init>", "()V", false);
			create.visitMethodInsn(Opcodes.INVOKEINTERFACE,
					"net/neoforged/neoforgespi/transformation/ClassProcessorProvider$Collector",
					"add", "(Lnet/neoforged/neoforgespi/transformation/ClassProcessor;)V", true);
		}
		create.visitInsn(Opcodes.RETURN);
		create.visitMaxs(0, 0);
		create.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] classProcessorClass(String internalName, String ns, String path, String hintName,
			String token, boolean shouldThrow) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES) {
			@Override
			protected String getCommonSuperClass(String a, String b) {
				return "java/lang/Object";
			}
		};
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object",
				new String[] {"net/neoforged/neoforgespi/transformation/ClassProcessor"});
		emitDefaultCtor(cw);

		MethodVisitor name = cw.visitMethod(Opcodes.ACC_PUBLIC, "name",
				"()Lnet/neoforged/neoforgespi/transformation/ProcessorName;", null, null);
		name.visitCode();
		name.visitTypeInsn(Opcodes.NEW, "net/neoforged/neoforgespi/transformation/ProcessorName");
		name.visitInsn(Opcodes.DUP);
		name.visitLdcInsn(ns);
		name.visitLdcInsn(path);
		name.visitMethodInsn(Opcodes.INVOKESPECIAL, "net/neoforged/neoforgespi/transformation/ProcessorName",
				"<init>", "(Ljava/lang/String;Ljava/lang/String;)V", false);
		name.visitInsn(Opcodes.ARETURN);
		name.visitMaxs(0, 0);
		name.visitEnd();

		MethodVisitor hint = cw.visitMethod(Opcodes.ACC_PUBLIC, "orderingHint",
				"()Lnet/neoforged/neoforgespi/transformation/ClassProcessor$OrderingHint;", null, null);
		hint.visitCode();
		hint.visitFieldInsn(Opcodes.GETSTATIC, "net/neoforged/neoforgespi/transformation/ClassProcessor$OrderingHint",
				hintName, "Lnet/neoforged/neoforgespi/transformation/ClassProcessor$OrderingHint;");
		hint.visitInsn(Opcodes.ARETURN);
		hint.visitMaxs(0, 0);
		hint.visitEnd();

		MethodVisitor handles = cw.visitMethod(Opcodes.ACC_PUBLIC, "handlesClass",
				"(Lnet/neoforged/neoforgespi/transformation/ClassProcessor$SelectionContext;)Z", null, null);
		handles.visitCode();
		handles.visitVarInsn(Opcodes.ALOAD, 1);
		handles.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
				"net/neoforged/neoforgespi/transformation/ClassProcessor$SelectionContext",
				"type", "()Lorg/objectweb/asm/Type;", false);
		handles.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/objectweb/asm/Type",
				"getInternalName", "()Ljava/lang/String;", false);
		handles.visitLdcInsn("probe/TargetBean");
		handles.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals", "(Ljava/lang/Object;)Z", false);
		handles.visitInsn(Opcodes.IRETURN);
		handles.visitMaxs(0, 0);
		handles.visitEnd();

		MethodVisitor process = cw.visitMethod(Opcodes.ACC_PUBLIC, "processClass",
				"(Lnet/neoforged/neoforgespi/transformation/ClassProcessor$TransformationContext;)"
						+ "Lnet/neoforged/neoforgespi/transformation/ClassProcessor$ComputeFlags;",
				null, null);
		process.visitCode();
		if (shouldThrow) {
			process.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException");
			process.visitInsn(Opcodes.DUP);
			process.visitLdcInsn("synthetic processor failure");
			process.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException",
					"<init>", "(Ljava/lang/String;)V", false);
			process.visitInsn(Opcodes.ATHROW);
		} else {
			// Append token to ORDER_PROP: cur == null ? token : cur + "," + token
			process.visitLdcInsn(ORDER_PROP);
			process.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
					"(Ljava/lang/String;)Ljava/lang/String;", false);
			process.visitVarInsn(Opcodes.ASTORE, 2);
			process.visitVarInsn(Opcodes.ALOAD, 2);
			org.objectweb.asm.Label hasCur = new org.objectweb.asm.Label();
			org.objectweb.asm.Label done = new org.objectweb.asm.Label();
			process.visitJumpInsn(Opcodes.IFNONNULL, hasCur);
			process.visitLdcInsn(ORDER_PROP);
			process.visitLdcInsn(token);
			process.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
					"(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
			process.visitInsn(Opcodes.POP);
			process.visitJumpInsn(Opcodes.GOTO, done);
			process.visitLabel(hasCur);
			process.visitLdcInsn(ORDER_PROP);
			process.visitVarInsn(Opcodes.ALOAD, 2);
			process.visitLdcInsn("," + token);
			process.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "concat",
					"(Ljava/lang/String;)Ljava/lang/String;", false);
			process.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
					"(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
			process.visitInsn(Opcodes.POP);
			process.visitLabel(done);
			process.visitFieldInsn(Opcodes.GETSTATIC, "net/neoforged/neoforgespi/transformation/ClassProcessor$ComputeFlags",
					"SIMPLE_REWRITE", "Lnet/neoforged/neoforgespi/transformation/ClassProcessor$ComputeFlags;");
			process.visitInsn(Opcodes.ARETURN);
		}
		process.visitMaxs(0, 0);
		process.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] languageLoaderClass(String internalName, String languageName) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		emitDefaultCtor(cw);
		MethodVisitor name = cw.visitMethod(Opcodes.ACC_PUBLIC, "name", "()Ljava/lang/String;", null, null);
		name.visitCode();
		name.visitLdcInsn(languageName);
		name.visitInsn(Opcodes.ARETURN);
		name.visitMaxs(0, 0);
		name.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] emptyClass(String internalName) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		emitDefaultCtor(cw);
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static void emitDefaultCtor(ClassWriter cw) {
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();
	}

	private static void emitAddTargetPath(MethodVisitor mv, int pipelineLocal) {
		mv.visitVarInsn(Opcodes.ALOAD, pipelineLocal);
		mv.visitLdcInsn(TARGET_PROP);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
				"(Ljava/lang/String;)Ljava/lang/String;", false);
		mv.visitInsn(Opcodes.ICONST_0);
		mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/String");
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/nio/file/Path", "of",
				"(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;", true);
		mv.visitFieldInsn(Opcodes.GETSTATIC, "net/neoforged/neoforgespi/locating/ModFileDiscoveryAttributes",
				"DEFAULT", "Lnet/neoforged/neoforgespi/locating/ModFileDiscoveryAttributes;");
		mv.visitFieldInsn(Opcodes.GETSTATIC, "net/neoforged/neoforgespi/locating/IncompatibleFileReporting",
				"WARN_ALWAYS", "Lnet/neoforged/neoforgespi/locating/IncompatibleFileReporting;");
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "net/neoforged/neoforgespi/locating/IDiscoveryPipeline",
				"addPath",
				"(Ljava/nio/file/Path;Lnet/neoforged/neoforgespi/locating/ModFileDiscoveryAttributes;"
						+ "Lnet/neoforged/neoforgespi/locating/IncompatibleFileReporting;)Ljava/util/Optional;",
				true);
		mv.visitInsn(Opcodes.POP);
	}

	private static byte[] neoModJar(String id, String version) throws Exception {
		return zip(Map.of("META-INF/neoforge.mods.toml", toml(id, version).getBytes(StandardCharsets.UTF_8)));
	}

	private static String toml(String id, String version) {
		return "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"" + id
				+ "\"\nversion=\"" + version + "\"\n";
	}

	private static byte[] zip(Map<String, byte[]> resources) throws Exception {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
			for (var entry : new TreeMap<>(resources).entrySet()) {
				ZipEntry part = new ZipEntry(entry.getKey());
				part.setTime(0);
				zip.putNextEntry(part);
				zip.write(entry.getValue());
				zip.closeEntry();
			}
		}
		return bytes.toByteArray();
	}
}
