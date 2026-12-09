package net.forbric.kernel.transfer;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

import com.mojang.serialization.Codec;

import net.fabricmc.fabric.api.transfer.v1.context.ContainerItemContext;
import net.fabricmc.fabric.api.transfer.v1.fluid.FluidStorage;
import net.fabricmc.fabric.api.transfer.v1.fluid.FluidVariant;
import net.fabricmc.fabric.api.transfer.v1.fluid.base.EmptyItemFluidStorage;
import net.fabricmc.fabric.api.transfer.v1.item.ContainerStorage;
import net.fabricmc.fabric.api.transfer.v1.item.ItemStorage;
import net.fabricmc.fabric.api.transfer.v1.item.ItemVariant;
import net.fabricmc.fabric.api.transfer.v1.storage.SlottedStorage;
import net.fabricmc.fabric.api.transfer.v1.storage.Storage;
import net.fabricmc.fabric.api.transfer.v1.storage.base.CombinedStorage;
import net.fabricmc.fabric.api.transfer.v1.storage.base.SingleVariantItemStorage;
import net.fabricmc.fabric.api.transfer.v1.storage.base.SingleVariantStorage;
import net.fabricmc.fabric.api.transfer.v1.transaction.Transaction;
import net.forbric.api.Ecosystem;
import net.forbric.api.ModCatalog;
import net.forbric.kernel.runtime.transfer.ItemContexts;
import net.forbric.kernel.runtime.transfer.TransferIssues;
import net.minecraft.SharedConstants;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.transfer.ItemAccessResourceHandler;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.access.ItemAccess;
import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.neoforged.neoforge.transfer.energy.ItemAccessEnergyHandler;
import net.neoforged.neoforge.transfer.fluid.FluidResource;
import net.neoforged.neoforge.transfer.item.ItemAccessItemHandler;
import net.neoforged.neoforge.transfer.item.ItemResource;
import net.neoforged.neoforge.transfer.item.VanillaContainerWrapper;
import team.reborn.energy.api.EnergyStorage;
import team.reborn.energy.api.base.SimpleEnergyItem;

/**
 * Item-held stores across ecosystems, on the real game: NeoForge's patched Minecraft bootstrapped in the scenario's own
 * loader (GameStandIns), real items registered under a Fabric mod's and a NeoForge mod's namespace, each with providers of
 * its own ecosystem's standard kinds (Fabric's SingleVariantItemStorage, Team Reborn Energy's SimpleEnergyItem,
 * NeoForge's ItemAccessResourceHandler family), real inventories (SimpleContainer, seen through NeoForge's
 * VanillaContainerWrapper and Fabric's ContainerStorage), and the real transaction engines with the kernel's pairing
 * hooks. Each consumer asks only its own ecosystem's public API, exactly as a mod would; whatever answers across the
 * ecosystems is the kernel's doing.
 *
 * <p>The kernel's capability fallbacks and bridges are applied and installed as KernelBoot and KernelTransferInterop do
 * when the transfer APIs are present -- whichever of them this kernel has (ItemTransferBridgeTest's loader), so a kernel
 * without the item bridge runs the same scenarios and shows what it does without.
 */
public final class ItemTransferScenarios {
	private ItemTransferScenarios() { }
	static final long BUCKET = 81000;
	static final String FABRIC_MOD = "forbrictestfabric", NEO_MOD = "forbrictestneo";
	static DataComponentType<Long> droplets;
	static DataComponentType<Integer> millibuckets, energy, sticks;
	static Item fabricCell, fabricEmptyCell, fabricCombinedEmpty, fabricRequery, fabricSameHolderRequery, fabricBattery, fabricSatchel, fabricPlain, neoTank, neoBattery, neoPouch, neoPlain;
	static int sameHolderRequeryCalls;
	static final List<TransferIssues.Issue> ISSUES = new ArrayList<>();
	private static boolean booted;

	private static void eq(long wanted, long actual, String what) { if (wanted != actual) throw new AssertionError(what + ": " + wanted + " != " + actual); }
	private static void yes(boolean value, String what) { if (!value) throw new AssertionError(what); }
	private static void closed() {
		yes(!Transaction.isOpen(), "a Fabric transaction was left open");
		yes(net.neoforged.neoforge.transfer.transaction.Transaction.getCurrentOpenedTransaction() == null, "a NeoForge transaction was left open");
	}
	private static net.neoforged.neoforge.transfer.transaction.Transaction neoRoot() { return net.neoforged.neoforge.transfer.transaction.Transaction.openRoot(); }

