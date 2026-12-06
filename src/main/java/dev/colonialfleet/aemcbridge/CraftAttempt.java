/*
 * AE2 MineColonies Bridge
 * Copyright (c) 2026 Colonial & AE Fleet
 *
 * This library is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Lesser General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 *
 * Clean-room implementation.
 */
package dev.colonialfleet.aemcbridge;

import net.minecraft.core.UUIDUtil;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;

import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/**
 * The persisted identity of one bridge-owned autocrafting attempt.
 *
 * <h2>What identifies an attempt, and why it is three things and not one</h2>
 * <ol>
 * <li>{@link #key()} -- the MineColonies request's own persistent identity, a
 *     {@code StandardToken} UUID scoped by colony ({@link RequestKey}). This is the anchor: it is the
 *     only identity in the whole system that both sides agree on and that survives a restart.</li>
 * <li>{@link #fingerprint()} -- what that request was actually <em>asking for</em> when the attempt
 *     was opened. A token alone is not enough: MineColonies is free to leave a token in place while
 *     the requestable underneath it changes, and crafting seven of the wrong thing because the
 *     quantity moved is exactly the class of bug this round is supposed to make impossible. Before
 *     anything irreversible the live request is re-read and compared against this.</li>
 * <li>{@link #generation()} -- a monotonically increasing counter minted when the attempt is opened.
 *     Crafting calculation is asynchronous ({@code CRAFTING_POOL} inside AE2), so a plan can come
 *     back after the attempt it belonged to has been cancelled, orphaned or replaced. The generation
 *     is what lets a stale result be recognised and dropped instead of applied. It is persisted so
 *     that it cannot repeat across a restart.</li>
 * </ol>
 *
 * <h2>What is deliberately NOT here</h2>
 * The AE2 {@code craftId}. It is generated inside AE2
 * ({@code CraftingCpuLogic.trySubmitJob}: {@code var craftId = UUID.randomUUID();}) and cannot be
 * supplied by a caller, and AE2 exposes no way to ask "does a job with this id exist" -- the
 * {@code Map<UUID, CraftingLinkNexus>} in {@code CraftingService} is private with no accessor. The
 * bridge stores the id anyway, but only as an audit trail: no safety property is allowed to depend on
 * a lookup that the public API cannot perform. See {@link CraftingPort#isAnyCpuCraftingExactly} for
 * the observation the safety property does depend on.
 *
 * @param key         the MineColonies request this attempt exists for.
 * @param prototype   the exact item, count normalised to 1. Component identity is carried here.
 * @param needed      the request's outstanding quantity when the attempt was opened.
 * @param target      the shortfall actually asked of AE2 ({@code needed - stored}), never {@code needed}.
 * @param generation  this attempt's generation counter.
 * @param craftId     AE2's own job id once known, for diagnostics only. May be {@code null}.
 * @param failures    consecutive failures for this request, driving the bounded backoff.
 * @param state       where in the bridge-side lifecycle this attempt is.
 */
