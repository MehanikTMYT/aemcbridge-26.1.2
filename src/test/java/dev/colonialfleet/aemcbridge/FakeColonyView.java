package dev.colonialfleet.aemcbridge;

import com.minecolonies.api.colony.requestsystem.request.IRequest;
import com.minecolonies.api.colony.requestsystem.request.RequestState;
import com.minecolonies.api.colony.requestsystem.requestable.Stack;
import com.minecolonies.api.colony.requestsystem.token.IToken;
import com.minecolonies.api.colony.requestsystem.token.StandardToken;

import net.minecraft.world.item.ItemStack;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A colony's request graph, standing in for a running server.
 *
 * <h2>What is real here and what is not</h2>
 * Real: the {@link StandardToken}s (MineColonies' own production token class, the thing whose UUID
 * the bridge persists and rebuilds), the {@link Stack} requestables (MineColonies' own production
 * requestable, including its {@code matchDamage}/{@code matchNBT} flags), the {@link RequestState}
 * values and the {@link ItemStack}s with their real data components.
 * <p>
 * Not real: the colony object, the citizen manager and the request manager, none of which can exist
 * outside a running server. What replaces them is a list and a map -- pure data, no behaviour, and
 * emphatically no decision. Nothing in this class is asked whether an operation is permitted, whether
 * an escrow is safe, or how much may be extracted; those are all answered by the production classes
 * under test.
 *
 * <h2>Why the tokens are real</h2>
 * The whole request-identity property of Round 20 is "a persisted UUID rebuilds into a token
 * MineColonies accepts as equal". Substituting a proxy token would test the bridge against a stand-in
 * for the very thing being asserted. {@code StandardToken.equals} compares nothing but the
 * identifier, so the lookup below is the same equality MineColonies' own datastore performs.
 */
final class FakeColonyView implements ColonyRequestView {

    private final int colonyId;
    private boolean available = true;

    /** citizenIndex -> that citizen's open requests, in order. */
    private final List<List<IRequest<?>>> byCitizen = new ArrayList<>();
    /** token identifier -> live request, i.e. the datastore. */
    private final Map<UUID, IRequest<?>> byToken = new LinkedHashMap<>();

    int lookupCalls;
    int openRequestCalls;

    FakeColonyView(int colonyId) {
        this.colonyId = colonyId;
    }

    // ---------------------------------------------------------------- building the graph

    /** Adds a citizen with no open requests, so scans have something to walk past. */
    FakeColonyView addIdleCitizen() {
        byCitizen.add(new ArrayList<>());
        return this;
    }

    /**
     * Adds a citizen holding one exact, serviceable request.
     *
     * @return the token, so a test can later cancel or mutate that exact request.
     */
    IToken<?> addExactRequest(ItemStack exact, int count) {
        return addRequest(new Stack(exact.copyWithCount(1), true, true, ItemStack.EMPTY, count, count),
                RequestState.IN_PROGRESS);
    }

    IToken<?> addRequest(Object requestable, RequestState state) {
        StandardToken token = new StandardToken(UUID.randomUUID());
        IRequest<?> request = FakeRequest.of(
                (com.minecolonies.api.colony.requestsystem.requestable.IRequestable) requestable, state, token);
        List<IRequest<?>> owner = new ArrayList<>();
        owner.add(request);
        byCitizen.add(owner);
        byToken.put(token.getIdentifier(), request);
        return token;
    }

    /** Replaces the live request behind a token, exactly as a state transition would. */
    void transition(IToken<?> token, RequestState state) {
        IRequest<?> existing = byToken.get((UUID) token.getIdentifier());
        if (existing == null) {
            return;
        }
        IRequest<?> replacement = FakeRequest.of(existing.getRequest(), state, token);
        byToken.put((UUID) token.getIdentifier(), replacement);
        replaceInCitizens(token, replacement);
    }

    /** Replaces the requestable behind a token -- a quantity or item change mid-flight. */
    void mutate(IToken<?> token, ItemStack exact, int count) {
        IRequest<?> replacement = FakeRequest.of(
                new Stack(exact.copyWithCount(1), true, true, ItemStack.EMPTY, count, count),
                RequestState.IN_PROGRESS, token);
        byToken.put((UUID) token.getIdentifier(), replacement);
        replaceInCitizens(token, replacement);
    }

    /** Removes a token from the datastore entirely, as cleanup after RECEIVED does. */
    void forget(IToken<?> token) {
        byToken.remove((UUID) token.getIdentifier());
        for (List<IRequest<?>> owner : byCitizen) {
            owner.removeIf(r -> r.getId().equals(token));
        }
    }

    private void replaceInCitizens(IToken<?> token, IRequest<?> replacement) {
        for (List<IRequest<?>> owner : byCitizen) {
            for (int i = 0; i < owner.size(); i++) {
                if (owner.get(i).getId().equals(token)) {
                    owner.set(i, replacement);
                }
            }
        }
    }

    void setAvailable(boolean available) {
        this.available = available;
    }

    // ---------------------------------------------------------------- ColonyRequestView

    @Override
    public int colonyId() {
        return colonyId;
    }

    @Override
    public boolean isAvailable() {
        return available;
    }

    @Override
    public int citizenCount() {
        return available ? byCitizen.size() : 0;
    }

    @Override
    public List<IRequest<?>> openRequestsAt(int citizenIndex) {
        openRequestCalls++;
        if (!available || citizenIndex < 0 || citizenIndex >= byCitizen.size()) {
            return List.of();
        }
        return List.copyOf(byCitizen.get(citizenIndex));
    }

    @Override
    @Nullable
    public IRequest<?> lookup(RequestKey key) {
        lookupCalls++;
        if (!available || key == null || key.colonyId() != colonyId) {
            return null;
        }
        return byToken.get(key.requestId());
    }
}
