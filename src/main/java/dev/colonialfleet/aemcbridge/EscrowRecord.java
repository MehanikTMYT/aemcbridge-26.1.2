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
 * The device's accounting of what it has taken out of ME, less releases, and what MineColonies
 * has accepted.
 *
 * <h2>The conservation identity</h2>
 * <pre>
 *   extracted == delivered + held()
 * </pre>
 * This identity balances within the record. It does not attest to the contents of another saved
 * inventory.
 *
 * <h2>Why {@code extracted} is capped at {@code needed}</h2>
 * {@link #remainingToExtract()} is what a retry is allowed to take. Because it is computed from the
 * persisted {@code extracted}, a retry after a crash can never re-take a quantity that is already
 * sitting in the escrow -- the duplication bug this record exists to prevent.
 *
 * @param key       the request this escrow belongs to, or {@code null} once the association has been
 *                  severed (see {@link RequestLifecycle#ESCROW_ORPHANED}).
 * @param prototype the exact item, count normalised to 1. Component identity is carried here.
 * @param needed    the full quantity the request asked for. Never changes for a given record.
 * @param extracted how many left ME for this request, minus items released from escrow.
 * @param delivered how many of those MineColonies has accepted.
 * @param state     where in the bridge lifecycle this record is.
 */
public record EscrowRecord(@Nullable RequestKey key,
        ItemStack prototype,
        int needed,
        int extracted,
        int delivered,
        int inFlight,
        RequestLifecycle state) {

    private static final String TAG_KEY = "requestKey";
    private static final String TAG_PROTOTYPE = "prototype";
    private static final String TAG_NEEDED = "needed";
    private static final String TAG_EXTRACTED = "extracted";
    private static final String TAG_DELIVERED = "delivered";
    private static final String TAG_IN_FLIGHT = "inFlight";
    private static final String TAG_STATE = "state";

    /**
     * The pre-Round-21 shape, kept so that every existing call site and test reads the same.
     * A record built this way has nothing in flight, which is the correct default for every
     * transition that is not a write-ahead.
     */
    public EscrowRecord(@Nullable RequestKey key, ItemStack prototype, int needed, int extracted,
            int delivered, RequestLifecycle state) {
        this(key, prototype, needed, extracted, delivered, 0, state);
    }

    public EscrowRecord {
        if (prototype == null || prototype.isEmpty()) {
            throw new IllegalArgumentException("an escrow record needs a non-empty prototype");
        }
        if (state == null) {
            throw new IllegalArgumentException("an escrow record needs a lifecycle state");
        }
        if (needed <= 0) {
            throw new IllegalArgumentException("needed must be positive, was " + needed);
        }
        if (extracted < 0 || delivered < 0) {
            throw new IllegalArgumentException("negative quantities are never valid: extracted="
                    + extracted + " delivered=" + delivered);
        }
        if (extracted > needed) {
            throw new IllegalArgumentException("extracted " + extracted
                    + " exceeds the requested quantity " + needed + "; this would be a duplication");
        }
        if (delivered > extracted) {
            throw new IllegalArgumentException("delivered " + delivered
                    + " exceeds extracted " + extracted + "; this would be an item out of nowhere");
        }
        if (inFlight < 0 || inFlight > extracted - delivered) {
            throw new IllegalArgumentException("inFlight " + inFlight
                    + " is not within the held quantity " + (extracted - delivered)
                    + "; a write-ahead marker can never promise more than is actually held");
        }
    }

    /** Opens a fresh record for a newly claimed request. */
    public static EscrowRecord open(RequestKey key, ItemStack prototype, int needed) {
        return new EscrowRecord(key, prototype.copyWithCount(1), needed, 0, 0, RequestLifecycle.DISCOVERED);
    }

    /** @return how many items this device is physically holding right now. */
    public int held() {
        return extracted - delivered;
    }

    /** @return how many more the bridge is still entitled to take out of the network. */
    public int remainingToExtract() {
        return state.mayExtractMore() ? needed - extracted : 0;
    }

    /** @return the escrowed items as a real stack, or {@link ItemStack#EMPTY} when holding nothing. */
    public ItemStack heldStack() {
        int held = held();
        return held <= 0 ? ItemStack.EMPTY : prototype.copyWithCount(held);
    }

    public EscrowRecord withState(RequestLifecycle next) {
        return new EscrowRecord(key, prototype, needed, extracted, delivered, next);
    }

    /**
     * Records an extraction that has already happened.
     *
     * @throws IllegalStateException if the amount would exceed what this record still permits. That
     *                               guard is the anti-double-extraction rule; it is an exception and
     *                               not a clamp because silently clamping would hide the bug that
     *                               produced the over-extraction.
     */
    public EscrowRecord withExtraction(int amount) {
        if (amount <= 0) {
            return this;
        }
        if (amount > remainingToExtract()) {
            throw new IllegalStateException("refusing to book an extraction of " + amount
                    + " when only " + remainingToExtract() + " remain for this request");
        }
        return new EscrowRecord(key, prototype, needed, extracted + amount, delivered,
                RequestLifecycle.EXTRACTED_TO_ESCROW);
    }

    /**
     * Marks a delivery as about to be attempted, before the destination is touched. A save that
     * contains this marker records an unknown outcome (see {@link RequestLifecycle#DELIVERY_IN_FLIGHT}).
     *
     * @throws IllegalStateException if more is marked in flight than is actually held.
     */
    public EscrowRecord beginDelivery(int amount) {
        if (amount <= 0) {
            return this;
        }
        if (amount > held()) {
            throw new IllegalStateException("refusing to mark " + amount
                    + " in flight when only " + held() + " are held");
        }
        // An orphaned record keeps its state: it has no request to deliver to any more.
        if (state == RequestLifecycle.ESCROW_ORPHANED) {
            return this;
        }
        return new EscrowRecord(key, prototype, needed, extracted, delivered, amount,
                RequestLifecycle.DELIVERY_IN_FLIGHT);
    }

    /**
     * Records a delivery that has already been accepted by MineColonies.
     * <p>
     * This clears any in-flight marker: once the real accepted count is known, the ambiguity the
     * marker existed to record is over.
     *
     * @throws IllegalStateException if the amount exceeds what is actually held.
     */
    public EscrowRecord withDelivery(int amount) {
        if (amount <= 0) {
            // The insert returned nothing, so the write-ahead marker is resolved as "did not land".
            // That is safe precisely because we KNOW it did not land -- we got the answer.
            return clearInFlight();
        }
        if (amount > held()) {
            throw new IllegalStateException("refusing to book a delivery of " + amount
                    + " when only " + held() + " are held");
        }
        int nextDelivered = delivered + amount;
        RequestLifecycle next = state == RequestLifecycle.ESCROW_ORPHANED
                ? RequestLifecycle.ESCROW_ORPHANED
                : (nextDelivered == extracted ? RequestLifecycle.DELIVERED : RequestLifecycle.EXTRACTED_TO_ESCROW);
        return new EscrowRecord(key, prototype, needed, extracted, nextDelivered, 0, next);
    }

    /** Drops an in-flight marker without booking anything, returning to the pre-attempt state. */
    private EscrowRecord clearInFlight() {
        if (inFlight == 0 && state != RequestLifecycle.DELIVERY_IN_FLIGHT) {
            return this;
        }
        RequestLifecycle next = state == RequestLifecycle.DELIVERY_IN_FLIGHT
                ? (delivered == 0 ? RequestLifecycle.EXTRACTED_TO_ESCROW
                        : (delivered == extracted ? RequestLifecycle.DELIVERED
                                : RequestLifecycle.EXTRACTED_TO_ESCROW))
                : state;
        return new EscrowRecord(key, prototype, needed, extracted, delivered, 0, next);
    }

    /**
     * If an in-flight marker was saved, the destination's accepted count is unknown. Preserve the
     * recorded remainder for manual recovery and never re-offer it to either inventory.
     */
    public EscrowRecord settleInFlightAfterCrash() {
        if (!state.needsCrashResolution()) {
            return this;
        }
        if (state == RequestLifecycle.DELIVERY_IN_FLIGHT && held() == 0) {
            return withState(RequestLifecycle.DELIVERED);
        }
        return orphan();
    }

    /**
     * Severs the link to a request and keeps the recorded remainder for manual recovery.
     */
    public EscrowRecord orphan() {
        return new EscrowRecord(null, prototype, needed, extracted, delivered,
                RequestLifecycle.ESCROW_ORPHANED);
    }

    /** Removes items from the escrow because they physically left the device. */
    public EscrowRecord withRelease(int amount) {
        if (amount <= 0) {
            return this;
        }
        if (amount > held()) {
            throw new IllegalStateException("refusing to release " + amount + " when only "
                    + held() + " are held");
        }
        // A release reduces both sides of the identity: the items are gone from the device and were
        // never delivered to MineColonies, so they must stop counting as extracted-and-outstanding.
        return new EscrowRecord(key, prototype, needed, extracted - amount, delivered, state);
    }

    public void save(ValueOutput output) {
        if (key != null) {
            key.save(output.child(TAG_KEY));
        }
        output.store(TAG_PROTOTYPE, ItemStack.CODEC, prototype);
        output.putInt(TAG_NEEDED, needed);
        output.putInt(TAG_EXTRACTED, extracted);
        output.putInt(TAG_DELIVERED, delivered);
        output.putInt(TAG_IN_FLIGHT, inFlight);
        output.putString(TAG_STATE, state.name());
    }

    /** @return the persisted record, or {@code null} when the input holds none or holds a broken one. */
    @Nullable
    public static EscrowRecord load(ValueInput input) {
        var prototype = input.read(TAG_PROTOTYPE, ItemStack.CODEC);
        if (prototype.isEmpty() || prototype.get().isEmpty()) {
            return null;
        }
        RequestKey key = input.child(TAG_KEY).map(RequestKey::load).orElse(null);
        int needed = input.getInt(TAG_NEEDED).orElse(0);
        int extracted = input.getInt(TAG_EXTRACTED).orElse(0);
        int delivered = input.getInt(TAG_DELIVERED).orElse(0);
        int inFlight = input.getInt(TAG_IN_FLIGHT).orElse(0);
        RequestLifecycle state = parseState(input.getString(TAG_STATE).orElse(null));
        if (needed <= 0 || extracted < 0 || delivered < 0 || extracted > needed || delivered > extracted) {
            // Refuse to resurrect a record that does not balance rather than trusting a corrupt file.
            return null;
        }
        if (state == RequestLifecycle.ESCROW_RETURN_PENDING) {
            if (extracted == delivered) {
                return null;
            }
            if (key != null || inFlight != 0) {
                // A return is eligible only once the request is detached and no delivery is pending.
                return new EscrowRecord(null, prototype.get(), needed, extracted, delivered,
                        RequestLifecycle.ESCROW_ORPHANED);
            }
        }
        if (inFlight < 0 || inFlight > extracted - delivered) {
            // A marker that promises more than is held is corrupt. Clamping rather than rejecting is
            // deliberate: the record itself still balances, and dropping it would throw away a real
            // escrow because one auxiliary field was wrong.
            inFlight = Math.max(0, Math.min(inFlight, extracted - delivered));
        }
        EscrowRecord loaded = new EscrowRecord(key, prototype.get(), needed, extracted, delivered,
                inFlight, state);
        return loaded.settleInFlightAfterCrash();
    }

    private static RequestLifecycle parseState(@Nullable String name) {
        if (name == null) {
            return RequestLifecycle.ESCROW_ORPHANED;
        }
        try {
            return RequestLifecycle.valueOf(name);
        } catch (IllegalArgumentException unknown) {
            // An unknown state from a newer build: assume the most conservative one, which keeps the
            // items and refuses to extract anything further.
            return RequestLifecycle.ESCROW_ORPHANED;
        }
    }
}
