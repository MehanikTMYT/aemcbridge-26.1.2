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

import com.minecolonies.api.colony.IColony;
import com.minecolonies.api.colony.IColonyManager;
import com.minecolonies.api.colony.buildings.IBuilding;
import com.minecolonies.api.colony.buildings.workerbuildings.IWareHouse;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

import com.mojang.serialization.MapCodec;

import org.jetbrains.annotations.Nullable;

/**
 * The bridge block.
 *
 * <h2>Interaction model</h2>
 * Round 19 has no GUI. Everything the device can do is reachable from a right-click and reported in
 * chat:
 * <ul>
 * <li><b>Sneak-right-click</b> next to a Warehouse hut -- bind this device to that colony/Warehouse.
 *     One authorized operation, then persisted.</li>
 * <li><b>Right-click</b> -- perform exactly one supply transaction, or, if the escrow is occupied,
 *     hand the escrowed remainder to the operator so the device can work again.</li>
 * </ul>
 * The binding is <em>physical and deterministic</em>: the device must be placed within one block of
 * the Warehouse hut it wants to serve. There is no colony browser and no remote selection, so a
 * device cannot quietly end up pointed at a colony nobody expected.
 */
public class BridgeBlock extends BaseEntityBlock {

    public static final MapCodec<BridgeBlock> CODEC = simpleCodec(BridgeBlock::new);

    /**
     * How far from the device the Warehouse hut may sit for binding, in blocks (Chebyshev distance on
     * the horizontal plane and vertically). Small on purpose: "next to it", not "somewhere nearby".
     */
    private static final int BIND_RADIUS = 2;

    public BridgeBlock(Properties properties) {
        super(properties);
    }

    @Override
    protected MapCodec<? extends BaseEntityBlock> codec() {
        return CODEC;
    }

