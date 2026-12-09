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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import net.forbric.api.ModPresence;
import net.forbric.kernel.LoggingStandIns;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import net.forbric.kernel.discovery.ForbricModDiscoverer;

/**
 * {@link KernelModFileInfo#showAsResourcePack()} and {@link KernelModFileInfo#showAsDataPack()} must answer what
 * the jar's top-level {@code neoforge.mods.toml} declares, defaulting to {@code false} when omitted, non-boolean,
 * or with {@code -Dforbric.fileConfigElements=off}.
 */
@ResourceLock("system-properties")
class KernelModFileInfoShowAsTest {
	private static final Path STAGED = TestFixtures.stagedRoot();

	@TempDir
	Path tmp;

	@AfterEach
	void clear() {
		System.clearProperty("forbric.fileConfigElements");
		ModPresence.publishForgeFamily(List.of());
		ModPresence.publishFabric(List.of());
	}

	@Test
	void showAsFlagsAnswerTrueWhenDeclaredTrueInTopLevelToml() throws Exception {
		Path both = jar("both.jar", "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "showAsResourcePack=true\nshowAsDataPack=true\n"
				+ "[[mods]]\nmodId=\"bothmod\"\nversion=\"1.0.0\"\n");
		Path rpOnly = jar("rponly.jar", "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "showAsResourcePack=true\nshowAsDataPack=false\n"
				+ "[[mods]]\nmodId=\"rponly\"\nversion=\"1.0.0\"\n");
		Path dpOnly = jar("dponly.jar", "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "showAsResourcePack=false\nshowAsDataPack=true\n"
				+ "[[mods]]\nmodId=\"dponly\"\nversion=\"1.0.0\"\n");

		ForbricModDiscoverer discoverer = new ForbricModDiscoverer();
		ModPresence.publishForgeFamily(List.of(
				discoverer.discoverJar(both).getFirst(),
				discoverer.discoverJar(rpOnly).getFirst(),
				discoverer.discoverJar(dpOnly).getFirst()));

		try (URLClassLoader runtime = runtimeLoader()) {
			Object bothFile = owningFile(runtime, "bothmod", both);
			assertTrue((boolean) call(bothFile, "showAsResourcePack"));
			assertTrue((boolean) call(bothFile, "showAsDataPack"));

			Object rpFile = owningFile(runtime, "rponly", rpOnly);
			assertTrue((boolean) call(rpFile, "showAsResourcePack"));
			assertFalse((boolean) call(rpFile, "showAsDataPack"));

			Object dpFile = owningFile(runtime, "dponly", dpOnly);
			assertFalse((boolean) call(dpFile, "showAsResourcePack"));
			assertTrue((boolean) call(dpFile, "showAsDataPack"));
		}
	}

