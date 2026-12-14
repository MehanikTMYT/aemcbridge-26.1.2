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
import appeng.api.networking.IGridNode;
import appeng.api.networking.security.IActionSource;
import appeng.api.stacks.AEItemKey;

import com.minecolonies.api.colony.IColony;
import com.minecolonies.api.colony.IColonyManager;
import com.minecolonies.api.colony.buildings.IBuilding;
import com.minecolonies.api.colony.buildings.workerbuildings.IWareHouse;
import com.minecolonies.api.colony.permissions.Action;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import org.jetbrains.annotations.Nullable;

/**
 * The one-shot supply operation, wired to the real world.
 *
 * <h2>What this class is and is not</h2>
 * It is the wiring: it resolves the bound colony and Warehouse, builds the device's own action
 * source, and hands the resulting ports to {@link BridgeLifecycleService}, which owns every decision.
 * It is not a scheduler and it is not a second logistics graph: there is no queue, no persisted copy
 * of anyone's request list, and no work proportional to the size of the world.
 *
 * <h2>Who stays authoritative</h2>
 * MineColonies owns request lifecycle; this class only reads it. AE2 owns authorization; this class
 * only carries an identity and observes the result. Nothing here writes a {@code RequestState},
 * credits a resource counter, or otherwise substitutes bridge state for someone else's truth.
 */
public final class BridgeSupplyService {

    /**
     * The MineColonies permission required both to bind a device to a colony and to trigger a supply.
     * <p>
     * {@code ACCESS_HUTS} is MineColonies' own gate for interacting with hut blocks and their
     * contents -- the same permission its {@code EventHandler} checks before letting a player open a
     * building. Binding reads a Warehouse hut and supplying writes into it, so this is the existing
     * public contract for the operation rather than a private owner list of our own invention.
     */
    public static final Action REQUIRED_COLONY_ACTION = Action.ACCESS_HUTS;

    private BridgeSupplyService() {
    }

    /**
     * Resolves the colony a device is bound to.
     *
     * @return the colony, or {@code null} if the binding is absent or no longer resolves.
     */
    @Nullable
    public static IColony resolveColony(BridgeBinding binding) {
        if (binding == null) {
            return null;
        }
        return IColonyManager.getInstance().getColonyByDimension(binding.colonyId(), binding.dimension());
    }

    /**
     * Resolves the bound Warehouse.
     *
     * @return the Warehouse building, or {@code null} if it is gone or is no longer a Warehouse.
     */
    @Nullable
    public static IWareHouse resolveWarehouse(IColony colony, BridgeBinding binding) {
        if (colony == null || binding == null) {
            return null;
        }
        IBuilding building = colony.getServerBuildingManager().getBuilding(binding.warehousePos());
        return building instanceof IWareHouse warehouse ? warehouse : null;
    }

    /** @return whether this player may operate this bridge against this colony. */
    public static boolean isAuthorized(IColony colony, ServerPlayer player) {
        return colony != null && colony.getPermissions().hasPermission(player, REQUIRED_COLONY_ACTION);
    }

    /**
     * Runs exactly one Round 20 lifecycle step for this device.
     * <p>
     * This is the single entry point used by both the server tick and the manual right-click, on
     * purpose: a manual poke and an automatic cycle must be the same operation, or the two would
     * diverge and one of them would be the untested one.
     *
     * @return the outcome, or {@code null} when the device is not in a state where a step is even
     *         meaningful (unbound, broken binding, no grid). Those cases are reported by
     *         {@link #describeStepPrecondition} rather than being invented as step outcomes.
     */
    @Nullable
    public static BridgeLifecycleService.CombinedOutcome stepOnce(BridgeBlockEntity device,
            ServerLevel level) {
        BridgeBinding binding = device.getBinding();
        if (binding == null) {
            return null;
        }

        IGridNode node = device.getMainNode().getNode();
        IGrid grid = node != null && node.isActive() ? node.getGrid() : null;

        // The action source names the DEVICE, never the player who clicked. AE2 resolves a
        // player-bearing source to a player principal and never consults the machine, so passing the
        // player here would quietly convert this device's action into that player's action.
        IActionSource deviceSource = IActionSource.ofMachine(device);
        StoragePort storage = grid == null ? NULL_STORAGE : new GridStoragePort(grid, deviceSource);

        IColony colony = resolveColony(binding);
        IWareHouse warehouse = resolveWarehouse(colony, binding);
        if (colony == null || warehouse == null) {
            // Unavailability cannot settle a live request. A confirmed return, already detached
            // from its request, can still use the grid.
            return BridgeLifecycleService.stepWithCrafting(device.getJournal(), device.getCraftJournal(),
                    new LiveColonyRequestView(null, binding.colonyId()), storage, null, NULL_WAREHOUSE,
                    device.getCursor());
        }

        // An offline grid still allows delivery of items already held for a live request.
        ColonyRequestView view = new LiveColonyRequestView(colony, binding.colonyId());
        CraftingPort crafting = grid == null ? null : new GridCraftingPort(grid, level, deviceSource, device);
        return BridgeLifecycleService.stepWithCrafting(device.getJournal(), device.getCraftJournal(),
                view, storage, crafting, new RackWarehousePort(level, warehouse), device.getCursor());
    }

    /**
     * @return the reason a step could not be attempted, or {@code null} when one could.
     */
    @Nullable
    public static SupplyStatus describeStepPrecondition(BridgeBlockEntity device) {
        BridgeBinding binding = device.getBinding();
        if (binding == null) {
            return SupplyStatus.NO_BINDING;
        }
        IColony colony = resolveColony(binding);
        if (colony == null || resolveWarehouse(colony, binding) == null) {
            return SupplyStatus.BINDING_BROKEN;
        }
        IGridNode node = device.getMainNode().getNode();
        if (node == null || !node.isActive() || node.getGrid() == null) {
            return SupplyStatus.GRID_OFFLINE;
        }
        return null;
    }

    /**
     * A storage port that can neither yield nor accept items while AE2 is offline.
     * <p>
     * Used when AE2 is offline. It is not a mock of a decision: it reports no permission and no
     * stock, which is exactly what an unreachable network is, and it makes the "AE temporarily
     * offline while an escrow exists" path go down the same code as everything else instead of an
     * early return that would skip the delivery retry.
     */
    private static final StoragePort NULL_STORAGE = new StoragePort() {
        @Override
        public long simulateExtract(AEItemKey key, long amount) {
            return 0;
        }

        @Override
        public long extract(AEItemKey key, long amount) {
            return 0;
        }

        @Override
        public long insert(AEItemKey key, long amount) {
            return 0;
        }

        @Override
        public boolean isCraftable(AEItemKey key) {
            return false;
        }

        @Override
        public boolean extractPermittedForStatusReport() {
            return false;
        }
    };

    /** A warehouse port that accepts nothing, used when the Warehouse itself is unreachable. */
    private static final WarehousePort NULL_WAREHOUSE = new WarehousePort() {
        @Override
        public long simulateInsert(net.minecraft.world.item.ItemStack prototype, long amount) {
            return 0;
        }

        @Override
        public long insert(net.minecraft.world.item.ItemStack prototype, long amount) {
            return 0;
        }
    };
}
