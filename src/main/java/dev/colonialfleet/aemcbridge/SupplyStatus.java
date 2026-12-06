/*
 * AE2 MineColonies Bridge
 * Copyright (c) 2026 Colonial & AE Fleet
 *
 * This library is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Lesser General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 *
 * Clean-room implementation. No code, algorithm or comment from any GPL-licensed project was copied
 * or translated into this file.
 */
package dev.colonialfleet.aemcbridge;

/**
 * Every terminal outcome a single one-shot supply invocation can produce.
 * <p>
 * There is deliberately no {@code SUCCESS} that hides a partial move: {@link #MOVED} and
 * {@link #MOVED_WITH_ESCROW} are distinct so that a caller (and a test) can always tell whether the
 * escrow invariant had to absorb a remainder.
 */
public enum SupplyStatus {
    /** The whole computed amount reached the Warehouse. */
    MOVED,
    /**
     * Items left the ME network but the Warehouse accepted fewer than simulated; the remainder is in
     * the device's persisted escrow. No items were destroyed.
     */
    MOVED_WITH_ESCROW,
    /** The device is not bound to a colony/Warehouse yet. */
    NO_BINDING,
    /** The bound colony or Warehouse no longer exists / is unreachable. */
    BINDING_BROKEN,
    /** The triggering player lacks the required MineColonies colony permission. */
    NOT_AUTHORIZED,
    /** The AE2 grid node is missing or not powered/active. */
    GRID_OFFLINE,
    /** Escrow still holds items from a previous invocation; supply is blocked until it is cleared. */
    ESCROW_OCCUPIED,
    /** The bound colony has no open request this bridge is allowed to consider. */
    NO_ELIGIBLE_REQUEST,
    /**
     * An open request exists, but MineColonies does not declare it reducible to a single exact
     * ItemStack (tag / list / tool / food / fuzzy / non-Stack deliverable, or a Stack that does not
     * match on both damage and components).
     */
    UNSUPPORTED_NON_EXACT_REQUEST,
    /** The exact key is not present in network storage, and the network cannot craft it either. */
    NOT_STORED,
    /**
     * The exact key is not stored, but the network reports it as craftable. Round 19 is stored-only:
     * no crafting job is submitted.
     */
    CRAFTABLE_BUT_AUTOCRAFT_DISABLED,
    /** The Warehouse cannot accept even one of the requested item. */
    WAREHOUSE_FULL,
    /**
     * The network storage refused the extraction. Under a SECURED domain this is what an absent
     * {@code EXTRACT} grant for this device's {@code PrincipalId.Device} looks like from outside: the
     * decorated storage simply returns 0.
     */
    DENIED_BY_NETWORK_SECURITY,

    // ----------------------------------------------------------------- Round 20 lifecycle states

    /**
     * The exact key is stored, but not in the full outstanding quantity. Round 20 is full-quantity
     * only (see {@link BridgeLifecycleService#FULL_QUANTITY_ONLY}), so nothing is extracted.
     */
    PARTIAL_STORED_FULL_QUANTITY_REQUIRED,

    /**
     * Everything extracted has been handed to MineColonies and the request is still open on its
     * side. The bridge is waiting for the colony to settle it and will not extract again.
     */
    AWAITING_RECONCILIATION,

    /**
     * MineColonies no longer reports the request as open and the escrow is empty, so the device's
     * bookkeeping for it has been dropped. This is the successful terminal state.
     */
    RECONCILED,

    /**
     * The bound colony could not be consulted this step (unloaded, mid-save, gone). Nothing was
     * concluded and nothing changed; any escrow is still held.
     */
    COLONY_UNAVAILABLE,

    /**
     * The request went away while this device was holding items for it. The link to the request has
     * been severed and the items are still physically held -- cancellation never destroys an item.
     */
    ESCROW_ORPHANED,

    /**
     * The request does not expose a persistent, re-findable identity, so it cannot be safely
     * serviced: the bridge would be unable to ask later whether it still exists.
     */
    UNSUPPORTED_REQUEST_IDENTITY,

    // ----------------------------------------------------------------- Round 23 autocrafting states
    //
    // These describe the SUPPLY side only. None of them ever means an item reached MineColonies:
    // delivery is still, exclusively, the Round-22 protocol, and it reports itself with the states
    // above. A crafted item becomes deliverable in exactly the same way a mined one does -- by being
    // in ordinary AE network storage where the delivery step's probe can see it.

    /**
     * The exact key is craftable, but this device's {@code PrincipalId.Device} has no {@code CRAFT}
     * grant on this network. No calculation is started and no job is submitted.
     */
    CRAFTABLE_BUT_MISSING_CRAFT_PERMISSION,

    /**
     * The device may {@code CRAFT} but not {@code EXTRACT}.
     * <p>
     * AE2 is right to treat those as independent permissions, and the bridge is right to refuse this
     * combination for a <em>colony fulfilment</em>: a job whose output the device could never take out
     * would burn somebody else's energy and ingredients and leave the request open anyway. This is a
     * bridge policy, not a security decision -- see
     * {@link BridgeCraftingService#REQUIRES_CRAFT_AND_EXTRACT}.
     */
    CRAFTABLE_BUT_MISSING_EXTRACT_PERMISSION,

    /** An asynchronous AE2 crafting calculation is outstanding for this request. */
    AUTOCRAFT_PLANNING,

    /** A real AE2 crafting job was submitted on this cycle, as this DEVICE. */
    AUTOCRAFT_SUBMITTED,

    /** A previously submitted job is still running. */
    AUTOCRAFT_IN_PROGRESS,

    /**
     * AE2 reports the job finished. This is <em>not</em> a delivery and not even proof the output
     * exists yet: AE2 pushes a final output at the requester first and ignores whatever it declines,
     * and the bridge declines all of it on purpose so the output lands in ordinary storage instead.
     */
    AUTOCRAFT_COMPLETED_AWAITING_OUTPUT,

    /**
     * The calculation produced no complete plan, the submission was refused, or AE2 cancelled the
     * job. Bounded backoff applies; the attempt is retried at most
     * {@link CraftAttempt#MAX_FAILURES} times before it is quarantined.
     */
    AUTOCRAFT_FAILED,

    /** The bridge cancelled its own crafting link, because the request or its fingerprint moved. */
    AUTOCRAFT_CANCELLED,

    /**
     * Quarantine. The bridge cannot prove whether an AE2 job exists for this attempt, so it will
     * never automatically submit another one for it. Nothing is lost: any output the unproven job
     * produces stays in AE storage and is collected by the ordinary stored-stock-first path.
     */
    AUTOCRAFT_ORPHANED,

    /**
     * A crafting CPU on this grid is already producing this exact key, so the bridge did not submit.
     * <p>
     * The bridge cannot tell its own job from anyone else's -- AE2 exposes no craft id on
     * {@code ICraftingCPU} -- and deliberately resolves that ambiguity by declining. Declining costs
     * one discovery cycle; submitting twice would cost real items.
     */
    AUTOCRAFT_BLOCKED_BY_EXISTING_JOB,

    /** The grid has no crafting CPU at all, so no job could be placed anywhere. */
    AUTOCRAFT_NO_CPU;

    /** @return whether any item actually left the ME network during this invocation. */
    public boolean movedItems() {
        return this == MOVED || this == MOVED_WITH_ESCROW;
    }
}
