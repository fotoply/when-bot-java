package dev.fotoply.discord;

import discord4j.common.JacksonResources;
import discord4j.common.util.Snowflake;
import discord4j.discordjson.json.ApplicationCommandRequest;
import discord4j.rest.RestClient;
import discord4j.rest.service.ApplicationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

@Component
public class GlobalCommandRegistrar implements ApplicationRunner {

    private static final Logger LOGGER = LoggerFactory.getLogger(GlobalCommandRegistrar.class);

    private final RestClient client;

    public GlobalCommandRegistrar(RestClient client) {
        this.client = client;
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        JacksonResources mapper = JacksonResources.create();
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();

        List<ApplicationCommandRequest> commands = new ArrayList<>();
        for (Resource resource : resolver.getResources("commands/*.json")) {
            commands.add(mapper.getObjectMapper().readValue(resource.getInputStream(), ApplicationCommandRequest.class));
        }

        ApplicationService applicationService = client.getApplicationService();
        long appId = client.getApplicationId().block();
        String guildId = resolveGuildId();

        if (guildId != null && !guildId.isBlank()) {
            applicationService.bulkOverwriteGuildApplicationCommand(appId, Snowflake.of(guildId).asLong(), commands)
                    .doOnNext(cmd -> LOGGER.info("Registered guild command {}", cmd.name()))
                    .doOnError(e -> LOGGER.error("Failed guild command registration", e))
                    .blockLast();
        } else {
            applicationService.bulkOverwriteGlobalApplicationCommand(appId, commands)
                    .doOnNext(cmd -> LOGGER.info("Registered global command {}", cmd.name()))
                    .doOnError(e -> LOGGER.error("Failed global command registration", e))
                    .blockLast();
        }
    }

    String resolveGuildId() {
        return Env.getOrDefault("GUILD_ID", "");
    }
}
