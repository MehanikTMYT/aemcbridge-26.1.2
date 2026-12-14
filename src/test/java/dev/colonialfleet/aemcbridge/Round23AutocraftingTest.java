package dev.colonialfleet.aemcbridge;

import appeng.api.networking.crafting.CraftingSubmitErrorCode;
import appeng.api.stacks.AEItemKey;

import net.minecraft.core.component.DataComponents;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;

import com.minecolonies.api.colony.requestsystem.request.RequestState;
import com.minecolonies.api.colony.requestsystem.token.IToken;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ROUND 23 -- the autocrafting attempt lifecycle.
 *
 * <h2>What these tests are for, and what they deliberately are not</h2>
 * They pin the bridge's own decision machine: when an attempt may be opened, what it targets, what
 * survives a restart, and above all what makes a second {@code submitJob} impossible. The AE2 side is
 * a {@link FakeCrafting} that reports observations (is there a pattern, is a CPU busy, what did the
 * submission answer) -- never a decision.
 * <p>
 * The real AE2 side is proved elsewhere and on purpose: the {@code CRAFT}/{@code EXTRACT} matrix runs
 * against the real {@code SecurityService} in {@code BridgeSecurityMatrixTest}, and the whole path --
 * real grid, real crafting CPU, real pattern provider, real molecular assembler, real encoded
 * pattern, real DEVICE principal, real colony -- runs in {@code BridgePhysicalGameTest}.
 */
@BootstrapMinecraft
class Round23AutocraftingTest {

    // ================================================================ harness

    /**
     * One device, one colony, one AE network, driven a step at a time.
     * <p>
     * It drives the SHIPPED entry point ({@code BridgeLifecycleService.stepWithCrafting}), so the
     * ordering under test is the ordering the server tick uses -- delivery first, crafting second --
     * and not an ordering the test invented.
     */
    static final class World {
        final FakeColonyView colony = new FakeColonyView(7);
        final FakePorts.Storage storage;
        final FakePorts.Warehouse warehouse;
        final FakeCrafting crafting = new FakeCrafting();
        final BridgeJournal journal = new BridgeJournal();
        final CraftJournal craft = new CraftJournal();
        final RequestDiscoveryService.Cursor cursor = new RequestDiscoveryService.Cursor();

        int journalPersists;
        int craftPersists;

        World(long stored, long warehouseCapacity) {
            this.storage = new FakePorts.Storage(stored);
            this.warehouse = new FakePorts.Warehouse(warehouseCapacity);
            journal.setDurability(() -> journalPersists++);
            craft.setDurability(() -> craftPersists++);
        }

        BridgeLifecycleService.CombinedOutcome step() {
            return BridgeLifecycleService.stepWithCrafting(journal, craft, colony, storage, crafting,
                    warehouse, cursor);
        }

        /** A step taken with no grid at all, which is what an offline network looks like. */
        BridgeLifecycleService.CombinedOutcome stepWithoutGrid() {
            return BridgeLifecycleService.stepWithCrafting(journal, craft, colony, storage, null,
                    warehouse, cursor);
        }

        SupplyStatus stepN(int n) {
            SupplyStatus last = null;
            for (int i = 0; i < n; i++) {
                last = step().status();
            }
            return last;
        }

        /**
         * A genuine persistence round trip: serialise, throw the object away, rebuild from the bytes.
         * Never {@code save()} followed by continuing to use the same instance.
         */
        CraftJournal reborn() {
            var out = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
            craft.save(out);
            var fresh = new CraftJournal();
            fresh.load(TagValueInput.create(ProblemReporter.DISCARDING,
                    net.minecraft.core.RegistryAccess.EMPTY, out.buildResult()),
                    NULL_REQUESTER);
            return fresh;
        }
    }

    /**
     * A requester that owns nothing. Load only needs it to bind a rebuilt link to; every decision the
     * rebuilt journal makes is made by the production {@code CraftJournal}, not by this.
     */
    private static final appeng.api.networking.crafting.ICraftingRequester NULL_REQUESTER =
            new appeng.api.networking.crafting.ICraftingRequester() {
                @Override
                public com.google.common.collect.ImmutableSet<
                        appeng.api.networking.crafting.ICraftingLink> getRequestedJobs() {
                    return com.google.common.collect.ImmutableSet.of();
                }

                @Override
                public long insertCraftedItems(appeng.api.networking.crafting.ICraftingLink link,
                        appeng.api.stacks.AEKey what, long amount,
                        appeng.api.config.Actionable mode) {
                    return 0;
                }

                @Override
                public void jobStateChange(appeng.api.networking.crafting.ICraftingLink link) {
                }

                @Override
                public appeng.api.networking.IGridNode getActionableNode() {
                    return null;
                }
            };

    private static ItemStack cobble() {
        return new ItemStack(Items.COBBLESTONE);
    }

    private static ItemStack stairs() {
        return new ItemStack(Items.COBBLESTONE_STAIRS);
    }

