/*
 * AE2 MineColonies Bridge
 * Copyright (c) 2026 Colonial & AE Fleet
 *
 * This library is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Lesser General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 *
 * Clean-room implementation. The ordering below was derived from AE2's own crafting contracts and
 * from MineColonies' published request-manager semantics; no GPL project's routine was used as a
 * template.
 */
package dev.colonialfleet.aemcbridge;

import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.stacks.AEItemKey;

import net.minecraft.world.item.ItemStack;

import org.jetbrains.annotations.Nullable;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

/**
 * The autocrafting half of the bridge, as one re-entrant step function.
 *
 * <h2>Autocrafting is a SOURCE OF SUPPLY, never a delivery path</h2>
 * Nothing in this class hands an item to MineColonies. It arranges for the exact key to exist in
 * ordinary AE network storage, and then gets out of the way: the unchanged Round-22 protocol
 * (probe &rarr; DEVICE {@code EXTRACT} &rarr; escrow &rarr; write-ahead &rarr; warehouse insert
 * &rarr; reconciliation) is the only thing that moves an item into the colony. There is deliberately
 * no arrow from a crafting CPU to a Warehouse anywhere in this mod.
 *
 * <h2>Stored stock always wins</h2>
 * {@link #advance} is only ever handed a {@link BridgeLifecycleService.Shortfall}, which the delivery
 * step computes as {@code needed - stored} after it has already tried and failed to serve the request
 * from stock. A request that stock can cover never reaches this class at all.
 *
 * <h2>The two gates, and which one is load-bearing</h2>
 * <ol>
 * <li><b>Primary, and the one the duplicate-submission argument rests on:</b>
 *     {@link CraftingPort#isAnyCpuCraftingExactly}. A live read of AE2's own CPU state, consulted
 *     immediately before every submission. It survives the bridge losing all of its own persisted
 *     state, because it does not read any of it.</li>
 * <li><b>Secondary, for the mirror failure:</b> the persisted {@link CraftAttempt} and its
 *     {@link CraftLifecycle#SUBMISSION_IN_FLIGHT} &rarr; {@link CraftLifecycle#CRAFT_ORPHANED}
 *     quarantine, which covers the case where the bridge's bytes survived a crash and AE2's did
 *     not.</li>
 * </ol>
 * Neither is claimed to be a proof of exactly-once submission. What they jointly give is at-most-once
 * <em>automatic</em> submission: the bridge never resubmits on a state it cannot prove.
 */
public final class BridgeCraftingService {

    /**
     * The bridge's own fulfilment policy: a device must hold BOTH permissions before it starts a job.
     *
     * <h2>Why, given that AE2 only checks {@code CRAFT} at submit time</h2>
     * Because a job the device may start but whose output it may never take out is not a fulfilment,
     * it is a way to consume somebody else's energy and ingredients and leave the result stranded. The
     * colony's request would stay open either way. AE2 is right to keep the two permissions
     * independent -- that is a correct primitive -- and the bridge is right to require both for
     * <em>this</em> use of it. The two are not in tension: the bridge never grants itself anything and
     * never treats its own preflight as authorization.
     *
     * <p>Note that AE2 independently reaches the same conclusion by a different route:
     * {@code CraftingCpuHelper.tryExtractInitialItems} pulls every ingredient with the submitting
     * source, so a CRAFT-only device is refused with {@code MISSING_INGREDIENT} anyway. The preflight
     * turns that into an honest, early, named answer instead of a confusing one.
     */
    public static final boolean REQUIRES_CRAFT_AND_EXTRACT = true;

    /**
     * How many consecutive steps the bridge will wait for a completed job's output to appear in
     * ordinary storage before giving up on the attempt.
     * <p>
     * A bound rather than a forever-wait, because AE2 explicitly ignores whatever a requester declines
     * ({@code CraftingCpuLogic.insert}: "we ignore any remainder") -- so a job can legitimately finish
     * with the bridge never seeing the output, for instance because the network had no room. The
     * attempt then ends honestly instead of pinning the device.
     */
    public static final int OUTPUT_OBSERVATION_STEPS = 8;

