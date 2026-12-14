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

import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.gametest.framework.GameTestInstance;
import net.minecraft.gametest.framework.TestData;
import net.minecraft.gametest.framework.TestEnvironmentDefinition;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.event.RegisterGameTestsEvent;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The physical, in-world proof: a real bridge block placed in a real {@code ServerLevel}, with a real
 * {@code BlockEntity} going through real placement, persistence, reload and removal.
 *
 * <h2>What this closes and what it honestly does not</h2>
 * Round 19 proved the service layer and left the in-world gap open. These tests close the half of it
 * that is reachable: block placement, grid-node creation, device identity minting and its stability
 * across a genuine {@code saveWithFullMetadata}/{@code loadStatic} cycle, escrow persistence, and the
 * drop-on-break behaviour that stops a broken device from destroying items.
 * <p>
 * Round 21 added the MineColonies half -- a live colony, Warehouse, citizen, request,
 * {@code StandardToken}, {@code IRequestManager} and registered rack -- but supplied the AE2 side
 * from a {@code CountingStorage} stand-in, and said so.
 * <p>
 * <b>Round 22 removes that stand-in.</b> The three cases at the bottom of this file build a genuine
 * AE2 network out of real blocks (a Creative Energy Cell, an ME Drive and a populated 64k item cell),
 * take every storage decision through AE2's own {@code SecurityAwareMEStorage} and
 * {@code SecurityService} against a {@code PrincipalId.Device} resolved from the block entity's
 * {@code IDeviceIdentity}, and drive the whole request lifecycle end to end from real ME storage into
 * a real colony's rack. The older stand-in case is kept so that Round 21's coverage is not reduced.
 *
 * <h2>Registration</h2>
 * 26.1.2 uses the data-driven test framework, so each case is a {@link GameTestInstance} registered
 * into {@code Registries.TEST_INSTANCE} at startup and pointed at a structure this mod ships. The
 * structure is deliberately an empty 5x5x5 plot: every block these tests care about is placed by the
 * test itself, so there is nothing in the template that could silently change what is under test.
 */
public class BridgePhysicalGameTest extends GameTestInstance {

    /** The empty plot shipped at {@code data/aemcbridge/structure/bridge_plot.nbt}. */
    public static final Identifier STRUCTURE = AeMcBridge.id("bridge_plot");

    public static final MapCodec<BridgePhysicalGameTest> CODEC = RecordCodecBuilder.mapCodec(
            builder -> builder.group(
                    TestData.CODEC.fieldOf("testData").forGetter(instance -> instance.info()),
                    Identifier.CODEC.fieldOf("caseId").forGetter(BridgePhysicalGameTest::caseId))
                    .apply(builder, BridgePhysicalGameTest::new));

    private static final BlockPos DEVICE_POS = new BlockPos(2, 2, 2);

    private final Identifier caseId;

    protected BridgePhysicalGameTest(TestData<Holder<TestEnvironmentDefinition<?>>> info, Identifier caseId) {
        super(info);
        this.caseId = caseId;
    }

    public Identifier caseId() {
        return caseId;
    }

    // ---------------------------------------------------------------- registration

    /**
     * One named case: an id, the body that runs against a live level, and how long it may take.
     * <p>
     * The timeout is per case because Round 23's autocrafting cases have to wait for a real Molecular
     * Assembler to actually craft, which takes real ticks. Giving every case the crafting budget would
     * hide a hang in the fast ones.
     */
    private record Case(String name, Consumer<GameTestHelper> body, int timeoutTicks) {

        Case(String name, Consumer<GameTestHelper> body) {
            this(name, body, 100);
        }
    }

    private static final List<Case> CASES = List.of(
            new Case("device_identity_is_minted_on_placement", BridgePhysicalGameTest::deviceIdentityMinted),
            new Case("device_identity_survives_save_and_load", BridgePhysicalGameTest::identitySurvivesReload),
            new Case("grid_node_is_created_in_world", BridgePhysicalGameTest::gridNodeCreated),
            new Case("escrow_survives_save_and_load", BridgePhysicalGameTest::escrowSurvivesReload),
            new Case("breaking_the_device_drops_its_escrow", BridgePhysicalGameTest::breakingDropsEscrow),
            new Case("a_replaced_device_is_a_new_principal", BridgePhysicalGameTest::replacementIsANewPrincipal),
            // Round 21
            new Case("probe_against_a_real_rack_never_mutates", BridgePhysicalGameTest::probeAgainstRealRackIsPure),
            new Case("commit_against_a_real_rack_moves_exactly_once",
                    BridgePhysicalGameTest::commitAgainstRealRackIsExactlyOnce),
            new Case("reload_does_not_drop_the_escrow_a_second_time",
                    BridgePhysicalGameTest::reloadDoesNotRedropEscrow),
            new Case("minecolonies_colony_fixture", BridgePhysicalGameTest::colonyFixture),
            new Case("minecolonies_full_request_delivery", BridgePhysicalGameTest::fullRequestDelivery),
            // Round 22 -- the stand-in removal: a REAL AE2 grid, a REAL drive, a REAL storage cell,
            // the REAL SecurityService and the REAL SecurityAwareMEStorage behind GridStoragePort.
            new Case("real_ae2_grid_forms_and_exposes_storage",
                    BridgePhysicalGameTest::realGridExposesStorage),
            new Case("real_ae2_security_matrix_in_world",
                    BridgePhysicalGameTest::realGridSecurityMatrix),
            new Case("real_ae2_and_minecolonies_end_to_end",
                    BridgePhysicalGameTest::realAeToRealColonyEndToEnd),
            // Round 23 -- a REAL AE2 crafting CPU, a REAL Pattern Provider, a REAL Molecular
            // Assembler, a REAL encoded vanilla crafting pattern and a REAL DEVICE CRAFT grant.
            new Case("real_ae2_crafting_fixture_forms",
                    BridgePhysicalGameTest::realCraftingFixtureForms, 400),
            new Case("real_ae2_device_craft_acl_in_world",
                    BridgePhysicalGameTest::realDeviceCraftAcl, 600),
            new Case("real_ae2_autocraft_to_real_colony_end_to_end",
                    BridgePhysicalGameTest::realAutocraftEndToEnd, 1200));

    public static void register(RegisterGameTestsEvent event) {
        for (Case testCase : CASES) {
            Identifier id = AeMcBridge.id(testCase.name());
            Holder<TestEnvironmentDefinition<?>> environment = Holder.direct(new TestEnvironmentDefinition.AllOf());
            TestData<Holder<TestEnvironmentDefinition<?>>> data = new TestData<>(
                    environment, STRUCTURE, testCase.timeoutTicks(), 0, true, Rotation.NONE, false,
                    1, 1, false, 0);
            event.registerTest(id, new BridgePhysicalGameTest(data, id));
        }
    }

    /**
     * Each case signals its own success, because several of them are only true after the world has
     * ticked: a grid node is created by AE2's own deferred initialisation and a dropped item does not
     * appear in the level until the tick that spawned it has finished. Asserting those at tick zero
     * would be asserting against a world that has not finished happening yet.
     */
    @Override
    public void run(GameTestHelper helper) {
        for (Case testCase : CASES) {
            if (AeMcBridge.id(testCase.name()).equals(caseId)) {
                testCase.body().accept(helper);
                return;
            }
        }
        throw helper.assertionException(Component.literal("unknown bridge test case " + caseId));
    }

    @Override
    public MapCodec<? extends GameTestInstance> codec() {
        return CODEC;
    }

    @Override
    protected MutableComponent typeDescription() {
        return Component.literal("AE2<->Colony bridge physical test");
    }

    // ---------------------------------------------------------------- the cases

    /** Places the device and returns its block entity, failing the test if it is not there. */
    private static BridgeBlockEntity place(GameTestHelper helper) {
        helper.setBlock(DEVICE_POS, AeMcBridge.BRIDGE_BLOCK.get());
        BridgeBlockEntity device = helper.getBlockEntity(DEVICE_POS, BridgeBlockEntity.class);
        if (device == null) {
            throw helper.assertionException(DEVICE_POS, Component.literal(
                    "placing the bridge block did not produce a BridgeBlockEntity"));
        }
        return device;
    }

    private static void deviceIdentityMinted(GameTestHelper helper) {
        BridgeBlockEntity device = place(helper);

        UUID id = device.getDeviceId();
        if (id == null) {
            throw helper.assertionException(Component.literal("a placed device has no identity"));
        }
        if (!(device instanceof appeng.api.networking.security.IDeviceIdentity)) {
            throw helper.assertionException(Component.literal(
                    "the device does not implement IDeviceIdentity, so AE2 can never resolve it to a "
                            + "PrincipalId.Device"));
        }
        if (!id.equals(device.getDeviceId())) {
            throw helper.assertionException(Component.literal(
                    "asking twice produced two different identities"));
        }
        helper.succeed();
    }

    private static void identitySurvivesReload(GameTestHelper helper) {
        BridgeBlockEntity device = place(helper);
        UUID minted = device.getDeviceId();

        BridgeBlockEntity reloaded = saveAndLoad(helper, device);
        if (!minted.equals(reloaded.peekDeviceId())) {
            throw helper.assertionException(Component.literal(
                    "the device identity changed across save/load: " + minted + " -> "
                            + reloaded.peekDeviceId()
                            + ". Every grant made to this device would have been silently lost."));
        }
        helper.succeed();
    }

    private static void gridNodeCreated(GameTestHelper helper) {
        BridgeBlockEntity device = place(helper);
        // The managed node is requested in onLoad, but AE2 completes node creation on its own server
        // tick rather than synchronously inside the block-entity callback. Waiting for it is the
        // correct assertion; demanding it at tick zero would assert against AE2's scheduling, not
        // against the bridge.
        helper.startSequence()
                .thenIdle(5)
                .thenExecute(() -> {
                    if (device.getMainNode().getNode() == null) {
                        throw helper.assertionException(DEVICE_POS, Component.literal(
                                "no AE2 grid node was created for the placed device"));
                    }
                })
                .thenSucceed();
    }

    private static void escrowSurvivesReload(GameTestHelper helper) {
        BridgeBlockEntity device = place(helper);

        ItemStack held = new ItemStack(Items.DIAMOND_SWORD);
        held.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME,
                Component.literal("Escrowed In World"));
        held.setCount(3);
        device.getJournal().adoptLegacyEscrow(held);
        device.setChanged();

        BridgeBlockEntity reloaded = saveAndLoad(helper, device);
        ItemStack after = reloaded.getEscrow();

