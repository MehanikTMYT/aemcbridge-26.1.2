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

import com.minecolonies.api.colony.requestsystem.request.IRequest;
import com.minecolonies.api.colony.requestsystem.token.IToken;
import com.minecolonies.api.colony.requestsystem.token.StandardToken;

import net.minecraft.core.UUIDUtil;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;

import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/**
 * The stable, persistent identity of one MineColonies request, as this bridge records it on disk.
 *
 * <h2>Why this is not a composite key of our own invention</h2>
 * MineColonies already owns a persistent request identity: every request carries an
 * {@link IToken}, and the production implementation
 * {@link StandardToken} is a wrapper around a {@link UUID} that is written to and read from the
 * colony's request datastore. {@code StandardToken.equals} compares nothing but
 * {@link IToken#getIdentifier()}, so a token reconstructed from a persisted UUID is equal to the
 * live one and can be handed straight back to
 * {@code IRequestManager.getRequestForToken(...)}.
 * <p>
 * That is the whole design: the bridge persists the {@code UUID} and rebuilds the token on demand.
 * Nothing here uses object identity, {@code hashCode()}, a {@code BlockPos}, a list index or a tick
 * counter, all of which the brief rules out and all of which would be wrong for exactly the same
 * reason -- they do not survive a restart.
 *
 * <h2>Requests we refuse rather than guess about</h2>
 * {@link #of} returns {@code null} when a request's token identifier is not a {@code UUID}. A
 * derived surrogate (hashing {@code toString()}, say) would be persistable but would <em>not</em>
 * round-trip through {@code getRequestForToken}, so the bridge could never afterwards ask whether
 * that request is still open. A request whose identity cannot be re-found is a request that must
 * not be serviced.
 *
 * @param colonyId  the colony the request belongs to; scopes the identity so two colonies can never
 *                  collide even in the impossible case of a repeated UUID.
 * @param requestId the request token's own persistent UUID.
 */
public record RequestKey(int colonyId, UUID requestId) {

    private static final String TAG_COLONY = "colonyId";
    private static final String TAG_REQUEST = "requestId";

    public RequestKey {
        if (requestId == null) {
            throw new IllegalArgumentException("a request key needs a request UUID");
        }
    }

    /**
     * @return the key for this request, or {@code null} when the request does not expose a
     *         UUID-shaped persistent identity.
     */
    @Nullable
    public static RequestKey of(int colonyId, @Nullable IRequest<?> request) {
        if (request == null) {
            return null;
        }
        return ofToken(colonyId, request.getId());
    }

    /** @return the key for this token, or {@code null} when its identifier is not a {@code UUID}. */
    @Nullable
    public static RequestKey ofToken(int colonyId, @Nullable IToken<?> token) {
        if (token == null) {
            return null;
        }
        Object identifier = token.getIdentifier();
        if (!(identifier instanceof UUID uuid)) {
            return null;
        }
        return new RequestKey(colonyId, uuid);
    }

    /**
     * Rebuilds a token that MineColonies will accept as equal to the original.
     *
     * @return a token equal to the one this key was derived from.
     */
    public IToken<?> toToken() {
        return new StandardToken(requestId);
    }

    public void save(ValueOutput output) {
        output.putInt(TAG_COLONY, colonyId);
        output.store(TAG_REQUEST, UUIDUtil.CODEC, requestId);
    }

    /** @return the persisted key, or {@code null} when the record held none. */
    @Nullable
    public static RequestKey load(ValueInput input) {
        var colonyId = input.getInt(TAG_COLONY);
        var requestId = input.read(TAG_REQUEST, UUIDUtil.CODEC);
        if (colonyId.isEmpty() || requestId.isEmpty()) {
            return null;
        }
        return new RequestKey(colonyId.get(), requestId.get());
    }
}
