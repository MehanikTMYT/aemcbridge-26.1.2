/*
 * AE2 MineColonies Bridge
 * Copyright (c) 2026 Colonial & AE Fleet
 *
 * This library is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Lesser General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 *
 * Clean-room implementation. The state set below was derived from reading AE2's own
 * ICraftingService / ICraftingLink / CraftingLinkNexus contracts; no GPL project's state machine was
 * consulted, copied or translated.
 */
package dev.colonialfleet.aemcbridge;

/**
 * The bridge-side lifecycle of one autocrafting attempt for one MineColonies request.
 *
 * <h2>This is not AE2's state and it is not MineColonies' state</h2>
 * AE2 owns the crafting job; its truth lives in {@code ExecutingCraftingJob} on the CPU and in the
 * {@code CraftingLinkNexus} keyed by the job's {@code craftId}. MineColonies owns the request. What
 * this enum records is solely <em>how far the bridge has committed</em>, because that is the only
 * thing a crash can leave inconsistent on our side.
 *
 * <h2>Why Round 22's "it all fits in one tick" argument does NOT apply here</h2>
 * Round 22 could argue that {@link RequestLifecycle#DELIVERY_IN_FLIGHT} never reaches disk, because
 * the write-ahead, the insert and the booking were straight-line code inside a single server tick and
 * no chunk save can interleave with them. A crafting job is the opposite: an {@code ICraftingLink}
 * is alive for many ticks and is explicitly required by AE2 to be persisted
 * ({@code ICraftingService#submitJob} javadoc). So the durability of this state machine has to be
 * argued from scratch, and it is -- see {@link #SUBMISSION_IN_FLIGHT} and {@link #CRAFT_ORPHANED}.
 *
 * <h2>The gate that does not depend on this enum at all</h2>
 * The primary defence against a duplicate {@code submitJob} is deliberately <em>not</em> a persisted
 * bridge state. It is a live observation of the grid through public AE2 API
 * ({@link CraftingPort#isAnyCpuCraftingExactly}), because that reads AE2's own persisted CPU state --
 * the same authority that would host the duplicate -- and therefore survives losing everything on
 * this side. This enum is the second line, for the mirror case where the bridge's bytes survived and
 * AE2's did not.
 */
public enum CraftLifecycle {

    /**
     * A crafting calculation has been started and its {@code Future<ICraftingPlan>} is outstanding.
     * <p>
     * The future is deliberately <b>not</b> persisted: AE2 computes it on a worker thread from live
     * grid contents, so a plan that survived a restart would be a stale description of a network that
     * has since changed. A restart in this state simply re-plans, which is safe because nothing has
     * been submitted.
     */
    PLANNING,

    /** A complete (non-simulation) plan exists and is waiting for the pre-submit revalidation. */
    READY_TO_SUBMIT,

    /**
     * Write-ahead marker: {@code submitJob} is about to be, or has just been, called.
     *
     * <h2>What it is worth, stated honestly</h2>
     * {@code persistNow()} is {@code BlockEntity.setChanged()}, which raises a dirty flag and writes
     * nothing. So this marker is <em>not</em> a durability barrier and is not claimed to be one. What
     * it does buy is a recognisable signature: a record that comes off disk in this state is one where
     * the bridge's own bytes were written at a moment when it could not yet know whether AE2 had
     * accepted a job. {@link CraftAttempt#settleSubmissionAfterCrash()} resolves that signature by
     * quarantining it as {@link #CRAFT_ORPHANED}, never by guessing in either direction.
     */
    SUBMISSION_IN_FLIGHT,

    /** AE2 accepted the job and the bridge holds the resulting {@code ICraftingLink}. */
    ACTIVE,

    /**
     * The link reports {@code isDone()}. The job finished as far as AE2 is concerned.
     * <p>
     * This is emphatically <b>not</b> "delivered", and not even "the output exists yet". AE2 pushes a
     * job's final output at the requester first and ignores whatever the requester declines
     * ({@code CraftingCpuLogic.insert}); the bridge declines all of it on purpose so that the output
     * lands in ordinary network storage instead. Observing it there is a separate step with its own
     * bounded window.
     */
    COMPLETED_AWAITING_OUTPUT,

    /**
     * The submission was refused by AE2, or AE2 cancelled the job. Terminal for this attempt; a new
     * attempt may be opened only after a bounded backoff.
     */
    FAILED,

    /**
     * The bridge cancelled its own link, because the request went away, the fingerprint changed, or a
     * permission it needs was revoked. Terminal for this attempt.
     */
    CANCELLED,

    /**
     * Quarantine: the bridge cannot prove whether an AE2 job exists for this attempt.
     *
     * <h2>Structural, not advisory</h2>
     * This state is excluded from {@link #mayPlan()} and {@link #maySubmit()}, so the bridge
     * <em>cannot</em> automatically create another job for a quarantined attempt. That is the same
     * shape of guarantee Round 22 built for the escrow with
     * {@link RequestLifecycle#ESCROW_ORPHANED}: a property of the reachable state graph rather than a
     * rule callers are asked to remember.
     *
     * <h2>And what it costs</h2>
     * Nothing is destroyed. Any output the unproven job eventually produces stays in AE storage and
     * is AE-network-owned (brief invariant: crafted output is not escrow until a real DEVICE
     * extraction succeeds), where the ordinary stored-stock-first path will find it and deliver it
     * through the unchanged Round-22 protocol.
     */
    CRAFT_ORPHANED;

    /** @return whether a new crafting calculation may be started from this state. */
    public boolean mayPlan() {
        return this == FAILED || this == CANCELLED;
    }

    /**
     * @return whether {@code submitJob} may be called from this state. Only a plan that has been
     *         computed and not yet submitted qualifies; every uncertain or terminal state is excluded,
     *         which is what makes "at most one outstanding job per attempt" structural.
     */
    public boolean maySubmit() {
        return this == READY_TO_SUBMIT;
    }

    /** @return whether an AE2 crafting job may still be running for this attempt. */
    public boolean isLive() {
        return this == SUBMISSION_IN_FLIGHT || this == ACTIVE || this == COMPLETED_AWAITING_OUTPUT;
    }

    /** @return whether this attempt is finished and may be closed to make room for another. */
    public boolean isTerminal() {
        return this == FAILED || this == CANCELLED || this == CRAFT_ORPHANED;
    }

    /**
     * @return whether an attempt loaded in this state must be settled before anything else happens.
     *         Only {@link #SUBMISSION_IN_FLIGHT} is ambiguous on load; every other state describes a
     *         fact that had already been decided when the bytes were written.
     */
    public boolean needsCrashResolution() {
        return this == SUBMISSION_IN_FLIGHT;
    }
}
