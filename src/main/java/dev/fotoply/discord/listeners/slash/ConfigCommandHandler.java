package dev.fotoply.discord.listeners.slash;

import dev.fotoply.discord.GlobalCommandRegistrar;
import dev.fotoply.discord.listeners.Replies;
import dev.fotoply.discord.listeners.WhenSetup;
import dev.fotoply.discord.service.ConfigService;
import dev.fotoply.discord.service.PermissionService;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.object.command.ApplicationCommandInteractionOption;
import discord4j.core.object.command.ApplicationCommandInteractionOptionValue;
import discord4j.core.object.entity.PartialMember;
import discord4j.rest.util.PermissionSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Optional;

@Component
public class ConfigCommandHandler implements SlashCommandHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(ConfigCommandHandler.class);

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
            return Replies.ephemeral(event, "Admin only command.");
        }

        String channelId = event.getInteraction().getChannelId().asString();
        if (event.getInteraction().getGuildId().isEmpty()) {
            return Replies.ephemeral(event, "This command can only run in a guild channel.");
        }

        Optional<ApplicationCommandInteractionOption> sub = event.getOptions().stream().findFirst();
        if (sub.isEmpty()) {
            return Replies.ephemeral(event, "Missing subcommand");
        }

        ApplicationCommandInteractionOption subcommand = sub.get();
        return switch (subcommand.getName()) {
            case "default-role" -> handleDefaultRoleConfig(event, channelId, subcommand);
            case "reminders" -> handleRemindersConfig(event, channelId, subcommand);
            case "ready" -> handleReadyConfig(event, channelId, subcommand);
            case "weekends-only" -> handleWeekendsOnlyConfig(event, channelId, subcommand);
            case "refresh-commands" -> handleRefreshCommands(event);
            default -> Replies.ephemeral(event, "Unknown config subcommand");
        };
    }

    /**
     * A refresh is a blocking REST call that can take longer than Discord's 3 second window for a
     * first response, so the reply is deferred and the work runs off the event thread.
     */
    private Mono<Void> handleRefreshCommands(ChatInputInteractionEvent event) {
        return event.deferReply().withEphemeral(true)
                .then(Mono.fromCallable(globalCommandRegistrar::refreshCommands)
                        .subscribeOn(Schedulers.boundedElastic())
                        .map(result -> "Commands refreshed (" + result.scope() + "). Synced: " + result.syncedCount() + ".")
                        .onErrorResume(refreshError -> {
                            LOGGER.warn("Failed refreshing commands", refreshError);
                            return Mono.just("Failed to refresh commands. Check logs for details.");
                        }))
                .flatMap(event::editReply)
                .then();
    }

    private Mono<Void> handleRemindersConfig(ChatInputInteractionEvent event, String channelId,
                                             ApplicationCommandInteractionOption subcommand) {
        String action = action(subcommand);
        if ("show".equals(action)) {
            return Replies.ephemeral(event, configService.remindersSummary(channelId));
        }
        if (!"set".equals(action)) {
            return Replies.ephemeral(event, "Unknown action");
        }

        Boolean enabled = booleanOption(subcommand, "enabled").orElse(null);
        Long intervalHours = longOption(subcommand, "interval_hours").orElse(null);
        Optional<String> startTime = presentTextOption(subcommand, "start_time");

        String validationError = configService.setReminders(channelId, enabled, intervalHours,
                startTime.orElse(null), startTime.isPresent());
        return Replies.ephemeral(event, validationError != null ? validationError : "Reminders config updated.");
    }

    private Mono<Void> handleReadyConfig(ChatInputInteractionEvent event, String channelId,
                                         ApplicationCommandInteractionOption subcommand) {
        String action = action(subcommand);
        if ("show".equals(action)) {
            return Replies.ephemeral(event, configService.readySummary(channelId));
        }
        if (!"set".equals(action)) {
            return Replies.ephemeral(event, "Unknown action");
        }

        Boolean enabled = booleanOption(subcommand, "enabled").orElse(null);
        Optional<String> delay = presentTextOption(subcommand, "delay");

        String validationError = configService.setReady(channelId, enabled, delay.orElse(null), delay.isPresent());
        return Replies.ephemeral(event, validationError != null ? validationError : "Ready config updated.");
    }

    private Mono<Void> handleWeekendsOnlyConfig(ChatInputInteractionEvent event, String channelId,
                                                ApplicationCommandInteractionOption subcommand) {
        return switch (action(subcommand)) {
            case "show" -> Replies.ephemeral(event, configService.weekendsOnlySummary(channelId));
            case "set" -> booleanOption(subcommand, "enabled")
                    .map(enabled -> {
                        configService.setWeekendsOnlyDefault(channelId, enabled);
                        return Replies.ephemeral(event, "Weekends-only default " + (enabled ? "enabled." : "disabled."));
                    })
                    .orElseGet(() -> Replies.ephemeral(event, "Missing enabled option."));
            default -> Replies.ephemeral(event, "Unknown action");
        };
    }

    private Mono<Void> handleDefaultRoleConfig(ChatInputInteractionEvent event, String channelId,
                                               ApplicationCommandInteractionOption subcommand) {
        return switch (action(subcommand)) {
            // A default role equal to the guild id is an @everyone from before that was refused: it means no role.
            case "show" -> Replies.ephemeral(event, configService.getDefaultRole(channelId)
                    .filter(roleId -> !WhenSetup.isEveryone(roleId, event.getInteraction().getGuildId()))
                    .map(roleId -> "Default role: <@&" + roleId + ">")
                    .orElse("Default role is not set."));
            case "clear" -> {
                configService.clearDefaultRole(channelId);
                yield Replies.ephemeral(event, "Default role cleared.");
            }
            case "set" -> valueOption(subcommand, "role")
                    .map(value -> WhenSetup.isEveryone(value.asSnowflake().asString(), event.getInteraction().getGuildId())
                            ? Replies.ephemeral(event, "@everyone cannot be the default role. "
                            + "Clear the default role to ask everyone who can see the channel.")
                            : value.asRole().flatMap(role -> {
                        configService.setDefaultRole(channelId, role.getId().asString());
                        return Replies.ephemeral(event, "Default role set to <@&" + role.getId().asString() + ">.");
                    }))
                    .orElseGet(() -> Replies.ephemeral(event, "Missing role option."));
            default -> Replies.ephemeral(event, "Unknown action");
        };
    }

    /** The subcommand's {@code action} option; a missing action means "show". */
    private static String action(ApplicationCommandInteractionOption subcommand) {
        return stringOption(subcommand, "action").orElse("show");
    }

    private static Optional<ApplicationCommandInteractionOptionValue> valueOption(
            ApplicationCommandInteractionOption subcommand, String name) {
        return subcommand.getOption(name).flatMap(ApplicationCommandInteractionOption::getValue);
    }

    private static Optional<String> stringOption(ApplicationCommandInteractionOption subcommand, String name) {
        return valueOption(subcommand, name).map(ApplicationCommandInteractionOptionValue::asString);
    }

    private static Optional<Boolean> booleanOption(ApplicationCommandInteractionOption subcommand, String name) {
        return valueOption(subcommand, name).map(ApplicationCommandInteractionOptionValue::asBoolean);
    }

    private static Optional<Long> longOption(ApplicationCommandInteractionOption subcommand, String name) {
        return valueOption(subcommand, name).map(ApplicationCommandInteractionOptionValue::asLong);
    }

    /**
     * Text of an option that was supplied, or empty if the option is absent. An option that is present
     * without a value yields "", so callers can tell "clear this" from "leave this alone".
     */
    private static Optional<String> presentTextOption(ApplicationCommandInteractionOption subcommand, String name) {
        return subcommand.getOption(name)
                .map(option -> option.getValue().map(ApplicationCommandInteractionOptionValue::asString).orElse(""));
    }
}
