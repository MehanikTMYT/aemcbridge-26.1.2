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

/**
 * The bounded-transaction arithmetic, isolated from Minecraft so that it can be exercised
 * exhaustively without a game runtime.
 * <p>
 * The whole safety argument of the bridge rests on one rule: never move more than the smallest of
 * <em>what is still needed</em>, <em>what the network will actually give up</em>, and <em>what the
 * destination has already proven it can take</em>.
 */
public final class TransferMath {

    private TransferMath() {
    }

    /**
     * @param stillNeeded     how many the MineColonies request is still short of.
     * @param storedAvailable how many a MODULATE-free simulated extraction said the network would
     *                        hand over. A secured network that denies the device reports 0 here.
     * @param warehouseSpace  how many a simulated insert said the Warehouse would accept.
     * @return the amount that is safe to move, never negative, never above any of the three bounds.
     */
    public static long safeTransferAmount(long stillNeeded, long storedAvailable, long warehouseSpace) {
        long bounded = Math.min(Math.min(clampNonNegative(stillNeeded), clampNonNegative(storedAvailable)),
                clampNonNegative(warehouseSpace));
        return clampNonNegative(bounded);
    }

    /**
     * The escrow invariant of every invocation:
     * {@code extracted == insertedIntoWarehouse + escrowRemainder}.
     *
     * @return the remainder that must be placed into the device's persisted escrow so that nothing is
     *         destroyed, dropped, handed to a player, or silently re-injected.
     */
    public static long escrowRemainder(long extracted, long insertedIntoWarehouse) {
        long remainder = clampNonNegative(extracted) - clampNonNegative(insertedIntoWarehouse);
        if (remainder < 0) {
            // The destination reported accepting more than we ever extracted. That is a broken
            // IItemHandler, not a situation to paper over: refuse to invent a negative escrow.
            throw new IllegalStateException(
                    "Warehouse reported accepting " + insertedIntoWarehouse + " but only " + extracted
                            + " were extracted");
        }
        return remainder;
    }

    /** @return whether the escrow invariant holds for this invocation. */
    public static boolean invariantHolds(long extracted, long inserted, long escrow) {
        return extracted == inserted + escrow;
    }

    private static long clampNonNegative(long value) {
        return Math.max(0L, value);
    }
}
