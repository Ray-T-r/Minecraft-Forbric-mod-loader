/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.runtime;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

/**
 * The {@code Operation} a wrapped {@code @WrapOperation} handler is handed when the surviving carrier reordered or widened
 * its call (MixinWrapOperationShim).
 *
 * <p>The handler calls it with the arguments it was written for, in its own order; this puts each where the current call
 * takes it, fills the current call's other arguments with the values the call site had, and calls the real operation.
 * So what the handler changes is changed, and a call it skips is skipped.
 */
public final class KernelWrapOperations {
	private KernelWrapOperations() {
	}
	/**
	 * The original callback has already made its pure native boolean query; preserve that value exactly. A value an
	 * outer callback frame is handed while inner frames are still open is their answer, computed when the handler asks.
	 */
	@SuppressWarnings("unchecked")
	public static <R> Operation<R> constant(R value) {
		return args -> (R) net.forbric.kernel.interop.CallbackFrames.Deferred.resolve(value);
	}
	public static <R> Operation<R> supplied(java.util.function.Supplier<R> nativeQuery) { return args -> nativeQuery.get(); }

	/**
	 * The original a guest's {@code @WrapMethod} gate is handed where MixinSplitBodyEdges made it the start of the pieces a
	 * carrier split the method into: calling it notes, in {@code proceeded[0]}, that the gate lets the method run, and does
	 * nothing else — the method's work is the pieces', which run after the gate returns unless it did not call this.
	 */
	public static <R> Operation<R> proceeds(boolean[] proceeded) {
		return args -> {
			proceeded[0] = true;
			return null;
		};
	}

	/**
	 * The original of a wrapped receiver-only call ({@code state.getSoundType()}, {@code hud.nextContextualInfoState()}),
	 * run on the receiver the handler passes: {@code original} is the next callback frame inward or the native call.
	 */
	@SuppressWarnings("unchecked")
	public static <R> Operation<R> applied(java.util.function.Function<Object, ?> original) {
		return args -> (R) original.apply(args[0]);
	}

	/**
	 * The original of a wrapped call the kernel moved into a frame ({@code entity.playSound(sound, volume, pitch)}), run on
	 * the arguments the handler passes, receiver first: {@code original} is the next callback frame inward or the native call.
	 */
	@SuppressWarnings("unchecked")
	public static <R> Operation<R> called(java.util.function.Function<Object[], ?> original) {
		return args -> (R) original.apply(args);
	}

	/**
	 * @param original the current call's operation
	 * @param receiver whether the first argument is the call's receiver (an instance call)
	 * @param map      for each argument the handler passes, its position in the current call, comma-separated
	 * @param extras   the current call's arguments in its own order; only the positions no handler argument maps to are read
	 */
	public static <R> Operation<R> reordered(Operation<R> original, boolean receiver, String map, Object[] extras) {
		String[] parts = map.isEmpty() ? new String[0] : map.split(",");
		int[] positions = new int[parts.length];
		for (int i = 0; i < parts.length; i++) positions[i] = Integer.parseInt(parts[i]);
		int offset = receiver ? 1 : 0;
		return args -> {
			Object[] full = new Object[offset + extras.length];
			if (receiver) full[0] = args[0];
			System.arraycopy(extras, 0, full, offset, extras.length);
			for (int i = 0; i < positions.length; i++) full[offset + positions[i]] = args[offset + i];
			return original.call(full);
		};
	}
}