    private BridgeCraftingService() {
    }

    /** The auditable result of one crafting step. */
    public record CraftOutcome(SupplyStatus status,
            @Nullable RequestKey key,
            @Nullable CraftLifecycle state,
            boolean submittedNow) {
    }

    private static CraftOutcome idle(SupplyStatus status, @Nullable RequestKey key) {
        return new CraftOutcome(status, key, null, false);
    }

    /**
     * Advances this device's autocrafting by exactly one step.
     *
     * @param journal   the device's persisted craft record. Mutated in place.
     * @param view      the bound colony, read-only.
     * @param crafting  the AE2 crafting service, already carrying this device's own action source.
     * @param shortfall what the delivery step could not serve from stock this cycle, or {@code null}
     *                  when it had nothing to report (no request, or stock covered it).
     */
    public static CraftOutcome advance(CraftJournal journal,
            @Nullable ColonyRequestView view,
            @Nullable CraftingPort crafting,
            @Nullable BridgeLifecycleService.Shortfall shortfall) {

        if (crafting == null) {
            // No grid, or a caller that runs the delivery half alone. Nothing about the persisted
            // attempt is concluded from an absent network -- exactly as an unavailable colony is not
            // read as a settled request.
            return idle(SupplyStatus.CRAFTABLE_BUT_AUTOCRAFT_DISABLED,
                    journal.attempt() == null ? null : journal.attempt().key());
        }

        CraftAttempt attempt = journal.attempt();
        if (attempt != null) {
            return continueAttempt(journal, attempt, view, crafting);
        }
        return startAttempt(journal, view, crafting, shortfall);
    }

    // ------------------------------------------------------------------ an attempt already exists

    private static CraftOutcome continueAttempt(CraftJournal journal,
            CraftAttempt attempt,
            @Nullable ColonyRequestView view,
            CraftingPort crafting) {

        RequestKey key = attempt.key();
        ReconciliationService.Verdict verdict = ReconciliationService.check(view, key);

        if (verdict == ReconciliationService.Verdict.UNAVAILABLE) {
            // The colony cannot be consulted. Conclude nothing; in particular do NOT cancel a live
            // job because a chunk happened to be unloaded.
            return new CraftOutcome(SupplyStatus.COLONY_UNAVAILABLE, key, attempt.state(), false);
        }

        if (verdict == ReconciliationService.Verdict.SETTLED) {
            // The request is gone: cancelled, overruled, or fulfilled by somebody else. The attempt
            // ends. Any output the job still produces stays in AE storage, AE-network-owned, and is
            // never claimed as escrow -- so this cannot lose an item and cannot deliver one.
            return closeBecauseRequestSettled(journal, attempt, key);
        }

        return switch (attempt.state()) {
            case PLANNING -> pollPlan(journal, attempt, view, crafting, key);
            case READY_TO_SUBMIT -> trySubmit(journal, attempt, view, crafting, key);
            case SUBMISSION_IN_FLIGHT -> {
                // Only reachable in-tick; a record loaded in this state has already been quarantined
                // by CraftAttempt.load. Reaching it here means a submission was interrupted without
                // an exception, which the bridge refuses to interpret.
                journal.quarantine();
                yield new CraftOutcome(SupplyStatus.AUTOCRAFT_ORPHANED, key,
                        CraftLifecycle.CRAFT_ORPHANED, false);
            }
            case ACTIVE -> watchActiveJob(journal, attempt, crafting, key);
            case COMPLETED_AWAITING_OUTPUT -> awaitOutput(journal, attempt, key);
            case FAILED -> retryInPlace(journal, attempt, crafting, key);
            case CANCELLED -> {
                // A cancellation always means the request moved under the attempt, so the attempt's
                // fingerprint is stale and it must be discarded rather than retried. The next cycle
                // rediscovers the request as it now is.
                journal.close();
                yield idle(SupplyStatus.AUTOCRAFT_CANCELLED, key);
            }
            case CRAFT_ORPHANED -> new CraftOutcome(SupplyStatus.AUTOCRAFT_ORPHANED, key,
                    CraftLifecycle.CRAFT_ORPHANED, false);
        };
    }

