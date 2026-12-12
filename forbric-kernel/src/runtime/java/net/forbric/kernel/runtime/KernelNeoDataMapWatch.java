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

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;

import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.common.conditions.ICondition;
import net.neoforged.neoforge.event.AddServerReloadListenersEvent;
import net.neoforged.neoforge.event.TagsUpdatedEvent;
import net.neoforged.neoforge.registries.datamaps.DataMapsUpdatedEvent;
import net.neoforged.neoforge.resource.ContextAwareReloadListener;
import net.neoforged.neoforge.resource.NeoForgeReloadListeners;

import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Watches NeoForge's OWN data-map reload path and says what it did on each reload: the one place a boot log shows that
 * NeoForge's data maps (its built-ins and every mod's) were applied. No static game state: this class can be
 * initialised and its watch installed on a recording bus outside the game.
 */
public final class KernelNeoDataMapWatch {
	private KernelNeoDataMapWatch() {
	}

	private static final java.util.concurrent.atomic.AtomicInteger GENERATION = new java.util.concurrent.atomic.AtomicInteger();
	private static final java.util.concurrent.atomic.AtomicInteger APPLIED_THIS_GENERATION = new java.util.concurrent.atomic.AtomicInteger();
	public static final String LATE_RELOAD_CONTEXT_PROPERTY = "forbric.lateReloadContext";
	private static final Map<List<?>, List<ContextAwareReloadListener>> LATE_INJECTED =
			Collections.synchronizedMap(new WeakHashMap<>());
	private static volatile Method getContextMethod;
	private static volatile Method getRegistryLookupMethod;

	/**
	 * Watches NeoForge's OWN data-map path: the carrier's {@code NeoForgeEventHandler.onResourceReload} registers a
	 * {@code DataMapLoader} on {@code AddServerReloadListenersEvent} ({@code ReloadableServerResources} posts it and
	 * injects the live condition context), and {@code NeoForgeEventHandler.tagsUpdated} applies it on
	 * {@code TagsUpdatedEvent.ServerDataLoad} — posted on the initial load and on every {@code /reload}. Three
	 * LOWEST-priority listeners count what that path does per reload generation and say so.
	 *
	 * <p>LOWEST, through the four-argument overload: the shorter ones promote to NORMAL, which would run the
	 * count line before {@code NeoForgeEventHandler.tagsUpdated} at NORMAL has applied anything.
	 */
	public static void installDataMapWatch(Object neoBus) {
		IEventBus bus = (IEventBus) neoBus;
		bus.addListener(EventPriority.LOWEST, false, AddServerReloadListenersEvent.class, event -> {
			int generation = GENERATION.incrementAndGet();
			APPLIED_THIS_GENERATION.set(0);
			try {
				event.getServerResources().getListener(NeoForgeReloadListeners.DATA_MAPS_KEY);
			} catch (IllegalArgumentException absent) {
				Caught.warn(absent, "[Forbric/Worldgen] reload #%d: NeoForge's DataMapLoader is NOT registered — "
						+ "NeoForgeEventHandler.onResourceReload did not run on this bus, so no data map loads", generation);
			}
		});
		bus.addListener(EventPriority.LOWEST, false, DataMapsUpdatedEvent.class, event -> {
			if (event.getCause() == DataMapsUpdatedEvent.UpdateCause.SERVER_RELOAD) {
				APPLIED_THIS_GENERATION.incrementAndGet();
			}
		});
		bus.addListener(EventPriority.LOWEST, false, TagsUpdatedEvent.ServerDataLoad.class, event -> {
			int applied = APPLIED_THIS_GENERATION.get();
			if (applied > 0) {
				ForbricLog.info("[Forbric/Worldgen] reload #%d: NeoForge's own reload path applied data maps for %d "
						+ "registr%s", GENERATION.get(), applied, applied == 1 ? "y" : "ies");
			} else {
				ForbricLog.warn("[Forbric/Worldgen] reload #%d: NeoForge's own reload path applied data maps for 0 "
						+ "registries — its built-ins (furnace fuels, compostables, monster-room mobs and the rest) and "
						+ "every mod's own data map are empty", GENERATION.get());
			}
		});
	}

