package dev.fotoply.discord;

import com.fasterxml.jackson.databind.ObjectMapper;
import discord4j.common.JacksonResources;
import discord4j.core.DiscordClientBuilder;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.object.presence.ClientActivity;
import discord4j.core.object.presence.ClientPresence;
import discord4j.core.retriever.EntityRetrievalStrategy;
import discord4j.core.shard.MemberRequestFilter;
import discord4j.gateway.intent.Intent;
import discord4j.gateway.intent.IntentSet;
import discord4j.rest.RestClient;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class SpringBot {

    public static void main(String[] args) {
        SpringApplication.run(SpringBot.class, args);
    }

    @Bean
    public GatewayDiscordClient gatewayDiscordClient() {
        String token = Env.require("DISCORD_TOKEN");
        return DiscordClientBuilder.create(token)
                .setJacksonResources(JacksonResources.create())
                .build()
                .gateway()
                .setEnabledIntents(IntentSet.of(Intent.GUILDS, Intent.GUILD_MEMBERS, Intent.GUILD_PRESENCES, Intent.GUILD_MESSAGES, Intent.MESSAGE_CONTENT))
                .setInitialPresence(ignore -> ClientPresence.online(ClientActivity.listening("/when")))
                .setEntityRetrievalStrategy(EntityRetrievalStrategy.STORE_FALLBACK_REST)
                .setMemberRequestFilter(MemberRequestFilter.all())
                .login()
                .block();
    }

    @Bean
    public ObjectMapper objectMapper() {
        return new ObjectMapper().findAndRegisterModules();
    }

    @Bean
    public RestClient restClient(GatewayDiscordClient client) {
        return client.getRestClient();
    }
}
