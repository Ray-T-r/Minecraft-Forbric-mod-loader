/*
 * Copyright 2026 The Forbric Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.forbric.kernel.runtime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.common.collect.ImmutableMap;

import net.forbric.kernel.util.ForbricLog;
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;
import net.neoforged.neoforge.client.gui.PictureInPictureRendererRegistration;

/**
 * Fills {@code GuiRenderer.pictureInPictureRenderers} — vanilla's plain map, which nothing in NeoForge's game writes.
 *
 * <p>{@code GuiRenderer} carries two versions of picture-in-picture: NeoForge's pooled
 * {@code pictureInPictureRendererPools}, which its constructor fills, and vanilla's plain
 * {@code Class -> PictureInPictureRenderer} map, the twin VanillaMemberTwinInjector adds back, which NeoForge's
 * constructor does not assign at all — the field is declared, read in one place, and written nowhere. {@link net.forbric.kernel.transform
 * .ForbricMergedBaseCompatTransformer}'s repair already routes NeoForge's "no pool for this state class" miss into
 * that map; this is what puts something in it.
 *
 * <p>What goes in is what the constructor's own list carries besides NeoForge's registrations: the renderer
 * instances guest mixins add there (Physics Mod, fabric-rendering, Xaero, malilib), which are vanilla's plain-map
 * renderers and must never be owned by a NeoForge pool. (On the merged base of Forbric 0.3.x and earlier the map was
 * MinecraftForge's half of the class, filled the same way; the class kept its name, Stage 6 renames.)
 *
 * <p>An empty map is still the right answer when no mod supplies one, and it is a better answer than the null
 * the field held: the repair's fallback reads it without a null check, so the first frame that reached a state
 * class with no pool would have thrown inside the game's own render loop.
 */
public final class KernelForgePipRenderers {
	private KernelForgePipRenderers() {
	}

	/**
	 * Vanilla mixins (including Physics Mod) append renderer instances to the constructor's List.
	 * NeoForge uses the same erased descriptor for a list of registrations. Preserve that list for the
	 * plain map, but only pass registrations to createPools; a pool must never own a mod's singleton.
	 */
	public static List<PictureInPictureRendererRegistration<?>> poolRegistrations(List<?> mixed) {
		List<PictureInPictureRendererRegistration<?>> registrations = new ArrayList<>();
		for (Object value : mixed) {
			if (value instanceof PictureInPictureRendererRegistration<?> registration) registrations.add(registration);
			else if (!(value instanceof PictureInPictureRenderer<?>)) {
				throw new IllegalArgumentException("Unknown picture-in-picture registration: " + value);
			}
		}
		return registrations;
	}

	/**
	 * Vanilla's loop in {@code GuiRenderer.<init>}: puts the constructor list's renderer instances into the builder the
	 * constructor makes where vanilla makes it (which guest injectors may have replaced, wrapped or already filled), in
	 * the order the list holds them, keyed by their render-state class. NeoForge's registrations in the same list are
	 * left to {@link #poolRegistrations(List)}.
	 *
	 * <p>The constructor then builds the map itself with vanilla's {@code buildOrThrow()}, on vanilla's builder local, so
	 * an injector at that last call (and a local capture there) finds what it finds on vanilla; a state class put twice
	 * throws there exactly as it does on vanilla. {@code builder} is typed {@code Object} so that this entry point, which
	 * the game's own constructor calls, can be listed in {@code KernelRuntimeClasses}: Guava's type is the game's, and
	 * the boot side cannot name it.
	 */
	@SuppressWarnings("unchecked")
	public static void putRenderers(Object builder, List<?> mixed) {
		ImmutableMap.Builder<Class<? extends PictureInPictureRenderState>, PictureInPictureRenderer<?>> plain =
				(ImmutableMap.Builder<Class<? extends PictureInPictureRenderState>, PictureInPictureRenderer<?>>) builder;
		int direct = 0;
		for (Object value : mixed) {
			if (value instanceof PictureInPictureRenderer<?> renderer) {
				plain.put(renderer.getRenderStateClass(), renderer);
				direct++;
			}
		}
		if (direct > 0) ForbricLog.info("[Forbric/PipRenderers] retained %d constructor-supplied renderer(s) "
				+ "in the plain map, separate from NeoForge's pools", direct);
	}

	/** NeoForge's close() only closes pools; plain renderers retain vanilla's whole-GuiRenderer lifetime. */
	public static void close(Map<?, ? extends PictureInPictureRenderer<?>> renderers) {
		Set<PictureInPictureRenderer<?>> closed = Collections.newSetFromMap(new IdentityHashMap<>());
		for (PictureInPictureRenderer<?> renderer : renderers.values()) {
			if (closed.add(renderer)) renderer.close();
		}
	}

}
