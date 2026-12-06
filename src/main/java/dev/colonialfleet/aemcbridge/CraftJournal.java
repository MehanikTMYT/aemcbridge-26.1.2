/*
 * AE2 MineColonies Bridge
 * Copyright (c) 2026 Colonial & AE Fleet
 *
 * This library is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Lesser General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 *
 * Clean-room implementation. The persist/rehydrate shape follows the contract stated in AE2's own
 * ICraftingService#submitJob javadoc and uses only appeng.api.* entry points.
 */
package dev.colonialfleet.aemcbridge;

import appeng.api.networking.crafting.ICraftingLink;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.networking.crafting.ICraftingRequester;
import appeng.api.storage.StorageHelper;

import com.google.common.collect.ImmutableSet;

import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;

import org.jetbrains.annotations.Nullable;

import java.util.concurrent.Future;

/**
 * One device's record of the single autocrafting attempt it currently owns.
 *
 * <h2>One at a time, for the same reason the escrow is</h2>
 * {@code MAX_ACTIVE_CRAFT_ATTEMPTS_PER_REQUEST = 1} is not enforced by a counter that could drift; it
 * is enforced by there being exactly one nullable field. A second attempt cannot be represented, so
 * repeated discovery of the same request, a duplicate tick, a chunk reload and a restart all converge
 * on the same single record.
 *
 * <h2>What is persisted and what deliberately is not</h2>
 * <ul>
 * <li>{@link CraftAttempt} -- persisted. It is the bridge's own commitment record.</li>
 * <li>{@link ICraftingLink} -- persisted, through AE2's own {@code link.writeToNBT(ValueOutput)}, and
 *     rehydrated through the public {@code StorageHelper.loadCraftingLink(ValueInput,
 *     ICraftingRequester)}. This is exactly what {@code ICraftingService#submitJob} instructs a
 *     requesting machine to do, and it is what allows {@code CraftingService.addNode} to re-tie the
 *     link to the CPU's own half by {@code craftId} after a chunk unload or a restart. No CPU is
 *     scanned and nothing internal is touched.</li>
 * <li>{@code Future<ICraftingPlan>} -- <b>never</b> persisted. AE2 computes a plan on a worker thread
 *     against live grid contents; a plan that survived a restart would describe a network that no
 *     longer exists. A restart during planning therefore re-plans, which is safe precisely because
 *     nothing was submitted.</li>
 * </ul>
 */
public final class CraftJournal {

    private static final String TAG_ATTEMPT = "attempt";
    private static final String TAG_LINK = "link";

    @Nullable
    private CraftAttempt attempt;

    /**
     * The live link. Transient in the Java sense but persisted through {@link #save}; it is a live
     * object bound to a grid and cannot simply be deserialised into the same instance.
     */
    @Nullable
    private ICraftingLink link;

    /** The outstanding calculation. In memory only, on purpose -- see the class comment. */
    @Nullable
    private Future<ICraftingPlan> planFuture;

    private BridgeJournal.Durability durability = BridgeJournal.Durability.NONE;

    /** The next generation to mint. Persisted with the attempt so it never repeats across a restart. */
    private long nextGeneration = 1L;

    public void setDurability(BridgeJournal.Durability durability) {
        this.durability = durability == null ? BridgeJournal.Durability.NONE : durability;
    }

    /**
     * Flushes the current attempt.
     * <p>
     * Called immediately after the {@link CraftLifecycle#SUBMISSION_IN_FLIGHT} write-ahead and nowhere
     * else. It is <b>not</b> claimed to be a durability barrier -- see that constant's own
     * documentation -- and no safety property of this round rests on it.
     */
    public void persistNow() {
        durability.persist();
    }

    @Nullable
    public CraftAttempt attempt() {
        return attempt;
    }

    @Nullable
    public ICraftingLink link() {
        return link;
    }

    @Nullable
    public Future<ICraftingPlan> planFuture() {
        return planFuture;
    }

    public boolean isIdle() {
        return attempt == null;
    }

    /** @return the state of the current attempt, or {@code null} when there is none. */
    @Nullable
    public CraftLifecycle state() {
        return attempt == null ? null : attempt.state();
    }

    /**
     * Opens a new attempt.
     *
     * @return {@code true} when the attempt was opened, {@code false} when one already exists. Seeing
     *         the same request again must not start a second attempt, and that is enforced here rather
     *         than at every call site.
     */
    public boolean open(RequestKey key, ItemStack prototype, int needed, int target) {
        if (attempt != null) {
            return false;
        }
        attempt = CraftAttempt.open(key, prototype, needed, target, nextGeneration++);
        return true;
    }

    public void setPlanFuture(@Nullable Future<ICraftingPlan> future) {
        this.planFuture = future;
    }

    public void advanceTo(CraftLifecycle next) {
        requireAttempt();
        attempt = attempt.withState(next);
    }

    /** Records a successful submission: the link is kept and the attempt becomes ACTIVE. */
    public void bookSubmission(ICraftingLink submitted) {
        requireAttempt();
        this.link = submitted;
        this.planFuture = null;
        attempt = attempt.withCraftId(submitted == null ? null : submitted.getCraftingID())
                .withState(CraftLifecycle.ACTIVE);
    }

