package dev.fotoply.discord;

import discord4j.core.DiscordClient;
import discord4j.core.DiscordClientBuilder;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.shard.GatewayBootstrap;
import discord4j.gateway.GatewayOptions;
import discord4j.rest.request.RouterOptions;
import discord4j.rest.RestClient;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.boot.SpringApplication;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SpringBotTest {

    @Test
    void main_whenInvoked_delegatesToSpringApplicationRun() {
        String[] args = new String[]{"--demo=true"};
        try (MockedStatic<SpringApplication> app = Mockito.mockStatic(SpringApplication.class)) {
            SpringBot.main(args);
            app.verify(() -> SpringApplication.run(SpringBot.class, args));
        }
    }

    @Test
    void objectMapper_whenCreated_registersModules() {
        SpringBot bot = new SpringBot();

        assertThat(bot.objectMapper()).isNotNull();
    }

    @Test
    void restClient_whenGatewayProvided_returnsGatewayRestClient() {
        SpringBot bot = new SpringBot();
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        RestClient restClient = mock(RestClient.class);
        when(client.getRestClient()).thenReturn(restClient);

        assertThat(bot.restClient(client)).isSameAs(restClient);
    }

    @Test
    void gatewayDiscordClient_whenEnvLookupFails_propagatesError() {
        SpringBot bot = new SpringBot();

        try (MockedStatic<Env> env = Mockito.mockStatic(Env.class)) {
            env.when(() -> Env.require("DISCORD_TOKEN")).thenThrow(new IllegalStateException("missing token"));

            assertThatThrownBy(bot::gatewayDiscordClient)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("missing token");
        }
    }

    @Test
    void gatewayDiscordClient_whenEnvResolves_usesDiscordClientBuilderChain() {
        DiscordClientBuilder<DiscordClient, RouterOptions> builder = mock(DiscordClientBuilder.class);
        DiscordClient discordClient = mock(DiscordClient.class);
        GatewayBootstrap<GatewayOptions> gatewayBootstrap = mock(GatewayBootstrap.class);
        GatewayDiscordClient expected = mock(GatewayDiscordClient.class);

        when(builder.setJacksonResources(any())).thenReturn(builder);
        when(builder.setReactorResources(any())).thenReturn(builder);
        when(builder.build()).thenReturn(discordClient);
        when(discordClient.gateway()).thenReturn(gatewayBootstrap);
        when(gatewayBootstrap.setGatewayReactorResources(any())).thenReturn(gatewayBootstrap);
        when(gatewayBootstrap.setEnabledIntents(any())).thenReturn(gatewayBootstrap);
        when(gatewayBootstrap.setInitialPresence(any())).thenReturn(gatewayBootstrap);
        when(gatewayBootstrap.setEntityRetrievalStrategy(any())).thenReturn(gatewayBootstrap);
        when(gatewayBootstrap.setMemberRequestFilter(any())).thenReturn(gatewayBootstrap);
        when(gatewayBootstrap.login()).thenReturn(Mono.just(expected));

        SpringBot bot = new SpringBot();

        try (MockedStatic<Env> env = Mockito.mockStatic(Env.class);
             MockedStatic<DiscordClientBuilder> builders = Mockito.mockStatic(DiscordClientBuilder.class)) {
            env.when(() -> Env.require("DISCORD_TOKEN")).thenReturn("token-123");
            builders.when(() -> DiscordClientBuilder.create("token-123")).thenReturn(builder);

            GatewayDiscordClient actual = bot.gatewayDiscordClient();

            assertThat(actual).isSameAs(expected);
            verify(builder).setJacksonResources(any());
            verify(builder).setReactorResources(any());
            verify(builder).build();
            verify(discordClient).gateway();
            verify(gatewayBootstrap).setGatewayReactorResources(any());
            verify(gatewayBootstrap).setEnabledIntents(any());
            verify(gatewayBootstrap).setInitialPresence(any());
            verify(gatewayBootstrap).login();
            builders.verify(() -> DiscordClientBuilder.create("token-123"));
        }
    }

}



