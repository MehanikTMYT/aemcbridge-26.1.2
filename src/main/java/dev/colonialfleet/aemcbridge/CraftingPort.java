/*
 * AE2 MineColonies Bridge
 * Copyright (c) 2026 Colonial & AE Fleet
 *
 * This library is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Lesser General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 *
 * Clean-room implementation. Every method below corresponds to a call the bridge makes on AE2's own
 * public {@code appeng.api.networking.crafting} surface; nothing here was modelled on a GPL project.
 */
package dev.colonialfleet.aemcbridge;

import appeng.api.networking.crafting.CraftingSubmitErrorCode;
import appeng.api.networking.crafting.ICraftingLink;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.stacks.AEItemKey;

import org.jetbrains.annotations.Nullable;

import java.util.concurrent.Future;

/**
 * The bridge's entire view of AE2 autocrafting.
 *
 * <h2>Why this is a separate port and not four more methods on {@link StoragePort}</h2>
 * Because {@code CRAFT} and {@code EXTRACT} are separate permissions and must stay separately
 * observable. Fusing them into one surface would make it possible -- and eventually likely -- for a
 * caller to reach a craft through a storage decision or the other way round. Keeping the two
 * vocabularies apart also means the Round-19..22 structural audits over {@code StoragePort}
 * ({@code TopologyNeutralityTest}, {@code Round21CrashBoundaryTest}, {@code SupplyTransactionTest})
 * keep passing verbatim rather than being relaxed to accommodate this round.
 *
 * <h2>What the bridge does NOT do</h2>
 * It never extracts crafting ingredients, never reserves CPU inventory, never pushes a pattern, never
 * inspects a CPU's task graph and never fabricates a completion. AE2's crafting service owns all of
 * that. The bridge only: asks whether a key is craftable, asks whether it is allowed to craft, asks
 * whether a job for this exact key is already running, starts a calculation, submits it, and later
 * observes the ordinary network storage for the result.
 */
public interface CraftingPort {

    /**
     * @return whether the grid knows a pattern that produces this exact key. Read-only;
     *         {@code ICraftingService.isCraftable}.
     */
    boolean isCraftable(AEItemKey key);

    /**
     * The {@code CRAFT} preflight, asked of the network's own {@code ISecurityService} with the
     * device's action source.
     *
     * <h2>This is a preflight, not the authorization</h2>
     * The authorization is performed by AE2 inside {@code CraftingService.submitJob}, which returns
     * {@link CraftingSubmitErrorCode#SECURITY_DENIED} when the source lacks
     * {@code SecurityPermissions.CRAFT}. The bridge asks in advance only so that it does not burn a
     * crafting calculation -- a real cost, on a worker thread -- on a job it is not allowed to submit,
     * and so that the refusal can be reported as a permission problem rather than as a mystery. The
     * bridge never treats a {@code true} here as permission to proceed: the submit still has to
     * succeed on its own.
     */
    boolean craftPermittedForStatusReport();

    /**
     * @return the {@code EXTRACT} answer, for the CRAFT+EXTRACT preflight described on
     *         {@link BridgeCraftingService}. Delegated to the storage side's own probe so there is
     *         exactly one place that asks AE2 this question.
     */
    boolean extractPermittedForStatusReport();

    /**
     * <b>The primary duplicate-submission gate.</b>
     *
     * <h2>What it asks, and why it is the strongest thing available</h2>
     * It walks {@code ICraftingService.getCpus()} and reports whether any CPU {@code isBusy()} with a
     * job whose {@code getJobStatus().crafting().what()} is this exact key. That is a live read of
     * AE2's own state -- state which AE2 itself persists in {@code ExecutingCraftingJob} NBT and
     * re-registers on load -- so it keeps working after the bridge has lost <em>everything</em> on its
     * own side. No bridge-side persisted fact is consulted.
     *
     * <h2>Its limits, stated rather than glossed</h2>
     * AE2 gives out no craft id on {@code ICraftingCPU} and offers no lookup by {@code craftId}
     * ({@code CraftingService.craftingLinks} is private), so this observation cannot tell <em>our</em>
     * job from anybody else's job for the same key. That is deliberately fine: the only direction the
     * ambiguity can move the bridge is towards declining to submit. Declining costs one discovery
     * cycle of liveness; submitting twice would cost real items.
     *
     * @return {@code true} when the bridge must not submit a job for this key right now.
     */
    boolean isAnyCpuCraftingExactly(AEItemKey key);

    /** @return whether the grid currently has any crafting CPU at all. Distinguishes "no CPU" from "busy". */
    boolean hasAnyCpu();

    /**
     * Starts an asynchronous crafting calculation for exactly {@code amount} of {@code key}.
     * <p>
     * {@code CalculationStrategy.REPORT_MISSING_ITEMS} is used, never {@code CRAFT_LESS}: a plan that
     * quietly produces fewer than the shortfall would leave the request partly unmet while the bridge
     * believed it had covered it, and the bridge would then have no honest way to tell that apart from
     * a job that failed.
     *
     * @return the future AE2 hands back. Never waited on; polled with {@code isDone()}.
     */
    Future<ICraftingPlan> beginCalculation(AEItemKey key, long amount);

    /**
     * Submits a completed plan, as this device.
     *
     * @return the outcome, including AE2's own error code on refusal and the {@code ICraftingLink}
     *         on success.
     */
    Submission submit(ICraftingPlan plan);

    /**
     * The result of a submission, in the bridge's own vocabulary.
     * <p>
     * AE2's {@code ICraftingSubmitResult} is {@code @ApiStatus.NonExtendable}, so a test could not
     * produce one; this record exists so that the port can be faked without faking an AE2 type. The
     * error code carried is AE2's real enum -- no failure mode is invented here.
     *
     * @param errorCode {@code null} exactly when the submission succeeded.
     * @param link      the crafting link, present only on a successful submission with a requester.
     */
    record Submission(@Nullable CraftingSubmitErrorCode errorCode, @Nullable ICraftingLink link) {

        public boolean successful() {
            return errorCode == null;
        }

        public static Submission ok(@Nullable ICraftingLink link) {
            return new Submission(null, link);
        }

        public static Submission failed(CraftingSubmitErrorCode code) {
            return new Submission(code, null);
        }
    }
}
