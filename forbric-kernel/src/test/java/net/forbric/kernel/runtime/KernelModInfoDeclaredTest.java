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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.forbric.api.DiscoveredMod;
import net.forbric.api.ModPresence;
import net.forbric.kernel.LoggingStandIns;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import net.forbric.kernel.discovery.ForbricModDiscoverer;

/**
 * A kernel-built NeoForge {@code IModInfo} describes a mod nested inside another mod's jar with that mod's OWN
 * manifest, not with {@link ModPresence}, which lists only what sits in {@code mods/}.
 *
 * <p>LibJF is the case that paid for it: its modules are all jar-in-jar, it finds every entry point it has in
 * {@code getModProperties()}, and against the empty table the presence lookup answered for them, LibJF
 * Translate's {@code libjf:config} — registered on native NeoForge — was never registered.
 */
class KernelModInfoDeclaredTest {
	private static final Path STAGED = TestFixtures.stagedRoot();

	@TempDir
	Path tmp;

	@AfterEach
	void clear() {
		System.clearProperty("forbric.declaredModMetadata");
		ModPresence.publishForgeFamily(List.of());
		ModPresence.publishFabric(List.of());
	}

	@Test
	void aNestedModIsDescribedByWhatItsOwnJarDeclared() throws Exception {
		Path jar = nestedJar();
		DiscoveredMod declared = new ForbricModDiscoverer().discoverJar(jar).get(0);
		// Presence knows only the outer jar — exactly as a boot publishes it.
		ModPresence.publishForgeFamily(List.of());

		try (URLClassLoader runtime = runtimeLoader()) {
			Object info = modInfo(runtime, jar, declared);
			Map<?, ?> properties = (Map<?, ?>) info.getClass().getMethod("getModProperties").invoke(info);
			assertTrue(properties.containsKey("libjf:entrypoints"),
					"LibJF reads libjf:config out of this table: " + properties);
			assertEquals("26.2.2+forge", info.getClass().getMethod("getVersion").invoke(info).toString());
			assertEquals("LibJF Translate", info.getClass().getMethod("getDisplayName").invoke(info));
		}
	}

	@Test
	void switchedOffItIsDescribedFromPresenceAloneAgain() throws Exception {
		Path jar = nestedJar();
		DiscoveredMod declared = new ForbricModDiscoverer().discoverJar(jar).get(0);
		System.setProperty("forbric.declaredModMetadata", "off");

		try (URLClassLoader runtime = runtimeLoader()) {
			Object info = modInfo(runtime, jar, declared);
			Map<?, ?> properties = (Map<?, ?>) info.getClass().getMethod("getModProperties").invoke(info);
			assertTrue(properties.isEmpty(), "off => the old empty table: " + properties);
			assertEquals("0.0", info.getClass().getMethod("getVersion").invoke(info).toString());
			assertEquals("libjf_translate_v1", info.getClass().getMethod("getDisplayName").invoke(info));
		}
	}

	@Test
	void withNothingDeclaredPresenceStillAnswers() throws Exception {
		Path jar = nestedJar();
		ModPresence.publishForgeFamily(new ForbricModDiscoverer().discoverJar(jar));

		try (URLClassLoader runtime = runtimeLoader()) {
			Object info = modInfo(runtime, jar, null);
			assertEquals("26.2.2+forge", info.getClass().getMethod("getVersion").invoke(info).toString(),
					"a mod in mods/ keeps the description presence always gave it");
		}
	}

	@Test
	void anotherModsEntryIsNeverTakenForThisOne() throws Exception {
		Path jar = nestedJar();
		DiscoveredMod declared = new ForbricModDiscoverer().discoverJar(jar).get(0);

		try (URLClassLoader runtime = runtimeLoader()) {
			Object info = Class.forName("net.forbric.kernel.runtime.KernelModInfo", true, runtime)
					.getMethod("of", String.class, Path.class, DiscoveredMod.class)
					.invoke(null, "some_other_mod", jar, declared);
			Map<?, ?> properties = (Map<?, ?>) info.getClass().getMethod("getModProperties").invoke(info);
			assertTrue(properties.isEmpty(), "an entry for a different id must not describe this mod");
		}
	}

	/**
	 * The object LibJF Config Core actually reads: {@code ModList.getModContainerById("libjf_translate_v1")
	 * .getModInfo()} is this class, and on a first launch its migration lambda casts
	 * {@code getModProperties().get("libjf:config")} to night-config's {@code Config} — which native FML hands it,
	 * because FML keeps the table's nested values as they were parsed. Built from LibJF's real manifest.
	 */
	@Test
	void libjfTranslatesMigrationTableReachesConfigCoreAsTheConfigItCastsTo() throws Exception {
		Path jar = tmp.resolve("libjf-translate-v1-26.2.2+forge.jar");
		try (java.io.InputStream in = getClass().getResourceAsStream("/forge/libjf-translate-v1.neoforge.mods.toml");
				ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			zip.putNextEntry(new ZipEntry("META-INF/neoforge.mods.toml"));
			zip.write(in.readAllBytes());
			zip.closeEntry();
		}
		DiscoveredMod declared = new ForbricModDiscoverer().discoverJar(jar).get(0);

		try (URLClassLoader runtime = runtimeLoader()) {
			Object info = modInfo(runtime, jar, declared);
			Map<?, ?> properties = (Map<?, ?>) info.getClass().getMethod("getModProperties").invoke(info);

			// DslConfigInstance.lambda$migrateFiles$0, one checkcast at a time.
			com.electronwill.nightconfig.core.Config libjfConfig =
					(com.electronwill.nightconfig.core.Config) properties.get("libjf:config");
			List<?> previousNames = (List<?>) libjfConfig.get("previous_names");
			assertEquals("libjf_translate_v1",
					((com.electronwill.nightconfig.core.Config) previousNames.get(0)).get("name"));
		}
	}

