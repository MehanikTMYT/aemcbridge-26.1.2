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
import appeng.api.networking.GridFlags;
import appeng.api.networking.GridHelper;
import appeng.api.networking.IGridNode;
import appeng.api.networking.IGridNodeListener;
import appeng.api.networking.IInWorldGridNodeHost;
import appeng.api.networking.IManagedGridNode;
import appeng.api.networking.crafting.ICraftingLink;
import appeng.api.networking.crafting.ICraftingRequester;
import appeng.api.networking.security.IActionHost;
import appeng.api.networking.security.IDeviceIdentity;
import appeng.api.stacks.AEKey;
import appeng.api.util.AECableType;

import com.google.common.collect.ImmutableSet;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.UUIDUtil;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;

import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/**
 * The bridge device.
 *
 * <h2>Why a BlockEntity and not an AE2 cable-bus Part</h2>
 * Not because ColonyLink chose a Part and we wanted to differ -- because of what the two forms
 * actually cost here. A Part must register itself through AE2's part-model machinery, and in 26.1.2
 * that machinery (<code>appeng.api.parts.PartModels</code>, <code>appeng.items.parts.PartModels</code>,
 * <code>appeng.items.parts.PartModelsHelper</code>, <code>appeng.parts.PartModel</code>) no longer
 * exists; the surviving route runs through internal classes. A standalone BlockEntity needs only
 * {@link IInWorldGridNodeHost} and {@link GridHelper#createManagedNode}, both public API, plus vanilla
 * block-entity persistence. It also gives the device an unambiguous, addressable position, which is
 * what the deterministic Warehouse binding is built on. Smallest surface wins.
 *
 * <h2>Identity</h2>
 * This block entity <em>is</em> its own security principal. It implements {@link IDeviceIdentity} and
 * hands AE2 a UUID that is minted exactly once and then persisted, so a grant made to this device
 * survives restarts, chunk unloads and re-placement. Nothing here ever borrows a player's UUID, and
 * nothing regenerates the id on load.
 */
