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

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import net.forbric.kernel.boot.FabricRegistryWindow;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.neoforged.bus.api.BusBuilder;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.event.IModBusEvent;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.neoforged.neoforge.registries.RegisterEvent;

/**
 * Wraps a foreign-shim {@link IEventBus} so {@link RegisterEvent} listeners added while {@link FabricRegistryWindow} is
 * open (after NeoForge's {@code GameData.postRegisterEvents} has already finished) receive {@link RegisterEvent}
 * synchronously on registration.
 *
 * <p>Each newly added listener is replayed onto a one-shot throwaway bus and fed {@link RegisterEvent} for every
 * built-in registry once, so earlier listeners on the same shim bus are never re-fired and non-{@link RegisterEvent}
 * listeners are unaffected.
 */
public final class KernelForeignShimRegistries {
	public static final String ON_DEMAND_PROPERTY = "forbric.foreignShimRegistries.onDemandBind";
	private static final ThreadLocal<Boolean> DISPATCHING = ThreadLocal.withInitial(() -> Boolean.FALSE);
	private static final Map<DeferredHolder<?, ?>, DeferredRegister<?>> PENDING_HOLDERS =
			Collections.synchronizedMap(new WeakHashMap<>());
	private static final Set<ResourceKey<?>> ON_DEMAND_REGISTERED = ConcurrentHashMap.newKeySet();
	private static final Set<DeferredHolder<?, ?>> BINDING_NOW =
			Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
	private static volatile Constructor<RegisterEvent> registerEventCtor;
	private static volatile Field entriesField;
	private static volatile Field customRegistryField;
	private static volatile Method bindMethod;

	private KernelForeignShimRegistries() {
	}

	/**
	 * Returns a proxy implementing {@link IEventBus} around {@code realBus} that immediately dispatches
	 * {@link RegisterEvent} to newly registered listeners while {@link FabricRegistryWindow#isOpen()} holds.
	 */
	public static Object wrapBus(Object realBus) {
		if (!(realBus instanceof IEventBus delegate)) return realBus;
		return Proxy.newProxyInstance(IEventBus.class.getClassLoader(), new Class<?>[] { IEventBus.class },
				(proxy, method, args) -> {
					Object result;
					try {
						result = method.invoke(delegate, args);
					} catch (InvocationTargetException e) {
						throw e.getCause() != null ? e.getCause() : e;
					}
					if (isListenerAddition(method) && FabricRegistryWindow.isOpen() && !DISPATCHING.get()) {
						deliverToNewListener(method, args);
					}
					return result;
				});
	}

	private static boolean isListenerAddition(Method method) {
		String name = method.getName();
		return "addListener".equals(name) || "register".equals(name);
	}

