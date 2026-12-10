package net.forbric.kernel.mixin.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;

/**
 * {@code MixinAtShape}, woven by the real pipeline: a Fabric mod's {@code @Redirect} compiled against Mixin 0.17.4,
 * whose {@code at()} and {@code slice()} are arrays, so its class file carries {@code at=[@At(...)]}
 * (architectury-fabric's MixinNaturalSpawner shape) and {@code slice=[@Slice(...)]}.
 *
 * <p>With the stage on, a one-element array is unwrapped to the single value older Mixins declare before the kernel's
 * analyses read it. With {@code -Dforbric.mixinAtShape=off} the shape stays as compiled and still weaves: Mixin
 * 0.17.4 reads arrays and MixinExtras 0.5.5 fixed the cast ({@code FactoryRedirectWrapperMixinTransformer} used to
 * cast the list to {@code AnnotationNode} and take the target class down with a {@code MixinTransformerError}, as it
 * did on 0.5.4 at {@code EntityTypes.<clinit>}). The control is therefore the unwrap itself — the stage's own log
 * line — not a crash. A two-element {@code at} is left alone by the stage and woven natively.
 */
class MixinAtShapeWeaveTest {
	private static final Path SOURCES = Path.of("src/test/resources/weave/atshape");
	private static final String CONFIG = "atshape.mixins.json";
	private static final String TARGET = "fixture/atshape/Spawner";
	private static final String MIXIN = "fixture/atshape/mixin/SpawnerMixin";
	private static final String UNWRAPPED_AT = "[Forbric/Mixin] fixture.atshape.mixin.SpawnerMixin: @Redirect.at was "
			+ "compiled as a one-element array";
	private static final String UNWRAPPED_SLICE = "[Forbric/Mixin] fixture.atshape.mixin.SpawnerMixin: @Redirect.slice was "
			+ "compiled as a one-element array";
	private static final String CAST = "java.lang.ClassCastException: class java.util.ArrayList cannot be cast to "
			+ "class org.objectweb.asm.tree.AnnotationNode";

	@TempDir static Path work;
	private static Path fixture;
	private static WeaveHarness.Result shaped;
	private static WeaveHarness.Result off;
	private static WeaveHarness.Result shapedPair;
	private static WeaveHarness.Result offPair;
	private static WeaveHarness.Result shapedSliced;
	private static WeaveHarness.Result offSliced;

	@BeforeAll static void weaveWithAndWithoutTheStage() throws Exception {
		fixture = WeaveHarness.fixture(work, "atshape", List.of(
				SOURCES.resolve("fixture/atshape/Spawner.java"),
				SOURCES.resolve("fixture/atshape/mixin/SpawnerMixin.java")),
				Map.of(CONFIG, SOURCES.resolve(CONFIG)));
		dropCompileTimeAnnotations(fixture);
		shaped = run("shaped", "on", "spawn");
		off = run("shape-off", "off", "spawn");
		shapedPair = run("shaped-pair", "on", "pair");
		offPair = run("shape-off-pair", "off", "pair");
		shapedSliced = run("shaped-sliced", "on", "sliced");
		offSliced = run("shape-off-sliced", "off", "sliced");
	}

	private static List<?> arrayOf(String method, String key) throws Exception {
		try (JarFile jar = new JarFile(fixture.toFile())) {
			assertNull(jar.getEntry("org/spongepowered/asm/mixin/injection/Redirect.class"),
					"a compile-time annotation leaked into the mod jar");
			ClassNode mixin = new ClassNode();
			try (InputStream in = jar.getInputStream(jar.getEntry(MIXIN + ".class"))) {
				new ClassReader(in).accept(mixin, 0);
			}
			List<Object> redirect = mixin.methods.stream().filter(m -> m.name.equals(method)).findFirst()
					.orElseThrow().visibleAnnotations.get(0).values;
			Object value = redirect.get(redirect.indexOf(key) + 1);
			assertTrue(value instanceof List<?>, method + "." + key + " was compiled against Mixin 0.17.4's array shape: " + value);
			return (List<?>) value;
		}
	}

	/** Without this the test proves nothing: the jar must hold 0.17.4's array shapes, and only the mod's classes. */
	@Test void theFixtureCarriesTheArrayShapes() throws Exception {
		List<?> at = arrayOf("raiseLimit", "at");
		assertTrue(at.size() == 1 && at.get(0) instanceof AnnotationNode, "at=" + at);
		assertEquals(2, arrayOf("both", "at").size());
		List<?> slice = arrayOf("afterMarker", "slice");
		assertTrue(slice.size() == 1 && slice.get(0) instanceof AnnotationNode, "slice=" + slice);
	}

	@Test void theUnwrappedRedirectIsWovenAndRuns() throws Exception {
		assertTrue(shaped.printed(UNWRAPPED_AT), shaped.describe());
		assertTrue(shaped.printed(WeaveHarnessMain.DONE + " limit=64"), shaped.describe());
		assertFalse(shaped.printed("ClassCastException"), shaped.describe());
		assertTrue(WeaveHarness.hasMergedMethod(shaped.defined(TARGET)), shaped.describe());
		WeaveHarness.assertWovenAndVerified(shaped, TARGET, fixture);
		assertEquals(List.of(), losses(shaped), shaped.describe());
	}

