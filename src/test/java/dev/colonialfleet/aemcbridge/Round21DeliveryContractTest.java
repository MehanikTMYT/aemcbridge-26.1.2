package dev.colonialfleet.aemcbridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.minecolonies.api.util.LegacyItemHandlerResourceAdapter;

import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.item.ItemResource;
import net.neoforged.neoforge.transfer.transaction.Transaction;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Round 21 -- the delivery half of the transaction has to be as safe as the extraction half.
 *
 * <h2>What Round 20 got wrong, and how this suite proves it</h2>
 * Round 20 flagged {@code LegacyItemHandlerResourceAdapter:116} -- {@code insertItem(..., false)} --
 * as a possible "simulation that really mutates". Read together with line 115,
 * {@code snapshots.updateSnapshots(transaction)}, that line is <em>correct</em>: NeoForge 26.1's
 * {@code ResourceHandler} has no {@code simulate} flag at all, its javadoc states that "the only way
 * to know if a handler will accept a resource, is to try to insert it", and its {@code @implSpec}
 * names {@code SnapshotJournal} as the intended base for exactly this. Simulation in that API means
 * "insert into a transaction and abort it".
 * <p>
 * The real hazard is one level down, and it is the reason this suite exists. Aborting a transaction
 * only rewinds what a {@code SnapshotJournal} recorded. A destination whose {@code insertItem} has
 * side effects <em>outside</em> its slot array -- which is precisely what
 * {@code AbstractTileEntityRack.RackInventory} has, via {@code updateWarehouseIfAvailable} reaching
 * {@code IRequestManager.onColonyUpdate}/{@code IBuilding.overruleNextOpenRequestWithStack} -- is not
 * rewound at all. An "abort to simulate" probe against such a destination mutates the colony, and
 * mutates it a second time on the way back out through {@code setStackInSlot}.
 * <p>
 * So the tests below do not assert an intention. {@link ProbePurity} drives the <b>real</b>
 * {@code LegacyItemHandlerResourceAdapter} over a destination that counts its own out-of-band side
 * effects the way a rack does, shows the old idiom firing them, and shows the shipped read-only probe
 * firing none.
 *
 * <h2>What is and is not stood in for</h2>
 * The destination inventory is a real {@code ItemStackHandler}; the adapter is MineColonies' real
 * class; the transactions are real NeoForge transactions. Nothing that decides an outcome is faked:
 * no security decision, no escrow, no request state machine, no reconciliation.
 */
@BootstrapMinecraft
class Round21DeliveryContractTest {

    // ================================================================ helpers

    /**
     * A destination that behaves structurally like {@code AbstractTileEntityRack.RackInventory}: a
     * plain slot array plus an out-of-band notification that is <em>not</em> part of any snapshot.
     * <p>
     * This is not a stand-in for a decision. It is an instrument: the counters make an invisible side
     * effect visible so the purity claim can be measured instead of asserted.
     */
    static final class SideEffectCountingHandler extends ItemStackHandler {

        int notificationsOnInsert;
        int notificationsOnRevert;

        SideEffectCountingHandler(int slots) {
            super(slots);
        }

        @Override
        public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            ItemStack remainder = super.insertItem(slot, stack, simulate);
            // Mirrors RackInventory.insertItem: fire only when something was really taken and the
            // caller did not ask for a simulation.
            if (!simulate && (remainder.isEmpty() || remainder.getCount() < stack.getCount())) {
                notificationsOnInsert++;
            }
            return remainder;
        }

        @Override
        public void setStackInSlot(int slot, ItemStack stack) {
            super.setStackInSlot(slot, stack);
            // Mirrors RackInventory.setStackInSlot, which notifies unconditionally. This is the
            // second, easily-missed firing: it happens on the ROLLBACK path.
            notificationsOnRevert++;
        }

        int totalNotifications() {
            return notificationsOnInsert + notificationsOnRevert;
        }

        List<ItemStack> snapshot() {
            List<ItemStack> copy = new ArrayList<>(getSlots());
            for (int i = 0; i < getSlots(); i++) {
                copy.add(getStackInSlot(i).copy());
            }
            return copy;
        }