	/** A Fabric mod's fluid cell: water, up to a bucket, in a component of its own (Fabric's standard item storage). */
	static final class Cell extends SingleVariantItemStorage<FluidVariant> {
		Cell(ContainerItemContext context) { super(context); }
		@Override protected FluidVariant getBlankResource() { return FluidVariant.blank(); }
		@Override protected FluidVariant getResource(ItemVariant item) { return getAmount(item) == 0 ? FluidVariant.blank() : FluidVariant.of(Fluids.WATER); }
		@Override protected long getAmount(ItemVariant item) { Long amount = item.getComponents().get(droplets); return amount == null ? 0 : amount; }
		@Override protected long getCapacity(FluidVariant fluid) { return BUCKET; }
		@Override protected boolean canInsert(FluidVariant fluid) { return fluid.isOf(Fluids.WATER); }
		@Override protected ItemVariant getUpdatedVariant(ItemVariant item, FluidVariant fluid, long amount) {
			var patch = net.minecraft.core.component.DataComponentPatch.builder();
			if (amount == 0) patch.remove(droplets); else patch.set(droplets, amount);
			return item.withComponents(patch.build());
		}
	}
	/** A Fabric mod's satchel: up to 64 sticks, in a component of its own (Fabric's standard item storage). */
	static final class Satchel extends SingleVariantItemStorage<ItemVariant> {
		Satchel(ContainerItemContext context) { super(context); }
		@Override protected ItemVariant getBlankResource() { return ItemVariant.blank(); }
		@Override protected ItemVariant getResource(ItemVariant item) { return getAmount(item) == 0 ? ItemVariant.blank() : ItemVariant.of(Items.STICK); }
		@Override protected long getAmount(ItemVariant item) { Integer amount = item.getComponents().get(sticks); return amount == null ? 0 : amount; }
		@Override protected long getCapacity(ItemVariant item) { return 64; }
		@Override protected boolean canInsert(ItemVariant item) { return item.isOf(Items.STICK) && !item.hasComponents(); }
		@Override protected ItemVariant getUpdatedVariant(ItemVariant item, ItemVariant content, long amount) {
			var patch = net.minecraft.core.component.DataComponentPatch.builder();
			if (amount == 0) patch.remove(sticks); else patch.set(sticks, (int) amount);
			return item.withComponents(patch.build());
		}
	}
	/** A NeoForge mod's tank item: water, up to 1000 mB, through NeoForge's standard item-access handler. */
	static final class Tank extends ItemAccessResourceHandler<FluidResource> {
		Tank(ItemAccess access) { super(access, 1); }
		@Override protected FluidResource getResourceFrom(ItemResource item, int index) { return getAmountFrom(item, index) == 0 ? FluidResource.EMPTY : FluidResource.of(Fluids.WATER); }
		@Override protected int getAmountFrom(ItemResource item, int index) { Integer amount = item.get(millibuckets); return amount == null ? 0 : amount; }
		@Override protected ItemResource update(ItemResource item, int index, FluidResource fluid, int amount) {
			return amount == 0 ? item.without(millibuckets) : item.with(millibuckets, amount);
		}
		@Override public boolean isValid(int index, FluidResource fluid) { return fluid.getFluid() == Fluids.WATER; }
		@Override protected int getCapacity(int index, FluidResource fluid) { return 1000; }
	}
	/** One of Fabric's generic item fallbacks, the way its container and bucket views answer: for any item it is asked about. */
	static final class Generic extends SingleVariantStorage<FluidVariant> {
		Generic() { variant = FluidVariant.of(Fluids.LAVA); amount = BUCKET; }
		@Override protected FluidVariant getBlankVariant() { return FluidVariant.blank(); }
		@Override protected long getCapacity(FluidVariant fluid) { return BUCKET; }
	}