    /**
     * Ends an attempt whose request no longer exists.
     * <p>
     * A quarantined attempt is closed here too, and only here: a dead request cannot be
     * double-crafted, so releasing the device is safe, whereas releasing it while the request is still
     * open is exactly the resubmission the quarantine exists to forbid.
     */
    private static CraftOutcome closeBecauseRequestSettled(CraftJournal journal,
            CraftAttempt attempt,
            RequestKey key) {
        if (attempt.state().isLive() && journal.link() != null) {
            journal.cancel();
        } else {
            journal.quarantine();
        }
        journal.close();
        return idle(SupplyStatus.AUTOCRAFT_CANCELLED, key);
    }

    private static CraftOutcome pollPlan(CraftJournal journal,
            CraftAttempt attempt,
            @Nullable ColonyRequestView view,
            CraftingPort crafting,
            RequestKey key) {

        Future<ICraftingPlan> future = journal.planFuture();
        if (future == null) {
            // The calculation was lost -- a restart during planning, or a cancelled future. Re-plan
            // rather than assume: nothing was submitted, so nothing can be duplicated by re-planning.
            journal.setPlanFuture(crafting.beginCalculation(
                    AEItemKey.of(attempt.prototype()), attempt.target()));
            return new CraftOutcome(SupplyStatus.AUTOCRAFT_PLANNING, key, CraftLifecycle.PLANNING, false);
        }
        if (!future.isDone()) {
            return new CraftOutcome(SupplyStatus.AUTOCRAFT_PLANNING, key, CraftLifecycle.PLANNING, false);
        }

        ICraftingPlan plan;
        try {
            plan = future.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            journal.bookFailure();
            return new CraftOutcome(SupplyStatus.AUTOCRAFT_FAILED, key, journal.state(), false);
        } catch (ExecutionException | java.util.concurrent.CancellationException failed) {
            journal.bookFailure();
            return new CraftOutcome(SupplyStatus.AUTOCRAFT_FAILED, key, journal.state(), false);
        }

        if (plan == null || plan.simulation()) {
            // REPORT_MISSING_ITEMS produced an incomplete plan: the ingredients are not there. AE2
            // would refuse this with INCOMPLETE_PLAN anyway; failing here keeps the reason legible.
            journal.bookFailure();
            return new CraftOutcome(SupplyStatus.AUTOCRAFT_FAILED, key, journal.state(), false);
        }

        // The plan came back on a worker thread's schedule, so the world may have moved. The attempt
        // generation is what makes that detectable, and the fingerprint re-read is what makes it
        // actionable: a request that changed under us is not the request this plan was made for.
        if (!stillTheSameRequest(view, attempt)) {
            journal.cancel();
            journal.close();
            return idle(SupplyStatus.AUTOCRAFT_CANCELLED, key);
        }

        journal.advanceTo(CraftLifecycle.READY_TO_SUBMIT);
        return trySubmit(journal, journal.attempt(), view, crafting, key, plan);
    }

    private static CraftOutcome trySubmit(CraftJournal journal,
            CraftAttempt attempt,
            @Nullable ColonyRequestView view,
            CraftingPort crafting,
            RequestKey key) {
        Future<ICraftingPlan> future = journal.planFuture();
        if (future == null || !future.isDone()) {
            journal.advanceTo(CraftLifecycle.PLANNING);
            return new CraftOutcome(SupplyStatus.AUTOCRAFT_PLANNING, key, CraftLifecycle.PLANNING, false);
        }
        try {
            return trySubmit(journal, attempt, view, crafting, key, future.get());
        } catch (Exception failed) {
            journal.bookFailure();
            return new CraftOutcome(SupplyStatus.AUTOCRAFT_FAILED, key, journal.state(), false);
        }
    }

