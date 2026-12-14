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
 * Finds one real MineColonies request this device may service, without ever scanning the world.
 *
 * <h2>The cost contract</h2>
 * A cycle inspects at most {@link #DEFAULT_CITIZENS_PER_CYCLE} citizens of exactly <em>one</em>
 * colony -- the one this device is bound to -- and stops at the first eligible request. The cursor
 * persists across cycles inside the device, so a colony larger than the per-cycle budget is covered
 * over several cycles instead of in one long tick. Cycles themselves are gated by
 * {@link #DEFAULT_SCAN_INTERVAL_TICKS}.
 * <p>
 * What this rules out, explicitly, is the shape the brief forbids:
 * <pre>
 *   for every colony -> every building -> every request -> every tick
 * </pre>
 * There is no colony enumeration here at all, no building enumeration beyond the one work building
 * per inspected citizen, and no per-tick work.
 *
 * <h2>Determinism</h2>
 * The scan is a plain forward walk from the cursor with a wrap, and it returns the first match. Given
 * the same colony state and the same cursor it returns the same request every time, which is what
 * makes the duplicate-claim tests meaningful.
 */
public final class RequestDiscoveryService {

    /** Ticks between two scan cycles. 40 ticks = 2 seconds: responsive, and 1/40th of a per-tick cost. */
    public static final int DEFAULT_SCAN_INTERVAL_TICKS = 40;

    /** Citizens inspected per cycle. A bounded budget, not a colony-size-proportional one. */
    public static final int DEFAULT_CITIZENS_PER_CYCLE = 16;

    private RequestDiscoveryService() {
    }

    /**
     * A device's resumable position in its colony's citizen list.
     * <p>
     * Held in memory, not on disk, and that is a deliberate choice rather than an omission: the
     * cursor is a fairness hint, and losing it on reload only means the next scan starts at citizen
     * zero. It cannot cause a request to be serviced twice, because that is prevented by the
     * persisted {@link BridgeJournal}, not by the cursor.
     */
    public static final class Cursor {
        private int nextCitizenIndex;
        private long lastScanTick = Long.MIN_VALUE;

        public int nextCitizenIndex() {
            return nextCitizenIndex;
        }

        /** @return whether enough ticks have passed since the last cycle. */
        public boolean isDue(long gameTime, int intervalTicks) {
            return lastScanTick == Long.MIN_VALUE || gameTime - lastScanTick >= intervalTicks;
        }

        public void markScanned(long gameTime) {
            lastScanTick = gameTime;
        }

        void advanceTo(int index) {
            nextCitizenIndex = Math.max(0, index);
        }
    }

    /**
     * What one cycle found and what it cost.
     *
     * @param target             the request to service, or {@code null} when none was eligible.
     * @param citizensInspected  how many citizens this cycle actually looked at.
     * @param requestsInspected  how many requests this cycle actually looked at.
     */
    public record ScanResult(@Nullable ExactRequestTarget target, int citizensInspected, int requestsInspected) {

        public boolean found() {
            return target != null;
        }
    }

    /** Runs one bounded cycle with the default budget. */
    public static ScanResult scan(ColonyRequestView view, Cursor cursor) {
        return scan(view, cursor, DEFAULT_CITIZENS_PER_CYCLE);
    }

    /**
     * Runs one bounded cycle.
     *
     * @param view             the colony to look at. An unavailable colony costs nothing.
     * @param cursor           resumed from and advanced by this call.
     * @param citizensPerCycle the hard upper bound on citizens inspected.
     */
    public static ScanResult scan(ColonyRequestView view, Cursor cursor, int citizensPerCycle) {
        if (view == null || !view.isAvailable() || citizensPerCycle <= 0) {
            return new ScanResult(null, 0, 0);
        }
        int population = view.citizenCount();
        if (population <= 0) {
            cursor.advanceTo(0);
            return new ScanResult(null, 0, 0);
        }

        int budget = Math.min(citizensPerCycle, population);
        int start = cursor.nextCitizenIndex() % population;
        int citizensInspected = 0;
        int requestsInspected = 0;

        for (int step = 0; step < budget; step++) {
            int index = (start + step) % population;
            citizensInspected++;
            List<IRequest<?>> requests = view.openRequestsAt(index);
            for (IRequest<?> request : requests) {
                requestsInspected++;
                ExactRequestTarget target = ExactRequestTarget.tryResolve(view.colonyId(), request);
                if (target != null) {
                    // Round-robin fairness: resume PAST this citizen next cycle. The device is idle
                    // whenever it scans, so a found target that cannot be served right now (short
                    // stock, full warehouse, no grant) must not pin the cursor: re-offering the same
                    // citizen every cycle would starve every later citizen behind an unsatisfiable
                    // request. Retrying is still guaranteed -- once per full round instead of every
                    // cycle -- and a single-citizen colony is unaffected ((index + 1) % 1 == 0).
                    // A serviced request also moves on: it is open, so it will be re-found next round
                    // if it is still eligible.
                    cursor.advanceTo((index + 1) % population);
                    return new ScanResult(target, citizensInspected, requestsInspected);
                }
            }
        }

        cursor.advanceTo((start + budget) % population);
        return new ScanResult(null, citizensInspected, requestsInspected);
    }
}
