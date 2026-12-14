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

import com.minecolonies.api.colony.ICitizenData;
import com.minecolonies.api.colony.IColony;
import com.minecolonies.api.colony.buildings.IBuilding;
import com.minecolonies.api.colony.requestsystem.request.IRequest;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Binds {@link ColonyRequestView} to a real MineColonies colony, through public
 * {@code com.minecolonies.api} interfaces only.
 *
 * <h2>The three public APIs this is built on, and why each</h2>
 * <ul>
 * <li>{@code IColony.getCitizenManager().getCitizens()} -- the enumerable, index-stable-per-cycle
 *     population. The citizen walk is the scan's bounded cursor space.</li>
 * <li>{@code IBuilding.getOpenRequests(int citizenId)} -- the building's own list of open requests
 *     keyed by citizen id. This is MineColonies' published accessor; nothing is read out of a
 *     {@code core.*} field and nothing is reflected. Two keys matter: the citizen's own id, and the
 *     reserved index {@code -1}, under which MineColonies files <em>hut-owned</em> requests -- those
 *     created through the no-citizen overload {@code AbstractBuilding.createRequest(requested,
 *     async)}, which is exactly how {@code BuildingResourcesModule} files the builder's standard
 *     material requests. Reading only citizen-keyed lists made every hut-owned request invisible to
 *     discovery (Stage 3.1.3 Wave 4 differential matrix, cell b2: {@code requestsInspected=0}
 *     while the very same request was matchable by {@link ExactRequestTarget}).</li>
 * <li>{@code IColony.getRequestManager().getRequestForToken(IToken)} -- the authoritative re-lookup
 *     by persistent identity. This is the reconciliation path: it is the only way to ask "is the
 *     request I serviced still a thing?" without keeping a stale copy of someone else's state.</li>
 * </ul>
 *
 * <h2>Snapshot semantics</h2>
 * The citizen list is captured once per view instance, and a view instance lives for exactly one
 * scan cycle. Within a cycle the index is therefore stable; across cycles the population may change
 * and the cursor may land somewhere slightly different, which is harmless -- discovery is a hint, and
 * every claim is re-validated against the live request before anything moves.
 */
public final class LiveColonyRequestView implements ColonyRequestView {

    /**
     * The reserved citizen id under which MineColonies stores <em>hut-owned</em> requests:
     * {@code AbstractBuilding.createRequest(requested, async)} calls
     * {@code addRequestToMaps(-1, token, ...)}, and that is the overload {@code BuildingResourcesModule}
     * uses to file the builder's standard material requests. A view that only ever asks for
     * citizen-keyed lists never sees them.
     */
    static final int HUT_OWNED_REQUEST_INDEX = -1;

    @Nullable
    private final IColony colony;
    private final int colonyId;
    private final List<ICitizenData> citizens;

    public LiveColonyRequestView(@Nullable IColony colony, int fallbackColonyId) {
        this.colony = colony;
        this.colonyId = colony != null ? colony.getID() : fallbackColonyId;
        this.citizens = snapshotCitizens(colony);
    }

    private static List<ICitizenData> snapshotCitizens(@Nullable IColony colony) {
        if (colony == null) {
            return List.of();
        }
        List<ICitizenData> live = colony.getCitizenManager().getCitizens();
        return live == null ? List.of() : new ArrayList<>(live);
    }

    @Override
    public int colonyId() {
        return colonyId;
    }

    @Override
    public boolean isAvailable() {
        return colony != null;
    }

    @Override
    public int citizenCount() {
        return citizens.size();
    }

    @Override
    public List<IRequest<?>> openRequestsAt(int citizenIndex) {
        if (citizenIndex < 0 || citizenIndex >= citizens.size()) {
            return List.of();
        }
        ICitizenData citizen = citizens.get(citizenIndex);
        if (citizen == null) {
            return List.of();
        }
        IBuilding workBuilding = citizen.getWorkBuilding();
        if (workBuilding == null) {
            return List.of();
        }
        // Citizen-owned first, then the building's own hut-owned requests (index -1). Both lists
        // come from the same published accessor, so the cost stays one work building per inspected
        // citizen; the dedup keeps a request that somehow appears under both keys offered once.
        // Known scope limit, documented rather than papered over: a hut-owned request on a building
        // with no worker at all is still unreachable through this walk. Every workerless building
        // is outside the citizen walk by construction, and widening to colony-wide building
        // enumeration is exactly the unbounded scan this class exists to avoid.
        LinkedHashSet<IRequest<?>> merged = new LinkedHashSet<>();
        addAll(workBuilding.getOpenRequests(citizen.getId()), merged);
        addAll(workBuilding.getOpenRequests(HUT_OWNED_REQUEST_INDEX), merged);
        return new ArrayList<>(merged);
    }

    private static void addAll(@Nullable Collection<IRequest<?>> source, Set<IRequest<?>> target) {
        if (source != null) {
            for (IRequest<?> request : source) {
                if (request != null) {
                    target.add(request);
                }
            }
        }
    }

    @Override
    @Nullable
    public IRequest<?> lookup(RequestKey key) {
        if (colony == null || key == null || key.colonyId() != colonyId) {
            return null;
        }
        try {
            return colony.getRequestManager().getRequestForToken(key.toToken());
        } catch (IllegalArgumentException unknownToken) {
            // The published contract of getRequestForToken is to throw for a token it does not know.
            // For the bridge, "not known any more" and "gone" are the same fact, so this is a normal
            // outcome of reconciliation rather than an error.
            return null;
        } catch (RuntimeException broken) {
            // A colony mid-teardown can throw from deeper in the datastore. This is reported as
            // "gone" as well, which makes the caller orphan the escrow rather than reconcile it.
            // Orphaning is the conservative direction: it keeps every held item and only costs a
            // manual re-service. Reconciling on a transient failure would be the direction that
            // loses items, and that is the one that must be impossible.
            return null;
        }
    }
}