	/**
	 * Propagates NeoForge's reload context ({@code ICondition.IContext} + {@code HolderLookup.Provider}) from any
	 * already-injected {@link ContextAwareReloadListener} in {@code listeners} to sibling
	 * {@link ContextAwareReloadListener}s appended inside {@code SimpleReloadInstance.create} (after
	 * {@code ReloadableServerResources}'s own {@code injectContext} loop).
	 */
	public static void injectLateReloadContext(List<?> listeners) {
		if ("off".equalsIgnoreCase(System.getProperty(LATE_RELOAD_CONTEXT_PROPERTY, "on"))) return;
		if (listeners == null || listeners.isEmpty()) return;
		try {
			ICondition.IContext donorContext = null;
			HolderLookup.Provider donorLookup = null;
			for (Object listener : listeners) {
				if (!(listener instanceof ContextAwareReloadListener aware)) continue;
				HolderLookup.Provider lookup = readRegistryLookup(aware);
				if (lookup != null && lookup != RegistryAccess.EMPTY) {
					donorContext = readContext(aware);
					donorLookup = lookup;
					break;
				}
			}
			if (donorLookup == null) return;
			if (donorContext == null) donorContext = ICondition.IContext.EMPTY;
			List<ContextAwareReloadListener> injected = new ArrayList<>();
			for (Object listener : listeners) {
				if (!(listener instanceof ContextAwareReloadListener aware)) continue;
				HolderLookup.Provider lookup = readRegistryLookup(aware);
				if (lookup == null || lookup == RegistryAccess.EMPTY) {
					aware.injectContext(donorContext, donorLookup);
					injected.add(aware);
				}
			}
			if (!injected.isEmpty()) {
				LATE_INJECTED.put(listeners, injected);
				ForbricLog.debug("[Forbric/Worldgen] propagated live reload context to %d late-added "
						+ "ContextAwareReloadListener(s) (-D%s=off to disable)", injected.size(),
						LATE_RELOAD_CONTEXT_PROPERTY);
			}
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/Worldgen] could not propagate reload context to late-added reload listeners");
		}
	}

	/** Clears reload context on listeners injected by {@link #injectLateReloadContext(List)} when the reload ends. */
	public static void scheduleLateReloadContextClear(List<?> listeners, CompletableFuture<?> allDone) {
		if (listeners == null) return;
		List<ContextAwareReloadListener> injected = LATE_INJECTED.remove(listeners);
		if (injected == null || injected.isEmpty() || allDone == null) return;
		allDone.whenComplete((r, e) -> {
			for (ContextAwareReloadListener aware : injected) {
				try {
					aware.injectContext(ICondition.IContext.EMPTY, RegistryAccess.EMPTY);
				} catch (Throwable t) {
					Caught.expected(t);
				}
			}
		});
	}

	private static ICondition.IContext readContext(ContextAwareReloadListener listener) throws Exception {
		Method m = getContextMethod;
		if (m == null) {
			m = ContextAwareReloadListener.class.getDeclaredMethod("getContext");
			m.setAccessible(true);
			getContextMethod = m;
		}
		return (ICondition.IContext) m.invoke(listener);
	}

	private static HolderLookup.Provider readRegistryLookup(ContextAwareReloadListener listener) throws Exception {
		Method m = getRegistryLookupMethod;
		if (m == null) {
			m = ContextAwareReloadListener.class.getDeclaredMethod("getRegistryLookup");
			m.setAccessible(true);
			getRegistryLookupMethod = m;
		}
		return (HolderLookup.Provider) m.invoke(listener);
	}

}