	/**
	 * The typed accessors answer what the mod's own {@code neoforge.mods.toml} declares, by the keys and fallbacks of
	 * NeoForge's {@code ModInfo} constructor ({@code javap}, staged carrier): {@code logoFile} from the entry, else the
	 * file; {@code logoBlur} the same, else true; {@code updateJSONURL} and {@code modUrl} from the entry, through
	 * {@code StringUtils.toURL}; dependencies from {@code [[dependencies.<id>]]}, features from {@code [features.<id>]};
	 * the license and issue tracker from the file. They answered empty for every mod, the data already in hand.
	 */
	@Test
	void theTypedAccessorsAnswerWhatTheModsManifestDeclares() throws Exception {
		Path jar = declaringJar();
		ModPresence.publishForgeFamily(new ForbricModDiscoverer().discoverJar(jar));

		try (URLClassLoader runtime = runtimeLoader()) {
			Object info = neoModInfo(runtime, "declaringmod", jar);
			assertEquals(Optional.of("logo.png"), call(info, "getLogoFile"), "the file-level logoFile, as FML falls back");
			assertEquals(false, call(info, "getLogoBlur"), "the entry's logoBlur");
			assertEquals("https://mod.test/home", url(call(info, "getModURL")));
			assertEquals("https://mod.test/updates.json", url(call(info, "getUpdateURL")));
			Object file = call(info, "getOwningFile");
			assertEquals("MIT", call(file, "getLicense"));

			List<?> dependencies = (List<?>) call(info, "getDependencies");
			assertEquals(2, dependencies.size(), "both [[dependencies.declaringmod]] entries: " + dependencies);
			Object required = dependencies.get(0), optional = dependencies.get(1);
			assertEquals("neoforge", call(required, "getModId"));
			assertEquals("REQUIRED", String.valueOf(call(required, "getType")));
			assertEquals("[26.2,)", String.valueOf(call(required, "getVersionRange")));
			assertEquals("NONE", String.valueOf(call(required, "getOrdering")));
			assertEquals("BOTH", String.valueOf(call(required, "getSide")));
			assertEquals(Optional.empty(), call(required, "getReason"));
			assertSame(info, call(required, "getOwner"), "a dependency's owner is the mod that declares it");
			assertEquals("jei", call(optional, "getModId"));
			assertEquals("OPTIONAL", String.valueOf(call(optional, "getType")));
			assertEquals("AFTER", String.valueOf(call(optional, "getOrdering")));
			assertEquals("CLIENT", String.valueOf(call(optional, "getSide")));
			assertEquals(Optional.of("shows recipes"), call(optional, "getReason"));
			assertEquals("https://jei.test/", url(call(optional, "getReferralURL")));

			List<?> features = (List<?>) call(info, "getForgeFeatures");
			assertEquals(1, features.size(), "[features.declaringmod]: " + features);
			assertEquals("javaVersion", call(features.get(0), "featureName"));
			assertEquals("[21,)", call(features.get(0), "featureBound"));
			assertSame(info, call(features.get(0), "modInfo"));
		}
	}

	/**
	 * A mod that declares none of those keys keeps every empty answer, except {@code getLogoBlur()}, which is true when
	 * nothing says otherwise, as NeoForge's own default is. A placeholder or malformed URL is no URL: NeoForge's
	 * {@code StringUtils.toURL} drops {@code myurl.me} and {@code example.invalid}, and would refuse the file over a
	 * malformed one, which the kernel has already loaded.
	 */
	@Test
	void aModDeclaringNoneOfThemAnswersAsNeoForgeDoesForAnAbsentKey() throws Exception {
		Path jar = tmp.resolve("plainmod.jar");
		writeToml(jar, "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"All rights reserved\"\n"
				+ "[[mods]]\nmodId=\"plainmod\"\nversion=\"1.0.0\"\n"
				+ "updateJSONURL=\"https://myurl.me/updates.json\"\nmodUrl=\"not a url\"\n");
		ModPresence.publishForgeFamily(new ForbricModDiscoverer().discoverJar(jar));

		try (URLClassLoader runtime = runtimeLoader()) {
			Object info = neoModInfo(runtime, "plainmod", jar);
			assertEquals(Optional.empty(), call(info, "getLogoFile"));
			assertEquals(true, call(info, "getLogoBlur"), "NeoForge's default when nothing declares it");
			assertEquals(Optional.empty(), call(info, "getUpdateURL"), "a placeholder URL is no URL");
			assertEquals(Optional.empty(), call(info, "getModURL"), "a malformed URL is no URL");
			assertEquals(List.of(), call(info, "getDependencies"));
			assertEquals(List.of(), call(info, "getForgeFeatures"));
			assertEquals("All rights reserved", call(call(info, "getOwningFile"), "getLicense"));
		}
	}