    private static ItemStack named(String name) {
        ItemStack stack = new ItemStack(Items.DIAMOND_SWORD);
        stack.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal(name));
        return stack;
    }

    private static AEItemKey key(ItemStack stack) {
        return AEItemKey.of(stack);
    }

    /** A world with a request for {@code count} of {@code want} that the network cannot serve. */
    private static World shortWorld(ItemStack want, int count, long stored) {
        World world = new World(stored, 512);
        world.colony.addExactRequest(want, count);
        world.crafting.craftable.add(key(want));
        return world;
    }

    // ================================================================ 1. stored stock first

    @Nested
    @DisplayName("1. stored stock always wins")
    class StoredStockFirst {

        @Test
        @DisplayName("1.1 a request stock can cover never reaches the crafting service at all")
        void noCraftWhenStocked() {
            World world = new World(64, 512);
            world.colony.addExactRequest(cobble(), 10);
            world.crafting.craftable.add(key(cobble()));

            var outcome = world.step();

            assertEquals(10, outcome.delivery().deliveredNow(), "stock should have served it");
            assertEquals(0, world.crafting.calculationsStarted,
                    "a request that stored stock covered started a crafting calculation anyway");
            assertEquals(0, world.crafting.submitsAttempted);
            assertNull(world.craft.attempt(), "an attempt was opened for a fully-stocked request");
        }

        @Test
        @DisplayName("1.2 with partial stock the craft target is the SHORTFALL, never the whole request")
        void craftsOnlyTheShortfall() {
            // requested 12, stored 5 -> the craft target must be 7.
            World world = shortWorld(cobble(), 12, 5);

            world.step();

            assertEquals(1, world.crafting.calculationsStarted);
            assertEquals(7L, world.crafting.lastRequestedAmount(),
                    "the bridge asked AE2 to craft the whole request instead of the shortfall");
            assertEquals(7, world.craft.attempt().target());
            assertEquals(12, world.craft.attempt().needed());
        }

        @Test
        @DisplayName("1.3 stored zero means the whole request is the shortfall")
        void fullShortfall() {
            World world = shortWorld(cobble(), 12, 0);
            world.step();
            assertEquals(12L, world.crafting.lastRequestedAmount());
        }

        @Test
        @DisplayName("1.4 a shortfall is arithmetically pinned: needed - stored, always")
        void shortfallArithmetic() {
            var s = BridgeLifecycleService.Shortfall.of(new RequestKey(1, UUID.randomUUID()),
                    cobble(), 10, 4);
            assertEquals(10, s.needed());
            assertEquals(4, s.stored());
            assertEquals(6, s.missing());
            assertThrows(IllegalArgumentException.class,
                    () -> new BridgeLifecycleService.Shortfall(new RequestKey(1, UUID.randomUUID()),
                            cobble(), 10, 4, 7),
                    "a shortfall that is not needed - stored must be unconstructible");
        }

        @Test
        @DisplayName("1.5 a denied EXTRACT reads as stored=0, so the shortfall is the full amount")
        void deniedExtractIsZeroStock() {
            World world = shortWorld(cobble(), 12, 64);
            world.storage.permitted = false;
            world.crafting.extractPermitted = false;

            var outcome = world.step();

            assertEquals(0, world.crafting.calculationsStarted,
                    "a device that cannot extract must not start a job whose output it could not take");
            assertEquals(SupplyStatus.CRAFTABLE_BUT_MISSING_EXTRACT_PERMISSION, outcome.status());
        }
    }

    // ================================================================ 2. the DEVICE CRAFT ACL

    @Nested
    @DisplayName("2. CRAFT and EXTRACT are separate, and the bridge needs both")
    class Permissions {

        @Test
        @DisplayName("2.1 no CRAFT grant -> no calculation, no submission")
        void noCraft() {
            World world = shortWorld(cobble(), 8, 0);
            world.crafting.craftPermitted = false;

            var outcome = world.step();

            assertEquals(SupplyStatus.CRAFTABLE_BUT_MISSING_CRAFT_PERMISSION, outcome.status());
            assertEquals(0, world.crafting.calculationsStarted);
            assertEquals(0, world.crafting.submitsAttempted);
            assertNull(world.craft.attempt());
        }

        @Test
        @DisplayName("2.2 EXTRACT-only -> no submission (CRAFT is genuinely required, not implied)")
        void extractOnly() {
            World world = shortWorld(cobble(), 8, 0);
            world.crafting.craftPermitted = false;
            world.crafting.extractPermitted = true;
            world.storage.permitted = true;

            world.stepN(20);

            assertEquals(0, world.crafting.submitsAttempted,
                    "EXTRACT must not imply CRAFT");
        }

        @Test
        @DisplayName("2.3 CRAFT-only -> AUTOCRAFT_PREFLIGHT_DENIED_MISSING_EXTRACT, no useless job")
        void craftOnly() {
            World world = shortWorld(cobble(), 8, 0);
            world.crafting.craftPermitted = true;
            world.crafting.extractPermitted = false;
            world.storage.permitted = false;

            var outcome = world.step();

            assertEquals(SupplyStatus.CRAFTABLE_BUT_MISSING_EXTRACT_PERMISSION, outcome.status(),
                    "a device that may craft but never extract would strand its own output and leave "
                            + "the colony request open; the bridge must refuse to start such a job");
            assertEquals(0, world.crafting.submitsAttempted);
            assertTrue(BridgeCraftingService.REQUIRES_CRAFT_AND_EXTRACT,
                    "the CRAFT+EXTRACT fulfilment policy must remain a declared constant");
        }

        @Test
        @DisplayName("2.4 CRAFT + EXTRACT -> exactly one real submission")
        void bothGranted() {
            World world = shortWorld(cobble(), 8, 0);

            world.step();   // discover, open attempt, start calculation
            world.step();   // plan is ready -> submit

            assertEquals(1, world.crafting.submitsAttempted);
            assertEquals(1, world.crafting.submitsSucceeded);
            assertEquals(CraftLifecycle.ACTIVE, world.craft.state());
        }

        @Test
        @DisplayName("2.5 a CRAFT revoked between plan and submit is caught before the call")
        void revokeWhilePlanning() {
            World world = shortWorld(cobble(), 8, 0);
            world.crafting.calculationsPending = true;

            world.step();
            assertEquals(CraftLifecycle.PLANNING, world.craft.state());

            world.crafting.craftPermitted = false;
            world.crafting.calculationsPending = false;
            world.crafting.completeCalculations();

            var outcome = world.step();

            assertEquals(0, world.crafting.submitsAttempted,
                    "the revoke was not rechecked immediately before the submission");
            assertEquals(SupplyStatus.CRAFTABLE_BUT_MISSING_CRAFT_PERMISSION, outcome.status());
        }

        @Test
        @DisplayName("2.6 AE2's own SECURITY_DENIED is reported as a CRAFT denial, and does not retry blindly")
        void ae2SecurityDenied() {
            World world = shortWorld(cobble(), 8, 0);
            world.crafting.submitError = CraftingSubmitErrorCode.SECURITY_DENIED;

            world.step();
            var outcome = world.step();

            assertEquals(1, world.crafting.submitsAttempted);
            assertEquals(SupplyStatus.CRAFTABLE_BUT_MISSING_CRAFT_PERMISSION, outcome.status());
        }

        @Test
        @DisplayName("2.7 a CRAFT revoked while a job is ACTIVE cancels the bridge's own link")
        void revokeAfterSubmit() {
            World world = shortWorld(cobble(), 8, 0);
            world.step();
            world.step();
            assertEquals(CraftLifecycle.ACTIVE, world.craft.state());
            var link = (FakeCrafting.FakeLink) world.craft.link();
            assertNotNull(link);

            world.crafting.craftPermitted = false;
            var outcome = world.step();

            assertTrue(link.canceled,
                    "the bridge kept a job running on a network that had revoked its CRAFT");
            assertEquals(SupplyStatus.CRAFTABLE_BUT_MISSING_CRAFT_PERMISSION, outcome.status());
            assertEquals(1, world.crafting.submitsAttempted,
                    "the revoke must not have produced a second submission");
        }

        @Test
        @DisplayName("2.8 an EXTRACT revoked after the craft completes leaves the output in AE, undelivered")
        void extractRevokeAfterCompletion() {
            World world = shortWorld(cobble(), 8, 0);
            world.step();
            world.step();
            var link = (FakeCrafting.FakeLink) world.craft.link();
            link.done = true;

            // The output has appeared in the network, but the device may no longer take it out.
            world.storage.available = 64;
            world.storage.permitted = false;
            world.crafting.extractPermitted = false;

            world.stepN(20);

            assertEquals(64, world.storage.available,
                    "a device without EXTRACT took the crafted output out of the network anyway");
            assertEquals(0, world.warehouse.insertedTotal, "it was delivered without EXTRACT");
            assertEquals(0, world.journal.held(), "it was escrowed without a successful extraction");
        }
    }

    // ================================================================ 3. one attempt, one job

    @Nested
    @DisplayName("3. MAX_ACTIVE_CRAFT_ATTEMPTS_PER_REQUEST = 1")
    class OneAttempt {

        @Test
        @DisplayName("3.1 one hundred polling cycles leave exactly one attempt and one submission")
        void repeatedPollingDoesNotDuplicate() {
            World world = shortWorld(cobble(), 8, 0);

            for (int i = 0; i < 100; i++) {
                world.step();
            }

            assertEquals(1, world.crafting.submitsSucceeded,
                    "100 discovery cycles produced " + world.crafting.submitsSucceeded + " jobs");
            assertEquals(1, world.crafting.issuedCraftIds.size());
            assertEquals(CraftLifecycle.ACTIVE, world.craft.state());
        }

        @Test
        @DisplayName("3.2 a second attempt cannot even be represented")
        void aSecondAttemptIsUnrepresentable() {
            World world = shortWorld(cobble(), 8, 0);
            world.step();
            assertNotNull(world.craft.attempt());

            boolean opened = world.craft.open(new RequestKey(7, UUID.randomUUID()), stairs(), 4, 4);

            assertFalse(opened, "the journal accepted a second concurrent craft attempt");
        }

        @Test
        @DisplayName("3.3 closing a live attempt is refused, so a running job cannot be forgotten")
        void cannotForgetALiveJob() {
            World world = shortWorld(cobble(), 8, 0);
            world.step();
            world.step();
            assertEquals(CraftLifecycle.ACTIVE, world.craft.state());

            assertThrows(IllegalStateException.class, world.craft::close,
                    "forgetting a live attempt is exactly how a second job would get submitted");
        }

        @Test
        @DisplayName("3.4 a CPU already producing this exact key blocks submission (the primary gate)")
        void existingJobBlocksSubmission() {
            World world = shortWorld(cobble(), 8, 0);
            // Somebody -- possibly a previous incarnation of this very device -- is already on it.
            world.crafting.cpusCrafting.add(key(cobble()));

            var outcome = world.stepN(30) == null ? null : world.step();

            assertEquals(0, world.crafting.submitsAttempted,
                    "the bridge submitted a job for a key a CPU was already producing");
            assertEquals(SupplyStatus.AUTOCRAFT_BLOCKED_BY_EXISTING_JOB, outcome.status());
        }

        @Test
        @DisplayName("3.5 the gate is checked again immediately before the call, not only at discovery")
        void gateIsRecheckedAtSubmitTime() {
            World world = shortWorld(cobble(), 8, 0);
            world.crafting.calculationsPending = true;

            world.step();                       // attempt opened, calculation started, CPU idle
            assertEquals(CraftLifecycle.PLANNING, world.craft.state());

            // The race: something else takes the job while our calculation is still running.
            world.crafting.cpusCrafting.add(key(cobble()));
            world.crafting.calculationsPending = false;
            world.crafting.completeCalculations();

            var outcome = world.step();

            assertEquals(0, world.crafting.submitsAttempted,
                    "the duplicate-job gate was only consulted at discovery time, not at submit time");
            assertEquals(SupplyStatus.AUTOCRAFT_BLOCKED_BY_EXISTING_JOB, outcome.status());
        }

        @Test
        @DisplayName("3.6 the gate does not depend on ANY persisted bridge state")
        void gateSurvivesTotalBridgeStateLoss() {
            // The R4 shape: AE2 has the job, the bridge has forgotten everything about it.
            World world = shortWorld(cobble(), 8, 0);
            world.crafting.cpusCrafting.add(key(cobble()));   // AE2's side survived
            // world.craft is brand new and empty          -- the bridge's side did not

            world.stepN(50);

            assertEquals(0, world.crafting.submitsAttempted,
                    "a bridge that lost all of its own state submitted a duplicate job; the gate must "
                            + "read AE2's state, not ours");
        }
    }

    // ================================================================ 4. restart matrix

    @Nested
    @DisplayName("4. restart boundaries")
    class Restart {

        @Test
        @DisplayName("R1/R2 a restart during PLANNING re-plans and never counts as a submission")
        void restartWhilePlanning() {
            World world = shortWorld(cobble(), 8, 0);
            world.crafting.calculationsPending = true;
            world.step();
            assertEquals(CraftLifecycle.PLANNING, world.craft.state());

            CraftJournal reborn = world.reborn();

            assertEquals(CraftLifecycle.PLANNING, reborn.state(),
                    "the attempt itself must survive; only the transient future is dropped");
            assertNull(reborn.planFuture(),
                    "a Future survived a restart -- it would describe a network that no longer exists");
            assertNull(reborn.link(), "a link exists for a job that was never submitted");
            assertEquals(0, world.crafting.submitsAttempted);
        }

        @Test
        @DisplayName("R4 a restart with SUBMISSION_IN_FLIGHT on disk is QUARANTINED, never resubmitted")
        void restartAtTheSubmissionBoundary() {
            World world = shortWorld(cobble(), 8, 0);
            world.crafting.calculationsPending = true;
            world.step();
            world.crafting.calculationsPending = false;
            world.crafting.completeCalculations();
            // Force the exact crash signature: the write-ahead is on the record, the call never
            // returned. This is the one state the bridge cannot resolve by itself.
            world.craft.advanceTo(CraftLifecycle.SUBMISSION_IN_FLIGHT);

            CraftJournal reborn = world.reborn();

            assertEquals(CraftLifecycle.CRAFT_ORPHANED, reborn.state(),
                    "an interrupted submission must come back quarantined, not as 'never tried'");
            assertFalse(reborn.state().mayPlan(),
                    "a quarantined attempt must be structurally unable to plan again");
            assertFalse(reborn.state().maySubmit(),
                    "a quarantined attempt must be structurally unable to submit again");
        }

        @Test
        @DisplayName("R5 a restart with an ACTIVE job rebuilds the link and does not resubmit")
        void restartWithActiveJob() {
            World world = shortWorld(cobble(), 8, 0);
            world.step();
            world.step();
            assertEquals(CraftLifecycle.ACTIVE, world.craft.state());
            UUID craftId = world.craft.link().getCraftingID();

            CraftJournal reborn = world.reborn();

            assertEquals(CraftLifecycle.ACTIVE, reborn.state());
            assertNotNull(reborn.link(), "the crafting link did not survive the restart");
            assertEquals(craftId, reborn.link().getCraftingID(),
                    "the rebuilt link has a different craftId, so AE2 could never re-tie it to the CPU");
            assertEquals(1, reborn.requestedJobs().size(),
                    "the rebuilt link is not published through getRequestedJobs, so "
                            + "CraftingService.addNode could never reattach it");
        }

        @Test
        @DisplayName("R4b an ACTIVE attempt whose link did NOT survive is quarantined, not resumed")
        void activeWithoutALinkIsQuarantined() {
            World world = shortWorld(cobble(), 8, 0);
            world.step();
            world.step();
            // The mirror failure: our attempt bytes landed, the link's did not.
            var out = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
            world.craft.attempt().save(out.child("attempt"));
            out.putLong("nextGeneration", 9L);
            var fresh = new CraftJournal();
            fresh.load(TagValueInput.create(ProblemReporter.DISCARDING,
                    net.minecraft.core.RegistryAccess.EMPTY, out.buildResult()), NULL_REQUESTER);

            assertEquals(CraftLifecycle.CRAFT_ORPHANED, fresh.state(),
                    "an ACTIVE attempt with no link cannot prove its job exists and must be quarantined");
        }

        @Test
        @DisplayName("R-gen the attempt generation never repeats across a restart")
        void generationsAreMonotonic() {
            World world = shortWorld(cobble(), 8, 0);
            world.step();
            long first = world.craft.attempt().generation();

            CraftJournal reborn = world.reborn();
            reborn.cancel();
            reborn.close();
            reborn.open(new RequestKey(7, UUID.randomUUID()), cobble(), 4, 4);

            assertTrue(reborn.attempt().generation() > first,
                    "a restarted device reused generation " + first
                            + "; a stale async result could then be applied to a new attempt");
        }

        @Test
        @DisplayName("R-fwd an unknown persisted state from a newer build loads as quarantine")
        void unknownStateIsConservative() {
            var out = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
            var child = out.child("x");
            new RequestKey(7, UUID.randomUUID()).save(child.child("requestKey"));
            child.store("prototype", ItemStack.CODEC, cobble());
            child.putInt("needed", 8);
            child.putInt("target", 8);
            child.putString("state", "SOME_FUTURE_STATE");
            var loaded = CraftAttempt.load(TagValueInput.create(ProblemReporter.DISCARDING,
                    net.minecraft.core.RegistryAccess.EMPTY, out.buildResult()).childOrEmpty("x"));

            assertNotNull(loaded);
            assertEquals(CraftLifecycle.CRAFT_ORPHANED, loaded.state());
        }
    }

    // ================================================================ 5. request semantics

    @Nested
    @DisplayName("5. the request underneath the attempt")
    class RequestSemantics {

        @Test
        @DisplayName("5.1 a request cancelled while PLANNING never reaches submitJob")
        void cancelWhilePlanning() {
            World world = shortWorld(cobble(), 8, 0);
            world.crafting.calculationsPending = true;
            IToken<?> token = firstToken(world);
            world.step();

            world.colony.transition(token, RequestState.CANCELLED);
            world.crafting.calculationsPending = false;
            world.crafting.completeCalculations();
            world.step();

            assertEquals(0, world.crafting.submitsAttempted,
                    "a cancelled request still produced a crafting job");
            assertNull(world.craft.attempt(), "the attempt was not closed for a dead request");
        }

        @Test
        @DisplayName("5.2 a request cancelled after submission cancels the link and delivers nothing")
        void cancelAfterSubmit() {
            World world = shortWorld(cobble(), 8, 0);
            IToken<?> token = firstToken(world);
            world.step();
            world.step();
            var link = (FakeCrafting.FakeLink) world.craft.link();

            world.colony.transition(token, RequestState.CANCELLED);
            world.step();

            assertTrue(link.canceled, "the link was left running for a cancelled request");
            assertNull(world.craft.attempt());
            assertEquals(0, world.warehouse.insertedTotal, "a cancelled request received items");
            assertEquals(1, world.crafting.submitsAttempted);
        }

        @Test
        @DisplayName("5.3 a request fulfilled externally stops the bridge and never over-delivers")
        void fulfilledExternally() {
            World world = shortWorld(cobble(), 8, 0);
            IToken<?> token = firstToken(world);
            world.step();
            world.step();

            world.colony.forget(token);
            world.stepN(30);

            assertEquals(0, world.warehouse.insertedTotal);
            assertEquals(1, world.crafting.submitsSucceeded,
                    "the bridge started another job after the request was fulfilled elsewhere");
        }

        @Test
        @DisplayName("5.4 a quantity change under the same token invalidates the attempt")
        void quantityChanged() {
            World world = shortWorld(cobble(), 10, 0);
            IToken<?> token = firstToken(world);
            world.crafting.calculationsPending = true;
            world.step();
            assertEquals(10, world.craft.attempt().needed());

            world.colony.mutate(token, cobble(), 4);
            world.crafting.calculationsPending = false;
            world.crafting.completeCalculations();
            world.step();

            assertEquals(0, world.crafting.submitsAttempted,
                    "the plan was made for 10 and submitted against a request that now wants 4");
            assertNull(world.craft.attempt());
        }

        @Test
        @DisplayName("5.5 a quantity INCREASE under the same token also invalidates the attempt")
        void quantityIncreased() {
            World world = shortWorld(cobble(), 4, 0);
            IToken<?> token = firstToken(world);
            world.crafting.calculationsPending = true;
            world.step();

            world.colony.mutate(token, cobble(), 10);
            world.crafting.calculationsPending = false;
            world.crafting.completeCalculations();
            world.step();

            assertEquals(0, world.crafting.submitsAttempted);
        }

        @Test
        @DisplayName("5.6 an ITEM change under the same token invalidates the attempt (exact identity)")
        void itemChanged() {
            World world = shortWorld(cobble(), 8, 0);
            IToken<?> token = firstToken(world);
            world.crafting.calculationsPending = true;
            world.step();

            world.colony.mutate(token, stairs(), 8);
            world.crafting.calculationsPending = false;
            world.crafting.completeCalculations();
            world.step();

            assertEquals(0, world.crafting.submitsAttempted,
                    "a token whose requestable became a different item was still crafted for");
        }

        @Test
        @DisplayName("5.7 an unavailable colony never looks like a cancellation to a live job")
        void unavailableColonyIsNotACancellation() {
            World world = shortWorld(cobble(), 8, 0);
            world.step();
            world.step();
            var link = (FakeCrafting.FakeLink) world.craft.link();

            world.colony.setAvailable(false);
            world.stepN(10);

            assertFalse(link.canceled,
                    "an unloaded colony cancelled a running crafting job");
            assertEquals(CraftLifecycle.ACTIVE, world.craft.state());
        }

        @Test
        @DisplayName("5.8 an offline grid concludes nothing about a live attempt")
        void offlineGridConcludesNothing() {
            World world = shortWorld(cobble(), 8, 0);
            world.step();
            world.step();

            for (int i = 0; i < 10; i++) {
                world.stepWithoutGrid();
            }

            assertEquals(CraftLifecycle.ACTIVE, world.craft.state(),
                    "an offline network was read as evidence about a crafting job");
            assertEquals(1, world.crafting.submitsAttempted);
        }

        private IToken<?> firstToken(World world) {
            return world.colony.openRequestsAt(0).get(0).getId();
        }
    }

    // ================================================================ 6. exact component identity

    @Nested
    @DisplayName("6. exact key identity is never collapsed")
    class ExactIdentity {

        @Test
        @DisplayName("6.1 a request for variant A is not satisfied by a craftable variant B")
        void componentsAreNotCollapsed() {
            ItemStack a = named("Colonial Blade");
            ItemStack b = named("Something Else");
            World world = new World(0, 512);
            world.colony.addExactRequest(a, 1);
            // The grid can craft B and only B.
            world.crafting.craftable.add(key(b));

            var outcome = world.stepN(10) == null ? null : world.step();

            assertEquals(0, world.crafting.submitsAttempted,
                    "a request for one component variant was served by crafting a different one");
            assertEquals(SupplyStatus.NOT_STORED, outcome.status());
        }

        @Test
        @DisplayName("6.2 the craft target carries the component patch, not just the Item")
        void targetCarriesComponents() {
            ItemStack a = named("Colonial Blade");
            World world = new World(0, 512);
            world.colony.addExactRequest(a, 1);
            world.crafting.craftable.add(key(a));

            world.step();

            assertEquals(key(a), world.crafting.lastRequestedKey(),
                    "the key handed to AE2 lost its component identity");
            assertTrue(ItemStack.isSameItemSameComponents(a, world.craft.attempt().prototype()));
            assertFalse(key(a).equals(key(new ItemStack(Items.DIAMOND_SWORD))),
                    "the test's own premise is broken: the two variants have the same AE key");
        }

        @Test
        @DisplayName("6.3 the fingerprint distinguishes two variants of the same Item")
        void fingerprintDistinguishesVariants() {
            RequestKey k = new RequestKey(1, UUID.randomUUID());
            var attemptA = CraftAttempt.open(k, named("A"), 4, 4, 1);
            assertFalse(attemptA.fingerprintMatches(named("B"), 4),
                    "two different component patches matched the same fingerprint");
            assertTrue(attemptA.fingerprintMatches(named("A"), 4));
            assertFalse(attemptA.fingerprintMatches(named("A"), 5),
                    "a quantity change slipped past the fingerprint");
        }
    }

    // ================================================================ 7. failure handling

    @Nested
    @DisplayName("7. failures back off; they never spin")
    class Failures {

        @Test
        @DisplayName("7.1 an incomplete plan is a failure, not a submission")
        void incompletePlanIsNotSubmitted() {
            World world = shortWorld(cobble(), 8, 0);
            world.crafting.planIsSimulation = true;

            world.step();
            var outcome = world.step();

            assertEquals(0, world.crafting.submitsAttempted,
                    "an incomplete (simulation) plan was submitted; AE2 would answer INCOMPLETE_PLAN");
            assertEquals(SupplyStatus.AUTOCRAFT_FAILED, outcome.status());
        }

        @Test
        @DisplayName("7.2 repeated failure is bounded and ends in quarantine, never an infinite loop")
        void boundedBackoff() {
            World world = shortWorld(cobble(), 8, 0);
            world.crafting.submitError = CraftingSubmitErrorCode.CPU_TOO_SMALL;

            world.stepN(200);

            assertTrue(world.crafting.submitsAttempted <= CraftAttempt.MAX_FAILURES,
                    "200 cycles produced " + world.crafting.submitsAttempted
                            + " submissions; the backoff is not bounded");
            assertEquals(CraftLifecycle.CRAFT_ORPHANED, world.craft.state(),
                    "the attempt did not end in quarantine after exhausting its budget");
        }

        @Test
        @DisplayName("7.3 a grid with no CPU at all is reported as such and does not spin")
        void noCpu() {
            World world = shortWorld(cobble(), 8, 0);
            world.crafting.anyCpu = false;

            var outcome = world.stepN(50) == null ? null : world.step();

            assertEquals(SupplyStatus.AUTOCRAFT_NO_CPU, outcome.status());
            assertEquals(0, world.crafting.submitsAttempted);
        }

        @Test
        @DisplayName("7.4 a job AE2 cancels is observed as a failure and the ingredients are AE's problem")
        void ae2CancelledTheJob() {
            World world = shortWorld(cobble(), 8, 0);
            world.step();
            world.step();
            var link = (FakeCrafting.FakeLink) world.craft.link();
            // Exactly what CraftingLinkNexus.isDead does to a job whose requester never came back.
            link.canceled = true;

            var outcome = world.step();

            assertEquals(SupplyStatus.AUTOCRAFT_FAILED, outcome.status());
            assertEquals(1, world.crafting.submitsAttempted,
                    "the bridge immediately resubmitted a cancelled job");
        }

        @Test
        @DisplayName("7.5 a completed job whose output never appears ends the attempt, bounded")
        void completedButNoOutput() {
            World world = shortWorld(cobble(), 8, 0);
            world.step();
            world.step();
            ((FakeCrafting.FakeLink) world.craft.link()).done = true;
            // The output never lands: AE2 explicitly ignores whatever a requester declines, so this
            // is a real outcome, not a hypothetical one.
            world.crafting.cpusCrafting.clear();

            world.stepN(BridgeCraftingService.OUTPUT_OBSERVATION_STEPS + 4);

            assertTrue(world.craft.attempt() == null
                    || world.craft.state() != CraftLifecycle.COMPLETED_AWAITING_OUTPUT,
                    "the device is pinned forever waiting for output that never arrived");
        }
    }

    // ================================================================ 8. the handoff

    @Nested
    @DisplayName("8. crafted output enters the Round-22 protocol and nothing else")
    class Handoff {

        @Test
        @DisplayName("8.1 output that appears in AE storage is delivered by the UNCHANGED delivery path")
        void outputIsDeliveredThroughEscrow() {
            World world = shortWorld(cobble(), 8, 0);
            world.step();
            world.step();
            assertEquals(0, world.warehouse.insertedTotal,
                    "something was delivered before any output existed");

            // The job finishes and AE2 puts the result into ordinary network storage, exactly as it
            // does when the requester declines it.
            ((FakeCrafting.FakeLink) world.craft.link()).done = true;
            world.storage.available = 8;

            world.step();

            assertEquals(8, world.warehouse.insertedTotal, "the crafted output was not delivered");
            assertEquals(0, world.storage.available, "more than the request was taken");
            assertEquals(1, world.storage.extractCalls,
                    "the delivery went around the single DEVICE extraction");
            assertEquals(0, world.journal.held(), "items were stranded in the escrow");
        }

        @Test
        @DisplayName("8.2 completion alone delivers nothing -- the output has to really exist")
        void completionIsNotDelivery() {
            World world = shortWorld(cobble(), 8, 0);
            world.step();
            world.step();
            ((FakeCrafting.FakeLink) world.craft.link()).done = true;
            // storage.available stays 0: AE2 says done, but nothing is actually there.

            world.stepN(5);

            assertEquals(0, world.warehouse.insertedTotal,
                    "a job completion was treated as a delivery acknowledgement");
            assertEquals(0, world.storage.extractedTotal);
        }

        @Test
        @DisplayName("8.3 excess crafted output stays in AE and is never pushed at the colony")
        void excessStaysInAe() {
            World world = shortWorld(cobble(), 8, 0);
            world.step();
            world.step();
            ((FakeCrafting.FakeLink) world.craft.link()).done = true;
            // A generous recipe: 64 came out for a request of 8.
            world.storage.available = 64;

            world.stepN(30);

            assertEquals(8, world.warehouse.insertedTotal, "the colony received more than it asked for");
            assertEquals(56, world.storage.available,
                    "the excess did not stay in AE storage: " + world.storage.available);
        }

        @Test
        @DisplayName("8.4 stock that appears from elsewhere is delivered and no second job is started")
        void externalStockWins() {
            World world = shortWorld(cobble(), 8, 0);
            world.step();
            world.step();
            assertEquals(1, world.crafting.submitsSucceeded);

            // Something else fills the network while our job runs.
            world.storage.available = 8;
            world.stepN(30);

            assertEquals(8, world.warehouse.insertedTotal);
            assertEquals(1, world.crafting.submitsSucceeded,
                    "the bridge submitted a second job after the request was served from stock");
        }
    }

    // ================================================================ 9. structural audits

    @Nested
    @DisplayName("9. the invariants Round 23 adds")
    class Invariants {

        @Test
        @DisplayName("9.1 the crafting port is exactly seven methods, and none of them moves an item")
        void craftingPortVocabulary() {
            var names = java.util.Arrays.stream(CraftingPort.class.getDeclaredMethods())
                    .map(java.lang.reflect.Method::getName)
                    .sorted()
                    .toList();
            assertEquals(List.of("beginCalculation", "craftPermittedForStatusReport",
                    "extractPermittedForStatusReport", "hasAnyCpu", "isAnyCpuCraftingExactly",
                    "isCraftable", "submit"), names,
                    "the crafting surface may ask AE2 to make something and observe it; it must never "
                            + "gain a way to move an item, reserve an ingredient or touch a CPU");
        }

        @Test
        @DisplayName("9.2 the storage port carries no crafting vocabulary -- crafting lives in its own port")
        void storagePortIsUntouched() {
            var names = java.util.Arrays.stream(StoragePort.class.getDeclaredMethods())
                    .map(java.lang.reflect.Method::getName)
                    .sorted()
                    .toList();
            assertEquals(List.of("extract", "extractPermittedForStatusReport", "insert", "isCraftable",
                    "simulateExtract"), names,
                    "crafting operations belong to the separate crafting port");
        }

        @Test
        @DisplayName("9.3 quarantine is structural: the enum itself forbids planning and submitting")
        void quarantineIsStructural() {
            assertFalse(CraftLifecycle.CRAFT_ORPHANED.mayPlan());
            assertFalse(CraftLifecycle.CRAFT_ORPHANED.maySubmit());
            assertFalse(CraftLifecycle.SUBMISSION_IN_FLIGHT.maySubmit(),
                    "an already-in-flight submission must not be able to submit again");
            assertFalse(CraftLifecycle.ACTIVE.maySubmit());
            assertFalse(CraftLifecycle.COMPLETED_AWAITING_OUTPUT.maySubmit());
            assertEquals(List.of(CraftLifecycle.READY_TO_SUBMIT),
                    java.util.Arrays.stream(CraftLifecycle.values())
                            .filter(CraftLifecycle::maySubmit).toList(),
                    "exactly one state may submit");
        }

        @Test
        @DisplayName("9.4 an attempt can never target more than the request outstanding")
        void targetIsBounded() {
            RequestKey k = new RequestKey(1, UUID.randomUUID());
            assertThrows(IllegalArgumentException.class,
                    () -> CraftAttempt.open(k, cobble(), 4, 5, 1),
                    "an attempt that crafts more than the request asked for must be unconstructible");
            assertThrows(IllegalArgumentException.class,
                    () -> CraftAttempt.open(k, cobble(), 4, 0, 1),
                    "an attempt with nothing to craft is not an attempt");
        }

        @Test
        @DisplayName("9.5 no production class reaches into a crafting CPU's internals")
        void noCpuInternals() throws Exception {
            List<String> forbidden = List.of("CraftingCPUCluster", "CraftingCpuLogic",
                    "ExecutingCraftingJob", "CraftingLinkNexus", "craftingLinks",
                    "setAccessible", "getDeclaredField", "java.lang.reflect");
            var offenders = new java.util.ArrayList<String>();
            for (Path file : Files.list(sourceRoot()).filter(p -> p.toString().endsWith(".java"))
                    .toList()) {
                for (String line : Files.readAllLines(file)) {
                    String trimmed = line.trim();
                    if (trimmed.startsWith("*") || trimmed.startsWith("//")) {
                        continue;
                    }
                    for (String symbol : forbidden) {
                        if (line.contains(symbol)) {
                            offenders.add(file.getFileName() + " -> " + symbol);
                        }
                    }
                }
            }
            assertEquals(List.of(), offenders,
                    "the bridge must use only the supported crafting API; reaching into a CPU would "
                            + "make every persistence claim depend on AE2 internals");
        }

        @Test
        @DisplayName("9.6 the bridge imports only appeng.api.* on the crafting path too")
        void onlyPublicCraftingApi() throws Exception {
            var offenders = new java.util.ArrayList<String>();
            for (Path file : Files.list(sourceRoot()).filter(p -> p.toString().endsWith(".java"))
                    .toList()) {
                for (String line : Files.readAllLines(file)) {
                    String trimmed = line.trim();
                    if (!trimmed.startsWith("import ")) {
                        continue;
                    }
                    String imported = trimmed.substring("import ".length()).replace(";", "").trim();
                    if (imported.startsWith("appeng.") && !imported.startsWith("appeng.api.")) {
                        offenders.add(file.getFileName() + ": " + imported);
                    }
                }
            }
            assertEquals(List.of(), offenders);
        }

        @Test
        @DisplayName("9.7 the persisted craft attempt round-trips byte-identically")
        void attemptRoundTrips() {
            RequestKey k = new RequestKey(7, UUID.randomUUID());
            UUID craftId = UUID.randomUUID();
            var original = new CraftAttempt(k, named("Colonial Blade"), 12, 7, 42L, craftId, 1,
                    CraftLifecycle.ACTIVE);

            var out = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
            original.save(out.child("a"));
            var loaded = CraftAttempt.load(TagValueInput.create(ProblemReporter.DISCARDING,
                    net.minecraft.core.RegistryAccess.EMPTY, out.buildResult()).childOrEmpty("a"));

            assertNotNull(loaded);
            assertEquals(k, loaded.key());
            assertEquals(12, loaded.needed());
            assertEquals(7, loaded.target());
            assertEquals(42L, loaded.generation());
            assertEquals(craftId, loaded.craftId());
            assertEquals(1, loaded.failures());
            assertEquals(CraftLifecycle.ACTIVE, loaded.state());
            assertTrue(ItemStack.isSameItemSameComponents(original.prototype(), loaded.prototype()),
                    "the exact component identity did not survive persistence");
        }

        private static Path sourceRoot() {
            return Path.of(System.getProperty("aemcbridge.projectDir", "."),
                    "src", "main", "java", "dev", "colonialfleet", "aemcbridge");
        }
    }
}
