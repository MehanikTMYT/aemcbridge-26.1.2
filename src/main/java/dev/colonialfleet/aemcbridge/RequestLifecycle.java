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
 * The bridge books each confirmed move in {@link EscrowRecord}. The journal tracks custody at
 * the last save; it does not commit atomically with a separate inventory.
 */
public enum RequestLifecycle {

    /** A request with a usable persistent identity has been found and claimed by this device. */
    DISCOVERED,

    /** The AE2 network has been consulted: the exact key, the stored count and the permission. */
    AE_CHECKED,

    /**
     * Items have left ME and the bridge has a confirmed, undelivered remainder for this request.
     */
    EXTRACTED_TO_ESCROW,

    /**
     * A Warehouse insert has been attempted or is about to be attempted. If this marker is loaded,
     * the bridge cannot attribute any stock in the Warehouse to that attempt. It keeps the hold
     * quarantined for an operator.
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
     * Manual recovery only. Old saves used this state for both cancellations and quarantined
     * deliveries, so it cannot establish that the hold is safe to return automatically.
     */
    ESCROW_ORPHANED,

    /** A settled request's confirmed undelivered remainder can be returned to ME. */
    ESCROW_RETURN_PENDING,

    /** An ME insert is in progress. A saved marker has no known result and requires manual recovery. */
    ESCROW_RETURN_IN_FLIGHT;

    /** @return whether the device may still be physically holding items in this state. */
    public boolean mayHoldItems() {
        return this == EXTRACTED_TO_ESCROW || this == DELIVERY_IN_FLIGHT || this == DELIVERED
                || this == ESCROW_ORPHANED || this == ESCROW_RETURN_PENDING
                || this == ESCROW_RETURN_IN_FLIGHT;
    }

    /** @return whether the bridge is still entitled to extract more for this request. */
    public boolean mayExtractMore() {
        return this == DISCOVERED || this == AE_CHECKED;
    }

    /** @return whether this state represents an external insert with no booked result. */
    public boolean needsCrashResolution() {
        return this == DELIVERY_IN_FLIGHT || this == ESCROW_RETURN_IN_FLIGHT;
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
