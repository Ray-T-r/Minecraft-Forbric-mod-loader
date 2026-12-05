/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.runtime;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import net.forbric.kernel.boot.KernelLifecycle;
import net.forbric.kernel.mixin.MixinTooltipSlotRelay;
import net.forbric.kernel.transform.GuestInjectorPruner;
import net.forbric.kernel.transform.NeoTooltipAppendersInjector;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.TooltipDisplay;
import net.neoforged.neoforge.common.tooltip.ItemTooltipHandler;
import net.neoforged.neoforge.common.tooltip.TooltipAppender;
import net.neoforged.neoforge.common.tooltip.TooltipLocation;
import net.neoforged.neoforge.event.RegisterTooltipAppendersEvent;

/**
 * NeoForge's item tooltip appenders, with Fabric's component tooltip providers in them.
 *
 * <p>NeoForge's {@code ItemStack.addDetailsToTooltip} is a dispatcher: it walks the head, middle and tail
 * appender lists {@code ItemTooltipHandler.init} fills — every vanilla component line (enchantments, lore, attribute
 * modifiers, potion effects, durability, …) and every mod's. Its only caller is {@code GameData.postRegisterEvents},
 * whose tail the kernel once copied, and that copy left it out: tooltips showed the name and the item's own lines and
 * nothing else. The method runs as NeoForge ships it now, and RegisterEventsSeam hands its {@code init} step to
 * {@code KernelLifecycle.onRegisterEventsTailStep}, which calls {@link #init} (once, and only with the switch on).
 *
 * <p>{@code init} posts {@code RegisterTooltipAppendersEvent} through {@code ModLoader.postEvent}, which stops at the
 * first mod that throws and cost every later mod its appenders; NeoTooltipAppendersInjector sends it through the
 * kernel's per-container delivery instead ({@link #postRegisterAppenders}).
 *
 * <p>fabric-item-api's {@code ItemComponentTooltipProviderRegistry} places a mod's component lines first, last, or
 * before or after a vanilla component's. Its own injectors assume vanilla's single tooltip body and cannot work on
 * NeoForge's dispatcher, so the pruner removes them and they are drawn here instead — through the very registry methods
 * the pruned helper called, read from the helper itself ({@code GuestInjectorPruner.tooltipDispatch}), never by their
 * names — in the same places: first right
 * after the item's own lines (ahead of NeoForge mods' there), last right above the advanced item id (after NeoForge
 * mods' there), and before/after each vanilla component around that component's own appender. Fabric's lists are
 * read on every tooltip, as Fabric reads them, so a provider registered after NeoForge's event — every client
 * entrypoint is — still shows. Only while fabric-item-api's injectors were actually pruned: otherwise the one that
 * does draw would draw the same lines a second time.
 *
 * <p>The same wrap is where a hook written at one of the component calls of vanilla's tooltip body runs, now that NeoForge
 * keeps that body as a renamed method nothing calls ({@link MixinTooltipSlotRelay}): before or after the component's own
 * appender, through the bridge Mixin merged into {@code ItemStack} with the hook, on the appender's stack and arguments.
 * A relayed hook that no wrap took is said once {@code init} has built the appenders, and marks its mod's row.
 */
public final class KernelNeoTooltips {
	private static final AtomicBoolean ORDER_CHECKED = new AtomicBoolean();
	private static volatile Fabric fabric;
	private static volatile boolean resolved;

	private KernelNeoTooltips() {
	}

	/** The pruned helper's registry moments, as its own mixin called them. */
	record Fabric(MethodHandle hasModdedEntries, MethodHandle onFirst, MethodHandle onLast, MethodHandle onBefore,
			MethodHandle onAfter, net.forbric.kernel.transform.TooltipDispatchRoles.Dispatch dispatch) {
	}

