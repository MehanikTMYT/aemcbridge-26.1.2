/*
 * AE2 MineColonies Bridge
 * Copyright (c) 2026 Colonial & AE Fleet
 *
 * This library is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Lesser General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 *
 * Clean-room implementation. The step ordering below was derived from the AE2 storage contract and
 * from MineColonies' own published request-manager and warehouse-resolver semantics; no GPL project's
 * routine was used as a template.
 */
package dev.colonialfleet.aemcbridge;

import appeng.api.stacks.AEItemKey;

import net.minecraft.world.item.ItemStack;

import org.jetbrains.annotations.Nullable;

/**
 * The whole Round 20 request lifecycle, as one re-entrant step function.
 *
 * <h2>Why a step function and not a procedure</h2>
 * Every crash boundary the round has to survive is a boundary <em>between</em> two of these steps. A
 * long procedure would have those boundaries buried in local variables that vanish with the JVM; a
 * step function has them in {@link BridgeJournal}, which is on disk. Calling {@code step} after a
 * restart, after a chunk reload, after a duplicate tick or after a failed delivery all do the same
 * thing: read the persisted record and continue from wherever it says.
 * <p>
 * That is also why the step function is the unit under test. "Restart between C and D" is expressible
 * as "save the journal, throw the object away, load it, call step again", with no game runtime in the
 * way.
 *
 * <h2>FULL QUANTITY ONLY</h2>
 * The bridge extracts either the entire outstanding quantity or nothing.
 * <p>
 * This follows MineColonies' own semantics rather than a preference. Its warehouse resolver decides
 * whether it can serve a deliverable with
 * {@code totalCount >= request.getCount()} (falling back to {@code getMinimumCount()}), and when the
 * warehouse is short it does not part-serve: it creates a <em>child request</em> for the shortfall.
 * So a partial delivery does not partially satisfy anything; it just leaves stock lying in the
 * Warehouse while the request stays open. Given the brief's instruction to prefer full-quantity when
 * in doubt, and given that partial extraction multiplies the in-flight states the escrow has to
 * survive, the bridge does not do it at all.
 *
 * <h2>What this never does</h2>
 * No crafting job is submitted, no crafting CPU reserved, no crafting link created. The crafting
 * service is consulted read-only and only to tell {@code NOT_STORED} apart from
 * {@code CRAFTABLE_BUT_AUTOCRAFT_DISABLED} in a status message. No request state is written, no
 * resolver is assigned, no building inventory is mutated outside the bound Warehouse's own published
 * storage.
 */
public final class BridgeLifecycleService {

    /** Hard policy for this round. See the class comment for the derivation. */
    public static final boolean FULL_QUANTITY_ONLY = true;

    private BridgeLifecycleService() {
    }

    /**
     * The auditable result of one step.
     *
     * @param status        what happened.
     * @param key           the request involved, or {@code null}.
     * @param extractedNow  how many left the ME network during <em>this</em> step.
     * @param deliveredNow  how many MineColonies accepted during <em>this</em> step.
     * @param heldAfter     how many the device holds after this step.
     */
    public record StepOutcome(SupplyStatus status,
            @Nullable RequestKey key,
            int extractedNow,
            int deliveredNow,
            int heldAfter,
            @Nullable Shortfall shortfall) {

        /**
         * The Round-19..22 shape, kept verbatim so every existing call site and every existing test
         * reads exactly the same. A step that reports no shortfall is a step that either served the
         * request from stock or found nothing to serve.
         */
        public StepOutcome(SupplyStatus status, @Nullable RequestKey key, int extractedNow,
                int deliveredNow, int heldAfter) {
            this(status, key, extractedNow, deliveredNow, heldAfter, null);
        }

        public boolean movedItems() {
            return extractedNow > 0 || deliveredNow > 0;
        }
    }

    /**
     * What stored stock could not cover for one request on one cycle.
     *
     * <h2>Why this is computed by the DELIVERY step and handed to the crafting step</h2>
     * Because stored-stock-first is not a policy the crafting side is asked to remember -- it is the
     * only way the crafting side ever learns that a request exists. The delivery step discovers the
     * request, resolves its exact key, asks the network what it would hand over, and only if that is
     * short does a shortfall exist at all. There is no path by which a request that stock can cover
     * reaches {@link BridgeCraftingService}.
     *
     * @param key       the request's persistent identity.
     * @param prototype the exact item, count normalised to 1.
     * @param needed    the request's full outstanding quantity.
     * @param stored    how many the network would hand to THIS device right now (a denial reads as 0).
     * @param missing   {@code needed - stored}; the only quantity that may ever become a craft target.
     */
    public record Shortfall(RequestKey key, ItemStack prototype, int needed, int stored, int missing) {

