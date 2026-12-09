package net.forbric.kernel.runtime.transfer;

import java.util.List;
import java.util.Objects;

import net.fabricmc.fabric.api.transfer.v1.context.ContainerItemContext;
import net.fabricmc.fabric.api.transfer.v1.item.ItemVariant;
import net.fabricmc.fabric.api.transfer.v1.storage.StoragePreconditions;
import net.fabricmc.fabric.api.transfer.v1.storage.base.SingleSlotStorage;
import net.fabricmc.fabric.api.transfer.v1.transaction.Transaction;
import net.fabricmc.fabric.api.transfer.v1.transaction.TransactionContext;
import net.neoforged.neoforge.transfer.TransferPreconditions;
import net.neoforged.neoforge.transfer.access.ItemAccess;
import net.neoforged.neoforge.transfer.item.ItemResource;

/**
 * Where an item-held store lives, in each ecosystem's words: NeoForge's {@link ItemAccess} and Fabric's
 * {@link ContainerItemContext}, each presented as the other. A store inside an item (a tank, a cell, a battery, a
 * backpack) changes by having its item exchanged for an updated one, so the context is the only thing it writes through.
 *
 * <p>The two contracts line up operation for operation: the current item and its count, {@code extract} from the slot
 * the item is in, {@code insert} into that slot first and anywhere else the holder allows after, and {@code exchange}
 * (take some of the current item, put the same count of another back, all or nothing). Each operation runs in a REAL
 * nested transaction of the context's own engine, opened under the peer of the caller's current transaction
 * ({@link PairedTransactions}), and commits into it: nothing moves outside the caller's scope, an abort restores the
 * holder through its own journal, and a result outside [0, request] is refused before the nested scope commits, so it is
 * rolled back.
 *
 * <p>What does not line up, and what is done instead: NeoForge's access has no main-slot-only insertion and no
 * overflow-only insertion, so both are its {@code insert} (the main slot first, then elsewhere: nothing is created or
 * lost, an item may only land in the holder's next free place). It has no extra slots, so a Fabric view lists none. A
 * Fabric count beyond an int is asked of NeoForge as {@code Integer.MAX_VALUE}; the rest is never moved.
 *
 * <p>Our own view of a context unwraps to that context, so a query that crosses twice never stacks adapters.
 */
public final class ItemContexts {
	private ItemContexts() { }
	private enum Op { INSERT, EXTRACT, EXCHANGE }

	/** A Fabric context over a NeoForge item access; our own NeoForge view of a Fabric context unwraps to that context. */
	public static ContainerItemContext fabric(ItemAccess access) {
		Objects.requireNonNull(access);
		if (access instanceof FromFabric own) return own.context;
		return new FromNeo(access);
	}
	/** A NeoForge item access over a Fabric context; our own Fabric view of a NeoForge access unwraps to that access. */
	public static ItemAccess neo(ContainerItemContext context) {
		Objects.requireNonNull(context);
		if (context instanceof FromNeo own) return own.access;
		return new FromFabric(context);
	}
	/** The underlying holder behind an access: unwraps our Fabric adapter to the original ContainerItemContext. */
	static Object origin(ItemAccess access) { return access instanceof FromFabric own ? own.context : access; }
	/** The underlying holder behind a context: unwraps our NeoForge adapter to the original ItemAccess. */
	static Object origin(ContainerItemContext context) { return context instanceof FromNeo own ? own.access : context; }
	private static void validResult(long moved, long request, Object holder) {
		if (moved < 0 || moved > request) {
			throw new IllegalStateException("Item holder " + holder.getClass().getName() + " returned an invalid amount: " + moved + "/" + request);
		}
	}