	/** Once per process: {@code init} adds to four static lists, so a second call would draw every line twice. */
	public static void init() {
		if (!ItemTooltipHandler.getVanillaAppenderOrder().isEmpty()) {
			ForbricLog.debug("[Forbric/Tooltips] NeoForge tooltip appenders already built");
			return;
		}
		ItemTooltipHandler.init();
		MixinTooltipSlotRelay.close();
		reportRelayed();
		int vanilla = ItemTooltipHandler.getVanillaAppenderOrder().size();
		if (vanilla == 0) {
			ForbricLog.warn("[Forbric/Tooltips] NeoForge built its tooltip appenders with no vanilla component in them — "
					+ "item tooltips show no component lines");
		} else {
			ForbricLog.info("[Forbric/Tooltips] NeoForge tooltip appenders built: %d vanilla component appender(s) — item "
					+ "tooltips show enchantments, lore, attributes and durability again", vanilla);
		}
	}

	/** {@code ItemTooltipHandler.init}'s registration event, one container at a time; Fabric's first and last around it. */
	public static void postRegisterAppenders(RegisterTooltipAppendersEvent event) {
		Fabric bridge = fabric();
		if (bridge != null) event.registerAppender(TooltipLocation.POST_CUSTOM, KernelNeoTooltips::first);
		KernelLifecycle.postModBusEvent(event);
		if (bridge != null) {
			event.registerAppender(TooltipLocation.PRE_ITEM_INFO, KernelNeoTooltips::last);
			ForbricLog.info("[Forbric/Tooltips] fabric-item-api's component tooltip providers are drawn from NeoForge's "
					+ "appenders — first, last, and before/after each vanilla component");
		}
	}

