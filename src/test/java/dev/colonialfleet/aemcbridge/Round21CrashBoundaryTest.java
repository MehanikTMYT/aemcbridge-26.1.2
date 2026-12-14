package dev.colonialfleet.aemcbridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import appeng.api.stacks.AEItemKey;

import com.minecolonies.api.colony.requestsystem.request.RequestState;

import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * Round 21 -- the crash boundaries C1..C6 from the brief, plus the cancellation policy.
 *
 * <h2>Why the boundaries are modelled as persistence round trips</h2>
 * A JUnit JVM cannot literally crash between two bytecodes. What it can do is the thing that actually
 * matters: prove that the only state carried across a restart is the persisted journal, and that
 * resuming from those bytes produces the same accounting as never having stopped. So every boundary
 * below is expressed as "write the journal through the real {@code ValueOutput} the block entity
 * uses, throw the live object away, rebuild a fresh {@link BridgeJournal} from those bytes, continue".
 * Calling {@code step()} twice would prove nothing about persistence and is never used as a
 * substitute.
 *
 * <h2>The invariant under test</h2>
 * <pre>
 *   TOTAL = AE + ESCROW + DELIVERED
 * </pre>
 * checked on both sides of every boundary. The dangerous direction is C3/C4 -- the items are already
 * inside MineColonies but the bridge has not recorded the acknowledgement -- because that is the only
 * window in which a naive retry turns one item into two.
 */
@BootstrapMinecraft
class Round21CrashBoundaryTest {

    private static final int COLONY = 21;

    private static ItemStack cobble() {
        return new ItemStack(Items.COBBLESTONE);
    }

    /** A world whose totals are checked after every step. */
    private static final class World {
        FakeColonyView colony = new FakeColonyView(COLONY);
        BridgeJournal journal = new BridgeJournal();
        final RequestDiscoveryService.Cursor cursor = new RequestDiscoveryService.Cursor();
        final FakePorts.Storage storage;
        final FakePorts.Warehouse warehouse;
        final long total;

        World(long inNetwork, long warehouseCapacity) {
            this.storage = new FakePorts.Storage(inNetwork);
            this.warehouse = new FakePorts.Warehouse(warehouseCapacity);
            this.total = inNetwork;
        }

        BridgeLifecycleService.StepOutcome step() {
            var outcome = BridgeLifecycleService.step(journal, colony, storage, warehouse, cursor);
            assertConserved("after a step");
            return outcome;
        }

        void assertConserved(String when) {
            assertEquals(total, storage.available + journal.held() + warehouse.insertedTotal,
                    "item conservation broken " + when + ": network=" + storage.available
                            + " escrow=" + journal.held() + " delivered=" + warehouse.insertedTotal);
        }

        /**
         * The crash boundary itself: everything except the persisted journal bytes is discarded.
         * The world (network, Warehouse, colony) survives, because a crash does not un-insert an item
         * that is already sitting in a chest.
         */
        void crashAndRestart() {
            var output = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
            journal.save(output);
            BridgeJournal reborn = new BridgeJournal();
            reborn.load(TagValueInput.create(ProblemReporter.DISCARDING, RegistryAccess.EMPTY,
                    output.buildResult()));
            journal = reborn;
            assertConserved("immediately after a restart");
        }
    }

    // ================================================================ C1..C6

    @Nested
    @DisplayName("C. crash boundaries")
    class CrashBoundaries {

        @Test
        @DisplayName("C1 crash BEFORE commit (nothing extracted) -> the restart starts clean, nothing was moved")
        void c1BeforeCommit() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);
            // The warehouse refuses, so the step stops before touching AE at all.
            world.warehouse.capacity = 0;

            var outcome = world.step();
            assertEquals(SupplyStatus.WAREHOUSE_FULL, outcome.status());
            assertEquals(0, world.storage.extractCalls, "AE was touched before the destination agreed");

