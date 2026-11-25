/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.runtime;

/**
 * Which of the chained wraps of one neighbour-change registry question asks vanilla's {@code LiquidBlock.shouldSpreadLiquid}
 * again: the outermost, alone.
 *
 * <p>On NeoForge 26.2.0.93 a liquid block's {@code neighborChanged} asks NeoForge's {@code FluidInteractionRegistry.canInteract}
 * where vanilla asks {@code shouldSpreadLiquid}. {@code MixinFluidReactionAdapter} gives every Fabric mixin that binds the
 * method a {@code @WrapOperation} of that question which asks the method itself first (its replay); the wraps chain on the
 * one call, each handing the next the same level and position objects. The outermost asks, and marks the position object
 * it let through while the registry question runs ({@link #replaying}); a wrap called with that same object
 * ({@link #replayed}) hands the question on unasked, so the method — and every handler in it — runs once per neighbour
 * change. By identity: a neighbour change the registry's own interaction sets off hands its wraps a new position object,
 * and is asked again. Typed {@code Object}, so the class reads no game type.
 */
public final class KernelFluidReplay {
	private static final ThreadLocal<Object> ASKED = new ThreadLocal<>();

	private KernelFluidReplay() {
	}

	/** Whether an outer wrap of this registry question already asked vanilla's method for {@code pos}. */
	public static boolean replayed(Object pos) {
		return pos != null && ASKED.get() == pos;
	}

	/** Marks {@code pos} asked while the registry question runs; returns what was marked before, for {@link #replayDone}. */
	public static Object replaying(Object pos) {
		Object outer = ASKED.get();
		ASKED.set(pos);
		return outer;
	}

	/** Puts back what {@link #replaying} found, when the registry question returns or throws. */
	public static void replayDone(Object outer) {
		if (outer == null) ASKED.remove();
		else ASKED.set(outer);
	}
}
