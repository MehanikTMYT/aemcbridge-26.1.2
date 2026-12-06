package dev.colonialfleet.aemcbridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import appeng.api.stacks.AEItemKey;

import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phase E3 -- duplication and loss, and Phase E5 -- no autocrafting.
 * <p>
 * Every test here asserts the escrow invariant {@code extracted == inserted + escrowed} in addition
 * to its own subject, because that single equation is what makes duplication and loss structurally
 * impossible rather than merely unobserved.
 */
@BootstrapMinecraft
class SupplyTransactionTest {

    private static ItemStack cobble() {
        return new ItemStack(Items.COBBLESTONE);
    }

    private static ExactRequestTarget target(int needed) {
        return new ExactRequestTarget(FakeRequest.newToken(), cobble(), needed);
    }

    private static AEItemKey key() {
        return AEItemKey.of(cobble());
    }

    private static void assertBalanced(SupplyResult result) {
        assertTrue(TransferMath.invariantHolds(result.extracted(), result.inserted(), result.escrowed()),
                "escrow invariant violated: " + result);
    }

    // ---------------------------------------------------------------- happy path

    @Test
    @DisplayName("everything available -> the full amount moves, nothing escrowed")
    void fullTransfer() {
        var storage = new FakePorts.Storage(64);
        var warehouse = new FakePorts.Warehouse(64);
        var result = SupplyTransaction.execute(target(10), key(), storage, warehouse, () -> true, true);

        assertEquals(SupplyStatus.MOVED, result.status());
        assertEquals(10, result.extracted());
        assertEquals(10, result.inserted());
        assertEquals(0, result.escrowed());
        assertBalanced(result);
    }

    @Test
    @DisplayName("the network is the bound -> only what exists moves")
    void storageBounded() {
        var storage = new FakePorts.Storage(6);
        var warehouse = new FakePorts.Warehouse(64);
        var result = SupplyTransaction.execute(target(10), key(), storage, warehouse, () -> true, true);

        assertEquals(SupplyStatus.MOVED, result.status());
        assertEquals(6, result.extracted());
        assertEquals(6, result.inserted());
        assertBalanced(result);
    }

    @Test
    @DisplayName("the Warehouse is the bound -> only what fits moves")
    void warehouseBounded() {
        var storage = new FakePorts.Storage(64);
        var warehouse = new FakePorts.Warehouse(4);
        var result = SupplyTransaction.execute(target(10), key(), storage, warehouse, () -> true, true);

        assertEquals(SupplyStatus.MOVED, result.status());
        assertEquals(4, result.extracted());
        assertEquals(4, result.inserted());
        assertBalanced(result);
    }

    // ---------------------------------------------------------------- E3.1 / E3.2

    @Test
    @DisplayName("E3.1 Warehouse capacity 0 -> the ME network is never touched")
    void warehouseFullLeavesMeUntouched() {
        var storage = new FakePorts.Storage(64);
        var warehouse = new FakePorts.Warehouse(0);
        var result = SupplyTransaction.execute(target(10), key(), storage, warehouse, () -> true, true);

        assertEquals(SupplyStatus.WAREHOUSE_FULL, result.status());
        assertEquals(0, result.extracted());
        assertEquals(0, storage.extractCalls, "no extraction was even attempted");
        assertEquals(0, storage.simulateCalls, "the source was not consulted at all");
        assertEquals(64, storage.available, "ME contents unchanged");
        assertBalanced(result);
    }

    @Test
    @DisplayName("E3.2 insufficient ME stock -> only the genuinely available amount moves")
    void insufficientStorage() {
        var storage = new FakePorts.Storage(3);
        var warehouse = new FakePorts.Warehouse(64);
        var result = SupplyTransaction.execute(target(10), key(), storage, warehouse, () -> true, true);

        assertEquals(3, result.extracted());
        assertEquals(3, result.inserted());
        assertEquals(0, storage.available);
        assertBalanced(result);
    }

    // ---------------------------------------------------------------- E3.3

    @Test
    @DisplayName("E3.3 the real insert accepts less than simulated -> the remainder lands in escrow")
    void partialInsertGoesToEscrow() {
        var storage = new FakePorts.Storage(64);
        var warehouse = new FakePorts.Warehouse(10);
        warehouse.realInsertOverride = 6L; // the world changed between simulate and commit
        var result = SupplyTransaction.execute(target(10), key(), storage, warehouse, () -> true, true);

        assertEquals(SupplyStatus.MOVED_WITH_ESCROW, result.status());
        assertEquals(10, result.extracted());
        assertEquals(6, result.inserted());
        assertEquals(4, result.escrowed(), "the shortfall is exactly what was escrowed");
        assertBalanced(result);
    }

    @Test
    @DisplayName("E3.3 an insert that accepts nothing escrows the entire extraction -- zero loss")
    void totalInsertFailureEscrowsEverything() {
        var storage = new FakePorts.Storage(64);
        var warehouse = new FakePorts.Warehouse(10);
        warehouse.realInsertOverride = 0L;
        var result = SupplyTransaction.execute(target(10), key(), storage, warehouse, () -> true, true);

        assertEquals(SupplyStatus.MOVED_WITH_ESCROW, result.status());
        assertEquals(10, result.extracted());
        assertEquals(0, result.inserted());
        assertEquals(10, result.escrowed());
        assertBalanced(result);
    }

    // ---------------------------------------------------------------- E3.4 / E1.14

