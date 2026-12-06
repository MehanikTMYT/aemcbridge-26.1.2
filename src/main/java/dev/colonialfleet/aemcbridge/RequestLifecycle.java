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

/**
 * The bridge-side lifecycle of one serviced request.
 *
 * <h2>These are the bridge's states, not MineColonies' states</h2>
 * MineColonies owns {@code RequestState} and this enum deliberately does not mirror it. A request is
 * {@code IN_PROGRESS} from the colony's point of view for the whole time the bridge is working, and
 * the colony neither knows nor should know which of the steps below the bridge has reached. What
 * these states describe is solely <em>how much the bridge has irreversibly moved so far</em>, which
 * is the only thing a crash can leave inconsistent.
 *
 * <h2>The ordering is the safety argument</h2>
 * The escrow accounting in {@link EscrowRecord} is written before each irreversible step is
 * <em>reported</em> and read back after every load, so at any crash boundary the persisted state
 * says exactly how many items the device is holding. No state permits a second extraction for a
 * quantity already extracted.
 */
public enum RequestLifecycle {

    /** A request with a usable persistent identity has been found and claimed by this device. */
    DISCOVERED,

    /** The AE2 network has been consulted: the exact key, the stored count and the permission. */
    AE_CHECKED,

    /**
     * Items have really left the ME network and are held by this device. This is the only state in
     * which a crash can leave the device holding items whose destination has not yet accepted them.
     */
    EXTRACTED_TO_ESCROW,

    /**
     * A delivery has been <em>written ahead</em> and may or may not have physically landed.
     *
     * <h2>Why this state has to exist</h2>
     * The bridge's escrow is a number on disk; a delivery is a mutation of somebody else's inventory.
     * Those two writes cannot be made atomic from here. Without a marker, the only persisted states
     * are "holding N" and "delivered N", and a crash in between leaves "holding N" on disk while the
     * Warehouse physically already has the N. Resuming from that record retries the delivery and the
     * colony receives the items <b>twice</b>. Round 21 measured exactly that
     * ({@code Round21CrashBoundaryTest} case C3).
     *
     * <h2>Round 22: this marker is an in-tick invariant, not a durable state</h2>
     * Round 21 wrote the paragraph above believing that {@code persistNow()} put these bytes on disk.
     * It does not. The hook is {@code BlockEntity.setChanged()} ({@code BridgeBlockEntity:132}),
     * which performs no I/O at all -- it reaches {@code Level.blockEntityChanged}
     * ({@code Level.java:866-870}) and then {@code LevelChunk.markUnsaved()}
     * ({@code LevelChunk.java:178-184}), both of which only raise a flag. The actual serialisation
     * happens later, in the chunk-save pass, at {@code SerializableChunkData:398} ->
     * {@code LevelChunk.getBlockEntityNbtForSaving:459} -> {@code saveWithFullMetadata}.
     * <p>
     * The write-ahead, the insert and the booking are straight-line code on the server thread inside
     * one tick ({@code BridgeLifecycleService:235-243}); no chunk save can interleave with them.
     * Therefore <b>this state never reaches disk through the normal flow</b>, and neither the
     * duplication window it was built for nor the loss window it created is reachable in a running
     * game. Both were artefacts of a test model that treated the bridge journal and the destination
     * rack as independent durability domains, when in fact both are chunk NBT written by the same
     * world save -- together with the ME cell the items came from.
     *
     * <h2>What the marker is still worth</h2>
     * It keeps the in-tick accounting honest (a quantity is never simultaneously "held" and "being
     * handed over"), and it gives the loader a recognisable signature for an <em>anomalous</em>
     * record -- a corrupt, torn or hand-edited save. Round 22 resolves that signature by
     * quarantining the quantity rather than assuming it landed: see
     * {@link EscrowRecord#settleInFlightAfterCrash()}. Quarantine preserves the items, refuses to
     * credit them to the request, and refuses to extract or deliver anything more for it, so neither
     * a silent loss nor a bridge-performed duplication is possible.
     *
     * <h2>Why no MineColonies fact could have settled it instead</h2>
     * {@code IRequest.getDeliveries()} is the closest candidate and is not usable: it is written by
     * MineColonies' own resolvers when they pick stock <em>up</em>, so it lags the physical insert by
     * at least one resolver cycle and cannot attribute a delivery to a particular device. Counting
     * the destination's contents is no better, because other actors add and remove stock freely.
     * This remains true in Round 22 and is why the bridge builds nothing on an imagined ACK.
     */
    DELIVERY_IN_FLIGHT,

    /** Everything extracted has been accepted by the MineColonies-side destination. */
    DELIVERED,

    /**
     * MineColonies has been re-consulted and no longer reports the request as open, so the bridge's
     * bookkeeping for it can be dropped. Only reachable when the escrow is empty.
     */
    RECONCILED,

    /**
     * The request went away (cancelled, overruled, completed by someone else, colony unloaded) while
     * this device was still holding items for it.
     * <p>
     * The items are <em>not</em> destroyed and the record is <em>not</em> dropped: the association
     * with the dead request is severed so the escrow can never be credited to it, and the remainder
     * stays physically in the device until an operator collects it or the block is broken, which
     * drops it. Cancellation must never be able to delete an item.
     */
    ESCROW_ORPHANED;

    /** @return whether the device may still be physically holding items in this state. */
    public boolean mayHoldItems() {
        return this == EXTRACTED_TO_ESCROW || this == DELIVERY_IN_FLIGHT || this == DELIVERED
                || this == ESCROW_ORPHANED;
    }

    /** @return whether the bridge is still entitled to extract more for this request. */
    public boolean mayExtractMore() {
        return this == DISCOVERED || this == AE_CHECKED;
    }

    /**
     * @return whether a record loaded in this state must be settled before anything else may happen.
     *         Only {@link #DELIVERY_IN_FLIGHT} is ambiguous on load; every other state describes a
     *         completed fact. Round 22 additionally proves that a load in this state is an anomaly
     *         rather than a normal crash boundary -- see the constant's own documentation.
     */
    public boolean needsCrashResolution() {
        return this == DELIVERY_IN_FLIGHT;
    }

    /**
     * @return whether the bridge may still hand this record's held items to a destination.
     *         {@link #ESCROW_ORPHANED} is excluded because an orphan has no request to deliver to,
     *         which is what makes quarantine safe against a bridge-performed duplication.
     */
    public boolean mayDeliver() {
        return this == EXTRACTED_TO_ESCROW || this == DELIVERY_IN_FLIGHT;
    }
}
