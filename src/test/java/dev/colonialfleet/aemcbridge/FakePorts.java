package dev.colonialfleet.aemcbridge;

import appeng.api.stacks.AEItemKey;

import net.minecraft.world.item.ItemStack;

/**
 * In-memory stand-ins for the two ports, used by the transaction-ordering tests.
 * <p>
 * These fake the <em>world</em> (how much is stored, how much the destination will take), never a
 * security decision. The security decision is exercised for real in
 * {@code appeng.me.security.BridgeSecurityMatrixTest}; here a denial is represented the way the
 * bridge actually observes one -- as a zero.
 */
final class FakePorts {

    private FakePorts() {
    }

    static final class Storage implements StoragePort {
        long available;
        boolean craftable;
        boolean permitted = true;
        /** When set, the real extract yields this instead of the simulated figure. */
        Long modulateOverride;
        long insertCapacity = Long.MAX_VALUE;

        long simulateCalls;
        long extractCalls;
        long extractedTotal;
        long insertCalls;
        long insertedTotal;
        AEItemKey lastInsertedKey;

        Storage(long available) {
            this.available = available;
        }

        @Override
        public long simulateExtract(AEItemKey key, long amount) {
            simulateCalls++;
            if (!permitted) {
                return 0;
            }
            return Math.max(0, Math.min(amount, available));
        }

        @Override
        public long extract(AEItemKey key, long amount) {
            extractCalls++;
            if (!permitted) {
                return 0;
            }
            long moved = modulateOverride != null
                    ? Math.max(0, Math.min(modulateOverride, Math.min(amount, available)))
                    : Math.max(0, Math.min(amount, available));
            available -= moved;
            extractedTotal += moved;
            return moved;
        }

        @Override
        public boolean isCraftable(AEItemKey key) {
            return craftable;
        }

        @Override
        public long insert(AEItemKey key, long amount) {
            insertCalls++;
            long accepted = Math.min(amount, insertCapacity);
            if (accepted > 0) {
                lastInsertedKey = key;
            }
            insertCapacity -= accepted;
            available += accepted;
            insertedTotal += accepted;
            return accepted;
        }

        @Override
        public boolean extractPermittedForStatusReport() {
            return permitted;
        }
    }

    static final class Warehouse implements WarehousePort {
        long capacity;
        /** When set, the real insert accepts this many regardless of what the simulation promised. */
        Long realInsertOverride;

        long simulateCalls;
        long insertCalls;
        long insertedTotal;

        Warehouse(long capacity) {
            this.capacity = capacity;
        }

        @Override
        public long simulateInsert(ItemStack prototype, long amount) {
            simulateCalls++;
            return Math.max(0, Math.min(amount, capacity));
        }

        @Override
        public long insert(ItemStack prototype, long amount) {
            insertCalls++;
            long accepted = realInsertOverride != null
                    ? Math.max(0, Math.min(realInsertOverride, amount))
                    : Math.max(0, Math.min(amount, capacity));
            capacity -= accepted;
            insertedTotal += accepted;
            return accepted;
        }
    }
}
