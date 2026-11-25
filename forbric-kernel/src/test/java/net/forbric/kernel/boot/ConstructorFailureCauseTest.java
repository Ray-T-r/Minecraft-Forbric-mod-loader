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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import net.forbric.api.CompatibilityFindings;
import net.forbric.api.Ecosystem;
import net.forbric.api.ModCatalog;
import net.forbric.kernel.discovery.ModAnnotationScanner;

/**
 * A {@code @Mod} constructor that threw keeps what it threw, all the way to the reports: the exception is the only thing
 * that tells "the mod is broken" from "Forbric handed it an object that is not the type its own loader hands it".
 *
 * <p>The shape is Better ModList's on the client: its bundled Mod Menu casts what {@code IModFile.getModFileInfo()}
 * returns to NeoForge's {@code ModFileInfo}, the kernel's {@code KernelModFileInfo} is not one, and the load report told
 * the player the usual reasons — a different Minecraft version, a missing dependency — and to take the mod out. Each
 * shape here is built with a real cast, so the message is the JVM's own; the frame it was thrown in is set to the mod's.
 */
@ResourceLock("ModCatalog")
@ResourceLock("system-properties")
class ConstructorFailureCauseTest {
	private static final ModAnnotationScanner.ModClassInfo MOD_MENU =
			new ModAnnotationScanner.ModClassInfo("com.terraformersmc.modmenu.ModMenu", "better_modlist", Ecosystem.NEOFORGE);
	private static final String GENERIC_EN = "built for a different Minecraft version";
	private static final String GENERIC_ZH = "给别的 Minecraft 版本做的";

	@TempDir
	Path dir;

	/** Stands for a kernel object (its name is under net.forbric.) a mod casts to a native type. */
	static final class KernelStandIn {
	}

	@BeforeEach
	@AfterEach
	void reset() {
		ModCatalog.publish(List.of());
		CompatibilityFindings.reset();
		KernelLoadReport.reset();
	}

	@Test
	void aKernelObjectFailingTheModsCastIsForbricsProblemInTheReportAndTheEvidence() throws Exception {
		ClassCastException cast = assertThrows(ClassCastException.class, () -> {
			Runnable unused = (Runnable) (Object) new KernelStandIn();
			unused.run();
		});
		String text = constructorFails(thrownByTheMod(cast));

		String json = Files.readString(dir.resolve("compatibility-report.json"), StandardCharsets.UTF_8);
		assertTrue(json.contains("cause=java.lang.ClassCastException: class " + KernelStandIn.class.getName()
				+ " cannot be cast"), json);
		assertTrue(json.contains("kernelType=true"), json);
		assertTrue(text.contains(KernelStandIn.class.getName()), "the report names the kernel's type: " + text);
		assertFalse(text.contains(GENERIC_EN) || text.contains(GENERIC_ZH),
				"a wrong-version / missing-dependency guess sends the player after the wrong culprit: " + text);
	}

	/** The mod's own cast failing is the mod's: the cause is kept, and the advice is the usual one. */
	@Test
	void theModsOwnCastFailingKeepsTheUsualAdvice() throws Exception {
		ClassCastException cast = assertThrows(ClassCastException.class, () -> {
			Runnable unused = (Runnable) (Object) "a mod's own value";
			unused.run();
		});
		String text = constructorFails(thrownByTheMod(cast));

		String json = Files.readString(dir.resolve("compatibility-report.json"), StandardCharsets.UTF_8);
		assertTrue(json.contains("cause=java.lang.ClassCastException: class java.lang.String cannot be cast"), json);
		assertFalse(json.contains("kernelType"), json);
		assertTrue(text.contains(GENERIC_EN) || text.contains(GENERIC_ZH), text);
	}

	/** A kernel type as the cast's TARGET is the mod handing the kernel the wrong thing: not the kernel's problem. */
	@Test
	void aKernelTypeAsTheTargetOfTheCastIsNotTheKernelsProblem() throws Exception {
		ClassCastException cast = assertThrows(ClassCastException.class, () -> {
			KernelStandIn unused = (KernelStandIn) (Object) "a mod's own value";
			unused.hashCode();
		});
		String text = constructorFails(thrownByTheMod(cast));

		String json = Files.readString(dir.resolve("compatibility-report.json"), StandardCharsets.UTF_8);
		assertFalse(json.contains("kernelType"), json);
		assertTrue(text.contains(GENERIC_EN) || text.contains(GENERIC_ZH), text);
	}

	/** The construction loop's bookkeeping for one class that threw, then the withdrawal and the report. */
	private String constructorFails(Throwable thrown) throws Exception {
		ModCatalog.publish(List.of(new ModCatalog.Entry(Ecosystem.NEOFORGE, "better_modlist", "Better ModList", "26.2.3", "",
				List.of(), "better_modlist-26.2.3.jar", "", "")));
		Set<String> otherSide = new LinkedHashSet<>();
		Map<String, List<String>> failed = new LinkedHashMap<>();
		KernelModLoader.recordNeoOutcome(MOD_MENU, true, thrown, otherSide, failed);
		KernelModLoader.markWithdrawn(List.of("better_modlist"), KernelModLoader.constructorThrew(failed.get("better_modlist")));
		Path report = dir.resolve("load-report.txt");
		KernelLoadReport.writeTo(report);
		return Files.readString(report, StandardCharsets.UTF_8);
	}

	/** {@code cast} as reflection hands a constructor's throw back: wrapped, thrown in the mod's constructor. */
	private static Throwable thrownByTheMod(ClassCastException cast) {
		cast.setStackTrace(new StackTraceElement[] {
				new StackTraceElement("com.terraformersmc.modmenu.ModMenu", "<init>", "ModMenu.java", 42) });
		return new InvocationTargetException(cast);
	}
}
