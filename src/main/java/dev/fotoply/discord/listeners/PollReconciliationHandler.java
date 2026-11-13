package dev.fotoply.discord.listeners;

import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.service.ReminderService;
import dev.fotoply.discord.store.Poll;
import discord4j.common.util.Snowflake;
import discord4j.core.event.domain.lifecycle.ReadyEvent;
import discord4j.core.object.entity.channel.GuildMessageChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

@Component
public class PollReconciliationHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(PollReconciliationHandler.class);

    private final PollService pollService;
    private final ReminderService reminderService;

    public PollReconciliationHandler(PollService pollService, ReminderService reminderService) {
        this.pollService = pollService;
        this.reminderService = reminderService;
    }

    public Mono<Void> reconcileOpenPolls(ReadyEvent event) {
        return Mono.fromRunnable(() -> {
            for (Poll poll : pollService.listOpenPolls()) {
                if (poll.getMessageId() == null || poll.getMessageId().isBlank()) {
                    try {
                        if (pollService.closePollIfOpen(poll.getId())) {
                            reminderService.deleteTrackedReminder(poll).subscribe();
                        }
                    } catch (Exception e) {
                        LOGGER.warn("Failed to auto-close poll without message id {}", poll.getId(), e);
                    }
                    continue;
                }

                event.getClient().getChannelById(Snowflake.of(poll.getChannelId()))
                        .ofType(GuildMessageChannel.class)
                        .doOnNext(channel -> recordGuildIfMissing(poll, channel))
                        .flatMap(channel -> channel.getMessageById(Snowflake.of(poll.getMessageId())))
                        .onErrorResume(fetchError -> {
                            String message = fetchError.getMessage() == null ? "" : fetchError.getMessage();
                            if (message.contains("Unknown Channel") || message.contains("Unknown Message")) {
                                try {
                                    if (pollService.closePollIfOpen(poll.getId())) {
                                        // Gone with its channel there is nothing to delete; otherwise the reminder is still there.
                                        return reminderService.deleteTrackedReminder(poll).then(Mono.empty());
                                    }
                                } catch (Exception e) {
                                    LOGGER.warn("Failed to close stale poll {}", poll.getId(), e);
                                }
                            } else {
                                LOGGER.warn("Non-fatal reconciliation error for poll {}", poll.getId(), fetchError);
                            }
                            return Mono.empty();
                        })
                        .subscribe();
            }
        });
    }

    /** Polls created before guilds were recorded learn theirs here, from the channel they live in. */
    private void recordGuildIfMissing(Poll poll, GuildMessageChannel channel) {
        if (poll.getGuildId() != null) {
            return;
        }
        try {
            pollService.setPollGuild(poll.getId(), channel.getGuildId().asString());
        } catch (Exception e) {
            LOGGER.warn("Failed recording the guild of poll {}", poll.getId(), e);
        }
    }
}