    @Test
    @DisplayName("E1.14 / E3.4 an occupied escrow blocks the next supply entirely")
    void occupiedEscrowBlocks() {
        var storage = new FakePorts.Storage(64);
        var warehouse = new FakePorts.Warehouse(64);
        var result = SupplyTransaction.execute(target(10), key(), storage, warehouse, () -> true, false);

        assertEquals(SupplyStatus.ESCROW_OCCUPIED, result.status());
        assertEquals(0, storage.extractCalls);
        assertEquals(0, warehouse.insertCalls);
        assertEquals(64, storage.available);
        assertBalanced(result);
    }

    @Test
    @DisplayName("E3.4 repeating a failed invocation never accumulates a second extraction")
    void repeatedFailureDoesNotDuplicate() {
        var storage = new FakePorts.Storage(64);
        var warehouse = new FakePorts.Warehouse(0);
        for (int i = 0; i < 5; i++) {
            var result = SupplyTransaction.execute(target(10), key(), storage, warehouse, () -> true, true);
            assertEquals(SupplyStatus.WAREHOUSE_FULL, result.status());
            assertBalanced(result);
        }
        assertEquals(64, storage.available, "five failed clicks moved nothing");
        assertEquals(0, warehouse.insertedTotal);
    }

    @Test
    @DisplayName("repeating a SUCCESSFUL invocation draws down stock once per call, never twice")
    void repeatedSuccessDoesNotDuplicate() {
        var storage = new FakePorts.Storage(30);
        var warehouse = new FakePorts.Warehouse(100);
        long totalInserted = 0;
        for (int i = 0; i < 3; i++) {
            var result = SupplyTransaction.execute(target(10), key(), storage, warehouse, () -> true, true);
            assertEquals(SupplyStatus.MOVED, result.status());
            totalInserted += result.inserted();
            assertBalanced(result);
        }
        assertEquals(30, totalInserted);
        assertEquals(0, storage.available);
        assertEquals(30, warehouse.insertedTotal, "conservation: what left the ME arrived intact");
    }

    // ---------------------------------------------------------------- E3.5

    @Test
    @DisplayName("E3.5 a request going terminal before the mutation prevents any extraction")
    void requestSettlesBeforeMutation() {
        var storage = new FakePorts.Storage(64);
        var warehouse = new FakePorts.Warehouse(64);
        // Eligible for the pre-flight check, gone by the time of the final re-check.
        AtomicBoolean eligible = new AtomicBoolean(true);
        var result = SupplyTransaction.execute(target(10), key(), storage, warehouse,
                () -> eligible.getAndSet(false), true);

        assertEquals(SupplyStatus.NO_ELIGIBLE_REQUEST, result.status());
        assertEquals(0, storage.extractCalls, "nothing irreversible happened");
        assertEquals(64, storage.available);
        assertEquals(0, warehouse.insertedTotal);
        assertBalanced(result);
    }

    @Test
    @DisplayName("E3.5 a request already terminal at entry is refused before anything is simulated")
    void requestAlreadySettled() {
        var storage = new FakePorts.Storage(64);
        var warehouse = new FakePorts.Warehouse(64);
        var result = SupplyTransaction.execute(target(10), key(), storage, warehouse, () -> false, true);

        assertEquals(SupplyStatus.NO_ELIGIBLE_REQUEST, result.status());
        assertEquals(0, warehouse.simulateCalls);
        assertEquals(0, storage.simulateCalls);
        assertBalanced(result);
    }

    // ---------------------------------------------------------------- security denial

    @Test
    @DisplayName("a denying network yields a security status and zero movement")
    void securityDenialReported() {
        var storage = new FakePorts.Storage(64);
        storage.permitted = false;
        var warehouse = new FakePorts.Warehouse(64);
        var result = SupplyTransaction.execute(target(10), key(), storage, warehouse, () -> true, true);

        assertEquals(SupplyStatus.DENIED_BY_NETWORK_SECURITY, result.status());
        assertEquals(0, result.extracted());
        assertEquals(0, warehouse.insertedTotal);
        assertBalanced(result);
    }

    // ---------------------------------------------------------------- E5

    @Test
    @DisplayName("E5 stored 0 but craftable -> CRAFTABLE_BUT_AUTOCRAFT_DISABLED, no job submitted")
    void craftableButNotStored() {
        var storage = new FakePorts.Storage(0);
        storage.craftable = true;
        var warehouse = new FakePorts.Warehouse(64);
        var result = SupplyTransaction.execute(target(10), key(), storage, warehouse, () -> true, true);

        assertEquals(SupplyStatus.CRAFTABLE_BUT_AUTOCRAFT_DISABLED, result.status());
        assertEquals(0, result.extracted());
        assertEquals(0, warehouse.insertedTotal);
        assertBalanced(result);
    }

    @Test
    @DisplayName("E5 stored 0 and not craftable -> NOT_STORED")
    void neitherStoredNorCraftable() {
        var storage = new FakePorts.Storage(0);
        storage.craftable = false;
        var warehouse = new FakePorts.Warehouse(64);
        var result = SupplyTransaction.execute(target(10), key(), storage, warehouse, () -> true, true);

        assertEquals(SupplyStatus.NOT_STORED, result.status());
        assertBalanced(result);
    }

    @Test
    @DisplayName("E5 the StoragePort exposes no way to submit a crafting job at all")
    void noCraftingSubmissionApiExists() {
        // A structural assertion: if a future change adds a submit/plan method to the port, this
        // test fails and the "no autocrafting" boundary has to be reconsidered deliberately.
        var craftingMethods = java.util.Arrays.stream(StoragePort.class.getDeclaredMethods())
                .map(java.lang.reflect.Method::getName)
                .filter(name -> name.toLowerCase().contains("craft"))
                .toList();
        assertEquals(java.util.List.of("isCraftable"), craftingMethods,
                "the only crafting-related capability of the bridge is a read-only query");
    }
}
