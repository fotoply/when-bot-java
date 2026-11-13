package dev.fotoply.discord.e2e;

import org.mockito.invocation.InvocationOnMock;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

/**
 * Builds the thin Mockito mocks the fake hands to the bot. Every method is either modelled
 * explicitly ({@link Builder#on}), passed through to the real Discord4J implementation
 * ({@link Builder#real}, used for the spec builders) or rejected: an unmodelled call is recorded as
 * a violation of the scenario and throws, so new production code that touches Discord forces a
 * conscious decision here instead of silently getting a null or another mock.
 */
final class Strict {

    private Strict() {
    }

    @FunctionalInterface
    interface Handler {
        Object handle(InvocationOnMock invocation) throws Throwable;
    }

    /** Thrown (and recorded) when the bot calls something the fake does not model. */
    static final class UnmodelledCallError extends AssertionError {
        UnmodelledCallError(String message) {
            super(message);
        }
    }

    static <T> Builder<T> mockOf(FakeDiscord discord, Class<T> type, String name) {
        return new Builder<>(discord, type, name);
    }

    /** The key under which a method is registered: {@code name(ParamType,ParamType)}. */
    static String signature(Method method) {
        return method.getName() + Arrays.stream(method.getParameterTypes())
                .map(Class::getSimpleName)
                .collect(Collectors.joining(",", "(", ")"));
    }

    static final class Builder<T> {
        private final FakeDiscord discord;
        private final Class<T> type;
        private final String name;
        private final Map<String, Handler> handlers = new HashMap<>();
        private final Set<String> real = new HashSet<>();

        private Builder(FakeDiscord discord, Class<T> type, String name) {
            this.discord = discord;
            this.type = type;
            this.name = name;
        }

        /** Answers {@code signature} (for example {@code "getMessageById(Snowflake)"}) from the fake's state. */
        Builder<T> on(String signature, Handler handler) {
            handlers.put(signature, handler);
            return this;
        }

        /** Lets Discord4J's own implementation run, which is what builder-returning methods need. */
        Builder<T> real(String... signatures) {
            real.addAll(Arrays.asList(signatures));
            return this;
        }

        T build() {
            return mock(type, withSettings().name(name).defaultAnswer(invocation -> {
                Method method = invocation.getMethod();
                String signature = signature(method);
                Handler handler = handlers.get(signature);
                if (handler != null) {
                    return handler.handle(invocation);
                }
                if (real.contains(signature)) {
                    return invocation.callRealMethod();
                }
                switch (signature) {
                    case "toString()":
                        return name;
                    case "hashCode()":
                        return System.identityHashCode(invocation.getMock());
                    case "equals(Object)":
                        return invocation.getMock() == invocation.getArgument(0);
                    default:
                        throw discord.unmodelled(type.getSimpleName() + " (" + name + ")", signature);
                }
            }));
        }
    }
}
