/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.forbric.kernel.ExpectCaught;
import net.forbric.kernel.GateLogContract;
import net.forbric.kernel.transform.InjectorExecution;

/**
 * Why {@code fabric:load_conditions} went unjudged is said as it is. With no fabric-api resource-condition API installed
 * there is nothing to say a warning about: native Fabric without fabric-api does not judge the key either, native
 * NeoForge never reads it, and an element that also carries {@code neoforge:conditions} is still judged by NeoForge's own
 * decoder. With the API installed but unreadable, the report is that it could not be read -- not that it is missing.
 */
@org.junit.jupiter.api.parallel.ResourceLock("system-properties")
class KernelFabricConditionsAbsenceTest {
	private static final String BOTH = "{\"fabric:load_conditions\":{\"condition\":\"fabric:not\"},"
			+ "\"neoforge:conditions\":[{\"type\":\"neoforge:true\"}],\"value\":1}";

	@Test void anAbsentFabricApiIsNotAWarning() throws Exception {
		try (URLClassLoader game = KernelConditionKillSwitchesTest.gameSideLoader()) {
			String out = decodeTwice(game, false);
			assertEquals(0, lines(out, "[Forbric/WARN]"), out);
			assertTrue(lines(out, "fabric:load_conditions") <= 1, "at most one line says so: " + out);
		}
	}

	/** The test seam's "no evaluator" is the same absence. */
	@Test void anAbsentEvaluatorBoundForTestIsNotAWarning() throws Exception {
		try (URLClassLoader game = KernelConditionKillSwitchesTest.gameSideLoader()) {
			String out = decodeTwice(game, true);
			assertEquals(0, lines(out, "[Forbric/WARN]"), out);
		}
	}

	@ExpectCaught("could not be read")
	@Test void anInstalledButUnreadableApiIsReportedAsSuch(@TempDir Path work) throws Exception {
		try (URLClassLoader game = KernelConditionKillSwitchesTest.gameSideLoader()) {
			List<Path> dependencies = new ArrayList<>();
			for (URL url : game.getURLs()) dependencies.add(Path.of(url.toURI()));
			// The interface is there, without the codec every build of the API declares.
			Map<String, byte[]> compiled = InjectorExecution.compile(work, Map.of(
					"net.fabricmc.fabric.api.resource.conditions.v1.ResourceCondition", """
							package net.fabricmc.fabric.api.resource.conditions.v1;

							import net.minecraft.resources.RegistryOps;

							public interface ResourceCondition {
								boolean test(RegistryOps.RegistryInfoLookup lookup);
							}
							"""), dependencies);
			Path classes = Files.createDirectories(work.resolve("api"));
			for (var entry : compiled.entrySet()) {
				Path file = classes.resolve(entry.getKey() + ".class");
				Files.createDirectories(file.getParent());
				Files.write(file, entry.getValue());
			}
			List<URL> urls = new ArrayList<>(List.of(classes.toUri().toURL()));
			urls.addAll(List.of(game.getURLs()));
			try (URLClassLoader withApi = new URLClassLoader(urls.toArray(new URL[0]), KernelFabricConditionsAbsenceTest.class.getClassLoader())) {
				String out = decodeTwice(withApi, false);
				assertTrue(out.contains("could not be read"), out);
				assertFalse(out.contains("is not installed"), "the API is installed: " + out);
			}
		}
	}

	/**
	 * Decodes an element carrying both dialects twice through the real wrap of a strict decoder standing for NeoForge's,
	 * in {@code cl}'s copy of the game side, and returns what was printed. The element goes to that decoder both times.
	 */
	private static String decodeTwice(ClassLoader cl, boolean bindAbsent) throws Exception {
		Class<?> helper = Class.forName("net.forbric.kernel.runtime.KernelFabricConditions", true, cl);
		if (bindAbsent) {
			Method bind = helper.getDeclaredMethod("bindForTest", MethodHandle.class);
			bind.setAccessible(true);
			bind.invoke(null, (Object) null);
		}
		Class<?> codecClass = Class.forName("com.mojang.serialization.Codec", true, cl);
		Class<?> dataResult = Class.forName("com.mojang.serialization.DataResult", true, cl);
		Class<?> ops = Class.forName("com.mojang.serialization.DynamicOps", true, cl);
		Object json = Class.forName("com.mojang.serialization.JsonOps", true, cl).getField("INSTANCE").get(null);
		Object input = Class.forName("com.google.gson.JsonParser", true, cl).getMethod("parseString", String.class).invoke(null, BOTH);
		AtomicInteger strictCalls = new AtomicInteger();
		Method error = dataResult.getMethod("error", java.util.function.Supplier.class);
		Object strict = Proxy.newProxyInstance(cl, new Class<?>[] {codecClass}, (proxy, method, args) -> {
			if ("decode".equals(method.getName())) {
				strictCalls.incrementAndGet();
				return error.invoke(null, (java.util.function.Supplier<String>) () -> "strict");
			}
			if ("toString".equals(method.getName())) return "strict";
			throw new UnsupportedOperationException(method.getName());
		});
		Object wrapped = helper.getMethod("alsoAskFabric", codecClass).invoke(null, strict);
		Method decode = codecClass.getMethod("decode", ops, Object.class);
		String[] out = new String[1];
		GateLogContract.capture(() -> { decode.invoke(wrapped, json, input); decode.invoke(wrapped, json, input); return null; }, out);
		assertEquals(2, strictCalls.get(), "premise: NeoForge's decoder judged the element both times: " + out[0]);
		return out[0];
	}

	private static int lines(String text, String marker) {
		return (int) text.lines().filter(line -> line.contains(marker)).count();
	}
}
