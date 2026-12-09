package net.forbric.kernel.runtime.transfer;

import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import net.fabricmc.fabric.api.lookup.v1.item.ItemApiLookup;
import net.fabricmc.fabric.api.transfer.v1.context.ContainerItemContext;
import net.fabricmc.fabric.api.transfer.v1.fluid.FluidStorage;
import net.fabricmc.fabric.api.transfer.v1.fluid.FluidVariant;
import net.fabricmc.fabric.api.transfer.v1.item.ItemStorage;
import net.fabricmc.fabric.api.transfer.v1.item.ItemVariant;
import net.fabricmc.fabric.api.transfer.v1.storage.SlottedStorage;
import net.fabricmc.fabric.api.transfer.v1.storage.Storage;
import net.forbric.api.Ecosystem;
import net.forbric.api.ModCatalog;
import net.forbric.kernel.runtime.transfer.TransferPrecedence.Answer;
import net.forbric.kernel.transform.TransferItemCapabilityFallback;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.ItemCapability;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.access.ItemAccess;
import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.neoforged.neoforge.transfer.resource.Resource;

/**
 * Item-held stores across ecosystems: what a tank, cell, battery or backpack ITEM holds, asked for through the other
 * ecosystem's API. NeoForge asks {@code Capabilities.Item/Fluid/Energy.ITEM} with an {@link ItemAccess}; Fabric asks
 * {@code ItemStorage.ITEM} / {@code FluidStorage.ITEM} (and Team Reborn Energy's {@code EnergyStorage.ITEM}) with a
 * {@link ContainerItemContext}. Neither ever asked the other, so one ecosystem's item tank was empty air to the other's
 * machines, pipes and bucket logic. BlockTransferBridge connects placed block entities only; this is the same bridge
 * for items, with the same rules:
 *
 * <ul>
 * <li>Native providers always answer first. NeoForge reaches this class only from the one null result of
 * ItemCapability.getCapability after every provider declined (TransferItemCapabilityFallback); Fabric only through
 * fallbacks on its public lookups.</li>
 * <li>Among foreign providers, the item's OWNER (the mod that registered the item, TransferPrecedence.ownerOf) decides.
 * Fabric's generic item fallbacks never speak for a NeoForge item, and a Fabric consumer reaches a NeoForge item's own
 * capability before them; for every other item they keep their place.</li>
 * <li>The context crosses with the query (ItemContexts): a foreign store writes its item back through the consumer's
 * own holder, in the consumer's own transaction (PairedTransactions), so a simulation or an abort restores both.</li>
 * <li>A lookup that comes back to this bridge for the same stack and kind finds nothing instead of wrapping itself.</li>
 * </ul>
 *
 * <p>An arbitrary unslotted Fabric storage cannot be shown as NeoForge's indexed handler and is reported, not exposed,
 * exactly as for blocks. Entities are outside this bridge: Fabric's transfer API has no entity lookup to pair with.
 * Energy follows the block bridge: the Fabric side is Team Reborn Energy, supplied by RebornEnergyBridge through
 * {@link FabricEnergy} only when Reborn is installed, so this class never names a Reborn type.
 */
public final class ItemTransferBridge {
	private ItemTransferBridge() { }
	private static final AtomicBoolean INSTALLED = new AtomicBoolean();
	private static volatile boolean enabled;
	/** An item's owning ecosystem and mod id (its registry namespace in ModCatalog). */
	private record Owner(Ecosystem ecosystem, String modId) { }
	/** By item: its registry namespace's ecosystem and mod id. Vanilla and unknown namespaces have no owner. */
	private static final Map<Item, Optional<Owner>> OWNERS = new ConcurrentHashMap<>();
	enum Kind { ITEM, FLUID, ENERGY }
	/** Maximum nested bridge lookups on one thread before declining (guards fresh-stack + fresh-context loops). */
	private static final int MAX_DEPTH = 16;
	/** One stack or holder (by identity) asked for one kind; an item lookup never blocks a fluid lookup of the same stack. */
	private record Query(Object target, Kind kind) {
		@Override public boolean equals(Object other) { return other instanceof Query query && query.target == target && query.kind == kind; }
		@Override public int hashCode() { return 31 * System.identityHashCode(target) + kind.hashCode(); }
	}
	private static final ThreadLocal<Set<Query>> LOOKUPS = ThreadLocal.withInitial(HashSet::new);
	/**
	 * The Fabric side of item energy, supplied by RebornEnergyBridge only when Team Reborn Energy is installed. Reborn
	 * stores cross it as Object, so a pack without Reborn never loads a Reborn class through this bridge.
	 */
	interface FabricEnergy {
		/** Reborn's store for this item: its whole lookup when generic, otherwise only its provider for exactly this item. */
		Object find(ItemStack stack, ContainerItemContext context, boolean generic);
		/** A NeoForge view of that store. */
		EnergyHandler view(Object storage);
	}
	private static volatile FabricEnergy fabricEnergy;

