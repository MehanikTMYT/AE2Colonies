package com.ae2colonies.util;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.item.ItemResource;
import net.neoforged.neoforge.transfer.transaction.SnapshotJournal;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

/**
 * PORT(26.1): exposes a 1.21.1-style {@link IItemHandler} as the transactional item capability.
 * <p>
 * Inside a transaction every insert/extract is only simulated on the handler and journaled; the real operations run
 * once the root transaction commits, and an aborted transaction simply drops them. This is the deferred side-effect
 * approach of AE2's InsertionOnlyResourceHandlerWithJournal, needed here because the terminal's slots are a view of
 * ME storage and cannot be rolled back by rewriting stacks.
 * <p>
 * Limitation: simulations inside one transaction do not see the operations journaled earlier in it. Callers move one
 * stack per transaction, so this matches the old simulate-then-execute contract of IItemHandler.
 */
public final class DeferredItemHandlerResource extends SnapshotJournal<List<DeferredItemHandlerResource.Op>>
        implements ResourceHandler<ItemResource> {

    record Op(int slot, ItemStack stack, boolean insert) {
    }

    private final IItemHandler handler;
    private List<Op> pending = List.of();

    public DeferredItemHandlerResource(IItemHandler handler) {
        this.handler = handler;
    }

    @Override
    public int size() {
        return handler.getSlots();
    }

    @Override
    public ItemResource getResource(int index) {
        return ItemResource.of(handler.getStackInSlot(index));
    }

    @Override
    public long getAmountAsLong(int index) {
        return handler.getStackInSlot(index).getCount();
    }

    @Override
    public long getCapacityAsLong(int index, ItemResource resource) {
        return handler.getSlotLimit(index);
    }

    @Override
    public boolean isValid(int index, ItemResource resource) {
        return !resource.isEmpty() && handler.isItemValid(index, resource.toStack());
    }

    @Override
    public int insert(int index, ItemResource resource, int amount, TransactionContext transaction) {
        if (amount <= 0 || resource.isEmpty() || index < 0 || index >= handler.getSlots()) {
            return 0;
        }
        ItemStack remainder = handler.insertItem(index, resource.toStack(amount), true);
        int inserted = amount - remainder.getCount();
        if (inserted > 0) {
            journal(transaction, new Op(index, resource.toStack(inserted), true));
        }
        return inserted;
    }

    @Override
    public int extract(int index, ItemResource resource, int amount, TransactionContext transaction) {
        if (amount <= 0 || resource.isEmpty() || index < 0 || index >= handler.getSlots()
                || !resource.matches(handler.getStackInSlot(index))) {
            return 0;
        }
        ItemStack simulated = handler.extractItem(index, amount, true);
        if (simulated.isEmpty() || !resource.matches(simulated)) {
            return 0;
        }
        journal(transaction, new Op(index, simulated.copy(), false));
        return simulated.getCount();
    }

    private void journal(TransactionContext transaction, Op op) {
        updateSnapshots(transaction);
        List<Op> next = new ArrayList<>(pending);
        next.add(op);
        pending = next;
    }

    @Override
    protected List<Op> createSnapshot() {
        return pending;
    }

    @Override
    protected void revertToSnapshot(List<Op> snapshot) {
        pending = snapshot;
    }

    @Override
    protected void onRootCommit(List<Op> originalState) {
        List<Op> ops = pending;
        pending = List.of();
        for (Op op : ops) {
            if (op.insert()) {
                handler.insertItem(op.slot(), op.stack().copy(), false);
            } else {
                handler.extractItem(op.slot(), op.stack().getCount(), false);
            }
        }
    }
}