    @Override
    public @Nullable BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
        return new BridgeBlockEntity(pos, state);
    }

    @Override
    protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player,
            BlockHitResult hit) {
        if (level.isClientSide() || !(level instanceof ServerLevel serverLevel)
                || !(player instanceof ServerPlayer serverPlayer)) {
            return InteractionResult.SUCCESS;
        }
        if (!(level.getBlockEntity(pos) instanceof BridgeBlockEntity device)) {
            return InteractionResult.PASS;
        }

        if (player.isShiftKeyDown()) {
            return bind(serverLevel, pos, serverPlayer, device);
        }
        if (!device.isEscrowEmpty()) {
            return releaseEscrow(serverPlayer, device);
        }
        return supply(serverLevel, serverPlayer, device);
    }

    /**
     * Binds the device to the single Warehouse it is standing next to.
     * <p>
     * Refuses when more than one Warehouse is in range rather than picking one, because a silent
     * choice here would be a binding the player did not actually make.
     */
    private InteractionResult bind(ServerLevel level, BlockPos pos, ServerPlayer player, BridgeBlockEntity device) {
        IColony colony = IColonyManager.getInstance().getColonyByPosFromWorld(level, pos);
        if (colony == null) {
            return say(player, "No colony claims this position.");
        }
        if (!BridgeSupplyService.isAuthorized(colony, player)) {
            return say(player, "You lack the colony permission "
                    + BridgeSupplyService.REQUIRED_COLONY_ACTION.name() + " here.");
        }

        IWareHouse found = null;
        int matches = 0;
        for (var entry : colony.getServerBuildingManager().getBuildings().entrySet()) {
            IBuilding building = entry.getValue();
            if (!(building instanceof IWareHouse warehouse)) {
                continue;
            }
            if (building.getPosition().distSqr(pos) <= (double) BIND_RADIUS * BIND_RADIUS * 3) {
                found = warehouse;
                matches++;
            }
        }
        if (matches == 0) {
            return say(player, "Place this bridge next to a Warehouse hut, then sneak-click it.");
        }
        if (matches > 1) {
            return say(player, "More than one Warehouse is in range; move the bridge closer to one.");
        }

        device.setBinding(new BridgeBinding(colony.getID(), level.dimension(), found.getPosition()));
        return say(player, "Bound to colony " + colony.getID() + " warehouse at "
                + found.getPosition().toShortString() + " (device " + device.getDeviceId() + ").");
    }

    /**
     * Runs one lifecycle step by hand.
     * <p>
     * Exactly the same call the server tick makes -- a manual poke must not be a second, differently
     * behaved code path. The colony permission is still checked here, because a right-click is a
     * player action; the automatic path has no player and is authorized by the binding, which itself
     * could only be created by a player holding {@code ACCESS_HUTS}.
     */
    private InteractionResult supply(ServerLevel level, ServerPlayer player, BridgeBlockEntity device) {
        IColony colony = BridgeSupplyService.resolveColony(device.getBinding());
        if (colony != null && !BridgeSupplyService.isAuthorized(colony, player)) {
            return say(player, describe(SupplyStatus.NOT_AUTHORIZED));
        }
        SupplyStatus precondition = BridgeSupplyService.describeStepPrecondition(device);
        if (precondition != null) {
            return say(player, describe(precondition));
        }
        var outcome = BridgeSupplyService.stepOnce(device, level);
        if (outcome == null) {
            return say(player, describe(SupplyStatus.NO_BINDING));
        }
        device.setChanged();
        var delivery = outcome.delivery();
        String craft = outcome.craft().state() == null ? "" : ", craft " + outcome.craft().state();
        return say(player, describe(outcome.status()) + " [extracted " + delivery.extractedNow()
                + ", delivered " + delivery.deliveredNow() + ", escrow " + delivery.heldAfter()
                + craft + "]");
    }

    /**
     * Drives the server tick. Client side gets no ticker at all, so nothing the bridge does can ever
     * run on a client thread.
     */
    @Override
    @SuppressWarnings("unchecked")
    public <T extends BlockEntity> @Nullable BlockEntityTicker<T> getTicker(Level level, BlockState state,
            BlockEntityType<T> type) {
        if (level.isClientSide() || type != AeMcBridge.BRIDGE_BLOCK_ENTITY.get()) {
            return null;
        }
        return (BlockEntityTicker<T>) (BlockEntityTicker<BridgeBlockEntity>) (lvl, pos, st, be) -> be.serverTick();
    }

    /**
     * Hands the escrowed remainder to the operator.
     * <p>
     * Manual and authorized, never automatic. Round 19 does not build an auto-reinject path, because
     * re-injecting would require {@code INJECT} on the network -- a permission this device otherwise
     * has no reason to hold.
     */
    private InteractionResult releaseEscrow(ServerPlayer player, BridgeBlockEntity device) {
        ItemStack held = device.getEscrow().copy();
        BridgeBinding binding = device.getBinding();
        IColony colony = BridgeSupplyService.resolveColony(binding);
        if (colony != null && !BridgeSupplyService.isAuthorized(colony, player)) {
            return say(player, "Escrow holds " + held.getCount() + "x "
                    + held.getHoverName().getString() + ", but you are not authorized here.");
        }
        device.takeEscrow();
        if (!player.getInventory().add(held)) {
            player.drop(held, false);
        }
        return say(player, "Escrow released: " + held.getCount() + "x " + held.getHoverName().getString());
    }

    private static String describe(SupplyStatus status) {
        return switch (status) {
            case MOVED -> "Moved the full requested quantity into the Warehouse.";
            case MOVED_WITH_ESCROW -> "Moved part of it; the remainder is held in escrow and will be "
                    + "retried. Nothing was lost.";
            case NO_BINDING -> "Not bound. Sneak-click next to a Warehouse hut first.";
            case BINDING_BROKEN -> "The bound colony or Warehouse no longer exists.";
            case NOT_AUTHORIZED -> "You lack the colony permission "
                    + BridgeSupplyService.REQUIRED_COLONY_ACTION.name() + " here.";
            case GRID_OFFLINE -> "AE2 network is offline or this device has no channel.";
            case ESCROW_OCCUPIED -> "Escrow is occupied; collect it before supplying again.";
            case NO_ELIGIBLE_REQUEST -> "No open request in this colony is serviceable right now.";
            case UNSUPPORTED_NON_EXACT_REQUEST -> "UNSUPPORTED_NON_EXACT_REQUEST: this request is not "
                    + "reducible to one exact item.";
            case UNSUPPORTED_REQUEST_IDENTITY -> "UNSUPPORTED_REQUEST_IDENTITY: that request has no "
                    + "persistent identity this bridge could safely track.";
            case NOT_STORED -> "NOT_STORED: the network holds none of that exact item.";
            case PARTIAL_STORED_FULL_QUANTITY_REQUIRED -> "PARTIAL_STORED_FULL_QUANTITY_REQUIRED: the "
                    + "network holds some but not all of it, and this bridge is full-quantity only.";
            case CRAFTABLE_BUT_AUTOCRAFT_DISABLED -> "CRAFTABLE_BUT_AUTOCRAFT_DISABLED: the network "
                    + "could craft it, but this bridge never requests crafting.";
            case WAREHOUSE_FULL -> "The Warehouse cannot accept the full requested quantity.";
            case DENIED_BY_NETWORK_SECURITY -> "Denied: this device has no EXTRACT grant on that "
                    + "secured network.";
            case AWAITING_RECONCILIATION -> "Delivered; waiting for the colony to close the request.";
            case RECONCILED -> "The request is closed and this device's bookkeeping is clear.";
            case COLONY_UNAVAILABLE -> "The bound colony cannot be consulted right now; holding.";
            case ESCROW_ORPHANED -> "That request went away while items were held. The items are "
                    + "still here -- right-click to collect them.";

            // ------------------------------------------------------- Round 23 autocrafting
            case CRAFTABLE_BUT_MISSING_CRAFT_PERMISSION -> "CRAFT denied: this device has no CRAFT "
                    + "grant on that secured network.";
            case CRAFTABLE_BUT_MISSING_EXTRACT_PERMISSION -> "AUTOCRAFT_PREFLIGHT_DENIED_MISSING_EXTRACT"
                    + ": this device may craft but not extract, so a job would strand its own output.";
            case AUTOCRAFT_PLANNING -> "Calculating a crafting job for the missing amount.";
            case AUTOCRAFT_SUBMITTED -> "Submitted a crafting job as this device.";
            case AUTOCRAFT_IN_PROGRESS -> "A crafting job for this request is running.";
            case AUTOCRAFT_COMPLETED_AWAITING_OUTPUT -> "The crafting job finished; waiting for the "
                    + "output to appear in network storage before extracting it.";
            case AUTOCRAFT_FAILED -> "AUTOCRAFT_FAILED: the job could not be planned, submitted or "
                    + "completed. Backing off.";
            case AUTOCRAFT_CANCELLED -> "The crafting attempt was cancelled because the request moved.";
            case AUTOCRAFT_ORPHANED -> "AUTOCRAFT_ORPHANED: this device cannot prove whether a job "
                    + "exists, so it will not submit another. Any output stays in the network.";
            case AUTOCRAFT_BLOCKED_BY_EXISTING_JOB -> "A crafting CPU is already producing this exact "
                    + "item; not submitting a second job.";
            case AUTOCRAFT_NO_CPU -> "The network has no crafting CPU.";
        };
    }

    private static InteractionResult say(ServerPlayer player, String message) {
        player.sendSystemMessage(Component.literal("[AE2<->Colony] " + message));
        return InteractionResult.SUCCESS;
    }

    /*
     * There is deliberately no removal override here. Dropping the escrow from a block-side removal
     * hook cannot work: LevelChunk.setBlockState unregisters the block entity before it invokes
     * affectNeighborsAfterRemoval, so such a hook would find nothing to drop from. The escrow is
     * spilled by BridgeBlockEntity.preRemoveSideEffects instead, which vanilla calls while the block
     * entity is still present.
     */
}
