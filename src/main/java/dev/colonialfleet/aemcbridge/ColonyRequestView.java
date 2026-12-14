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

import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * The bridge's entire read-only view of one MineColonies colony's request graph.
 * <p>
 * Deliberately four methods wide, and deliberately <em>indexed</em>. The index is not an
 * implementation detail leaking out: it is the contract that lets {@link RequestDiscoveryService}
 * resume a bounded scan exactly where it stopped, which is what keeps the cost per tick bounded
 * instead of proportional to colony size.
 *
 * <h2>Read-only by construction</h2>
 * There is no method here that changes anything. The bridge never writes a {@code RequestState},
 * never assigns a resolver and never touches the request graph; MineColonies stays the sole
 * authority on request lifecycle and the bridge only observes it. The one thing the bridge does that
 * MineColonies notices is putting physical items into the bound Warehouse's own storage, and
 * MineColonies' own machinery reacts to that on its own terms.
 */
public interface ColonyRequestView {

    /** @return the colony id, used to scope {@link RequestKey}s. */
    int colonyId();

    /** @return whether the colony is currently resolvable at all (loaded, existing, right dimension). */
    boolean isAvailable();

    /** @return how many citizens this colony has, i.e. the upper bound of the scan index. */
    int citizenCount();

    /**
     * @param citizenIndex a value in {@code [0, citizenCount())}.
     * @return the open requests reachable from that citizen's work building: the citizen's own
     *         requests plus the building's hut-owned requests (MineColonies' reserved index
     *         {@code -1}, see {@link LiveColonyRequestView#HUT_OWNED_REQUEST_INDEX}), never
     *         {@code null}. An out-of-range index yields an empty list rather than throwing,
     *         because the colony can shrink between two scan cycles.
     */
    List<IRequest<?>> openRequestsAt(int citizenIndex);

    /**
     * Re-finds a request by its persistent identity.
     *
     * @return the live request, or {@code null} when MineColonies no longer knows this token -- which
     *         is one of the two ways a request can be finished (the other being a terminal state on a
     *         request that is still present).
     */
    @Nullable
    IRequest<?> lookup(RequestKey key);
}