    /**
     * The irreversible step, with every gate in front of it.
     * <p>
     * The ordering is the safety argument and it is: permissions, then request identity, then the live
     * grid observation, then the write-ahead, then the submission. The grid observation is last
     * because it is the one that has to be true at the instant of the call.
     */
    private static CraftOutcome trySubmit(CraftJournal journal,
            CraftAttempt attempt,
            @Nullable ColonyRequestView view,
            CraftingPort crafting,
            RequestKey key,
            @Nullable ICraftingPlan plan) {

        if (!attempt.state().maySubmit()) {
            return new CraftOutcome(SupplyStatus.AUTOCRAFT_ORPHANED, key, attempt.state(), false);
        }
        if (plan == null || plan.simulation()) {
            journal.bookFailure();
            return new CraftOutcome(SupplyStatus.AUTOCRAFT_FAILED, key, journal.state(), false);
        }

        SupplyStatus permission = preflight(crafting);
        if (permission != null) {
            journal.cancel();
            journal.close();
            return idle(permission, key);
        }

        if (!stillTheSameRequest(view, attempt)) {
            journal.cancel();
            journal.close();
            return idle(SupplyStatus.AUTOCRAFT_CANCELLED, key);
        }

        AEItemKey aeKey = AEItemKey.of(attempt.prototype());
        if (aeKey == null) {
            journal.bookFailure();
            return new CraftOutcome(SupplyStatus.UNSUPPORTED_NON_EXACT_REQUEST, key, journal.state(), false);
        }

        // THE duplicate-job gate. Deliberately the last thing before the call, and deliberately a read
        // of AE2's state rather than of ours.
        if (crafting.isAnyCpuCraftingExactly(aeKey)) {
            journal.cancel();
            journal.close();
            return idle(SupplyStatus.AUTOCRAFT_BLOCKED_BY_EXISTING_JOB, key);
        }
        if (!crafting.hasAnyCpu()) {
            journal.bookFailure();
            return new CraftOutcome(SupplyStatus.AUTOCRAFT_NO_CPU, key, journal.state(), false);
        }

        // Write ahead, then persist, then call. This is NOT claimed to be durable -- see
        // CraftLifecycle.SUBMISSION_IN_FLIGHT -- but it is what makes an interrupted submission
        // recognisable on load instead of indistinguishable from "never tried".
        journal.advanceTo(CraftLifecycle.SUBMISSION_IN_FLIGHT);
        journal.persistNow();

        CraftingPort.Submission submission = crafting.submit(plan);
        if (!submission.successful() || submission.link() == null) {
            journal.bookFailure();
            SupplyStatus status = submission.errorCode() == appeng.api.networking.crafting
                    .CraftingSubmitErrorCode.SECURITY_DENIED
                            ? SupplyStatus.CRAFTABLE_BUT_MISSING_CRAFT_PERMISSION
                            : SupplyStatus.AUTOCRAFT_FAILED;
            return new CraftOutcome(status, key, journal.state(), false);
        }

        journal.bookSubmission(submission.link());
        journal.persistNow();
        return new CraftOutcome(SupplyStatus.AUTOCRAFT_SUBMITTED, key, CraftLifecycle.ACTIVE, true);
    }

