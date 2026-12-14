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

import appeng.api.config.Actionable;
import appeng.api.networking.IGrid;
import appeng.api.networking.security.IActionSource;
import appeng.api.networking.security.ISecurityService;
import appeng.api.networking.security.SecurityPermissions;
import appeng.api.stacks.AEItemKey;
import appeng.api.storage.MEStorage;

/**
 * Binds {@link StoragePort} to an ordinary AE2 grid.
 * <p>
 * Everything this class does goes through {@code IGrid.getStorageService().getInventory()}. That is
 * the same {@link MEStorage} any other device sees, already wrapped by the network's security-aware
 * decorator. AE2 checks {@code EXTRACT} for supply and {@code INJECT} for returns.
 * <p>
 * The action source is built with {@link IActionSource#ofMachine(appeng.api.networking.security.IActionHost)}
 * and never with {@code ofPlayer} or {@code empty}. That choice is the whole security design: AE2
 * resolves a player-bearing source to a player principal and short-circuits the machine branch
 * entirely, so passing a player here -- even the player who clicked -- would silently convert this
 * device's actions into that player's actions and let a player grant leak into the device.
 */
public final class GridStoragePort implements StoragePort {

    private final IGrid grid;
    private final IActionSource deviceSource;

    public GridStoragePort(IGrid grid, IActionSource deviceSource) {
        this.grid = grid;
        this.deviceSource = deviceSource;
    }

    private MEStorage inventory() {
        return grid.getStorageService().getInventory();
    }

    @Override
    public long simulateExtract(AEItemKey key, long amount) {
        if (amount <= 0) {
            return 0;
        }
        return inventory().extract(key, amount, Actionable.SIMULATE, deviceSource);
    }

    @Override
    public long extract(AEItemKey key, long amount) {
        if (amount <= 0) {
            return 0;
        }
        return inventory().extract(key, amount, Actionable.MODULATE, deviceSource);
    }

    @Override
    public long insert(AEItemKey key, long amount) {
        if (amount <= 0) {
            return 0;
        }
        return inventory().insert(key, amount, Actionable.MODULATE, deviceSource);
    }

    @Override
    public boolean isCraftable(AEItemKey key) {
        // Read-only. Round 19 never calls the crafting service to plan or submit a job.
        return grid.getCraftingService().isCraftable(key);
    }

    @Override
    public boolean extractPermittedForStatusReport() {
        ISecurityService security = grid.getService(ISecurityService.class);
        return security == null || security.hasPermission(deviceSource, SecurityPermissions.EXTRACT);
    }
}
