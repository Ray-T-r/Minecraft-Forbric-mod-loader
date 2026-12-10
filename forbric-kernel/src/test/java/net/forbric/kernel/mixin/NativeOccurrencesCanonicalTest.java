package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.tree.AnnotationNode;

/**
 * {@code NativeOccurrences.canonical} decides whether an injector is still "exactly as written": MixinAtShape
 * unwraps the one-element {@code at}/{@code slice} arrays of Mixin 0.17.4 before it runs, the jar's bytes keep them.
 */
class NativeOccurrencesCanonicalTest {
	private static AnnotationNode at(String target) {
		AnnotationNode at = new AnnotationNode(MixinAtShape.AT_DESC);
		at.values = new ArrayList<>(List.of("value", "INVOKE", "target", target));
		return at;
	}

	@Test void aOneElementArrayIsItsElement() {
		AnnotationNode point = at("La/B;m()V");
		assertEquals(NativeOccurrences.canonical(point), NativeOccurrences.canonical(new ArrayList<>(List.of(point))));
	}

	@Test void aTwoElementArrayIsNeitherFoldedNorEqualToOneElement() {
		AnnotationNode first = at("La/B;m()V"), second = at("La/B;n()V");
		String two = NativeOccurrences.canonical(new ArrayList<>(List.of(first, second)));
		assertNotEquals(NativeOccurrences.canonical(first), two);
		assertNotEquals(NativeOccurrences.canonical(new ArrayList<>(List.of(first))), two);
		assertEquals("[" + NativeOccurrences.canonical(first) + "," + NativeOccurrences.canonical(second) + ",]", two);
	}

	@Test void differentPointsStayDifferent() {
		assertNotEquals(NativeOccurrences.canonical(at("La/B;m()V")), NativeOccurrences.canonical(new ArrayList<>(List.of(at("La/B;n()V")))));
	}

	@Test void aListOfNonAnnotationsIsNotFolded() {
		assertEquals("[x,]", NativeOccurrences.canonical(new ArrayList<>(List.of("x"))));
	}
}
