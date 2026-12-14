package dev.colonialfleet.aemcbridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.minecolonies.api.colony.requestsystem.request.RequestState;

import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

/**
 * Round 22 -- the delivery protocol after the {@code C3-inverse} closure.
 *
 * <h2>What changed and what is therefore under test</h2>
 * Round 21's recovery rule for a {@code DELIVERY_IN_FLIGHT} record found on disk was "assume it
 * landed". Because this escrow is a <em>number</em> and not a container, that rule destroyed items in
 * the one branch where the insert had not in fact landed. Round 22 replaces it with quarantine:
 * the quantity is preserved, the request association is severed, and neither a further extraction nor
 * a further delivery is ever attempted for it.
 * <p>
 * The tests below pin the three properties that makes that safe -- conservation, no bridge-performed
 * duplication, no invented acknowledgement -- across the crash, retry, restart and cancellation
 * matrices of the brief, and the structural facts the argument rests on.
 *
 * <h2>Restarts are real restarts</h2>
 * Every restart here goes through the journal's own {@code ValueOutput}/{@code ValueInput} pair and
 * builds a <em>new</em> {@link BridgeJournal} from the resulting bytes. Nothing re-uses a live object,
 * because that would prove nothing about what survives a JVM.
 */
@BootstrapMinecraft
class Round22ExactlyOnceTest {

    private static final int COLONY = 22;

    private static ItemStack cobble() {
        return new ItemStack(Items.COBBLESTONE);
    }

    /** A journal persisted and rebuilt from its own bytes -- the only thing a restart carries. */
    private static BridgeJournal restart(BridgeJournal live) {
        var output = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        live.save(output);
        var reborn = new BridgeJournal();
        reborn.load(TagValueInput.create(ProblemReporter.DISCARDING, RegistryAccess.EMPTY,
                output.buildResult()));
        return reborn;
    }

    /** A world whose three stores are totalled after every operation. */
    private static final class World {
        FakeColonyView colony = new FakeColonyView(COLONY);
        BridgeJournal journal = new BridgeJournal();
        RequestDiscoveryService.Cursor cursor = new RequestDiscoveryService.Cursor();
        final FakePorts.Storage storage;
        final FakePorts.Warehouse warehouse;
        final long total;

        World(long inNetwork, long capacity) {
            this.storage = new FakePorts.Storage(inNetwork);
            this.warehouse = new FakePorts.Warehouse(capacity);
            this.total = inNetwork;
        }

        BridgeLifecycleService.StepOutcome step() {
            var outcome = BridgeLifecycleService.step(journal, colony, storage, warehouse, cursor);
            conserved("after a step");
            return outcome;
        }

        void conserved(String when) {
            assertEquals(total, storage.available + journal.held() + warehouse.insertedTotal,
                    "ITEM CONSERVATION BROKEN " + when + ": network=" + storage.available
                            + " escrow=" + journal.held() + " delivered=" + warehouse.insertedTotal);
        }

        void restartInPlace() {
            journal = restart(journal);
            cursor = new RequestDiscoveryService.Cursor();
            conserved("immediately after a restart");
        }
    }

    /** Bytes for a record stopped exactly at the write-ahead, i.e. the anomalous on-disk shape. */
    private static BridgeJournal anomalousInFlight(int needed, int extracted, int inFlight) {
        var journal = new BridgeJournal();
        journal.setDurability(() -> { });
        journal.claim(RequestKey.ofToken(COLONY, FakeRequest.newToken()), cobble(), needed);
        journal.markAeChecked();
        journal.bookExtraction(extracted);
        journal.beginDelivery(inFlight);
        return journal;
    }

    // ================================================================ 1. the closure itself

    @Nested
    @DisplayName("1. C3-inverse is closed: recovery never destroys an item")
    class TheClosure {

        @Test
        @DisplayName("1.1 an in-flight record recovered from disk keeps every held item")
        void recoveryPreservesTheQuantity() {
            var resumed = restart(anomalousInFlight(10, 10, 10));

            assertEquals(10, resumed.held(),
                    "recovery destroyed the escrow; this is exactly the C3-inverse loss");
            assertEquals(10, resumed.heldStack().getCount(),
                    "the preserved quantity does not materialise, so breaking the device drops nothing");
            assertTrue(ItemStack.isSameItemSameComponents(resumed.heldStack(), cobble()),
                    "recovery changed the item identity of the escrow");
        }