	@Test
	void showAsFlagsDefaultToFalseWhenOmittedFalseNonBooleanOrConfigElementsOff() throws Exception {
		Path omitted = jar("omitted.jar", "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "[[mods]]\nmodId=\"omittedmod\"\nversion=\"1.0.0\"\n");
		Path explicitFalse = jar("false.jar", "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "showAsResourcePack=false\nshowAsDataPack=false\n"
				+ "[[mods]]\nmodId=\"falsemod\"\nversion=\"1.0.0\"\n");
		Path nonBoolean = jar("nonbool.jar", "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "showAsResourcePack=\"true\"\nshowAsDataPack=1\n"
				+ "[[mods]]\nmodId=\"nonboolmod\"\nversion=\"1.0.0\"\n");
		Path declaredTrue = jar("trueoff.jar", "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "showAsResourcePack=true\nshowAsDataPack=true\n"
				+ "[[mods]]\nmodId=\"trueoffmod\"\nversion=\"1.0.0\"\n");

		ForbricModDiscoverer discoverer = new ForbricModDiscoverer();
		ModPresence.publishForgeFamily(List.of(
				discoverer.discoverJar(omitted).getFirst(),
				discoverer.discoverJar(explicitFalse).getFirst(),
				discoverer.discoverJar(nonBoolean).getFirst(),
				discoverer.discoverJar(declaredTrue).getFirst()));

		try (URLClassLoader runtime = runtimeLoader()) {
			Object omittedFile = owningFile(runtime, "omittedmod", omitted);
			assertFalse((boolean) call(omittedFile, "showAsResourcePack"));
			assertFalse((boolean) call(omittedFile, "showAsDataPack"));

			Object falseFile = owningFile(runtime, "falsemod", explicitFalse);
			assertFalse((boolean) call(falseFile, "showAsResourcePack"));
			assertFalse((boolean) call(falseFile, "showAsDataPack"));

			Object nonBoolFile = owningFile(runtime, "nonboolmod", nonBoolean);
			assertFalse((boolean) call(nonBoolFile, "showAsResourcePack"), "non-boolean string must not coerce to true");
			assertFalse((boolean) call(nonBoolFile, "showAsDataPack"), "non-boolean integer must not coerce to true");
		}

		System.setProperty("forbric.fileConfigElements", "off");
		try (URLClassLoader runtime = runtimeLoader()) {
			Object offFile = owningFile(runtime, "trueoffmod", declaredTrue);
			assertFalse((boolean) call(offFile, "showAsResourcePack"));
			assertFalse((boolean) call(offFile, "showAsDataPack"));
		}
	}

	@Test
	void multiModSharedFileReportsTheFilesShowAsFlagsToEveryMod() throws Exception {
		Path shared = jar("shared.jar", "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
				+ "showAsResourcePack=true\nshowAsDataPack=true\n"
				+ "[[mods]]\nmodId=\"alpha\"\nversion=\"1.0.0\"\n"
				+ "[[mods]]\nmodId=\"beta\"\nversion=\"2.0.0\"\n");

		ModPresence.publishForgeFamily(new ForbricModDiscoverer().discoverJar(shared));

		try (URLClassLoader runtime = runtimeLoader()) {
			Object alphaFile = owningFile(runtime, "alpha", shared);
			Object betaFile = owningFile(runtime, "beta", shared);
			assertSame(alphaFile, betaFile, "both mods of one jar share one KernelModFileInfo");
			assertEquals(true, call(alphaFile, "showAsResourcePack"));
			assertEquals(true, call(betaFile, "showAsDataPack"));
		}
	}

	private Path jar(String name, String toml) throws Exception {
		Path path = tmp.resolve(name);
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(path))) {
			zip.putNextEntry(new ZipEntry("META-INF/neoforge.mods.toml"));
			zip.write(toml.getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
		}
		return path;
	}

	private static Object owningFile(ClassLoader runtime, String modId, Path jar) throws Exception {
		Object info = Class.forName("net.forbric.kernel.runtime.KernelContainers", true, runtime)
				.getMethod("modInfo", String.class, Path.class)
				.invoke(null, modId, jar);
		return call(info, "getOwningFile");
	}

	private static Object call(Object target, String method) throws Exception {
		Method m = target.getClass().getMethod(method);
		m.setAccessible(true);
		return m.invoke(target);
	}

	private static URLClassLoader runtimeLoader() throws Exception {
		Path compiled = Path.of(System.getProperty("forbric.testRuntimeClasses", "build/classes/java/runtime"));
		Path carrier = STAGED.resolve(TestFixtures.NEO_CARRIER_JAR);
		TestFixtures.requireFile(Fixture.STAGED, carrier, "staged carrier absent");
		TestFixtures.require(Fixture.GAME_SIDE, Files.isDirectory(compiled), "staged runtime classes absent");
		return new URLClassLoader(new URL[] {compiled.toUri().toURL(), carrier.toUri().toURL()},
				LoggingStandIns.over(KernelModFileInfoShowAsTest.class.getClassLoader()));
	}
}
