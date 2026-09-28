package dev.fotoply.discord.listeners;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.service.PermissionService;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.service.PollUpdateBatchService;
import dev.fotoply.discord.store.Poll;
import discord4j.core.event.domain.interaction.ButtonInteractionEvent;
import discord4j.core.event.domain.interaction.MessageInteractionEvent;
import discord4j.core.object.entity.Member;
import discord4j.core.object.entity.Message;
import discord4j.rest.util.PermissionSet;
import org.springframework.stereotype.Component;
import org.jspecify.annotations.NonNull;
import reactor.core.publisher.Mono;

@Component
public class PollInteractionHandler {

    private final PollService pollService;
    private final PermissionService permissionService;
    private final PollUpdateBatchService pollUpdateBatchService;

    public PollInteractionHandler(PollService pollService, PermissionService permissionService,
                                  PollUpdateBatchService pollUpdateBatchService) {
        this.pollService = pollService;
        this.permissionService = permissionService;
        this.pollUpdateBatchService = pollUpdateBatchService;
    }

    public @NonNull Mono<Void> handleButton(@NonNull ButtonInteractionEvent event) {
        String customId = event.getCustomId();
        if (customId.startsWith(InteractionIds.TOGGLE_PREFIX)) {
            return onToggle(event, customId);
        }
        if (customId.startsWith(InteractionIds.TOGGLE_ALL_PREFIX)) {
            return onToggleAll(event, customId);
        }
        if (customId.startsWith(InteractionIds.VIEW_PREFIX)) {
            return onView(event, customId);
        }
        if (customId.startsWith(InteractionIds.CLOSE_PREFIX)) {
            return onClose(event, customId);
        }
        return Mono.empty();
    }

    public @NonNull Mono<Void> handleMessageContext(@NonNull MessageInteractionEvent event) {
        if (!"Reopen poll".equals(event.getCommandName())) {
            return Mono.empty();
        }

        return event.getInteraction().getMember()
                .map(Member::getBasePermissions)
                .orElse(Mono.just(PermissionSet.none()))
                .flatMap(perms -> handleMessageContextForPermissions(event, perms));
    }

    private @NonNull Mono<Void> onToggle(@NonNull ButtonInteractionEvent event, @NonNull String customId) {
        String[] parts = customId.split(":", 4);
        if (parts.length != 4) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Invalid vote action.");
        }

        String pollId = parts[2];
        String date = parts[3];
        String userId = event.getInteraction().getUser().getId().asString();

        try {
            if (!pollService.toggleDateVote(pollId, date, userId)) {
                return event.reply()
                        .withEphemeral(true)
                        .withContent("Vote rejected. Poll may be closed or date invalid.");
            }
        } catch (Exception e) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Vote failed: " + e.getMessage());
        }

        pollUpdateBatchService.scheduleRefresh(pollId);
        return event.deferEdit();
    }

    private @NonNull Mono<Void> onToggleAll(@NonNull ButtonInteractionEvent event, @NonNull String customId) {
        String pollId = customId.substring(InteractionIds.TOGGLE_ALL_PREFIX.length());
        String userId = event.getInteraction().getUser().getId().asString();

        try {
            if (!pollService.toggleAllVotes(pollId, userId)) {
                return event.reply()
                        .withEphemeral(true)
                        .withContent("Toggle all rejected. Poll may be closed or missing.");
            }
        } catch (Exception e) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Toggle all failed: " + e.getMessage());
        }

        pollUpdateBatchService.scheduleRefresh(pollId);
        return event.deferEdit();
    }

    private @NonNull Mono<Void> onView(@NonNull ButtonInteractionEvent event, @NonNull String customId) {
        String pollId = customId.substring(InteractionIds.VIEW_PREFIX.length());
        Poll poll = pollService.findPoll(pollId).orElse(null);
        if (poll == null || poll.isClosed()) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Cannot toggle view for this poll.");
        }

        Poll.ViewMode next = poll.getViewMode() == Poll.ViewMode.LIST ? Poll.ViewMode.GRID : Poll.ViewMode.LIST;
        try {
            pollService.setPollViewMode(pollId, next);
        } catch (Exception e) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Failed to update view mode.");
        }

        return event.deferEdit()
                .then(pollUpdateBatchService.flushNow(pollId));
    }

    private @NonNull Mono<Void> onClose(@NonNull ButtonInteractionEvent event, @NonNull String customId) {
        String pollId = customId.substring(InteractionIds.CLOSE_PREFIX.length());
        Poll poll = pollService.findPoll(pollId).orElse(null);
        if (poll == null) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Poll not found.");
        }

        String userId = event.getInteraction().getUser().getId().asString();
        return event.getInteraction().getMember()
                .map(Member::getBasePermissions)
                .orElse(Mono.just(PermissionSet.none()))
                .flatMap(perms -> handleCloseWithPermissions(event, poll, pollId, userId, perms));
    }

    private @NonNull Mono<Void> handleMessageContextForPermissions(@NonNull MessageInteractionEvent event,
                                                                            @NonNull PermissionSet perms) {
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
            return refreshThenAnswer(event, poll.getId(), "Poll is already open. Poll message refreshed.");
        }

        try {
            pollService.reopenPollById(poll.getId());
        } catch (Exception e) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Failed to reopen poll.");
        }

        return refreshThenAnswer(event, poll.getId(), "Poll reopened.");
    }

    /**
     * Refreshing the poll message can mean fetching members, downloading avatars and rendering the
     * grid, which easily outlasts Discord's 3 second window for a first response. Acknowledge first.
     */
    private @NonNull Mono<Void> refreshThenAnswer(@NonNull MessageInteractionEvent event, @NonNull String pollId,
                                                  @NonNull String answer) {
        return event.deferReply().withEphemeral(true)
                .then(Mono.defer(() -> pollUpdateBatchService.flushNow(pollId)))
                .then(Mono.defer(() -> event.editReply(answer)))
                .then();
    }

    private @NonNull Mono<Void> handleCloseWithPermissions(@NonNull ButtonInteractionEvent event,
                                                                     @NonNull Poll poll,
                                                                     @NonNull String pollId,
                                                                     @NonNull String userId,
                                                                     @NonNull PermissionSet perms) {
        boolean isAdmin = permissionService.isAdmin(perms);
        if (!permissionService.canManagePoll(poll, userId, isAdmin)) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Only poll creator or admin can close this poll.");
        }

        try {
            if (!pollService.closePollIfOpen(pollId)) {
                return event.reply()
                        .withEphemeral(true)
                        .withContent("Poll is already closed.");
            }
            pollService.cancelReadyNotification(pollId);
        } catch (Exception e) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Close failed.");
        }

        return event.deferEdit()
                .then(pollUpdateBatchService.flushNow(pollId));
    }
}


