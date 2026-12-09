/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.runtime;

import net.forbric.kernel.transform.NativeDropXpInjector;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.event.level.BlockDropsEvent;

/**
 * What NeoForge's {@code CommonHooks.handleBlockDrops} asks about a broken block, where the kernel rewrote it
 * ({@link NativeDropXpInjector}): the {@code dropXp} the block's own {@code spawnAfterBreak} is handed, and whether the drops
 * event keeps the experience it starts from. Both are the block class's verdict, read once per class.
 */
public final class KernelDropExperience {
	private KernelDropExperience() {
	}

	/** In place of the hook's constant false: true where the block's own override takes dropXp from a game that hands it true. */
	public static boolean dropXp(Object state) {
		return NativeDropXpInjector.verdict(((BlockState) state).getBlock().getClass()).dropXp();
	}

	/**
	 * Right after the drops event is constructed, before any listener: it starts from no experience where the block's own
	 * override stands for its game's experience, which natively never drops beside it.
	 */
	public static void startingExperience(Object event) {
		BlockDropsEvent drops = (BlockDropsEvent) event;
		if (!NativeDropXpInjector.verdict(drops.getState().getBlock().getClass()).keepsStart()) drops.setDroppedExperience(0);
	}
}