        public Shortfall {
            if (missing != needed - stored) {
                throw new IllegalArgumentException("a shortfall must be exactly needed - stored: "
                        + needed + " - " + stored + " != " + missing);
            }
        }

        public static Shortfall of(RequestKey key, ItemStack prototype, int needed, long stored) {
            int have = (int) Math.max(0, Math.min(stored, needed));
            return new Shortfall(key, prototype.copyWithCount(1), needed, have, needed - have);
        }
    }

    /**
     * Advances this device by exactly one step.
     *
     * @param journal   the device's persisted record. Mutated in place; the caller is responsible for
     *                  persisting it before the next step is allowed to run.
     * @param view      the bound colony, read-only.
     * @param storage   the AE2 network, already carrying this device's own action source.
     * @param warehouse the bound Warehouse's published storage.
     * @param cursor    the bounded-scan position.
     */
    public static StepOutcome step(BridgeJournal journal,
            ColonyRequestView view,
            StoragePort storage,
            WarehousePort warehouse,
            RequestDiscoveryService.Cursor cursor) {

        if (journal.isBusy()) {
            return continueOutstanding(journal, view, storage, warehouse);
        }
        return startNew(journal, view, storage, warehouse, cursor);
    }

    /**
     * One combined step: the unchanged Round-22 delivery machine, then Round 23's autocrafting.
     *
     * <h2>The ordering is deliberate and it is the whole stored-stock-first policy</h2>
     * The delivery step runs FIRST, unmodified, and is the only thing that ever moves an item. If it
     * can serve the request from stock it does, and it reports no shortfall, so the crafting step is
     * handed nothing and starts nothing. Only when stock is genuinely short does a
     * {@link Shortfall} exist, and only then can an attempt be opened -- for the missing amount, never
     * for the whole request.
     *
     * <h2>Why this is a second method rather than an extra parameter on {@link #step}</h2>
     * So that Round 22's proven path stays reachable and testable exactly as it was. Every existing
     * test still drives {@link #step} and still exercises byte-for-byte the same code; autocrafting
     * is strictly additive rather than a new branch inside the delivery machine.
     *
     * @param craftJournal the device's persisted craft record.
     * @param crafting     the AE2 crafting service, or {@code null} when the grid is unavailable or
     *                     the caller deliberately runs delivery only.
     */
    public static CombinedOutcome stepWithCrafting(BridgeJournal journal,
            CraftJournal craftJournal,
            ColonyRequestView view,
            StoragePort storage,
            @Nullable CraftingPort crafting,
            WarehousePort warehouse,
            RequestDiscoveryService.Cursor cursor) {

        StepOutcome delivery = step(journal, view, storage, warehouse, cursor);
        BridgeCraftingService.CraftOutcome craft =
                BridgeCraftingService.advance(craftJournal, view, crafting, delivery.shortfall());
        return new CombinedOutcome(delivery, craft);
    }

    /** Both halves of one cycle, kept separate so neither can be mistaken for the other. */
    public record CombinedOutcome(StepOutcome delivery, BridgeCraftingService.CraftOutcome craft) {

        /**
         * @return the single status worth reporting. The delivery half wins whenever it actually did
         *         something, because an item that moved is always more informative than a job that is
         *         still thinking.
         */
        public SupplyStatus status() {
            return delivery.movedItems() || delivery.status() == SupplyStatus.RECONCILED
                    || delivery.status() == SupplyStatus.ESCROW_ORPHANED
                            ? delivery.status()
                            : craft.status();
        }
    }

    // ------------------------------------------------------------------ outstanding work

