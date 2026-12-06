/*
 * AE2 MineColonies Bridge
 * Copyright (c) 2026 Colonial & AE Fleet
 *
 * This library is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Lesser General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 *
 * Clean-room implementation. The ordering below was derived from the AE2 and NeoForge simulation
 * contracts directly; no GPL project's transfer routine was consulted as a template.
 */
package dev.colonialfleet.aemcbridge;

import appeng.api.stacks.AEItemKey;

import net.minecraft.world.item.ItemStack;

import java.util.function.BooleanSupplier;

/**
 * The one bounded transaction the bridge is allowed to perform.
 * <p>
 * This class has no Minecraft world, no block entity, no colony and no grid: it is handed two ports
 * and a target, and it is the only place where the extract/insert ordering lives. That makes the
 * ordering itself directly testable, which is the point -- duplication and loss are ordering bugs.
 *
 * <h2>Ordering</h2>
 * <pre>
 *   resolve  -> validate  -> simulate warehouse insert -> simulate ME extract
 *            -> compute bounded amount -> re-validate  -> MODULATE extract (device identity)
 *            -> real warehouse insert  -> escrow the remainder
 * </pre>
 * Simulation narrows the amount; it is explicitly <em>not</em> trusted as a guarantee. The real
 * insert is allowed to accept less than the simulation promised, and the escrow -- not a rollback --
 * is what makes that safe. That matters because a rollback would need AE2 {@code INJECT}, and this
 * device deliberately asks for nothing but {@code EXTRACT}.
 */
public final class SupplyTransaction {

    private SupplyTransaction() {
    }

    /**
     * @param target        the exact request target.
     * @param key           the AE2 canonical key for {@code target.exactStack()}.
     * @param storage       the network storage view.
     * @param warehouse     the bound Warehouse view.
     * @param stillEligible re-evaluated immediately before the irreversible extraction; returning
     *                      {@code false} aborts with nothing moved. This closes the window in which a
     *                      request is cancelled or completed between the scan and the mutation.
     * @param escrowEmpty   whether the device's escrow is currently empty. A non-empty escrow blocks
     *                      all new supply, so a failure can never be papered over by a later one.
     */
    public static SupplyResult execute(ExactRequestTarget target,
            AEItemKey key,
            StoragePort storage,
            WarehousePort warehouse,
            BooleanSupplier stillEligible,
            boolean escrowEmpty) {

        if (!escrowEmpty) {
            return SupplyResult.noop(SupplyStatus.ESCROW_OCCUPIED, target.exactStack());
        }
        if (key == null) {
            return SupplyResult.noop(SupplyStatus.UNSUPPORTED_NON_EXACT_REQUEST, target.exactStack());
        }
        if (!stillEligible.getAsBoolean()) {
            return SupplyResult.noop(SupplyStatus.NO_ELIGIBLE_REQUEST, target.exactStack());
        }

        final long stillNeeded = target.stillNeeded();
        final ItemStack prototype = target.exactStack();

        // 1. What will the destination take? Ask before touching the source.
        long warehouseSpace = warehouse.simulateInsert(prototype, stillNeeded);
        if (warehouseSpace <= 0) {
            return SupplyResult.noop(SupplyStatus.WAREHOUSE_FULL, prototype);
        }

        // 2. What will the network give up? A secured network that has not granted this device
        //    EXTRACT answers 0 here -- we do not ask it why, and we do not ask it a second time.
        long storedAvailable = storage.simulateExtract(key, warehouseSpace);
        if (storedAvailable <= 0) {
            return SupplyResult.noop(classifyEmptySource(storage, key), prototype);
        }

        // 3. The bounded amount.
        long amount = TransferMath.safeTransferAmount(stillNeeded, storedAvailable, warehouseSpace);
        if (amount <= 0) {
            return SupplyResult.noop(SupplyStatus.NOT_STORED, prototype);
        }

        // 4. Last look before the irreversible step.
        if (!stillEligible.getAsBoolean()) {
            return SupplyResult.noop(SupplyStatus.NO_ELIGIBLE_REQUEST, prototype);
        }

        // 5. The single irreversible operation, carrying the device's own identity. If the network
        //    denies it, this returns 0 and nothing else in this method has moved anything.
        long extracted = storage.extract(key, amount);
        if (extracted <= 0) {
            return SupplyResult.noop(SupplyStatus.DENIED_BY_NETWORK_SECURITY, prototype);
        }

        // 6. Hand the physical items to the Warehouse. From here on, every item is accounted for.
        long inserted = warehouse.insert(prototype, extracted);
        if (inserted > extracted) {
            // A destination that claims more than it was offered is broken; treat everything as
            // delivered rather than inventing items, and let the invariant check in SupplyResult
            // catch any arithmetic we got wrong.
            inserted = extracted;
        }
        long escrowed = TransferMath.escrowRemainder(extracted, inserted);

        SupplyStatus status = escrowed > 0 ? SupplyStatus.MOVED_WITH_ESCROW : SupplyStatus.MOVED;
        return new SupplyResult(status, prototype, extracted, inserted, escrowed);
    }

    /**
     * Explains a zero-yield source. Purely a message: control flow has already stopped by the time
     * this runs, and every branch here returns a "nothing moved" status.
     * <p>
     * The security probe comes first because a secured network refuses simulation exactly as it
     * refuses modulation, so without it a denial would be indistinguishable from an empty network and
     * would be misreported as {@link SupplyStatus#NOT_STORED}.
     */
    private static SupplyStatus classifyEmptySource(StoragePort storage, AEItemKey key) {
        if (!storage.extractPermittedForStatusReport()) {
            return SupplyStatus.DENIED_BY_NETWORK_SECURITY;
        }
        return storage.isCraftable(key)
                ? SupplyStatus.CRAFTABLE_BUT_AUTOCRAFT_DISABLED
                : SupplyStatus.NOT_STORED;
    }
}
