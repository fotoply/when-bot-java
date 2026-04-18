package dev.fotoply.discord;

import discord4j.common.JacksonResources;
import discord4j.common.util.Snowflake;
import discord4j.discordjson.json.ApplicationCommandData;
import discord4j.discordjson.json.ApplicationCommandRequest;
import discord4j.rest.RestClient;
import discord4j.rest.service.ApplicationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.jspecify.annotations.NonNull;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class GlobalCommandRegistrar implements ApplicationRunner {

    private static final Logger LOGGER = LoggerFactory.getLogger(GlobalCommandRegistrar.class);

    private final RestClient client;

    public GlobalCommandRegistrar(RestClient client) {
        this.client = client;
    }

    @Override
    public void run(@NonNull ApplicationArguments args) throws IOException {
        syncCommands(false);
    }

    public RefreshCommandsResult refreshCommands() throws IOException {
        return syncCommands(true);
    }

    private RefreshCommandsResult syncCommands(boolean pruneStale) throws IOException {
        JacksonResources mapper = JacksonResources.create();
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();

        List<ApplicationCommandRequest> commands = new ArrayList<>();
        Resource[] commandResources = resolver.getResources("classpath*:commands/*.json");
        if (commandResources.length == 0) {
            throw new IOException("No command definitions found on the classpath under commands/*.json");
        }
        for (Resource resource : commandResources) {
            commands.add(mapper.getObjectMapper().readValue(resource.getInputStream(), ApplicationCommandRequest.class));
        }
        Set<String> expectedNames = commands.stream().map(ApplicationCommandRequest::name).collect(Collectors.toSet());

        ApplicationService applicationService = client.getApplicationService();
        long appId = Objects.requireNonNull(client.getApplicationId().block(), "Discord application id must not be null");
        String guildId = resolveGuildId();

        if (guildId != null && !guildId.isBlank()) {
            long guildSnowflake = Snowflake.of(guildId).asLong();
            int deleted = pruneStale ? pruneGuildCommands(applicationService, appId, guildSnowflake, expectedNames) : 0;
            List<ApplicationCommandData> synced = applicationService.bulkOverwriteGuildApplicationCommand(appId, guildSnowflake, commands)
                    .doOnNext(cmd -> LOGGER.info("Registered guild command {}", cmd.name()))
                    .doOnError(e -> LOGGER.error("Failed guild command registration", e))
                    .collectList()
                    .block();
            return new RefreshCommandsResult("guild", deleted, synced == null ? 0 : synced.size());
        } else {
            int deleted = pruneStale ? pruneGlobalCommands(applicationService, appId, expectedNames) : 0;
            List<ApplicationCommandData> synced = applicationService.bulkOverwriteGlobalApplicationCommand(appId, commands)
                    .doOnNext(cmd -> LOGGER.info("Registered global command {}", cmd.name()))
                    .doOnError(e -> LOGGER.error("Failed global command registration", e))
                    .collectList()
                    .block();
            return new RefreshCommandsResult("global", deleted, synced == null ? 0 : synced.size());
        }
    }

    private int pruneGlobalCommands(ApplicationService applicationService, long appId, Set<String> expectedNames) {
        Map<String, ApplicationCommandData> discordCommands = applicationService.getGlobalApplicationCommands(appId)
                .collectMap(ApplicationCommandData::name)
                .block();
        if (discordCommands == null) {
            return 0;
        }

        return (int) discordCommands.values().stream()
                .filter(command -> !expectedNames.contains(command.name()))
                .peek(command -> {
                    long commandId = command.id().asLong();
                    applicationService.deleteGlobalApplicationCommand(appId, commandId).block();
                    LOGGER.info("Deleted stale global command {}", command.name());
                })
                .count();
    }

    private int pruneGuildCommands(ApplicationService applicationService, long appId, long guildId, Set<String> expectedNames) {
        Map<String, ApplicationCommandData> discordCommands = applicationService.getGuildApplicationCommands(appId, guildId)
                .collectMap(ApplicationCommandData::name)
                .block();
        if (discordCommands == null) {
            return 0;
        }

        return (int) discordCommands.values().stream()
                .filter(command -> !expectedNames.contains(command.name()))
                .peek(command -> {
                    long commandId = command.id().asLong();
                    applicationService.deleteGuildApplicationCommand(appId, guildId, commandId).block();
                    LOGGER.info("Deleted stale guild command {}", command.name());
                })
                .count();
    }

    public record RefreshCommandsResult(String scope, int deletedCount, int syncedCount) {
    }

    String resolveGuildId() {
        return Env.getOrDefault("GUILD_ID", "");
    }
}