	static void boot() throws Exception { boot(true); }
	static void boot(boolean withReborn) throws Exception {
		ISSUES.clear();
		var reset = TransferIssues.class.getDeclaredMethod("resetForTests");
		reset.setAccessible(true);
		reset.invoke(null);
		if (booted) return;
		booted = true;
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
		droplets = DataComponentType.<Long>builder().persistent(Codec.LONG).build();
		millibuckets = DataComponentType.<Integer>builder().persistent(Codec.INT).build();
		energy = DataComponentType.<Integer>builder().persistent(Codec.INT).build();
		sticks = DataComponentType.<Integer>builder().persistent(Codec.INT).build();
		// Registered as mods register theirs: in the item registry's registration window.
		@SuppressWarnings("unchecked") MappedRegistry<Item> registry = (MappedRegistry<Item>) BuiltInRegistries.ITEM;
		registry.unfreeze(false);
		Field holders = MappedRegistry.class.getDeclaredField("unregisteredIntrusiveHolders");
		holders.setAccessible(true);
		holders.set(registry, new IdentityHashMap<>());
		fabricCell = item(FABRIC_MOD, "cell");
		fabricEmptyCell = item(FABRIC_MOD, "empty_cell");
		fabricCombinedEmpty = item(FABRIC_MOD, "combined_empty");
		fabricRequery = item(FABRIC_MOD, "requery");
		fabricSameHolderRequery = item(FABRIC_MOD, "same_holder_requery");
		fabricBattery = item(FABRIC_MOD, "battery");
		fabricSatchel = item(FABRIC_MOD, "satchel");
		fabricPlain = item(FABRIC_MOD, "plain");
		neoTank = item(NEO_MOD, "tank");
		neoBattery = item(NEO_MOD, "battery");
		neoPouch = item(NEO_MOD, "pouch");
		neoPlain = item(NEO_MOD, "plain");
		registry.freeze();
		BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(VanillaRegistries.createLookup()).forEach(DataComponentInitializers.PendingComponents::apply);
		ModCatalog.publish(List.of(mod(Ecosystem.FABRIC, FABRIC_MOD), mod(Ecosystem.NEOFORGE, NEO_MOD)));
		TransferIssues.setReporter(ISSUES::add);
		// Each mod's own providers, in its own ecosystem's API.
		FluidStorage.ITEM.registerForItems((stack, context) -> new Cell(context), fabricCell);
		FluidStorage.ITEM.registerForItems((stack, context) -> new EmptyItemFluidStorage(context, fabricCell, Fluids.WATER, BUCKET), fabricEmptyCell);
		FluidStorage.combinedItemApiProvider(fabricCombinedEmpty).register(context -> new EmptyItemFluidStorage(context, fabricCell, Fluids.WATER, BUCKET));
		ItemStorage.ITEM.registerForItems((stack, context) -> {
			ItemStack fresh = context.getItemVariant().toStack();
			Capabilities.Item.ITEM.getCapability(fresh, ItemAccess.forStack(fresh));
			return null;
		}, fabricRequery);
		ItemStorage.ITEM.registerForItems((stack, context) -> {
			sameHolderRequeryCalls++;
			ItemStack fresh = context.getItemVariant().toStack();
			Capabilities.Item.ITEM.getCapability(fresh, ItemContexts.neo(context));
			return null;
		}, fabricSameHolderRequery);
		EnergyStorage.ITEM.registerForItems((stack, context) -> SimpleEnergyItem.createStorage(context, 1000, 100, 100), fabricBattery);
		ItemStorage.ITEM.registerForItems((stack, context) -> new Satchel(context), fabricSatchel);
		Constructor<RegisterCapabilitiesEvent> event = RegisterCapabilitiesEvent.class.getDeclaredConstructor();
		event.setAccessible(true);
		RegisterCapabilitiesEvent capabilities = event.newInstance();
		capabilities.registerItem(Capabilities.Fluid.ITEM, (stack, access) -> new Tank(access), neoTank);
		capabilities.registerItem(Capabilities.Energy.ITEM, (stack, access) -> new ItemAccessEnergyHandler(access, energy, 1000, 100, 100), neoBattery);
		capabilities.registerItem(Capabilities.Item.ITEM, (stack, access) -> new ItemAccessItemHandler(access, DataComponents.CONTAINER, 4), neoPouch);
		FluidStorage.ITEM.registerFallback((stack, context) -> new Generic());
		// The kernel's bridges, as KernelTransferInterop installs them: whichever this kernel has.
		install("BlockTransferBridge", "install");
		install("ItemTransferBridge", "install");
		if (withReborn) {
			install("RebornEnergyBridge", "install");
			install("RebornEnergyBridge", "installItems");
		}
	}
	private static Item item(String namespace, String path) {
		ResourceKey<Item> key = ResourceKey.create(Registries.ITEM, Identifier.fromNamespaceAndPath(namespace, path));
		return Registry.register(BuiltInRegistries.ITEM, key, new Item(new Item.Properties().setId(key)));
	}
	private static ModCatalog.Entry mod(Ecosystem ecosystem, String id) { return new ModCatalog.Entry(ecosystem, id, id, "1", "", List.of(), id + ".jar", "", ""); }
	private static void install(String bridge, String method) throws Exception {
		Class<?> type;
		try { type = Class.forName("net.forbric.kernel.runtime.transfer." + bridge); }
		catch (ClassNotFoundException absent) { return; }
		java.lang.reflect.Method install;
		try { install = type.getMethod(method); }
		catch (NoSuchMethodException absent) { return; }
		install.invoke(null);
	}

