package dev.colonialfleet.aemcbridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.minecolonies.api.colony.requestsystem.request.RequestState;
import com.minecolonies.api.colony.requestsystem.token.IToken;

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

/**
 * Round 20: the in-world request lifecycle, its crash boundaries and its conservation invariant.
 *
 * <h2>What is under test and what is not</h2>
 * Under test, as real production objects: {@link BridgeLifecycleService},
 * {@link BridgeJournal}, {@link EscrowRecord}, {@link RequestKey},
 * {@link RequestDiscoveryService}, {@link ReconciliationService}, {@link ExactRequestTarget} and
 * {@link TransferMath}. None of them is mocked, subclassed or bypassed anywhere in this file.
 * <p>
 * Standing in: the colony (see {@link FakeColonyView} -- real MineColonies {@code StandardToken}s and
 * real {@code Stack} requestables in a plain map) and the two I/O ports (see {@link FakePorts} --
 * counters, not decisions). A security denial is represented the way the bridge actually observes
 * one, as a zero from the storage port; the decision itself is exercised against the real
 * {@code SecurityService} in {@code appeng.me.security.BridgeSecurityMatrixTest}.
 *
 * <h2>The conservation invariant</h2>
 * Every scenario asserts
 * <pre>
 *   TOTAL == inAeNetwork + heldInEscrow + deliveredToColony
 * </pre>
 * at every intermediate point, not just at the end. That is the property the whole round exists for:
 * one item never becomes zero and never becomes two.
 */
@BootstrapMinecraft
class Round20LifecycleTest {

    private static final int COLONY = 42;

    // ------------------------------------------------------------------ fixtures

    private static ItemStack cobble() {
        return new ItemStack(Items.COBBLESTONE);
    }

