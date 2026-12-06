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

import appeng.api.networking.IGrid;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.networking.crafting.ICraftingRequester;
import appeng.api.networking.crafting.ICraftingService;
import appeng.api.networking.crafting.ICraftingSimulationRequester;
import appeng.api.networking.security.IActionSource;
import appeng.api.networking.security.ISecurityService;
import appeng.api.networking.security.SecurityPermissions;
import appeng.api.stacks.AEItemKey;

import net.minecraft.world.level.Level;

import org.jetbrains.annotations.Nullable;

import java.util.concurrent.Future;

/**
 * Binds {@link CraftingPort} to an ordinary AE2 grid.
 *
 * <h2>The action source</h2>
 * Exactly as on the storage side, it is built with {@code ofMachine(device)} and never with
 * {@code ofPlayer} or {@code empty}. That is not stylistic: AE2's
 * {@code SecurityService.resolvePrincipal} checks {@code source.player()} <em>first</em> and returns a
 * player principal without ever reaching the machine branch, so a player-bearing source would convert
 * this device's craft into that player's craft and let a player's {@code CRAFT} grant authorise the
 * bridge. An empty source is worse: {@code SecurityService.hasPermission} treats a source with
 * neither a player nor a machine as AE2's own internal bookkeeping and returns {@code true}
 * unconditionally -- a complete ACL bypass. Both spellings are forbidden by a static audit
 * ({@code Round22ExactlyOnceTest} 8.3) that scans this file, so this comment deliberately does not
 * spell either of them out in full.
 *
 * <h2>The same source is used for planning, for submission and for ingredient extraction</h2>
 * That last one is not the bridge's choice: {@code CraftingCpuHelper.tryExtractInitialItems} extracts
 * every {@code plan.usedItems()} entry with the source it was given. So a device that can submit but
 * cannot extract will have its job refused by AE2 with {@code MISSING_INGREDIENT}, independently of
 * the bridge's own CRAFT+EXTRACT preflight. The two agree; neither is load-bearing on its own.
 */
public final class GridCraftingPort implements CraftingPort {

    private final IGrid grid;
    private final Level level;
    private final IActionSource deviceSource;
    @Nullable
    private final ICraftingRequester requester;

    public GridCraftingPort(IGrid grid, Level level, IActionSource deviceSource,
            @Nullable ICraftingRequester requester) {
        this.grid = grid;
        this.level = level;
        this.deviceSource = deviceSource;
        this.requester = requester;
    }

    private ICraftingService crafting() {
        return grid.getCraftingService();
    }

    @Override
    public boolean isCraftable(AEItemKey key) {
        return key != null && crafting().isCraftable(key);
    }

    @Override
    public boolean craftPermittedForStatusReport() {
        ISecurityService security = grid.getService(ISecurityService.class);
        return security == null || security.hasPermission(deviceSource, SecurityPermissions.CRAFT);
    }

    @Override
    public boolean extractPermittedForStatusReport() {
        ISecurityService security = grid.getService(ISecurityService.class);
        return security == null || security.hasPermission(deviceSource, SecurityPermissions.EXTRACT);
    }

    @Override
    public boolean isAnyCpuCraftingExactly(AEItemKey key) {
        if (key == null) {
            return false;
        }
        for (var cpu : crafting().getCpus()) {
            if (!cpu.isBusy()) {
                continue;
            }
            var status = cpu.getJobStatus();
            if (status == null) {
                // Busy but unwilling to say what it is doing. The only safe reading of "I am working
                // and I will not tell you on what" is that it might be our key.
                return true;
            }
            var producing = status.crafting();
            if (producing != null && key.equals(producing.what())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean hasAnyCpu() {
        return !crafting().getCpus().isEmpty();
    }

    @Override
    public Future<ICraftingPlan> beginCalculation(AEItemKey key, long amount) {
        ICraftingSimulationRequester simRequester = () -> deviceSource;
        return crafting().beginCraftingCalculation(level, simRequester, key, amount,
                CalculationStrategy.REPORT_MISSING_ITEMS);
    }

    @Override
    public Submission submit(ICraftingPlan plan) {
        // target == null lets AE2 pick the CPU with its own findSuitableCraftingCPU. The bridge
        // deliberately implements no CPU scheduler, no priority scheme and no colony-to-CPU binding.
        // prioritizePower == false matches what every vanilla automation requester passes
        // (MultiCraftingTracker.handleCrafting), i.e. prefer the smallest suitable CPU.
        var result = crafting().submitJob(plan, requester, null, false, deviceSource);
        if (result.successful()) {
            return Submission.ok(result.link());
        }
        return Submission.failed(result.errorCode());
    }
}
