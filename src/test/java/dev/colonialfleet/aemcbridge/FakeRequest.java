package dev.colonialfleet.aemcbridge;

import com.minecolonies.api.colony.requestsystem.request.IRequest;
import com.minecolonies.api.colony.requestsystem.request.RequestState;
import com.minecolonies.api.colony.requestsystem.requestable.IRequestable;
import com.minecolonies.api.colony.requestsystem.token.IToken;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Builds MineColonies {@code IRequest} instances for tests.
 * <p>
 * {@code IRequest} has 34 methods and only three of them matter to the bridge -- {@code getId},
 * {@code getState} and {@code getRequest}. A dynamic proxy answers those honestly and returns
 * type-appropriate defaults for the rest, which keeps the test focused on the eligibility rule
 * instead of on 31 irrelevant stubs.
 */
final class FakeRequest {

    private static final AtomicInteger TOKEN_SEQ = new AtomicInteger();

    private FakeRequest() {
    }

    /** @return a distinct, equality-stable token. */
    static IToken<?> newToken() {
        int id = TOKEN_SEQ.incrementAndGet();
        return (IToken<?>) Proxy.newProxyInstance(FakeRequest.class.getClassLoader(),
                new Class<?>[] { IToken.class }, (proxy, method, args) -> switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> id;
                    case "toString" -> "token#" + id;
                    case "getIdentifier" -> id;
                    default -> defaultFor(method.getReturnType());
                });
    }

    static IRequest<?> of(IRequestable requestable, RequestState state) {
        return of(requestable, state, newToken());
    }

    static IRequest<?> of(IRequestable requestable, RequestState state, IToken<?> token) {
        return (IRequest<?>) Proxy.newProxyInstance(FakeRequest.class.getClassLoader(),
                new Class<?>[] { IRequest.class }, (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> token;
                    case "getState" -> state;
                    case "getRequest" -> requestable;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "request(" + state + ", " + requestable + ")";
                    default -> defaultFor(method.getReturnType());
                });
    }

    private static Object defaultFor(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == void.class) {
            return null;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == double.class) {
            return 0.0d;
        }
        if (type == float.class) {
            return 0.0f;
        }
        return 0;
    }
}