    /**
     * Resumes a record that already exists. This is the path every restart, retry, duplicate callback
     * and reload takes.
     */
    private static StepOutcome continueOutstanding(BridgeJournal journal,
            ColonyRequestView view,
            StoragePort storage,
            WarehousePort warehouse) {

        EscrowRecord record = journal.record();
        RequestKey key = record.key();
        if (record.state() == RequestLifecycle.ESCROW_RETURN_PENDING) {
            return returnEscrow(journal, storage, key);
        }
        if (record.state() == RequestLifecycle.ESCROW_ORPHANED
                || record.state() == RequestLifecycle.ESCROW_RETURN_IN_FLIGHT) {
            if (record.held() == 0) {
                journal.reconcile();
                return new StepOutcome(SupplyStatus.RECONCILED, key, 0, 0, 0);
            }
            return new StepOutcome(SupplyStatus.ESCROW_ORPHANED, key, 0, 0, record.held());
        }

        ReconciliationService.Verdict verdict = ReconciliationService.check(view, key);

        if (verdict == ReconciliationService.Verdict.UNAVAILABLE) {
            // The colony cannot be consulted: an unloaded chunk, a dimension that is not ticking, a
            // colony mid-save. Nothing is concluded and nothing changes. The escrow simply waits.
            return new StepOutcome(SupplyStatus.COLONY_UNAVAILABLE, key, 0, 0, record.held());
        }

        if (record.held() == 0) {
            if (verdict == ReconciliationService.Verdict.SETTLED) {
                journal.reconcile();
                return new StepOutcome(SupplyStatus.RECONCILED, key, 0, 0, 0);
            }
            // Everything extracted has been handed over and the request is still open, which is
            // normal: MineColonies' own resolver and courier still have to move it to the citizen.
            // The bridge waits for the colony to settle it and does NOT extract a second time --
            // remainingToExtract() is zero once a record has left the pre-extraction states.
            return new StepOutcome(SupplyStatus.AWAITING_RECONCILIATION, key, 0, 0, 0);
        }

        if (verdict == ReconciliationService.Verdict.SETTLED) {
            if (journal.queueEscrowReturn()) {
                return returnEscrow(journal, storage, key);
            }
            journal.orphan();
            return new StepOutcome(SupplyStatus.ESCROW_ORPHANED, key, 0, 0, journal.held());
        }

        if (!record.state().mayDeliver()) {
            return new StepOutcome(SupplyStatus.ESCROW_ORPHANED, key, 0, 0, record.held());
        }

        // Still open and we are still holding: retry the delivery with the SAME escrow. Nothing is
        // re-extracted here -- there is no call to the storage port on this path at all, which is the
        // structural reason a retry cannot duplicate.
        int held = record.held();
        // Mark the delivery in flight before touching the destination.
        journal.beginDelivery(held);
        journal.persistNow();
        long accepted = warehouse.insert(record.prototype(), held);
        int delivered = (int) Math.max(0, Math.min(accepted, held));
        journal.bookDelivery(delivered);
        SupplyStatus status = journal.held() == 0 ? SupplyStatus.MOVED : SupplyStatus.MOVED_WITH_ESCROW;
        return new StepOutcome(status, key, 0, delivered, journal.held());
    }

    private static StepOutcome returnEscrow(BridgeJournal journal, StoragePort storage, @Nullable RequestKey key) {
        EscrowRecord record = journal.record();
        AEItemKey item = AEItemKey.of(record.prototype());
        if (item != null) {
            // A captured marker is ambiguous. Marking the chunk dirty cannot make ME and the bridge
            // durable together; only a known accepted count may make the remainder retryable.
            journal.beginEscrowReturn();
            journal.persistNow();
            long inserted = storage.insert(item, record.held());
            int accepted = (int) Math.max(0, Math.min(inserted, record.held()));
            journal.bookEscrowReturn(accepted);
        }
        SupplyStatus status = journal.isIdle() ? SupplyStatus.RECONCILED : SupplyStatus.ESCROW_ORPHANED;
        return new StepOutcome(status, key, 0, 0, journal.held());
    }

    // ------------------------------------------------------------------ new work

