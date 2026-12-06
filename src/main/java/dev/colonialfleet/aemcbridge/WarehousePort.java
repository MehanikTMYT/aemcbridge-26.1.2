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

import net.minecraft.world.item.ItemStack;

/**
 * The bridge's entire view of the bound MineColonies Warehouse: how much it would take, and how much
 * it really took.
 * <p>
 * Nothing here reads, writes, or reasons about the MineColonies request graph. The bridge puts a
 * physical item into physical storage and stops; MineColonies' own warehouse request resolvers
 * observe the new stock on their own cycle and remain the sole authority on request lifecycle.
 */
public interface WarehousePort {

    /**
     * PROBE. Reports how many of {@code prototype} the Warehouse would accept right now.
     *
     * <h2>Contract</h2>
     * <ul>
     *   <li><b>Never mutates.</b> Not the destination inventory, not the MineColonies request graph,
     *       not the escrow, not the bridge journal. No transaction may be opened, because an aborted
     *       transaction is not the same thing as no transaction against a destination whose side
     *       effects are not journalled (see {@code RackWarehousePort} for the measured case).</li>
     *   <li><b>Idempotent and observation-free.</b> Calling it once, ten times or a hundred times must
     *       leave the world identical and must return the same answer, given an otherwise unchanged
     *       world.</li>
     *   <li><b>Advisory only.</b> The answer is a hint used to decide whether to touch AE2 at all. It
     *       is not a reservation and it is not a promise; nothing may be credited to a request on the
     *       strength of it.</li>
     * </ul>
     *
     * @return an estimate of the acceptable quantity, clamped to {@code amount}.
     */
    long simulateInsert(ItemStack prototype, long amount);

    /**
     * COMMIT. Really inserts up to {@code amount}.
     *
     * <h2>Contract</h2>
     * <ul>
     *   <li><b>Runs at most once per delivery attempt.</b> The caller books the returned count against
     *       the escrow before the next step is allowed to run.</li>
     *   <li><b>Returns the exact accepted count</b>, which may be less than {@code amount} and may be
     *       zero. It is never inferred from the requested quantity and never from an earlier
     *       {@link #simulateInsert}.</li>
     *   <li>A shortfall is an ordinary outcome, not an error: the remainder stays escrowed and the
     *       MineColonies request stays open. There is no path on which a partial insert reports
     *       success for the full amount.</li>
     * </ul>
     *
     * @return how many were actually accepted.
     */
    long insert(ItemStack prototype, long amount);
}
