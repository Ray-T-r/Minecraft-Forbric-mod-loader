package net.forbric.kernel.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.tools.ToolProvider;

import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs the compiled bridge with small API stand-ins; no graphics device is required. */
class KernelForgePipRenderersTest {
	@TempDir Path temporary;

	@Test
	void mixedConstructorListRetainsSingletonIdentityAndNativeRegistrationsWithoutMutatingInput() throws Exception {
		Path runtime = Path.of("build/classes/java/runtime");
		TestFixtures.require(Fixture.GAME_SIDE, Files.isRegularFile(runtime.resolve("net/forbric/kernel/runtime/KernelForgePipRenderers.class")),
				"runtime bridge not compiled");
		Map<String, String> sources = Map.of(
				"net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState", "public interface PictureInPictureRenderState {}",
				"net.minecraft.client.gui.render.pip.PictureInPictureRenderer", """
						public class PictureInPictureRenderer {
						 public int closes;
						 public Class getRenderStateClass() { return getClass(); }
						 public void close() { closes++; }
						}
						""",
				"net.neoforged.neoforge.client.gui.PictureInPictureRendererRegistration", "public class PictureInPictureRendererRegistration {}",
				"com.google.common.collect.ImmutableMap", """
						public class ImmutableMap extends java.util.LinkedHashMap {
						 public static Builder builder() { return new Builder(); }
						 public static class Builder {
						  private final ImmutableMap values = new ImmutableMap();
						  public Builder put(Object key, Object value) {
						   if (values.putIfAbsent(key, value) != null) throw new IllegalArgumentException("Multiple entries with same key: " + key);
						   return this;
						  }
						  public ImmutableMap buildOrThrow() { return values; }
						 }
						}
						""",
				"net.forbric.kernel.util.ForbricLog", """
						public class ForbricLog {
						 public static void info(String text, Object... args) {}
						 public static void warn(String text, Object... args) {}
						 public static void warn(String text, Throwable failure) { throw new AssertionError(text, failure); }
						 public static void debug(String text) {}
						}
						""",
				"net.forbric.kernel.util.Reflect", "public class Reflect { public static Throwable unwrap(Throwable t) { return t; } }",
				"net.forbric.kernel.util.Caught", """
						public class Caught {
						 public static void warn(Throwable failure, String text, Object... args) { throw new AssertionError(text, failure); }
						 public static void expected(Throwable failure) {}
						}
						""");
		List<String> args = new ArrayList<>(List.of("-d", temporary.toString()));
		for (var entry : sources.entrySet()) {
			Path source = temporary.resolve(entry.getKey().replace('.', '/') + ".java");
			Files.createDirectories(source.getParent());
			Files.writeString(source, "package " + entry.getKey().substring(0, entry.getKey().lastIndexOf('.'))
					+ ";\n" + entry.getValue());
			args.add(source.toString());
		}
		assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
		try (var loader = new URLClassLoader(new URL[] {temporary.toUri().toURL(), runtime.toUri().toURL()},
				ClassLoader.getPlatformClassLoader())) {
			Class<?> bridge = loader.loadClass("net.forbric.kernel.runtime.KernelForgePipRenderers");
			Object renderer = loader.loadClass("net.minecraft.client.gui.render.pip.PictureInPictureRenderer").getConstructor().newInstance();
			Object registration = loader.loadClass("net.neoforged.neoforge.client.gui.PictureInPictureRendererRegistration").getConstructor().newInstance();
			Class<?> immutableMap = loader.loadClass("com.google.common.collect.ImmutableMap");
			for (List<?> input : List.of(List.of(), List.of(renderer), List.of(registration), List.of(registration, renderer))) {
				List<?> pools = (List<?>) bridge.getMethod("poolRegistrations", List.class).invoke(null, input);
				// As GuiRenderer.<init> calls it: on the builder it made, which it then builds itself.
				Object builder = immutableMap.getMethod("builder").invoke(null);
				bridge.getMethod("putRenderers", Object.class, List.class).invoke(null, builder, input);
				Map<?, ?> plain = (Map<?, ?>) builder.getClass().getMethod("buildOrThrow").invoke(builder);
				assertEquals(input.contains(registration) ? List.of(registration) : List.of(), pools);
				assertEquals(input.contains(renderer) ? 1 : 0, plain.size(), "only the constructor list's renderers go in");
				if (input.contains(renderer)) assertSame(renderer, plain.get(renderer.getClass()));
				assertEquals(0, renderer.getClass().getField("closes").getInt(renderer));
			}
			// Aliases in a mutable guest map must not close the same singleton twice.
			bridge.getMethod("close", Map.class).invoke(null, Map.of("first", renderer, "alias", renderer));
			assertEquals(1, renderer.getClass().getField("closes").getInt(renderer));
			var failure = assertThrows(java.lang.reflect.InvocationTargetException.class,
					() -> bridge.getMethod("poolRegistrations", List.class).invoke(null, List.of("invalid")));
			assertInstanceOf(IllegalArgumentException.class, failure.getCause());
		}
	}
}
