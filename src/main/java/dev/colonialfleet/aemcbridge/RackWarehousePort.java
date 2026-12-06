/*
 * AE2 MineColonies Bridge
 * Copyright (c) 2026 Colonial & AE Fleet
 *
 * This library is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Lesser General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 *
 * Clean-room implementation.
 */
package dev.colonialfleet.aemcbridge;

import com.minecolonies.api.colony.buildings.workerbuildings.IWareHouse;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.item.ItemResource;
import net.neoforged.neoforge.transfer.transaction.Transaction;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

import java.util.ArrayList;
import java.util.List;

/**
 * Binds {@link WarehousePort} to the storage blocks a MineColonies Warehouse registers.
 * <p>
 * The path is deliberately the boring, public one: {@code IWareHouse} is an
 * {@code api.colony.buildings.IBuilding}, which is an {@code IBuildingContainer}, which publishes
 * {@code getContainers()} as a list of positions; each position is read through the standard NeoForge
 * item capability. No MineColonies {@code core.*} class is touched, no slot-count heuristic guesses
 * at a special aggregate handler, and no request-system state is ever written.
 *
 * <h2>Simulation: why the probe is a pure read and NOT an aborted transaction</h2>
 * 26.1.2's transfer API replaced the old {@code simulate} boolean with transactions, and the obvious
 * translation of "simulate" is "insert into a root transaction and close it without committing".
 * Rounds 19 and 20 did exactly that. <b>Against a real MineColonies Warehouse that is not safe</b>, and
 * Round 21 measured it:
 * <ul>
 *   <li>{@code MinecoloniesTileEntities.RACK} publishes {@code Capabilities.Item.BLOCK} through
 *       {@code IItemHandlerCapProvider.getItemResourceHandlerCap}
 *       ({@code MineColonies.java:239-244}), i.e. through
 *       {@code LegacyItemHandlerResourceAdapter}. That adapter is a correct
 *       {@code SnapshotJournal}: it takes a slot snapshot before mutating, so the <em>items</em> do
 *       roll back.</li>
 *   <li>But the handler underneath is {@code AbstractTileEntityRack.RackInventory}, whose
 *       {@code insertItem(slot, stack, false)} additionally calls {@code updateWarehouseIfAvailable},
 *       which calls either {@code IRequestManager.onColonyUpdate(...)} -- reaching
 *       {@code manager.reassignRequest(...)} and {@code onRequestCancelledDirectly(...)} -- or
 *       {@code IBuilding.overruleNextOpenRequestWithStack(...)}, which calls
 *       {@code IRequestManager.overruleRequest(...)}.</li>
 *   <li>None of those request-graph transitions is registered with any {@code SnapshotJournal}, so
 *       aborting the transaction cannot undo them. Worse, the rollback itself goes through
 *       {@code RackInventory.setStackInSlot}, which fires {@code updateWarehouseIfAvailable} a
 *       <em>second</em> time.</li>
 * </ul>
 * A "simulated" insert therefore mutated the colony's request graph twice per probe. The fix is not
 * to make the rack transactional -- that is MineColonies' to make, and is recorded as a core-change
 * request rather than patched here -- but to stop asking a mutating question. {@link #simulateInsert}
 * now answers from the {@code ResourceHandler} query surface only
 * ({@code size}/{@code getResource}/{@code getAmountAsLong}/{@code getCapacityAsLong}/{@code isValid}),
 * every one of which is a plain read in {@code LegacyItemHandlerResourceAdapter} (lines 74-101) and
 * in {@code ItemStackHandler}. No transaction is opened, so nothing can be rolled back and nothing
 * needs to be.
 * <p>
 * NeoForge warns that {@code getCapacityAsLong} "may overestimate the actual allowed amount" and that
 * "the only way to know if a handler will accept a resource, is to try to insert it". That is
 * accepted deliberately: the probe is a <em>hint</em> used to decide whether to touch AE2 at all, and
 * {@link #insert} returns the authoritative accepted count. A probe that promised too much costs one
 * escrowed retry; a probe that mutates costs a corrupted colony. Only the second is unrecoverable.
 */
public final class RackWarehousePort implements WarehousePort {

    private final ServerLevel level;
    private final IWareHouse warehouse;

    public RackWarehousePort(ServerLevel level, IWareHouse warehouse) {
        this.level = level;
        this.warehouse = warehouse;
    }

