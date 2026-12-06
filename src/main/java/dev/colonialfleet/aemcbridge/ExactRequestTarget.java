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
import com.minecolonies.api.colony.requestsystem.request.RequestState;
import com.minecolonies.api.colony.requestsystem.requestable.IDeliverable;
import com.minecolonies.api.colony.requestsystem.requestable.Stack;
import com.minecolonies.api.colony.requestsystem.token.IToken;

import net.minecraft.world.item.ItemStack;

import java.util.EnumSet;
import java.util.Set;

/**
 * One MineColonies request that this bridge is willing to service, already reduced to a single
 * unambiguous {@link ItemStack}.
 * <p>
 * Round 19 services <em>only</em> requests that MineColonies itself declares exact. It does not
 * guess, does not normalise, and does not try to satisfy a broad requirement with a plausible
 * candidate. The eligibility test is therefore expressed entirely in terms of MineColonies' own
 * public contract rather than in terms of what the item happens to look like.
 *
 * @param token       the request's identity, re-read immediately before mutation to detect a race.
 * @param exactStack  the single concrete stack the request is for, count normalised to 1.
 * @param stillNeeded how many are still outstanding.
 */
public record ExactRequestTarget(IToken<?> token, ItemStack exactStack, int stillNeeded) {

    /**
     * Request states in which a request must never be serviced. Anything terminal, already-satisfied,
     * or in the middle of being handed over is off limits.
     */
    private static final Set<RequestState> TERMINAL_OR_SETTLED = EnumSet.of(
            RequestState.CANCELLED,
            RequestState.OVERRULED,
            RequestState.COMPLETED,
            RequestState.RECEIVED,
            RequestState.FINALIZING,
            RequestState.FAILED,
            RequestState.RESOLVED,
            RequestState.FOLLOWUP_IN_PROGRESS);

    /**
     * The Round 20 overload: the same exactness rule, plus the requirement that the request carries a
     * <em>re-findable</em> persistent identity.
     * <p>
     * A request whose token identifier is not a {@code UUID} cannot be rebuilt from disk and handed
     * back to {@code IRequestManager.getRequestForToken}, so the bridge could extract items for it
     * and then never be able to ask whether it still exists. That is precisely the situation in which
     * an escrow can neither be reconciled nor safely retried, so such a request is refused outright
     * rather than serviced on a guess. See {@link RequestKey}.
     *
     * @param colonyId the colony this request belongs to.
     * @return the exact target, or {@code null} if it is not exactly determinable or not re-findable.
     */
    public static ExactRequestTarget tryResolve(int colonyId, IRequest<?> request) {
        ExactRequestTarget target = tryResolve(request);
        if (target == null) {
            return null;
        }
        return RequestKey.ofToken(colonyId, target.token()) == null ? null : target;
    }

    /**
     * @return this target's persistent identity within the given colony, or {@code null} when it has
     *         none. Never derived from object identity, {@code hashCode()} or a position.
     */
    public RequestKey keyIn(int colonyId) {
        return RequestKey.ofToken(colonyId, token);
    }

    /**
     * Attempts to reduce an arbitrary MineColonies request to an exact target.
     *
     * <p>The rule, and the entire reason this is safe:
     * <ul>
     * <li>The requestable must be a {@link Stack}. It is the only {@code IDeliverable} in the
     *     MineColonies API that exposes a single concrete stack via {@link Stack#getStack()}.
     *     {@code StackList}, {@code Tool}, {@code Food}, {@code Burnable}, {@code RequestTag},
     *     {@code MinimumStack}, crafting and deliveryman requestables all describe a <em>family</em>
     *     of acceptable items and are rejected.</li>
     * <li>The {@code Stack} must additionally declare that it matches on <em>both</em>
     *     {@link Stack#matchDamage()} and {@link Stack#matchNBT()}. A {@code Stack} with either flag
     *     off is a fuzzy request by MineColonies' own definition -- servicing it with one specific
     *     key would be a guess.</li>
     * </ul>
     * Only when both hold is the request reducible to exactly one item key with no interpretation.
     *
     * @return the exact target, or {@code null} if this request is not exactly determinable.
     */
    public static ExactRequestTarget tryResolve(IRequest<?> request) {
        if (request == null || isSettled(request)) {
            return null;
        }
        if (!(request.getRequest() instanceof IDeliverable deliverable)) {
            return null;
        }
        if (!(deliverable instanceof Stack stackRequest)) {
            return null;
        }
        if (!stackRequest.matchDamage() || !stackRequest.matchNBT()) {
            return null;
        }
        ItemStack template = stackRequest.getStack();
        if (template == null || template.isEmpty()) {
            return null;
        }
        int needed = stackRequest.getCount();
        if (needed <= 0) {
            return null;
        }
        return new ExactRequestTarget(request.getId(), template.copyWithCount(1), needed);
    }

    /**
     * @return {@code true} when the request has reached a state in which no bridge should touch it.
     *         Re-checked immediately before the ME extraction so that a request settling between the
     *         scan and the mutation cannot cause items to move.
     */
    public static boolean isSettled(IRequest<?> request) {
        return request == null || TERMINAL_OR_SETTLED.contains(request.getState());
    }
}
