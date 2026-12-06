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

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;

/**
 * Exactly one colony and exactly one Warehouse.
 * <p>
 * There is no colony browser and no multi-warehouse routing in Round 19, by design: a bridge that can
 * reach several colonies is a logistics graph, and a second logistics graph is precisely what this
 * round must not build. The binding is a small persisted fact, not a cached copy of anyone else's
 * state -- no request list, no inventory snapshot, nothing that could go stale and then be believed.
 *
 * @param colonyId     the MineColonies colony id.
 * @param dimension    the dimension the colony and Warehouse live in.
 * @param warehousePos the position of the bound Warehouse building.
 */
public record BridgeBinding(int colonyId, ResourceKey<Level> dimension, BlockPos warehousePos) {

    private static final String TAG_COLONY = "colonyId";
    private static final String TAG_DIMENSION = "dimension";
    private static final String TAG_WAREHOUSE = "warehousePos";

    public void save(ValueOutput output) {
        output.putInt(TAG_COLONY, colonyId);
        output.store(TAG_DIMENSION, Level.RESOURCE_KEY_CODEC, dimension);
        output.putLong(TAG_WAREHOUSE, warehousePos.asLong());
    }

    /** @return the persisted binding, or {@code null} when this device has never been linked. */
    public static BridgeBinding load(ValueInput input) {
        var colonyId = input.getInt(TAG_COLONY);
        var dimension = input.read(TAG_DIMENSION, Level.RESOURCE_KEY_CODEC);
        var packedPos = input.getLong(TAG_WAREHOUSE);
        if (colonyId.isEmpty() || dimension.isEmpty() || packedPos.isEmpty()) {
            return null;
        }
        return new BridgeBinding(colonyId.get(), dimension.get(), BlockPos.of(packedPos.get()));
    }
}
