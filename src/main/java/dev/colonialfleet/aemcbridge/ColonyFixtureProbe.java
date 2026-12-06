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

import com.minecolonies.api.blocks.ModBlocks;
import com.minecolonies.api.colony.IColony;
import com.minecolonies.api.colony.IColonyManager;
import com.minecolonies.api.colony.ICitizenData;
import com.minecolonies.api.colony.buildings.IBuilding;
import com.minecolonies.api.colony.buildings.workerbuildings.IWareHouse;
import com.minecolonies.api.colony.requestsystem.requestable.Stack;
import com.minecolonies.api.colony.requestsystem.token.IToken;
import com.minecolonies.api.tileentities.AbstractTileEntityColonyBuilding;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;

import org.jetbrains.annotations.Nullable;

/**
 * Round 21 -- an honest attempt to stand up a REAL MineColonies colony, Warehouse, citizen and
 * request inside a bridge-owned GameTest, without touching the MineColonies tree at all.
 *
 * <h2>Why this class exists as a separate probe</h2>
 * Round 20 reported {@code MINECOLONIES_FULL_REQUEST_GAMETEST=BLOCKED_BY_FIXTURE} on the grounds that
 * MineColonies 26.1.2 ships no test source set, no JUnit dependency and no {@code GameTestInstance}.
 * That is true, but it is a statement about <em>MineColonies'</em> test infrastructure, not about
 * whether a colony can be created from a running server. Round 21's brief asks specifically whether
 * the gap can be closed from the bridge side instead. So rather than assert the blocker again, this
 * class walks the real public bootstrap chain one step at a time and reports exactly which step is
 * the first to fail and why.
 * <p>
 * Every call below is {@code com.minecolonies.api.*}. No reflection, no mixin, no {@code core.*}
 * class, and nothing is copied from any GPL project. If a step cannot be taken through the public
 * API, that is the finding -- it is not routed around.
 *
 * <h2>What it deliberately does not do</h2>
 * It never fabricates a colony, a citizen or a request object. A fixture that mocked those would make
 * the resulting GameTest a test of the mock, and the whole point of the physical run is that the
 * {@code StandardToken}, the {@code IRequestManager} and the Warehouse racks are the real ones.
 */
public final class ColonyFixtureProbe {

    /** How far the public bootstrap chain got, and what stopped it. */
    public record Result(Stage reached, @Nullable String blocker, @Nullable IColony colony,
            @Nullable IWareHouse warehouse, @Nullable ICitizenData citizen, @Nullable IToken<?> request,
            String colonyRoute) {

        public boolean complete() {
            return reached == Stage.REQUEST_CREATED;
        }
    }

    private static Result stopped(Stage reached, String blocker, @Nullable IColony colony,
            @Nullable IWareHouse warehouse, @Nullable ICitizenData citizen, String route) {
        return new Result(reached, blocker, colony, warehouse, citizen, null, route);
    }

    /** The bootstrap chain, in the order a running server performs it. */
    public enum Stage {
        NOTHING,
        PLAYER_AVAILABLE,
        COLONY_CREATED,
        HUT_PLACED,
        BUILDING_REGISTERED,
        WORKER_BUILDING_REGISTERED,
        CITIZEN_CREATED,
        CITIZEN_EMPLOYED,
        REQUEST_CREATED
    }

    private ColonyFixtureProbe() {
    }