public record CraftAttempt(RequestKey key,
        ItemStack prototype,
        int needed,
        int target,
        long generation,
        @Nullable UUID craftId,
        int failures,
        CraftLifecycle state) {

    private static final String TAG_KEY = "requestKey";
    private static final String TAG_PROTOTYPE = "prototype";
    private static final String TAG_NEEDED = "needed";
    private static final String TAG_TARGET = "target";
    private static final String TAG_GENERATION = "generation";
    private static final String TAG_CRAFT_ID = "craftId";
    private static final String TAG_FAILURES = "failures";
    private static final String TAG_STATE = "state";

    /** How many consecutive failures are tolerated before an attempt is abandoned outright. */
    public static final int MAX_FAILURES = 3;

    public CraftAttempt {
        if (key == null) {
            throw new IllegalArgumentException("a craft attempt needs a request identity");
        }
        if (prototype == null || prototype.isEmpty()) {
            throw new IllegalArgumentException("a craft attempt needs a non-empty exact prototype");
        }
        if (state == null) {
            throw new IllegalArgumentException("a craft attempt needs a lifecycle state");
        }
        if (needed <= 0) {
            throw new IllegalArgumentException("needed must be positive, was " + needed);
        }
        if (target <= 0) {
            throw new IllegalArgumentException("a craft attempt with nothing to craft is not an "
                    + "attempt; target was " + target);
        }
        if (target > needed) {
            throw new IllegalArgumentException("target " + target + " exceeds the outstanding "
                    + "quantity " + needed + "; crafting more than is asked for is overproduction");
        }
        if (failures < 0) {
            throw new IllegalArgumentException("negative failure count");
        }
    }

    /** Opens a fresh attempt in {@link CraftLifecycle#PLANNING}. */
    public static CraftAttempt open(RequestKey key, ItemStack prototype, int needed, int target,
            long generation) {
        return new CraftAttempt(key, prototype.copyWithCount(1), needed, target, generation, null, 0,
                CraftLifecycle.PLANNING);
    }

    public CraftAttempt withState(CraftLifecycle next) {
        return new CraftAttempt(key, prototype, needed, target, generation, craftId, failures, next);
    }

    public CraftAttempt withCraftId(@Nullable UUID id) {
        return new CraftAttempt(key, prototype, needed, target, generation, id, failures, state);
    }

    /** Records one more failure, escalating to {@link CraftLifecycle#CRAFT_ORPHANED} at the cap. */
    public CraftAttempt withFailure() {
        int next = failures + 1;
        CraftLifecycle nextState = next >= MAX_FAILURES ? CraftLifecycle.CRAFT_ORPHANED
                : CraftLifecycle.FAILED;
        return new CraftAttempt(key, prototype, needed, target, generation, craftId, next, nextState);
    }

    /**
     * @return whether the live request still matches what this attempt was opened for. Compared on
     *         AE2's definition of exactness -- same item <em>and</em> same component patch -- never on
     *         a bare {@code Item}.
     */
    public boolean fingerprintMatches(ItemStack liveExactStack, int liveNeeded) {
        return liveExactStack != null
                && !liveExactStack.isEmpty()
                && ItemStack.isSameItemSameComponents(liveExactStack, prototype)
                && liveNeeded == needed;
    }

    /** @return a short, stable description of the request identity this attempt is bound to. */
    public String fingerprint() {
        return key.colonyId() + "/" + key.requestId() + "/"
                + prototype.getItem() + "/" + prototype.getComponentsPatch().hashCode() + "/" + needed;
    }

    /**
     * Settles an attempt that comes off disk in {@link CraftLifecycle#SUBMISSION_IN_FLIGHT}.
     *
     * <h2>Why quarantine and not a guess</h2>
     * The bytes were written at the one moment when the bridge genuinely could not know whether AE2
     * had accepted a job. Resolving that as "it did not" would let the bridge submit a second job for
     * a request that already has one -- the duplicate-job window this round exists to close. Resolving
     * it as "it did" would leave the bridge waiting forever for output from a job that was never
     * created. Neither is knowable from here, so neither is assumed: the attempt is quarantined, the
     * bridge never resubmits for it, and any output the unproven job does produce simply appears in AE
     * storage where the ordinary stored-stock-first path collects it.
     *
     * <p>Note that this is the <em>secondary</em> guard. The primary one does not consult this record
     * at all -- see {@link CraftingPort#isAnyCpuCraftingExactly}.
     *
     * @return the quarantined attempt, or {@code this} when the state was unambiguous.
     */
    public CraftAttempt settleSubmissionAfterCrash() {
        if (!state.needsCrashResolution()) {
            return this;
        }
        return withState(CraftLifecycle.CRAFT_ORPHANED);
    }

    public void save(ValueOutput output) {
        key.save(output.child(TAG_KEY));
        output.store(TAG_PROTOTYPE, ItemStack.CODEC, prototype);
        output.putInt(TAG_NEEDED, needed);
        output.putInt(TAG_TARGET, target);
        output.putLong(TAG_GENERATION, generation);
        if (craftId != null) {
            output.store(TAG_CRAFT_ID, UUIDUtil.CODEC, craftId);
        }
        output.putInt(TAG_FAILURES, failures);
        output.putString(TAG_STATE, state.name());
    }

    /**
     * @return the persisted attempt, already crash-settled, or {@code null} when the input held none
     *         or held one that does not make sense.
     */
    @Nullable
    public static CraftAttempt load(ValueInput input) {
        RequestKey key = input.child(TAG_KEY).map(RequestKey::load).orElse(null);
        var prototype = input.read(TAG_PROTOTYPE, ItemStack.CODEC);
        if (key == null || prototype.isEmpty() || prototype.get().isEmpty()) {
            return null;
        }
        int needed = input.getInt(TAG_NEEDED).orElse(0);
        int target = input.getInt(TAG_TARGET).orElse(0);
        if (needed <= 0 || target <= 0 || target > needed) {
            // A record that does not describe a possible attempt is not resurrected as a guess.
            return null;
        }
        long generation = input.getLongOr(TAG_GENERATION, 0L);
        UUID craftId = input.read(TAG_CRAFT_ID, UUIDUtil.CODEC).orElse(null);
        int failures = Math.max(0, input.getInt(TAG_FAILURES).orElse(0));
        CraftLifecycle state = parseState(input.getString(TAG_STATE).orElse(null));
        CraftAttempt loaded = new CraftAttempt(key, prototype.get(), needed, target, generation,
                craftId, failures, state);
        // THE recovery rule, applied once, at the moment the bytes come off disk, so that no later
        // code path can see an ambiguous attempt and be tempted to resubmit for it.
        return loaded.settleSubmissionAfterCrash();
    }

    private static CraftLifecycle parseState(@Nullable String name) {
        if (name == null) {
            return CraftLifecycle.CRAFT_ORPHANED;
        }
        try {
            return CraftLifecycle.valueOf(name);
        } catch (IllegalArgumentException unknown) {
            // An unknown state written by a newer build: assume the most conservative one, which
            // never resubmits and never claims anything.
            return CraftLifecycle.CRAFT_ORPHANED;
        }
    }
}