	private static ItemStack cell(long amount, int count) { ItemStack stack = new ItemStack(fabricCell, count); if (amount > 0) stack.set(droplets, amount); return stack; }
	private static ItemStack tank(int amount) { ItemStack stack = new ItemStack(neoTank); if (amount > 0) stack.set(millibuckets, amount); return stack; }
	private static long dropletsIn(ItemStack stack) { Long amount = stack.get(droplets); return amount == null ? 0 : amount; }
	private static int millibucketsIn(ItemStack stack) { Integer amount = stack.get(millibuckets); return amount == null ? 0 : amount; }
	/** NeoForge's way to name an item in an inventory slot. */
	private static ItemAccess neoAccess(SimpleContainer inventory, int slot) { return ItemAccess.forHandlerIndex(VanillaContainerWrapper.of(inventory), slot); }
	/** Fabric's. */
	private static ContainerItemContext fabricContext(SimpleContainer inventory, int slot) { return ContainerItemContext.ofSingleSlot(ContainerStorage.of(inventory, null).getSlot(slot)); }
	private static final FluidResource WATER() { return FluidResource.of(Fluids.WATER); }
	private static long count(ItemContainerContents contents, Item item) {
		return contents == null ? 0 : contents.nonEmptyItemCopyStream().filter(stack -> stack.is(item)).mapToLong(ItemStack::getCount).sum();
	}

	/** A NeoForge consumer (a machine's fluid slot, a bucket-style interaction) reads, simulates, drains and fills a Fabric mod's cell. */
	public static void neoForgeConsumerOfAFabricCell() throws Exception {
		boot();
		SimpleContainer inventory = new SimpleContainer(2);
		inventory.setItem(0, cell(500 * 81, 1));
		ResourceHandler<FluidResource> tank = Capabilities.Fluid.ITEM.getCapability(inventory.getItem(0), neoAccess(inventory, 0));
		yes(tank != null, "NeoForge's Capabilities.Fluid.ITEM found nothing on a Fabric mod's fluid cell");
		eq(1, tank.size(), "slots");
		yes(tank.getResource(0).getFluid() == Fluids.WATER, "the cell's fluid reads as water");
		eq(500, tank.getAmountAsLong(0), "mB in the cell");
		eq(1000, tank.getCapacityAsLong(0, WATER()), "capacity in mB");
		for (int i = 0; i < 3; i++) {
			try (var simulation = neoRoot()) { eq(200, tank.extract(0, WATER(), 200, simulation), "simulated drain"); }
			eq(500 * 81, dropletsIn(inventory.getItem(0)), "a simulation changed the cell");
			closed();
		}
		try (var root = neoRoot()) {
			eq(200, tank.extract(0, WATER(), 200, root), "drain");
			try (var child = net.neoforged.neoforge.transfer.transaction.Transaction.open(root)) { eq(100, tank.extract(0, WATER(), 100, child), "nested drain"); }
			eq(300 * 81, dropletsIn(inventory.getItem(0)), "the aborted child was not rolled back");
			root.commit();
		}
		eq(300 * 81, dropletsIn(inventory.getItem(0)), "the committed drain");
		closed();
		try (var root = neoRoot()) { eq(700, tank.insert(0, WATER(), 1000, root), "fill to capacity"); root.commit(); }
		eq(BUCKET, dropletsIn(inventory.getItem(0)), "the filled cell");
		eq(1, inventory.getItem(0).getCount(), "cells in the slot");
		yes(inventory.getItem(1).isEmpty(), "something overflowed");
		closed();
	}

