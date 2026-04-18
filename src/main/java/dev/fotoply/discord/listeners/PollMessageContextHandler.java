package dev.fotoply.discord.listeners;

import dev.fotoply.discord.service.PermissionService;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.util.PollRender;
import discord4j.core.event.domain.interaction.MessageInteractionEvent;
import discord4j.core.object.entity.Message;
import discord4j.rest.util.PermissionSet;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.List;

@Component
public class PollMessageContextHandler {

    private final PollService pollService;
    private final PermissionService permissionService;
    private final PollAttachmentService pollAttachmentService;

    public PollMessageContextHandler(PollService pollService, PermissionService permissionService,
                                     PollAttachmentService pollAttachmentService) {
        this.pollService = pollService;
        this.permissionService = permissionService;
        this.pollAttachmentService = pollAttachmentService;
    }

    public Mono<Void> handleMessageContext(MessageInteractionEvent event) {
        if (!"Reopen poll".equals(event.getCommandName())) {
            return Mono.empty();
        }

        return event.getInteraction().getMember()
                .map(member -> member.getBasePermissions())
                .orElse(Mono.just(PermissionSet.none()))
                .flatMap(perms -> handleMessageContextForPermissions(event, perms));
    }

    private Mono<Void> handleMessageContextForPermissions(MessageInteractionEvent event, PermissionSet perms) {
        if (!permissionService.isAdmin(perms)) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Only admins can reopen polls.");
        }

        Message target = event.getResolvedMessage();
        Poll poll = pollService.findPollByMessage(target.getId().asString()).orElse(null);
        if (poll == null) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Selected message is not a poll.");
        }
        if (!poll.isClosed()) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Poll is already open.");
        }

        try {
            pollService.reopenPollById(poll.getId());
            pollService.recordPollActivity(poll.getId());
        } catch (Exception e) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Failed to reopen poll.");
        }

        return pollAttachmentService.buildGridImageFile(poll, event.getInteraction().getGuildId(), event.getClient())
                .flatMap(gridImage -> {
                    var editMono = target.edit()
                            .withContentOrNull(PollRender.buildContent(poll))
                            .withComponents(PollRender.buildComponents(poll))
                            .withAttachmentsOrNull(List.of());
                    if (gridImage.isPresent()) {
                        editMono = editMono.withFiles(gridImage.get());
                    }

                    return editMono.then(event.reply()
                            .withEphemeral(true)
                            .withContent("Poll reopened."));
                })
                .onErrorResume(_ -> event.reply().withEphemeral(true)
                        .withContent("Poll reopened but original message could not be edited."));
    }
}