	/** Fabric's view of a NeoForge item access. */
	private static final class FromNeo implements ContainerItemContext {
		final ItemAccess access;
		private final SingleSlotStorage<ItemVariant> main = new MainSlot();
		FromNeo(ItemAccess access) { this.access = access; }
		@Override public SingleSlotStorage<ItemVariant> getMainSlot() { return main; }
		@Override public List<SingleSlotStorage<ItemVariant>> getAdditionalSlots() { return List.of(); }
		@Override public long insertOverflow(ItemVariant item, long maximum, TransactionContext transaction) {
			StoragePreconditions.notBlankNotNegative(item, maximum);
			return move(Op.INSERT, item, maximum, transaction);
		}
		@Override public ItemVariant getItemVariant() { return TransferResources.ITEMS.toFabric(access.getResource()); }
		@Override public long getAmount() {
			if (access.getResource().isEmpty()) throw new IllegalStateException("Amount may not be queried when the current item variant is blank.");
			return access.getAmount();
		}
		@Override public long insert(ItemVariant item, long maximum, TransactionContext transaction) {
			StoragePreconditions.notBlankNotNegative(item, maximum);
			return move(Op.INSERT, item, maximum, transaction);
		}
		@Override public long extract(ItemVariant item, long maximum, TransactionContext transaction) {
			StoragePreconditions.notBlankNotNegative(item, maximum);
			return move(Op.EXTRACT, item, maximum, transaction);
		}
		@Override public long exchange(ItemVariant item, long maximum, TransactionContext transaction) {
			StoragePreconditions.notBlankNotNegative(item, maximum);
			return move(Op.EXCHANGE, item, maximum, transaction);
		}
		private long move(Op op, ItemVariant item, long maximum, TransactionContext context) {
			if (maximum == 0) return 0;
			ItemResource resource = TransferResources.ITEMS.toNeo(item);
			int request = (int) Math.min(Integer.MAX_VALUE, maximum);
			var parent = PairedTransactions.neo(context);
			try (var transaction = net.neoforged.neoforge.transfer.transaction.Transaction.open(parent)) {
				int moved = switch (op) {
					case INSERT -> access.insert(resource, request, transaction);
					case EXTRACT -> access.extract(resource, request, transaction);
					case EXCHANGE -> access.exchange(resource, request, transaction);
				};
				validResult(moved, request, access);
				transaction.commit();
				return moved;
			}
		}
		/** The slot the item is in. NeoForge's access cannot keep an insertion to that slot alone; see the class comment. */
		private final class MainSlot implements SingleSlotStorage<ItemVariant> {
			@Override public boolean isResourceBlank() { return access.getResource().isEmpty(); }
			@Override public ItemVariant getResource() { return getItemVariant(); }
			@Override public long getAmount() { return isResourceBlank() ? 0 : access.getAmount(); }
			@Override public long getCapacity() { return Math.max(getAmount(), access.getResource().getMaxStackSize()); }
			@Override public long insert(ItemVariant item, long maximum, TransactionContext transaction) {
				StoragePreconditions.notBlankNotNegative(item, maximum);
				return move(Op.INSERT, item, maximum, transaction);
			}
			@Override public long extract(ItemVariant item, long maximum, TransactionContext transaction) {
				StoragePreconditions.notBlankNotNegative(item, maximum);
				return move(Op.EXTRACT, item, maximum, transaction);
			}
		}
	}

	/** NeoForge's view of a Fabric item context. */
	private static final class FromFabric implements ItemAccess {
		final ContainerItemContext context;
		FromFabric(ContainerItemContext context) { this.context = context; }
		@Override public ItemResource getResource() { return TransferResources.ITEMS.toNeo(context.getItemVariant()); }
		@Override public int getAmount() {
			return context.getItemVariant().isBlank() ? 0 : (int) Math.min(Integer.MAX_VALUE, context.getAmount());
		}
		@Override public int insert(ItemResource resource, int maximum, net.neoforged.neoforge.transfer.transaction.TransactionContext transaction) {
			TransferPreconditions.checkNonEmptyNonNegative(resource, maximum);
			return move(Op.INSERT, resource, maximum, transaction);
		}
		@Override public int extract(ItemResource resource, int maximum, net.neoforged.neoforge.transfer.transaction.TransactionContext transaction) {
			TransferPreconditions.checkNonEmptyNonNegative(resource, maximum);
			return move(Op.EXTRACT, resource, maximum, transaction);
		}
		@Override public int exchange(ItemResource resource, int maximum, net.neoforged.neoforge.transfer.transaction.TransactionContext transaction) {
			TransferPreconditions.checkNonEmptyNonNegative(resource, maximum);
			return move(Op.EXCHANGE, resource, maximum, transaction);
		}
		private int move(Op op, ItemResource resource, int maximum, net.neoforged.neoforge.transfer.transaction.TransactionContext neoContext) {
			if (maximum == 0) return 0;
			ItemVariant item = TransferResources.ITEMS.toFabric(resource);
			TransactionContext parent = PairedTransactions.fabric(neoContext);
			try (Transaction transaction = parent.openNested()) {
				long moved = switch (op) {
					case INSERT -> context.insert(item, maximum, transaction);
					case EXTRACT -> context.extract(item, maximum, transaction);
					case EXCHANGE -> context.exchange(item, maximum, transaction);
				};
				validResult(moved, maximum, context);
				transaction.commit();
				return (int) moved;
			}
		}
	}
}
