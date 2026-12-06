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

import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;

import org.jetbrains.annotations.Nullable;

/**
 * One device's persisted record of the single request it is currently servicing.
 *
 * <h2>One at a time, on purpose</h2>
 * A device holds at most one {@link EscrowRecord}. That is not a simplification that happens to be
 * easy -- it is what makes the conservation argument checkable by inspection: there is exactly one
 * quantity in flight, it is written to disk before it is acted on, and no second request can start
 * while it is outstanding. A queue would multiply the crash boundaries by the queue depth for no
 * benefit this round needs.
 *
 * <h2>Idempotency</h2>
 * Every mutator is expressed as "book what already happened", never "do something". A duplicate
 * callback therefore cannot advance the accounting twice: {@link #claim} for the key that is already
 * active is a no-op that returns {@code false}, and {@link #bookDelivery} refuses to book more than
 * is held. The journal is the arbiter, and it is the same object before and after a restart because
 * it is reconstructed from the same bytes.
 */
public final class BridgeJournal {

    private static final String TAG_RECORD = "record";

    @Nullable
    private EscrowRecord record;

    /**
     * How this journal makes a write durable, supplied by whoever owns it.
     * <p>
     * The journal deliberately does not know what it is attached to. In the world that is a
     * {@code BlockEntity} and durability means {@code setChanged()} plus flagging the chunk; in a
     * test it is a counter or a byte array. Keeping it as a hook is what lets the write-ahead
     * ordering be tested for real instead of being asserted about.
     */
    @FunctionalInterface
    public interface Durability {
        void persist();

        /** The default for a journal nobody has claimed: nothing to flush. */
        Durability NONE = () -> {
        };
    }

    private Durability durability = Durability.NONE;

    /** Installs the durability hook. Called once by the owning block entity. */
    public void setDurability(Durability durability) {
        this.durability = durability == null ? Durability.NONE : durability;
    }

    /**
     * Flushes the current record, so that what follows is safe to crash during.
     * <p>
     * Called immediately after {@link #beginDelivery} and never anywhere else: this is the only point
     * in the flow where the next operation is irreversible <em>and</em> happens outside the bridge.
     */
    public void persistNow() {
        durability.persist();
    }

    /** @return the active record, or {@code null} when this device is idle. */
    @Nullable
    public EscrowRecord record() {
        return record;
    }

    /** @return whether the device is currently committed to a request or holding items. */
    public boolean isBusy() {
        return record != null;
    }

    /** @return whether a brand-new request may be claimed right now. */
    public boolean isIdle() {
        return record == null;
    }

    /** @return the request currently being serviced, or {@code null}. */
    @Nullable
    public RequestKey activeKey() {
        return record == null ? null : record.key();
    }

    /** @return the items physically held by this device. */
    public ItemStack heldStack() {
        return record == null ? ItemStack.EMPTY : record.heldStack();
    }

    /** @return how many items this device is physically holding. */
    public int held() {
        return record == null ? 0 : record.held();
    }

    /**
     * Claims a request for this device.
     *
     * @return {@code true} when the claim was taken, {@code false} when the device was already busy.
     *         Re-claiming the key that is already active also returns {@code false}: seeing the same
     *         request twice must not restart it, and that is the duplicate-discovery guard.
     */
    public boolean claim(RequestKey key, ItemStack prototype, int needed) {
        if (record != null) {
            return false;
        }
        record = EscrowRecord.open(key, prototype, needed);
        return true;
    }

    /** Marks that the AE2 side has been consulted for the active request. */
    public void markAeChecked() {
        requireRecord();
        if (record.state() == RequestLifecycle.DISCOVERED) {
            record = record.withState(RequestLifecycle.AE_CHECKED);
        }
    }

    /** @return how many more items may legitimately be extracted for the active request. */
    public int remainingToExtract() {
        return record == null ? 0 : record.remainingToExtract();
    }

    /**
     * Books an extraction that has already been performed against the ME network.
     *
     * @throws IllegalStateException when no request is active or the amount would exceed what the
     *                               request still permits.
     */
    public void bookExtraction(int amount) {
        requireRecord();
        record = record.withExtraction(amount);
    }

    /**
     * Write-ahead: marks {@code amount} as about to be handed to the destination.
     * <p>
     * The caller must persist the journal after this and before touching the destination. Everything
     * this buys is described on {@link RequestLifecycle#DELIVERY_IN_FLIGHT}: it turns the one crash
     * window that could duplicate an item into one that is detected on load and settled once.
     */
    public void beginDelivery(int amount) {
        requireRecord();
        record = record.beginDelivery(amount);
    }

    /**
     * Books a delivery MineColonies has already accepted, clearing any write-ahead marker.
     *
     * @throws IllegalStateException when no request is active or more is booked than is held.
     */
    public void bookDelivery(int amount) {
        requireRecord();
        record = record.withDelivery(amount);
    }

    /** Books items that physically left the device without reaching MineColonies. */
    public void bookRelease(int amount) {
        requireRecord();
        record = record.withRelease(amount);
        if (record.held() == 0 && record.key() == null) {
            record = null;
        }
    }

    /**
     * Severs the association with a request that no longer exists, keeping every held item.
     * <p>
     * When nothing is held this simply closes the record, because there is then nothing that could
     * be lost or double-credited.
     */
    public void orphan() {
        if (record == null) {
            return;
        }
        if (record.held() == 0) {
            record = null;
            return;
        }
        record = record.orphan();
    }

    /**
     * Closes a finished request.
     *
     * @throws IllegalStateException if items are still held. Closing with a non-empty escrow would be
     *                               exactly the item loss this class exists to prevent.
     */
    public void reconcile() {
        if (record == null) {
            return;
        }
        if (record.held() > 0) {
            throw new IllegalStateException("refusing to reconcile while " + record.held()
                    + " items are still escrowed");
        }
        record = null;
    }

    /** Takes everything held, closing the record if that leaves it empty and unassociated. */
    public ItemStack takeHeld() {
        if (record == null) {
            return ItemStack.EMPTY;
        }
        ItemStack held = record.heldStack();
        if (held.isEmpty()) {
            return ItemStack.EMPTY;
        }
        bookRelease(held.getCount());
        return held;
    }

    public void save(ValueOutput output) {
        if (record != null) {
            record.save(output.child(TAG_RECORD));
        }
    }

    public void load(ValueInput input) {
        record = input.child(TAG_RECORD).map(EscrowRecord::load).orElse(null);
    }

    /**
     * Adopts a bare escrow stack persisted by the Round 19 format, which had no request association
     * and no extraction accounting.
     * <p>
     * The result is an orphaned record: the items are preserved and collectable, and the bridge will
     * never credit them to any request, because it genuinely does not know which request they were
     * for. Guessing would be worse than admitting it.
     */
    public void adoptLegacyEscrow(ItemStack legacy) {
        if (legacy == null || legacy.isEmpty() || record != null) {
            return;
        }
        int count = legacy.getCount();
        record = new EscrowRecord(null, legacy.copyWithCount(1), count, count, 0,
                RequestLifecycle.ESCROW_ORPHANED);
    }

    private void requireRecord() {
        if (record == null) {
            throw new IllegalStateException("no request is active on this device");
        }
    }
}