public class BridgeBlockEntity extends BlockEntity
        implements IInWorldGridNodeHost, IActionHost, IDeviceIdentity, ICraftingRequester {

    /**
     * Bumped only when the persisted layout changes in a way a reader must know about.
     * <p>
     * Version 2 (Round 20) replaces the bare {@code escrow} stack with a {@link BridgeJournal}: the
     * escrow is now associated with a specific request and carries the extraction/delivery
     * accounting. A version-1 world loads without loss -- see {@link BridgeJournal#adoptLegacyEscrow}.
     * <p>
     * Version 3 (Round 23) adds the {@link CraftJournal}: one optional autocrafting attempt plus the
     * {@code ICraftingLink} AE2 requires a requesting machine to persist. Purely additive -- a
     * version-2 world has no {@code craft} child and loads with no attempt, which is the correct
     * meaning of "this device was not crafting anything".
     */
    public static final int DATA_VERSION = 3;

    private static final String TAG_DEVICE_ID = "deviceId";
    private static final String TAG_DATA_VERSION = "dataVersion";
    private static final String TAG_BINDING = "binding";
    /** The Round 19 layout: a bare escrow stack with no request association. Read, never written. */
    private static final String TAG_LEGACY_ESCROW = "escrow";
    private static final String TAG_JOURNAL = "journal";
    private static final String TAG_CRAFT = "craft";
    private static final String TAG_NODE = "node";

    /**
     * Minimal listener. AE2 only needs to be told when node state ought to be written back; every
     * other callback has a sensible default. Written here rather than reusing AE2's internal
     * {@code BlockEntityNodeListener} so the device depends on {@code appeng.api.*} only.
     */
    private static final IGridNodeListener<BridgeBlockEntity> NODE_LISTENER =
            new IGridNodeListener<>() {
                @Override
                public void onSaveChanges(BridgeBlockEntity owner, IGridNode node) {
                    owner.setChanged();
                }
            };

    private final IManagedGridNode mainNode = GridHelper.createManagedNode(this, NODE_LISTENER)
            .setInWorldNode(true)
            .setTagName(TAG_NODE)
            .setIdlePowerUsage(1.0d)
            // REQUIRE_CHANNEL: this is an ordinary channel-consuming device, nothing privileged.
            .setFlags(GridFlags.REQUIRE_CHANNEL)
            // The node -- not the block entity -- is what AE2 looks the requester up on:
            // CraftingService.addNode calls gridNode.getService(ICraftingRequester.class) on every
            // grid join and re-ties whatever getRequestedJobs() returns to the CPU side by craftId.
            // This one line is the entire chunk-reload and restart reattachment mechanism, and it is
            // the same one InterfaceLogic:115 and ExportBusPart:67 use.
            .addService(ICraftingRequester.class, this);

    /**
     * Minted once, then persisted forever. Deliberately not {@code final}: it is assigned on first
     * demand and on load, and never re-assigned afterwards.
     */
    @Nullable
    private UUID deviceId;

    @Nullable
    private BridgeBinding binding;

    /**
     * The escrow and the request bookkeeping that goes with it.
     * <p>
     * The escrow exists because the bridge asks AE2 for {@code EXTRACT} and nothing else. A rollback
     * into the network would need {@code INJECT}, which would mean asking for a permission the device
     * does not need for its actual job just so it can undo its own mistakes. Holding the remainder
     * locally keeps the permission ask honest and still makes item loss structurally impossible.
     * <p>
     * Round 20 adds the half that makes it crash-safe rather than merely loss-free: the escrow is
     * keyed to a specific request and records how much has already been extracted for it, so a retry
     * or a restart can never take the same quantity twice.
     */
    private final BridgeJournal journal = new BridgeJournal();

    /**
     * The autocrafting half. Separate from {@link #journal} on purpose: the escrow record is about
     * items this device physically holds, the craft record is about a job it has asked AE2 to run, and
     * conflating the two would make it possible to reason about one while accidentally changing the
     * other. Crafted output crosses from the second to the first only by a real
     * {@code MEStorage.extract} under this device's own identity.
     */
    private final CraftJournal craftJournal = new CraftJournal();

    /**
     * The bounded-scan position. In memory on purpose -- losing it only re-starts the sweep at
     * citizen zero, and no safety property depends on it (see {@link RequestDiscoveryService.Cursor}).
     */
    private final RequestDiscoveryService.Cursor cursor = new RequestDiscoveryService.Cursor();

    public BridgeBlockEntity(BlockPos pos, BlockState state) {
        super(AeMcBridge.BRIDGE_BLOCK_ENTITY.get(), pos, state);
        // The journal flushes itself through the block entity immediately before it hands items to a
        // destination, so a crash during that hand-off leaves an on-disk record that says "a delivery
        // may have landed" rather than one that says "still holding, retry me". setChanged() marks
        // the chunk unsaved and is what vanilla itself relies on for every other block's inventory;
        // it is the strongest durability a BlockEntity can ask for without forcing a world save.
        journal.setDurability(this::setChanged);
        craftJournal.setDurability(this::setChanged);
    }

    // ---------------------------------------------------------------- ICraftingRequester

    /**
     * The links this device wants AE2 to reconnect to their CPUs.
     * <p>
     * AE2 calls this from {@code CraftingService.addNode}, i.e. on every grid join -- placement, chunk
     * reload, server restart and any grid split/merge. Returning the persisted link here is what makes
     * {@code CraftingLinkNexus} find both halves again by {@code craftId}, and it is the reason the
     * bridge needs no CPU scanning, no reflection and no internal access to survive a restart.
     */
    @Override
    public ImmutableSet<ICraftingLink> getRequestedJobs() {
        return craftJournal.requestedJobs();
    }

    /**
     * AE2 offers this device the finished output of its own crafting job. <b>The bridge refuses it,
     * always, and that refusal is load-bearing.</b>
     *
     * <h2>Why returning 0 is the correct implementation and not a stub</h2>
     * {@code CraftingCpuLogic.insert} routes a job's final output to the requester first and then
     * "ignores any remainder"; the remainder is not destroyed, it is simply not consumed here, so
     * {@code CraftingService.insertIntoCpus} returns 0, the {@code CraftingServiceStorage} mount
     * reports that it took nothing, and AE2's storage service falls through to the real cells. The
     * crafted item therefore lands in <em>ordinary AE network storage</em>.
     * <p>
     * That is exactly where the bridge wants it. Accepting items here would make the crafting CPU a
     * second delivery path into the colony -- an arrow from a CPU straight to a Warehouse, bypassing
     * the {@code EXTRACT} permission, bypassing the escrow, and bypassing the whole Round-22
     * exactly-once protocol. Instead, crafted output stays AE-network-owned until this device performs
     * a real {@code MEStorage.extract(..., IActionSource.ofMachine(this))}, at which point it becomes
     * escrow and travels the one proven road like any other item.
     * <p>
     * Refusing is also a supported thing for a requester to do: vanilla's own
     * {@code ExportBusPart.insertCraftedItems} returns 0 whenever its grid is inactive.
     */
    @Override
    public long insertCraftedItems(ICraftingLink link, AEKey what, long amount, Actionable mode) {
        return 0;
    }

    /**
     * AE2's notification that a link has completed or been cancelled.
     * <p>
     * This is how the bridge learns about outcomes it did not cause -- most importantly, a
     * {@code CraftingLinkNexus} that stayed half-linked past its {@code tickOfDeath} and cancelled
     * itself, which is AE2's own reconciliation for a job whose requester never came back.
     */
    @Override
    public void jobStateChange(ICraftingLink link) {
        craftJournal.onJobStateChange(link);
        setChanged();
    }

    // ---------------------------------------------------------------- device identity

    @Override
    public UUID getDeviceId() {
        if (deviceId == null) {
            deviceId = UUID.randomUUID();
            setChanged();
        }
        return deviceId;
    }

    /** @return the persisted id without minting one, for tests and diagnostics. */
    @Nullable
    public UUID peekDeviceId() {
        return deviceId;
    }

    // ---------------------------------------------------------------- AE2 wiring

    public IManagedGridNode getMainNode() {
        return mainNode;
    }

    @Override
    @Nullable
    public IGridNode getGridNode(Direction dir) {
        return mainNode.getNode();
    }

    @Override
    public AECableType getCableConnectionType(Direction dir) {
        return AECableType.SMART;
    }

    @Override
    @Nullable
    public IGridNode getActionableNode() {
        return mainNode.getNode();
    }

    // ---------------------------------------------------------------- binding

    @Nullable
    public BridgeBinding getBinding() {
        return binding;
    }

    public void setBinding(@Nullable BridgeBinding binding) {
        this.binding = binding;
        setChanged();
    }

    // ---------------------------------------------------------------- escrow / journal

    /** @return the device's persisted request record. Never null; may be idle. */
    public BridgeJournal getJournal() {
        return journal;
    }

    /** @return the device's persisted autocrafting record. Never null; may be idle. */
    public CraftJournal getCraftJournal() {
        return craftJournal;
    }

    public RequestDiscoveryService.Cursor getCursor() {
        return cursor;
    }

    /** @return the items this device is physically holding, as a real stack. */
    public ItemStack getEscrow() {
        return journal.heldStack();
    }

    public boolean isEscrowEmpty() {
        return journal.held() == 0;
    }

    /** Empties the escrow and returns what it held. */
    public ItemStack takeEscrow() {
        ItemStack held = journal.takeHeld();
        if (!held.isEmpty()) {
            setChanged();
        }
        return held;
    }

    // ---------------------------------------------------------------- server tick

    /**
     * One bounded lifecycle step, at most once every
     * {@link RequestDiscoveryService#DEFAULT_SCAN_INTERVAL_TICKS} ticks.
     * <p>
     * The interval gate is checked before anything else, so on 39 ticks out of 40 this method does
     * nothing but compare two longs. Nothing here enumerates colonies, buildings or chunks.
     */
    public void serverTick() {
        if (level == null || level.isClientSide() || !(level instanceof ServerLevel serverLevel)) {
            return;
        }
        if (binding == null) {
            return;
        }
        long gameTime = serverLevel.getGameTime();
        // A device that is holding items checks in on every cycle so a stuck delivery is retried;
        // an idle device is gated by the same interval. Both are the same interval today -- the
        // distinction exists so that changing one later cannot silently change the other.
        if (!cursor.isDue(gameTime, RequestDiscoveryService.DEFAULT_SCAN_INTERVAL_TICKS)) {
            return;
        }
        cursor.markScanned(gameTime);

        BridgeLifecycleService.CombinedOutcome outcome = BridgeSupplyService.stepOnce(this, serverLevel);
        if (outcome == null) {
            return;
        }
        BridgeLifecycleService.StepOutcome delivery = outcome.delivery();
        boolean deliveryChanged = delivery.movedItems()
                || delivery.status() == SupplyStatus.RECONCILED
                || delivery.status() == SupplyStatus.ESCROW_ORPHANED;
        // A craft attempt that changed state is persisted too. It is a commitment record, and a
        // commitment that only exists in memory is exactly what Round 22 proved is not a commitment.
        boolean craftChanged = outcome.craft().state() != null
                || outcome.craft().submittedNow();
        if (deliveryChanged || craftChanged) {
            setChanged();
        }
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onLoad() {
        super.onLoad();
        if (level != null && !level.isClientSide()) {
            // Touch the id so a freshly placed device is persisted with one immediately, rather than
            // only when it is first used. An identity that appears late is an identity that can be
            // granted permissions against and then silently change.
            // Round 31: adopt the AE2 device registry through the public addon contract.
            //
            // Since AE2 made the registry the sole authority for in-world devices, a machine it has never registered
            // has no principal at all - grants written against this bridge's stored id would simply stop applying. The
            // stored id is handed over as a migration claim, so an existing world keeps working: the registry confirms
            // it when it is still free and issues a new one when it is not, and whatever comes back is what this
            // device actually is from then on.
            //
            // Note what is *not* passed: the physical key. AE2 derives that from where this block entity really is,
            // which is exactly what stops any addon - including this one - from presenting another machine's location.
            var authenticated = appeng.api.networking.security.DeviceRegistration.register(this, getDeviceId());
            if (authenticated != null && !authenticated.equals(deviceId)) {
                deviceId = authenticated;
                setChanged();
            }
            mainNode.create(level, getBlockPos());
        }
    }

    @Override
    public void setRemoved() {
        super.setRemoved();
        mainNode.destroy();
    }

    /**
     * Drops the escrow while this block entity is still reachable.
     *
     * <h2>Why here and not in the block's removal callback</h2>
     * {@code LevelChunk.setBlockState} calls {@code removeBlockEntity(pos)} <em>before</em> it calls
     * {@code BlockState.affectNeighborsAfterRemoval(...)}. A block-side removal hook therefore sees
     * {@code level.getBlockEntity(pos) == null} and can never reach the escrow -- items held by a
     * device would be silently destroyed when it was broken. Round 20's physical GameTest
     * ({@code aemcbridge:breaking_the_device_drops_its_escrow}) found exactly that.
     * <p>
     * {@code preRemoveSideEffects} is the callback vanilla invokes while the block entity is still
     * registered, which is why containers use it to spill their contents, and it is the only correct
     * place for this.
     */
    @Override
    public void preRemoveSideEffects(BlockPos pos, BlockState state) {
        super.preRemoveSideEffects(pos, state);
        if (level == null || level.isClientSide() || isEscrowEmpty()) {
            return;
        }
        net.minecraft.world.level.block.Block.popResource(level, pos, takeEscrow());
    }

    @Override
    public void onChunkUnloaded() {
        super.onChunkUnloaded();
        mainNode.destroy();
    }

    // ---------------------------------------------------------------- persistence

    @Override
    protected void saveAdditional(ValueOutput output) {
        super.saveAdditional(output);
        output.putInt(TAG_DATA_VERSION, DATA_VERSION);
        if (deviceId != null) {
            output.store(TAG_DEVICE_ID, UUIDUtil.CODEC, deviceId);
        }
        if (binding != null) {
            binding.save(output.child(TAG_BINDING));
        }
        journal.save(output.child(TAG_JOURNAL));
        craftJournal.save(output.child(TAG_CRAFT));
        mainNode.serialize(output);
    }

    @Override
    protected void loadAdditional(ValueInput input) {
        super.loadAdditional(input);
        deviceId = input.read(TAG_DEVICE_ID, UUIDUtil.CODEC).orElse(null);
        binding = input.child(TAG_BINDING).map(BridgeBinding::load).orElse(null);
        input.child(TAG_JOURNAL).ifPresent(journal::load);
        // Rebuilds the craft attempt and, through AE2's public StorageHelper.loadCraftingLink, the
        // requester-side ICraftingLink. A version-2 world has no such child and simply loads with no
        // attempt, which is the correct reading of "this device was not crafting anything".
        input.child(TAG_CRAFT).ifPresent(craft -> craftJournal.load(craft, this));
        // Version-1 migration: a bare escrow stack with no request association. It is adopted as an
        // orphaned record, which keeps every item and refuses to credit them to any request. The
        // bridge genuinely does not know which request they were for, and guessing would be worse
        // than saying so.
        input.read(TAG_LEGACY_ESCROW, ItemStack.CODEC).ifPresent(journal::adoptLegacyEscrow);
        mainNode.deserialize(input);
    }
}