	/** A stack of two full cells drained by one bucket: one cell is exchanged, and every cell and droplet is accounted for. */
	public static void neoForgeConsumerExchangesOneCellOfAStack() throws Exception {
		boot();
		SimpleContainer inventory = new SimpleContainer(2);
		inventory.setItem(0, cell(BUCKET, 2));
		ResourceHandler<FluidResource> tank = Capabilities.Fluid.ITEM.getCapability(inventory.getItem(0), neoAccess(inventory, 0));
		yes(tank != null, "NeoForge's Capabilities.Fluid.ITEM found nothing on a stack of Fabric cells");
		eq(1000, tank.getAmountAsLong(0), "a cell's own content, as Fabric reports it");
		try (var root = neoRoot()) { eq(1000, tank.extract(0, WATER(), 1000, root), "drain one bucket"); root.commit(); }
		eq(1, inventory.getItem(0).getCount(), "full cells left in the slot");
		eq(BUCKET, dropletsIn(inventory.getItem(0)), "the full cell's content");
		eq(1, inventory.getItem(1).getCount(), "the emptied cell went where the holder had room");
		yes(inventory.getItem(1).is(fabricCell), "the emptied cell is a cell");
		eq(0, dropletsIn(inventory.getItem(1)), "the emptied cell's content");
		closed();
	}

	/** A Fabric consumer (a pipe, a Fabric machine) reads and drains a NeoForge mod's tank item, in Fabric's own transactions. */
	public static void fabricConsumerOfANeoForgeTank() throws Exception {
		boot();
		SimpleContainer inventory = new SimpleContainer(1);
		inventory.setItem(0, tank(500));
		Storage<FluidVariant> storage = FluidStorage.ITEM.find(inventory.getItem(0), fabricContext(inventory, 0));
		yes(storage != null, "Fabric's FluidStorage.ITEM found nothing on a NeoForge mod's tank item");
		yes(!(storage instanceof Generic), "Fabric's generic fallback answered for a NeoForge item before the item's own capability");
		yes(storage instanceof SlottedStorage<?>, "the bridged tank is slotted");
		var slot = ((SlottedStorage<FluidVariant>) storage).getSlot(0);
		yes(slot.getResource().isOf(Fluids.WATER), "the tank's fluid reads as water");
		eq(500 * 81, slot.getAmount(), "droplets in the tank");
		FluidVariant water = FluidVariant.of(Fluids.WATER);
		try (Transaction simulation = Transaction.openOuter()) { eq(200 * 81, storage.extract(water, 200 * 81, simulation), "simulated drain"); }
		eq(500, millibucketsIn(inventory.getItem(0)), "a simulation changed the tank");
		try (Transaction root = Transaction.openOuter()) {
			eq(200 * 81, storage.extract(water, 200 * 81, root), "drain");
			try (Transaction child = root.openNested()) { eq(81, storage.extract(water, 100, child), "a sub-millibucket request moves whole millibuckets only"); }
			root.commit();
		}
		eq(300, millibucketsIn(inventory.getItem(0)), "the committed drain");
		closed();
	}

