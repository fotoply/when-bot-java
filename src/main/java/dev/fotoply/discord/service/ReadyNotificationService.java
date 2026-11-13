package dev.fotoply.discord.service;

import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.PollStore;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.object.entity.channel.GuildMessageChannel;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.*;

@Service
public class ReadyNotificationService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ReadyNotificationService.class);

    private final PollStore pollStore;
    private final ReminderService reminderService;
    private final ConfigService configService;
    private final GatewayDiscordClient client;
    private final Clock clock;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final Map<String, ScheduledFuture<?>> pending = new ConcurrentHashMap<>();

    public ReadyNotificationService(PollStore pollStore, ReminderService reminderService, ConfigService configService,
                                    GatewayDiscordClient client, Clock clock) {
        this.pollStore = pollStore;
        this.reminderService = reminderService;
        this.configService = configService;
        this.client = client;
        this.clock = clock;
    }

    public void cancelPending(String pollId) {
        ScheduledFuture<?> future = pending.remove(pollId);
        if (future != null) {
            future.cancel(false);
        }
    }

    boolean hasPending(String pollId) {
        return pending.containsKey(pollId);
    }

    public Mono<Void> onPollActivity(String pollId) {
        Poll poll = pollStore.findById(pollId).orElse(null);
        if (poll == null) {
            return Mono.empty();
        }

        if (poll.isClosed()) {
            cancelPending(pollId);
            return Mono.empty();
        }

        return reminderService.responseStatusForPoll(poll)
                .flatMap(status -> {
                    if (!status.everyoneEligibleResponded()) {
                        cancelPending(pollId);
                        return Mono.empty();
                    }

                    ChannelSettings.Ready config = configService.settings(poll.getChannelId()).ready();
                    // Either way anything armed earlier is void: for a disabled channel, for an
                    // intermediate change that has since been undone, or to restart the quiet period.
                    cancelPending(pollId);
                    if (!config.enabled() || alreadyNotified(poll)) {
                        return Mono.empty();
                    }

                    ScheduledFuture<?> future = scheduler.schedule(
                            () -> sendReadyIfStillValid(pollId)
                                    .doOnError(error -> LOGGER.warn("Ready notification task failed for {}", pollId, error))
                                    .onErrorComplete()
                                    .subscribe(),
                            config.delayMs(),
                            TimeUnit.MILLISECONDS
                    );
                    pending.put(pollId, future);
                    return Mono.empty();
                });
    }

    protected Mono<Void> sendReadyIfStillValid(String pollId) {
        Poll poll = pollStore.findById(pollId).orElse(null);
        if (poll == null || poll.isClosed() || alreadyNotified(poll)) {
            cancelPending(pollId);
            return Mono.empty();
        }

        // Disabling ready notifications must hold for one that is already waiting. A changed delay
        // does not: what is armed keeps the delay it was armed with.
        if (!configService.settings(poll.getChannelId()).ready().enabled()) {
            cancelPending(pollId);
            return Mono.empty();
        }

        return reminderService.responseStatusForPoll(poll)
                .flatMap(status -> {
                    if (!status.everyoneEligibleResponded()) {
                        cancelPending(pollId);
                        return Mono.empty();
                    }

                    Mono<Void> notifyMono = client.getChannelById(Snowflake.of(poll.getChannelId()))
                            .ofType(GuildMessageChannel.class)
                            .flatMap(channel -> channel.createMessage("All set <@" + poll.getCreatorId() + "> everyone has responded.").then())
                            .then(Mono.fromRunnable(() -> {
                                try {
                                    pollStore.markReadyNotified(pollId, clock.millis(), poll.datesEveryoneCanAttend());
                                } catch (Exception e) {
                                    LOGGER.warn("Failed updating ready_notified_at for {}", pollId, e);
                                }
                                cancelPending(pollId);
                            }));

                    return notifyMono.onErrorResume(error -> {
                        LOGGER.warn("Ready notification failed for {}", pollId, error);
                        return Mono.empty();
                    });
                });
    }

    /**
     * The creator is told once that everyone has responded, and again only if the dates that suit
     * everyone have changed since - not for every vote edit that leaves them as they were.
     */
    static boolean alreadyNotified(Poll poll) {
        return poll.getReadyNotifiedAt() != null
                && poll.datesEveryoneCanAttend().equals(poll.getReadyNotifiedDates());
    }

    @PreDestroy
    public void stop() {
        scheduler.shutdownNow();
        pending.clear();
    }
}