    private List<ResourceHandler<ItemResource>> handlers() {
        List<ResourceHandler<ItemResource>> found = new ArrayList<>();
        List<BlockPos> containers = warehouse.getContainers();
        if (containers == null) {
            return found;
        }
        for (BlockPos pos : containers) {
            ResourceHandler<ItemResource> handler =
                    level.getCapability(Capabilities.Item.BLOCK, pos, null);
            if (handler != null) {
                found.add(handler);
            }
        }
        return found;
    }

    /**
     * {@inheritDoc}
     *
     * <p><b>Hard invariant: this method never mutates anything.</b> It opens no transaction, calls no
     * {@code insert}/{@code extract}, and touches only the read half of {@code ResourceHandler}.
     * Calling it once and calling it a hundred times leave the world in exactly the same state -- see
     * the class comment for why that had to be made structural rather than merely intended.
     */
    @Override
    public long simulateInsert(ItemStack prototype, long amount) {
        if (prototype == null || prototype.isEmpty() || amount <= 0) {
            return 0;
        }
        ItemResource resource = ItemResource.of(prototype);
        long wanted = Math.min(amount, Integer.MAX_VALUE);
        long room = 0;

        for (ResourceHandler<ItemResource> handler : handlers()) {
            int size = handler.size();
            for (int index = 0; index < size; index++) {
                room += roomAt(handler, index, resource);
                if (room >= wanted) {
                    return wanted;
                }
            }
        }
        return room;
    }

    /**
     * How many more of {@code resource} index {@code index} could hold, read-only.
     * <p>
     * The three cases are kept explicit rather than folded into a capacity subtraction because
     * {@code getCapacityAsLong} reports the capacity <em>for the queried resource</em> irrespective of
     * what is actually sitting in the index. Subtracting the stored amount without first checking that
     * the stored resource is the same one would count a slot full of something else as free space.
     */
    private static long roomAt(ResourceHandler<ItemResource> handler, int index, ItemResource resource) {
        if (!handler.isValid(index, resource)) {
            return 0;
        }
        long capacity = handler.getCapacityAsLong(index, resource);
        if (capacity <= 0) {
            return 0;
        }
        ItemResource present = handler.getResource(index);
        if (present.isEmpty()) {
            return capacity;
        }
        // ItemResource.equals is ItemStack.isSameItemSameComponents, so a renamed or differently
        // enchanted stack correctly does NOT count as room for the plain one.
        if (!present.equals(resource)) {
            return 0;
        }
        return Math.max(0, capacity - handler.getAmountAsLong(index));
    }

    /**
     * {@inheritDoc}
     *
     * <p>This is the only method in the class that opens a transaction, and it commits it
     * unconditionally -- including when nothing at all was accepted. That is deliberate. Aborting is
     * not free against a MineColonies rack: the abort path runs
     * {@code LegacyItemHandlerResourceAdapter.revertToSnapshot} -&gt;
     * {@code RackInventory.setStackInSlot} -&gt; {@code updateWarehouseIfAvailable}, i.e. another
     * un-rollbackable request-graph transition. Committing a zero-acceptance transaction changes
     * nothing (no slot was written, so no side effect fired either) and is strictly cheaper than
     * abandoning one.
     * <p>
     * The count returned here -- not the earlier probe -- is what the escrow is decremented by, so an
     * over-optimistic probe can only ever cost a retry, never an item.
     */
    @Override
    public long insert(ItemStack prototype, long amount) {
        try (Transaction transaction = Transaction.openRoot()) {
            long accepted = distribute(prototype, amount, transaction);
            transaction.commit();
            return accepted;
        }
    }

    /**
     * Offers the item to each of the Warehouse's handlers in turn and reports the total accepted.
     * <p>
     * The running {@code remaining} counter is what keeps the pass honest: each handler is visited
     * once, and every acceptance immediately reduces what is still on offer, so capacity can never be
     * counted twice within a pass.
     */
    private long distribute(ItemStack prototype, long amount, TransactionContext transaction) {
        if (prototype == null || prototype.isEmpty() || amount <= 0) {
            return 0;
        }
        List<ResourceHandler<ItemResource>> handlers = handlers();
        if (handlers.isEmpty()) {
            return 0;
        }

        ItemResource resource = ItemResource.of(prototype);
        long remaining = Math.min(amount, Integer.MAX_VALUE);
        long accepted = 0;

        for (ResourceHandler<ItemResource> handler : handlers) {
            if (remaining <= 0) {
                break;
            }
            int placed = handler.insert(resource, (int) remaining, transaction);
            if (placed <= 0) {
                continue;
            }
            accepted += placed;
            remaining -= placed;
        }
        return accepted;
    }
}
