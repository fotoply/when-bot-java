package dev.fotoply.discord.listeners.slash;

import dev.fotoply.discord.GlobalCommandRegistrar;
import dev.fotoply.discord.service.ConfigService;
import dev.fotoply.discord.service.PermissionService;
import discord4j.common.util.Snowflake;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.object.command.ApplicationCommandInteractionOption;
import discord4j.core.object.command.ApplicationCommandInteractionOptionValue;
import discord4j.core.object.entity.PartialMember;
import discord4j.rest.util.PermissionSet;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.Optional;

@Component
public class ConfigCommandHandler implements SlashCommandHandler {

    private final ConfigService configService;
    private final PermissionService permissionService;
    private final GlobalCommandRegistrar globalCommandRegistrar;

    public ConfigCommandHandler(ConfigService configService,
                                PermissionService permissionService,
                                GlobalCommandRegistrar globalCommandRegistrar) {
        this.configService = configService;
        this.permissionService = permissionService;
        this.globalCommandRegistrar = globalCommandRegistrar;
    }

    @Override
    public String commandName() {
        return "config";
    }

    @Override
    public Mono<Void> handle(ChatInputInteractionEvent event) {
        return event.getInteraction().getMember()
                .map(PartialMember::getBasePermissions)
                .orElse(Mono.just(PermissionSet.none()))
                .flatMap(perms -> handleInternal(event, perms));
    }

    private Mono<Void> handleInternal(ChatInputInteractionEvent event, PermissionSet perms) {
        if (!permissionService.isAdmin(perms)) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Admin only command.");
        }

        String guildId = event.getInteraction().getGuildId().map(Snowflake::asString).orElse(null);
        String channelId = event.getInteraction().getChannelId().asString();
        if (guildId == null) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("This command can only run in a guild channel.");
        }

        Optional<ApplicationCommandInteractionOption> sub = event.getOptions().stream().findFirst();
        if (sub.isEmpty()) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Missing subcommand");
        }

        return switch (sub.get().getName()) {
            case "default-role" -> handleDefaultRoleConfig(event, guildId, channelId, sub.get());
            case "reminders" -> handleRemindersConfig(event, guildId, channelId, sub.get());
            case "ready" -> handleReadyConfig(event, guildId, channelId, sub.get());
            case "refresh-commands" -> handleRefreshCommands(event);
            default -> event.reply()
                    .withEphemeral(true)
                    .withContent("Unknown config subcommand");
        };
    }

    private Mono<Void> handleRefreshCommands(ChatInputInteractionEvent event) {
        try {
            GlobalCommandRegistrar.RefreshCommandsResult result = globalCommandRegistrar.refreshCommands();
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Commands refreshed (" + result.scope() + "). Deleted: "
                            + result.deletedCount() + ", synced: " + result.syncedCount() + ".");
        } catch (Exception e) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Failed to refresh commands. Check logs for details.");
        }
    }

    private Mono<Void> handleRemindersConfig(ChatInputInteractionEvent event, String guildId, String channelId,
                                             ApplicationCommandInteractionOption subcommand) {
        String action = subcommand.getOption("action")
                .flatMap(ApplicationCommandInteractionOption::getValue)
                .map(ApplicationCommandInteractionOptionValue::asString)
                .orElse("show");

        if ("show".equals(action)) {
            return event.reply().withEphemeral(true)
                    .withContent(configService.remindersSummary(guildId, channelId));
        }

        if (!"set".equals(action)) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Unknown action");
        }

        Boolean enabled = subcommand.getOption("enabled")
                .flatMap(ApplicationCommandInteractionOption::getValue)
                .map(ApplicationCommandInteractionOptionValue::asBoolean)
                .orElse(null);

        Long intervalHours = subcommand.getOption("interval_hours")
                .flatMap(ApplicationCommandInteractionOption::getValue)
                .map(ApplicationCommandInteractionOptionValue::asLong)
                .orElse(null);

        boolean hasStartTime = subcommand.getOption("start_time").isPresent();
        String startTime = subcommand.getOption("start_time")
                .map(option -> option.getValue().map(ApplicationCommandInteractionOptionValue::asString).orElse(""))
                .orElse(null);

        String validationError = configService.setReminders(guildId, channelId, enabled, intervalHours, startTime, hasStartTime);
        if (validationError != null) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent(validationError);
        }

        return event.reply()
                .withEphemeral(true)
                .withContent("Reminders config updated.");
    }

    private Mono<Void> handleReadyConfig(ChatInputInteractionEvent event, String guildId, String channelId,
                                         ApplicationCommandInteractionOption subcommand) {
        String action = subcommand.getOption("action")
                .flatMap(ApplicationCommandInteractionOption::getValue)
                .map(ApplicationCommandInteractionOptionValue::asString)
                .orElse("show");

        if ("show".equals(action)) {
            return event.reply().withEphemeral(true)
                    .withContent(configService.readySummary(guildId, channelId));
        }

        if (!"set".equals(action)) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Unknown action");
        }

        Boolean enabled = subcommand.getOption("enabled")
                .flatMap(ApplicationCommandInteractionOption::getValue)
                .map(ApplicationCommandInteractionOptionValue::asBoolean)
                .orElse(null);

        boolean hasDelay = subcommand.getOption("delay").isPresent();
        String delayRaw = subcommand.getOption("delay")
                .map(option -> option.getValue().map(ApplicationCommandInteractionOptionValue::asString).orElse(""))
                .orElse(null);

        String validationError = configService.setReady(guildId, channelId, enabled, delayRaw, hasDelay);
        if (validationError != null) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent(validationError);
        }

        return event.reply()
                .withEphemeral(true)
                .withContent("Ready config updated.");
    }

    private Mono<Void> handleDefaultRoleConfig(ChatInputInteractionEvent event, String guildId, String channelId,
                                               ApplicationCommandInteractionOption subcommand) {
        String action = subcommand.getOption("action")
                .flatMap(ApplicationCommandInteractionOption::getValue)
                .map(ApplicationCommandInteractionOptionValue::asString)
                .orElse("show");

        return switch (action) {
            case "show" -> {
                Optional<String> value = configService.getDefaultRole(guildId, channelId);
                yield event.reply()
                        .withEphemeral(true)
                        .withContent(value.map(roleId -> "Default role: <@&" + roleId + ">")
                                .orElse("Default role is not set."));
            }
            case "clear" -> {
                configService.clearDefaultRole(guildId, channelId);
                yield event.reply()
                        .withEphemeral(true)
                        .withContent("Default role cleared.");
            }
            case "set" -> subcommand.getOption("role")
                    .flatMap(ApplicationCommandInteractionOption::getValue)
                    .map(value -> value.asRole().flatMap(role -> {
                        configService.setDefaultRole(guildId, channelId, role.getId().asString());
                        return event.reply()
                                .withEphemeral(true)
                                .withContent("Default role set to <@&" + role.getId().asString() + ">.");
                    }))
                    .orElseGet(() -> event.reply()
                            .withEphemeral(true)
                            .withContent("Missing role option."));
            default -> event.reply()
                    .withEphemeral(true)
                    .withContent("Unknown action");
        };
    }
}

