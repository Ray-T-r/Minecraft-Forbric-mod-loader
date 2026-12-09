/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.transformer.throwables.ReEntrantTransformerError;

/**
 * Mixin releases its re-entrance guard only for an exception: an {@code Error} that leaves its select/prepare phase
 * leaves the guard held, and from then on every class with mixins pending gets Mixin's own
 * {@code ReEntrantTransformerError}, which names nothing that happened. Whatever catch swallowed the first error, the
 * later one has to carry it.
 */
class MixinWeaveFailuresTest {
	private static final byte[] BYTES = {1, 2, 3};

	@Test void theFirstErrorThatLeftTheWeaverIsTheCauseOfEveryLaterReEntrance() {
		MixinWeaveFailures failures = new MixinWeaveFailures();
		StackOverflowError first = new StackOverflowError();
		assertSame(first, assertThrows(StackOverflowError.class,
				() -> failures.weave("org.sample.First", BYTES, (name, bytes) -> { throw first; })),
				"the first error leaves as it is: whoever catches it reports it");
		Error later = assertThrows(Error.class, () -> failures.weave("org.sample.Second", BYTES,
				(name, bytes) -> { throw new ReEntrantTransformerError("Re-entrance error."); }));
		assertTrue(causes(later).contains(first), "the re-entrance names the error that left the guard held: " + causes(later));
		assertTrue(later.getMessage().contains("org.sample.First"), later.getMessage());
		assertTrue(later instanceof ReEntrantTransformerError, "still Mixin's own type, for whatever catches that: " + later);
	}

	@Test void aLinkageErrorLeavesTheGuardHeldToo() {
		MixinWeaveFailures failures = new MixinWeaveFailures();
		NoClassDefFoundError first = new NoClassDefFoundError("org/sample/Plugin");
		assertSame(first, assertThrows(NoClassDefFoundError.class,
				() -> failures.weave("org.sample.First", BYTES, (name, bytes) -> { throw first; })));
		Error later = assertThrows(Error.class, () -> failures.weave("org.sample.Second", BYTES,
				(name, bytes) -> { throw new ReEntrantTransformerError("Re-entrance error."); }));
		assertTrue(causes(later).contains(first), causes(later).toString());
	}

	/** An exception does not leave the guard held (Mixin pops it), so it is no explanation of a later re-entrance. */
	@Test void anExceptionIsNotTheCauseOfALaterReEntrance() {
		MixinWeaveFailures failures = new MixinWeaveFailures();
		assertThrows(IllegalStateException.class,
				() -> failures.weave("org.sample.First", BYTES, (name, bytes) -> { throw new IllegalStateException("no"); }));
		ReEntrantTransformerError own = new ReEntrantTransformerError("Re-entrance error.");
		assertSame(own, assertThrows(ReEntrantTransformerError.class,
				() -> failures.weave("org.sample.Second", BYTES, (name, bytes) -> { throw own; })));
	}

	/** With nothing before it, Mixin's own error is the whole story. */
	@Test void aReEntranceWithNothingBeforeItIsMixinsOwn() {
		MixinWeaveFailures failures = new MixinWeaveFailures();
		ReEntrantTransformerError own = new ReEntrantTransformerError("Re-entrance error.");
		Error thrown = assertThrows(ReEntrantTransformerError.class,
				() -> failures.weave("org.sample.Only", BYTES, (name, bytes) -> { throw own; }));
		assertSame(own, thrown);
		assertNull(thrown.getCause());
	}

	/**
	 * A class Mixin is asked to weave while another weave is open on the thread is a real re-entrance, whatever came
	 * before: Mixin's error is left as it is, at both levels.
	 */
	@Test void aReEntranceInsideAnOpenWeaveIsMixinsOwn() {
		MixinWeaveFailures failures = new MixinWeaveFailures();
		assertThrows(StackOverflowError.class,
				() -> failures.weave("org.sample.First", BYTES, (name, bytes) -> { throw new StackOverflowError(); }));
		ReEntrantTransformerError inner = new ReEntrantTransformerError("Re-entrance error.");
		Error thrown = assertThrows(Error.class, () -> failures.weave("org.sample.Outer", BYTES,
				(outer, bytes) -> failures.weave("org.sample.Inner", bytes, (name, input) -> { throw inner; })));
		assertSame(inner, thrown);
	}

	/**
	 * An Error thrown after Mixin already popped its guard (apply phase) lets weaving continue; if a later select/prepare
	 * Error actually leaves the guard held, the subsequent re-entrance must name that later error, not the earlier one.
	 */
	@Test void whenAnEarlierErrorDidNotLockTheWeaverTheLatestNonReEntranceErrorIsTheCause() {
		MixinWeaveFailures failures = new MixinWeaveFailures();
		AssertionError earlier = new AssertionError("apply-phase error");
		assertSame(earlier, assertThrows(AssertionError.class,
				() -> failures.weave("org.sample.First", BYTES, (name, bytes) -> { throw earlier; })));
		assertArrayEquals(BYTES, failures.weave("org.sample.StillAlive", BYTES, (name, bytes) -> bytes));
		StackOverflowError locking = new StackOverflowError();
		assertSame(locking, assertThrows(StackOverflowError.class,
				() -> failures.weave("org.sample.Third", BYTES, (name, bytes) -> { throw locking; })));
		Error later = assertThrows(ReEntrantTransformerError.class, () -> failures.weave("org.sample.Fourth", BYTES,
				(name, bytes) -> { throw new ReEntrantTransformerError("Re-entrance error."); }));
		assertTrue(causes(later).contains(locking), "the re-entrance names the latest prior error: " + causes(later));
		assertTrue(later.getMessage().contains("org.sample.Third"), later.getMessage());
	}

	@Test void aWeaveThatSucceedsIsHandedBackAsItIs() {
		MixinWeaveFailures failures = new MixinWeaveFailures();
		byte[] woven = {9};
		assertArrayEquals(woven, failures.weave("org.sample.Fine", BYTES, (name, bytes) -> woven));
	}

	private static List<Throwable> causes(Throwable thrown) {
		List<Throwable> out = new ArrayList<>();
		for (Throwable t = thrown; t != null && out.size() < 16; t = t.getCause()) out.add(t);
		return out;
	}
}
