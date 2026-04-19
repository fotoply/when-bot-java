package dev.fotoply.discord.listeners.slash;

import dev.fotoply.discord.service.PermissionService;
import dev.fotoply.discord.service.ReminderService;
import discord4j.common.util.Snowflake;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.object.command.ApplicationCommandInteractionOption;
import discord4j.core.object.entity.PartialMember;
import discord4j.rest.util.PermissionSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.Optional;

@Component
public class RemindCommandHandler implements SlashCommandHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(RemindCommandHandler.class);

    private final ReminderService reminderService;
    private final PermissionService permissionService;

    public RemindCommandHandler(ReminderService reminderService, PermissionService permissionService) {
        this.reminderService = reminderService;
        this.permissionService = permissionService;
    }

    @Override
    public String commandName() {
        return "remind";
    }

    @Override
    public Mono<Void> handle(ChatInputInteractionEvent event) {
        String channelId = event.getInteraction().getChannelId().asString();
        String guildId = event.getInteraction().getGuildId().map(Snowflake::asString).orElse("<dm-or-unknown>");
        String userId = event.getInteraction().getUser().getId().asString();
        LOGGER.info("Remind command received: guildId={}, channelId={}, userId={}", guildId, channelId, userId);

        return event.getInteraction().getMember()
                .map(PartialMember::getBasePermissions)
                .orElse(Mono.just(PermissionSet.none()))
                .onErrorResume(permissionError -> {
                    LOGGER.warn("Remind command permission lookup failed: guildId={}, channelId={}, userId={}", guildId, channelId, userId, permissionError);
                    return Mono.just(PermissionSet.none());
                })
                .flatMap(perms -> handleForPermissions(event, perms));
    }

    private Mono<Void> handleForPermissions(ChatInputInteractionEvent event, PermissionSet perms) {
        String channelId = event.getInteraction().getChannelId().asString();
        String userId = event.getInteraction().getUser().getId().asString();
        if (!permissionService.isAdmin(perms)) {
            LOGGER.info("Remind command denied: channelId={}, userId={}, reason=not-admin", channelId, userId);
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Admin only command.");
        }

        Optional<ApplicationCommandInteractionOption> sub = event.getOptions().stream().findFirst();
        if (sub.isEmpty() || !"now".equals(sub.get().getName())) {
            LOGGER.info("Remind command rejected: channelId={}, userId={}, reason=unknown-subcommand, subcommand={}",
                    channelId, userId, sub.map(ApplicationCommandInteractionOption::getName).orElse("<none>"));
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Unknown remind subcommand");
        }

        LOGGER.info("Remind command executing sweep: channelId={}, userId={}", channelId, userId);
        return event.deferReply().withEphemeral(true)
                .then(reminderService.sendReminders(true, channelId))
                .flatMap(sentCount -> {
                    LOGGER.info("Remind command sweep complete: channelId={}, userId={}, pollBatchesReminded={}", channelId, userId, sentCount);
                    return event.editReply("Reminder sweep completed. Poll batches reminded: " + sentCount);
                })
                .then();
    }
}

