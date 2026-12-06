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
 * The single persisted fact that makes the bridge crash-safe: what this device has irreversibly
 * taken out of an ME network, and how much of it has since been accepted by MineColonies.
 *
 * <h2>The conservation identity</h2>
 * <pre>
 *   extracted == delivered + held()
 * </pre>
 * This is checked in the compact constructor, so an {@code EscrowRecord} that violates it cannot be
 * constructed -- not by a transition, not by a load from disk, not by a test. Every crash boundary
 * therefore restores a record that still balances, which is precisely the invariant the round is
 * about: items in flight are never zero and never two.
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
 * @param extracted how many have irreversibly left the ME network for this request.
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
     * Marks a delivery as ABOUT to be attempted, before the destination is touched.
     * <p>
     * This is the write-ahead half of the at-most-once rule. The caller must persist the record
     * returned here <em>before</em> calling the destination, so that a crash during the insert leaves
     * a record that says "a delivery of {@code inFlight} may have landed" instead of one that says
     * "still holding, please retry". See {@link RequestLifecycle#DELIVERY_IN_FLIGHT}.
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
     * Settles an in-flight marker found on disk after a restart, by <em>quarantining</em> it.
     *
     * <h2>Round 22 changed what this does, and the reason is a fact about Minecraft, not a preference</h2>
     * Round 21 resolved the marker as "assume it was delivered". That is what destroyed items in the
     * {@code C3-inverse} window: this escrow is a <em>number</em> ({@link #held()}), not a container,
     * so crediting {@code inFlight} to {@code delivered} does not move anything -- it makes the
     * quantity cease to exist. Nothing is left to drop when the block breaks, to retry, or even to
     * count.
     *
     * <h2>Why the marker cannot legitimately be on disk at all</h2>
     * {@code BridgeJournal.persistNow()} is wired to {@code BlockEntity.setChanged()}
     * ({@code BridgeBlockEntity:132}), and {@code setChanged()} performs no I/O: it reaches
     * {@code Level.blockEntityChanged} -&gt; {@code LevelChunk.markUnsaved()}, which only raises a
     * flag ({@code Level.java:866-870}, {@code LevelChunk.java:178-184}). The bytes are written later,
     * by the chunk-save pass, through {@code SerializableChunkData:398} -&gt;
     * {@code LevelChunk.getBlockEntityNbtForSaving:459} -&gt; {@code saveWithFullMetadata}, on the
     * server thread. The write-ahead, the insert and the booking are straight-line code inside one
     * server tick ({@code BridgeLifecycleService:235-243}), and no chunk save can interleave with
     * them. So by the time any {@code saveAdditional} runs, this record has already advanced past
     * {@code DELIVERY_IN_FLIGHT}.
     * <p>
     * A record that nevertheless comes off disk in this state is therefore an <b>anomaly</b>: a
     * corrupted or hand-edited region file, a torn save, or a downgraded world. It is not a normal
     * crash boundary, and "silently destroy the player's items" is never the right answer to an
     * anomaly.
     *
     * <h2>What quarantine guarantees</h2>
     * <ul>
     *   <li>the held quantity is preserved exactly -- {@code extracted} and {@code delivered} are
     *       untouched, so {@link #held()} still reports the real number and
     *       {@code BridgeBlockEntity.preRemoveSideEffects} still drops it;</li>
     *   <li>the request association is severed ({@code key = null}), so the quantity can never be
     *       credited to the request, and no false acknowledgement is possible;</li>
     *   <li>{@link RequestLifecycle#ESCROW_ORPHANED} is not in {@code mayExtractMore()}, so nothing
     *       further is ever taken out of the ME network for it;</li>
     *   <li>{@code BridgeLifecycleService} routes an orphaned record to {@code SupplyStatus
     *       .ESCROW_ORPHANED} and never re-offers it to a destination, so the bridge itself cannot
     *       duplicate the delivery.</li>
     * </ul>
     * The residual ambiguity -- whether the anomalous insert had landed -- is handed to an operator
     * as visible, physical items in a device, instead of being silently resolved in the one direction
     * that annihilates them.
     *
     * @return the quarantined record, or {@code this} when there was nothing in flight.
     */
    public EscrowRecord settleInFlightAfterCrash() {
        if (state != RequestLifecycle.DELIVERY_IN_FLIGHT || inFlight <= 0) {
            return this;
        }
        if (held() <= 0) {
            // Nothing is actually held, so there is nothing to preserve and nothing to lose. Clear
            // the marker and keep the record's own accounting exactly as it stands.
            return new EscrowRecord(key, prototype, needed, extracted, delivered, 0,
                    delivered == extracted ? RequestLifecycle.DELIVERED
                            : RequestLifecycle.EXTRACTED_TO_ESCROW);
        }
        return new EscrowRecord(null, prototype, needed, extracted, delivered, 0,
                RequestLifecycle.ESCROW_ORPHANED);
    }

    /**
     * Severs the link to a request that no longer exists, keeping every held item.
     * <p>
     * This is what cancellation does. It cannot destroy items, and it cannot credit them to the dead
     * request either, because the key is dropped in the same step.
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
        if (inFlight < 0 || inFlight > extracted - delivered) {
            // A marker that promises more than is held is corrupt. Clamping rather than rejecting is
            // deliberate: the record itself still balances, and dropping it would throw away a real
            // escrow because one auxiliary field was wrong.
            inFlight = Math.max(0, Math.min(inFlight, extracted - delivered));
        }
        EscrowRecord loaded = new EscrowRecord(key, prototype.get(), needed, extracted, delivered,
                inFlight, state);
        // THE recovery rule. A record that was written ahead of an insert and then survived a crash
        // is settled here, once, at the moment it comes off disk -- so no later code path can see an
        // ambiguous record and be tempted to retry it.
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