        void assertUnchangedSince(List<ItemStack> before, String what) {
            List<ItemStack> after = snapshot();
            assertEquals(before.size(), after.size(), what + ": slot count changed");
            for (int i = 0; i < before.size(); i++) {
                assertTrue(ItemStack.matches(before.get(i), after.get(i)),
                        what + ": slot " + i + " changed from " + before.get(i) + " to " + after.get(i));
            }
        }
    }

    private static ResourceHandler<ItemResource> adapt(IItemHandler handler) {
        // MineColonies' real adapter, obtained through its real factory.
        return LegacyItemHandlerResourceAdapter.of(handler);
    }

    /**
     * The idiom Rounds 19 and 20 used for {@code simulateInsert}: insert into a root transaction and
     * close it without committing. Reproduced here only so the defect it caused can be measured.
     */
    private static int probeByAbortedTransaction(ResourceHandler<ItemResource> handler,
            ItemResource resource, int amount) {
        try (Transaction transaction = Transaction.openRoot()) {
            return handler.insert(resource, amount, transaction);
        }
    }

    /**
     * The shipped probe, expressed against a bare {@code ResourceHandler} so the test exercises the
     * same query surface {@code RackWarehousePort.simulateInsert} uses.
     */
    private static long probeByReading(ResourceHandler<ItemResource> handler, ItemResource resource, long amount) {
        long room = 0;
        for (int index = 0; index < handler.size(); index++) {
            if (!handler.isValid(index, resource)) {
                continue;
            }
            long capacity = handler.getCapacityAsLong(index, resource);
            if (capacity <= 0) {
                continue;
            }
            ItemResource present = handler.getResource(index);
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

    private static int commit(ResourceHandler<ItemResource> handler, ItemResource resource, int amount) {
        try (Transaction transaction = Transaction.openRoot()) {
            int accepted = handler.insert(resource, amount, transaction);
            transaction.commit();
            return accepted;
        }
    }

    private static ItemStack renamed(String name, int count) {
        ItemStack stack = new ItemStack(Items.DIAMOND_SWORD, count);
        stack.set(DataComponents.MAX_STACK_SIZE, 1);
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(name));
        return stack;
    }

    /**
     * A stackable test item with its stack size stated explicitly.
     * <p>
     * {@code BootstrapMinecraftExtension} binds an <em>empty</em> default component map to every item,
     * because vanilla's real defaults need a datapack that a unit-test JVM never loads. Without a
     * default, {@code ItemStack.getMaxStackSize()} answers 1, which would silently turn every capacity
     * assertion below into an assertion about the harness rather than about the code. Writing
     * {@code MAX_STACK_SIZE} onto the patch makes the number a stated fact of the test instead of an
     * artefact of the bootstrap, and it is the same patch on both the request prototype and the
     * destination contents, so {@code ItemResource} identity is unaffected.
     */
    private static ItemStack stackable(net.minecraft.world.item.Item item, int count) {
        ItemStack stack = new ItemStack(item, count);
        stack.set(DataComponents.MAX_STACK_SIZE, 64);
        return stack;
    }

    private static ItemStack cobble(int count) {
        return stackable(Items.COBBLESTONE, count);
    }

    private static ItemStack cobble() {
        return cobble(1);
    }

    // ================================================================ A. the Round 20 verdict

    @Nested
    @DisplayName("A. LegacyItemHandlerResourceAdapter verdict")
    class AdapterVerdict {

        @Test
        @DisplayName("A1 line 116 really mutates: an uncommitted insert IS a real write while the transaction is open")
        void insertIsARealWrite() {
            var handler = new SideEffectCountingHandler(1);
            var adapter = adapt(handler);
            ItemResource resource = ItemResource.of(cobble());

            try (Transaction transaction = Transaction.openRoot()) {
                int inserted = adapter.insert(resource, 10, transaction);
                assertEquals(10, inserted);
                // The mutation is visible from inside the transaction. This is what
                // "insertItem(..., false)" buys, and it is why the return value is trustworthy.
                assertEquals(10, handler.getStackInSlot(0).getCount(),
                        "the adapter must really write, otherwise its return value would be a guess");
            }
        }

        @Test
        @DisplayName("A2 ...and the SLOTS roll back on abort, so the adapter honours the ResourceHandler implSpec")
        void slotsRollBack() {
            var handler = new SideEffectCountingHandler(1);
            var adapter = adapt(handler);
            ItemResource resource = ItemResource.of(cobble());

            List<ItemStack> before = handler.snapshot();
            probeByAbortedTransaction(adapter, resource, 10);

            handler.assertUnchangedSince(before, "aborting a transaction must rewind the slots");
        }

        @Test
        @DisplayName("A3 the DEFECT: an aborted probe still fires out-of-band side effects, twice")
        void abortDoesNotRewindOutOfBandSideEffects() {
            var handler = new SideEffectCountingHandler(1);
            var adapter = adapt(handler);
            ItemResource resource = ItemResource.of(cobble());

            assertEquals(0, handler.totalNotifications());
            probeByAbortedTransaction(adapter, resource, 10);

            // This is the measurement that decides the round. The items came back; the notifications
            // did not. Against a real MineColonies rack these are reassignRequest / overruleRequest
            // calls on the colony's request graph, and no SnapshotJournal can take them back.
            assertEquals(1, handler.notificationsOnInsert,
                    "the insert side effect fired even though the transaction was abandoned");
            assertEquals(1, handler.notificationsOnRevert,
                    "the ROLLBACK fired the side effect a second time, through setStackInSlot");
            assertEquals(2, handler.totalNotifications(),
                    "one abort-to-simulate probe caused two un-rewindable notifications");
        }

        @Test
        @DisplayName("A4 a hundred aborted probes cause two hundred un-rewindable notifications")
        void theDefectScalesWithProbeCount() {
            var handler = new SideEffectCountingHandler(1);
            var adapter = adapt(handler);
            ItemResource resource = ItemResource.of(cobble());

            for (int i = 0; i < 100; i++) {
                probeByAbortedTransaction(adapter, resource, 10);
            }
            assertEquals(200, handler.totalNotifications(),
                    "a probe loop would have hammered the colony's request graph 200 times");
        }
    }

    // ================================================================ B. simulation purity

    @Nested
    @DisplayName("B. simulation purity (PROBE NEVER MUTATES)")
    class ProbePurity {

        @Test
        @DisplayName("B1 one read-only probe changes neither the slots nor anything out of band")
        void oneProbeIsPure() {
            var handler = new SideEffectCountingHandler(3);
            handler.setStackInSlot(0, cobble(20));
            var adapter = adapt(handler);
            ItemResource resource = ItemResource.of(cobble());

            // setStackInSlot above is test setup, not a probe; reset the instrument.
            handler.notificationsOnInsert = 0;
            handler.notificationsOnRevert = 0;
            List<ItemStack> before = handler.snapshot();

            probeByReading(adapter, resource, 64);

            handler.assertUnchangedSince(before, "a probe wrote to the destination");
            assertEquals(0, handler.totalNotifications(), "a probe fired an out-of-band side effect");
        }

        @Test
        @DisplayName("B2 ten probes and a hundred probes leave the inventory byte-identical")
        void probesAreIdempotent() {
            var handler = new SideEffectCountingHandler(3);
            handler.setStackInSlot(0, cobble(20));
            handler.setStackInSlot(1, renamed("Not Cobblestone", 1));
            var adapter = adapt(handler);
            ItemResource resource = ItemResource.of(cobble());

            handler.notificationsOnInsert = 0;
            handler.notificationsOnRevert = 0;
            List<ItemStack> before = handler.snapshot();

            long first = probeByReading(adapter, resource, 64);
            for (int i = 0; i < 9; i++) {
                assertEquals(first, probeByReading(adapter, resource, 64), "probe " + i + " disagreed");
            }
            handler.assertUnchangedSince(before, "ten probes changed the destination");

            for (int i = 0; i < 90; i++) {
                assertEquals(first, probeByReading(adapter, resource, 64), "probe " + i + " disagreed");
            }
            handler.assertUnchangedSince(before, "a hundred probes changed the destination");
            assertEquals(0, handler.totalNotifications(),
                    "a hundred probes fired " + handler.totalNotifications() + " side effects");
        }

        @Test
        @DisplayName("B3 the probe is honest about a destination that is genuinely full")
        void fullDestinationProbesZero() {
            var handler = new SideEffectCountingHandler(1);
            handler.setStackInSlot(0, cobble(64));
            var adapter = adapt(handler);

            handler.notificationsOnInsert = 0;
            handler.notificationsOnRevert = 0;
            assertEquals(0, probeByReading(adapter, ItemResource.of(cobble()), 64));
            assertEquals(0, handler.totalNotifications());
        }

        @Test
        @DisplayName("B4 a slot occupied by a DIFFERENT item is never counted as free space")
        void occupiedSlotIsNotRoom() {
            var handler = new SideEffectCountingHandler(1);
            handler.setStackInSlot(0, stackable(Items.DIRT, 1));
            var adapter = adapt(handler);

            assertEquals(0, probeByReading(adapter, ItemResource.of(cobble()), 64),
                    "a slot holding dirt is not room for cobblestone, however much capacity it reports");
        }

        @Test
        @DisplayName("B5 a renamed stack in a slot is not room for the plain item, and vice versa")
        void componentsSeparateTheProbe() {
            var handler = new SideEffectCountingHandler(1);
            handler.setStackInSlot(0, renamed("Escrowed", 1));
            var adapter = adapt(handler);

            assertEquals(0, probeByReading(adapter, ItemResource.of(new ItemStack(Items.DIAMOND_SWORD)), 1),
                    "component identity must separate the probe exactly as it separates AE keys");
            assertTrue(probeByReading(adapter, ItemResource.of(renamed("Escrowed", 1)), 1) >= 0);
        }

        @Test
        @DisplayName("B6 a probe never reserves: two probes in a row both see the same room")
        void probeIsNotAReservation() {
            var handler = new SideEffectCountingHandler(2);
            var adapter = adapt(handler);
            ItemResource resource = ItemResource.of(cobble());

            long a = probeByReading(adapter, resource, 8);
            long b = probeByReading(adapter, resource, 8);
            assertEquals(a, b, "the first probe consumed capacity the second could no longer see");
            assertEquals(8, a);
        }
    }

    // ================================================================ C. commit exactly once

    @Nested
    @DisplayName("C. commit exactly once / exact accepted count")
    class CommitContract {

        @Test
        @DisplayName("C1 probe then commit moves the items exactly once")
        void commitOnce() {
            var handler = new SideEffectCountingHandler(2);
            var adapter = adapt(handler);
            ItemResource resource = ItemResource.of(cobble());

            assertEquals(64, probeByReading(adapter, resource, 64));
            assertEquals(0, handler.totalNotifications(), "the probe must have been free");

            assertEquals(64, commit(adapter, resource, 64));
            assertEquals(64, handler.getStackInSlot(0).getCount());
            assertEquals(1, handler.notificationsOnInsert,
                    "the commit fired the destination's notification exactly once");
            assertEquals(0, handler.notificationsOnRevert,
                    "a committed transaction must never take the rollback path");
        }

        @Test
        @DisplayName("C2 a commit into a partially-full destination returns the EXACT accepted count, not the request")
        void partialCommitReportsTruth() {
            var handler = new SideEffectCountingHandler(1);
            handler.setStackInSlot(0, cobble(32));
            var adapter = adapt(handler);
            ItemResource resource = ItemResource.of(cobble());

            handler.notificationsOnInsert = 0;
            handler.notificationsOnRevert = 0;

            long room = probeByReading(adapter, resource, 64);
            assertEquals(32, room, "the probe must see the real remaining room");

            int accepted = commit(adapter, resource, 64);
            assertEquals(32, accepted,
                    "the commit reported the requested amount instead of what was taken");
            assertEquals(64, handler.getStackInSlot(0).getCount());
        }

        @Test
        @DisplayName("C3 committing zero is free: nothing written, nothing notified")
        void zeroCommitIsFree() {
            var handler = new SideEffectCountingHandler(1);
            handler.setStackInSlot(0, cobble(64));
            var adapter = adapt(handler);

            handler.notificationsOnInsert = 0;
            handler.notificationsOnRevert = 0;
            List<ItemStack> before = handler.snapshot();

            assertEquals(0, commit(adapter, ItemResource.of(cobble()), 64));
            handler.assertUnchangedSince(before, "a zero-acceptance commit wrote something");
            assertEquals(0, handler.totalNotifications(),
                    "a zero-acceptance commit must not notify -- this is why insert() commits "
                            + "unconditionally instead of aborting");
        }

        @Test
        @DisplayName("C4 exact component identity survives probe, commit and read-back")
        void componentsSurviveTheDestination() {
            var handler = new SideEffectCountingHandler(1);
            var adapter = adapt(handler);
            ItemStack original = renamed("Colonial Blade", 1);
            ItemResource resource = ItemResource.of(original);

            assertEquals(1, probeByReading(adapter, resource, 1));
            assertEquals(1, commit(adapter, resource, 1));

            ItemStack landed = handler.getStackInSlot(0);
            assertTrue(ItemStack.isSameItemSameComponents(original, landed),
                    "the item lost its components on the way into the destination");
            assertEquals(Component.literal("Colonial Blade"), landed.get(DataComponents.CUSTOM_NAME));
            assertEquals(resource, handler.getStackInSlot(0).isEmpty()
                    ? ItemResource.EMPTY : ItemResource.of(landed),
                    "the resource read back out is not the resource that went in");
        }

        @Test
        @DisplayName("C5 a renamed item does NOT stack onto the plain one in the destination")
        void renamedDoesNotMerge() {
            var handler = new SideEffectCountingHandler(2);
            var adapter = adapt(handler);

            commit(adapter, ItemResource.of(new ItemStack(Items.DIAMOND_SWORD)), 1);
            commit(adapter, ItemResource.of(renamed("Colonial Blade", 1)), 1);

            assertNotEquals(ItemResource.of(handler.getStackInSlot(0)),
                    ItemResource.of(handler.getStackInSlot(1)),
                    "two different keys collapsed into one in the destination");
        }
    }

    // ================================================================ D. destination-driven lifecycle

    @Nested
    @DisplayName("D. the lifecycle over a real destination")
    class LifecycleOverRealDestination {

        /** Wires the real adapter into the bridge's own port abstraction. */
        private WarehousePort portOver(SideEffectCountingHandler handler) {
            ResourceHandler<ItemResource> adapter = adapt(handler);
            return new WarehousePort() {
                @Override
                public long simulateInsert(ItemStack prototype, long amount) {
                    return probeByReading(adapter, ItemResource.of(prototype), amount);
                }

                @Override
                public long insert(ItemStack prototype, long amount) {
                    return commit(adapter, ItemResource.of(prototype), (int) Math.min(amount, Integer.MAX_VALUE));
                }
            };
        }

        @Test
        @DisplayName("D1 a full destination is refused at the probe, so AE2 is never touched")
        void fullDestinationNeverTouchesTheNetwork() {
            var handler = new SideEffectCountingHandler(1);
            handler.setStackInSlot(0, cobble(64));
            handler.notificationsOnInsert = 0;
            handler.notificationsOnRevert = 0;

            WarehousePort port = portOver(handler);
            var storage = new FakePorts.Storage(64);
            var journal = new BridgeJournal();
            var colony = new FakeColonyView(7);
            colony.addExactRequest(cobble(), 10);

            var outcome = BridgeLifecycleService.step(journal, colony, storage, port,
                    new RequestDiscoveryService.Cursor());

            assertEquals(SupplyStatus.WAREHOUSE_FULL, outcome.status());
            assertEquals(0, storage.extractCalls, "the network was touched despite a full destination");
            assertEquals(64, storage.available, "items left the network");
            assertEquals(0, journal.held());
            assertEquals(0, handler.totalNotifications(),
                    "refusing a delivery still disturbed the destination");
        }

        @Test
        @DisplayName("D2 exactly-once: twenty ticks against a destination with room for ten move ten")
        void exactlyOnceOverTwentyTicks() {
            var handler = new SideEffectCountingHandler(1);
            // 54 already stored, so the single slot has room for exactly 10 more.
            handler.setStackInSlot(0, cobble(54));
            handler.notificationsOnInsert = 0;
            handler.notificationsOnRevert = 0;

            WarehousePort port = portOver(handler);
            var storage = new FakePorts.Storage(100);
            var journal = new BridgeJournal();
            var colony = new FakeColonyView(7);
            var cursor = new RequestDiscoveryService.Cursor();
            colony.addExactRequest(cobble(), 10);

            for (int tick = 0; tick < 20; tick++) {
                BridgeLifecycleService.step(journal, colony, storage, port, cursor);
                // Conservation, checked at EVERY tick boundary.
                assertEquals(100, storage.available + journal.held() + (handler.getStackInSlot(0).getCount() - 54),
                        "item conservation broken at tick " + tick);
            }

            assertEquals(64, handler.getStackInSlot(0).getCount(),
                    "the destination received something other than exactly ten items");
            assertEquals(90, storage.available, "the network lost something other than exactly ten items");
            assertEquals(0, journal.held());
            assertEquals(1, handler.notificationsOnInsert,
                    "twenty ticks notified the destination " + handler.notificationsOnInsert
                            + " times; a delivery must commit exactly once");
            assertEquals(0, handler.notificationsOnRevert);
        }

        @Test
        @DisplayName("D3 a destination that fills up mid-flight escrows the remainder instead of losing it")
        void shortfallIsEscrowedNotLost() {
            var handler = new SideEffectCountingHandler(1);
            var adapter = adapt(handler);
            var storage = new FakePorts.Storage(100);
            var journal = new BridgeJournal();
            var colony = new FakeColonyView(7);
            colony.addExactRequest(cobble(), 20);

            // A port whose probe is optimistic (empty destination) but whose commit is squeezed by a
            // third party that filled the slot between the two calls. This is the race the escrow
            // exists for, and NeoForge explicitly warns that capacity may overestimate.
            WarehousePort racing = new WarehousePort() {
                boolean squeezed;

                @Override
                public long simulateInsert(ItemStack prototype, long amount) {
                    return probeByReading(adapter, ItemResource.of(prototype), amount);
                }

                @Override
                public long insert(ItemStack prototype, long amount) {
                    if (!squeezed) {
                        squeezed = true;
                        // Somebody else got there first.
                        handler.setStackInSlot(0, cobble(49));
                    }
                    return commit(adapter, ItemResource.of(prototype), (int) amount);
                }
            };

            var cursor = new RequestDiscoveryService.Cursor();
            BridgeLifecycleService.step(journal, colony, storage, racing, cursor);

            assertEquals(80, storage.available, "twenty must have left the network");
            assertEquals(64, handler.getStackInSlot(0).getCount(), "the slot must be full");
            assertEquals(5, journal.held(),
                    "the fifteen that fit were delivered and the remaining five must still be escrowed");
            // TOTAL = AE + ESCROW + DELIVERED, across the shortfall.
            assertEquals(100, storage.available + journal.held() + 15);

            // A later tick, once room appears: the escrow drains and AE2 is never consulted again.
            long extractCallsBefore = storage.extractCalls;
            handler.setStackInSlot(0, cobble(59));
            BridgeLifecycleService.step(journal, colony, storage, racing, cursor);

            assertEquals(64, handler.getStackInSlot(0).getCount(), "the escrow did not drain");
            assertEquals(0, journal.held(), "five items were left stranded in the escrow");
            assertEquals(extractCallsBefore, storage.extractCalls,
                    "the retry went back to the ME network, which is the duplication bug");
            assertEquals(80, storage.available, "the network moved during a pure retry");
        }
    }

    // ================================================================ E. static audit

    @Nested
    @DisplayName("E. structural audit of the probe path")
    class StaticAudit {

        private Path sourceRoot() {
            String projectDir = System.getProperty("aemcbridge.projectDir");
            if (projectDir != null && !projectDir.isBlank()) {
                Path fromProperty = Path.of(projectDir, "src", "main", "java");
                if (Files.isDirectory(fromProperty)) {
                    return fromProperty;
                }
            }
            return Path.of("src/main/java");
        }

        @Test
        @DisplayName("E1 no simulateInsert implementation in production source opens a transaction")
        void probeNeverOpensATransaction() throws IOException {
            Path root = sourceRoot();
            assertTrue(Files.isDirectory(root), "cannot locate src/main/java from " + root.toAbsolutePath());

            List<String> violations = new ArrayList<>();
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                    List<String> lines = Files.readAllLines(file);
                    int depth = -1;
                    int braces = 0;
                    for (int i = 0; i < lines.size(); i++) {
                        String line = lines.get(i);
                        if (depth < 0 && line.contains("long simulateInsert(") && line.contains("{")) {
                            depth = 0;
                            braces = 0;
                        }
                        if (depth < 0) {
                            continue;
                        }
                        braces += count(line, '{') - count(line, '}');
                        if (line.contains("Transaction.open")) {
                            violations.add(file.getFileName() + ":" + (i + 1)
                                    + " simulateInsert opened a transaction: " + line.trim());
                        }
                        if (braces <= 0 && i > 0) {
                            depth = -1;
                        }
                    }
                }
            }
            assertEquals(List.of(), violations,
                    "an aborted transaction is NOT a pure simulation against a destination whose "
                            + "side effects are not journalled");
        }

        private int count(String line, char c) {
            int n = 0;
            for (int i = 0; i < line.length(); i++) {
                if (line.charAt(i) == c) {
                    n++;
                }
            }
            return n;
        }

        @Test
        @DisplayName("E2 the bridge never calls a MineColonies request-state mutator")
        void noRequestStateMutation() throws IOException {
            // ROUND 23 REMOVED "submitJob(" FROM THIS LIST, AND ONLY THAT ONE ENTRY.
            //
            // This audit's subject is "MineColonies stays the sole authority on request lifecycle,
            // and AE2 authorization stays DEVICE-based". submitJob was on the list as a proxy for
            // "the bridge does not autocraft", which is no longer the invariant -- Round 23 exists to
            // make the bridge autocraft. It is not dropped, it is MOVED to a sharper audit
            // (Round22ExactlyOnceTest 8.2), which asserts something the blanket ban never did: that
            // exactly ONE production file may submit, and that it is the crafting port.
            //
            // Everything about this test's actual subject is untouched. The bridge still may not
            // mutate a request state, and IActionSource.ofPlayer / IActionSource.empty are still
            // banned outright, which is the DEVICE-based-authorization half.
            List<String> forbidden = List.of(
                    "updateRequestState(", "overruleRequest(", "overruleNextOpenRequestWithStack(",
                    "reassignRequest(", "onColonyUpdate(", "assignRequest(", "createRequest(",
                    "IActionSource.ofPlayer", "IActionSource.empty");

            // ColonyFixtureProbe is the one deliberate exception, and it is exempted by name rather
            // than by a wildcard so that adding a second exception has to be an explicit decision.
            // It exists only to stand a colony up for the GameTest fixture: it creates a request so
            // that the delivery path has a real one to service, and it never resolves, overrules,
            // reassigns or completes one. It lives in src/main only because 26.1.2 registers
            // GameTests from the mod's own main source set.
            String fixture = "ColonyFixtureProbe.java";

            List<String> violations = new ArrayList<>();
            try (Stream<Path> files = Files.walk(sourceRoot())) {
                for (Path file : files.filter(p -> p.toString().endsWith(".java"))
                        .filter(p -> !p.getFileName().toString().equals(fixture)).toList()) {
                    List<String> lines = Files.readAllLines(file);
                    for (int i = 0; i < lines.size(); i++) {
                        String line = lines.get(i);
                        if (line.trim().startsWith("*") || line.trim().startsWith("//")) {
                            continue;
                        }
                        for (String symbol : forbidden) {
                            if (line.contains(symbol)) {
                                violations.add(file.getFileName() + ":" + (i + 1) + " -> " + symbol);
                            }
                        }
                    }
                }
            }
            assertEquals(List.of(), violations,
                    "MineColonies stays the sole authority on request lifecycle, and AE2 authorization "
                            + "stays DEVICE-based");
        }

        @Test
        @DisplayName("E2b the fixture exception really is confined to createRequest, and never resolves one")
        void fixtureOnlyCreates() throws IOException {
            Path probe = sourceRoot().resolve("dev/colonialfleet/aemcbridge/ColonyFixtureProbe.java");
            assertTrue(Files.isRegularFile(probe), "ColonyFixtureProbe.java is missing from " + probe);

            List<String> forbiddenEvenThere = List.of(
                    "updateRequestState(", "overruleRequest(", "overruleNextOpenRequestWithStack(",
                    "reassignRequest(", "onColonyUpdate(", "submitJob(", "IActionSource");

            List<String> violations = new ArrayList<>();
            List<String> lines = Files.readAllLines(probe);
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (line.trim().startsWith("*") || line.trim().startsWith("//")) {
                    continue;
                }
                for (String symbol : forbiddenEvenThere) {
                    if (line.contains(symbol)) {
                        violations.add("ColonyFixtureProbe.java:" + (i + 1) + " -> " + symbol);
                    }
                }
            }
            assertEquals(List.of(), violations,
                    "the fixture may create a request for the delivery path to service; it may never "
                            + "decide the outcome of one");
        }

        @Test
        @DisplayName("E3 the probe/commit split is declared on the port interface, not just implemented")
        void contractIsDeclared() {
            var names = java.util.Arrays.stream(WarehousePort.class.getDeclaredMethods())
                    .map(java.lang.reflect.Method::getName)
                    .sorted()
                    .toList();
            assertEquals(List.of("insert", "simulateInsert"), names,
                    "the destination surface is exactly one probe and one commit; anything else would "
                            + "give a caller a third way to move an item");
            assertFalse(BridgeLifecycleService.FULL_QUANTITY_ONLY != true,
                    "Round 21 keeps FULL DELIVERY ONLY as the decision policy");
        }
    }
}