    private static CraftOutcome watchActiveJob(CraftJournal journal,
            CraftAttempt attempt,
            CraftingPort crafting,
            RequestKey key) {

        var link = journal.link();
        if (link == null) {
            // ACTIVE without a link cannot be proved. Quarantine rather than resubmit.
            journal.quarantine();
            return new CraftOutcome(SupplyStatus.AUTOCRAFT_ORPHANED, key,
                    CraftLifecycle.CRAFT_ORPHANED, false);
        }
        if (link.isCanceled()) {
            // AE2 killed it: a CraftingLinkNexus that stayed half-linked past its tickOfDeath, a
            // destroyed CPU, or an explicit cancellation elsewhere. Its ingredients were returned to
            // network storage by the CPU's own storeItems(); nothing here needs to compensate.
            journal.bookFailure();
            return new CraftOutcome(SupplyStatus.AUTOCRAFT_FAILED, key, journal.state(), false);
        }
        if (link.isDone()) {
            journal.advanceTo(CraftLifecycle.COMPLETED_AWAITING_OUTPUT);
            return new CraftOutcome(SupplyStatus.AUTOCRAFT_COMPLETED_AWAITING_OUTPUT, key,
                    CraftLifecycle.COMPLETED_AWAITING_OUTPUT, false);
        }

        // A permission revoked mid-job. AE2 does not retract an accepted job on its own, so the bridge
        // ends its own participation explicitly: cancel() reaches CraftingLinkNexus.cancel, the CPU
        // runs finishJob(false) and storeItems(), and every ingredient goes back into the network. No
        // item is destroyed, and the device stops consuming a grid it is no longer allowed to use.
        SupplyStatus permission = preflight(crafting);
        if (permission != null) {
            journal.cancel();
            journal.close();
            return idle(permission, key);
        }

        return new CraftOutcome(SupplyStatus.AUTOCRAFT_IN_PROGRESS, key, CraftLifecycle.ACTIVE, false);
    }

    /**
     * The job is done as far as AE2 is concerned. That is not the same as "the output exists", and it
     * is emphatically not "the request is satisfied" -- the bridge has to see the exact key in
     * ordinary storage and then take it out under its own {@code EXTRACT}.
     * <p>
     * Nothing is done here except wait, bounded, and then let go. The actual pickup is the ordinary
     * Round-22 delivery step, which runs on the same cycle and needs no help from this class.
     */
    private static CraftOutcome awaitOutput(CraftJournal journal, CraftAttempt attempt, RequestKey key) {
        if (attempt.failures() >= OUTPUT_OBSERVATION_STEPS) {
            // The job finished and the output never showed up. QUARANTINE rather than close, and the
            // difference matters: closing would free the device to open a fresh attempt for the same
            // still-open request, which -- repeated -- is exactly the silent retry loop that turns one
            // request into an unbounded stream of crafting jobs. The attempt is instead released only
            // when the request itself goes away (closeBecauseRequestSettled), at which point a second
            // job for it is impossible by definition.
            journal.quarantine();
            return new CraftOutcome(SupplyStatus.AUTOCRAFT_ORPHANED, key,
                    CraftLifecycle.CRAFT_ORPHANED, false);
        }
        // `failures` doubles as the observation counter in this state: it is the same "how many cycles
        // has this attempt failed to get anywhere" quantity, and keeping one counter keeps the
        // persisted record small. The state is NOT changed here -- only the counter moves.
        journal.bookObservation();
        return new CraftOutcome(SupplyStatus.AUTOCRAFT_COMPLETED_AWAITING_OUTPUT, key,
                CraftLifecycle.COMPLETED_AWAITING_OUTPUT, false);
    }

    /**
     * Retries a failed attempt <em>without closing it</em>, which is what makes the backoff bounded.
     *
     * <h2>Why not close and let the next cycle open a fresh attempt</h2>
     * Because the failure budget lives on the attempt. Closing after a failure would reset it, and the
     * device would then plan, submit, fail, close and plan again for ever -- a silent retry loop that
     * looks bounded per attempt while being unbounded per request. Round 23's own test 7.2 measured
     * exactly that: 200 cycles produced 67 submissions before this was fixed.
     * <p>
     * Keeping the attempt means {@link CraftAttempt#withFailure()} keeps counting, and at
     * {@link CraftAttempt#MAX_FAILURES} the attempt escalates to {@link CraftLifecycle#CRAFT_ORPHANED}
     * and stops permanently. The device is released when the request itself settles, and not before.
     */
    private static CraftOutcome retryInPlace(CraftJournal journal,
            CraftAttempt attempt,
            CraftingPort crafting,
            RequestKey key) {
        if (attempt.failures() >= CraftAttempt.MAX_FAILURES) {
            journal.quarantine();
            return new CraftOutcome(SupplyStatus.AUTOCRAFT_ORPHANED, key,
                    CraftLifecycle.CRAFT_ORPHANED, false);
        }
        AEItemKey aeKey = AEItemKey.of(attempt.prototype());
        if (aeKey == null || !crafting.isCraftable(aeKey)) {
            journal.quarantine();
            return new CraftOutcome(SupplyStatus.NOT_STORED, key, CraftLifecycle.CRAFT_ORPHANED, false);
        }
        journal.advanceTo(CraftLifecycle.PLANNING);
        journal.setPlanFuture(crafting.beginCalculation(aeKey, attempt.target()));
        return new CraftOutcome(SupplyStatus.AUTOCRAFT_PLANNING, key, CraftLifecycle.PLANNING, false);
    }

