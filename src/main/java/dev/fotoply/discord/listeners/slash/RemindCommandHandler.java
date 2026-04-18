package dev.fotoply.discord.listeners.slash;

import dev.fotoply.discord.service.PermissionService;
import dev.fotoply.discord.service.ReminderService;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.object.command.ApplicationCommandInteractionOption;
import discord4j.rest.util.PermissionSet;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.Optional;

@Component
public class RemindCommandHandler implements SlashCommandHandler {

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
        return event.getInteraction().getMember()
                .map(member -> member.getBasePermissions())
                .orElse(Mono.just(PermissionSet.none()))
                .flatMap(perms -> handleForPermissions(event, perms));
    }

    private Mono<Void> handleForPermissions(ChatInputInteractionEvent event, PermissionSet perms) {
        if (!permissionService.isAdmin(perms)) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Admin only command.");
        }

        Optional<ApplicationCommandInteractionOption> sub = event.getOptions().stream().findFirst();
        if (sub.isEmpty() || !"now".equals(sub.get().getName())) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Unknown remind subcommand");
        }

        String channelId = event.getInteraction().getChannelId().asString();
        return reminderService.sendReminders(true, channelId)
                .flatMap(sentCount -> event.reply().withEphemeral(true)
                        .withContent("Reminder sweep completed. Poll batches reminded: " + sentCount));
    }
}

