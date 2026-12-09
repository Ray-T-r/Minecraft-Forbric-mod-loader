/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.runtime;

import java.util.Objects;

/**
 * Which of the chained wraps of one neighbour-change registry question asks vanilla's {@code LiquidBlock.shouldSpreadLiquid}
 * again: the outermost, alone.
 *
 * <p>On NeoForge 26.2.0.93 a liquid block's {@code neighborChanged} asks NeoForge's {@code FluidInteractionRegistry.canInteract}
 * where vanilla asks {@code shouldSpreadLiquid}. {@code MixinFluidReactionAdapter} gives every Fabric mixin that binds the
 * method a {@code @WrapOperation} of that question which asks the method itself first (its replay); the wraps chain on the
 * one call, each handing the next the level and position. The outermost asks, and marks the {@code (level, pos)} pair it
 * let through while the registry question runs ({@link #replaying}); an inner wrap called for the same level and an equal
 * position ({@link #replayed}) hands the question on unasked — even if another mod's {@code @WrapOperation} in between
 * passed a fresh copy such as {@code pos.immutable()} — so the method and every handler in it run once per neighbour
 * change. A nested neighbour change the registry's own interaction sets off on a neighbouring cell hands its wraps a
 * different position, and is asked again. Typed {@code Object}, so the class reads no game type.
 */
public final class KernelFluidReplay {
	private static final ThreadLocal<Object[]> ASKED = new ThreadLocal<>();

	private KernelFluidReplay() {
	}

	/** Whether an outer wrap of this registry question already asked vanilla's method for {@code (level, pos)}. */
	public static boolean replayed(Object level, Object pos) {
		Object[] current = ASKED.get();
		return current != null && current[0] == level && Objects.equals(current[1], pos);
	}

	/** Marks {@code (level, pos)} asked while the registry question runs; returns what was marked before, for {@link #replayDone}. */
	public static Object replaying(Object level, Object pos) {
		Object[] outer = ASKED.get();
		ASKED.set(new Object[] { level, pos });
		return outer;
	}

	/** Puts back what {@link #replaying} found, when the registry question returns or throws. */
	public static void replayDone(Object outer) {
		if (outer == null) ASKED.remove();
		else ASKED.set((Object[]) outer);
	}
}