	/**
	 * The owner decides among foreign providers, as for placed blocks: Fabric's generic item fallbacks never speak for a
	 * NeoForge item to a NeoForge consumer, and a Fabric consumer reaches a NeoForge item's own capability before them.
	 */
	public static void fabricsGenericFallbacksNeverSpeakForANeoForgeItem() throws Exception {
		boot();
		ItemStack neoPlainStack = new ItemStack(neoPlain), fabricPlainStack = new ItemStack(fabricPlain), stick = new ItemStack(Items.STICK);
		yes(Capabilities.Fluid.ITEM.getCapability(neoPlainStack, ItemAccess.forStack(neoPlainStack)) == null,
				"Fabric's generic view answered a NeoForge consumer for a NeoForge item with no store of its own");
		for (ItemStack other : List.of(fabricPlainStack, stick)) {
			ResourceHandler<FluidResource> generic = Capabilities.Fluid.ITEM.getCapability(other, ItemAccess.forStack(other));
			yes(generic != null && generic.getResource(0).getFluid() == Fluids.LAVA, "Fabric's generic view stopped answering for " + other);
		}
		ItemStack tankStack = tank(250);
		Storage<FluidVariant> own = FluidStorage.ITEM.find(tankStack, ContainerItemContext.withConstant(tankStack));
		yes(own != null && !(own instanceof Generic) && ((SlottedStorage<FluidVariant>) own).getSlot(0).getAmount() == 250 * 81,
				"a Fabric consumer got Fabric's generic view of a NeoForge tank instead of the tank: " + own);
		yes(FluidStorage.ITEM.find(neoPlainStack, ContainerItemContext.withConstant(neoPlainStack)) instanceof Generic,
				"Fabric's generic fallback stopped answering a Fabric consumer where NeoForge has nothing");
		// The guard ItemCapability opens with is untouched: an empty slot holds nothing, though Fabric's generic view answers anything.
		yes(Capabilities.Fluid.ITEM.getCapability(ItemStack.EMPTY, neoAccess(new SimpleContainer(1), 0)) == null, "an empty stack holds something");
		closed();
	}

	/** Batteries: a Team Reborn Energy item charged by NeoForge, a NeoForge item charged by Reborn, and one drained into the other. */
	public static void energyCrossesInBatteriesBothWays() throws Exception {
		boot();
		SimpleContainer inventory = new SimpleContainer(2);
		inventory.setItem(0, new ItemStack(fabricBattery));
		inventory.setItem(1, new ItemStack(neoBattery));
		EnergyHandler fabricBatteryView = Capabilities.Energy.ITEM.getCapability(inventory.getItem(0), neoAccess(inventory, 0));
		yes(fabricBatteryView != null, "NeoForge's Capabilities.Energy.ITEM found nothing on a Team Reborn Energy battery");
		eq(1000, fabricBatteryView.getCapacityAsLong(), "capacity");
		try (var simulation = neoRoot()) { eq(100, fabricBatteryView.insert(150, simulation), "simulated charge, limited by the battery"); }
		eq(0, SimpleEnergyItem.getStoredEnergyUnchecked(inventory.getItem(0)), "a simulation charged the battery");
		try (var root = neoRoot()) { eq(100, fabricBatteryView.insert(150, root), "charge"); root.commit(); }
		eq(100, SimpleEnergyItem.getStoredEnergyUnchecked(inventory.getItem(0)), "the charged Reborn battery");
		closed();
		EnergyStorage neoBatteryView = EnergyStorage.ITEM.find(inventory.getItem(1), fabricContext(inventory, 1));
		yes(neoBatteryView != null, "Team Reborn Energy's EnergyStorage.ITEM found nothing on a NeoForge battery");
		try (Transaction root = Transaction.openOuter()) { eq(60, neoBatteryView.insert(60, root), "charge"); root.commit(); }
		eq(60, inventory.getItem(1).getOrDefault(energy, 0), "the charged NeoForge battery");
		closed();
		try (var root = neoRoot()) {
			EnergyHandler from = Capabilities.Energy.ITEM.getCapability(inventory.getItem(0), neoAccess(inventory, 0));
			EnergyHandler to = Capabilities.Energy.ITEM.getCapability(inventory.getItem(1), neoAccess(inventory, 1));
			int moved = from.extract(100, root);
			eq(100, moved, "drained from the Reborn battery");
			eq(moved, to.insert(moved, root), "charged into the NeoForge battery");
			root.commit();
		}
		eq(0, SimpleEnergyItem.getStoredEnergyUnchecked(inventory.getItem(0)), "the drained Reborn battery");
		eq(160, inventory.getItem(1).getOrDefault(energy, 0), "the NeoForge battery");
		closed();
	}

