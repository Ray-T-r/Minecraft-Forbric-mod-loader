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
	private static final String VERSION_PROP = "forbric.test.neoearlylocators.neoversion";
	private static final String GAMEDIR_PROP = "forbric.test.neoclassproc.gamedir";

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
		System.clearProperty(VERSION_PROP);
		System.clearProperty(GAMEDIR_PROP);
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
	void classProcessorRunsBeforeAndAfterClassProcessorIdsMixin() throws Exception {
		Path carrier = requireCarrier();
		Path mods = Files.createDirectories(root.resolve("mods"));

		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("META-INF/neoforge.mods.toml", toml("mixinorder", "1.0.0").getBytes(StandardCharsets.UTF_8));
		entries.put("META-INF/services/" + PROCESSOR_PROVIDER_SPI,
				"probe.MixinOrderProvider\n".getBytes(StandardCharsets.UTF_8));
		// DEFAULT with runsAfter(ClassProcessorIds.MIXIN) -> must run post-Mixin.
		entries.put("probe/AfterMixinProcessor.class",
				classProcessorClass("probe/AfterMixinProcessor", "test", "after_mixin", "DEFAULT", "after_mixin", false,
						List.of(), List.of("MIXIN"), "SIMPLE_REWRITE", "probe/TargetBean"));
		// LATE with runsBefore(ClassProcessorIds.MIXIN) -> must run pre-Mixin.
		entries.put("probe/BeforeMixinProcessor.class",
				classProcessorClass("probe/BeforeMixinProcessor", "test", "before_mixin", "LATE", "before_mixin", false,
						List.of("MIXIN"), List.of(), "SIMPLE_REWRITE", "probe/TargetBean"));
		entries.put("probe/MixinOrderProvider.class",
				processorProviderClass("probe/MixinOrderProvider", "probe/AfterMixinProcessor", "probe/BeforeMixinProcessor"));
		entries.put("probe/TargetBean.class", emptyClass("probe/TargetBean"));
		Path modJar = Files.write(mods.resolve("mixinorder.jar"), zip(entries));

		try (ForbricClassLoader loader = new ForbricClassLoader(
				new URL[] {modJar.toUri().toURL(), carrier.toUri().toURL()},
				LoggingStandIns.over(NeoEarlyLocatorsTest.class.getClassLoader()))) {
			NeoGuestClassProcessors discovered = NeoGuestClassProcessors.discover(loader, List.of(modJar), j -> true);
			assertEquals(1, discovered.preMixinTransformers().size(),
					"LATE processor declaring runsBefore(ClassProcessorIds.MIXIN) must be placed pre-Mixin");
			assertEquals(1, discovered.postMixinTransformers().size(),
					"DEFAULT processor declaring runsAfter(ClassProcessorIds.MIXIN) must be placed post-Mixin");

			TransformChain chain = new TransformChain();
			discovered.registerPreMixin(chain);
			TransformContext ctx = new TransformContext(EnvType.SERVER, false, "named");
			loader.setTransformer((name, bytes) -> chain.applyBeforeMixin(name, bytes, ctx));
			loader.setMixinTransformer((name, bytes) -> {
				if ("probe.TargetBean".equals(name)) appendOrder("mixin");
				return bytes;
			});
			loader.setPostMixinTransformer(discovered.postMixinTransformer());

			Class.forName("probe.TargetBean", false, loader);
			assertEquals("before_mixin,mixin,after_mixin", System.getProperty(ORDER_PROP),
					"runsBefore/runsAfter(ClassProcessorIds.MIXIN) must partition processors across Mixin");
		}
	}

	@Test
	void defaultProcessorRunningBeforeEarlyPreservesTopologicalOrderInTransformChain() throws Exception {
		Path carrier = requireCarrier();
		Path mods = Files.createDirectories(root.resolve("mods"));

		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("META-INF/neoforge.mods.toml", toml("topoorder", "1.0.0").getBytes(StandardCharsets.UTF_8));
		entries.put("META-INF/services/" + PROCESSOR_PROVIDER_SPI,
				"probe.TopoOrderProvider\n".getBytes(StandardCharsets.UTF_8));
		entries.put("probe/DefaultFirstProcessor.class",
				classProcessorClass("probe/DefaultFirstProcessor", "test", "default_first", "DEFAULT", "default_first",
						false, List.of("test:early_second"), List.of(), "SIMPLE_REWRITE", "probe/TargetBean"));
		entries.put("probe/EarlySecondProcessor.class",
				classProcessorClass("probe/EarlySecondProcessor", "test", "early_second", "EARLY", "early_second",
						false, List.of(), List.of(), "SIMPLE_REWRITE", "probe/TargetBean"));
		entries.put("probe/TopoOrderProvider.class",
				processorProviderClass("probe/TopoOrderProvider", "probe/EarlySecondProcessor", "probe/DefaultFirstProcessor"));
		entries.put("probe/TargetBean.class", emptyClass("probe/TargetBean"));
		Path modJar = Files.write(mods.resolve("topoorder.jar"), zip(entries));

		try (ForbricClassLoader loader = new ForbricClassLoader(
				new URL[] {modJar.toUri().toURL(), carrier.toUri().toURL()},
				LoggingStandIns.over(NeoEarlyLocatorsTest.class.getClassLoader()))) {
			NeoGuestClassProcessors discovered = NeoGuestClassProcessors.discover(loader, List.of(modJar), j -> true);
			TransformChain chain = new TransformChain();
			discovered.registerPreMixin(chain);
			TransformContext ctx = new TransformContext(EnvType.SERVER, false, "named");
			loader.setTransformer((name, bytes) -> chain.applyBeforeMixin(name, bytes, ctx));

			Class.forName("probe.TargetBean", false, loader);
			assertEquals("default_first,early_second", System.getProperty(ORDER_PROP),
					"registerPreMixin must preserve topological order when DEFAULT runsBefore EARLY");
		}
	}

	@ExpectCaught("ClassProcessor")
	@Test
	void runtimeThrowingClassProcessorAttributesImmediatelyAndDeduplicates() throws Exception {
		Path carrier = requireCarrier();
		Path mods = Files.createDirectories(root.resolve("mods"));

		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("META-INF/neoforge.mods.toml", toml("livebad", "1.0.0").getBytes(StandardCharsets.UTF_8));
		entries.put("META-INF/services/" + PROCESSOR_SPI,
				"probe.LiveThrowingProcessor\n".getBytes(StandardCharsets.UTF_8));
		entries.put("probe/LiveThrowingProcessor.class",
				classProcessorClass("probe/LiveThrowingProcessor", "live", "boom", "DEFAULT", "boom", true,
						List.of(), List.of(), "SIMPLE_REWRITE", "probe/TargetBean"));
		entries.put("probe/TargetBean.class", emptyClass("probe/TargetBean"));
		entries.put("probe/TargetBean2.class", emptyClass("probe/TargetBean2"));
		Path modJar = Files.write(mods.resolve("livebad.jar"), zip(entries));

		ModCatalog.publish(List.of(new ModCatalog.Entry(Ecosystem.NEOFORGE, "livebad", "livebad", "1.0.0", "",
				List.of(), "livebad.jar", "", "")));

		try (ForbricClassLoader loader = new ForbricClassLoader(
				new URL[] {modJar.toUri().toURL(), carrier.toUri().toURL()},
				LoggingStandIns.over(NeoEarlyLocatorsTest.class.getClassLoader()))) {
			NeoGuestClassProcessors discovered = NeoGuestClassProcessors.discover(loader, List.of(modJar), j -> true);
			TransformChain chain = new TransformChain();
			discovered.registerPreMixin(chain);
			TransformContext ctx = new TransformContext(EnvType.SERVER, false, "named");
			loader.setTransformer((name, bytes) -> chain.applyBeforeMixin(name, bytes, ctx));

			// Load two classes without calling applyFailures(): attribution must happen immediately on first failure.
			assertNotNull(Class.forName("probe.TargetBean", false, loader));
			assertNotNull(Class.forName("probe.TargetBean2", false, loader));
		}
		ModCatalog.Entry row = ModCatalog.everything().stream()
				.filter(e -> "livebad".equals(e.modId())).findFirst().orElseThrow();
		assertEquals(ModCatalog.Status.DEGRADED, row.status(),
				"runtime ClassProcessor failure must immediately mark published ModCatalog DEGRADED");
		assertTrue(row.statusDetail().contains("live:boom"), row.statusDetail());
		assertTrue(row.statusDetail().contains("probe.TargetBean"), row.statusDetail());
		assertFalse(row.statusDetail().contains("probe.TargetBean2"),
				"repeated runtime failures for the same (jar, id) must be deduplicated: " + row.statusDetail());
		assertEquals(1, row.statusDetail().split("live:boom", -1).length - 1,
				"repeated runtime failures for the same (jar, id) must be deduplicated: " + row.statusDetail());
	}

	@Test
	void computeFramesClassProcessorHandlesArrayStackMerges() throws Exception {
		Path carrier = requireCarrier();
		Path mods = Files.createDirectories(root.resolve("mods"));

		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("META-INF/neoforge.mods.toml", toml("framesmod", "1.0.0").getBytes(StandardCharsets.UTF_8));
		entries.put("META-INF/services/" + PROCESSOR_SPI,
				"probe.FramesProcessor\n".getBytes(StandardCharsets.UTF_8));
		entries.put("probe/FramesProcessor.class",
				classProcessorClass("probe/FramesProcessor", "test", "frames", "DEFAULT", "frames", false,
						List.of(), List.of(), "COMPUTE_FRAMES", "probe/ArrayMergeBean"));
		entries.put("probe/ArrayMergeBean.class", arrayMergeBeanClass("probe/ArrayMergeBean"));
		Path modJar = Files.write(mods.resolve("framesmod.jar"), zip(entries));

		try (ForbricClassLoader loader = new ForbricClassLoader(
				new URL[] {modJar.toUri().toURL(), carrier.toUri().toURL()},
				LoggingStandIns.over(NeoEarlyLocatorsTest.class.getClassLoader()))) {
			NeoGuestClassProcessors discovered = NeoGuestClassProcessors.discover(loader, List.of(modJar), j -> true);
			TransformChain chain = new TransformChain();
			discovered.registerPreMixin(chain);
			TransformContext ctx = new TransformContext(EnvType.SERVER, false, "named");
			loader.setTransformer((name, bytes) -> chain.applyBeforeMixin(name, bytes, ctx));

			Class<?> loaded = Class.forName("probe.ArrayMergeBean", true, loader);
			Method choose = loaded.getMethod("choose", boolean.class, String[].class, Object[].class);
			Object[] res = (Object[]) choose.invoke(null, true, new String[] {"ok"}, new Object[] {"no"});
			assertEquals("ok", res[0]);
			Method choose2d = loaded.getMethod("choose2d", boolean.class, String[][].class, Object[][].class);
			Object[][] res2d = (Object[][]) choose2d.invoke(null, true, new String[][] {{"ok2"}}, new Object[][] {{"no2"}});
			assertEquals("ok2", res2d[0][0]);
		}
	}

	@Test
	void locatorAddedLibraryJarEntersForgeFamilyClasspathWhileRefusedAndFabricJarsDoNot() throws Exception {
		Path carrier = requireCarrier();
		Path mods = Files.createDirectories(root.resolve("mods"));
		Path external = Files.createDirectories(root.resolve("external"));

		Path libJar = Files.write(external.resolve("extra-lib.jar"), zip(Map.of(
				"META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nFMLModType: LIBRARY\n".getBytes(StandardCharsets.UTF_8),
				"probe/ExtraLibMarker.class", emptyClass("probe/ExtraLibMarker"))));
		Path fabricJar = Files.write(external.resolve("extra-fabric.jar"), zip(Map.of(
				"fabric.mod.json", "{\"schemaVersion\":1,\"id\":\"extrafabric\",\"version\":\"1.0.0\"}\n"
						.getBytes(StandardCharsets.UTF_8))));
		Path forgeJar = Files.write(external.resolve("extra-forge.jar"), zip(Map.of(
				"META-INF/mods.toml", ("modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
						+ "[[mods]]\nmodId=\"extraforge\"\nversion=\"1.0.0\"\n").getBytes(StandardCharsets.UTF_8))));
		System.setProperty(TARGET_PROP, libJar.toAbsolutePath() + ";" + fabricJar.toAbsolutePath() + ";"
				+ forgeJar.toAbsolutePath());

		Map<String, byte[]> wrapper = new LinkedHashMap<>();
		wrapper.put("META-INF/neoforge.mods.toml", toml("lib_locator_wrapper", "1.0.0").getBytes(StandardCharsets.UTF_8));
		wrapper.put("META-INF/services/" + CANDIDATE_LOCATOR_SPI,
				"probe.MultiPathCandidateLocator\n".getBytes(StandardCharsets.UTF_8));
		wrapper.put("probe/MultiPathCandidateLocator.class",
				multiPathCandidateLocatorClass("probe/MultiPathCandidateLocator"));
		Files.write(mods.resolve("lib-locator-wrapper.jar"), zip(wrapper));

		NeoEarlyLocators.configure(List.of(carrier), mcLibrariesIfPresent(), root, Side.DEDICATED_SERVER, "26.2");
		DuplicateModArbiter.Decision decision = DuplicateModArbiter.arbitrate(mods, EnvType.SERVER);
		List<Path> discovered = KernelBoot.discoverForgeFamilyModJars(mods, decision).jars().stream()
				.map(p -> p.toAbsolutePath().normalize()).toList();

		assertTrue(discovered.contains(libJar.toAbsolutePath().normalize()),
				"locator-added pure library jar must enter forgeFamily.jars(): " + discovered);
		assertFalse(discovered.contains(fabricJar.toAbsolutePath().normalize()),
				"Fabric-owned jar added by locator must not enter forgeFamily.jars(): " + discovered);
		assertFalse(discovered.contains(forgeJar.toAbsolutePath().normalize()),
				"refused MinecraftForge jar added by locator must not enter forgeFamily.jars(): " + discovered);
	}

	@ExpectCaught({"EarlyLocators", "ClassProcessor"})
	@Test
	void attemptedButFailedStartupServicesAreNotDoubleReportedByAudit() throws Exception {
		Path carrier = requireCarrier();
		Path mods = Files.createDirectories(root.resolve("mods"));

		Map<String, byte[]> badLocEntries = new LinkedHashMap<>();
		badLocEntries.put("META-INF/neoforge.mods.toml", toml("bad_locator_mod", "1.0.0").getBytes(StandardCharsets.UTF_8));
		badLocEntries.put("META-INF/services/" + CANDIDATE_LOCATOR_SPI,
				"probe.ThrowingCandidateLocator\n".getBytes(StandardCharsets.UTF_8));
		badLocEntries.put("probe/ThrowingCandidateLocator.class",
				throwingCandidateLocatorClass("probe/ThrowingCandidateLocator"));
		Path badLocJar = Files.write(mods.resolve("bad-locator.jar"), zip(badLocEntries));

		Map<String, byte[]> badProvEntries = new LinkedHashMap<>();
		badProvEntries.put("META-INF/neoforge.mods.toml", toml("bad_provider_mod", "1.0.0").getBytes(StandardCharsets.UTF_8));
		badProvEntries.put("META-INF/services/" + PROCESSOR_PROVIDER_SPI,
				"probe.ThrowingProcessorProvider\n".getBytes(StandardCharsets.UTF_8));
		badProvEntries.put("probe/ThrowingProcessorProvider.class",
				throwingProcessorProviderClass("probe/ThrowingProcessorProvider"));
		Path badProvJar = Files.write(mods.resolve("bad-provider.jar"), zip(badProvEntries));

		NeoEarlyLocators.configure(List.of(carrier), mcLibrariesIfPresent(), root, Side.DEDICATED_SERVER, "26.2");
		DuplicateModArbiter.arbitrate(mods, EnvType.SERVER);

		ModCatalog.publish(List.of(
				new ModCatalog.Entry(Ecosystem.NEOFORGE, "bad_provider_mod", "bad_provider_mod", "1.0.0", "",
						List.of(), "bad-provider.jar", "", "")));

		try (ForbricClassLoader loader = new ForbricClassLoader(
				new URL[] {badProvJar.toUri().toURL(), carrier.toUri().toURL()},
				LoggingStandIns.over(NeoEarlyLocatorsTest.class.getClassLoader()))) {
			NeoGuestClassProcessors.discover(loader, List.of(badProvJar), j -> true);
		}
		NeoEarlyLocators.applyFailures();
		NeoGuestClassProcessors.applyFailures();

		assertEquals(List.of(), NeoStartupServiceAudit.report(List.of(badLocJar, badProvJar), j -> true),
				"attempted-but-failed startup services must not be double-reported as 'does not run'");
		ModCatalog.Entry provRow = ModCatalog.everything().stream()
				.filter(e -> "bad_provider_mod".equals(e.modId())).findFirst().orElseThrow();
		assertEquals(ModCatalog.Status.DEGRADED, provRow.status());
		assertFalse(provRow.statusDetail().contains("Forbric does not run"), provRow.statusDetail());
	}

	@Test
	void launchContextReportsRealCarrierVersionOnceEcosystemVersionsRecorded() throws Exception {
		Path carrier = requireCarrier();
		Path mods = Files.createDirectories(root.resolve("mods"));

		net.forbric.kernel.metadata.forge.EcosystemVersions.record(List.of(carrier));
		String expectedNeo = net.forbric.kernel.metadata.forge.EcosystemVersions.provided("neoforge");
		assertNotNull(expectedNeo, "staged carrier must record a real neoforge version");

		Map<String, byte[]> wrapper = new LinkedHashMap<>();
		wrapper.put("META-INF/neoforge.mods.toml", toml("ver_wrapper", "1.0.0").getBytes(StandardCharsets.UTF_8));
		wrapper.put("META-INF/services/" + CANDIDATE_LOCATOR_SPI,
				"probe.VersionReadingLocator\n".getBytes(StandardCharsets.UTF_8));
		wrapper.put("probe/VersionReadingLocator.class",
				versionReadingLocatorClass("probe/VersionReadingLocator"));
		Files.write(mods.resolve("ver-wrapper.jar"), zip(wrapper));

		NeoEarlyLocators.configure(List.of(carrier), mcLibrariesIfPresent(), root, Side.DEDICATED_SERVER, "26.2");
		DuplicateModArbiter.arbitrate(mods, EnvType.SERVER);

		assertEquals(expectedNeo, System.getProperty(VERSION_PROP),
				"ILaunchContext.getVersions().neoForgeVersion() must report the recorded carrier version");
	}

	@Test
	void classProcessorProviderSeesSeededFmlPaths() throws Exception {
		Path carrier = requireCarrier();
		Path mods = Files.createDirectories(root.resolve("mods"));

		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("META-INF/neoforge.mods.toml", toml("pathsprov", "1.0.0").getBytes(StandardCharsets.UTF_8));
		entries.put("META-INF/services/" + PROCESSOR_PROVIDER_SPI,
				"probe.FmlPathsReadingProvider\n".getBytes(StandardCharsets.UTF_8));
		entries.put("probe/FmlPathsReadingProvider.class",
				fmlPathsReadingProviderClass("probe/FmlPathsReadingProvider"));
		Path modJar = Files.write(mods.resolve("pathsprov.jar"), zip(entries));

		List<URL> libUrls = new ArrayList<>();
		for (Path lib : mcLibrariesIfPresent()) libUrls.add(lib.toUri().toURL());
		try (URLClassLoader libParent = new URLClassLoader(libUrls.toArray(URL[]::new),
						NeoEarlyLocatorsTest.class.getClassLoader());
				ForbricClassLoader loader = new ForbricClassLoader(
						new URL[] {modJar.toUri().toURL(), carrier.toUri().toURL()}, libParent)) {
			PassiveSeeder.seedNeoForgePaths(loader, root);
			NeoGuestClassProcessors.discover(loader, List.of(modJar), j -> true);
			assertEquals(root.toAbsolutePath().normalize().toString(), System.getProperty(GAMEDIR_PROP),
					"ClassProcessorProvider.createProcessors() must see FMLPaths.GAMEDIR seeded before discovery");
		}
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
		return classProcessorClass(internalName, ns, path, hintName, token, shouldThrow,
				List.of(), List.of(), "SIMPLE_REWRITE", "probe/TargetBean");
	}

	private static byte[] classProcessorClass(String internalName, String ns, String path, String hintName,
			String token, boolean shouldThrow, List<String> runsBeforeSpecs, List<String> runsAfterSpecs,
			String computeFlagsName, String targetPrefix) {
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

		if (!runsBeforeSpecs.isEmpty()) emitProcessorNameSetMethod(cw, "runsBefore", runsBeforeSpecs);
		if (!runsAfterSpecs.isEmpty()) emitProcessorNameSetMethod(cw, "runsAfter", runsAfterSpecs);

		MethodVisitor handles = cw.visitMethod(Opcodes.ACC_PUBLIC, "handlesClass",
				"(Lnet/neoforged/neoforgespi/transformation/ClassProcessor$SelectionContext;)Z", null, null);
		handles.visitCode();
		handles.visitVarInsn(Opcodes.ALOAD, 1);
		handles.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
				"net/neoforged/neoforgespi/transformation/ClassProcessor$SelectionContext",
				"type", "()Lorg/objectweb/asm/Type;", false);
		handles.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/objectweb/asm/Type",
				"getInternalName", "()Ljava/lang/String;", false);
		handles.visitLdcInsn(targetPrefix);
		handles.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "startsWith", "(Ljava/lang/String;)Z", false);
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
					computeFlagsName, "Lnet/neoforged/neoforgespi/transformation/ClassProcessor$ComputeFlags;");
			process.visitInsn(Opcodes.ARETURN);
		}
		process.visitMaxs(0, 0);
		process.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static void emitProcessorNameSetMethod(ClassWriter cw, String methodName, List<String> specs) {
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, methodName, "()Ljava/util/Set;", null, null);
		mv.visitCode();
		mv.visitTypeInsn(Opcodes.NEW, "java/util/HashSet");
		mv.visitInsn(Opcodes.DUP);
		mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/HashSet", "<init>", "()V", false);
		mv.visitVarInsn(Opcodes.ASTORE, 1);
		for (String spec : specs) {
			mv.visitVarInsn(Opcodes.ALOAD, 1);
			if ("MIXIN".equals(spec)) {
				mv.visitFieldInsn(Opcodes.GETSTATIC,
						"net/neoforged/neoforgespi/transformation/ClassProcessorIds",
						"MIXIN", "Lnet/neoforged/neoforgespi/transformation/ProcessorName;");
			} else {
				String[] parts = spec.split(":", 2);
				mv.visitTypeInsn(Opcodes.NEW, "net/neoforged/neoforgespi/transformation/ProcessorName");
				mv.visitInsn(Opcodes.DUP);
				mv.visitLdcInsn(parts[0]);
				mv.visitLdcInsn(parts[1]);
				mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
						"net/neoforged/neoforgespi/transformation/ProcessorName",
						"<init>", "(Ljava/lang/String;Ljava/lang/String;)V", false);
			}
			mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Set", "add", "(Ljava/lang/Object;)Z", true);
			mv.visitInsn(Opcodes.POP);
		}
		mv.visitVarInsn(Opcodes.ALOAD, 1);
		mv.visitInsn(Opcodes.ARETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
	}

	private static byte[] arrayMergeBeanClass(String internalName) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		emitDefaultCtor(cw);

		// public static Object[] choose(boolean flag, String[] a, Object[] b) { return flag ? a : b; }
		MethodVisitor m1 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "choose",
				"(Z[Ljava/lang/String;[Ljava/lang/Object;)[Ljava/lang/Object;", null, null);
		m1.visitCode();
		org.objectweb.asm.Label else1 = new org.objectweb.asm.Label();
		org.objectweb.asm.Label join1 = new org.objectweb.asm.Label();
		m1.visitVarInsn(Opcodes.ILOAD, 0);
		m1.visitJumpInsn(Opcodes.IFEQ, else1);
		m1.visitVarInsn(Opcodes.ALOAD, 1);
		m1.visitJumpInsn(Opcodes.GOTO, join1);
		m1.visitLabel(else1);
		m1.visitVarInsn(Opcodes.ALOAD, 2);
		m1.visitLabel(join1);
		m1.visitInsn(Opcodes.ARETURN);
		m1.visitMaxs(0, 0);
		m1.visitEnd();

		// public static Object[][] choose2d(boolean flag, String[][] a, Object[][] b) { return flag ? a : b; }
		MethodVisitor m2 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "choose2d",
				"(Z[[Ljava/lang/String;[[Ljava/lang/Object;)[[Ljava/lang/Object;", null, null);
		m2.visitCode();
		org.objectweb.asm.Label else2 = new org.objectweb.asm.Label();
		org.objectweb.asm.Label join2 = new org.objectweb.asm.Label();
		m2.visitVarInsn(Opcodes.ILOAD, 0);
		m2.visitJumpInsn(Opcodes.IFEQ, else2);
		m2.visitVarInsn(Opcodes.ALOAD, 1);
		m2.visitJumpInsn(Opcodes.GOTO, join2);
		m2.visitLabel(else2);
		m2.visitVarInsn(Opcodes.ALOAD, 2);
		m2.visitLabel(join2);
		m2.visitInsn(Opcodes.ARETURN);
		m2.visitMaxs(0, 0);
		m2.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] multiPathCandidateLocatorClass(String internalName) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES) {
			@Override
			protected String getCommonSuperClass(String a, String b) {
				return "java/lang/Object";
			}
		};
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object",
				new String[] {"net/neoforged/neoforgespi/locating/IModFileCandidateLocator"});
		emitDefaultCtor(cw);

		MethodVisitor find = cw.visitMethod(Opcodes.ACC_PUBLIC, "findCandidates",
				"(Lnet/neoforged/neoforgespi/ILaunchContext;Lnet/neoforged/neoforgespi/locating/IDiscoveryPipeline;)V",
				null, null);
		find.visitCode();
		// String[] parts = System.getProperty(TARGET_PROP).split(";");
		find.visitLdcInsn(TARGET_PROP);
		find.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
				"(Ljava/lang/String;)Ljava/lang/String;", false);
		find.visitLdcInsn(";");
		find.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "split",
				"(Ljava/lang/String;)[Ljava/lang/String;", false);
		find.visitVarInsn(Opcodes.ASTORE, 3);
		find.visitInsn(Opcodes.ICONST_0);
		find.visitVarInsn(Opcodes.ISTORE, 4);
		org.objectweb.asm.Label loop = new org.objectweb.asm.Label();
		org.objectweb.asm.Label end = new org.objectweb.asm.Label();
		find.visitLabel(loop);
		find.visitVarInsn(Opcodes.ILOAD, 4);
		find.visitVarInsn(Opcodes.ALOAD, 3);
		find.visitInsn(Opcodes.ARRAYLENGTH);
		find.visitJumpInsn(Opcodes.IF_ICMPGE, end);
		find.visitVarInsn(Opcodes.ALOAD, 2);
		find.visitVarInsn(Opcodes.ALOAD, 3);
		find.visitVarInsn(Opcodes.ILOAD, 4);
		find.visitInsn(Opcodes.AALOAD);
		find.visitInsn(Opcodes.ICONST_0);
		find.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/String");
		find.visitMethodInsn(Opcodes.INVOKESTATIC, "java/nio/file/Path", "of",
				"(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;", true);
		find.visitFieldInsn(Opcodes.GETSTATIC, "net/neoforged/neoforgespi/locating/ModFileDiscoveryAttributes",
				"DEFAULT", "Lnet/neoforged/neoforgespi/locating/ModFileDiscoveryAttributes;");
		find.visitFieldInsn(Opcodes.GETSTATIC, "net/neoforged/neoforgespi/locating/IncompatibleFileReporting",
				"WARN_ALWAYS", "Lnet/neoforged/neoforgespi/locating/IncompatibleFileReporting;");
		find.visitMethodInsn(Opcodes.INVOKEINTERFACE, "net/neoforged/neoforgespi/locating/IDiscoveryPipeline",
				"addPath",
				"(Ljava/nio/file/Path;Lnet/neoforged/neoforgespi/locating/ModFileDiscoveryAttributes;"
						+ "Lnet/neoforged/neoforgespi/locating/IncompatibleFileReporting;)Ljava/util/Optional;",
				true);
		find.visitInsn(Opcodes.POP);
		find.visitIincInsn(4, 1);
		find.visitJumpInsn(Opcodes.GOTO, loop);
		find.visitLabel(end);
		find.visitInsn(Opcodes.RETURN);
		find.visitMaxs(0, 0);
		find.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] throwingCandidateLocatorClass(String internalName) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object",
				new String[] {"net/neoforged/neoforgespi/locating/IModFileCandidateLocator"});
		emitDefaultCtor(cw);

		MethodVisitor find = cw.visitMethod(Opcodes.ACC_PUBLIC, "findCandidates",
				"(Lnet/neoforged/neoforgespi/ILaunchContext;Lnet/neoforged/neoforgespi/locating/IDiscoveryPipeline;)V",
				null, null);
		find.visitCode();
		find.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException");
		find.visitInsn(Opcodes.DUP);
		find.visitLdcInsn("synthetic locator failure");
		find.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException",
				"<init>", "(Ljava/lang/String;)V", false);
		find.visitInsn(Opcodes.ATHROW);
		find.visitMaxs(0, 0);
		find.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] throwingProcessorProviderClass(String internalName) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object",
				new String[] {"net/neoforged/neoforgespi/transformation/ClassProcessorProvider"});
		emitDefaultCtor(cw);

		MethodVisitor create = cw.visitMethod(Opcodes.ACC_PUBLIC, "createProcessors",
				"(Lnet/neoforged/neoforgespi/transformation/ClassProcessorProvider$Context;"
						+ "Lnet/neoforged/neoforgespi/transformation/ClassProcessorProvider$Collector;)V",
				null, null);
		create.visitCode();
		create.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException");
		create.visitInsn(Opcodes.DUP);
		create.visitLdcInsn("synthetic provider failure");
		create.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException",
				"<init>", "(Ljava/lang/String;)V", false);
		create.visitInsn(Opcodes.ATHROW);
		create.visitMaxs(0, 0);
		create.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] versionReadingLocatorClass(String internalName) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object",
				new String[] {"net/neoforged/neoforgespi/locating/IModFileCandidateLocator"});
		emitDefaultCtor(cw);

		MethodVisitor find = cw.visitMethod(Opcodes.ACC_PUBLIC, "findCandidates",
				"(Lnet/neoforged/neoforgespi/ILaunchContext;Lnet/neoforged/neoforgespi/locating/IDiscoveryPipeline;)V",
				null, null);
		find.visitCode();
		find.visitLdcInsn(VERSION_PROP);
		find.visitVarInsn(Opcodes.ALOAD, 1);
		find.visitMethodInsn(Opcodes.INVOKEINTERFACE, "net/neoforged/neoforgespi/ILaunchContext",
				"getVersions", "()Lnet/neoforged/fml/loading/VersionInfo;", true);
		find.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/neoforged/fml/loading/VersionInfo",
				"neoForgeVersion", "()Ljava/lang/String;", false);
		find.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
				"(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
		find.visitInsn(Opcodes.POP);
		find.visitInsn(Opcodes.RETURN);
		find.visitMaxs(0, 0);
		find.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] fmlPathsReadingProviderClass(String internalName) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object",
				new String[] {"net/neoforged/neoforgespi/transformation/ClassProcessorProvider"});
		emitDefaultCtor(cw);

		MethodVisitor create = cw.visitMethod(Opcodes.ACC_PUBLIC, "createProcessors",
				"(Lnet/neoforged/neoforgespi/transformation/ClassProcessorProvider$Context;"
						+ "Lnet/neoforged/neoforgespi/transformation/ClassProcessorProvider$Collector;)V",
				null, null);
		create.visitCode();
		create.visitLdcInsn(GAMEDIR_PROP);
		create.visitFieldInsn(Opcodes.GETSTATIC, "net/neoforged/fml/loading/FMLPaths",
				"GAMEDIR", "Lnet/neoforged/fml/loading/FMLPaths;");
		create.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/neoforged/fml/loading/FMLPaths",
				"get", "()Ljava/nio/file/Path;", false);
		create.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/nio/file/Path",
				"toString", "()Ljava/lang/String;", true);
		create.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
				"(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
		create.visitInsn(Opcodes.POP);
		create.visitInsn(Opcodes.RETURN);
		create.visitMaxs(0, 0);
		create.visitEnd();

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
