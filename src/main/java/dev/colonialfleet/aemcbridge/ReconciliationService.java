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

import com.minecolonies.api.colony.requestsystem.request.IRequest;
import com.minecolonies.api.colony.requestsystem.requestable.Stack;

import net.minecraft.world.item.ItemStack;

import org.jetbrains.annotations.Nullable;

/**
 * Asks MineColonies whether a request the bridge serviced is still a request.
 *
 * <h2>Why this is a re-lookup and never a cached copy</h2>
 * The bridge holds a {@link RequestKey}, which is a UUID, and nothing else about anyone else's state.
 * Every reconciliation goes back to {@code IRequestManager.getRequestForToken} through
 * {@link ColonyRequestView#lookup}. A cached {@code IRequest} would be a second, divergent copy of
 * the colony's truth, and the first time it diverged the bridge would either double-serve a finished
 * request or hold an escrow for one that had moved on.
 *
 * <h2>Three answers, three different safe actions</h2>
 * The distinction between {@link Verdict#UNAVAILABLE} and {@link Verdict#SETTLED} is load-bearing. An
 * unloaded colony must not look like a finished request, or a chunk unload would silently strand an
 * escrow's association; so "cannot tell" is its own answer and the caller simply waits.
 */
public final class ReconciliationService {

    private ReconciliationService() {
    }

    public enum Verdict {
        /** The request is still live and still asks for the same exact item. */
        STILL_OPEN,
        /**
         * The request is gone, terminal, or has mutated into something else (different item, or a
         * quantity the bridge's record no longer matches). In every one of those cases the bridge
         * must stop treating its escrow as belonging to that request.
         */
        SETTLED,
        /** The colony cannot be consulted right now. Nothing is concluded and nothing is changed. */
        UNAVAILABLE
    }

    /**
     * @param view the colony view; may report itself unavailable.
     * @param key  the persistent identity of the request the device serviced.
     */
    public static Verdict check(@Nullable ColonyRequestView view, @Nullable RequestKey key) {
        if (view == null || !view.isAvailable()) {
            return Verdict.UNAVAILABLE;
        }
        if (key == null) {
            // An orphaned escrow has no request to reconcile against. It is settled by definition:
            // there is nothing left that could still be waiting for it.
            return Verdict.SETTLED;
        }
        IRequest<?> live = view.lookup(key);
        if (live == null) {
            return Verdict.SETTLED;
        }
        return ExactRequestTarget.isSettled(live) ? Verdict.SETTLED : Verdict.STILL_OPEN;
    }

    /**
     * The stricter check used immediately before an irreversible extraction.
     * <p>
     * Being open is not enough: the request must still be the <em>same</em> request. MineColonies
     * requestables are immutable per token in practice, but the bridge does not rely on that -- it
     * re-reads the exact stack and the outstanding count and refuses if either moved. A quantity that
     * changed between discovery and extraction is a different transaction, and starting it under the
     * old record's accounting is how a double extraction would get in.
     *
     * @param expectedPrototype the exact item the record was opened for, count-insensitive.
     * @param expectedNeeded    the quantity the record was opened for.
     */
    public static boolean isUnchanged(@Nullable ColonyRequestView view,
            @Nullable RequestKey key,
            ItemStack expectedPrototype,
            int expectedNeeded) {
        if (view == null || !view.isAvailable() || key == null) {
            return false;
        }
        IRequest<?> live = view.lookup(key);
        if (live == null || ExactRequestTarget.isSettled(live)) {
            return false;
        }
        if (!(live.getRequest() instanceof Stack stackRequest)) {
            return false;
        }
        if (!stackRequest.matchDamage() || !stackRequest.matchNBT()) {
            return false;
        }
        ItemStack current = stackRequest.getStack();
        if (current == null || current.isEmpty()) {
            return false;
        }
        // Exact identity, AE2's definition: same item AND same component patch. Never a bare Item
        // comparison, so a renamed, damaged or enchanted variant is a different request.
        return ItemStack.isSameItemSameComponents(current, expectedPrototype)
                && stackRequest.getCount() == expectedNeeded;
    }
}
