package dev.fotoply.discord.listeners;

import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.service.ReadyNotificationService;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.event.domain.lifecycle.ReadyEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * A "everyone has responded" notification waits out its quiet period in memory, so a restart loses it.
 * Whenever the bot is connected, every open poll gets the check it would get after a vote: polls that
 * are complete and whose creator has not been told yet are armed again, all others are left alone.
 */
@Component
public class ReadyNotificationRearmListener {

    private static final Logger LOGGER = LoggerFactory.getLogger(ReadyNotificationRearmListener.class);

    private final PollService pollService;
    private final ReadyNotificationService readyNotificationService;

    public ReadyNotificationRearmListener(GatewayDiscordClient client, PollService pollService,
                                          ReadyNotificationService readyNotificationService) {
        this.pollService = pollService;
        this.readyNotificationService = readyNotificationService;
        client.on(ReadyEvent.class, event -> rearmOpenPolls())
                .onErrorResume(error -> {
                    LOGGER.warn("Re-arming ready notifications failed", error);
                    return Mono.empty();
                })
                .subscribe();
    }

    Mono<Void> rearmOpenPolls() {
        return Flux.defer(() -> Flux.fromIterable(pollService.listOpenPolls()))
                // One poll whose channel cannot be reached must not keep the others from being checked.
                .concatMap(poll -> readyNotificationService.onPollActivity(poll.getId())
                        .onErrorResume(error -> {
                            LOGGER.warn("Could not re-arm the ready notification of poll {}", poll.getId(), error);
                            return Mono.empty();
                        }))
                .then();
    }
}