	/** Items in containers: a NeoForge consumer fills a Fabric mod's satchel, a Fabric consumer fills a NeoForge mod's pouch. */
	public static void itemsCrossInContainersBothWays() throws Exception {
		boot();
		SimpleContainer inventory = new SimpleContainer(2);
		inventory.setItem(0, new ItemStack(fabricSatchel));
		inventory.setItem(1, new ItemStack(neoPouch));
		ResourceHandler<ItemResource> satchel = Capabilities.Item.ITEM.getCapability(inventory.getItem(0), neoAccess(inventory, 0));
		yes(satchel != null, "NeoForge's Capabilities.Item.ITEM found nothing on a Fabric mod's satchel");
		eq(1, satchel.size(), "slots in the satchel");
		try (var root = neoRoot()) { eq(0, satchel.insert(ItemResource.of(Items.DIRT), 5, root), "the satchel's own filter still decides"); }
		try (var root = neoRoot()) { eq(5, satchel.insert(ItemResource.of(Items.STICK), 5, root), "sticks put in the satchel"); root.commit(); }
		eq(5, inventory.getItem(0).getOrDefault(sticks, 0), "sticks in the satchel");
		closed();
		Storage<ItemVariant> pouch = ItemStorage.ITEM.find(inventory.getItem(1), fabricContext(inventory, 1));
		yes(pouch instanceof SlottedStorage<?>, "Fabric's ItemStorage.ITEM found no slotted storage on a NeoForge pouch: " + pouch);
		eq(4, ((SlottedStorage<ItemVariant>) pouch).getSlotCount(), "slots in the pouch");
		try (Transaction simulation = Transaction.openOuter()) { eq(7, pouch.insert(ItemVariant.of(Items.STICK), 7, simulation), "simulated fill"); }
		eq(0, count(inventory.getItem(1).get(DataComponents.CONTAINER), Items.STICK), "a simulation filled the pouch");
		try (Transaction root = Transaction.openOuter()) { eq(7, pouch.insert(ItemVariant.of(Items.STICK), 7, root), "fill"); root.commit(); }
		eq(7, count(inventory.getItem(1).get(DataComponents.CONTAINER), Items.STICK), "sticks in the pouch");
		closed();
	}

	/** Nothing in either ecosystem holds anything for dirt: both consumers get nothing, and neither lookup recurses into the other. */
	public static void aStoreNeitherSideHasIsAbsentBothWays() throws Exception {
		boot();
		ItemStack dirt = new ItemStack(Items.DIRT);
		yes(Capabilities.Item.ITEM.getCapability(dirt, ItemAccess.forStack(dirt)) == null, "NeoForge found an item store in dirt");
		yes(ItemStorage.ITEM.find(dirt, ContainerItemContext.withConstant(dirt)) == null, "Fabric found an item store in dirt");
		yes(Capabilities.Energy.ITEM.getCapability(dirt, ItemAccess.forStack(dirt)) == null, "NeoForge found energy in dirt");
		yes(EnergyStorage.ITEM.find(dirt, ContainerItemContext.withConstant(dirt)) == null, "Reborn found energy in dirt");
		closed();
	}

	/**
	 * Fabric's insertion-only empty cell (and a combined provider wrapping one) has no slot NeoForge's indexed handler
	 * could show: reported under the item's owning mod (not fabric-transfer-api-v1), not exposed.
	 */
	public static void anUnslottedFabricItemStorageIsReportedNotExposed() throws Exception {
		boot();
		ItemStack empty = new ItemStack(fabricEmptyCell);
		yes(FluidStorage.ITEM.find(empty, ContainerItemContext.withConstant(empty)) instanceof EmptyItemFluidStorage, "the fixture's Fabric provider");
		yes(Capabilities.Fluid.ITEM.getCapability(empty, ItemAccess.forStack(empty)) == null, "an unslotted Fabric storage was shown as an indexed handler");
		yes(ISSUES.stream().anyMatch(issue -> issue.code().equals("UNSLOTTED_STORAGE")
						&& issue.providerClass().equals(EmptyItemFluidStorage.class.getName())
						&& FABRIC_MOD.equals(issue.ownerModId())),
				"the unslotted storage was not attributed to the item's owning mod: " + ISSUES);
		ItemStack combined = new ItemStack(fabricCombinedEmpty);
		yes(FluidStorage.ITEM.find(combined, ContainerItemContext.withConstant(combined)) instanceof CombinedStorage<?, ?>, "the combined fixture provider");
		yes(Capabilities.Fluid.ITEM.getCapability(combined, ItemAccess.forStack(combined)) == null, "an unslotted combined storage was exposed");
		yes(ISSUES.stream().anyMatch(issue -> issue.code().equals("UNSLOTTED_STORAGE")
						&& issue.providerClass().equals(CombinedStorage.class.getName())
						&& FABRIC_MOD.equals(issue.ownerModId())),
				"the combined unslotted storage was not attributed to the item's owning mod: " + ISSUES);
		closed();
	}