	/**
	 * Called by {@code ItemTooltipHandler.addDataComponentAppenders} with each component's appender as it is listed: Fabric's
	 * before/after providers and the hooks relayed out of vanilla's renamed tooltip body ({@link MixinTooltipSlotRelay})
	 * are drawn around it.
	 */
	public static TooltipAppender around(TooltipAppender inner, DataComponentType<?> type) {
		if (inner == null || type == null || !ItemTooltipHandler.getVanillaAppenderOrder().contains(type)) return inner;
		Fabric bridge = fabric();
		List<Relayed> before = relayed(type, false), after = relayed(type, true);
		if (bridge == null && before.isEmpty() && after.isEmpty()) return inner;
		return (stack, context, display, player, flag, out) -> {
			if (bridge != null && modded(bridge)) call(bridge.onBefore(), stack, type, context, display, out, flag);
			for (Relayed hook : before) hook.run(stack, context, display, player, flag, out);
			inner.append(stack, context, display, player, flag, out);
			for (Relayed hook : after) hook.run(stack, context, display, player, flag, out);
			if (bridge != null && modded(bridge)) call(bridge.onAfter(), stack, type, context, display, out, flag);
		};
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Hooks relayed out of vanilla's tooltip body

	/** The slots a relayed hook was wired into: {@link #init} reports the rest, which are drawn nowhere. */
	private static final Set<MixinTooltipSlotRelay.Slot> WIRED = ConcurrentHashMap.newKeySet();
	/** Each slot's component constant, read once (empty: unreadable, said once). */
	private static final Map<MixinTooltipSlotRelay.Slot, Optional<Object>> COMPONENTS = new ConcurrentHashMap<>();

	/** A relayed hook in one slot: the bridge Mixin merged into the stack's class, typed as an appender's arguments. */
	private record Relayed(MixinTooltipSlotRelay.Slot slot, MethodHandle bridge, AtomicBoolean ran) {
		/** A hook that throws costs its own lines, once reported; the component's lines beside it are always drawn. */
		void run(ItemStack stack, Item.TooltipContext context, TooltipDisplay display, Player player, TooltipFlag flag,
				Consumer<Component> out) {
			try {
				bridge.invokeExact(stack, context, display, player, flag, out);
			} catch (Throwable t) {
				Caught.warn(t, "[Forbric/Tooltips] %s, relayed to NeoForge's tooltip %s, threw — its lines are left out of this "
						+ "tooltip, the rest is drawn", slot.hook(), slot.place());
				return;
			}
			if (ran.compareAndSet(false, true)) {
				ForbricLog.info("[Forbric/Tooltips] %s ran in NeoForge's tooltip %s, the place vanilla's tooltip body ran it",
						slot.hook(), slot.place());
			}
		}
	}

	/** The relayed hooks of {@code type}'s slot, before or {@code after} its appender, in the order they were relayed. */
	private static List<Relayed> relayed(DataComponentType<?> type, boolean after) {
		List<Relayed> out = new ArrayList<>();
		for (MixinTooltipSlotRelay.Slot slot : MixinTooltipSlotRelay.slots()) {
			if (slot.after() != after || component(slot) != type) continue;
			MethodHandle bridge = bridge(slot);
			if (bridge == null) continue;
			WIRED.add(slot);
			out.add(new Relayed(slot, bridge, new AtomicBoolean()));
		}
		return out;
	}

	/** The component constant {@code slot} names, read from its static field as the game defines it; null when unreadable. */
	private static Object component(MixinTooltipSlotRelay.Slot slot) {
		return COMPONENTS.computeIfAbsent(slot, s -> {
			try {
				Class<?> owner = Class.forName(s.owner().replace('/', '.'), false, ItemStack.class.getClassLoader());
				java.lang.reflect.Field field = owner.getField(s.field());
				return java.lang.reflect.Modifier.isStatic(field.getModifiers()) ? Optional.ofNullable(field.get(null)) : Optional.empty();
			} catch (ReflectiveOperationException | LinkageError unreadable) {
				Caught.warn(unreadable, "[Forbric/Tooltips] the component %s.%s cannot be read — %s, relayed beside it, is not drawn",
						s.owner(), s.field(), s.hook());
				return Optional.empty();
			}
		}).orElse(null);
	}

	/** The slot's bridge, typed {@code (ItemStack, TooltipContext, TooltipDisplay, Player, TooltipFlag, Consumer)V}; null when absent. */
	private static MethodHandle bridge(MixinTooltipSlotRelay.Slot slot) {
		MethodType appender = MethodType.methodType(void.class, ItemStack.class, Item.TooltipContext.class, TooltipDisplay.class,
				Player.class, TooltipFlag.class, Consumer.class);
		try {
			ClassLoader loader = ItemStack.class.getClassLoader();
			Class<?> target = Class.forName(slot.target().replace('/', '.'), false, loader);
			MethodHandle found = MethodHandles.publicLookup().findVirtual(target, slot.bridge(),
					MethodType.fromMethodDescriptorString(slot.desc(), loader));
			if (!ItemStack.class.isAssignableFrom(target) || !found.type().dropParameterTypes(0, 1).equals(appender.dropParameterTypes(0, 1))) {
				ForbricLog.warn("[Forbric/Tooltips] %s was relayed to NeoForge's tooltip %s, but its bridge %s%s does not take an "
						+ "appender's arguments — it is not drawn", slot.hook(), slot.place(), slot.bridge(), slot.desc());
				return null;
			}
			return found.asType(appender);
		} catch (ReflectiveOperationException | LinkageError | IllegalArgumentException absent) {
			Caught.warn(absent, "[Forbric/Tooltips] %s was relayed to NeoForge's tooltip %s, but its bridge is not in the defined "
					+ "class — it is not drawn", slot.hook(), slot.place());
			return null;
		}
	}

	/**
	 * Every relayed hook wired into a slot is said once; one that is not — NeoForge lists no appender of its component, the
	 * class has no bridge, or the appenders were built some other way — is drawn nowhere: a loss on its mod's row.
	 */
	private static void reportRelayed() {
		for (MixinTooltipSlotRelay.Slot slot : MixinTooltipSlotRelay.slots()) {
			if (WIRED.contains(slot)) {
				ForbricLog.info("[Forbric/Tooltips] %s, written into vanilla's tooltip body, is drawn in NeoForge's tooltip %s",
						slot.hook(), slot.place());
				continue;
			}
			String why = !NeoTooltipAppendersInjector.aroundSpliced() ? "NeoForge's ItemTooltipHandler was not the shape the kernel wraps"
					: component(slot) == null || !ItemTooltipHandler.getVanillaAppenderOrder().contains(component(slot))
					? "NeoForge lists no appender of that component" : "its bridge is not in the defined class";
			String detail = slot.hook() + " was relayed out of vanilla's tooltip body to NeoForge's tooltip " + slot.place()
					+ ", and " + why + ": it is drawn nowhere";
			ForbricLog.warn("[Forbric/Tooltips] %s", detail);
			String config = net.forbric.kernel.mixin.MixinStubRebind.configOf(slot.mixin());
			String mod = config == null ? null : net.forbric.kernel.mixin.MixinConfigOwners.modIdOf(config);
			net.forbric.api.CompatibilityFindings.record(new net.forbric.api.CompatibilityFinding(
					"tooltip-slot-relay:" + slot.mixin().replace('/', '.') + "#" + slot.handler(),
					mod != null ? mod : config != null ? "config:" + config : "mixin:" + slot.mixin().replace('/', '.'),
					"Tooltip hook " + slot.handler(), "KernelNeoTooltips", net.forbric.api.CompatibilityFinding.Confidence.CONFIRMED,
					false, detail, List.of("target=" + slot.target(), "bridge=" + slot.bridge() + slot.desc(), "slot=" + slot.place(),
							"-D" + MixinTooltipSlotRelay.PROPERTY + "=off binds it where it never runs")));
		}
	}

	private static void first(ItemStack stack, Item.TooltipContext context, TooltipDisplay display, Player player,
			TooltipFlag flag, Consumer<Component> out) {
		Fabric bridge = fabric();
		if (bridge != null && modded(bridge)) call(bridge.onFirst(), stack, null, context, display, out, flag);
	}

	private static void last(ItemStack stack, Item.TooltipContext context, TooltipDisplay display, Player player,
			TooltipFlag flag, Consumer<Component> out) {
		Fabric bridge = fabric();
		if (bridge != null && modded(bridge)) call(bridge.onLast(), stack, null, context, display, out, flag);
	}

	private static boolean modded(Fabric bridge) {
		boolean modded;
		try {
			modded = (boolean) bridge.hasModdedEntries().invokeExact();
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/Tooltips] fabric-item-api's hasModdedEntries threw — no Fabric component tooltip "
					+ "provider is drawn on this tooltip");
			return false;
		}
		if (modded && ORDER_CHECKED.compareAndSet(false, true)) warnOnOrderDrift();
		return modded;
	}

	/** A provider that throws costs its own lines, once reported; the vanilla line beside it is always drawn. */
	private static void call(MethodHandle handle, ItemStack stack, DataComponentType<?> type, Item.TooltipContext context,
			TooltipDisplay display, Consumer<Component> out, TooltipFlag flag) {
		try {
			if (type == null) {
				handle.invokeExact(stack, context, display, out, flag);
			} else {
				Set<DataComponentType<?>> visited = new HashSet<>();
				visited.add(type);
				handle.invokeExact(stack, (DataComponentType<?>) type, context, display, out, flag, visited);
			}
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/Tooltips] a Fabric component tooltip provider threw — its lines are left out of "
					+ "this tooltip, the rest is drawn");
		}
	}

	/** fabric-item-api's registry, when it is installed, its injectors were pruned and the around splice is in. */
	static Fabric fabric() {
		if (resolved) return fabric;
		synchronized (KernelNeoTooltips.class) {
			if (resolved) return fabric;
			fabric = resolve();
			resolved = true;
			return fabric;
		}
	}

	private static Fabric resolve() {
		if (!GuestInjectorPruner.fabricTooltipBridgeOn()) return null;
		net.forbric.kernel.transform.TooltipDispatchRoles.Dispatch dispatch = GuestInjectorPruner.tooltipDispatch();
		if (dispatch == null) {
			if (GuestInjectorPruner.fabricTooltipInjectorsPruned()) lost("the pruned helper's registry was not recorded");
			return null;
		}
		if (!NeoTooltipAppendersInjector.aroundSpliced()) {
			lost("NeoForge's ItemTooltipHandler was not the shape the kernel draws them into");
			return null;
		}
		try {
			ClassLoader loader = ItemStack.class.getClassLoader();
			MethodHandles.Lookup lookup = MethodHandles.publicLookup();
			return new Fabric(handle(lookup, loader, dispatch.guard()), handle(lookup, loader, dispatch.first()),
					handle(lookup, loader, dispatch.last()), handle(lookup, loader, dispatch.before()), handle(lookup, loader, dispatch.after()),
					dispatch);
		} catch (ReflectiveOperationException | LinkageError | IllegalArgumentException drifted) {
			String why = "its registry is not the one the kernel draws from: " + drifted;
			Caught.warn(drifted, "[Forbric/Tooltips] %s", lostDetail(why));
			recordLost(why);
			return null;
		}
	}

	/** The static {@code member} as the game loader defines its owner. */
	private static MethodHandle handle(MethodHandles.Lookup lookup, ClassLoader loader,
			net.forbric.kernel.transform.TooltipDispatchRoles.Member member) throws ReflectiveOperationException {
		Class<?> owner = Class.forName(member.owner().replace('/', '.'), false, loader);
		return lookup.findStatic(owner, member.name(), MethodType.fromMethodDescriptorString(member.desc(), loader));
	}

	/**
	 * fabric-item-api's own tooltip injectors are gone (pruned) and the kernel's replacement did not come up: every
	 * Fabric component tooltip provider is drawn nowhere. A loss on the owning module, not just a log line.
	 */
	private static void lost(String why) {
		ForbricLog.warn("[Forbric/Tooltips] %s", lostDetail(why));
		recordLost(why);
	}

	private static String lostDetail(String why) {
		return "fabric-item-api's tooltip injectors were removed for the kernel's bridge, and the bridge did not "
				+ "come up (" + why + "): a Fabric mod's component tooltip providers are not drawn";
	}

	private static void recordLost(String why) {
		net.forbric.api.CompatibilityFindings.record(new net.forbric.api.CompatibilityFinding("fabric-tooltip-bridge",
				"fabric-item-api-v1", "Component tooltip providers", "KernelNeoTooltips",
				net.forbric.api.CompatibilityFinding.Confidence.CONFIRMED, false, lostDetail(why), List.of(why)));
	}

	/** Fabric's anchors are its own scrape of vanilla's order; one NeoForge does not list never fires. */
	private static void warnOnOrderDrift() {
		try {
			Fabric bridge = fabric();
			if (bridge == null) return;
			ClassLoader loader = ItemStack.class.getClassLoader();
			var member = bridge.dispatch().order();
			@SuppressWarnings("unchecked")
			List<DataComponentType<?>> order = (List<DataComponentType<?>>) handle(MethodHandles.publicLookup(), loader, member).invoke();
			List<DataComponentType<?>> neo = ItemTooltipHandler.getVanillaAppenderOrder();
			if (!neo.isEmpty() && !order.equals(neo)) {
				ForbricLog.warn("[Forbric/Tooltips] Fabric's vanilla tooltip order (%d) differs from NeoForge's (%d) — a "
						+ "provider anchored on a component NeoForge does not list is not drawn", order.size(), neo.size());
			}
		} catch (Throwable unreadable) {
			Caught.warn(unreadable, "[Forbric/Tooltips] could not read Fabric's vanilla tooltip order — whether it "
					+ "differs from NeoForge's is not checked");
		}
	}
}