	/**
	 * The crash the stage once existed for no longer exists: with it off, the array stays as compiled and Mixin 0.17.4
	 * with MixinExtras 0.5.5 weave it all the same (0.5.4 died here). What differs is only that nothing is unwrapped.
	 */
	@Test void withTheStageOffTheArrayShapeIsWovenNativelyToo() throws Exception {
		assertFalse(off.printed(UNWRAPPED_AT), off.describe());
		assertTrue(off.printed(WeaveHarnessMain.DONE + " limit=64"), off.describe());
		assertFalse(off.printed(CAST), off.describe());
		assertFalse(off.printed(WeaveHarnessMain.THREW), off.describe());
		assertFalse(off.printed("MixinTransformerError"), off.describe());
		assertTrue(WeaveHarness.hasMergedMethod(off.defined(TARGET)), off.describe());
		WeaveHarness.assertWovenAndVerified(off, TARGET, fixture);
		assertEquals(List.of(), losses(off), off.describe());
	}

	/** A one-element {@code slice} array is unwrapped like {@code at}, and the redirect still cuts only after marker(). */
	@Test void aOneElementSliceIsUnwrappedAndStillCutsTheMethod() throws Exception {
		assertTrue(shapedSliced.printed(UNWRAPPED_SLICE), shapedSliced.describe());
		assertTrue(shapedSliced.printedLine(WeaveHarnessMain.DONE + " s=8,64"), shapedSliced.describe());
		assertFalse(offSliced.printed(UNWRAPPED_SLICE), offSliced.describe());
		assertTrue(offSliced.printedLine(WeaveHarnessMain.DONE + " s=8,64"), offSliced.describe());
		WeaveHarness.assertWovenAndVerified(shapedSliced, TARGET, fixture);
		WeaveHarness.assertWovenAndVerified(offSliced, TARGET, fixture);
		assertEquals(List.of(), losses(shapedSliced), shapedSliced.describe());
	}

	/** Two points in one {@code at} are no single-point shape: the stage leaves it, and 0.17.4 + MixinExtras 0.5.5 redirect both. */
	@Test void aTwoElementAtIsLeftAloneAndWovenNatively() throws Exception {
		for (WeaveHarness.Result run : List.of(shapedPair, offPair)) {
			assertTrue(run.printedLine(WeaveHarnessMain.DONE + " pair=7,7"), run.describe());
			assertFalse(run.printed(CAST), run.describe());
			assertFalse(run.printed(WeaveHarnessMain.THREW), run.describe());
			WeaveHarness.assertWovenAndVerified(run, TARGET, fixture);
			assertEquals(List.of(), losses(run), run.describe());
		}
	}

	/** Each run's predicate must fail on the other run, or the control proves nothing. */
	@Test void theControlFlipsEveryShapeAssertion() {
		assertTrue(shapedHolds(shaped) && !shapedHolds(off), "shape predicate does not separate the runs");
		assertTrue(offHolds(off) && !offHolds(shaped), "control predicate does not separate the runs");
		assertTrue(shapedHolds(shapedSliced, UNWRAPPED_SLICE) && !shapedHolds(offSliced, UNWRAPPED_SLICE),
				"slice predicate does not separate the runs");
	}

	private static boolean shapedHolds(WeaveHarness.Result run) {
		return shapedHolds(run, UNWRAPPED_AT) && run.printed(WeaveHarnessMain.DONE + " limit=64");
	}

	private static boolean shapedHolds(WeaveHarness.Result run, String unwrapped) {
		return run.printed(unwrapped) && run.printed(WeaveHarnessMain.DONE) && !run.printed(CAST);
	}

	private static boolean offHolds(WeaveHarness.Result run) {
		return !run.printed(UNWRAPPED_AT) && run.printed(WeaveHarnessMain.DONE + " limit=64") && !run.printed(CAST)
				&& !run.printed(WeaveHarnessMain.THREW);
	}

	private static List<WeaveHarness.Finding> losses(WeaveHarness.Result run) {
		return run.findings().stream().filter(f -> f.id().startsWith("mixin-injector:")
				&& f.modId().equals("atshape") && f.confirmedRequired()).toList();
	}

	private static WeaveHarness.Result run(String label, String shape, String method) throws Exception {
		return WeaveHarness.run(work, label, fixture, CONFIG, "atshape", Ecosystem.FABRIC, EnvType.SERVER,
				"fixture.atshape.Spawner", method, Map.of("forbric.mixinAtShape", shape));
	}

	/** A mod jar does not ship the annotations it was compiled against, so the fixture must not either. */
	private static void dropCompileTimeAnnotations(Path jar) throws IOException {
		Path copy = jar.resolveSibling(jar.getFileName() + ".stripped");
		try (JarFile in = new JarFile(jar.toFile()); JarOutputStream out = new JarOutputStream(Files.newOutputStream(copy))) {
			for (JarEntry entry : Collections.list(in.entries())) {
				if (entry.getName().startsWith("org/")) continue;
				out.putNextEntry(new JarEntry(entry.getName()));
				try (InputStream bytes = in.getInputStream(entry)) {
					bytes.transferTo(out);
				}
				out.closeEntry();
			}
		}
		Files.move(copy, jar, StandardCopyOption.REPLACE_EXISTING);
	}
}
