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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.util.List;

import org.junit.jupiter.api.Test;

/** The subject of a contract error, by the JVM's own wordings, and only a kernel one counts. */
class KernelTypeMismatchTest {
	private static final String KERNEL = "net.forbric.kernel.runtime.KernelModFileInfo";

	@Test
	void eachContractErrorNamesItsSubject() {
		assertEquals(KERNEL, KernelTypeMismatch.subject(modThrew(new ClassCastException("class " + KERNEL
				+ " cannot be cast to class net.neoforged.fml.loading.moddiscovery.ModFileInfo (in unnamed module)"))));
		assertEquals(KERNEL, KernelTypeMismatch.subject(modThrew(new AbstractMethodError("Receiver class " + KERNEL
				+ " does not define or inherit an implementation of the resolved method 'abstract java.lang.String getFoo()' "
				+ "of interface net.neoforged.neoforgespi.language.IModFileInfo."))));
		assertEquals(KERNEL, KernelTypeMismatch.subject(modThrew(new IncompatibleClassChangeError("Class " + KERNEL
				+ " does not implement the requested interface net.neoforged.neoforgespi.language.IModFileInfo"))));
		assertEquals(KERNEL, KernelTypeMismatch.subject(modThrew(new NoSuchMethodError("'java.lang.String " + KERNEL
				+ ".getFoo(int)'"))));
		assertEquals(KERNEL, KernelTypeMismatch.subject(modThrew(new NoSuchFieldError("Class " + KERNEL
				+ " does not have member field 'int foo'"))));
	}

	@Test
	void aRealCastOfAKernelObjectNamesItAndAKernelTargetDoesNot() {
		ClassCastException kernelObject = assertThrows(ClassCastException.class, () -> ((Runnable) (Object) this).run());
		assertEquals(getClass().getName(), KernelTypeMismatch.subjectOf(kernelObject.getMessage()));
		ClassCastException kernelTarget = assertThrows(ClassCastException.class,
				() -> ((KernelTypeMismatchTest) (Object) "a mod's value").hashCode());
		assertEquals("java.lang.String", KernelTypeMismatch.subjectOf(kernelTarget.getMessage()));
		assertNull(KernelTypeMismatch.subject(modThrew(kernelTarget)), "a kernel type as the target is not the kernel's");
	}

	/** Thrown in the kernel's own code, a contract error is the kernel's whatever its subject; any other exception is not. */
	@Test
	void theThrowingFrameCountsForAContractErrorOnly() {
		ClassCastException inKernel = new ClassCastException("class com.example.Thing cannot be cast to class java.lang.Runnable");
		inKernel.setStackTrace(new StackTraceElement[] { new StackTraceElement("java.lang.Class", "cast", "Class.java", 1),
				new StackTraceElement("net.forbric.kernel.interop.Bridge", "call", "Bridge.java", 9) });
		assertEquals("net.forbric.kernel.interop.Bridge", KernelTypeMismatch.subject(inKernel));
		NullPointerException npe = new NullPointerException("x");
		npe.setStackTrace(inKernel.getStackTrace());
		assertNull(KernelTypeMismatch.subject(npe));
	}

	@Test
	void evidenceKeepsTheUnwrappedCauseAndSaysKernelTypeOnlyWhenItIs() {
		List<String> kernel = KernelTypeMismatch.evidence(new InvocationTargetException(modThrew(new ClassCastException("class "
				+ KERNEL + " cannot be cast to class net.neoforged.fml.loading.moddiscovery.ModFileInfo"))));
		assertEquals(List.of("cause=java.lang.ClassCastException: class " + KERNEL
				+ " cannot be cast to class net.neoforged.fml.loading.moddiscovery.ModFileInfo", KernelTypeMismatch.KERNEL_TYPE,
				KernelTypeMismatch.SUBJECT + KERNEL), kernel);
		assertEquals(KERNEL, KernelTypeMismatch.subjectIn(kernel));
		List<String> own = KernelTypeMismatch.evidence(modThrew(new IllegalStateException("the mod's own")));
		assertEquals(List.of("cause=java.lang.IllegalStateException: the mod's own"), own);
	}

	@Test
	void aCrashReportLineNamesTheSubject() {
		assertEquals(KERNEL, KernelTypeMismatch.subjectInText("\t- Better ModList (better_modlist) has failed to load correctly\n"
				+ "\t  java.lang.ClassCastException: class " + KERNEL + " cannot be cast to class "
				+ "net.neoforged.fml.loading.moddiscovery.ModFileInfo (" + KERNEL + " and … are in unnamed module)\n"));
		assertNull(KernelTypeMismatch.subjectInText("java.lang.NullPointerException: " + KERNEL + " was null\n"));
		assertTrue(KernelTypeMismatch.subjectInText("Caused by: java.lang.AbstractMethodError: Receiver class " + KERNEL
				+ " does not define or inherit an implementation").equals(KERNEL));
	}

	private static <T extends Throwable> T modThrew(T thrown) {
		thrown.setStackTrace(new StackTraceElement[] { new StackTraceElement("com.example.Mod", "<init>", "Mod.java", 1) });
		return thrown;
	}
}
