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
 * The full, auditable outcome of one one-shot supply invocation.
 *
 * @param status    what happened.
 * @param target    the exact item involved, or {@link ItemStack#EMPTY} when nothing was resolved.
 * @param extracted how many left the ME network.
 * @param inserted  how many the Warehouse accepted.
 * @param escrowed  how many were placed into the device's persisted escrow.
 */
public record SupplyResult(SupplyStatus status, ItemStack target, long extracted, long inserted, long escrowed) {

    public SupplyResult {
        if (!TransferMath.invariantHolds(extracted, inserted, escrowed)) {
            throw new IllegalStateException("escrow invariant violated: extracted=" + extracted
                    + " inserted=" + inserted + " escrowed=" + escrowed);
        }
    }

    public static SupplyResult noop(SupplyStatus status) {
        return new SupplyResult(status, ItemStack.EMPTY, 0, 0, 0);
    }

    public static SupplyResult noop(SupplyStatus status, ItemStack target) {
        return new SupplyResult(status, target, 0, 0, 0);
    }
}
