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
import java.util.Objects;

@Component
public class GlobalCommandRegistrar implements ApplicationRunner {

    private static final Logger LOGGER = LoggerFactory.getLogger(GlobalCommandRegistrar.class);

    private final RestClient client;

    public GlobalCommandRegistrar(RestClient client) {
        this.client = client;
    }

    @Override
    public void run(@NonNull ApplicationArguments args) throws IOException {
        refreshCommands();
    }

    /**
     * Replaces the whole command set for the configured scope with the definitions on the classpath.
     * Discord's bulk overwrite also drops commands that are no longer defined, so no separate cleanup is needed.
     */
    public RefreshCommandsResult refreshCommands() throws IOException {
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

        ApplicationService applicationService = client.getApplicationService();
        long appId = Objects.requireNonNull(client.getApplicationId().block(), "Discord application id must not be null");
        String guildId = resolveGuildId();

        if (guildId != null && !guildId.isBlank()) {
            long guildSnowflake = parseGuildId(guildId);
            List<ApplicationCommandData> synced = applicationService.bulkOverwriteGuildApplicationCommand(appId, guildSnowflake, commands)
                    .doOnNext(cmd -> LOGGER.info("Registered guild command {}", cmd.name()))
                    .doOnError(e -> LOGGER.error("Failed guild command registration", e))
                    .collectList()
                    .block();
            return new RefreshCommandsResult("guild", Objects.requireNonNull(synced).size());
        } else {
            List<ApplicationCommandData> synced = applicationService.bulkOverwriteGlobalApplicationCommand(appId, commands)
                    .doOnNext(cmd -> LOGGER.info("Registered global command {}", cmd.name()))
                    .doOnError(e -> LOGGER.error("Failed global command registration", e))
                    .collectList()
                    .block();
            return new RefreshCommandsResult("global", Objects.requireNonNull(synced).size());
        }
    }

    public record RefreshCommandsResult(String scope, int syncedCount) {
    }

    /** A placeholder or typo in GUILD_ID would otherwise abort startup with a bare NumberFormatException. */
    private static long parseGuildId(String guildId) {
        try {
            return Snowflake.of(guildId.strip()).asLong();
        } catch (NumberFormatException invalid) {
            throw new IllegalStateException("GUILD_ID must be the numeric id of a server, but is \"" + guildId
                    + "\". Correct it, or remove GUILD_ID to register the commands globally.", invalid);
        }
    }

    String resolveGuildId() {
        return Env.getOrDefault("GUILD_ID", "");
    }
}
