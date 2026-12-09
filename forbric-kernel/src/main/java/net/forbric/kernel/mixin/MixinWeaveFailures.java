/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

import org.spongepowered.asm.mixin.transformer.throwables.ReEntrantTransformerError;

/**
 * Gives Mixin's re-entrance error the cause it does not know: the error that left its weaver unable to weave.
 *
 * <p>Mixin's processor pushes a re-entrance guard before it selects and prepares the configs a class needs, and pops it
 * in a handler for {@code Exception} only. An {@code Error} out of that phase -- a {@code StackOverflowError} in one of
 * the kernel's class-node adapters, a Mixin prepare error, a plugin class that does not link -- leaves the guard held,
 * and from then on every class with mixins pending gets {@code ReEntrantTransformerError("Re-entrance error.")}: a weave
 * nothing re-entered, failing on an error that names nothing that happened. The first error may have been swallowed by
 * a best-effort catch on its way out, and then the boot's last word is the consequence.
 *
 * <p>So the latest non-re-entrance {@code Error} out of the weaver is remembered, and still leaves as it is (whoever
 * catches it reports it): an error in the apply phase leaves the guard released so weaving can continue, whereas once an
 * error leaves select/prepare with the guard held, every later weave fails immediately with re-entrance and cannot
 * overwrite it. A re-entrance error where no weave is open on this entry point on the thread is thrown again as Mixin's
 * own type with that prior error as its cause and the class it was weaving in its message. A re-entrance error inside an
 * open weave is a real re-entrance and is left alone, at every level it passes. Nothing here changes what is woven or
 * whether a weave fails.
 */
final class MixinWeaveFailures {
	private record Prior(String className, Error error) { }

	/** The weaves open on this thread, and the last error that left an inner one. */
	private static final class Open {
		int depth;
		Error inner;
	}

	private final AtomicReference<Prior> latest = new AtomicReference<>();
	private final ThreadLocal<Open> open = ThreadLocal.withInitial(Open::new);

	byte[] weave(String name, byte[] bytes, BiFunction<String, byte[], byte[]> weaver) {
		Open state = open.get();
		state.depth++;
		try {
			return weaver.apply(name, bytes);
		} catch (ReEntrantTransformerError reEntered) {
			Prior before = latest.get();
			boolean outermost = state.depth == 1, fromInside = reEntered == state.inner;
			if (outermost && !fromInside && before != null && before.error() != reEntered) throw explained(name, before, reEntered);
			latest.compareAndSet(null, new Prior(name, reEntered));
			if (!outermost) state.inner = reEntered;
			throw reEntered;
		} catch (Error failed) {
			latest.set(new Prior(name, failed));
			if (state.depth > 1) state.inner = failed;
			throw failed;
		} finally {
			if (--state.depth == 0) state.inner = null;
		}
	}

	private static ReEntrantTransformerError explained(String name, Prior before, ReEntrantTransformerError reEntered) {
		ReEntrantTransformerError explained = new ReEntrantTransformerError("Mixin cannot weave " + name + ", nor any other class "
				+ "with mixins pending, after " + before.error() + " left its weaver while weaving " + before.className()
				+ " (the latest prior error out of Mixin's weaver): Mixin releases its re-entrance guard only for an exception, "
				+ "so an error that leaves select/prepare leaves the guard held, which likely refused this weave rather than a "
				+ "true re-entrance. That error is the cause below", before.error());
		explained.addSuppressed(reEntered);
		return explained;
	}
}