    // ------------------------------------------------------------------ opening a new attempt

    private static CraftOutcome startAttempt(CraftJournal journal,
            @Nullable ColonyRequestView view,
            CraftingPort crafting,
            @Nullable BridgeLifecycleService.Shortfall shortfall) {

        if (shortfall == null || shortfall.missing() <= 0) {
            return idle(SupplyStatus.NO_ELIGIBLE_REQUEST, null);
        }
        RequestKey key = shortfall.key();
        AEItemKey aeKey = AEItemKey.of(shortfall.prototype());
        if (aeKey == null) {
            return idle(SupplyStatus.UNSUPPORTED_NON_EXACT_REQUEST, key);
        }
        if (!crafting.isCraftable(aeKey)) {
            return idle(SupplyStatus.NOT_STORED, key);
        }

        SupplyStatus permission = preflight(crafting);
        if (permission != null) {
            return idle(permission, key);
        }
        if (crafting.isAnyCpuCraftingExactly(aeKey)) {
            // Somebody -- possibly a previous incarnation of this very device -- already has a job for
            // this exact key on this grid. Do not start a second one. The output of the existing job
            // will land in ordinary storage, where the stored-stock-first path collects it.
            return idle(SupplyStatus.AUTOCRAFT_BLOCKED_BY_EXISTING_JOB, key);
        }
        if (!crafting.hasAnyCpu()) {
            return idle(SupplyStatus.AUTOCRAFT_NO_CPU, key);
        }

        if (!journal.open(key, shortfall.prototype(), shortfall.needed(), shortfall.missing())) {
            // Unreachable: startAttempt is only called with no attempt. Asserted rather than assumed,
            // because a second attempt is exactly the thing that must be impossible.
            return idle(SupplyStatus.AUTOCRAFT_ORPHANED, key);
        }
        journal.setPlanFuture(crafting.beginCalculation(aeKey, shortfall.missing()));
        return new CraftOutcome(SupplyStatus.AUTOCRAFT_PLANNING, key, CraftLifecycle.PLANNING, false);
    }

    // ------------------------------------------------------------------ shared checks

    /**
     * @return the status to report when the device may not usefully autocraft, or {@code null} when
     *         both permissions are present. Never used as authorization -- AE2 decides that.
     */
    @Nullable
    private static SupplyStatus preflight(CraftingPort crafting) {
        if (!crafting.craftPermittedForStatusReport()) {
            return SupplyStatus.CRAFTABLE_BUT_MISSING_CRAFT_PERMISSION;
        }
        if (REQUIRES_CRAFT_AND_EXTRACT && !crafting.extractPermittedForStatusReport()) {
            return SupplyStatus.CRAFTABLE_BUT_MISSING_EXTRACT_PERMISSION;
        }
        return null;
    }

    /** Re-reads the live request and compares it against the attempt's fingerprint. */
    private static boolean stillTheSameRequest(@Nullable ColonyRequestView view, CraftAttempt attempt) {
        if (view == null || !view.isAvailable()) {
            return false;
        }
        return ReconciliationService.isUnchanged(view, attempt.key(), attempt.prototype(),
                attempt.needed());
    }

    /** @return the exact prototype an attempt is for, for diagnostics and tests. */
    @Nullable
    public static ItemStack prototypeOf(@Nullable CraftAttempt attempt) {
        return attempt == null ? null : attempt.prototype();
    }
}