        if (after.getCount() != 3) {
            throw helper.assertionException(Component.literal(
                    "the escrow count changed across a reload: 3 -> " + after.getCount()));
        }
        if (!ItemStack.isSameItemSameComponents(after, held)) {
            throw helper.assertionException(Component.literal(
                    "the escrow came back as a different key; component identity was lost"));
        }
        helper.succeed();
    }

    private static void breakingDropsEscrow(GameTestHelper helper) {
        BridgeBlockEntity device = place(helper);
        ItemStack held = new ItemStack(Items.COBBLESTONE, 7);
        device.getJournal().adoptLegacyEscrow(held);
        device.setChanged();

        helper.startSequence()
                .thenExecute(() -> helper.destroyBlock(DEVICE_POS))
                // Entities spawned during a tick are only visible from the next one.
                .thenIdle(5)
                .thenExecute(() -> {
                    int cobble = 0;
                    for (ItemEntity entity : helper.getLevel().getEntitiesOfClass(ItemEntity.class,
                            new net.minecraft.world.phys.AABB(helper.absolutePos(DEVICE_POS))
                                    .inflate(6.0))) {
                        if (entity.getItem().is(Items.COBBLESTONE)) {
                            cobble += entity.getItem().getCount();
                        }
                    }
                    if (cobble < 7) {
                        throw helper.assertionException(DEVICE_POS, Component.literal(
                                "breaking a device holding 7 items dropped only " + cobble
                                        + "; breaking must never destroy an escrow"));
                    }
                })
                .thenSucceed();
    }

    private static void replacementIsANewPrincipal(GameTestHelper helper) {
        BridgeBlockEntity first = place(helper);
        UUID firstId = first.getDeviceId();

        helper.destroyBlock(DEVICE_POS);
        BridgeBlockEntity second = place(helper);
        UUID secondId = second.getDeviceId();

        // This documents the current, deliberate semantics rather than asserting a preference: a
        // broken-and-replaced device is a NEW security principal, so an old grant does not silently
        // transfer to whatever is placed in the same hole. Round 20 introduces no rebind or migration
        // policy on top of that.
        if (firstId.equals(secondId)) {
            throw helper.assertionException(Component.literal(
                    "a replaced device inherited the previous device's identity, which would let a "
                            + "grant survive a swap the owner never approved"));
        }
        helper.succeed();
    }

    // ---------------------------------------------------------------- Round 21 cases

    /** Where the Round 21 cases put a real MineColonies rack. */
    private static final BlockPos RACK_POS = new BlockPos(1, 2, 1);

    /**
     * Places a real {@code ModBlocks.blockRack} and returns its published item capability -- the same
     * {@code Capabilities.Item.BLOCK} the bridge's {@code RackWarehousePort} resolves, which for a
     * rack is MineColonies' own {@code LegacyItemHandlerResourceAdapter}.
     */
    private static net.neoforged.neoforge.transfer.ResourceHandler<
            net.neoforged.neoforge.transfer.item.ItemResource> placeRack(GameTestHelper helper) {
        helper.setBlock(RACK_POS, com.minecolonies.api.blocks.ModBlocks.blockRack);
        BlockPos absolute = helper.absolutePos(RACK_POS);
        var handler = helper.getLevel().getCapability(
                net.neoforged.neoforge.capabilities.Capabilities.Item.BLOCK, absolute, null);
        if (handler == null) {
            throw helper.assertionException(RACK_POS, Component.literal(
                    "a real MineColonies rack published no Capabilities.Item.BLOCK, so the bridge's "
                            + "whole destination path is untestable here"));
        }
        return handler;
    }

    /** A snapshot of every slot of a live handler, for byte-comparison. */
    private static List<ItemStack> snapshotOf(
            net.neoforged.neoforge.transfer.ResourceHandler<
                    net.neoforged.neoforge.transfer.item.ItemResource> handler) {
        List<ItemStack> slots = new java.util.ArrayList<>(handler.size());
        for (int i = 0; i < handler.size(); i++) {
            slots.add(handler.getResource(i).toStack(handler.getAmountAsInt(i)));
        }
        return slots;
    }

    /**
     * Round 21's central in-world claim: a hundred probes against a REAL MineColonies rack leave it
     * byte-identical.
     * <p>
     * This is the case the aborted-transaction idiom Rounds 19 and 20 shipped would not have survived
     * against a rack wired into a colony: the abort rewinds the slots but not
     * {@code updateWarehouseIfAvailable}. The shipped probe reads only, so there is nothing to rewind.
     */
    private static void probeAgainstRealRackIsPure(GameTestHelper helper) {
        var handler = placeRack(helper);

        // Seed the rack through the real commit path, so the probe is measured against a rack with
        // genuine contents rather than an empty one.
        var cobble = net.neoforged.neoforge.transfer.item.ItemResource.of(new ItemStack(Items.COBBLESTONE));
        try (var transaction = net.neoforged.neoforge.transfer.transaction.Transaction.openRoot()) {
            handler.insert(cobble, 20, transaction);
            transaction.commit();
        }

        List<ItemStack> before = snapshotOf(handler);
        long first = probeRoom(handler, cobble, 64);

        for (int i = 0; i < 100; i++) {
            long again = probeRoom(handler, cobble, 64);
            if (again != first) {
                throw helper.assertionException(RACK_POS, Component.literal(
                        "probe " + i + " answered " + again + " where the first answered " + first
                                + "; a probe that changes its own answer has changed the world"));
            }
        }

        List<ItemStack> after = snapshotOf(handler);
        if (before.size() != after.size()) {
            throw helper.assertionException(RACK_POS, Component.literal("the rack changed size"));
        }
        for (int i = 0; i < before.size(); i++) {
            if (!ItemStack.matches(before.get(i), after.get(i))) {
                throw helper.assertionException(RACK_POS, Component.literal(
                        "a hundred probes changed rack slot " + i + ": " + before.get(i) + " -> "
                                + after.get(i)));
            }
        }
        helper.succeed();
    }

    /** The shipped read-only probe, run against a live handler. */
    private static long probeRoom(net.neoforged.neoforge.transfer.ResourceHandler<
            net.neoforged.neoforge.transfer.item.ItemResource> handler,
            net.neoforged.neoforge.transfer.item.ItemResource resource, long amount) {
        long room = 0;
        for (int index = 0; index < handler.size(); index++) {
            if (!handler.isValid(index, resource)) {
                continue;
            }
            long capacity = handler.getCapacityAsLong(index, resource);
            if (capacity <= 0) {
                continue;
            }
            var present = handler.getResource(index);
            if (present.isEmpty()) {
                room += capacity;
            } else if (present.equals(resource)) {
                room += Math.max(0, capacity - handler.getAmountAsLong(index));
            }
            if (room >= amount) {
                return amount;
            }
        }
        return room;
    }

    /**
     * The other half of the contract: after a pure probe, one commit moves the items exactly once and
     * reports the exact accepted count, with component identity intact.
     */
    private static void commitAgainstRealRackIsExactlyOnce(GameTestHelper helper) {
        var handler = placeRack(helper);

        ItemStack named = new ItemStack(Items.DIAMOND_SWORD);
        named.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME,
                Component.literal("Round 21 Blade"));
        var resource = net.neoforged.neoforge.transfer.item.ItemResource.of(named);

        long promised = probeRoom(handler, resource, 1);
        if (promised < 1) {
            throw helper.assertionException(RACK_POS, Component.literal(
                    "an empty rack probed as having no room for a single item"));
        }

        int accepted;
        try (var transaction = net.neoforged.neoforge.transfer.transaction.Transaction.openRoot()) {
            accepted = handler.insert(resource, 1, transaction);
            transaction.commit();
        }
        if (accepted != 1) {
            throw helper.assertionException(RACK_POS, Component.literal(
                    "the commit accepted " + accepted + " where the probe promised 1"));
        }

        int found = 0;
        ItemStack landed = ItemStack.EMPTY;
        for (int i = 0; i < handler.size(); i++) {
            ItemStack slot = handler.getResource(i).toStack(handler.getAmountAsInt(i));
            if (!slot.isEmpty()) {
                found += slot.getCount();
                landed = slot;
            }
        }
        if (found != 1) {
            throw helper.assertionException(RACK_POS, Component.literal(
                    "one commit put " + found + " items in the rack; a delivery must move exactly once"));
        }
        if (!ItemStack.isSameItemSameComponents(named, landed)) {
            throw helper.assertionException(RACK_POS, Component.literal(
                    "the item lost its components inside a real MineColonies rack: expected " + named
                            + " got " + landed));
        }
        helper.succeed();
    }

    /**
     * Round 20 fixed a real bug -- {@code LevelChunk.setBlockState} removes the block entity before
     * {@code affectNeighborsAfterRemoval}, so the escrow drop had to move into
     * {@code preRemoveSideEffects}. Round 21 must not let a <em>reload</em> become a second drop.
     */
    private static void reloadDoesNotRedropEscrow(GameTestHelper helper) {
        BridgeBlockEntity device = place(helper);
        device.getJournal().adoptLegacyEscrow(new ItemStack(Items.COBBLESTONE, 5));
        device.setChanged();

        // A save/load cycle is what a chunk unload and reload does. It must not drop anything: the
        // device still exists, and its escrow is still its own.
        BridgeBlockEntity reloaded = saveAndLoad(helper, device);
        if (reloaded.getEscrow().getCount() != 5) {
            throw helper.assertionException(DEVICE_POS, Component.literal(
                    "a reload changed the escrow from 5 to " + reloaded.getEscrow().getCount()));
        }

        helper.startSequence()
                .thenIdle(5)
                .thenExecute(() -> {
                    int loose = 0;
                    for (ItemEntity entity : helper.getLevel().getEntitiesOfClass(ItemEntity.class,
                            new net.minecraft.world.phys.AABB(helper.absolutePos(DEVICE_POS)).inflate(6.0))) {
                        if (entity.getItem().is(Items.COBBLESTONE)) {
                            loose += entity.getItem().getCount();
                        }
                    }
                    if (loose != 0) {
                        throw helper.assertionException(DEVICE_POS, Component.literal(
                                "a reload dropped " + loose + " items into the world; a chunk unload "
                                        + "is not a destruction and must never duplicate an escrow"));
                    }
                })
                .thenSucceed();
    }

    /**
     * Round 21's fixture question, answered in-world instead of by assertion: how far does the public
     * MineColonies bootstrap chain actually get inside a GameTest?
     * <p>
     * Success means the full physical request GameTest is unblocked. Failure is not swallowed: the
     * first step that could not be taken through {@code com.minecolonies.api.*} is named in the
     * assertion message, which is the "concrete blocker with the API gap" the brief asks for instead
     * of a mock.
     */
    private static void colonyFixture(GameTestHelper helper) {
        BlockPos colonyCentre = helper.absolutePos(new BlockPos(2, 1, 2));
        BlockPos hut = helper.absolutePos(new BlockPos(3, 2, 3));

        ColonyFixtureProbe.Result result = ColonyFixtureProbe.bootstrap(
                helper.getLevel(), null, colonyCentre, hut, new ItemStack(Items.COBBLESTONE), 4);

        if (!result.complete()) {
            throw helper.assertionException(Component.literal(
                    "MINECOLONIES_FULL_REQUEST_GAMETEST fixture stopped at " + result.reached()
                            + " (colony route: " + result.colonyRoute() + ") -- " + result.blocker()));
        }

        // The request must be findable through the SAME production discovery chain Round 20 proved,
        // not through the token we happen to be holding.
        var manager = result.colony().getRequestManager();
        var request = manager.getRequestForToken(result.request());
        if (request == null) {
            throw helper.assertionException(Component.literal(
                    "the created request is not retrievable from the colony's own IRequestManager "
                            + "(colony route: " + result.colonyRoute() + ")"));
        }

        // And the RequestKey the bridge persists must round-trip back onto it: this is the identity
        // property Round 20 proved against a StandardToken in isolation, now against a live manager.
        RequestKey key = RequestKey.ofToken(result.colony().getID(), result.request());
        if (key == null) {
            throw helper.assertionException(Component.literal(
                    "a live MineColonies request produced no persistable RequestKey"));
        }
        if (manager.getRequestForToken(key.toToken()) == null) {
            throw helper.assertionException(Component.literal(
                    "a RequestKey rebuilt into a token the live IRequestManager does not recognise"));
        }
        helper.succeed();
    }

    /**
     * The full physical request lifecycle, end to end, against a live colony.
     *
     * <h2>What is real here</h2>
     * The colony, the Warehouse building, the citizen, the request, the {@code StandardToken}, the
     * {@code IRequestManager}, the Warehouse's registered rack and its
     * {@code LegacyItemHandlerResourceAdapter}, and every bridge production class that decides
     * anything: {@code LiveColonyRequestView}, {@code RequestDiscoveryService},
     * {@code RackWarehousePort}, {@code BridgeJournal}, {@code EscrowRecord},
     * {@code ReconciliationService} and {@code BridgeLifecycleService}.
     *
     * <h2>The one stand-in, named honestly</h2>
     * The AE2 side is supplied by a {@link StoragePort} that reports a stock level, not by a live ME
     * network with a populated cell. Standing an ME grid up in a GameTest is a separate fixture and
     * would not change what THIS case is for: the extraction half was proved in Round 19 and the
     * DEVICE authorization decision is exercised against the real {@code SecurityService},
     * {@code SecurityDomainRegistry} and {@code SecurityAwareMEStorage} in
     * {@code BridgeSecurityMatrixTest} / {@code Round20DeviceSecurityTest}. Nothing here fakes a
     * permission, an escrow, a request state or a reconciliation -- only "how many are in the
     * network", which is the world, not a decision.
     */
    private static void fullRequestDelivery(GameTestHelper helper) {
        BlockPos colonyCentre = helper.absolutePos(new BlockPos(2, 1, 2));
        BlockPos hut = helper.absolutePos(new BlockPos(3, 2, 3));
        ItemStack wanted = new ItemStack(Items.COBBLESTONE);
        final int requested = 4;

        ColonyFixtureProbe.Result fixture = ColonyFixtureProbe.bootstrap(
                helper.getLevel(), null, colonyCentre, hut, wanted, requested);
        if (!fixture.complete()) {
            throw helper.assertionException(Component.literal(
                    "fixture stopped at " + fixture.reached() + " -- " + fixture.blocker()));
        }

        // A real MineColonies rack, registered with the real Warehouse so that the bridge's own
        // RackWarehousePort finds it through IWareHouse.getContainers() and nothing else.
        BlockPos rackAbs = helper.absolutePos(RACK_POS);
        helper.setBlock(RACK_POS, com.minecolonies.api.blocks.ModBlocks.blockRack);
        fixture.warehouse().addContainerPosition(rackAbs);
        if (!fixture.warehouse().getContainers().contains(rackAbs)) {
            throw helper.assertionException(RACK_POS, Component.literal(
                    "the rack was not registered with the Warehouse, so the destination under test "
                            + "would not be the colony's own storage"));
        }

        var view = new LiveColonyRequestView(fixture.colony(), fixture.colony().getID());
        if (!view.isAvailable()) {
            throw helper.assertionException(Component.literal(
                    "the live colony view reports unavailable straight after bootstrap"));
        }

        var warehousePort = new RackWarehousePort(helper.getLevel(), fixture.warehouse());
        var journal = new BridgeJournal();
        var cursor = new RequestDiscoveryService.Cursor();
        var storage = new CountingStorage(64);

        // --- 1. DEVICE has no EXTRACT: several cycles must move nothing and leave the request open.
        storage.permitted = false;
        for (int i = 0; i < 5; i++) {
            BridgeLifecycleService.step(journal, view, storage, warehousePort, cursor);
        }
        if (storage.available != 64 || journal.held() != 0 || countInRack(helper) != 0) {
            throw helper.assertionException(Component.literal(
                    "a denied device moved something: network=" + storage.available
                            + " escrow=" + journal.held() + " rack=" + countInRack(helper)));
        }

        // --- 2. Grant EXTRACT. One cycle must discover, probe, extract and deliver exactly `requested`.
        storage.permitted = true;
        BridgeLifecycleService.StepOutcome outcome = null;
        for (int i = 0; i < 8 && (outcome == null || outcome.extractedNow() == 0); i++) {
            outcome = BridgeLifecycleService.step(journal, view, storage, warehousePort, cursor);
        }
        if (outcome == null || outcome.extractedNow() != requested) {
            throw helper.assertionException(Component.literal(
                    "the granted device did not extract exactly " + requested + "; last outcome was "
                            + outcome));
        }
        if (storage.available != 64 - requested) {
            throw helper.assertionException(Component.literal(
                    "the network changed by something other than " + requested + ": now "
                            + storage.available));
        }
        if (countInRack(helper) != requested) {
            throw helper.assertionException(RACK_POS, Component.literal(
                    "the colony's rack holds " + countInRack(helper) + " rather than " + requested));
        }
        if (journal.held() != 0) {
            throw helper.assertionException(Component.literal(
                    "items were left stranded in the escrow: " + journal.held()));
        }
        // TOTAL = AE + ESCROW + DELIVERED
        if (storage.available + journal.held() + countInRack(helper) != 64) {
            throw helper.assertionException(Component.literal("item conservation broken"));
        }
        long extractCallsAfterDelivery = storage.extractCalls;

        // --- 3. Twenty further cycles must not deliver a second time.
        for (int i = 0; i < 20; i++) {
            BridgeLifecycleService.step(journal, view, storage, warehousePort, cursor);
        }
        if (countInRack(helper) != requested) {
            throw helper.assertionException(RACK_POS, Component.literal(
                    "repeated cycles duplicated the delivery: the rack now holds "
                            + countInRack(helper)));
        }
        if (storage.extractCalls != extractCallsAfterDelivery) {
            throw helper.assertionException(Component.literal(
                    "repeated cycles went back to the ME network "
                            + (storage.extractCalls - extractCallsAfterDelivery) + " more times"));
        }

        // --- 4. A restart: the journal is persisted and rebuilt, then cycled again.
        var out = net.minecraft.world.level.storage.TagValueOutput.createWithoutContext(
                net.minecraft.util.ProblemReporter.DISCARDING);
        journal.save(out);
        var reborn = new BridgeJournal();
        reborn.load(net.minecraft.world.level.storage.TagValueInput.create(
                net.minecraft.util.ProblemReporter.DISCARDING,
                helper.getLevel().registryAccess(), out.buildResult()));
        for (int i = 0; i < 10; i++) {
            BridgeLifecycleService.step(reborn, view, storage, warehousePort,
                    new RequestDiscoveryService.Cursor());
        }
        if (countInRack(helper) != requested) {
            throw helper.assertionException(RACK_POS, Component.literal(
                    "a restart re-delivered: the rack now holds " + countInRack(helper)));
        }
        if (storage.available + reborn.held() + countInRack(helper) != 64) {
            throw helper.assertionException(Component.literal(
                    "item conservation broken across the restart"));
        }
        helper.succeed();
    }

    // ================================================================ Round 22: a REAL AE2 network

    /** The ME Drive sits directly on top of the device; the power source on top of that. */
    private static final BlockPos DRIVE_POS = new BlockPos(2, 3, 2);
    private static final BlockPos ENERGY_POS = new BlockPos(2, 4, 2);

    /**
     * Stands up a genuine AE2 network around the bridge device and returns it.
     *
     * <h2>Everything here is a real block</h2>
     * A {@code CREATIVE_ENERGY_CELL} for power, an {@code AEBlocks.DRIVE} holding a real
     * {@code ITEM_CELL_64K}, and the bridge itself -- three adjacent in-world grid node hosts, which
     * is how AE2 forms an ad-hoc (controller-less) grid. Nothing is stubbed and no grid is fabricated
     * in code: the network under test is the one AE2's own node machinery builds.
     *
     * <h2>How the cell is filled without touching the network</h2>
     * The 64k cell is populated through {@code BasicCellInventory.createInventory(stack, null)}
     * <em>before</em> it is put into the drive, i.e. while it is an item in nobody's grid. That is
     * AE2's own idiom ({@code appeng.server.testworld.DriveBuilder.addItemCell64k}) and it means the
     * fixture never performs a network-level {@code insert}. In particular it never needs
     * {@code IActionSource.empty()}, never needs {@code INJECT}, and cannot accidentally prove the
     * security matrix against a source other than the device's own.
     */
    private static void buildRealNetwork(GameTestHelper helper, ItemStack stocked, long amount) {
        helper.setBlock(ENERGY_POS, appeng.core.definitions.AEBlocks.CREATIVE_ENERGY_CELL.block());
        helper.setBlock(DRIVE_POS, appeng.core.definitions.AEBlocks.DRIVE.block());

        var drive = helper.getBlockEntity(DRIVE_POS, appeng.blockentity.storage.DriveBlockEntity.class);
        if (drive == null) {
            throw helper.assertionException(DRIVE_POS, Component.literal(
                    "AEBlocks.DRIVE did not produce a DriveBlockEntity"));
        }

        ItemStack cell = appeng.core.definitions.AEItems.ITEM_CELL_64K.stack();
        var cellInventory = appeng.me.cells.BasicCellInventory.createInventory(cell, null);
        appeng.api.stacks.AEItemKey key = appeng.api.stacks.AEItemKey.of(stocked);
        long stored = cellInventory.insert(key, amount, appeng.api.config.Actionable.MODULATE,
                new appeng.me.helpers.BaseActionSource());
        if (stored != amount) {
            throw helper.assertionException(DRIVE_POS, Component.literal(
                    "could not pre-fill the storage cell: wanted " + amount + ", stored " + stored));
        }
        drive.getInternalInventory().addItems(cell);
    }

    /** @return the live grid the device is part of, or fails the test explaining why there is none. */
    private static appeng.api.networking.IGrid gridOf(GameTestHelper helper, BridgeBlockEntity device) {
        var node = device.getMainNode().getNode();
        if (node == null) {
            throw helper.assertionException(DEVICE_POS, Component.literal(
                    "the device has no AE2 grid node, so there is no real network to test against"));
        }
        if (!node.isActive()) {
            throw helper.assertionException(DEVICE_POS, Component.literal(
                    "the device's node is inactive -- the network has no power or no channel, so a "
                            + "denial here would prove nothing about security"));
        }
        var grid = node.getGrid();
        if (grid == null) {
            throw helper.assertionException(DEVICE_POS, Component.literal(
                    "the device's node belongs to no grid"));
        }
        return grid;
    }

    /**
     * The identity path, asserted as a path and not as an outcome.
     * <p>
     * {@code IStorageService.getInventory()} must hand back AE2's own security decorator, because
     * that is the single place the bridge's {@code EXTRACT} decision is made. If this ever returned a
     * bare {@code NetworkStorage}, every security assertion in this file would be vacuous, so it is
     * checked before any of them run.
     */
    private static void assertStorageIsSecurityAware(GameTestHelper helper,
            appeng.api.networking.IGrid grid) {
        var inventory = grid.getStorageService().getInventory();
        if (!(inventory instanceof appeng.me.security.SecurityAwareMEStorage)) {
            throw helper.assertionException(Component.literal(
                    "the grid's public inventory is a " + inventory.getClass().getName()
                            + ", not a SecurityAwareMEStorage. The bridge would then be extracting "
                            + "through an unguarded storage and every DENY below would be a "
                            + "coincidence."));
        }
    }

    /** A real grid forms around the device and really exposes the stocked cobblestone to it. */
    private static void realGridExposesStorage(GameTestHelper helper) {
        BridgeBlockEntity device = place(helper);
        buildRealNetwork(helper, new ItemStack(Items.COBBLESTONE), 64);

        helper.startSequence()
                // AE2 completes node creation and grid formation on its own server ticks.
                .thenIdle(20)
                .thenExecute(() -> {
                    var grid = gridOf(helper, device);
                    assertStorageIsSecurityAware(helper, grid);

                    var port = new GridStoragePort(grid,
                            appeng.api.networking.security.IActionSource.ofMachine(device));
                    var key = appeng.api.stacks.AEItemKey.of(Items.COBBLESTONE);

                    long visible = port.simulateExtract(key, 64);
                    if (visible != 64) {
                        throw helper.assertionException(DRIVE_POS, Component.literal(
                                "the real network exposes " + visible + " cobblestone to the device "
                                        + "rather than the 64 that were put in the cell"));
                    }
                    long taken = port.extract(key, 10);
                    if (taken != 10) {
                        throw helper.assertionException(Component.literal(
                                "a real MODULATE extraction moved " + taken + " rather than 10"));
                    }
                    if (port.simulateExtract(key, 64) != 54) {
                        throw helper.assertionException(Component.literal(
                                "the real network did not shrink by exactly the extracted amount"));
                    }
                })
                .thenSucceed();
    }

    /**
     * The security matrix from the brief's section 14, run against the real, in-world network.
     * <p>
     * Every decision below is made inside AE2: the assertions read the number returned by
     * {@code GridStoragePort.extract}, which is {@code SecurityAwareMEStorage.extract}, which calls
     * {@code SecurityService.hasPermission} -> {@code resolvePrincipal} -> {@code PrincipalId.Device}.
     * The bridge is never asked whether it thinks it is allowed, so there is no precheck-and-bypass
     * anywhere in this case.
     */
    private static void realGridSecurityMatrix(GameTestHelper helper) {
        BridgeBlockEntity device = place(helper);
        buildRealNetwork(helper, new ItemStack(Items.COBBLESTONE), 512);

        helper.startSequence()
                .thenIdle(20)
                .thenExecute(() -> {
                    var grid = gridOf(helper, device);
                    assertStorageIsSecurityAware(helper, grid);

                    var security = grid.getService(appeng.api.networking.security.ISecurityService.class);
                    if (!(security instanceof appeng.me.security.SecurityService realService)) {
                        throw helper.assertionException(Component.literal(
                                "the grid's security service is "
                                        + (security == null ? "absent" : security.getClass().getName())
                                        + ", not our SecurityService"));
                    }
                    var key = appeng.api.stacks.AEItemKey.of(Items.COBBLESTONE);
                    var deviceSource = appeng.api.networking.security.IActionSource.ofMachine(device);
                    var port = new GridStoragePort(grid, deviceSource);

                    // ---- S1 LEGACY: no domain has ever been bound, so the device may extract.
                    if (realService.getState()
                            != appeng.api.networking.security.SecurityDomainState.LEGACY) {
                        throw helper.assertionException(Component.literal(
                                "a freshly built network is not LEGACY but "
                                        + realService.getState()));
                    }
                    expectExtract(helper, port, key, 8, 8, "S1 LEGACY");

                    // ---- Bind a real, empty-ACL domain owned by a player who is not the device.
                    UUID ownerId = UUID.randomUUID();
                    var domainId = realService.bootstrapDomain(ownerId);
                    if (domainId == null) {
                        throw helper.assertionException(Component.literal(
                                "bootstrapDomain returned null against a live server level, so the "
                                        + "SECURED half of the matrix cannot be run"));
                    }
                    if (realService.getState()
                            != appeng.api.networking.security.SecurityDomainState.SECURED) {
                        throw helper.assertionException(Component.literal(
                                "the network did not become SECURED after bootstrapDomain"));
                    }
                    var registry = appeng.me.security.SecurityDomainRegistry.get(helper.getLevel());
                    var domain = registry.getDomain(domainId);
                    if (domain == null) {
                        throw helper.assertionException(Component.literal(
                                "the bootstrapped domain is not in the server's real registry"));
                    }

                    var devicePrincipal = appeng.api.networking.security.PrincipalId
                            .ofDevice(device.getDeviceId());

                    // ---- S2 SECURED, no grant for this device -> DENY.
                    expectExtract(helper, port, key, 8, 0, "S2 SECURED with no device grant");

                    // ---- S4 a real, explicit PLAYER grant of EXTRACT -> the DEVICE is still denied.
                    //      This is the leak test that matters: AE2 resolves a player-bearing source to
                    //      a player principal and never consults the machine branch, so if the bridge
                    //      ever passed a player through, this grant would silently authorise it.
                    var grantedPlayer = appeng.api.networking.security.PrincipalId
                            .ofPlayer(UUID.randomUUID());
                    domain.setPermissions(grantedPlayer, java.util.EnumSet.allOf(
                            appeng.api.networking.security.SecurityPermissions.class));
                    if (!domain.getEffectivePermissions(grantedPlayer).contains(
                            appeng.api.networking.security.SecurityPermissions.EXTRACT)) {
                        throw helper.assertionException(Component.literal(
                                "S4 setup failed: the player principal did not actually receive "
                                        + "EXTRACT, so the leak test would pass vacuously"));
                    }
                    // The OWNER too: an owner short-circuits to full access for their own principal.
                    if (!domain.isOwner(ownerId)) {
                        throw helper.assertionException(Component.literal(
                                "S4 setup failed: the bootstrapped domain has no owner"));
                    }
                    expectExtract(helper, port, key, 8, 0,
                            "S4 a player grant (and an owner) must not leak to the device");

                    // ---- S5 a grant to a DIFFERENT device -> DENY.
                    var otherDevice = appeng.api.networking.security.PrincipalId
                            .ofDevice(UUID.randomUUID());
                    domain.grant(otherDevice, java.util.EnumSet.of(
                            appeng.api.networking.security.SecurityPermissions.EXTRACT));
                    expectExtract(helper, port, key, 8, 0,
                            "S5 a grant to another device must not leak");

                    // ---- S6 this device has CRAFT but not EXTRACT -> DENY.
                    domain.setPermissions(devicePrincipal, java.util.EnumSet.of(
                            appeng.api.networking.security.SecurityPermissions.CRAFT));
                    expectExtract(helper, port, key, 8, 0, "S6 CRAFT-only device");

                    // ---- S3 this device is granted EXTRACT -> the delivery may proceed.
                    domain.setPermissions(devicePrincipal, java.util.EnumSet.of(
                            appeng.api.networking.security.SecurityPermissions.EXTRACT));
                    expectExtract(helper, port, key, 8, 8, "S3 SECURED with a device EXTRACT grant");

                    // ---- S7 revoke between discovery and extraction -> DENY, no bypass.
                    long beforeRevoke = port.simulateExtract(key, 8);
                    if (beforeRevoke != 8) {
                        throw helper.assertionException(Component.literal(
                                "S7 setup: the device could not see the stock before the revoke"));
                    }
                    domain.revokeAll(devicePrincipal);
                    expectExtract(helper, port, key, 8, 0,
                            "S7 a revoke after a successful probe must still deny the extraction");
                })
                .thenSucceed();
    }

    /** Asserts what a real security-aware extraction returns, and that SIMULATE agrees with it. */
    private static void expectExtract(GameTestHelper helper, GridStoragePort port,
            appeng.api.stacks.AEItemKey key, long ask, long expected, String label) {
        long simulated = port.simulateExtract(key, ask);
        if (simulated != expected) {
            throw helper.assertionException(Component.literal(
                    label + ": SIMULATE returned " + simulated + ", expected " + expected));
        }
        long modulated = port.extract(key, ask);
        if (modulated != expected) {
            throw helper.assertionException(Component.literal(
                    label + ": MODULATE returned " + modulated + ", expected " + expected
                            + ". A SIMULATE/MODULATE disagreement here would mean the bridge could "
                            + "move items the network said it could not."));
        }
    }

    /**
     * ROUND 22'S HEADLINE CASE: real AE2 storage -> real MineColonies request, end to end.
     *
     * <h2>What is real</h2>
     * Every single component. The AE2 side is a live grid built from a Creative Energy Cell, an ME
     * Drive and a populated 64k cell, and every storage decision is taken by AE2's own
     * {@code SecurityAwareMEStorage} + {@code SecurityService} against a {@code PrincipalId.Device}
     * resolved from the block entity's own {@code IDeviceIdentity}. The MineColonies side is a live
     * colony, Warehouse, citizen, building, {@code IRequestManager}, {@code StandardToken} and
     * registered rack. The bridge side is the shipped production code: {@code LiveColonyRequestView},
     * {@code RequestDiscoveryService}, {@code GridStoragePort}, {@code RackWarehousePort},
     * {@code BridgeJournal}, {@code EscrowRecord}, {@code ReconciliationService} and
     * {@code BridgeLifecycleService}.
     * <p>
     * There is no {@code CountingStorage} here. That class remains only in the older case, which is
     * kept so the Round 21 coverage is not reduced.
     */
    private static void realAeToRealColonyEndToEnd(GameTestHelper helper) {
        BridgeBlockEntity device = place(helper);
        ItemStack wanted = new ItemStack(Items.COBBLESTONE);
        final int requested = 4;
        final int stockedInNetwork = 64;
        buildRealNetwork(helper, wanted, stockedInNetwork);

        BlockPos colonyCentre = helper.absolutePos(new BlockPos(2, 1, 2));
        BlockPos hut = helper.absolutePos(new BlockPos(3, 2, 3));

        helper.startSequence()
                .thenIdle(20)
                .thenExecute(() -> {
                    var grid = gridOf(helper, device);
                    assertStorageIsSecurityAware(helper, grid);
                    var security = (appeng.me.security.SecurityService) grid.getService(
                            appeng.api.networking.security.ISecurityService.class);

                    ColonyFixtureProbe.Result fixture = ColonyFixtureProbe.bootstrap(
                            helper.getLevel(), null, colonyCentre, hut, wanted, requested);
                    if (!fixture.complete()) {
                        throw helper.assertionException(Component.literal(
                                "fixture stopped at " + fixture.reached() + " -- " + fixture.blocker()));
                    }

                    BlockPos rackAbs = helper.absolutePos(RACK_POS);
                    helper.setBlock(RACK_POS, com.minecolonies.api.blocks.ModBlocks.blockRack);
                    fixture.warehouse().addContainerPosition(rackAbs);
                    if (!fixture.warehouse().getContainers().contains(rackAbs)) {
                        throw helper.assertionException(RACK_POS, Component.literal(
                                "the rack was not registered with the Warehouse"));
                    }

                    var view = new LiveColonyRequestView(fixture.colony(), fixture.colony().getID());
                    var warehousePort = new RackWarehousePort(helper.getLevel(), fixture.warehouse());
                    var deviceSource = appeng.api.networking.security.IActionSource.ofMachine(device);
                    var storage = new GridStoragePort(grid, deviceSource);
                    var journal = new BridgeJournal();
                    journal.setDurability(device::setChanged);
                    var cursor = new RequestDiscoveryService.Cursor();
                    var key = appeng.api.stacks.AEItemKey.of(wanted);

                    // ---- 1. SECURED with no grant for this device: many cycles must move nothing.
                    UUID ownerId = UUID.randomUUID();
                    var domainId = security.bootstrapDomain(ownerId);
                    if (domainId == null) {
                        throw helper.assertionException(Component.literal(
                                "bootstrapDomain returned null; the DENY half cannot be proved"));
                    }
                    var registry = appeng.me.security.SecurityDomainRegistry.get(helper.getLevel());
                    var domain = registry.getDomain(domainId);
                    var devicePrincipal = appeng.api.networking.security.PrincipalId
                            .ofDevice(device.getDeviceId());

                    for (int i = 0; i < 5; i++) {
                        BridgeLifecycleService.step(journal, view, storage, warehousePort, cursor);
                    }
                    long inNetwork = countInNetwork(grid, key);
                    if (journal.held() != 0 || countInRack(helper) != 0) {
                        throw helper.assertionException(Component.literal(
                                "a device with no EXTRACT grant moved something: escrow="
                                        + journal.held() + " rack=" + countInRack(helper)));
                    }

                    // ---- 2. Grant EXTRACT to THIS device. One cycle must deliver exactly `requested`.
                    domain.setPermissions(devicePrincipal, java.util.EnumSet.of(
                            appeng.api.networking.security.SecurityPermissions.EXTRACT));

                    BridgeLifecycleService.StepOutcome outcome = null;
                    for (int i = 0; i < 8 && (outcome == null || outcome.extractedNow() == 0); i++) {
                        outcome = BridgeLifecycleService.step(journal, view, storage, warehousePort,
                                cursor);
                    }
                    if (outcome == null || outcome.extractedNow() != requested) {
                        throw helper.assertionException(Component.literal(
                                "the granted device did not extract exactly " + requested
                                        + " out of the REAL network; last outcome was " + outcome));
                    }
                    if (countInRack(helper) != requested) {
                        throw helper.assertionException(RACK_POS, Component.literal(
                                "the colony's real rack holds " + countInRack(helper)
                                        + " rather than " + requested));
                    }
                    if (journal.held() != 0) {
                        throw helper.assertionException(Component.literal(
                                "items were stranded in the escrow: " + journal.held()));
                    }

                    // ---- 3. Item conservation across the REAL network.
                    long networkNow = countInNetwork(grid, key);
                    if (networkNow + journal.held() + countInRack(helper) != stockedInNetwork) {
                        throw helper.assertionException(Component.literal(
                                "item conservation broken against real AE2 storage: network="
                                        + networkNow + " escrow=" + journal.held()
                                        + " rack=" + countInRack(helper)
                                        + " expected total " + stockedInNetwork));
                    }
                    if (networkNow != stockedInNetwork - requested) {
                        throw helper.assertionException(Component.literal(
                                "the real network moved by something other than " + requested
                                        + ": " + inNetwork + " -> " + networkNow));
                    }

                    // ---- 4. A hundred further cycles must not deliver or extract a second time.
                    for (int i = 0; i < 100; i++) {
                        BridgeLifecycleService.step(journal, view, storage, warehousePort, cursor);
                    }
                    if (countInRack(helper) != requested
                            || countInNetwork(grid, key) != networkNow) {
                        throw helper.assertionException(Component.literal(
                                "100 retries against real AE2 storage duplicated: rack="
                                        + countInRack(helper) + " network="
                                        + countInNetwork(grid, key)));
                    }

                    // ---- 5. A real restart: the journal is persisted and rebuilt from those bytes.
                    var out = net.minecraft.world.level.storage.TagValueOutput.createWithoutContext(
                            net.minecraft.util.ProblemReporter.DISCARDING);
                    journal.save(out);
                    var reborn = new BridgeJournal();
                    reborn.load(net.minecraft.world.level.storage.TagValueInput.create(
                            net.minecraft.util.ProblemReporter.DISCARDING,
                            helper.getLevel().registryAccess(), out.buildResult()));
                    for (int i = 0; i < 20; i++) {
                        BridgeLifecycleService.step(reborn, view, storage, warehousePort,
                                new RequestDiscoveryService.Cursor());
                    }
                    long networkAfterRestart = countInNetwork(grid, key);
                    if (countInRack(helper) != requested || networkAfterRestart != networkNow) {
                        throw helper.assertionException(Component.literal(
                                "a restart against real AE2 storage re-delivered or re-extracted: "
                                        + "rack=" + countInRack(helper) + " network="
                                        + networkAfterRestart));
                    }
                    if (networkAfterRestart + reborn.held() + countInRack(helper) != stockedInNetwork) {
                        throw helper.assertionException(Component.literal(
                                "item conservation broken across the restart"));
                    }
                })
                .thenSucceed();
    }

    // ================================================================ ROUND 23: real autocrafting

    /** A one-block 4k crafting CPU. {@code CraftingCPUCalculator} forms a cluster from any single
     *  crafting block that reports storage bytes, so this really is a CPU and not a stand-in. */
    private static final BlockPos CPU_POS = new BlockPos(3, 3, 2);
    /** The Pattern Provider, adjacent to the drive so it joins the same ad-hoc grid. */
    private static final BlockPos PROVIDER_POS = new BlockPos(1, 3, 2);
    /** The Molecular Assembler that actually executes a vanilla crafting-table pattern. */
    private static final BlockPos ASSEMBLER_POS = new BlockPos(1, 4, 2);

    /** The ingredient stocked in the ME cell. */
    private static final net.minecraft.world.item.Item CRAFT_INPUT = Items.COBBLESTONE;
    /** The item the colony asks for, and which must NOT be in storage at the start. */
    private static final net.minecraft.world.item.Item CRAFT_OUTPUT = Items.COBBLESTONE_STAIRS;

    /**
     * Encodes a genuine vanilla crafting-table pattern: 6 cobblestone in the stair shape -&gt; 4
     * cobblestone stairs.
     *
     * <h2>Why the recipe is looked up rather than declared</h2>
     * The pattern is built from the recipe the running server actually has
     * ({@code level.recipeAccess().getRecipeFor(RecipeType.CRAFTING, ...)}) and from the result that
     * recipe itself assembles. Nothing about the output is asserted by the fixture; if the datapack
     * ever changed, this would fail to find a recipe rather than quietly encode a fiction.
     */
    private static ItemStack encodeStairPattern(net.minecraft.server.level.ServerLevel level) {
        var grid = net.minecraft.core.NonNullList.withSize(9, ItemStack.EMPTY);
        //  X . .
        //  X X .
        //  X X X
        for (int slot : new int[] { 0, 3, 4, 6, 7, 8 }) {
            grid.set(slot, new ItemStack(CRAFT_INPUT));
        }
        var input = net.minecraft.world.item.crafting.CraftingInput.of(3, 3, grid);
        var recipe = level.recipeAccess()
                .getRecipeFor(net.minecraft.world.item.crafting.RecipeType.CRAFTING, input, level)
                .orElseThrow(() -> new IllegalStateException(
                        "the running server has no vanilla crafting recipe for the stair shape; the "
                                + "autocrafting fixture cannot encode a real pattern"));
        ItemStack result = recipe.value().assemble(input);
        if (result.isEmpty() || !result.is(CRAFT_OUTPUT)) {
            throw new IllegalStateException("the stair recipe assembled " + result
                    + " rather than " + CRAFT_OUTPUT);
        }
        ItemStack[] sparseInputs = new ItemStack[9];
        for (int i = 0; i < 9; i++) {
            sparseInputs[i] = grid.get(i);
        }
        // allowSubstitutes = false, allowFluidSubstitutes = false. Round 23 is exact-identity only;
        // a substituting pattern would let AE2 satisfy the job with something else.
        return appeng.api.crafting.PatternDetailsHelper.encodeCraftingPattern(
                recipe, sparseInputs, result, false, false);
    }

    /**
     * Stands up a genuine, fully-functional AE2 autocrafting network around the bridge.
     *
     * <h2>Everything here is a real block doing its real job</h2>
     * <ul>
     * <li>{@code AEBlocks.CREATIVE_ENERGY_CELL} + {@code AEBlocks.DRIVE} + a real
     *     {@code AEItems.ITEM_CELL_64K} pre-filled with the INGREDIENT (inherited from
     *     {@link #buildRealNetwork});</li>
     * <li>{@code AEBlocks.CRAFTING_STORAGE_4K} -- a real crafting CPU cluster, formed by AE2's own
     *     {@code CraftingCPUCalculator};</li>
     * <li>{@code AEBlocks.PATTERN_PROVIDER} holding a real encoded pattern produced by the public
     *     {@code PatternDetailsHelper.encodeCraftingPattern};</li>
     * <li>{@code AEBlocks.MOLECULAR_ASSEMBLER} adjacent to it, which is what actually performs a
     *     crafting-table pattern.</li>
     * </ul>
     * The requested OUTPUT is deliberately absent from storage, so nothing in the test can be
     * satisfied from stock and the only way it can appear is if AE2 really crafts it.
     */
    private static void buildRealCraftingNetwork(GameTestHelper helper, long ingredientAmount) {
        buildRealNetwork(helper, new ItemStack(CRAFT_INPUT), ingredientAmount);

        helper.setBlock(CPU_POS, appeng.core.definitions.AEBlocks.CRAFTING_STORAGE_4K.block());
        helper.setBlock(PROVIDER_POS, appeng.core.definitions.AEBlocks.PATTERN_PROVIDER.block());
        helper.setBlock(ASSEMBLER_POS, appeng.core.definitions.AEBlocks.MOLECULAR_ASSEMBLER.block());

        var provider = helper.getBlockEntity(PROVIDER_POS,
                appeng.blockentity.crafting.PatternProviderBlockEntity.class);
        if (provider == null) {
            throw helper.assertionException(PROVIDER_POS, Component.literal(
                    "AEBlocks.PATTERN_PROVIDER did not produce a PatternProviderBlockEntity"));
        }
        ItemStack pattern = encodeStairPattern(helper.getLevel());
        if (!appeng.api.crafting.PatternDetailsHelper.isEncodedPattern(pattern)) {
            throw helper.assertionException(PROVIDER_POS, Component.literal(
                    "the fixture produced something that is not an encoded pattern"));
        }
        // NEGATIVE CONTROL, RUN AND RECORDED: replacing this line with `pattern.copy()` -- i.e. not
        // installing the pattern at all -- makes ALL THREE Round-23 cases fail at tick 0 with
        // "the Pattern Provider refused the encoded pattern". The fixture is therefore load-bearing.
        ItemStack leftover = provider.getLogic().getPatternInv().addItems(pattern);
        if (!leftover.isEmpty()) {
            throw helper.assertionException(PROVIDER_POS, Component.literal(
                    "the Pattern Provider refused the encoded pattern"));
        }
    }

    /** @return the number of crafting CPUs on the grid that are busy producing this exact key. */
    private static int cpusCraftingExactly(appeng.api.networking.IGrid grid,
            appeng.api.stacks.AEItemKey key) {
        int busy = 0;
        for (var cpu : grid.getCraftingService().getCpus()) {
            if (!cpu.isBusy()) {
                continue;
            }
            var status = cpu.getJobStatus();
            if (status != null && key.equals(status.crafting().what())) {
                busy++;
            }
        }
        return busy;
    }

    /**
     * The fixture itself, asserted before anything is built on top of it.
     * <p>
     * If the crafting CPU never forms, or the pattern never becomes visible to the crafting service,
     * every autocrafting assertion afterwards would pass or fail for the wrong reason. So the fixture
     * gets its own case and its own failure message.
     */
    private static void realCraftingFixtureForms(GameTestHelper helper) {
        BridgeBlockEntity device = place(helper);
        buildRealCraftingNetwork(helper, 512);
        var output = appeng.api.stacks.AEItemKey.of(CRAFT_OUTPUT);

        helper.startSequence()
                .thenIdle(40)
                .thenExecute(() -> {
                    var grid = gridOf(helper, device);
                    assertStorageIsSecurityAware(helper, grid);

                    if (grid.getCraftingService().getCpus().isEmpty()) {
                        throw helper.assertionException(CPU_POS, Component.literal(
                                "no crafting CPU formed on the grid, so no job could ever be placed. "
                                        + "Every autocraft assertion would be vacuous."));
                    }
                    if (!grid.getCraftingService().isCraftable(output)) {
                        throw helper.assertionException(PROVIDER_POS, Component.literal(
                                "the grid does not report " + CRAFT_OUTPUT
                                        + " as craftable, so the encoded pattern never reached the "
                                        + "crafting service"));
                    }
                    if (countInNetwork(grid, output) != 0) {
                        throw helper.assertionException(Component.literal(
                                "the requested output is ALREADY in storage ("
                                        + countInNetwork(grid, output)
                                        + "); the end-to-end case could then pass without crafting "
                                        + "anything"));
                    }
                    if (countInNetwork(grid, appeng.api.stacks.AEItemKey.of(CRAFT_INPUT)) != 512) {
                        throw helper.assertionException(Component.literal(
                                "the ingredient is not stocked as expected"));
                    }

                    // The Molecular Assembler is the block that actually executes a crafting-table
                    // pattern. If it is not on the grid, the job would be accepted and then never
                    // progress, which is a far more confusing failure than this one.
                    var assembler = helper.getBlockEntity(ASSEMBLER_POS,
                            appeng.blockentity.crafting.MolecularAssemblerBlockEntity.class);
                    if (assembler == null) {
                        throw helper.assertionException(ASSEMBLER_POS, Component.literal(
                                "AEBlocks.MOLECULAR_ASSEMBLER did not produce a block entity"));
                    }
                    var assemblerNode = assembler.getGridNode(net.minecraft.core.Direction.UP);
                    if (assemblerNode == null || !assemblerNode.isActive()
                            || assemblerNode.getGrid() != grid) {
                        throw helper.assertionException(ASSEMBLER_POS, Component.literal(
                                "the Molecular Assembler is not an active member of the bridge's grid "
                                        + "(node=" + assemblerNode + "); a job would be accepted and "
                                        + "then never progress"));
                    }
                })
                // AE2 ITSELF must be able to craft this on this fixture, with no bridge involved at
                // all. Proving it here separates "the fixture cannot craft" from "the bridge did not
                // ask correctly", which are completely different bugs with the same symptom.
                .thenExecute(() -> {
                    var grid = gridOf(helper, device);
                    var src = appeng.api.networking.security.IActionSource.ofMachine(device);
                    var future = grid.getCraftingService().beginCraftingCalculation(
                            helper.getLevel(), () -> src, output, 4,
                            appeng.api.networking.crafting.CalculationStrategy.REPORT_MISSING_ITEMS);
                    NATIVE_PLAN.set(future);
                })
                .thenWaitUntil(() -> {
                    var future = NATIVE_PLAN.get();
                    if (!future.isDone()) {
                        throw helper.assertionException(Component.literal(
                                "AE2's own crafting calculation has not finished yet"));
                    }
                })
                .thenExecute(() -> {
                    var grid = gridOf(helper, device);
                    var src = appeng.api.networking.security.IActionSource.ofMachine(device);
                    appeng.api.networking.crafting.ICraftingPlan plan;
                    try {
                        plan = NATIVE_PLAN.get().get();
                    } catch (Exception e) {
                        throw helper.assertionException(Component.literal(
                                "AE2's own crafting calculation failed: " + e));
                    }
                    if (plan.simulation()) {
                        throw helper.assertionException(Component.literal(
                                "AE2 could not produce a complete plan on this fixture; missing "
                                        + plan.missingItems()));
                    }
                    var result = grid.getCraftingService().submitJob(plan, null, null, false, src);
                    if (!result.successful()) {
                        throw helper.assertionException(Component.literal(
                                "AE2 refused its own job on this fixture: " + result.errorCode()
                                        + " / " + result.errorDetail()));
                    }
                })
                .thenWaitUntil(() -> {
                    var grid = gridOf(helper, device);
                    long made = countInNetwork(grid, output);
                    if (made < 4) {
                        throw helper.assertionException(Component.literal(
                                "AE2's own job has produced " + made + "/4 " + CRAFT_OUTPUT
                                        + " so far; busyCpus=" + cpusCraftingExactly(grid, output)));
                    }
                })
                .thenSucceed();
    }

    /** Holds the native plan across two stages of the fixture case's sequence. */
    private static final java.util.concurrent.atomic.AtomicReference<
            java.util.concurrent.Future<appeng.api.networking.crafting.ICraftingPlan>> NATIVE_PLAN =
                    new java.util.concurrent.atomic.AtomicReference<>();

    /**
     * ROUND 23'S DEVICE CRAFT ACL, IN WORLD (brief G1-G5).
     *
     * <h2>What decides each case</h2>
     * AE2's own {@code CraftingService.submitJob}, which asks the real {@code SecurityService} for
     * {@code SecurityPermissions.CRAFT} against the principal it resolves from the action source. The
     * bridge is never asked whether it thinks it may craft; the assertions read what AE2 answered and
     * what the real crafting CPUs are actually doing.
     */
    private static void realDeviceCraftAcl(GameTestHelper helper) {
        BridgeBlockEntity device = place(helper);
        buildRealCraftingNetwork(helper, 512);
        var output = appeng.api.stacks.AEItemKey.of(CRAFT_OUTPUT);
        BlockPos colonyCentre = helper.absolutePos(new BlockPos(2, 1, 2));
        BlockPos hut = helper.absolutePos(new BlockPos(3, 2, 3));

        helper.startSequence()
                .thenIdle(40)
                .thenExecute(() -> {
                    var grid = gridOf(helper, device);
                    assertStorageIsSecurityAware(helper, grid);
                    var security = (appeng.me.security.SecurityService) grid.getService(
                            appeng.api.networking.security.ISecurityService.class);

                    ColonyFixtureProbe.Result fixture = ColonyFixtureProbe.bootstrap(
                            helper.getLevel(), null, colonyCentre, hut,
                            new ItemStack(CRAFT_OUTPUT), 4);
                    if (!fixture.complete()) {
                        throw helper.assertionException(Component.literal(
                                "fixture stopped at " + fixture.reached() + " -- " + fixture.blocker()));
                    }
                    BlockPos rackAbs = helper.absolutePos(RACK_POS);
                    helper.setBlock(RACK_POS, com.minecolonies.api.blocks.ModBlocks.blockRack);
                    fixture.warehouse().addContainerPosition(rackAbs);

                    var view = new LiveColonyRequestView(fixture.colony(), fixture.colony().getID());
                    var warehousePort = new RackWarehousePort(helper.getLevel(), fixture.warehouse());
                    var deviceSource = appeng.api.networking.security.IActionSource.ofMachine(device);
                    var storage = new GridStoragePort(grid, deviceSource);
                    var crafting = new GridCraftingPort(grid, helper.getLevel(), deviceSource, device);

                    UUID ownerId = UUID.randomUUID();
                    var domainId = security.bootstrapDomain(ownerId);
                    if (domainId == null) {
                        throw helper.assertionException(Component.literal(
                                "bootstrapDomain returned null; the ACL half cannot be proved"));
                    }
                    var registry = appeng.me.security.SecurityDomainRegistry.get(helper.getLevel());
                    var domain = registry.getDomain(domainId);
                    var devicePrincipal = appeng.api.networking.security.PrincipalId
                            .ofDevice(device.getDeviceId());

                    // ---- G1: DEVICE has EXTRACT only. The pattern exists, the output does not.
                    domain.setPermissions(devicePrincipal, java.util.EnumSet.of(
                            appeng.api.networking.security.SecurityPermissions.EXTRACT));
                    expectNoJob(helper, grid, output, crafting, storage, view, warehousePort,
                            "G1 EXTRACT-only device");

                    // ---- G2: a PLAYER is granted CRAFT; our DEVICE is not.
                    domain.setPermissions(appeng.api.networking.security.PrincipalId
                            .ofPlayer(UUID.randomUUID()),
                            java.util.EnumSet.allOf(
                                    appeng.api.networking.security.SecurityPermissions.class));
                    domain.setPermissions(devicePrincipal, java.util.EnumSet.of(
                            appeng.api.networking.security.SecurityPermissions.EXTRACT));
                    expectNoJob(helper, grid, output, crafting, storage, view, warehousePort,
                            "G2 a player CRAFT grant must not leak to the device");

                    // ---- G2b: ANOTHER device is granted CRAFT; ours is not.
                    domain.grant(appeng.api.networking.security.PrincipalId.ofDevice(UUID.randomUUID()),
                            java.util.EnumSet.of(
                                    appeng.api.networking.security.SecurityPermissions.CRAFT,
                                    appeng.api.networking.security.SecurityPermissions.EXTRACT));
                    expectNoJob(helper, grid, output, crafting, storage, view, warehousePort,
                            "G2b another device's CRAFT grant must not leak");

                    // ---- G4/G5 prerequisite: CRAFT alone must not start a job either, because the
                    //      bridge refuses a fulfilment whose output it could never take out.
                    domain.setPermissions(devicePrincipal, java.util.EnumSet.of(
                            appeng.api.networking.security.SecurityPermissions.CRAFT));
                    if (!crafting.craftPermittedForStatusReport()) {
                        throw helper.assertionException(Component.literal(
                                "setup failed: the real SecurityService denies CRAFT to a device that "
                                        + "was just granted it, so G3 below would pass vacuously"));
                    }
                    if (crafting.extractPermittedForStatusReport()) {
                        throw helper.assertionException(Component.literal(
                                "CRAFT implied EXTRACT on the real SecurityService"));
                    }
                    expectNoJob(helper, grid, output, crafting, storage, view, warehousePort,
                            "G4 CRAFT without EXTRACT: AUTOCRAFT_PREFLIGHT_DENIED_MISSING_EXTRACT");

                    // ---- G3: CRAFT + EXTRACT -> a REAL job really starts on a REAL CPU.
                    domain.setPermissions(devicePrincipal, java.util.EnumSet.of(
                            appeng.api.networking.security.SecurityPermissions.CRAFT,
                            appeng.api.networking.security.SecurityPermissions.EXTRACT));

                    ACL_RUN.set(new AutocraftRun(grid, view, storage, crafting, warehousePort,
                            new BridgeJournal(), new CraftJournal(),
                            new RequestDiscoveryService.Cursor()));
                })
                // AE2's crafting calculation is genuinely asynchronous -- CraftingService hands the
                // job to CRAFTING_POOL -- so the plan cannot possibly be ready inside the same tick
                // the attempt was opened. The bridge is therefore driven a step per tick, exactly as
                // the server tick drives it, rather than being spun synchronously.
                .thenWaitUntil(() -> {
                    AutocraftRun run = ACL_RUN.get();
                    BridgeLifecycleService.stepWithCrafting(run.journal, run.craftJournal, run.view,
                            run.storage, run.crafting, run.warehouse, run.cursor);
                    if (run.craftJournal.state() != CraftLifecycle.ACTIVE) {
                        throw helper.assertionException(Component.literal(
                                "G3 a device holding CRAFT+EXTRACT has not got a job accepted yet; "
                                        + "state is " + run.craftJournal.state()));
                    }
                })
                .thenExecute(() -> {
                    AutocraftRun run = ACL_RUN.get();
                    if (run.craftJournal.link() == null) {
                        throw helper.assertionException(Component.literal(
                                "G3 the job was accepted but AE2 returned no crafting link"));
                    }
                    if (cpusCraftingExactly(run.grid, output) != 1) {
                        throw helper.assertionException(CPU_POS, Component.literal(
                                "G3 no REAL crafting CPU is producing " + CRAFT_OUTPUT
                                        + "; the 'job' was not a real one"));
                    }
                })
                // ---- Duplicate protection against the real grid: 100 more cycles, still one job.
                .thenExecuteFor(100, () -> {
                    AutocraftRun run = ACL_RUN.get();
                    BridgeLifecycleService.stepWithCrafting(run.journal, run.craftJournal, run.view,
                            run.storage, run.crafting, run.warehouse, run.cursor);
                })
                .thenExecute(() -> {
                    AutocraftRun run = ACL_RUN.get();
                    int busy = cpusCraftingExactly(run.grid, output);
                    if (busy > 1) {
                        throw helper.assertionException(CPU_POS, Component.literal(
                                "100 polling cycles produced " + busy
                                        + " concurrent jobs for the same exact key"));
                    }
                    if (run.craftJournal.attempt() != null
                            && run.craftJournal.attempt().state() == CraftLifecycle.ACTIVE
                            && busy != 1) {
                        throw helper.assertionException(CPU_POS, Component.literal(
                                "the bridge believes its job is ACTIVE but no CPU is producing it"));
                    }
                })
                .thenSucceed();
    }

    /** Holds the ACL case's run across the stages of its sequence. */
    private static final java.util.concurrent.atomic.AtomicReference<AutocraftRun> ACL_RUN =
            new java.util.concurrent.atomic.AtomicReference<>();

    /**
     * Runs several bridge cycles and fails if any real crafting job was started.
     * <p>
     * The observation is of the REAL grid -- {@code ICraftingCPU.getJobStatus()} -- not of a bridge
     * status string, so it cannot be satisfied by the bridge merely believing it did not submit.
     */
    private static void expectNoJob(GameTestHelper helper,
            appeng.api.networking.IGrid grid,
            appeng.api.stacks.AEItemKey output,
            CraftingPort crafting,
            StoragePort storage,
            ColonyRequestView view,
            WarehousePort warehouse,
            String label) {
        var journal = new BridgeJournal();
        var craftJournal = new CraftJournal();
        var cursor = new RequestDiscoveryService.Cursor();
        for (int i = 0; i < 12; i++) {
            BridgeLifecycleService.stepWithCrafting(journal, craftJournal, view, storage, crafting,
                    warehouse, cursor);
        }
        int busy = cpusCraftingExactly(grid, output);
        if (busy != 0) {
            throw helper.assertionException(CPU_POS, Component.literal(
                    label + ": " + busy + " real crafting job(s) were started for " + CRAFT_OUTPUT
                            + " by a device that must not have been allowed to"));
        }
        if (craftJournal.state() == CraftLifecycle.ACTIVE) {
            throw helper.assertionException(Component.literal(
                    label + ": the bridge believes it holds an ACTIVE crafting link"));
        }
    }

    /**
     * ROUND 23'S HEADLINE CASE: a real AE2 crafting job feeds the unchanged Round-22 delivery protocol.
     *
     * <h2>What is real -- every single component</h2>
     * A live AE2 grid (Creative Energy Cell, ME Drive, real 64k cell), a real crafting CPU cluster, a
     * real Pattern Provider holding a real encoded vanilla crafting pattern, a real Molecular
     * Assembler that actually executes it, the real {@code SecurityService} +
     * {@code SecurityDomainRegistry} + {@code SecurityAwareMEStorage} deciding {@code CRAFT} and
     * {@code EXTRACT} independently against this block entity's own {@code PrincipalId.Device}, and a
     * live MineColonies colony, Warehouse, citizen, building, {@code IRequestManager},
     * {@code StandardToken} and registered rack. The bridge side is the shipped production code.
     *
     * <h2>The property being proved</h2>
     * The requested item is <b>absent from storage at the start</b> and can only appear if AE2 really
     * crafts it. When it does appear it goes into <em>ordinary network storage</em> -- because the
     * bridge's {@code insertCraftedItems} refuses it -- and from there it travels the unchanged
     * Round-22 road: probe, DEVICE extract, escrow, write-ahead, warehouse insert, reconciliation.
     * There is no crafting-specific delivery path anywhere.
     */
    private static void realAutocraftEndToEnd(GameTestHelper helper) {
        BridgeBlockEntity device = place(helper);
        buildRealCraftingNetwork(helper, 512);
        final int requested = 4;
        var output = appeng.api.stacks.AEItemKey.of(CRAFT_OUTPUT);
        var ingredient = appeng.api.stacks.AEItemKey.of(CRAFT_INPUT);
        BlockPos colonyCentre = helper.absolutePos(new BlockPos(2, 1, 2));
        BlockPos hut = helper.absolutePos(new BlockPos(3, 2, 3));

        // Boxed so the sequence's later stages can see what the setup stage built.
        var state = new java.util.concurrent.atomic.AtomicReference<AutocraftRun>();

        helper.startSequence()
                .thenIdle(40)
                .thenExecute(() -> {
                    var grid = gridOf(helper, device);
                    assertStorageIsSecurityAware(helper, grid);
                    var security = (appeng.me.security.SecurityService) grid.getService(
                            appeng.api.networking.security.ISecurityService.class);

                    if (grid.getCraftingService().getCpus().isEmpty()) {
                        throw helper.assertionException(CPU_POS, Component.literal(
                                "no real crafting CPU formed"));
                    }
                    if (countInNetwork(grid, output) != 0) {
                        throw helper.assertionException(Component.literal(
                                "the requested item is already stored; this case would prove nothing"));
                    }

                    ColonyFixtureProbe.Result fixture = ColonyFixtureProbe.bootstrap(
                            helper.getLevel(), null, colonyCentre, hut,
                            new ItemStack(CRAFT_OUTPUT), requested);
                    if (!fixture.complete()) {
                        throw helper.assertionException(Component.literal(
                                "fixture stopped at " + fixture.reached() + " -- " + fixture.blocker()));
                    }
                    BlockPos rackAbs = helper.absolutePos(RACK_POS);
                    helper.setBlock(RACK_POS, com.minecolonies.api.blocks.ModBlocks.blockRack);
                    fixture.warehouse().addContainerPosition(rackAbs);
                    if (!fixture.warehouse().getContainers().contains(rackAbs)) {
                        throw helper.assertionException(RACK_POS, Component.literal(
                                "the rack was not registered with the Warehouse"));
                    }

                    var deviceSource = appeng.api.networking.security.IActionSource.ofMachine(device);
                    var run = new AutocraftRun(
                            grid,
                            new LiveColonyRequestView(fixture.colony(), fixture.colony().getID()),
                            new GridStoragePort(grid, deviceSource),
                            new GridCraftingPort(grid, helper.getLevel(), deviceSource, device),
                            new RackWarehousePort(helper.getLevel(), fixture.warehouse()),
                            new BridgeJournal(),
                            new CraftJournal(),
                            new RequestDiscoveryService.Cursor());
                    run.journal.setDurability(device::setChanged);
                    run.craftJournal.setDurability(device::setChanged);
                    state.set(run);

                    UUID ownerId = UUID.randomUUID();
                    var domainId = security.bootstrapDomain(ownerId);
                    if (domainId == null) {
                        throw helper.assertionException(Component.literal("bootstrapDomain returned null"));
                    }
                    var domain = appeng.me.security.SecurityDomainRegistry.get(helper.getLevel())
                            .getDomain(domainId);
                    run.domain = domain;
                    run.devicePrincipal = appeng.api.networking.security.PrincipalId
                            .ofDevice(device.getDeviceId());

                    // -------------------------------------------------------------------------
                    // OPERATOR PREREQUISITE -- NARROWED IN ROUND 24, AND STILL NOT ABOUT THE BRIDGE.
                    //
                    // On a SECURED network, AE2's own crafting machinery cannot put a finished item
                    // back into storage unless something grants INJECT. The Pattern Provider returns
                    // output through PatternProviderReturnInventory.injectIntoNetwork ->
                    // storage.insert(..., src) with its own machine source, and SecurityAwareMEStorage
                    // gates that on INJECT (SecurityAwareMEStorage.java:60).
                    //
                    // Round 23 could only satisfy this with a blanket `EVERYONE -> INJECT` grant,
                    // because the Pattern Provider was not an IDeviceIdentity: SecurityService
                    // .resolvePrincipal returned null for it, so NO ACL entry could address it and
                    // only EVERYONE applied (SecurityService.java:209-212). That was recorded as
                    // Round 23 FINDING-1.
                    //
                    // Round 24 made PatternProviderBlockEntity/PatternProviderPart real
                    // PrincipalId.Device principals, so the prerequisite is now expressed the way an
                    // operator actually should: a grant to THIS ONE Pattern Provider, and nothing
                    // else. EVERYONE is granted nothing at all here -- asserted below.
                    //
                    // It does NOT weaken anything this case proves. INJECT is not EXTRACT and is not
                    // CRAFT, and this grant names a device that is not the bridge: phases 1 and 2
                    // below assert the bridge device can neither craft nor deliver until it is
                    // explicitly granted each one. The bridge itself never asks for INJECT --
                    // StoragePort has no insert method at all, which Round21CrashBoundaryTest pins
                    // structurally.
                    var providerBe = helper.getBlockEntity(PROVIDER_POS,
                            appeng.blockentity.crafting.PatternProviderBlockEntity.class);
                    if (providerBe == null) {
                        throw helper.assertionException(PROVIDER_POS, Component.literal(
                                "the Pattern Provider block entity vanished before the ACL was set up"));
                    }
                    var providerPrincipal = appeng.api.networking.security.PrincipalId
                            .ofDevice(providerBe.getDeviceId());
                    if (providerPrincipal.equals(run.devicePrincipal)) {
                        throw helper.assertionException(Component.literal(
                                "the Pattern Provider and the bridge resolved to the SAME device "
                                        + "principal; the DENY phases below would pass vacuously"));
                    }
                    domain.grant(providerPrincipal,
                            java.util.EnumSet.of(
                                    appeng.api.networking.security.SecurityPermissions.INJECT));

                    // Round 24 hard invariant (brief §20 P1, §36 STOP-2): secure autocrafting must
                    // work with NO broad grants whatsoever.
                    if (!domain.getPermissions(appeng.api.networking.security.PrincipalId.EVERYONE)
                            .isEmpty()) {
                        throw helper.assertionException(Component.literal(
                                "EVERYONE holds permissions in this fixture; EVERYONE_INJECT_REQUIRED "
                                        + "must be NO"));
                    }
                    if (domain.getEffectivePermissions(run.devicePrincipal)
                            .contains(appeng.api.networking.security.SecurityPermissions.CRAFT)) {
                        throw helper.assertionException(Component.literal(
                                "the INJECT grant leaked CRAFT to the device; the DENY phases below "
                                        + "would pass vacuously"));
                    }
                })
                // ---- PHASE 1: SECURED with NO device grant. Nothing may happen at all.
                .thenExecuteFor(60, () -> {
                    AutocraftRun run = state.get();
                    BridgeLifecycleService.stepWithCrafting(run.journal, run.craftJournal, run.view,
                            run.storage, run.crafting, run.warehouse, run.cursor);
                })
                .thenExecute(() -> {
                    AutocraftRun run = state.get();
                    if (cpusCraftingExactly(run.grid, output) != 0) {
                        throw helper.assertionException(CPU_POS, Component.literal(
                                "a device with no grants started a real crafting job"));
                    }
                    if (countInRack(helper) != 0 || run.journal.held() != 0) {
                        throw helper.assertionException(Component.literal(
                                "a device with no grants moved items: rack=" + countInRack(helper)
                                        + " escrow=" + run.journal.held()));
                    }
                })
                // ---- PHASE 2: EXTRACT only. Still no job, because CRAFT is genuinely required.
                .thenExecute(() -> {
                    AutocraftRun run = state.get();
                    run.domain.setPermissions(run.devicePrincipal, java.util.EnumSet.of(
                            appeng.api.networking.security.SecurityPermissions.EXTRACT));
                })
                .thenExecuteFor(60, () -> {
                    AutocraftRun run = state.get();
                    BridgeLifecycleService.stepWithCrafting(run.journal, run.craftJournal, run.view,
                            run.storage, run.crafting, run.warehouse, run.cursor);
                })
                .thenExecute(() -> {
                    AutocraftRun run = state.get();
                    if (cpusCraftingExactly(run.grid, output) != 0) {
                        throw helper.assertionException(CPU_POS, Component.literal(
                                "an EXTRACT-only device started a real crafting job; EXTRACT must not "
                                        + "imply CRAFT"));
                    }
                    if (countInRack(helper) != 0) {
                        throw helper.assertionException(Component.literal(
                                "an EXTRACT-only device delivered something it could not have made"));
                    }
                    // ---- PHASE 3: CRAFT + EXTRACT. Now, and only now, the whole road opens.
                    //
                    // NEGATIVE CONTROL, RUN AND RECORDED: replacing this grant with EXTRACT alone
                    // makes this case fail with
                    //   "waiting: rack holds 0/4, craft state null, network holds 0 cobblestone_stairs"
                    // -- no attempt is ever opened, nothing is crafted and nothing is delivered. So
                    // this case is not a vacuous pass: it genuinely depends on the DEVICE holding
                    // CRAFT, and on a real job really running.
                    run.domain.setPermissions(run.devicePrincipal, java.util.EnumSet.of(
                            appeng.api.networking.security.SecurityPermissions.CRAFT,
                            appeng.api.networking.security.SecurityPermissions.EXTRACT));
                })
                // Drive the bridge on every tick while the world runs, exactly as the server tick
                // does, until the colony's rack physically holds the requested amount.
                .thenWaitUntil(() -> {
                    AutocraftRun run = state.get();
                    BridgeLifecycleService.stepWithCrafting(run.journal, run.craftJournal, run.view,
                            run.storage, run.crafting, run.warehouse, run.cursor);
                    int inRack = countInRack(helper);
                    if (inRack < requested) {
                        throw helper.assertionException(RACK_POS, Component.literal(
                                "waiting: rack holds " + inRack + "/" + requested
                                        + ", craft state " + run.craftJournal.state()
                                        + ", network holds " + countInNetwork(run.grid, output)
                                        + " " + CRAFT_OUTPUT));
                    }
                })
                .thenExecute(() -> {
                    AutocraftRun run = state.get();
                    if (countInRack(helper) != requested) {
                        throw helper.assertionException(RACK_POS, Component.literal(
                                "the rack holds " + countInRack(helper) + " rather than " + requested));
                    }
                    if (run.journal.held() != 0) {
                        throw helper.assertionException(Component.literal(
                                "items were stranded in the escrow: " + run.journal.held()));
                    }
                    // The ingredient really was consumed -- the item was CRAFTED, not conjured.
                    long ingredientLeft = countInNetwork(run.grid, ingredient);
                    if (ingredientLeft >= 512) {
                        throw helper.assertionException(Component.literal(
                                "no ingredient was consumed (" + ingredientLeft + " cobblestone left), "
                                        + "so the delivered item did not come from a real craft"));
                    }
                })
                // A hundred further cycles, with the world still ticking, must not deliver again and
                // must not start a second job.
                .thenExecuteFor(100, () -> {
                    AutocraftRun run = state.get();
                    BridgeLifecycleService.stepWithCrafting(run.journal, run.craftJournal, run.view,
                            run.storage, run.crafting, run.warehouse, run.cursor);
                })
                .thenExecute(() -> {
                    AutocraftRun run = state.get();
                    if (countInRack(helper) != requested) {
                        throw helper.assertionException(RACK_POS, Component.literal(
                                "repeated cycles duplicated the delivery: the rack now holds "
                                        + countInRack(helper)));
                    }
                    if (cpusCraftingExactly(run.grid, output) != 0) {
                        throw helper.assertionException(CPU_POS, Component.literal(
                                "a second crafting job was started after the request was served"));
                    }

                    // A real restart of BOTH journals, rebuilt from their own persisted bytes.
                    var out = net.minecraft.world.level.storage.TagValueOutput.createWithoutContext(
                            net.minecraft.util.ProblemReporter.DISCARDING);
                    run.journal.save(out.child("journal"));
                    run.craftJournal.save(out.child("craft"));
                    var read = net.minecraft.world.level.storage.TagValueInput.create(
                            net.minecraft.util.ProblemReporter.DISCARDING,
                            helper.getLevel().registryAccess(), out.buildResult());
                    var rebornJournal = new BridgeJournal();
                    read.child("journal").ifPresent(rebornJournal::load);
                    var rebornCraft = new CraftJournal();
                    read.child("craft").ifPresent(child -> rebornCraft.load(child, device));

                    for (int i = 0; i < 20; i++) {
                        BridgeLifecycleService.stepWithCrafting(rebornJournal, rebornCraft, run.view,
                                run.storage, run.crafting, run.warehouse,
                                new RequestDiscoveryService.Cursor());
                    }
                    if (countInRack(helper) != requested) {
                        throw helper.assertionException(RACK_POS, Component.literal(
                                "a restart re-delivered: the rack now holds " + countInRack(helper)));
                    }
                    if (cpusCraftingExactly(run.grid, output) != 0) {
                        throw helper.assertionException(CPU_POS, Component.literal(
                                "a restart submitted a duplicate crafting job"));
                    }
                })
                .thenSucceed();
    }

    /** Everything one autocrafting run needs, so the GameTest sequence's stages can share it. */
    private static final class AutocraftRun {
        final appeng.api.networking.IGrid grid;
        final ColonyRequestView view;
        final StoragePort storage;
        final CraftingPort crafting;
        final WarehousePort warehouse;
        final BridgeJournal journal;
        final CraftJournal craftJournal;
        final RequestDiscoveryService.Cursor cursor;
        appeng.me.security.SecurityDomain domain;
        appeng.api.networking.security.PrincipalId devicePrincipal;

        AutocraftRun(appeng.api.networking.IGrid grid, ColonyRequestView view, StoragePort storage,
                CraftingPort crafting, WarehousePort warehouse, BridgeJournal journal,
                CraftJournal craftJournal, RequestDiscoveryService.Cursor cursor) {
            this.grid = grid;
            this.view = view;
            this.storage = storage;
            this.crafting = crafting;
            this.warehouse = warehouse;
            this.journal = journal;
            this.craftJournal = craftJournal;
            this.cursor = cursor;
        }
    }

    /**
     * How many of {@code key} the real ME network holds, as an unfiltered observation.
     * <p>
     * {@code MEStorage.getAvailableStacks} takes no {@code IActionSource} and
     * {@code SecurityAwareMEStorage} forwards it straight to the delegate
     * ({@code SecurityAwareMEStorage.java:74-77}), so this is a pure measuring instrument: it cannot
     * move anything, cannot be denied, and cannot accidentally become the thing under test. It is
     * used only to check conservation totals, never to make a decision -- every decision in these
     * cases goes through {@link GridStoragePort}, which does carry the device's action source.
     */
    private static long countInNetwork(appeng.api.networking.IGrid grid,
            appeng.api.stacks.AEItemKey key) {
        var counter = new appeng.api.stacks.KeyCounter();
        grid.getStorageService().getInventory().getAvailableStacks(counter);
        return counter.get(key);
    }

    /** How many items the Warehouse's registered rack physically holds. */
    private static int countInRack(GameTestHelper helper) {
        var handler = helper.getLevel().getCapability(
                net.neoforged.neoforge.capabilities.Capabilities.Item.BLOCK,
                helper.absolutePos(RACK_POS), null);
        if (handler == null) {
            return 0;
        }
        int total = 0;
        for (int i = 0; i < handler.size(); i++) {
            total += handler.getAmountAsInt(i);
        }
        return total;
    }

    /**
     * The AE side of the end-to-end case: a stock level and an authorization flag, nothing else.
     * <p>
     * {@code permitted == false} is exactly how the bridge observes a denial from a real secured
     * network -- {@code MEStorage.extract} returns 0 for both SIMULATE and MODULATE -- which is the
     * behaviour {@code BridgeSecurityMatrixTest} pins against the real {@code SecurityService}.
     */
    private static final class CountingStorage implements StoragePort {
        long available;
        boolean permitted = true;
        long extractCalls;

        CountingStorage(long available) {
            this.available = available;
        }

        @Override
        public long simulateExtract(appeng.api.stacks.AEItemKey key, long amount) {
            return permitted ? Math.max(0, Math.min(amount, available)) : 0;
        }

        @Override
        public long extract(appeng.api.stacks.AEItemKey key, long amount) {
            extractCalls++;
            if (!permitted) {
                return 0;
            }
            long moved = Math.max(0, Math.min(amount, available));
            available -= moved;
            return moved;
        }

        @Override
        public boolean isCraftable(appeng.api.stacks.AEItemKey key) {
            return false;
        }

        @Override
        public long insert(appeng.api.stacks.AEItemKey key, long amount) {
            available += amount;
            return amount;
        }

        @Override
        public boolean extractPermittedForStatusReport() {
            return permitted;
        }
    }

    // ---------------------------------------------------------------- helpers

    /**
     * A genuine persistence round trip through the block entity's own save/load, as a chunk unload
     * and reload performs it.
     */
    private static BridgeBlockEntity saveAndLoad(GameTestHelper helper, BridgeBlockEntity device) {
        var registries = helper.getLevel().registryAccess();
        CompoundTag tag = device.saveWithFullMetadata(registries);
        BlockState state = helper.getLevel().getBlockState(helper.absolutePos(DEVICE_POS));
        BlockEntity restored = BlockEntity.loadStatic(helper.absolutePos(DEVICE_POS), state, tag, registries);
        if (!(restored instanceof BridgeBlockEntity bridge)) {
            throw helper.assertionException(Component.literal(
                    "the persisted device did not load back as a BridgeBlockEntity"));
        }
        return bridge;
    }
}