        @Test
        @DisplayName("1.2 recovery invents no acknowledgement: delivered stays at what was really observed")
        void recoveryInventsNoAck() {
            var resumed = restart(anomalousInFlight(10, 10, 10));
            assertEquals(0, resumed.record().delivered(),
                    "recovery credited a delivery it never observed, which is a false acknowledgement");
            assertEquals(0, resumed.record().inFlight(), "the write-ahead marker was left standing");
        }

        @Test
        @DisplayName("1.3 recovery severs the request association, so the same quantity can never be re-credited")
        void recoverySeversTheAssociation() {
            var resumed = restart(anomalousInFlight(10, 10, 10));
            assertEquals(RequestLifecycle.ESCROW_ORPHANED, resumed.record().state());
            assertNull(resumed.record().key());
            assertNull(resumed.activeKey());
        }

        @Test
        @DisplayName("1.4 a quarantined delivery leaves both stores untouched")
        void quarantineNeverMovesAnything() {
            var resumed = restart(anomalousInFlight(10, 10, 10));
            var storage = new FakePorts.Storage(64);
            var warehouse = new FakePorts.Warehouse(64);
            var view = new FakeColonyView(COLONY);

            for (int i = 0; i < 100; i++) {
                BridgeLifecycleService.step(resumed, view, storage, warehouse,
                        new RequestDiscoveryService.Cursor());
            }
            assertEquals(0, warehouse.insertedTotal,
                    "a quarantined record was delivered, which is the duplication quarantine must not "
                            + "cause");
            assertEquals(0, storage.extractCalls);
            assertEquals(0, storage.insertCalls, "an ambiguous delivery must not enter ME");
            assertEquals(64, storage.available);
            assertEquals(10, resumed.held());
        }

        @Test
        @DisplayName("Old unassociated holds remain manual-only after loading")
        void oldOrphanIsNotEligibleForReturn() {
            var oldJournal = new BridgeJournal();
            oldJournal.adoptLegacyEscrow(cobble().copyWithCount(10));
            var resumed = restart(oldJournal);
            var storage = new FakePorts.Storage(54);

            var outcome = BridgeLifecycleService.step(resumed, new FakeColonyView(COLONY), storage,
                    new FakePorts.Warehouse(64), new RequestDiscoveryService.Cursor());

            assertEquals(SupplyStatus.ESCROW_ORPHANED, outcome.status());
            assertEquals(0, storage.insertCalls);
            assertEquals(10, resumed.takeHeld().getCount());
        }

        @Test
        @DisplayName("A captured return-in-flight marker is not replayed after loading")
        void capturedReturnIsQuarantined() {
            var world = new World(64, 64);
            var token = world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 0L;
            world.step();
            world.colony.transition(token, RequestState.CANCELLED);

            var captured = new ArrayList<BridgeJournal>();
            world.journal.setDurability(() -> {
                assertEquals(RequestLifecycle.ESCROW_RETURN_IN_FLIGHT, world.journal.record().state());
                assertEquals(0, world.storage.insertCalls);
                captured.add(restart(world.journal));
            });
            world.step();
            assertEquals(1, captured.size());
            assertEquals(64, world.storage.available);

            // Model a load that sees the marker but cannot determine whether ME accepted it.
            var resumed = captured.getFirst();
            var outcome = BridgeLifecycleService.step(resumed, world.colony, world.storage,
                    world.warehouse, new RequestDiscoveryService.Cursor());
            assertEquals(SupplyStatus.ESCROW_ORPHANED, outcome.status());
            assertEquals(RequestLifecycle.ESCROW_ORPHANED, resumed.record().state());
            assertEquals(10, resumed.held());
            assertEquals(1, world.storage.insertCalls, "the accepted return must not be replayed");
        }

        @Test
        @DisplayName("1.5 a partial in-flight marker quarantines only what is genuinely still held")
        void partialInFlightQuarantine() {
            // Six of ten were already acknowledged; four were in flight when the anomaly happened.
            var journal = new BridgeJournal();
            journal.setDurability(() -> { });
            journal.claim(RequestKey.ofToken(COLONY, FakeRequest.newToken()), cobble(), 10);
            journal.markAeChecked();
            journal.bookExtraction(10);
            journal.bookDelivery(6);
            journal.beginDelivery(4);

            var resumed = restart(journal);
            assertEquals(4, resumed.held(), "the four still held were not preserved");
            assertEquals(6, resumed.record().delivered(),
                    "the six genuinely acknowledged were altered by the recovery");
            assertEquals(RequestLifecycle.ESCROW_ORPHANED, resumed.record().state());
        }