	private static Object neoModInfo(ClassLoader runtime, String modId, Path jar) throws Exception {
		return Class.forName("net.forbric.kernel.runtime.KernelContainers", true, runtime)
				.getMethod("modInfo", String.class, Path.class).invoke(null, modId, jar);
	}

	private static Object call(Object target, String method) throws Exception {
		java.lang.reflect.Method found = target.getClass().getMethod(method);
		found.setAccessible(true);
		return found.invoke(target);
	}

	private static String url(Object answer) {
		Object url = answer instanceof Optional<?> optional ? optional.orElse(null) : answer;
		return url == null ? null : url.toString();
	}

	/** A mod that declares every key {@code ModInfo} reads, one of them ({@code logoFile}) only at the file's top level. */
	private Path declaringJar() throws Exception {
		Path jar = tmp.resolve("declaringmod.jar");
		writeToml(jar, "modLoader=\"javafml\"\n"
				+ "loaderVersion=\"[1,)\"\n"
				+ "license=\"MIT\"\n"
				+ "logoFile=\"logo.png\"\n"
				+ "issueTrackerURL=\"https://mod.test/issues\"\n"
				+ "[[mods]]\n"
				+ "modId=\"declaringmod\"\n"
				+ "version=\"2.0.0\"\n"
				+ "logoBlur=false\n"
				+ "modUrl=\"https://mod.test/home\"\n"
				+ "updateJSONURL=\"https://mod.test/updates.json\"\n"
				+ "[[dependencies.declaringmod]]\n"
				+ "modId=\"neoforge\"\n"
				+ "type=\"required\"\n"
				+ "versionRange=\"[26.2,)\"\n"
				+ "[[dependencies.declaringmod]]\n"
				+ "modId=\"jei\"\n"
				+ "type=\"optional\"\n"
				+ "versionRange=\"[19,)\"\n"
				+ "ordering=\"AFTER\"\n"
				+ "side=\"CLIENT\"\n"
				+ "reason=\"shows recipes\"\n"
				+ "referralUrl=\"https://jei.test/\"\n"
				+ "[features.declaringmod]\n"
				+ "javaVersion=\"[21,)\"\n");
		return jar;
	}

	private static void writeToml(Path jar, String toml) throws Exception {
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			zip.putNextEntry(new ZipEntry("META-INF/neoforge.mods.toml"));
			zip.write(toml.getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
		}
	}

	private static Object modInfo(ClassLoader runtime, Path jar, DiscoveredMod declared) throws Exception {
		return Class.forName("net.forbric.kernel.runtime.KernelModInfo", true, runtime)
				.getMethod("of", String.class, Path.class, DiscoveredMod.class)
				.invoke(null, "libjf_translate_v1", jar, declared);
	}

	/** libjf-translate-v1 as it ships inside libjf-26.2.2+forge.jar: javafml, no @Mod class, a config entry point. */
	private Path nestedJar() throws Exception {
		Path jar = tmp.resolve("libjf-translate-v1-26.2.2+forge.jar");
		String toml = "modLoader = \"javafml\"\n"
				+ "loaderVersion = \"[1,)\"\n"
				+ "license = \"MIT\"\n"
				+ "\n"
				+ "[[mods]]\n"
				+ "modId = \"libjf_translate_v1\"\n"
				+ "version = \"26.2.2+forge\"\n"
				+ "displayName = \"LibJF Translate\"\n"
				+ "\n"
				+ "[[modproperties.libjf_translate_v1.\"libjf:entrypoints\".\"libjf:config\"]]\n"
				+ "value = \"dev.jfronny.libjf.translate.impl.TranslateConfig\"\n";
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			zip.putNextEntry(new ZipEntry("META-INF/neoforge.mods.toml"));
			zip.write(toml.getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
		}
		return jar;
	}

	private static URLClassLoader runtimeLoader() throws Exception {
		Path compiled = Path.of(System.getProperty("forbric.testRuntimeClasses", "build/classes/java/runtime"));
		Path carrier = STAGED.resolve(TestFixtures.NEO_CARRIER_JAR);
		TestFixtures.requireFile(Fixture.STAGED, carrier, "staged carrier absent");
		TestFixtures.require(Fixture.GAME_SIDE, Files.isDirectory(compiled), "staged runtime classes absent");
		return new URLClassLoader(new URL[] {compiled.toUri().toURL(), carrier.toUri().toURL()},
				LoggingStandIns.over(KernelModInfoDeclaredTest.class.getClassLoader()));
	}
}