	/** After native capability registration; only invoke when the Fabric transfer and NeoForge APIs both exist. */
	public static void install() {
		if ("off".equalsIgnoreCase(System.getProperty("forbric.transferBridge", "on"))) return;
		PairedTransactions.checkHooks();
		try { ItemCapability.class.getDeclaredMethod(TransferItemCapabilityFallback.MARKER); }
		catch (NoSuchMethodException drift) { throw new IllegalStateException("NeoForge item capability fallback hook is missing", drift); }
		if (!INSTALLED.compareAndSet(false, true)) return;
		ItemStorage.ITEM.registerFallback(ItemTransferBridge::itemsAfterGeneric);
		FluidStorage.ITEM.registerFallback(ItemTransferBridge::fluidsAfterGeneric);
		ahead(ItemStorage.ITEM, ItemTransferBridge::itemsBeforeGeneric);
		ahead(FluidStorage.ITEM, ItemTransferBridge::fluidsBeforeGeneric);
		// A failure registering any callback leaves both directions dormant, even if one callback was added.
		enabled = true;
	}
	/** Whether install() connected the bridge. */
	static boolean installed() { return enabled; }
	/** RebornEnergyBridge installs itself here, after install(); a second call replaces nothing. */
	static void fabricEnergy(FabricEnergy side) { if (fabricEnergy == null) fabricEnergy = java.util.Objects.requireNonNull(side); }

	/** BlockTransferBridge.ahead for an item lookup: registered through the public API, then moved in front of Fabric's own. */
	static <A> void ahead(ItemApiLookup<A, ContainerItemContext> lookup, ItemApiLookup.ItemApiProvider<A, ContainerItemContext> provider) {
		lookup.registerFallback(provider);
		BlockTransferBridge.moveAhead(lookup, provider);
	}

	private static Storage<ItemVariant> itemsBeforeGeneric(ItemStack stack, ContainerItemContext context) {
		return TransferPrecedence.fabricAsksBeforeGeneric(owner(stack)) ? fabricView(stack, context, Kind.ITEM, TransferResources.ITEMS) : null;
	}
	private static Storage<ItemVariant> itemsAfterGeneric(ItemStack stack, ContainerItemContext context) {
		return TransferPrecedence.fabricAsksBeforeGeneric(owner(stack)) ? null : fabricView(stack, context, Kind.ITEM, TransferResources.ITEMS);
	}
	private static Storage<FluidVariant> fluidsBeforeGeneric(ItemStack stack, ContainerItemContext context) {
		return TransferPrecedence.fabricAsksBeforeGeneric(owner(stack)) ? fabricView(stack, context, Kind.FLUID, TransferResources.FLUIDS) : null;
	}
	private static Storage<FluidVariant> fluidsAfterGeneric(ItemStack stack, ContainerItemContext context) {
		return TransferPrecedence.fabricAsksBeforeGeneric(owner(stack)) ? null : fabricView(stack, context, Kind.FLUID, TransferResources.FLUIDS);
	}
	@SuppressWarnings("unchecked")
	private static <F, N extends Resource> Storage<F> fabricView(ItemStack stack, ContainerItemContext context, Kind kind, TransferCodec<F, N> codec) {
		Object handler = forFabric(stack, context, kind);
		return handler == null ? null : NativeTransferAdapters.fabric((ResourceHandler<N>) handler, codec);
	}
	/**
	 * A Fabric (Reborn) consumer's item energy query, from RebornEnergyBridge's two fallbacks: before Fabric's own
	 * fallbacks for a NeoForge item, after them for everything else, exactly as items and fluids.
	 */
	static EnergyHandler energyForFabric(ItemStack stack, ContainerItemContext context, boolean beforeGeneric) {
		if (stack == null || TransferPrecedence.fabricAsksBeforeGeneric(owner(stack)) != beforeGeneric) return null;
		return (EnergyHandler) forFabric(stack, context, Kind.ENERGY);
	}
	/** NeoForge's capability for a stack a Fabric consumer asked about, through a NeoForge view of the consumer's context. */
	private static Object forFabric(ItemStack stack, ContainerItemContext context, Kind kind) {
		if (!enabled || stack == null || stack.isEmpty() || context == null) return null;
		Site site = new Site(stack, kind, ItemContexts.neo(context), context, ItemContexts.origin(context));
		return TransferPrecedence.answer(Ecosystem.FABRIC, site) == Answer.NEOFORGE ? site.found : null;
	}