    /**
     * Counts one more fruitless observation cycle without changing the lifecycle state.
     * <p>
     * Used while waiting for a completed job's output to appear in ordinary storage. It shares the
     * attempt's {@code failures} counter deliberately: both mean "this attempt has now gone another
     * cycle without getting anywhere", and one counter is one thing to persist and one thing to reason
     * about.
     */
    public void bookObservation() {
        requireAttempt();
        CraftLifecycle keep = attempt.state();
        attempt = attempt.withFailure().withState(keep);
    }

    /** Records a refused submission, applying the bounded-backoff escalation. */
    public void bookFailure() {
        requireAttempt();
        this.link = null;
        this.planFuture = null;
        attempt = attempt.withFailure();
    }

    /**
     * Cancels the AE2 job if there is one, then marks the attempt cancelled.
     * <p>
     * {@code ICraftingLink.cancel()} is AE2's own public cancellation entry point and is what
     * {@code MultiCraftingTracker.cancel} calls. It reaches {@code CraftingLinkNexus.cancel}, which
     * cancels the CPU's half too; the CPU then runs {@code finishJob(false)} and
     * {@code storeItems()}, which puts every ingredient it was holding back into network storage.
     * Nothing is destroyed and the bridge does not touch the CPU itself.
     */
    public void cancel() {
        if (link != null) {
            link.cancel();
            link = null;
        }
        if (planFuture != null) {
            planFuture.cancel(true);
            planFuture = null;
        }
        if (attempt != null) {
            attempt = attempt.withState(CraftLifecycle.CANCELLED);
        }
    }

    /** Quarantines the attempt: no further plan, no further submission, ever, for this attempt. */
    public void quarantine() {
        this.planFuture = null;
        if (attempt != null) {
            attempt = attempt.withState(CraftLifecycle.CRAFT_ORPHANED);
        }
    }

    /**
     * Drops a finished attempt so the device can consider a new one.
     * <p>
     * Refuses while a job could still be live, because forgetting a live attempt is precisely how the
     * bridge would end up submitting a second job for the same request.
     */
    public void close() {
        if (attempt != null && attempt.state().isLive()) {
            throw new IllegalStateException("refusing to close a craft attempt in state "
                    + attempt.state() + "; a live job would be forgotten and could be resubmitted");
        }
        attempt = null;
        link = null;
        planFuture = null;
    }

    /**
     * AE2's own notification that a link has died (completed or cancelled).
     * <p>
     * {@code ICraftingRequester.jobStateChange} javadoc: "after this call the crafting link is 'dead'
     * and should be discarded." Discarding it here is what makes a job that AE2 killed -- for example
     * because its {@code CraftingLinkNexus} exceeded {@code tickOfDeath} while half-linked -- visible
     * to the bridge as a terminal attempt rather than as a job that is still running.
     */
    public void onJobStateChange(ICraftingLink changed) {
        if (link == null || changed == null || !link.getCraftingID().equals(changed.getCraftingID())) {
            return;
        }
        boolean cancelled = changed.isCanceled();
        this.link = null;
        if (attempt == null) {
            return;
        }
        attempt = cancelled ? attempt.withFailure()
                : attempt.withState(CraftLifecycle.COMPLETED_AWAITING_OUTPUT);
    }

    /**
     * @return the links this device wants AE2 to re-tie to their CPUs. AE2 calls this from
     *         {@code CraftingService.addNode} on every grid join, which is what makes a chunk reload
     *         and a server restart converge on the same reattachment path.
     */
    public ImmutableSet<ICraftingLink> requestedJobs() {
        if (link == null || link.isCanceled() || link.isDone()) {
            return ImmutableSet.of();
        }
        return ImmutableSet.of(link);
    }

    public void save(ValueOutput output) {
        output.putLong("nextGeneration", nextGeneration);
        if (attempt != null) {
            attempt.save(output.child(TAG_ATTEMPT));
        }
        if (link != null && !link.isCanceled() && !link.isDone()) {
            link.writeToNBT(output.child(TAG_LINK));
        }
    }

    /**
     * @param requester the device itself. AE2 needs it at load time because a requester-side
     *                  {@code CraftingLink} is constructed bound to its requester.
     */
    public void load(ValueInput input, ICraftingRequester requester) {
        nextGeneration = Math.max(1L, input.getLongOr("nextGeneration", 1L));
        attempt = input.child(TAG_ATTEMPT).map(CraftAttempt::load).orElse(null);
        if (attempt != null) {
            nextGeneration = Math.max(nextGeneration, attempt.generation() + 1);
        }
        link = input.child(TAG_LINK)
                .map(child -> StorageHelper.loadCraftingLink(child, requester))
                .orElse(null);
        if (link != null && (link.isCanceled() || link.isDone())) {
            link = null;
        }
        // A persisted attempt that believed it was ACTIVE but has no link to show for it cannot prove
        // its job exists, so it is quarantined rather than resumed or resubmitted.
        if (attempt != null && link == null && attempt.state() == CraftLifecycle.ACTIVE) {
            attempt = attempt.withState(CraftLifecycle.CRAFT_ORPHANED);
        }
    }

    private void requireAttempt() {
        if (attempt == null) {
            throw new IllegalStateException("no craft attempt is active on this device");
        }
    }
}