	private static void deliverToNewListener(Method method, Object[] args) {
		DISPATCHING.set(Boolean.TRUE);
		try {
			IEventBus oneShot = BusBuilder.builder().markerType(IModBusEvent.class).allowPerPhasePost().build();
			try {
				method.invoke(oneShot, args);
			} catch (InvocationTargetException e) {
				// Listener registration already succeeded on the real bus; if replay fails, warn and leave it alone.
				Caught.warn(e.getCause() != null ? e.getCause() : e,
						"[Forbric/ShimContext] could not replay %s onto one-shot RegisterEvent bus", method.getName());
				return;
			}
			Constructor<RegisterEvent> ctor = ctor();
			if (ctor == null) return;
			// Snapshot registries first so a listener that adds a registry does not hit ConcurrentModificationException.
			List<Registry<?>> registries = new ArrayList<>();
			for (Registry<?> registry : BuiltInRegistries.REGISTRY) {
				if (registry != null) registries.add(registry);
			}
			int delivered = 0;
			for (Registry<?> registry : registries) {
				RegisterEvent event = ctor.newInstance(registry.key(), registry);
				oneShot.post(event);
				delivered++;
			}
			ForbricLog.debug("[Forbric/ShimContext] delivered RegisterEvent across %d built-in registries to newly "
					+ "added foreign-shim listener", delivered);
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/ShimContext] failed immediate RegisterEvent delivery on foreign-shim bus");
		} finally {
			DISPATCHING.set(Boolean.FALSE);
		}
	}

	private static Constructor<RegisterEvent> ctor() {
		Constructor<RegisterEvent> cached = registerEventCtor;
		if (cached != null) return cached;
		try {
			Constructor<RegisterEvent> c = RegisterEvent.class.getDeclaredConstructor(ResourceKey.class, Registry.class);
			c.setAccessible(true);
			registerEventCtor = c;
			return c;
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/ShimContext] could not access RegisterEvent(ResourceKey, Registry)");
			return null;
		}
	}

	/** Records the {@link DeferredRegister} that created a pending {@link DeferredHolder}. */
	public static void trackPendingHolder(Object holderObj, Object registerObj) {
		if (holderObj instanceof DeferredHolder<?, ?> dh && registerObj instanceof DeferredRegister<?> dr) {
			PENDING_HOLDERS.put(dh, dr);
		}
	}

	/**
	 * Attempts to register and bind a pending {@link DeferredHolder} on demand when it is dereferenced during
	 * {@link FabricRegistryWindow#isOpen()} before its owning {@link DeferredRegister} has attached to a bus.
	 * Returns {@code true} only if the holder is now bound; outside Fabric's open window or when switched off,
	 * returns {@code false} so NeoForge's normal unbound NPE is thrown.
	 */
	@SuppressWarnings({ "rawtypes", "unchecked" })
	public static boolean tryBindOnDemand(Object holderObj) {
		if (!FabricRegistryWindow.isOpen()) return false;
		if ("off".equalsIgnoreCase(System.getProperty("forbric.foreignShimRegistries", "on"))) return false;
		if ("off".equalsIgnoreCase(System.getProperty(ON_DEMAND_PROPERTY, "on"))) return false;
		if (!(holderObj instanceof DeferredHolder<?, ?> dh)) return false;

		DeferredRegister<?> dr = PENDING_HOLDERS.get(dh);
		if (dr == null) return false;
		if (!BINDING_NOW.add(dh)) return false;
		try {
			Map<?, ?> entries = readEntries(dr);
			if (entries == null) return false;
			Supplier<?> supplier = (Supplier<?>) entries.get(dh);
			if (supplier == null) return false;

			Registry custom = readCustomRegistry(dr);
			Registry registry = custom != null ? custom : BuiltInRegistries.REGISTRY.getValue(dh.getKey().registry());
			if (registry == null) return false;

			if (!registry.containsKey(dh.getId())) {
				ON_DEMAND_REGISTERED.add(dh.getKey());
				Registry.register(registry, dh.getId(), supplier.get());
				ForbricLog.info("[Forbric/ShimContext] bound %s on demand during open Fabric registry window "
						+ "(dereferenced before its DeferredRegister attached to a bus; -D%s=off to disable)",
						dh.getKey(), ON_DEMAND_PROPERTY);
			}
			invokeBind(dh);
			PENDING_HOLDERS.remove(dh);
			return dh.isBound();
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/ShimContext] failed on-demand binding for %s during Fabric registry window",
					dh.getKey());
			return false;
		} finally {
			BINDING_NOW.remove(dh);
		}
	}

	/**
	 * Replaces {@code RegisterEvent.register(key, id, supplier)} inside {@code DeferredRegister.addEntries}:
	 * skips entries already registered by {@link #tryBindOnDemand(Object)} so {@code DeferredRegister.entries} (and
	 * therefore {@code getEntries()}) remains complete without throwing a duplicate-key error.
	 */
	@SuppressWarnings({ "rawtypes", "unchecked" })
	public static void registerEntryIfUnbound(Object eventObj, Object keyObj, Object idObj, Object supplierObj) {
		RegisterEvent event = (RegisterEvent) eventObj;
		ResourceKey key = (ResourceKey) keyObj;
		Identifier id = (Identifier) idObj;
		Supplier supplier = (Supplier) supplierObj;
		Registry<?> reg = event.getRegistry();
		if (reg != null && ON_DEMAND_REGISTERED.contains(ResourceKey.create(reg.key(), id)) && reg.containsKey(id)) {
			return;
		}
		event.register(key, id, supplier);
	}

	private static Map<?, ?> readEntries(DeferredRegister<?> dr) throws Exception {
		Field f = entriesField;
		if (f == null) {
			f = DeferredRegister.class.getDeclaredField("entries");
			f.setAccessible(true);
			entriesField = f;
		}
		return (Map<?, ?>) f.get(dr);
	}

	private static Registry<?> readCustomRegistry(DeferredRegister<?> dr) throws Exception {
		Field f = customRegistryField;
		if (f == null) {
			f = DeferredRegister.class.getDeclaredField("customRegistry");
			f.setAccessible(true);
			customRegistryField = f;
		}
		return (Registry<?>) f.get(dr);
	}

	private static void invokeBind(DeferredHolder<?, ?> dh) throws Exception {
		Method m = bindMethod;
		if (m == null) {
			m = DeferredHolder.class.getDeclaredMethod("bind", boolean.class);
			m.setAccessible(true);
			bindMethod = m;
		}
		m.invoke(dh, Boolean.FALSE);
	}
}