	/** The single null result of ItemCapability.getCapability, after all native providers declined. */
	public static Object neoFallback(Object capability, Object rawStack, Object context) {
		if (!enabled || !(rawStack instanceof ItemStack stack) || stack.isEmpty() || !(context instanceof ItemAccess access)) return null;
		Kind kind;
		if (capability == Capabilities.Item.ITEM) kind = Kind.ITEM;
		else if (capability == Capabilities.Fluid.ITEM) kind = Kind.FLUID;
		else if (capability == Capabilities.Energy.ITEM) {
			if (fabricEnergy == null) return null;
			kind = Kind.ENERGY;
		} else return null;
		Site site = new Site(stack, kind, access, ItemContexts.fabric(access), ItemContexts.origin(access));
		// A NeoForge item: only Fabric's provider for exactly that item answers, never a generic Fabric view.
		Answer answer = TransferPrecedence.answer(Ecosystem.NEOFORGE, site);
		if (answer == null || answer == Answer.NEOFORGE) return null;
		return switch (kind) {
			case ITEM -> neoView(site.found, TransferResources.ITEMS);
			case FLUID -> neoView(site.found, TransferResources.FLUIDS);
			case ENERGY -> { FabricEnergy side = fabricEnergy; yield side == null ? null : side.view(site.found); }
		};
	}
	@SuppressWarnings("unchecked")
	private static <F, N extends Resource> ResourceHandler<N> neoView(Object storage, TransferCodec<F, N> codec) {
		return NativeTransferAdapters.neo((SlottedStorage<F>) storage, codec);
	}

	static Ecosystem owner(ItemStack stack) { return owner(stack.getItem()); }
	static Ecosystem owner(Item item) {
		Owner info = ownerInfo(item);
		return info == null ? null : info.ecosystem();
	}
	private static Owner ownerInfo(Item item) {
		Optional<Owner> known = OWNERS.get(item);
		if (known == null) {
			Optional<ResourceKey<Item>> key = BuiltInRegistries.ITEM.getResourceKey(item);
			if (key.isEmpty()) return null; // not registered (yet): decide again next time rather than caching a guess
			String namespace = key.get().identifier().getNamespace();
			Ecosystem ecosystem = TransferPrecedence.ownerOf(namespace, ModCatalog.everything());
			known = ecosystem == null ? Optional.empty() : Optional.of(new Owner(ecosystem, namespace));
			OWNERS.put(item, known);
		}
		return known.orElse(null);
	}

	/** One query: a stack, a kind, the consumer's context in both ecosystems' words, and what the answering side found. */
	private static final class Site implements TransferPrecedence.Site {
		final ItemStack stack;
		final Kind kind;
		final ItemAccess access;
		final ContainerItemContext context;
		final Object origin;
		final Owner ownerInfo;
		Object found;
		Site(ItemStack stack, Kind kind, ItemAccess access, ContainerItemContext context, Object origin) {
			this.stack = stack; this.kind = kind; this.access = access; this.context = context; this.origin = origin;
			this.ownerInfo = ItemTransferBridge.ownerInfo(stack.getItem());
		}
		public Ecosystem owner() { return ownerInfo == null ? null : ownerInfo.ecosystem(); }
		public boolean neo() {
			ItemCapability<?, ItemAccess> capability = switch (kind) {
				case ITEM -> Capabilities.Item.ITEM;
				case FLUID -> Capabilities.Fluid.ITEM;
				case ENERGY -> Capabilities.Energy.ITEM;
			};
			found = guarded(() -> capability.getCapability(stack, access));
			return found != null;
		}
		public boolean fabric(boolean generic) {
			found = guarded(() -> switch (kind) {
				case ITEM -> slotted(find(ItemStorage.ITEM, generic), "item");
				case FLUID -> slotted(find(FluidStorage.ITEM, generic), "fluid");
				case ENERGY -> { FabricEnergy side = fabricEnergy; yield side == null ? null : side.find(stack, context, generic); }
			});
			return found != null;
		}
		/** The full Fabric lookup, or only the provider Fabric has for exactly this item (TransferPrecedence decides). */
		private <A> A find(ItemApiLookup<A, ContainerItemContext> lookup, boolean generic) {
			if (generic) return lookup.find(stack, context);
			var provider = lookup.getProvider(stack.getItem());
			return provider == null ? null : provider.find(stack, context);
		}
		private Object slotted(Storage<?> storage, String what) {
			if (storage instanceof SlottedStorage<?>) return storage;
			if (storage != null && ownerInfo != null) {
				// Attribute to the item's owning mod, not the storage class's jar (Fabric's CombinedStorage and
				// EmptyItemFluidStorage live in fabric-transfer-api-v1). Unowned/vanilla items such as glass bottles
				// and water potions simply decline without degrading any mod.
				TransferIssues.reportForOwner("UNSLOTTED_STORAGE", storage, ownerInfo.modId(),
						"NeoForge's indexed " + what + " API cannot represent this Fabric item storage; cross-API transfer was not exposed");
			}
			return null;
		}
		private <T> T guarded(Supplier<T> lookup) {
			Set<Query> active = LOOKUPS.get();
			if (active.size() >= MAX_DEPTH * 2) return null;
			Query byStack = new Query(stack, kind);
			Query byOrigin = new Query(origin, kind);
			boolean distinctOrigin = origin != stack;
			if (!active.add(byStack)) return null;
			if (distinctOrigin && !active.add(byOrigin)) {
				active.remove(byStack);
				if (active.isEmpty()) LOOKUPS.remove();
				return null;
			}
			try { return lookup.get(); }
			finally {
				if (distinctOrigin) active.remove(byOrigin);
				active.remove(byStack);
				if (active.isEmpty()) LOOKUPS.remove();
			}
		}
	}
}