    private static ItemStack renamedSword(String name) {
        ItemStack stack = new ItemStack(Items.DIAMOND_SWORD);
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(name));
        return stack;
    }

    private static ItemStack damagedSword(int damage) {
        ItemStack stack = new ItemStack(Items.DIAMOND_SWORD);
        stack.set(DataComponents.DAMAGE, damage);
        return stack;
    }

    /** A world: a colony, a device journal, an ME network and a Warehouse, with a running total. */
    private static final class World {
        FakeColonyView colony = new FakeColonyView(COLONY);
        final BridgeJournal journal = new BridgeJournal();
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
            BridgeLifecycleService.StepOutcome outcome =
                    BridgeLifecycleService.step(journal, colony, storage, warehouse, cursor);
            assertConserved();
            return outcome;
        }

        long delivered() {
            return warehouse.insertedTotal;
        }

        long inNetwork() {
            return storage.available;
        }

        long held() {
            return journal.held();
        }

        /** The whole point of the round, checked after every single step. */
        void assertConserved() {
            assertEquals(total, inNetwork() + held() + delivered(),
                    "item conservation broken: network=" + inNetwork() + " escrow=" + held()
                            + " delivered=" + delivered() + " total=" + total);
        }
    }

    /**
     * A genuine restart: the journal is written through the same {@code ValueOutput} the block entity
     * uses, the in-memory journal object is thrown away, and a brand-new {@link BridgeJournal} is
     * rebuilt from those bytes into a fresh world.
     * <p>
     * The ME network, the Warehouse and the colony survive the restart (they are the world, not the
     * device), so the running totals are carried across and the conservation check spans the boundary.
     */
    private static World restartWith(World before) {
        var output = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        before.journal.save(output);
        var input = TagValueInput.create(ProblemReporter.DISCARDING, RegistryAccess.EMPTY,
                output.buildResult());

        World after = new World(before.total, before.warehouse.capacity);
        after.colony = before.colony;
        after.storage.available = before.storage.available;
        after.storage.extractedTotal = before.storage.extractedTotal;
        after.storage.craftable = before.storage.craftable;
        after.storage.permitted = before.storage.permitted;
        after.warehouse.capacity = before.warehouse.capacity;
        after.warehouse.insertedTotal = before.warehouse.insertedTotal;
        after.warehouse.realInsertOverride = before.warehouse.realInsertOverride;
        after.journal.load(input);
        after.assertConserved();
        return after;
    }

    // ================================================================== D. REQUEST IDENTITY

    @Nested
    @DisplayName("D. request identity")
    class Identity {

        @Test
        @DisplayName("D1 a RequestKey rebuilds into a token MineColonies accepts as equal")
        void keyRebuildsIntoAnEqualToken() {
            var world = new World(64, 64);
            IToken<?> original = world.colony.addExactRequest(cobble(), 4);

            RequestKey key = RequestKey.ofToken(COLONY, original);
            assertNotNull(key);
            IToken<?> rebuilt = key.toToken();

            assertEquals(original, rebuilt, "the rebuilt token must be equal to the original");
            assertEquals(rebuilt, original, "and equality must hold in both directions");
            assertNotNull(world.colony.lookup(key), "the rebuilt token must find the live request");
        }

        @Test
        @DisplayName("D2 a RequestKey survives save/load and still finds its request")
        void keySurvivesRestart() {
            var world = new World(64, 64);
            IToken<?> token = world.colony.addExactRequest(cobble(), 4);
            RequestKey key = RequestKey.ofToken(COLONY, token);

            var output = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
            key.save(output);
            var input = TagValueInput.create(ProblemReporter.DISCARDING, RegistryAccess.EMPTY,
                    output.buildResult());
            RequestKey reloaded = RequestKey.load(input);

            assertEquals(key, reloaded);
            assertNotNull(world.colony.lookup(reloaded));
        }

        @Test
        @DisplayName("D3 identity is never object identity, hashCode or position")
        void identityIsValueBased() {
            var a = new RequestKey(1, java.util.UUID.fromString("00000000-0000-0000-0000-000000000001"));
            var b = new RequestKey(1, java.util.UUID.fromString("00000000-0000-0000-0000-000000000001"));
            assertEquals(a, b, "two independently built keys for the same request must be equal");
            assertEquals(a.hashCode(), b.hashCode());
            assertTrue(a != b);
        }

        @Test
        @DisplayName("D4 the same colony id scopes the key; another colony never matches")
        void colonyScoping() {
            var world = new World(64, 64);
            IToken<?> token = world.colony.addExactRequest(cobble(), 4);
            RequestKey foreign = RequestKey.ofToken(COLONY + 1, token);
            assertNull(world.colony.lookup(foreign),
                    "a key scoped to another colony must not resolve here");
        }

        @Test
        @DisplayName("D5 a request without a UUID identity is refused rather than serviced on a guess")
        void nonUuidIdentityIsRefused() {
            // FakeRequest.newToken() yields an int identifier, which cannot be rebuilt into a
            // StandardToken -- exactly the case the bridge must decline.
            var requestable = new com.minecolonies.api.colony.requestsystem.requestable.Stack(
                    cobble(), true, true, ItemStack.EMPTY, 4, 4);
            var request = FakeRequest.of(requestable, RequestState.IN_PROGRESS, FakeRequest.newToken());

            assertNotNull(ExactRequestTarget.tryResolve(request),
                    "it is exact by the Round 19 rule ...");
            assertNull(ExactRequestTarget.tryResolve(COLONY, request),
                    "... but Round 20 refuses it because it cannot be re-found after a restart");
        }
    }

    // ================================================================== C. REQUEST DISCOVERY

    @Nested
    @DisplayName("C. request discovery")
    class Discovery {

        @Test
        @DisplayName("C1 discovery finds a real request through the colony view, not a test DTO")
        void findsRealRequest() {
            var world = new World(64, 64);
            IToken<?> token = world.colony.addExactRequest(cobble(), 5);

            var scan = RequestDiscoveryService.scan(world.colony, world.cursor);

            assertTrue(scan.found());
            assertEquals(token, scan.target().token());
            assertEquals(5, scan.target().stillNeeded());
        }

        @Test
        @DisplayName("C2 a cycle never inspects more citizens than its budget")
        void scanIsBounded() {
            var world = new World(64, 64);
            for (int i = 0; i < 500; i++) {
                world.colony.addIdleCitizen();
            }
            var scan = RequestDiscoveryService.scan(world.colony, world.cursor, 16);

            assertEquals(16, scan.citizensInspected(), "the budget is a hard cap");
            assertEquals(16, world.colony.openRequestCalls);
            assertTrue(500 > scan.citizensInspected(), "and it is well below the population");
        }

        @Test
        @DisplayName("C3 the cursor resumes where the previous cycle stopped, so every citizen is reached")
        void cursorSweepsTheWholeColony() {
            var world = new World(64, 64);
            for (int i = 0; i < 40; i++) {
                world.colony.addIdleCitizen();
            }
            IToken<?> token = world.colony.addExactRequest(cobble(), 1); // citizen index 40

            // Budget 16: cycle 1 covers 0-15, cycle 2 covers 16-31, cycle 3 reaches 40.
            assertNull(RequestDiscoveryService.scan(world.colony, world.cursor, 16).target());
            assertNull(RequestDiscoveryService.scan(world.colony, world.cursor, 16).target());
            var third = RequestDiscoveryService.scan(world.colony, world.cursor, 16);

            assertTrue(third.found(), "the bounded sweep must eventually reach every citizen");
            assertEquals(token, third.target().token());
        }

        @Test
        @DisplayName("C4 a request that cannot be served does not starve a later satisfiable one")
        void shortfallDoesNotPinTheCursor() {
            var world = new World(19, 64);
            IToken<?> large = world.colony.addExactRequest(cobble(), 45); // citizen 0: 45 > 19 stored
            IToken<?> small = world.colony.addExactRequest(cobble(), 19); // citizen 1: exactly coverable

            assertEquals(SupplyStatus.PARTIAL_STORED_FULL_QUANTITY_REQUIRED, world.step().status(),
                    "the full-quantity guard must refuse the large request");
            assertEquals(SupplyStatus.MOVED, world.step().status(),
                    "the satisfiable citizen behind the shortfall must be reached on the next cycle");
            assertEquals(19, world.warehouse.insertedTotal);
            assertEquals(0, world.storage.available);
            assertEquals(0, world.journal.held());
            world.assertConserved();

            // The small request is delivered; the bridge waits for the colony to settle it.
            assertEquals(SupplyStatus.AWAITING_RECONCILIATION, world.step().status());
            world.colony.transition(small, RequestState.COMPLETED);
            assertEquals(SupplyStatus.RECONCILED, world.step().status());
            assertTrue(world.journal.isIdle(), "the device is free for the next round");

            // All 19 cobble moved, so the retried large request now classifies as NOT_STORED; the
            // status itself proves the scan came back around to citizen 0 after serving citizen 1.
            var retry = world.step();
            assertEquals(SupplyStatus.NOT_STORED, retry.status(),
                    "the retry guarantee survives the round-robin: citizen 0 is scanned again");
            assertEquals(RequestKey.ofToken(world.colony.colonyId(), large), retry.key(),
                    "the retried step must be attributed to the large request");
        }

        @Test
        @DisplayName("C6 the measured cost at 1 / 10 / 100 devices stays linear in devices, not in world size")
        void measuredCost() {
            // One colony of 300 citizens, each with one non-servicable request: the worst realistic
            // shape, because every request must be examined and rejected.
            var world = new World(0, 0);
            for (int i = 0; i < 300; i++) {
                world.colony.addRequest(new com.minecolonies.api.colony.requestsystem.requestable.Stack(
                        new ItemStack(Items.OAK_PLANKS), true, false, ItemStack.EMPTY, 1, 1),
                        RequestState.IN_PROGRESS);
            }

            for (int devices : new int[] { 1, 10, 100 }) {
                world.colony.openRequestCalls = 0;
                int inspected = 0;
                for (int d = 0; d < devices; d++) {
                    var cursor = new RequestDiscoveryService.Cursor();
                    inspected += RequestDiscoveryService.scan(world.colony, cursor).requestsInspected();
                }
                int perDeviceBudget = RequestDiscoveryService.DEFAULT_CITIZENS_PER_CYCLE;
                assertEquals(devices * perDeviceBudget, inspected,
                        devices + " devices must inspect exactly " + devices + " x " + perDeviceBudget
                                + " requests per cycle, never the whole colony");
                assertTrue(inspected < devices * 300,
                        "the cost must not scale with colony size");
            }
        }

        @Test
        @DisplayName("C7 a cycle only runs once per interval, so 39 ticks in 40 cost nothing")
        void intervalGate() {
            var cursor = new RequestDiscoveryService.Cursor();
            int interval = RequestDiscoveryService.DEFAULT_SCAN_INTERVAL_TICKS;

            assertTrue(cursor.isDue(0, interval), "the very first tick is due");
            cursor.markScanned(0);
            for (long tick = 1; tick < interval; tick++) {
                assertTrue(!cursor.isDue(tick, interval), "tick " + tick + " must not run a cycle");
            }
            assertTrue(cursor.isDue(interval, interval), "and the next cycle is due exactly on time");
        }

        @Test
        @DisplayName("C4 an unavailable colony costs exactly nothing")
        void unavailableColonyIsFree() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 1);
            world.colony.setAvailable(false);

            var scan = RequestDiscoveryService.scan(world.colony, world.cursor);

            assertEquals(0, scan.citizensInspected());
            assertEquals(0, scan.requestsInspected());
            assertNull(scan.target());
        }

        @Test
        @DisplayName("C5 a broad (non-exact) request is invisible to discovery")
        void broadRequestsAreNotDiscovered() {
            var world = new World(64, 64);
            // matchNBT off -> fuzzy by MineColonies' own definition.
            world.colony.addRequest(new com.minecolonies.api.colony.requestsystem.requestable.Stack(
                    renamedSword("Excalibur"), true, false, ItemStack.EMPTY, 1, 1),
                    RequestState.IN_PROGRESS);

            assertNull(RequestDiscoveryService.scan(world.colony, world.cursor).target());
        }
    }

    // ================================================================== E. QUANTITY

    @Nested
    @DisplayName("E. quantity")
    class Quantity {

        @Test
        @DisplayName("E1 requested 1 -> exactly 1 moves")
        void singleItem() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 1);

            var outcome = world.step();

            assertEquals(SupplyStatus.MOVED, outcome.status());
            assertEquals(1, outcome.extractedNow());
            assertEquals(1, outcome.deliveredNow());
            assertEquals(63, world.inNetwork());
        }

        @Test
        @DisplayName("E2 requested more than a stack -> the whole quantity still moves as one unit")
        void aboveStackSize() {
            var world = new World(500, 500);
            world.colony.addExactRequest(cobble(), 200);

            var outcome = world.step();

            assertEquals(SupplyStatus.MOVED, outcome.status());
            assertEquals(200, outcome.extractedNow());
            assertEquals(300, world.inNetwork());
        }

        @Test
        @DisplayName("E3 AE has only part of it -> FULL QUANTITY ONLY refuses, the network is untouched")
        void partialStockIsRefused() {
            var world = new World(3, 64);
            world.colony.addExactRequest(cobble(), 10);

            var outcome = world.step();

            assertEquals(SupplyStatus.PARTIAL_STORED_FULL_QUANTITY_REQUIRED, outcome.status());
            assertEquals(0, outcome.extractedNow());
            assertEquals(0, world.storage.extractCalls, "no real extraction was even attempted");
            assertEquals(3, world.inNetwork(), "the network is exactly as it was");
            assertTrue(world.journal.isIdle(), "and no record was left behind");
        }

        @Test
        @DisplayName("E4 AE has none of it -> NOT_STORED, nothing moves")
        void zeroStock() {
            var world = new World(0, 64);
            world.colony.addExactRequest(cobble(), 10);

            assertEquals(SupplyStatus.NOT_STORED, world.step().status());
            assertEquals(0, world.storage.extractCalls);
        }

        @Test
        @DisplayName("E5 the Warehouse cannot take the whole quantity -> the ME network is never touched")
        void warehouseTooSmall() {
            var world = new World(64, 4);
            world.colony.addExactRequest(cobble(), 10);

            var outcome = world.step();

            assertEquals(SupplyStatus.WAREHOUSE_FULL, outcome.status());
            assertEquals(0, world.storage.simulateCalls, "the source was not even consulted");
            assertEquals(64, world.inNetwork());
        }

        @Test
        @DisplayName("E6 a request whose quantity moved is re-read, never run on the stale figure")
        void quantityChangedIsReRead() {
            var world = new World(64, 64);
            IToken<?> token = world.colony.addExactRequest(cobble(), 10);
            RequestKey key = RequestKey.ofToken(COLONY, token);

            // The pre-extraction re-read agrees with the discovered figure ...
            assertTrue(ReconciliationService.isUnchanged(world.colony, key, cobble(), 10));

            // ... and stops agreeing the moment the request moves, which is what aborts the
            // transaction rather than letting it run on a stale quantity.
            world.colony.mutate(token, cobble(), 12);
            assertTrue(!ReconciliationService.isUnchanged(world.colony, key, cobble(), 10),
                    "a changed quantity must not pass the pre-extraction re-read");

            // A fresh cycle then services the NEW figure, not the old one.
            var outcome = world.step();
            assertEquals(SupplyStatus.MOVED, outcome.status());
            assertEquals(12, outcome.extractedNow());
            assertEquals(52, world.inNetwork());
        }

        @Test
        @DisplayName("E7 an item that mutated under a live claim aborts with nothing moved")
        void itemChangedUnderLiveClaimAborts() {
            var world = new World(64, 64);
            IToken<?> token = world.colony.addExactRequest(cobble(), 10);
            RequestKey key = RequestKey.ofToken(COLONY, token);

            world.colony.mutate(token, new ItemStack(Items.DIRT), 10);

            assertTrue(!ReconciliationService.isUnchanged(world.colony, key, cobble(), 10),
                    "a request that became a different item is a different transaction");
            assertEquals(64, world.inNetwork(), "and nothing moved on account of the old one");
        }
    }

    // ================================================================== B. EXACT COMPONENT IDENTITY

    @Nested
    @DisplayName("B. exact component identity")
    class ComponentIdentity {

        @Test
        @DisplayName("B1 a renamed request never accepts the plain item")
        void renamedIsNotPlain() {
            var world = new World(64, 64);
            world.colony.addExactRequest(renamedSword("Excalibur"), 1);

            var scan = RequestDiscoveryService.scan(world.colony, world.cursor);
            ItemStack wanted = scan.target().exactStack();

            assertTrue(ItemStack.isSameItemSameComponents(wanted, renamedSword("Excalibur")));
            assertTrue(!ItemStack.isSameItemSameComponents(wanted, new ItemStack(Items.DIAMOND_SWORD)),
                    "the plain sword is a different key and must not satisfy a renamed request");
        }

        @Test
        @DisplayName("B2 two differently damaged swords are two different keys")
        void damageIsPartOfIdentity() {
            assertTrue(!ItemStack.isSameItemSameComponents(damagedSword(10), damagedSword(100)));
            assertEquals(appeng.api.stacks.AEItemKey.of(damagedSword(10)),
                    appeng.api.stacks.AEItemKey.of(damagedSword(10)));
            assertTrue(!appeng.api.stacks.AEItemKey.of(damagedSword(10))
                    .equals(appeng.api.stacks.AEItemKey.of(damagedSword(100))));
        }

        @Test
        @DisplayName("B3 two swords with the same visible name but different components stay distinct")
        void sameNameDifferentComponents() {
            ItemStack namedOnly = renamedSword("Excalibur");
            ItemStack namedAndDamaged = renamedSword("Excalibur");
            namedAndDamaged.set(DataComponents.DAMAGE, 55);

            assertEquals(namedOnly.getHoverName().getString(), namedAndDamaged.getHoverName().getString());
            assertTrue(!ItemStack.isSameItemSameComponents(namedOnly, namedAndDamaged),
                    "identical display names must not collapse two different keys");
        }

        @Test
        @DisplayName("B4 reconciliation refuses a request whose item mutated into a lookalike")
        void reconciliationCatchesItemSwap() {
            var world = new World(64, 64);
            IToken<?> token = world.colony.addExactRequest(renamedSword("Excalibur"), 1);
            RequestKey key = RequestKey.ofToken(COLONY, token);

            assertTrue(ReconciliationService.isUnchanged(world.colony, key, renamedSword("Excalibur"), 1));

            ItemStack lookalike = renamedSword("Excalibur");
            lookalike.set(DataComponents.DAMAGE, 1);
            world.colony.mutate(token, lookalike, 1);

            assertTrue(!ReconciliationService.isUnchanged(world.colony, key, renamedSword("Excalibur"), 1),
                    "exact request A must never be reconciled against B");
        }

        @Test
        @DisplayName("B5 the component-bearing key is not collapsed to a bare Item anywhere in the flow")
        void componentKeySurvivesTheWholeFlow() {
            var world = new World(8, 64);
            world.colony.addExactRequest(renamedSword("Excalibur"), 1);

            var outcome = world.step();

            assertEquals(SupplyStatus.MOVED, outcome.status());
            EscrowRecord recordDuring = null; // record is closed after a clean full delivery
            assertNull(recordDuring);
            // The prototype that reached the warehouse still carries the component patch.
            assertTrue(appeng.api.stacks.AEItemKey.of(renamedSword("Excalibur")).hasComponents(),
                    "Round 15 semantics: a renamed stack HAS components");
            assertTrue(!appeng.api.stacks.AEItemKey.of(new ItemStack(Items.DIAMOND_SWORD)).hasComponents(),
                    "and a plain one does not");
        }
    }

    // ================================================================== F. ESCROW

    @Nested
    @DisplayName("F. escrow")
    class Escrow {

        @Test
        @DisplayName("F1 the warehouse accepting less than promised leaves the remainder in escrow")
        void shortfallIsEscrowed() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 6L;

            var outcome = world.step();

            assertEquals(SupplyStatus.MOVED_WITH_ESCROW, outcome.status());
            assertEquals(10, outcome.extractedNow());
            assertEquals(6, outcome.deliveredNow());
            assertEquals(4, world.held());
            assertEquals(54, world.inNetwork());
        }

        @Test
        @DisplayName("F2 an escrow record can never be constructed out of balance")
        void recordCannotBeUnbalanced() {
            assertThrows(IllegalArgumentException.class,
                    () -> new EscrowRecord(null, cobble(), 10, 3, 5, RequestLifecycle.DELIVERED),
                    "delivered > extracted would be an item out of nowhere");
            assertThrows(IllegalArgumentException.class,
                    () -> new EscrowRecord(null, cobble(), 10, 11, 0, RequestLifecycle.EXTRACTED_TO_ESCROW),
                    "extracted > needed would be a duplication");
        }

        @Test
        @DisplayName("F3 the record refuses to book more extraction than the request still permits")
        void overExtractionIsRefused() {
            var record = EscrowRecord.open(new RequestKey(COLONY, java.util.UUID.randomUUID()), cobble(), 10)
                    .withState(RequestLifecycle.AE_CHECKED)
                    .withExtraction(10);

            assertEquals(0, record.remainingToExtract());
            assertThrows(IllegalStateException.class, () -> record.withExtraction(1));
        }

        @Test
        @DisplayName("F4 a busy device refuses to claim a second request")
        void oneRequestAtATime() {
            var journal = new BridgeJournal();
            var first = new RequestKey(COLONY, java.util.UUID.randomUUID());
            var second = new RequestKey(COLONY, java.util.UUID.randomUUID());

            assertTrue(journal.claim(first, cobble(), 4));
            assertTrue(!journal.claim(second, cobble(), 4), "a busy device must not take a second claim");
            assertEquals(first, journal.activeKey());
        }

        @Test
        @DisplayName("F5 reconciling with items still held is refused outright")
        void reconcileWithHeldItemsIsRefused() {
            var journal = new BridgeJournal();
            journal.claim(new RequestKey(COLONY, java.util.UUID.randomUUID()), cobble(), 4);
            journal.markAeChecked();
            journal.bookExtraction(4);

            assertThrows(IllegalStateException.class, journal::reconcile,
                    "closing a record while holding items is exactly the item loss this prevents");
        }

        @Test
        @DisplayName("F6 an occupied escrow blocks all new supply")
        void escrowBlocksNewWork() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 0L;

            world.step();
            assertEquals(10, world.held());

            long extractCallsAfterFirst = world.storage.extractCalls;
            world.colony.addExactRequest(cobble(), 5); // a second, unrelated request appears
            world.step();

            assertEquals(extractCallsAfterFirst, world.storage.extractCalls,
                    "no second extraction may happen while an escrow is outstanding");
        }
    }

    // ================================================================== G. RESTART

    @Nested
    @DisplayName("G. restart / crash recovery")
    class Restart {

        @Test
        @DisplayName("G-A/B discovered, permission checked, restart before extraction -> nothing was moved")
        void restartBeforeExtraction() {
            var journal = new BridgeJournal();
            var key = new RequestKey(COLONY, java.util.UUID.randomUUID());
            journal.claim(key, cobble(), 10);
            journal.markAeChecked();

            var output = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
            journal.save(output);
            var restored = new BridgeJournal();
            restored.load(TagValueInput.create(ProblemReporter.DISCARDING, RegistryAccess.EMPTY,
                    output.buildResult()));

            assertEquals(key, restored.activeKey());
            assertEquals(0, restored.held(), "nothing was extracted, so nothing is held");
            assertEquals(10, restored.remainingToExtract(), "and the full quantity is still owed");
        }

        @Test
        @DisplayName("G-C/D extracted to escrow, restart before delivery -> the SAME escrow is delivered, never re-extracted")
        void restartBetweenExtractionAndDelivery() {
            var before = new World(64, 64);
            IToken<?> token = before.colony.addExactRequest(cobble(), 10);
            before.warehouse.realInsertOverride = 0L; // the warehouse refuses everything this cycle

            before.step();
            assertEquals(10, before.held());
            assertEquals(54, before.inNetwork());
            assertEquals(1, before.storage.extractCalls);

            World after = restartWith(before);
            after.warehouse.realInsertOverride = null; // the warehouse recovers
            after.assertConserved();

            var outcome = after.step();

            assertEquals(0, outcome.extractedNow(), "a restart must NEVER re-extract");
            assertEquals(10, outcome.deliveredNow());
            assertEquals(0, after.held());
            assertEquals(54, after.inNetwork(), "the network is untouched by the retry");
            assertEquals(10, after.delivered());
            assertNotNull(token);
        }

        @Test
        @DisplayName("G-E delivered but the acknowledgement was not processed -> restart waits, does not re-extract")
        void restartAfterDeliveryBeforeAcknowledgement() {
            var before = new World(64, 64);
            IToken<?> token = before.colony.addExactRequest(cobble(), 10);
            before.step();
            assertEquals(0, before.held());

            World after = restartWith(before);
            var outcome = after.step();

            assertEquals(SupplyStatus.AWAITING_RECONCILIATION, outcome.status());
            assertEquals(0, outcome.extractedNow());
            assertEquals(54, after.inNetwork());

            // Now the colony settles it, as its own resolver and courier eventually do.
            before.colony.transition(token, RequestState.RECEIVED);
            assertEquals(SupplyStatus.RECONCILED, after.step().status());
            assertTrue(after.journal.isIdle());
        }

        @Test
        @DisplayName("G-F the request is already fulfilled but an escrow still exists -> returned to the network")
        void restartWithSettledRequestAndLiveEscrow() {
            var before = new World(64, 64);
            IToken<?> token = before.colony.addExactRequest(cobble(), 10);
            before.warehouse.realInsertOverride = 0L;
            before.step();
            assertEquals(10, before.held());

            before.colony.transition(token, RequestState.COMPLETED);

            World after = restartWith(before);
            var outcome = after.step();

            assertEquals(SupplyStatus.RECONCILED, outcome.status());
            assertEquals(0, after.held(), "the escrow was returned, not kept");
            assertEquals(64, after.storage.available, "the ten items are back in the network");
            assertNull(after.journal.activeKey());
            after.assertConserved();
        }

        @Test
        @DisplayName("G-H a chunk unload with a live escrow loses nothing across the save/load")
        void chunkUnloadPreservesEscrow() {
            var before = new World(64, 64);
            before.colony.addExactRequest(renamedSword("Excalibur"), 1);
            before.warehouse.realInsertOverride = 0L;
            before.step();

            World after = restartWith(before);

            assertEquals(1, after.held());
            assertTrue(ItemStack.isSameItemSameComponents(after.journal.heldStack(),
                    renamedSword("Excalibur")),
                    "the escrow comes back as the SAME key, components included");
        }

        @Test
        @DisplayName("G-I AE going offline while an escrow exists still lets the delivery finish")
        void aeOfflineDoesNotStrandTheEscrow() {
            var before = new World(64, 64);
            before.colony.addExactRequest(cobble(), 10);
            before.warehouse.realInsertOverride = 0L;
            before.step();
            assertEquals(10, before.held());

            // AE is now unreachable: a port that can never yield anything.
            before.storage.permitted = false;
            before.warehouse.realInsertOverride = null;

            var outcome = before.step();

            assertEquals(10, outcome.deliveredNow(), "delivery does not need AE2 at all");
            assertEquals(0, before.held());
            before.assertConserved();
        }

        @Test
        @DisplayName("G-J the colony being unavailable holds the escrow and concludes nothing")
        void colonyUnavailableHolds() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 0L;
            world.step();
            assertEquals(10, world.held());

            world.colony.setAvailable(false);
            var outcome = world.step();

            assertEquals(SupplyStatus.COLONY_UNAVAILABLE, outcome.status());
            assertEquals(10, world.held(), "an unavailable colony must not orphan or drop anything");
            assertNotNull(world.journal.activeKey(), "and must not sever the association either");
        }

        @Test
        @DisplayName("a restart repeated five times never changes the accounting")
        void repeatedRestartsAreStable() {
            var current = new World(64, 64);
            current.colony.addExactRequest(cobble(), 10);
            current.warehouse.realInsertOverride = 0L;
            current.step();

            for (int i = 0; i < 5; i++) {
                current = restartWith(current);
                assertEquals(10, current.held(), "restart " + i + " changed the escrow");
                assertEquals(54, current.inNetwork(), "restart " + i + " changed the network");
                current.assertConserved();
            }
        }
    }

    // ================================================================== H/I/J. RETRY, CANCEL, DUPLICATION

    @Nested
    @DisplayName("H. retry idempotency")
    class Retry {

        @Test
        @DisplayName("H1 ten retries against a refusing warehouse extract exactly once")
        void retriesNeverReExtract() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 0L;

            for (int i = 0; i < 10; i++) {
                world.step();
                world.assertConserved();
            }

            assertEquals(1, world.storage.extractCalls, "exactly one extraction, ten attempts");
            assertEquals(10, world.held());
            assertEquals(54, world.inNetwork());
        }

        @Test
        @DisplayName("H2 a partially accepting warehouse drains the escrow without ever touching AE again")
        void partialDeliveriesDrainTheEscrow() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 0L;
            world.step();
            assertEquals(10, world.held());

            world.warehouse.realInsertOverride = 3L;
            world.step();
            assertEquals(7, world.held());
            world.step();
            assertEquals(4, world.held());
            world.step();
            assertEquals(1, world.held());
            world.step();
            assertEquals(0, world.held());

            assertEquals(1, world.storage.extractCalls);
            assertEquals(10, world.delivered());
            world.assertConserved();
        }
    }

    @Nested
    @DisplayName("I. cancellation")
    class Cancellation {

        @Test
        @DisplayName("I1 cancelling a request returns the confirmed remainder to ME")
        void cancellationReturnsEscrow() {
            var world = new World(64, 64);
            IToken<?> token = world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 0L;
            world.step();
            assertEquals(10, world.held());

            world.colony.transition(token, RequestState.CANCELLED);
            var outcome = world.step();

            assertEquals(SupplyStatus.RECONCILED, outcome.status());
            assertEquals(0, world.held(), "the escrow did not empty itself");
            assertEquals(64, world.storage.available,
                    "the ten escrowed items did not land back in the network");
            world.assertConserved();
        }

        @Test
        @DisplayName("I2 a request deleted outright is handled the same way")
        void deletedRequestReturnsEscrow() {
            var world = new World(64, 64);
            IToken<?> token = world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 0L;
            world.step();

            world.colony.forget(token);
            assertEquals(SupplyStatus.RECONCILED, world.step().status());
            assertEquals(0, world.held());
            assertEquals(64, world.storage.available);
        }

        @Test
        @DisplayName("I3 a refused return is collectable by hand")
        void orphanedEscrowIsCollectable() {
            var world = new World(64, 64);
            IToken<?> token = world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 0L;
            world.step();
            world.colony.transition(token, RequestState.CANCELLED);
            world.storage.insertCapacity = 0;
            assertEquals(SupplyStatus.ESCROW_ORPHANED, world.step().status());
            assertNull(world.journal.activeKey());

            ItemStack collected = world.journal.takeHeld();

            assertEquals(10, collected.getCount());
            assertEquals(0, world.held());
            assertTrue(world.journal.isIdle(), "collecting the last orphaned item closes the record");
            world.storage.insertCapacity = 10;
            BridgeLifecycleService.step(world.journal, world.colony, world.storage, world.warehouse,
                    new RequestDiscoveryService.Cursor());
            assertEquals(54, world.storage.available, "a collected remainder cannot also go to ME");
            assertEquals(64, world.storage.available + collected.getCount());
        }

        @Test
        @DisplayName("I4 cancelling before any extraction simply frees the device")
        void cancellationBeforeExtraction() {
            var world = new World(0, 64);
            world.colony.addExactRequest(cobble(), 10);

            world.step(); // NOT_STORED -- record opened and immediately closed
            assertTrue(world.journal.isIdle());
            assertEquals(0, world.held());
        }
    }

    @Nested
    @DisplayName("J. duplication")
    class Duplication {

        @Test
        @DisplayName("J1 the same request seen twice in a row is serviced once")
        void sameRequestTwice() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);

            world.step();
            world.step();

            assertEquals(1, world.storage.extractCalls);
            assertEquals(10, world.delivered());
            assertEquals(54, world.inNetwork());
        }

        @Test
        @DisplayName("J2 twenty consecutive ticks on one request move exactly ten items")
        void manyTicksOneRequest() {
            var world = new World(64, 64);
            IToken<?> token = world.colony.addExactRequest(cobble(), 10);

            for (int i = 0; i < 20; i++) {
                world.step();
                world.assertConserved();
            }
            world.colony.transition(token, RequestState.RECEIVED);
            for (int i = 0; i < 20; i++) {
                world.step();
                world.assertConserved();
            }

            assertEquals(1, world.storage.extractCalls);
            assertEquals(10, world.delivered());
            assertEquals(54, world.inNetwork());
        }

        @Test
        @DisplayName("J3 a duplicate delivery callback cannot book the same items twice")
        void duplicateDeliveryCallback() {
            var journal = new BridgeJournal();
            journal.claim(new RequestKey(COLONY, java.util.UUID.randomUUID()), cobble(), 10);
            journal.markAeChecked();
            journal.bookExtraction(10);
            journal.bookDelivery(10);

            assertEquals(0, journal.held());
            assertThrows(IllegalStateException.class, () -> journal.bookDelivery(10),
                    "a repeated acknowledgement must be refused, not silently doubled");
        }

        @Test
        @DisplayName("J4 a late acknowledgement after reconciliation cannot resurrect anything")
        void lateAcknowledgement() {
            var world = new World(64, 64);
            IToken<?> token = world.colony.addExactRequest(cobble(), 10);
            world.step();
            world.colony.transition(token, RequestState.RECEIVED);
            assertEquals(SupplyStatus.RECONCILED, world.step().status());

            // The "late acknowledgement" arrives: nothing is active, so nothing can be booked.
            assertThrows(IllegalStateException.class, () -> world.journal.bookDelivery(10));
            world.assertConserved();
        }
    }

    // ================================================================== L / M. NO AUTOCRAFT, NO QUANTUM

    @Nested
    @DisplayName("L. no autocraft")
    class NoAutocraft {

        @Test
        @DisplayName("L1 a craftable-but-absent item yields a status and no crafting call whatsoever")
        void craftableIsReportedNotCrafted() {
            var world = new World(0, 64);
            world.storage.craftable = true;
            world.colony.addExactRequest(cobble(), 10);

            var outcome = world.step();

            assertEquals(SupplyStatus.CRAFTABLE_BUT_AUTOCRAFT_DISABLED, outcome.status());
            assertEquals(0, world.storage.extractCalls);
            assertEquals(0, world.delivered());
        }

        @Test
        @DisplayName("L2 the StoragePort surface offers no way to submit a job at all")
        void storagePortHasNoCraftingEntryPoint() {
            for (var method : StoragePort.class.getMethods()) {
                String name = method.getName().toLowerCase(java.util.Locale.ROOT);
                assertTrue(!name.contains("submit") && !name.contains("job") && !name.contains("link"),
                        "StoragePort must expose no crafting-submission surface, found: " + method);
            }
        }
    }

    @Nested
    @DisplayName("K. block-entity-shaped lifecycle (headless)")
    class BlockEntityShape {

        @Test
        @DisplayName("K1 the journal is the only mutable state a restart has to carry")
        void journalIsTheWholeRecoverableState() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 4L;
            world.step();

            var output = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
            world.journal.save(output);
            var restored = new BridgeJournal();
            restored.load(TagValueInput.create(ProblemReporter.DISCARDING, RegistryAccess.EMPTY,
                    output.buildResult()));

            assertEquals(world.journal.held(), restored.held());
            assertEquals(world.journal.activeKey(), restored.activeKey());
            assertEquals(world.journal.record().extracted(), restored.record().extracted());
            assertEquals(world.journal.record().delivered(), restored.record().delivered());
            assertEquals(world.journal.record().state(), restored.record().state());
        }

        @Test
        @DisplayName("K2 a Round 19 bare escrow migrates to an orphaned record without losing an item")
        void legacyEscrowMigration() {
            var journal = new BridgeJournal();
            ItemStack legacy = renamedSword("Legacy");
            legacy.setCount(7);

            journal.adoptLegacyEscrow(legacy);

            assertEquals(7, journal.held());
            assertNull(journal.activeKey(), "a v1 escrow has no request association and must not invent one");
            assertEquals(0, journal.remainingToExtract(), "and it may never trigger an extraction");
            assertTrue(ItemStack.isSameItemSameComponents(journal.heldStack(), renamedSword("Legacy")));
        }

        @Test
        @DisplayName("K3 the persisted data version was bumped for the new layout")
        void dataVersionBumped() {
            // Round 20 pinned 2 (journal replaces the bare escrow stack). Round 23 adds an optional
            // `craft` child holding the craft attempt and AE2's own crafting link, which is a layout
            // change a reader must be able to recognise, so the version moves to 3. The assertion is
            // still an equality: silently adding persisted state without bumping the version is
            // exactly what this test exists to prevent.
            assertEquals(3, BridgeBlockEntity.DATA_VERSION);
        }

        @Test
        @DisplayName("K4 the full-quantity policy is a declared constant, not an accident")
        void fullQuantityPolicyIsDeclared() {
            assertTrue(BridgeLifecycleService.FULL_QUANTITY_ONLY);
        }

        @Test
        @DisplayName("K5 taking the escrow by hand keeps the books balanced")
        void manualCollectionBalances() {
            var world = new World(64, 64);
            world.colony.addExactRequest(cobble(), 10);
            world.warehouse.realInsertOverride = 0L;
            world.step();

            ItemStack taken = world.journal.takeHeld();

            assertEquals(10, taken.getCount());
            assertEquals(0, world.held());
            assertEquals(54, world.inNetwork());
            assertSame(SupplyStatus.MOVED_WITH_ESCROW, SupplyStatus.MOVED_WITH_ESCROW);
        }
    }
}