    /**
     * Attempts the full bootstrap.
     *
     * @param level     a real server level.
     * @param player    a real {@code ServerPlayer}; {@code IColonyManager.createColony} casts to one
     *                  and registers it as a colony subscriber, so a plain {@code Player} is not
     *                  enough.
     * @param colonyPos where the colony's town-hall-equivalent centre goes.
     * @param hutPos    where the Warehouse hut goes.
     * @param wanted    the exact item the citizen will request.
     * @param count     how many.
     */
    public static Result bootstrap(ServerLevel level, @Nullable ServerPlayer player, BlockPos colonyPos,
            BlockPos hutPos, ItemStack wanted, int count) {

        StringBuilder route = new StringBuilder();
        IColony colony = null;

        // Route 1 -- the production path a player takes when placing a Town Hall.
        if (player == null) {
            route.append("IColonyManager.createColony skipped: no ServerPlayer");
        } else {
            try {
                colony = IColonyManager.getInstance()
                        .createColony(level, colonyPos, player, "Round21", "Colonial");
                route.append("IColonyManager.createColony");
            } catch (Throwable failure) {
                colony = null;
                route.append("IColonyManager.createColony FAILED (")
                        .append(failure.getClass().getSimpleName())
                        .append(": ").append(failure.getMessage()).append(")");
            }
        }

        // Route 2 -- the same colony, without the player-facing half.
        //
        // This is not a workaround around a check; it is the narrower public entry point that
        // IColonyManager.createColony itself calls. What Route 1 adds on top is exclusively
        // presentation: setName, setOwner and two PackageManager subscriptions that push network
        // payloads to the creating client. A GameTest's mock ServerPlayer has no real connection, so
        // that push is what fails, and it is not part of what the bridge is being tested against.
        // IServerColonySaveData is com.minecolonies.api.colony.savedata -- public API, no reflection.
        if (colony == null) {
            try {
                var saveData = com.minecolonies.api.colony.savedata.IServerColonySaveData
                        .getOrComputeSaveData(level);
                if (saveData == null) {
                    return stopped(Stage.PLAYER_AVAILABLE,
                            "IServerColonySaveData.getOrComputeSaveData returned null for this level",
                            null, null, null, route.toString());
                }
                colony = saveData.createColony(level, "Round21", colonyPos);
                route.append(" -> IServerColonySaveData.createColony");
            } catch (Throwable failure) {
                return stopped(Stage.PLAYER_AVAILABLE,
                        describe("IServerColonySaveData.createColony", failure),
                        null, null, null, route.toString());
            }
        }
        if (colony == null) {
            return stopped(Stage.PLAYER_AVAILABLE, "no route produced a colony", null, null, null,
                    route.toString());
        }
        String colonyRoute = route.toString();

        // "Colonial" is MineColonies' own Constants.DEFAULT_STYLE and the name declared in the stock
        // pack's pack.json. This is NOT cosmetic: IRegisteredStructureManager.addNewBuilding resolves
        // the colony's pack through StructurePacks and dereferences the result, so an unregistered
        // pack name is an NPE rather than a missing texture.
        try {
            colony.setStructurePack("Colonial");
        } catch (Throwable failure) {
            return stopped(Stage.COLONY_CREATED, describe("IColony.setStructurePack(\"Colonial\")", failure),
                    colony, null, null, colonyRoute);
        }

        try {
            level.setBlockAndUpdate(hutPos, ModBlocks.blockHutWareHouse.defaultBlockState());
        } catch (Throwable failure) {
            return stopped(Stage.COLONY_CREATED, describe("placing blockHutWareHouse", failure),
                    colony, null, null, colonyRoute);
        }

        BlockEntity raw = level.getBlockEntity(hutPos);
        if (!(raw instanceof AbstractTileEntityColonyBuilding hut)) {
            return stopped(Stage.HUT_PLACED,
                    "the Warehouse hut did not produce an AbstractTileEntityColonyBuilding; got "
                            + (raw == null ? "null" : raw.getClass().getName()),
                    colony, null, null, colonyRoute);
        }

        IBuilding building;
        try {
            building = colony.getServerBuildingManager().addNewBuilding(hut, level);
        } catch (Throwable failure) {
            return stopped(Stage.HUT_PLACED,
                    describe("IRegisteredStructureManager.addNewBuilding", failure),
                    colony, null, null, colonyRoute);
        }
        if (!(building instanceof IWareHouse warehouse)) {
            return stopped(Stage.HUT_PLACED,
                    "addNewBuilding produced "
                            + (building == null ? "null" : building.getClass().getName())
                            + " rather than an IWareHouse",
                    colony, null, null, colonyRoute);
        }

        // A Warehouse employs nobody, and the bridge's discovery walks
        // citizen -> ICitizenData.getWorkBuilding() -> IBuilding.getOpenRequests(citizenId). That
        // navigation is only possible for a citizen who actually has a job, because
        // CitizenData.getWorkBuilding() is job.getWorkBuilding(). So the fixture needs a second,
        // employing hut -- a Builder -- and the request is raised there, exactly as a real colony
        // raises one. The Warehouse remains the DESTINATION; the Builder is the REQUESTER.
        BlockPos workerPos = hutPos.above(2);
        IBuilding workerBuilding;
        try {
            level.setBlockAndUpdate(workerPos, ModBlocks.blockHutBuilder.defaultBlockState());
            BlockEntity workerRaw = level.getBlockEntity(workerPos);
            if (!(workerRaw instanceof AbstractTileEntityColonyBuilding workerHut)) {
                return stopped(Stage.BUILDING_REGISTERED,
                        "the Builder hut did not produce an AbstractTileEntityColonyBuilding; got "
                                + (workerRaw == null ? "null" : workerRaw.getClass().getName()),
                        colony, warehouse, null, colonyRoute);
            }
            workerBuilding = colony.getServerBuildingManager().addNewBuilding(workerHut, level);
        } catch (Throwable failure) {
            return stopped(Stage.BUILDING_REGISTERED,
                    describe("registering the Builder hut", failure), colony, warehouse, null, colonyRoute);
        }
        if (workerBuilding == null) {
            return stopped(Stage.BUILDING_REGISTERED,
                    "addNewBuilding produced no Builder building", colony, warehouse, null, colonyRoute);
        }

        ICitizenData citizen;
        try {
            citizen = colony.getCitizenManager().createAndRegisterCivilianData();
        } catch (Throwable failure) {
            return stopped(Stage.WORKER_BUILDING_REGISTERED,
                    describe("ICitizenManager.createAndRegisterCivilianData", failure),
                    colony, warehouse, null, colonyRoute);
        }
        if (citizen == null) {
            return stopped(Stage.WORKER_BUILDING_REGISTERED,
                    "createAndRegisterCivilianData returned null", colony, warehouse, null, colonyRoute);
        }

        try {
            var assigners = workerBuilding.getModules(
                    com.minecolonies.api.colony.buildings.modules.IAssignsJob.class);
            if (assigners.isEmpty()) {
                return stopped(Stage.CITIZEN_CREATED,
                        "the Builder building exposes no IAssignsJob module, so no citizen can be "
                                + "employed and getWorkBuilding() can never be non-null",
                        colony, warehouse, citizen, colonyRoute);
            }
            if (!assigners.get(0).assignCitizen(citizen)) {
                return stopped(Stage.CITIZEN_CREATED,
                        "IAssignsJob.assignCitizen refused the citizen", colony, warehouse, citizen,
                        colonyRoute);
            }
        } catch (Throwable failure) {
            return stopped(Stage.CITIZEN_CREATED, describe("IAssignsJob.assignCitizen", failure),
                    colony, warehouse, citizen, colonyRoute);
        }
        if (citizen.getWorkBuilding() == null) {
            return stopped(Stage.CITIZEN_EMPLOYED,
                    "the citizen was assigned but ICitizenData.getWorkBuilding() is still null, so "
                            + "the production discovery chain cannot reach its requests",
                    colony, warehouse, citizen, colonyRoute);
        }

        IToken<?> token;
        try {
            // A genuinely exact request: matchDamage and matchNBT both on, so the bridge's own
            // eligibility rule sees the same request MineColonies would resolve from a Warehouse.
            Stack requestable = new Stack(wanted.copyWithCount(1), true, true, ItemStack.EMPTY, count, count);
            token = citizen.getWorkBuilding().createRequest(citizen, requestable, false);
        } catch (Throwable failure) {
            return stopped(Stage.CITIZEN_EMPLOYED, describe("IBuilding.createRequest", failure),
                    colony, warehouse, citizen, colonyRoute);
        }
        if (token == null) {
            return stopped(Stage.CITIZEN_EMPLOYED, "IBuilding.createRequest returned null",
                    colony, warehouse, citizen, colonyRoute);
        }

        return new Result(Stage.REQUEST_CREATED, null, colony, warehouse, citizen, token, colonyRoute);
    }

    /** A one-line, log-safe description of a failure, with the first frame that is actually ours. */
    private static String describe(String what, Throwable failure) {
        StringBuilder text = new StringBuilder(what).append(" threw ")
                .append(failure.getClass().getName());
        if (failure.getMessage() != null) {
            text.append(": ").append(failure.getMessage());
        }
        StackTraceElement[] frames = failure.getStackTrace();
        for (int i = 0; i < Math.min(4, frames.length); i++) {
            text.append("\n    at ").append(frames[i]);
        }
        return text.toString();
    }
}