        @Test
        @DisplayName("1.6 an in-flight marker over an empty escrow is simply cleared -- nothing to preserve, nothing to orphan")
        void nothingHeldIsNotQuarantined() {
            // Contrived on-disk shape: the marker is set but everything is already delivered. There is
            // no quantity at risk, so quarantining would strand a finished record for no reason.
            var record = new EscrowRecord(RequestKey.ofToken(COLONY, FakeRequest.newToken()),
                    cobble(), 10, 10, 10, 0, RequestLifecycle.DELIVERY_IN_FLIGHT);
            var settled = record.settleInFlightAfterCrash();
            assertEquals(RequestLifecycle.DELIVERED, settled.state());
            assertEquals(record.key(), settled.key());
        }
    }

    // ================================================================ 2. structural facts

    @Nested
    @DisplayName("2. the facts the closure rests on")
    class StructuralFacts {

        @Test
        @DisplayName("2.1 the whole ownership transfer is ONE synchronous step -- no durable state sits between the stores")
        void theTransferIsOneStep() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);

            var order = new ArrayList<String>();
            world.journal.setDurability(() -> order.add("flush"));
            var recording = new WarehousePort() {
                @Override
                public long simulateInsert(ItemStack prototype, long amount) {
                    order.add("probe");
                    return world.warehouse.simulateInsert(prototype, amount);
                }

                @Override
                public long insert(ItemStack prototype, long amount) {
                    order.add("insert");
                    return world.warehouse.insert(prototype, amount);
                }
            };

            BridgeLifecycleService.step(world.journal, world.colony, world.storage, recording,
                    world.cursor);

