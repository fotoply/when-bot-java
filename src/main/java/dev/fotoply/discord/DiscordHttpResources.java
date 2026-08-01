package dev.fotoply.discord;

import discord4j.common.ReactorResources;
import io.netty.channel.ChannelOption;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.time.Duration;

/**
 * Transport tuning for the Discord REST client.
 *
 * <p>Reactor Netty pools keep-alive connections forever by default: no idle eviction, no max
 * lifetime and no response timeout. Discord (and any NAT/firewall between us and it) drops idle
 * TCP connections after a few minutes, often without a FIN we would notice, so a pooled connection
 * still looks usable long after the far end has gone away. When the bot has been quiet for a while
 * the next REST call picks one of those dead connections, writes the request into a black hole and
 * waits indefinitely. For an interaction that means Discord gives up after 3 seconds and shows
 * "the application did not respond" even though the bot did the work; for the hourly reminder sweep
 * it means the sweep stalls on the first channel it touches.
 *
 * <p>The pool here evicts idle connections long before they can go stale, and the response timeout
 * puts an upper bound on a request that gets no reply at all.
 */
public final class DiscordHttpResources {

    /**
     * Idle connections are dropped well before Discord or an intermediary can silently kill them.
     */
    static final Duration MAX_IDLE_TIME = Duration.ofSeconds(30);

    /**
     * Hard cap on connection age, so a long-lived connection cannot rot in place.
     */
    static final Duration MAX_LIFE_TIME = Duration.ofMinutes(5);

    /**
     * How often idle connections are swept out even while no request is in flight.
     */
    static final Duration EVICT_INTERVAL = Duration.ofSeconds(30);

    /**
     * Upper bound between network reads of a response, so a dead connection fails instead of hanging.
     */
    static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(20);

    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    static final Duration PENDING_ACQUIRE_TIMEOUT = Duration.ofSeconds(30);

    static final int MAX_CONNECTIONS = 50;

    private DiscordHttpResources() {
    }

    static ConnectionProvider connectionProvider() {
        return ConnectionProvider.builder("d4j-rest")
                .maxConnections(MAX_CONNECTIONS)
                .pendingAcquireTimeout(PENDING_ACQUIRE_TIMEOUT)
                .maxIdleTime(MAX_IDLE_TIME)
                .maxLifeTime(MAX_LIFE_TIME)
                .evictInBackground(EVICT_INTERVAL)
                // Prefer the most recently used connection: the least likely one to have gone stale.
                .lifo()
                .build();
    }

    static HttpClient httpClient() {
        return ReactorResources.newHttpClient(connectionProvider())
                .responseTimeout(RESPONSE_TIMEOUT)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) CONNECT_TIMEOUT.toMillis())
                .option(ChannelOption.SO_KEEPALIVE, true);
    }

    /**
     * REST-side resources. The gateway websocket keeps Discord4J's untouched defaults.
     */
    public static ReactorResources restReactorResources() {
        return ReactorResources.builder()
                .httpClient(httpClient())
                .build();
    }
}
