package dev.fotoply.discord;

import discord4j.common.ReactorResources;
import io.netty.channel.ChannelOption;
import org.junit.jupiter.api.Test;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DiscordHttpResourcesTest {

    @Test
    void connectionProvider_evictsIdleConnectionsLongBeforeDiscordDropsThem() {
        ConnectionProvider provider = DiscordHttpResources.connectionProvider();

        try {
            assertThat(provider.name()).isEqualTo("d4j-rest");
            assertThat(provider.maxConnections()).isEqualTo(DiscordHttpResources.MAX_CONNECTIONS);
            // The whole point of the pool tuning: idle connections must not survive long enough
            // to be silently killed by Discord or an intermediary while still looking reusable.
            assertThat(DiscordHttpResources.MAX_IDLE_TIME).isLessThan(Duration.ofMinutes(1));
            assertThat(DiscordHttpResources.MAX_LIFE_TIME).isGreaterThan(DiscordHttpResources.MAX_IDLE_TIME);
            assertThat(DiscordHttpResources.EVICT_INTERVAL).isLessThanOrEqualTo(DiscordHttpResources.MAX_IDLE_TIME);
        } finally {
            provider.dispose();
        }
    }

    @Test
    void httpClient_boundsRequestsSoADeadConnectionFailsInsteadOfHanging() {
        HttpClient client = DiscordHttpResources.httpClient();

        Map<ChannelOption<?>, ?> options = client.configuration().options();

        assertThat(client.configuration().responseTimeout()).isEqualTo(DiscordHttpResources.RESPONSE_TIMEOUT);
        assertThat(options.get(ChannelOption.CONNECT_TIMEOUT_MILLIS))
                .isEqualTo((int) DiscordHttpResources.CONNECT_TIMEOUT.toMillis());
        assertThat(options.get(ChannelOption.SO_KEEPALIVE)).isEqualTo(Boolean.TRUE);

        client.configuration().connectionProvider().dispose();
    }

    @Test
    void restReactorResources_usesTheTunedHttpClient() {
        ReactorResources resources = DiscordHttpResources.restReactorResources();

        assertThat(resources.getHttpClient().configuration().responseTimeout())
                .isEqualTo(DiscordHttpResources.RESPONSE_TIMEOUT);

        resources.getHttpClient().configuration().connectionProvider().dispose();
    }
}