            // Extract, flush, insert and book all happen inside this one call. There is no point at
            // which control returns to the caller (and therefore to the server tick loop, and
            // therefore to the chunk-save pass) with the record in DELIVERY_IN_FLIGHT.
            assertEquals(List.of("probe", "flush", "insert"), order);
            assertEquals(RequestLifecycle.DELIVERED, world.journal.record().state(),
                    "the step returned with the record still mid-flight, which would put the "
                            + "anomalous state within reach of a normal chunk save");
        }

        @Test
        @DisplayName("2.2 ESCROW_ORPHANED is excluded from both mayExtractMore() and mayDeliver()")
        void quarantineIsStructurallyInert() {
            assertFalse(RequestLifecycle.ESCROW_ORPHANED.mayExtractMore());
            assertFalse(RequestLifecycle.ESCROW_ORPHANED.mayDeliver());
            assertTrue(RequestLifecycle.ESCROW_ORPHANED.mayHoldItems(),
                    "a quarantined record must still be able to hold items, or the escrow would be "
                            + "unreachable and the drop-on-break would find nothing");
        }

        @Test
        @DisplayName("2.3 every state that may deliver may hold items, and no state may deliver without a request")
        void protocolStateTableIsConsistent() {
            for (RequestLifecycle state : RequestLifecycle.values()) {
                if (state.mayDeliver()) {
                    assertTrue(state.mayHoldItems(),
                            state + " may deliver but may not hold items, which is incoherent");
                }
                if (state.mayExtractMore()) {
                    assertFalse(state.mayHoldItems(),
                            state + " may extract more while already holding, which is how a double "
                                    + "extraction would get in");
                }
            }
            assertEquals(EnumSet.of(RequestLifecycle.EXTRACTED_TO_ESCROW,
                    RequestLifecycle.DELIVERY_IN_FLIGHT),
                    EnumSet.copyOf(java.util.Arrays.stream(RequestLifecycle.values())
                            .filter(RequestLifecycle::mayDeliver).toList()),
                    "the set of delivering states changed; every addition needs its own recovery rule");
        }

        @Test
        @DisplayName("2.4 only in-flight inserts require crash resolution")
        void onlyInFlightInsertsAreAmbiguous() {
            var ambiguous = EnumSet.of(RequestLifecycle.DELIVERY_IN_FLIGHT, RequestLifecycle.ESCROW_RETURN_IN_FLIGHT);
            for (RequestLifecycle state : RequestLifecycle.values()) {
                assertEquals(ambiguous.contains(state), state.needsCrashResolution(), state.toString());
            }
        }
    }

    // ================================================================ 3. retry matrix

    @Nested
    @DisplayName("3. retry matrix (brief section 17)")
    class RetryMatrix {

        /** @return how many items reached the destination after {@code retries} extra cycles. */
        private long deliveredAfterRetries(int retries) {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);
            world.step();
            for (int i = 0; i < retries; i++) {
                world.step();
            }
            world.conserved("after " + retries + " retries");
            assertEquals(54, world.storage.available,
                    retries + " retries went back to the ME network");
            return world.warehouse.insertedTotal;
        }

        @Test
        @DisplayName("3.1 one retry on the same token -> exactly one logical delivery")
        void oneRetry() {
            assertEquals(10, deliveredAfterRetries(1));
        }

        @Test
        @DisplayName("3.2 two retries -> exactly one logical delivery")
        void twoRetries() {
            assertEquals(10, deliveredAfterRetries(2));
        }

        @Test
        @DisplayName("3.3 ten retries -> exactly one logical delivery")
        void tenRetries() {
            assertEquals(10, deliveredAfterRetries(10));
        }

        @Test
        @DisplayName("3.4 a hundred retries -> exactly one logical delivery, and exactly one AE extraction")
        void hundredRetries() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);
            world.step();
            long extractCalls = world.storage.extractCalls;
            for (int i = 0; i < 100; i++) {
                world.step();
            }
            assertEquals(10, world.warehouse.insertedTotal, "100 retries produced more than one delivery");
            assertEquals(extractCalls, world.storage.extractCalls,
                    "100 retries went back to the ME network " + (world.storage.extractCalls - extractCalls)
                            + " more times");
            world.conserved("after 100 retries");
        }

        @Test
        @DisplayName("3.5 a hundred retries against a REFUSING destination extract exactly once and lose nothing")
        void hundredRetriesAgainstARefusingDestination() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 0L;

            for (int i = 0; i < 100; i++) {
                world.step();
            }
            assertEquals(10, world.journal.held(), "the escrow drifted across 100 refused deliveries");
            assertEquals(54, world.storage.available, "a refused delivery caused a re-extraction");
            world.conserved("after 100 refused deliveries");

            // And the moment the destination has room, the SAME escrow drains -- no new extraction.
            world.warehouse.realInsertOverride = null;
            world.step();
            assertEquals(10, world.warehouse.insertedTotal);
            assertEquals(54, world.storage.available);
        }
    }

    // ================================================================ 4. restart matrix

    @Nested
    @DisplayName("4. restart matrix (brief section 18)")
    class RestartMatrix {

        @Test
        @DisplayName("4.1 restart BEFORE any extraction -> the world is untouched and the device is idle")
        void beforeExtraction() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);
            world.warehouse.capacity = 0;   // stop the step before AE is consulted

            world.step();
            world.restartInPlace();
            assertTrue(world.journal.isIdle());
            assertEquals(64, world.storage.available);
            assertEquals(0, world.warehouse.insertedTotal);
        }

        @Test
        @DisplayName("4.2 restart AFTER the AE extraction, escrow persisted -> the SAME escrow is delivered")
        void afterExtraction() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 0L;

            world.step();
            assertEquals(10, world.journal.held());
            world.restartInPlace();
            assertEquals(10, world.journal.held(), "the escrow did not survive the restart");

            world.warehouse.realInsertOverride = null;
            world.step();
            assertEquals(10, world.warehouse.insertedTotal);
            assertEquals(54, world.storage.available, "the restart caused a second extraction");
        }

        @Test
        @DisplayName("4.3 restart DURING the write-ahead state -> quarantined, conserved, never retried")
        void duringDeliveryInFlight() {
            var resumed = restart(anomalousInFlight(10, 10, 10));
            assertEquals(10, resumed.held());
            assertEquals(RequestLifecycle.ESCROW_ORPHANED, resumed.record().state());
        }

        @Test
        @DisplayName("4.4 a completed delivery step serializes the booked acknowledgement")
        void afterInsertBeforeAck() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);
            world.step();
            assertEquals(RequestLifecycle.DELIVERED, world.journal.record().state());
            world.restartInPlace();
            assertEquals(RequestLifecycle.DELIVERED, world.journal.record().state());
            assertEquals(0, world.journal.held());
        }

        @Test
        @DisplayName("4.5 restart AFTER finalisation -> a clean idle device, and nothing is resurrected")
        void afterFinalisation() {
            var world = new World(64, 64);
            var token = world.colony.addExactRequest(cobble(), 10);
            world.step();
            world.colony.transition(token, com.minecolonies.api.colony.requestsystem.request.RequestState.COMPLETED);
            world.step();                                  // reconcile
            assertTrue(world.journal.isIdle());

            world.restartInPlace();
            assertTrue(world.journal.isIdle(), "a finished request came back from the dead");
            for (int i = 0; i < 20; i++) {
                world.step();
            }
            assertEquals(10, world.warehouse.insertedTotal);
            assertEquals(54, world.storage.available);
        }

        @Test
        @DisplayName("4.6 the same token across ten consecutive restarts still yields exactly one delivery")
        void sameTokenAcrossManyRestarts() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);
            for (int i = 0; i < 10; i++) {
                world.step();
                world.restartInPlace();
            }
            assertEquals(10, world.warehouse.insertedTotal,
                    "ten restart cycles on one token produced more than one delivery");
            assertEquals(54, world.storage.available);
            world.conserved("after ten restart cycles");
        }
    }

    // ================================================================ 5. cancellation & destruction

    @Nested
    @DisplayName("5. cancellation and block destruction (brief sections 19 and 24)")
    class CancellationAndDestruction {

        @Test
        @DisplayName("5.1 cancellation after an escrow exists returns every item to the network")
        void cancellationReturnsItems() {
            var world = new World(64, 64);
            var token = world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 0L;
            world.step();
            assertEquals(10, world.journal.held());

            world.colony.transition(token, com.minecolonies.api.colony.requestsystem.request.RequestState.COMPLETED);
            var outcome = world.step();
            assertEquals(SupplyStatus.RECONCILED, outcome.status());
            assertEquals(0, world.journal.held(), "the escrow did not empty itself");
            assertNull(world.journal.activeKey());
            assertEquals(64, world.storage.available, "the ten escrowed items are back in the network");
            world.conserved("after cancellation");
        }

        @Test
        @DisplayName("5.2 a cancelled escrow is never delivered to the dead request's destination")
        void cancelledEscrowIsNeverDelivered() {
            var world = new World(64, 64);
            var token = world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 0L;
            world.step();
            world.colony.transition(token, com.minecolonies.api.colony.requestsystem.request.RequestState.COMPLETED);
            world.step();

            world.warehouse.realInsertOverride = null;      // room appears
            for (int i = 0; i < 50; i++) {
                world.step();
            }
            assertEquals(0, world.warehouse.insertedTotal,
                    "an orphaned escrow was delivered to a request that no longer exists");
            assertEquals(0, world.journal.held(), "the escrow went back to the network, not the warehouse");
            assertEquals(64, world.storage.available);
        }

        @Test
        @DisplayName("5.3 a quarantined escrow survives a restart AND is still collectable by hand")
        void quarantineSurvivesAndIsCollectable() {
            var resumed = restart(restart(anomalousInFlight(10, 10, 10)));
            assertEquals(10, resumed.held(), "the quarantine did not survive a second restart");

            ItemStack collected = resumed.takeHeld();
            assertEquals(10, collected.getCount(),
                    "the quarantined items could not be collected, i.e. breaking the device would "
                            + "destroy them after all");
            assertTrue(ItemStack.isSameItemSameComponents(collected, cobble()));
            assertTrue(resumed.isIdle(),
                    "collecting everything from an unassociated record should close it");
        }

        @Test
        @DisplayName("5.4 the bridge never resurrects a completed request")
        void noResurrection() {
            var world = new World(64, 64);
            var token = world.colony.addExactRequest(cobble(), 10);
            world.step();
            world.colony.transition(token, com.minecolonies.api.colony.requestsystem.request.RequestState.COMPLETED);
            world.step();
            assertTrue(world.journal.isIdle());

            for (int i = 0; i < 30; i++) {
                world.step();
                world.restartInPlace();
            }
            assertEquals(10, world.warehouse.insertedTotal);
            assertTrue(world.journal.isIdle());
        }
    }

    // ================================================================ 6. identity regressions

    @Nested
    @DisplayName("6. exact component identity is not regressed by the new recovery rule")
    class ComponentIdentity {

        private ItemStack named(String name) {
            ItemStack stack = new ItemStack(Items.DIAMOND_SWORD);
            stack.set(DataComponents.CUSTOM_NAME, Component.literal(name));
            return stack;
        }

        private ItemStack damaged(int damage) {
            ItemStack stack = new ItemStack(Items.DIAMOND_SWORD);
            stack.set(DataComponents.DAMAGE, damage);
            return stack;
        }

        private BridgeJournal quarantinedHolding(ItemStack prototype) {
            var journal = new BridgeJournal();
            journal.setDurability(() -> { });
            journal.claim(RequestKey.ofToken(COLONY, FakeRequest.newToken()), prototype, 3);
            journal.markAeChecked();
            journal.bookExtraction(3);
            journal.beginDelivery(3);
            return restart(journal);
        }

        @Test
        @DisplayName("6.1 a custom-named item keeps its exact components through quarantine and restart")
        void customNameSurvivesQuarantine() {
            ItemStack prototype = named("Excalibur");
            var resumed = quarantinedHolding(prototype);
            assertTrue(ItemStack.isSameItemSameComponents(resumed.heldStack(), prototype),
                    "quarantine collapsed a component-bearing key");
            assertFalse(ItemStack.isSameItemSameComponents(resumed.heldStack(),
                    new ItemStack(Items.DIAMOND_SWORD)),
                    "the quarantined item became indistinguishable from the plain one");
        }

        @Test
        @DisplayName("6.2 a damaged item keeps its exact damage through quarantine and restart")
        void damageSurvivesQuarantine() {
            ItemStack prototype = damaged(37);
            var resumed = quarantinedHolding(prototype);
            assertTrue(ItemStack.isSameItemSameComponents(resumed.heldStack(), prototype));
            assertFalse(ItemStack.isSameItemSameComponents(resumed.heldStack(), damaged(38)));
        }

        @Test
        @DisplayName("6.3 two visually identical stacks with different component patches stay distinct")
        void lookalikesStayDistinct() {
            var a = quarantinedHolding(named("Sword"));
            var b = quarantinedHolding(damaged(1));
            assertFalse(ItemStack.isSameItemSameComponents(a.heldStack(), b.heldStack()));
        }
    }

    // ================================================================ 7. conservation sweep

    @Nested
    @DisplayName("7. item conservation at every boundary")
    class ConservationSweep {

        /**
         * Drives one request to completion, restarting after EVERY step, over a sweep of quantities
         * and destination capacities. The total is checked on both sides of every boundary.
         */
        @Test
        @DisplayName("7.1 conservation holds over a sweep of quantities, capacities and restart points")
        void sweep() {
            for (int needed = 1; needed <= 12; needed++) {
                for (int capacity = 0; capacity <= 12; capacity += 3) {
                    var world = new World(64, capacity);
                    world.colony.addExactRequest(cobble(), needed);
                    for (int step = 0; step < 6; step++) {
                        world.step();
                        world.restartInPlace();
                    }
                    world.conserved("needed=" + needed + " capacity=" + capacity);
                    assertTrue(world.warehouse.insertedTotal <= needed,
                            "more was delivered than was ever requested: needed=" + needed
                                    + " delivered=" + world.warehouse.insertedTotal);
                    assertTrue(world.storage.available >= 64 - needed,
                            "more left the network than the request asked for: needed=" + needed
                                    + " network=" + world.storage.available);
                }
            }
        }

        @Test
        @DisplayName("7.2 conservation holds when an anomalous in-flight record is recovered mid-sweep")
        void sweepWithQuarantine() {
            for (int extracted = 1; extracted <= 10; extracted++) {
                for (int inFlight = 1; inFlight <= extracted; inFlight++) {
                    var resumed = restart(anomalousInFlight(10, extracted, inFlight));
                    // Nothing was delivered, so every extracted item must still be accounted for.
                    assertEquals(extracted, resumed.held() + resumed.record().delivered(),
                            "extracted=" + extracted + " inFlight=" + inFlight
                                    + ": the recovery did not conserve the extracted quantity");
                    assertEquals(0, resumed.record().delivered(),
                            "extracted=" + extracted + " inFlight=" + inFlight
                                    + ": the recovery invented an acknowledgement");
                }
            }
        }
    }

    // ================================================================ 8. no scope creep

    @Nested
    @DisplayName("8. the invariants Round 22 must not break")
    class Invariants {

        @Test
        @DisplayName("8.1 no production source mentions any Quantum type or CapacityTier")
        void noQuantumSpecialCases() {
            List<String> forbidden = List.of("QuantumRoutingService", "QuantumTopologyRegistry",
                    "QuantumLaneId", "QuantumEndpointId", "QuantumCredentialService", "CapacityTier");
            var offenders = new ArrayList<String>();
            for (var path : productionSources()) {
                String body = read(path);
                for (String term : forbidden) {
                    if (body.contains(term)) {
                        offenders.add(path.getFileName() + " mentions " + term);
                    }
                }
            }
            assertEquals(List.of(), offenders,
                    "the bridge must remain an ordinary AE2 device; Quantum/P2P transparency is a "
                            + "property of the Grid, not of the bridge");
        }

        /**
         * ROUND 23 REPLACED THIS ASSERTION, DELIBERATELY, AND THE REASON IS SEMANTIC.
         *
         * <p>Rounds 19-22 asserted {@code AUTOCRAFT_IMPLEMENTED must remain NO} by forbidding the
         * string {@code submitJob} anywhere in production. Round 23's entire purpose is to implement
         * autocrafting, so keeping that assertion would be asserting that the round did not happen.
         * Deleting it outright would be worse: it would drop a real structural guard.
         *
         * <p>So it is <em>narrowed</em> rather than removed, and the narrowed form is strictly more
         * specific than the old one was:
         * <ul>
         * <li>exactly ONE production file may contain {@code submitJob(} at all, and it must be the
         *     crafting port adapter. Anything else acquiring the ability to start a crafting job --
         *     the delivery service, the block, the block entity, the storage port -- fails here;</li>
         * <li>that file must pass the device's own action source, which is separately pinned by
         *     8.3 below (unchanged and untouched by this round).</li>
         * </ul>
         * The old invariant "the bridge cannot craft" becomes "the bridge can craft from exactly one
         * place, as exactly one principal", which is what this round is actually claiming.
         */
        @Test
        @DisplayName("8.2 exactly one production file may submit a crafting job, and it is the crafting port")
        void autocraftingIsConfinedToTheCraftingPort() {
            var offenders = new ArrayList<String>();
            var permitted = "GridCraftingPort.java";
            boolean permittedFileHasIt = false;
            for (var path : productionSources()) {
                boolean submits = read(path).contains("submitJob(");
                if (path.getFileName().toString().equals(permitted)) {
                    permittedFileHasIt = submits;
                } else if (submits) {
                    offenders.add(path.getFileName().toString());
                }
            }
            assertEquals(List.of(), offenders,
                    "only the crafting port adapter may start an AE2 crafting job; every other class "
                            + "must have to go through it, so that there is exactly one place where "
                            + "the action source is chosen");
            assertTrue(permittedFileHasIt,
                    "GridCraftingPort no longer submits a job at all -- either autocrafting was "
                            + "removed or it moved somewhere this audit is not watching");
        }

        @Test
        @DisplayName("8.2b crafted output never reaches MineColonies except through the Round-22 escrow")
        void craftedOutputHasNoPrivatePath() {
            // The one arrow that must not exist: crafting CPU -> Warehouse. The bridge's requester
            // callback is the only place AE2 could hand it a crafted item, and it must refuse.
            var devicePath = productionSources().stream()
                    .filter(p -> p.getFileName().toString().equals("BridgeBlockEntity.java"))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("BridgeBlockEntity.java is missing"));
            String requester = read(devicePath);
            int insert = requester.indexOf("public long insertCraftedItems");
            assertTrue(insert > 0, "the device no longer implements insertCraftedItems");
            String body = requester.substring(insert, requester.indexOf('}', insert) + 1);
            assertTrue(body.contains("return 0;"),
                    "insertCraftedItems must refuse everything so the output falls through to ordinary "
                            + "network storage; accepting here would make the crafting CPU a second "
                            + "delivery path that bypasses EXTRACT, the escrow and the whole Round-22 "
                            + "protocol. Body was:\n" + body);

            for (var path : productionSources()) {
                String file = read(path);
                if (file.contains("insertCraftedItems") && file.contains("warehouse")) {
                    org.junit.jupiter.api.Assertions.fail(path.getFileName()
                            + " mentions both a crafted-item callback and a warehouse");
                }
            }
        }

        @Test
        @DisplayName("8.3 the storage port is only ever given a machine action source, never a player or an empty one")
        void onlyMachineActionSources() {
            var offenders = new ArrayList<String>();
            for (var path : productionSources()) {
                String body = read(path);
                if (body.contains("IActionSource.ofPlayer") || body.contains("IActionSource.empty")) {
                    offenders.add(path.getFileName().toString());
                }
            }
            assertEquals(List.of(), offenders,
                    "a player-bearing or empty action source would either leak a player's grant into "
                            + "the device or take the trusted-internal bypass");
        }

        /**
         * ROUND 23 NARROWED THIS, AND ONLY BY ONE CONSTANT.
         *
         * <p>Rounds 19-22 forbade every {@code SecurityPermissions} constant except {@code EXTRACT},
         * which was correct while the bridge only moved stored items. A device that requests
         * autocrafting must name {@code CRAFT} -- that is the whole point of AE2 keeping the two
         * permissions independent, and refusing to name it would mean the bridge could not implement a
         * CRAFT preflight at all.
         *
         * <p>So {@code CRAFT} moves from the forbidden list to an explicit two-element allow list, and
         * <em>everything else stays forbidden</em>, including every {@code QUANTUM_*} constant, which
         * this round adds by name so a future change cannot quietly reach for one.
         */
        @Test
        @DisplayName("8.4 the bridge's permission vocabulary is exactly {EXTRACT, CRAFT} and nothing else")
        void permissionVocabularyIsExactlyExtractAndCraft() {
            var allowed = java.util.Set.of("EXTRACT", "CRAFT");
            var offenders = new ArrayList<String>();
            var seen = new java.util.TreeSet<String>();
            for (var path : productionSources()) {
                String body = read(path);
                for (var permission : appeng.api.networking.security.SecurityPermissions.values()) {
                    if (body.contains("SecurityPermissions." + permission.name())) {
                        seen.add(permission.name());
                        if (!allowed.contains(permission.name())) {
                            offenders.add(path.getFileName() + " -> " + permission.name());
                        }
                    }
                }
            }
            assertEquals(List.of(), offenders,
                    "the minimal device asks for EXTRACT (to hand stored items to the colony) and "
                            + "CRAFT (to order the missing ones made). Anything else -- INJECT, "
                            + "SECURITY, BUILD, WIRELESS_ACCESS or any QUANTUM_* -- is an escalation");
            assertEquals(java.util.Set.of("EXTRACT", "CRAFT"), new java.util.TreeSet<>(seen),
                    "both permissions must actually be named somewhere, or one half of the "
                            + "CRAFT+EXTRACT preflight has silently disappeared");
        }

        private static List<java.nio.file.Path> productionSources() {
            var root = java.nio.file.Path.of(
                    System.getProperty("aemcbridge.projectDir", "."),
                    "src", "main", "java", "dev", "colonialfleet", "aemcbridge");
            assertTrue(java.nio.file.Files.isDirectory(root),
                    "production sources not found at " + root.toAbsolutePath()
                            + "; this audit would pass vacuously");
            try (var stream = java.nio.file.Files.list(root)) {
                var all = stream.filter(p -> p.toString().endsWith(".java"))
                        // The GameTest class is production-packaged but is test scaffolding; the
                        // audits above are about what the shipped device does at runtime.
                        .filter(p -> !p.getFileName().toString().equals("BridgePhysicalGameTest.java"))
                        .filter(p -> !p.getFileName().toString().equals("ColonyFixtureProbe.java"))
                        .sorted().toList();
                assertTrue(all.size() >= 20, "only " + all.size() + " production sources were audited");
                return all;
            } catch (java.io.IOException e) {
                throw new AssertionError("could not list production sources", e);
            }
        }

        private static String read(java.nio.file.Path path) {
            try {
                return java.nio.file.Files.readString(path);
            } catch (java.io.IOException e) {
                throw new AssertionError("could not read " + path, e);
            }
        }
    }
}