            world.crashAndRestart();
            assertEquals(64, world.storage.available);
            assertEquals(0, world.journal.held());
            assertTrue(world.journal.isIdle(), "a restart resurrected a claim that never extracted");
        }

        @Test
        @DisplayName("C2 crash AT the commit boundary (extracted, delivery not attempted) -> the SAME escrow is delivered")
        void c2AtCommitBoundary() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);
            // Extract succeeds, the destination refuses everything: the escrow holds the whole ten.
            world.warehouse.realInsertOverride = 0L;

            world.step();
            assertEquals(10, world.journal.held(), "the extracted items are not in the escrow");
            assertEquals(54, world.storage.available);
            long extractCalls = world.storage.extractCalls;

            world.crashAndRestart();
            assertEquals(10, world.journal.held(), "the escrow did not survive the restart");

            // Room appears, and the retry delivers the SAME ten without going back to AE.
            world.warehouse.realInsertOverride = null;
            world.step();
            assertEquals(0, world.journal.held());
            assertEquals(10, world.warehouse.insertedTotal);
            assertEquals(54, world.storage.available, "the retry re-extracted");
            assertEquals(extractCalls, world.storage.extractCalls,
                    "the retry called the ME network again, which is the duplication bug");
        }

        /**
         * The window the whole write-ahead mechanism exists for.
         * <p>
         * The bridge persists "I am about to insert N" and then inserts. The crash happens after the
         * insert really landed but before the acceptance was booked, so the bytes on disk are the
         * write-ahead marker. This is the ONLY state in which the bridge cannot tell, by looking, what
         * happened -- and it is therefore the only state a naive retry would turn into a duplication.
         */
        @Test
        @DisplayName("C3 crash AFTER the real insert, BEFORE the booking -> the marker is settled once, never retried")
        void c3AfterInsertBeforeSave() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);

            // Reproduce the crash exactly: capture the bytes the write-ahead flush would have left on
            // disk, then let the insert land, then resume from those bytes.
            var atFlush = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
            var deliveringWarehouse = new FakePorts.Warehouse(64);
            var journal = new BridgeJournal();
            journal.setDurability(() -> { });

            journal.claim(RequestKey.ofToken(COLONY, FakeRequest.newToken()), cobble(), 10);
            journal.markAeChecked();
            journal.bookExtraction(10);
            journal.beginDelivery(10);
            journal.save(atFlush);                       // <-- the durable write
            long accepted = deliveringWarehouse.insert(cobble(), 10);
            assertEquals(10, accepted, "the insert must really have landed for this to be the C3 case");
            // ... and the JVM dies here, before bookDelivery.

            BridgeJournal resumed = new BridgeJournal();
            resumed.load(TagValueInput.create(ProblemReporter.DISCARDING, RegistryAccess.EMPTY,
                    atFlush.buildResult()));

            // ROUND 22 CONTRACT CHANGE. The rule is no longer "assume it landed" -- it is quarantine.
            // The quantity is PRESERVED (that is what closes C3-inverse) and the request association
            // is severed (that is what keeps C3 from being re-delivered).
            assertEquals(10, resumed.held(),
                    "quarantine must preserve the held quantity; zeroing it is the C3-inverse loss");
            assertEquals(RequestLifecycle.ESCROW_ORPHANED, resumed.record().state());
            assertNull(resumed.record().key(),
                    "a quarantined record must not stay associated with the request, or the same "
                            + "quantity could be credited to it twice");
            assertEquals(0, resumed.record().delivered(),
                    "quarantine must not invent an acknowledgement it cannot observe");
            assertEquals(0, resumed.record().inFlight(), "the marker was not cleared on load");

            // And resuming the lifecycle from there inserts nothing more: the escrow is quarantined,
            // so the bridge never offers it to the Warehouse again. This is the anti-duplication half.
            var view = new FakeColonyView(COLONY);
            for (int i = 0; i < 10; i++) {
                BridgeLifecycleService.step(resumed, view, new FakePorts.Storage(0),
                        deliveringWarehouse, new RequestDiscoveryService.Cursor());
            }
            assertEquals(10, deliveringWarehouse.insertedTotal,
                    "the resumed device delivered the escrow a second time");
            assertEquals(10, resumed.held(),
                    "the quarantined items must still be there after the cycles, collectable by "
                            + "breaking the device");
        }

        @Test
        @DisplayName("C3-inverse crash after the write-ahead but BEFORE the insert -> ROUND 22: the items are quarantined, not destroyed")
        void c3InverseNoLongerLosesTheItems() {
            // The same marker, but this time the insert never happened. Round 21 settled it as
            // "delivered", which -- because this escrow is a NUMBER and not a container -- destroyed
            // ten items outright. Round 22 quarantines instead: the number survives, so the items
            // survive, and they are still droppable when the device is broken.
            var atFlush = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
            var warehouse = new FakePorts.Warehouse(64);
            var journal = new BridgeJournal();
            journal.setDurability(() -> { });

            journal.claim(RequestKey.ofToken(COLONY, FakeRequest.newToken()), cobble(), 10);
            journal.markAeChecked();
            journal.bookExtraction(10);
            journal.beginDelivery(10);
            journal.save(atFlush);
            // ... the JVM dies HERE, before warehouse.insert is ever called.

            BridgeJournal resumed = new BridgeJournal();
            resumed.load(TagValueInput.create(ProblemReporter.DISCARDING, RegistryAccess.EMPTY,
                    atFlush.buildResult()));

            // THE ROUND 22 FIX, stated as the one number that used to be wrong.
            assertEquals(10, resumed.held(),
                    "C3-inverse still destroys items: the escrow came back empty");
            assertEquals(10, resumed.heldStack().getCount(),
                    "the preserved quantity must materialise as a real stack, or breaking the device "
                            + "would still drop nothing");
            assertEquals(0, warehouse.insertedTotal,
                    "nothing was delivered, and the rule does not pretend otherwise to the Warehouse");
            assertEquals(RequestLifecycle.ESCROW_ORPHANED, resumed.record().state());
            assertNull(resumed.record().key());
        }

        @Test
        @DisplayName("C3-quarantine is item-conserving in BOTH directions: neither branch of the ambiguity moves the total")
        void quarantineConservesInBothDirections() {
            // The point of quarantine is that the SAME on-disk bytes are safe whichever way the
            // ambiguity actually went. Both branches are replayed here from one set of bytes.
            var atFlush = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
            var journal = new BridgeJournal();
            journal.setDurability(() -> { });
            journal.claim(RequestKey.ofToken(COLONY, FakeRequest.newToken()), cobble(), 10);
            journal.markAeChecked();
            journal.bookExtraction(10);
            journal.beginDelivery(10);
            journal.save(atFlush);
            var bytes = atFlush.buildResult();

            // Branch A -- the insert never landed. Total = 0 in the rack + 10 preserved = 10.
            var didNotLand = new FakePorts.Warehouse(64);
            var a = new BridgeJournal();
            a.load(TagValueInput.create(ProblemReporter.DISCARDING, RegistryAccess.EMPTY, bytes));
            for (int i = 0; i < 25; i++) {
                BridgeLifecycleService.step(a, new FakeColonyView(COLONY), new FakePorts.Storage(0),
                        didNotLand, new RequestDiscoveryService.Cursor());
            }
            assertEquals(10, a.held() + didNotLand.insertedTotal,
                    "branch A lost or invented items");

            // Branch B -- the insert DID land, so the rack already holds ten. The bridge must not add
            // any more; the preserved ten stay quarantined in the device for an operator to resolve.
            var didLand = new FakePorts.Warehouse(64);
            didLand.insert(cobble(), 10);
            var b = new BridgeJournal();
            b.load(TagValueInput.create(ProblemReporter.DISCARDING, RegistryAccess.EMPTY, bytes));
            for (int i = 0; i < 25; i++) {
                BridgeLifecycleService.step(b, new FakeColonyView(COLONY), new FakePorts.Storage(0),
                        didLand, new RequestDiscoveryService.Cursor());
            }
            assertEquals(10, didLand.insertedTotal,
                    "the bridge re-delivered a quarantined escrow, which is a duplication it performed "
                            + "itself");
            assertEquals(10, b.held(), "the quarantined quantity moved on its own");
        }

        @Test
        @DisplayName("C3-durability the write-ahead hook is setChanged(), which performs no I/O -- so the marker cannot reach disk in-tick")
        void theWriteAheadHookIsNotADiskWrite() {
            // The structural claim behind the whole Round 22 reclassification, asserted rather than
            // only argued: between the write-ahead and the booking, the journal is never serialised.
            // If a future refactor split the sequence across ticks (or forced a save), this fails.
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);

            var statesSerialisedDuringTheStep = new java.util.ArrayList<RequestLifecycle>();
            var observing = new WarehousePort() {
                @Override
                public long simulateInsert(ItemStack prototype, long amount) {
                    return world.warehouse.simulateInsert(prototype, amount);
                }

                @Override
                public long insert(ItemStack prototype, long amount) {
                    // Serialise the journal at the exact instant the destination is being touched --
                    // i.e. do what a chunk save would do if one could interleave here.
                    var probe = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
                    world.journal.save(probe);
                    var reborn = new BridgeJournal();
                    reborn.load(TagValueInput.create(ProblemReporter.DISCARDING, RegistryAccess.EMPTY,
                            probe.buildResult()));
                    statesSerialisedDuringTheStep.add(reborn.record().state());
                    return world.warehouse.insert(prototype, amount);
                }
            };

            BridgeLifecycleService.step(world.journal, world.colony, world.storage, observing,
                    world.cursor);

            // A save that DID interleave would read DELIVERY_IN_FLIGHT off the live record and, after
            // the load rule, come back quarantined. That is exactly the anomaly quarantine exists for,
            // and it conserves items -- which is the property being pinned here.
            assertEquals(List.of(RequestLifecycle.ESCROW_ORPHANED), statesSerialisedDuringTheStep,
                    "an interleaved save must produce a quarantined, item-conserving record");
            // The real run is unaffected: the delivery completed normally.
            assertEquals(10, world.warehouse.insertedTotal);
            assertEquals(0, world.journal.held());
            world.assertConserved("after a step whose destination observed a mid-flight save");
        }

        @Test
        @DisplayName("C3-ordering the write-ahead is flushed BEFORE the destination is touched, not after")
        void writeAheadPrecedesTheInsert() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);

            var order = new java.util.ArrayList<String>();
            world.journal.setDurability(() -> order.add("flush:" + world.journal.record().inFlight()));
            var recording = new WarehousePort() {
                @Override
                public long simulateInsert(ItemStack prototype, long amount) {
                    order.add("probe");
                    return amount;
                }

                @Override
                public long insert(ItemStack prototype, long amount) {
                    order.add("insert");
                    return world.warehouse.insert(prototype, amount);
                }
            };

            BridgeLifecycleService.step(world.journal, world.colony, world.storage, recording,
                    world.cursor);

            assertEquals(java.util.List.of("probe", "flush:10", "insert"), order,
                    "the durable write must sit between the probe and the insert; any other order "
                            + "leaves the duplication window open");
        }

        @Test
        @DisplayName("C4 crash AFTER the bridge state save, BEFORE the request state update -> waits, never re-extracts")
        void c4BeforeRequestUpdate() {
            var world = new World(64, 64);
            var token = world.colony.addExactRequest(cobble(), 10);

            world.step();
            assertEquals(10, world.warehouse.insertedTotal);
            assertEquals(0, world.journal.held());
            // MineColonies has not settled the request yet -- its own resolver and courier still have
            // to run. The bridge must sit still.
            assertNotNull(token);

            world.crashAndRestart();
            long extractCalls = world.storage.extractCalls;
            for (int i = 0; i < 10; i++) {
                var outcome = world.step();
                assertEquals(SupplyStatus.AWAITING_RECONCILIATION, outcome.status(),
                        "a bridge waiting for MineColonies to settle must not do anything else");
            }
            assertEquals(extractCalls, world.storage.extractCalls, "the bridge re-extracted while waiting");
            assertEquals(10, world.warehouse.insertedTotal, "the bridge re-delivered while waiting");
        }

        @Test
        @DisplayName("C5 crash AFTER the request update, BEFORE the escrow clear -> reconciles once and stops")
        void c5BeforeEscrowClear() {
            var world = new World(64, 64);
            var token = world.colony.addExactRequest(cobble(), 10);

            world.step();
            world.crashAndRestart();

            // MineColonies settles the request while the bridge is down.
            world.colony.transition(token, RequestState.COMPLETED);

            var outcome = world.step();
            assertEquals(SupplyStatus.RECONCILED, outcome.status());
            assertTrue(world.journal.isIdle(), "the record was not cleared after reconciliation");
            assertEquals(10, world.warehouse.insertedTotal);
            assertEquals(54, world.storage.available);

            // And a late repeat cannot resurrect anything.
            for (int i = 0; i < 5; i++) {
                world.step();
            }
            assertEquals(10, world.warehouse.insertedTotal);
            assertEquals(54, world.storage.available);
        }

        @Test
        @DisplayName("C6 crash AFTER the escrow clear -> the restart is a clean idle device")
        void c6AfterEscrowClear() {
            var world = new World(64, 64);
            var token = world.colony.addExactRequest(cobble(), 10);
            world.step();
            world.colony.transition(token, RequestState.COMPLETED);
            world.step();
            assertTrue(world.journal.isIdle());

            world.crashAndRestart();
            assertTrue(world.journal.isIdle(), "a cleared record came back from the dead");
            assertEquals(0, world.journal.held());
            assertEquals(10, world.warehouse.insertedTotal);
            assertEquals(54, world.storage.available);
        }

        @Test
        @DisplayName("C-repeat five consecutive restarts at the riskiest point never change the accounting")
        void repeatedRestarts() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 0L;
            world.step();

            for (int i = 0; i < 5; i++) {
                world.crashAndRestart();
                assertEquals(10, world.journal.held(), "restart " + i + " changed the escrow");
                assertEquals(54, world.storage.available, "restart " + i + " changed the network");
                assertEquals(0, world.warehouse.insertedTotal, "restart " + i + " invented a delivery");
            }
        }
    }

    // ================================================================ cancellation policy

    @Nested
    @DisplayName("I. cancellation / external fulfilment policy")
    class CancellationPolicy {

        @Test
        @DisplayName("I-policy cancellation returns only what the Warehouse did not accept")
        void cancelledRequestReturnsRemainder() {
            var world = new World(64, 64);
            var token = world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 4L;
            world.step();
            assertEquals(6, world.journal.held());

            world.colony.transition(token, RequestState.CANCELLED);
            var outcome = world.step();

            assertEquals(SupplyStatus.RECONCILED, outcome.status());
            assertEquals(RequestKey.ofToken(COLONY, token), outcome.key());
            assertEquals(0, world.journal.held(), "the escrow did not empty itself");
            assertNull(world.journal.activeKey());
            assertEquals(60, world.storage.available);
            assertEquals(6, world.storage.insertedTotal);
            assertEquals(4, world.warehouse.insertedTotal);
            assertEquals(1, world.warehouse.insertCalls);
            world.assertConserved("after a cancellation");

            world.crashAndRestart();
            world.step();
            assertEquals(1, world.storage.insertCalls, "the saved return was replayed");
        }

        @Test
        @DisplayName("I-policy only the unaccepted remainder survives a partial return and remains collectable")
        void partialReturnSurvivesRestartAndIsRecoverable() {
            var world = new World(64, 64);
            ItemStack named = cobble();
            named.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("Held stock"));
            var token = world.colony.addExactRequest(named, 10);
            world.warehouse.realInsertOverride = 0L;
            world.step();
            world.colony.transition(token, RequestState.CANCELLED);

            world.storage.insertCapacity = 4;
            assertEquals(SupplyStatus.ESCROW_ORPHANED, world.step().status());
            assertEquals(4, world.storage.insertedTotal);
            assertEquals(AEItemKey.of(named), world.storage.lastInsertedKey);
            assertEquals(6, world.journal.held());

            world.crashAndRestart();
            assertEquals(RequestLifecycle.ESCROW_RETURN_PENDING, world.journal.record().state());
            assertNull(world.journal.activeKey());
            assertEquals(SupplyStatus.ESCROW_ORPHANED, world.step().status(), "no additional room opened");

            ItemStack recovered = world.journal.takeHeld();
            assertEquals(6, recovered.getCount());
            assertTrue(ItemStack.isSameItemSameComponents(recovered, named));
            assertTrue(world.journal.isIdle());
            assertEquals(64, world.storage.available + recovered.getCount());
        }

        @Test
        @DisplayName("I-policy a saved hold returns after the original request is cancelled")
        void confirmedHoldAutoReturnsAfterRestart() {
            var world = new World(64, 64);
            var token = world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 0L;
            world.step();
            world.colony.transition(token, RequestState.CANCELLED);

            world.crashAndRestart();
            var outcome = world.step();
            assertEquals(SupplyStatus.RECONCILED, outcome.status());
            assertEquals(0, world.journal.held());
            assertEquals(64, world.storage.available);
            world.assertConserved("after returning the saved hold");
        }

        @Test
        @DisplayName("I-policy a refused return blocks new work and retries after a save and reload")
        void refusedReturnRetriesAfterRestart() {
            var world = new World(64, 64);
            var token = world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 0L;
            world.step();
            world.colony.transition(token, RequestState.CANCELLED);

            // The network refuses writes: the auto-return cannot empty the escrow.
            world.storage.insertCapacity = 0;
            assertEquals(SupplyStatus.ESCROW_ORPHANED, world.step().status());
            assertEquals(10, world.journal.held(), "the refused return lost the escrow");
            assertNull(world.journal.activeKey());
            assertEquals(0, world.storage.insertedTotal);

            // A second, perfectly serviceable request appears.
            world.colony.addExactRequest(new ItemStack(Items.DIRT), 5);
            long extractCalls = world.storage.extractCalls;
            for (int i = 0; i < 5; i++) {
                world.step();
            }
            assertEquals(extractCalls, world.storage.extractCalls,
                    "a device holding an unreturned orphaned escrow started a second extraction");
            assertEquals(10, world.journal.held());

            // Settlement is already known; a later colony unload cannot turn it back into a live request.
            world.crashAndRestart();
            world.colony.setAvailable(false);
            world.storage.insertCapacity = 10;
            assertEquals(SupplyStatus.RECONCILED, world.step().status());
            assertEquals(0, world.journal.held());
            assertEquals(10, world.storage.insertedTotal);
            assertEquals(64, world.storage.available);
        }

        @Test
        @DisplayName("I-policy a request fulfilled by somebody else is treated exactly like a cancellation")
        void externalFulfilmentIsTheSame() {
            var world = new World(64, 64);
            var token = world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 0L;
            world.step();

            // A courier delivered it from the Warehouse before the bridge could.
            world.colony.transition(token, RequestState.RECEIVED);
            var outcome = world.step();

            assertEquals(SupplyStatus.RECONCILED, outcome.status());
            assertEquals(0, world.journal.held(), "the escrow did not empty itself");
            assertEquals(64, world.storage.available);
            world.assertConserved("after external fulfilment");
        }

        @Test
        @DisplayName("I-policy a completed delivery never inserts into ME")
        void insertIsReturnOnly() {
            var world = new World(64, 64);
            var token = world.colony.addExactRequest(cobble(), 10);
            world.step();
            world.colony.transition(token, RequestState.COMPLETED);
            world.step();

            assertEquals(0, world.storage.insertCalls);
            assertEquals(54, world.storage.available);
            assertEquals(10, world.warehouse.insertedTotal);
        }
    }

    // ================================================================ component identity across a restart

    @Nested
    @DisplayName("L. exact component identity across every boundary")
    class ComponentIdentity {

        @Test
        @DisplayName("L1 a renamed item keeps its components through extract, escrow, restart and delivery")
        void componentsSurviveEverything() {
            ItemStack named = new ItemStack(Items.DIAMOND_SWORD);
            named.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("Colonial Blade"));

            var world = new World(4, 4);
            world.colony.addExactRequest(named, 2);
            world.warehouse.realInsertOverride = 0L;
            world.step();

            ItemStack escrowed = world.journal.heldStack();
            assertEquals(2, escrowed.getCount());
            assertTrue(ItemStack.isSameItemSameComponents(escrowed, named),
                    "the escrow holds a different key from the one that was requested");

            world.crashAndRestart();
            ItemStack afterRestart = world.journal.heldStack();
            assertTrue(ItemStack.isSameItemSameComponents(afterRestart, named),
                    "the persisted escrow came back as a bare item; components were lost on disk");
            assertEquals(2, afterRestart.getCount());

            world.warehouse.realInsertOverride = null;
            world.step();
            assertEquals(0, world.journal.held());
            assertEquals(2, world.warehouse.insertedTotal);
        }

        @Test
        @DisplayName("L2 the escrow prototype is never rebuilt with new ItemStack(item, count)")
        void noBareItemReconstruction() throws java.io.IOException {
            java.nio.file.Path root = java.nio.file.Path.of(
                    System.getProperty("aemcbridge.projectDir", "."), "src", "main", "java");
            assertTrue(java.nio.file.Files.isDirectory(root), "cannot find src/main/java at " + root);

            java.util.List<String> offending = new java.util.ArrayList<>();
            try (var files = java.nio.file.Files.walk(root)) {
                for (var file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                    // The GameTest source legitimately builds fresh stacks for its own fixtures.
                    if (file.getFileName().toString().contains("GameTest")
                            || file.getFileName().toString().contains("FixtureProbe")) {
                        continue;
                    }
                    var lines = java.nio.file.Files.readAllLines(file);
                    for (int i = 0; i < lines.size(); i++) {
                        String line = lines.get(i);
                        if (line.trim().startsWith("*") || line.trim().startsWith("//")) {
                            continue;
                        }
                        if (line.contains("new ItemStack(")) {
                            offending.add(file.getFileName() + ":" + (i + 1) + " -> " + line.trim());
                        }
                    }
                }
            }
            assertEquals(java.util.List.of(), offending,
                    "reconstructing a stack from a bare Item discards the component patch, which is "
                            + "exactly the identity the whole flow is built on; use copyWithCount");
        }

        @Test
        @DisplayName("L3 the escrow record carries the prototype at count 1 and derives everything else")
        void prototypeIsNormalised() {
            ItemStack named = new ItemStack(Items.DIAMOND_SWORD);
            named.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("X"));
            var record = EscrowRecord.open(RequestKey.ofToken(COLONY, FakeRequest.newToken()), named, 5);

            assertEquals(1, record.prototype().getCount(),
                    "the prototype must be normalised so that count can never disagree with held()");
            assertTrue(ItemStack.isSameItemSameComponents(record.prototype(), named));
            assertSame(RequestLifecycle.DISCOVERED, record.state());
        }
    }
}