	/**
	 * Vanilla glass bottles and water potions are answered in Fabric by GENERAL_COMBINED_PROVIDER with an unslotted
	 * CombinedStorage. Because vanilla items have no owning mod (owner == null), declining to expose them to NeoForge
	 * must not emit UNSLOTTED_STORAGE or blame fabric-transfer-api-v1.
	 */
	public static void vanillaBottlesAndWaterPotionsDeclineSilently() throws Exception {
		boot();
		ItemStack glassBottle = new ItemStack(Items.GLASS_BOTTLE);
		ItemStack waterPotion = PotionContents.createItemStack(Items.POTION, Potions.WATER);
		yes(FluidStorage.ITEM.find(glassBottle, ContainerItemContext.withConstant(glassBottle)) instanceof CombinedStorage<?, ?>,
				"Fabric's combined provider should answer for glass bottle");
		yes(FluidStorage.ITEM.find(waterPotion, ContainerItemContext.withConstant(waterPotion)) instanceof CombinedStorage<?, ?>,
				"Fabric's combined provider should answer for water potion");
		yes(Capabilities.Fluid.ITEM.getCapability(glassBottle, ItemAccess.forStack(glassBottle)) == null,
				"unslotted glass bottle storage should not be exposed");
		yes(Capabilities.Fluid.ITEM.getCapability(waterPotion, ItemAccess.forStack(waterPotion)) == null,
				"unslotted water potion storage should not be exposed");
		yes(ISSUES.isEmpty(), "vanilla bottles/potions must not report UNSLOTTED_STORAGE: " + ISSUES);
		yes(ISSUES.stream().noneMatch(issue -> CombinedStorage.class.getName().equals(issue.providerClass())),
				"CombinedStorage must not be reported as a provider issue: " + ISSUES);
		closed();
	}

	/**
	 * A Fabric provider that rebuilds a fresh ItemStack via ContainerItemContext.getItemVariant().toStack() and
	 * re-queries NeoForge's capability must terminate cleanly without StackOverflowError: immediately when the
	 * underlying holder identity matches, and within the depth cap even when a brand-new ItemAccess is created.
	 */
	public static void aProviderRequeryingWithAFreshStackDoesNotRecurse() throws Exception {
		boot();
		sameHolderRequeryCalls = 0;
		ItemStack sameHolder = new ItemStack(fabricSameHolderRequery);
		yes(Capabilities.Item.ITEM.getCapability(sameHolder, ItemAccess.forStack(sameHolder)) == null,
				"same-holder fresh-stack recursion should terminate with null");
		eq(1, sameHolderRequeryCalls, "origin identity should stop re-entry on the first hop");
		ItemStack requery = new ItemStack(fabricRequery);
		yes(Capabilities.Item.ITEM.getCapability(requery, ItemAccess.forStack(requery)) == null,
				"fresh-stack + fresh-access recursion should terminate with null");
		closed();
	}

	/** When Team Reborn Energy is not installed, Capabilities.Energy.ITEM declines before creating a Site or context adapter. */
	public static void energyQueryWithoutRebornReturnsNullBeforeAllocatingSite() throws Exception {
		boot(false);
		ItemStack battery = new ItemStack(fabricBattery);
		yes(Capabilities.Energy.ITEM.getCapability(battery, ItemAccess.forStack(battery)) == null,
				"energy capability must be null without Reborn");
		Class<?> bridge = Class.forName("net.forbric.kernel.runtime.transfer.ItemTransferBridge");
		Field owners = bridge.getDeclaredField("OWNERS");
		owners.setAccessible(true);
		yes(!((java.util.Map<?, ?>) owners.get(null)).containsKey(fabricBattery),
				"neoFallback should return null before allocating Site / looking up owner when fabricEnergy is null");
		closed();
	}
}
