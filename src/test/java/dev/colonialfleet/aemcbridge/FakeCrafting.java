package dev.colonialfleet.aemcbridge;

import appeng.api.networking.crafting.CraftingSubmitErrorCode;
import appeng.api.networking.crafting.ICraftingLink;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.api.crafting.IPatternDetails;

import net.minecraft.world.level.storage.ValueOutput;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

/**
 * An in-memory {@link CraftingPort}, used by the Round 23 lifecycle tests.
 *
 * <h2>What this fakes and what it emphatically does not</h2>
 * It fakes the <em>world</em>: whether a pattern exists, whether a CPU is busy, how long a
 * calculation takes, and what AE2 answers a submission with. Every one of those is an observation the
 * bridge makes about somebody else's state, and none of them is a decision the bridge is allowed to
 * take.
 * <p>
 * It never fakes a security decision, an escrow, a lifecycle transition, a request state, or a
 * duplicate-submission verdict. The permission flags here are exactly what the bridge observes from a
 * real network -- a boolean coming back from {@code ISecurityService.hasPermission} -- and the real
 * thing is exercised against the real {@code SecurityService} + {@code SecurityDomainRegistry} in
 * {@code BridgeSecurityMatrixTest} and, in-world, in {@code BridgePhysicalGameTest}.
 * <p>
 * The error codes are AE2's own {@link CraftingSubmitErrorCode} enum; no failure mode is invented.
 */
final class FakeCrafting implements CraftingPort {

    /** Which keys the grid knows a pattern for. */
    final Set<AEItemKey> craftable = new HashSet<>();
    /** Which keys a CPU is currently producing -- the primary duplicate-submission gate's input. */
    final Set<AEItemKey> cpusCrafting = new HashSet<>();

    boolean craftPermitted = true;
    boolean extractPermitted = true;
    boolean anyCpu = true;

    /** When set, every submission is refused with this code. */
    @Nullable
    CraftingSubmitErrorCode submitError;

    /** When true, the plan comes back incomplete, as REPORT_MISSING_ITEMS does when ingredients are short. */
    boolean planIsSimulation;

    /** When true, calculations do not complete until {@link #completeCalculations()} is called. */
    boolean calculationsPending;

    // ---- observations the tests assert on ----
    int calculationsStarted;
    int submitsAttempted;
    int submitsSucceeded;
    final List<UUID> issuedCraftIds = new ArrayList<>();
    final List<FakeLink> issuedLinks = new ArrayList<>();

    private final List<CompletableFuture<ICraftingPlan>> pending = new ArrayList<>();
    private final List<AEItemKey> pendingKeys = new ArrayList<>();
    private final List<Long> pendingAmounts = new ArrayList<>();

    @Override
    public boolean isCraftable(AEItemKey key) {
        return craftable.contains(key);
    }

    @Override
    public boolean craftPermittedForStatusReport() {
        return craftPermitted;
    }

    @Override
    public boolean extractPermittedForStatusReport() {
        return extractPermitted;
    }

    @Override
    public boolean isAnyCpuCraftingExactly(AEItemKey key) {
        return cpusCrafting.contains(key);
    }

    @Override
    public boolean hasAnyCpu() {
        return anyCpu;
    }

    @Override
    public Future<ICraftingPlan> beginCalculation(AEItemKey key, long amount) {
        calculationsStarted++;
        var future = new CompletableFuture<ICraftingPlan>();
        pending.add(future);
        pendingKeys.add(key);
        pendingAmounts.add(amount);
        if (!calculationsPending) {
            future.complete(new FakePlan(key, amount, planIsSimulation));
        }
        return future;
    }

    /** Completes every outstanding calculation, as the AE2 worker pool eventually does. */
    void completeCalculations() {
        for (int i = 0; i < pending.size(); i++) {
            var future = pending.get(i);
            if (!future.isDone()) {
                future.complete(new FakePlan(pendingKeys.get(i), pendingAmounts.get(i), planIsSimulation));
            }
        }
    }

    /** The amount the most recent calculation was asked for -- used to assert shortfall-only targeting. */
    long lastRequestedAmount() {
        return pendingAmounts.isEmpty() ? -1 : pendingAmounts.get(pendingAmounts.size() - 1);
    }

    AEItemKey lastRequestedKey() {
        return pendingKeys.isEmpty() ? null : pendingKeys.get(pendingKeys.size() - 1);
    }

    @Override
    public Submission submit(ICraftingPlan plan) {
        submitsAttempted++;
        if (submitError != null) {
            return Submission.failed(submitError);
        }
        // Mirrors CraftingCpuLogic.trySubmitJob: a busy CPU refuses, and the id is minted by the
        // crafting service, never supplied by the caller.
        var producing = plan.finalOutput().what();
        if (producing instanceof AEItemKey itemKey && cpusCrafting.contains(itemKey)) {
            return Submission.failed(CraftingSubmitErrorCode.CPU_BUSY);
        }
        if (!anyCpu) {
            return Submission.failed(CraftingSubmitErrorCode.NO_CPU_FOUND);
        }
        UUID craftId = UUID.randomUUID();
        issuedCraftIds.add(craftId);
        FakeLink link = new FakeLink(craftId);
        issuedLinks.add(link);
        if (producing instanceof AEItemKey itemKey) {
            cpusCrafting.add(itemKey);
        }
        submitsSucceeded++;
        return Submission.ok(link);
    }

    /** A live crafting link, with the same three observable facts AE2's own CraftingLink exposes. */
    static final class FakeLink implements ICraftingLink {
        private final UUID id;
        boolean canceled;
        boolean done;

        FakeLink(UUID id) {
            this.id = id;
        }

        @Override
        public boolean isCanceled() {
            return canceled;
        }

        @Override
        public boolean isDone() {
            return done;
        }

        @Override
        public void cancel() {
            if (!done) {
                canceled = true;
            }
        }

        @Override
        public boolean isStandalone() {
            return false;
        }

        @Override
        public void writeToNBT(ValueOutput output) {
            output.store("craftId", net.minecraft.core.UUIDUtil.CODEC, id);
            output.putBoolean("canceled", canceled);
            output.putBoolean("done", done);
            output.putBoolean("standalone", false);
            output.putBoolean("req", true);
        }

        @Override
        public UUID getCraftingID() {
            return id;
        }
    }

    /** The minimum an {@link ICraftingPlan} has to answer for the bridge to act on it. */
    record FakePlan(AEItemKey key, long amount, boolean simulation) implements ICraftingPlan {

        @Override
        public GenericStack finalOutput() {
            return new GenericStack(key, amount);
        }

        @Override
        public long bytes() {
            return 8;
        }

        @Override
        public boolean multiplePaths() {
            return false;
        }

        @Override
        public KeyCounter usedItems() {
            return new KeyCounter();
        }

        @Override
        public KeyCounter emittedItems() {
            return new KeyCounter();
        }

        @Override
        public KeyCounter missingItems() {
            return new KeyCounter();
        }

        @Override
        public Map<IPatternDetails, Long> patternTimes() {
            return Map.of();
        }

        AEKey outputKey() {
            return key;
        }
    }
}