    private static StepOutcome startNew(BridgeJournal journal,
            ColonyRequestView view,
            StoragePort storage,
            WarehousePort warehouse,
            RequestDiscoveryService.Cursor cursor) {

        if (view == null || !view.isAvailable()) {
            return new StepOutcome(SupplyStatus.COLONY_UNAVAILABLE, null, 0, 0, 0);
        }

        RequestDiscoveryService.ScanResult scan = RequestDiscoveryService.scan(view, cursor);
        if (!scan.found()) {
            return new StepOutcome(SupplyStatus.NO_ELIGIBLE_REQUEST, null, 0, 0, 0);
        }

        ExactRequestTarget target = scan.target();
        RequestKey key = target.keyIn(view.colonyId());
        if (key == null) {
            // Cannot happen through the identity-aware overload, but a request the bridge cannot
            // re-find must never be serviced, so this is asserted rather than assumed.
            return new StepOutcome(SupplyStatus.UNSUPPORTED_REQUEST_IDENTITY, null, 0, 0, 0);
        }

        ItemStack prototype = target.exactStack();
        int needed = target.stillNeeded();
        AEItemKey aeKey = AEItemKey.of(prototype);
        if (aeKey == null) {
            return new StepOutcome(SupplyStatus.UNSUPPORTED_NON_EXACT_REQUEST, key, 0, 0, 0);
        }

        journal.claim(key, prototype, needed);
        journal.markAeChecked();

        // 1. Will the destination take the WHOLE quantity? Ask before touching the source.
        long space = warehouse.simulateInsert(prototype, needed);
        if (space < needed) {
            return abandonBeforeExtraction(journal, key, SupplyStatus.WAREHOUSE_FULL);
        }

        // 2. Will the network give up the WHOLE quantity, to THIS device? A secured network that has
        //    not granted this device EXTRACT answers 0 here, exactly as it would to a real extraction.
        long available = storage.simulateExtract(aeKey, needed);
        if (available < needed) {
            // Stored stock cannot cover this request. THIS is the only place a shortfall is born, and
            // it is born here rather than in the crafting service so that stored-stock-first is a
            // property of the control flow instead of a rule somebody has to remember.
            return abandonBeforeExtraction(journal, key,
                    classifyShortSource(storage, aeKey, available),
                    Shortfall.of(key, prototype, needed, available));
        }

        // 3. Last look at the live request before the irreversible step. Not just "still open" --
        //    still the same item and the same quantity.
        if (!ReconciliationService.isUnchanged(view, key, prototype, needed)) {
            return abandonBeforeExtraction(journal, key, SupplyStatus.NO_ELIGIBLE_REQUEST);
        }

        // 4. The one irreversible operation, carrying the device's own identity.
        long extractedRaw = storage.extract(aeKey, needed);
        int extracted = (int) Math.max(0, Math.min(extractedRaw, needed));
        if (extracted <= 0) {
            return abandonBeforeExtraction(journal, key, SupplyStatus.DENIED_BY_NETWORK_SECURITY);
        }

        // 5. Book it BEFORE attempting delivery. Everything after this point is recoverable from the
        //    journal alone; a crash here leaves a record that says "extracted N, delivered 0".
        journal.bookExtraction(extracted);

        // 6a. Mark the insert in flight. If a save captures this marker, quarantine on load.
        journal.beginDelivery(extracted);
        journal.persistNow();

        // 6b. Hand the items over. A shortfall stays in the escrow and is retried by the next step.
        long acceptedRaw = warehouse.insert(prototype, extracted);
        int delivered = (int) Math.max(0, Math.min(acceptedRaw, extracted));
        // Always booked, even at zero: booking zero is what clears the write-ahead marker, and a
        // marker left standing would be quarantined on the next load.
        journal.bookDelivery(delivered);

        SupplyStatus status = journal.held() == 0 ? SupplyStatus.MOVED : SupplyStatus.MOVED_WITH_ESCROW;
        return new StepOutcome(status, key, extracted, delivered, journal.held());
    }

    /**
     * Closes a record that never got as far as extracting anything.
     * <p>
     * Safe by construction: {@link BridgeJournal#orphan()} drops a record only when it holds nothing,
     * and on this path nothing has been extracted, so nothing can be lost here.
     */
    private static StepOutcome abandonBeforeExtraction(BridgeJournal journal, RequestKey key, SupplyStatus status) {
        return abandonBeforeExtraction(journal, key, status, null);
    }

    private static StepOutcome abandonBeforeExtraction(BridgeJournal journal, RequestKey key,
            SupplyStatus status, @Nullable Shortfall shortfall) {
        journal.orphan();
        return new StepOutcome(status, key, 0, 0, journal.held(), shortfall);
    }

    /**
     * Explains a source that cannot supply the full quantity. Purely a message: control flow has
     * already stopped, and every branch returns a "nothing moved" status.
     * <p>
     * The security probe comes first because a secured network refuses simulation exactly as it
     * refuses modulation, so without it a denial would be indistinguishable from an empty network.
     */
    private static SupplyStatus classifyShortSource(StoragePort storage, AEItemKey key, long available) {
        if (!storage.extractPermittedForStatusReport()) {
            return SupplyStatus.DENIED_BY_NETWORK_SECURITY;
        }
        if (available > 0) {
            return SupplyStatus.PARTIAL_STORED_FULL_QUANTITY_REQUIRED;
        }
        return storage.isCraftable(key)
                ? SupplyStatus.CRAFTABLE_BUT_AUTOCRAFT_DISABLED
                : SupplyStatus.NOT_STORED;
    }
}
