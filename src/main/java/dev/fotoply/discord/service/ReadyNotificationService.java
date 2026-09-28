package dev.fotoply.discord.service;

import dev.fotoply.discord.ChannelConfigKeys;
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

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.*;

@Service
public class ReadyNotificationService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ReadyNotificationService.class);

    private final PollStore pollStore;
    private final ReminderService reminderService;
    private final GatewayDiscordClient client;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final Map<String, ScheduledFuture<?>> pending = new ConcurrentHashMap<>();

    public ReadyNotificationService(PollStore pollStore, ReminderService reminderService, GatewayDiscordClient client) {
        this.pollStore = pollStore;
        this.reminderService = reminderService;
        this.client = client;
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

                    return readyConfig(poll).flatMap(config -> {
                        if (!config.enabled()) {
                            cancelPending(pollId);
                            return Mono.empty();
                        }

                        if (alreadyNotified(poll)) {
                            // Also drops a notification armed for an intermediate change that has
                            // since been undone.
                            cancelPending(pollId);
                            return Mono.empty();
                        }

                        cancelPending(pollId);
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
                });
    }

    protected Mono<Void> sendReadyIfStillValid(String pollId) {
        Poll poll = pollStore.findById(pollId).orElse(null);
        if (poll == null || poll.isClosed() || alreadyNotified(poll)) {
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
                                    pollStore.markReadyNotified(pollId, System.currentTimeMillis(), poll.datesEveryoneCanAttend());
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

    Mono<ReadyConfig> readyConfig(Poll poll) {
        return guildIdForChannel(poll.getChannelId())
                .map(guildId -> {
                    boolean enabled = pollStore.getChannelConfig(guildId, poll.getChannelId(), ChannelConfigKeys.READY_ENABLED)
                            .map(Boolean::parseBoolean)
                            .orElse(true);

                    long delayMs = pollStore.getChannelConfig(guildId, poll.getChannelId(), ChannelConfigKeys.READY_DELAY_MS)
                            .flatMap(raw -> {
                                try {
                                    return Optional.of(Math.max(1_000L, Long.parseLong(raw)));
                                } catch (NumberFormatException _) {
                                    LOGGER.warn("Invalid ready delayMs '{}' for channel {}, falling back to default", raw, poll.getChannelId());
                                    return Optional.empty();
                                }
                            })
                            .orElse(300_000L);

                    return new ReadyConfig(enabled, delayMs);
                });
    }

    Mono<String> guildIdForChannel(String channelId) {
        return client.getChannelById(Snowflake.of(channelId))
                .ofType(GuildMessageChannel.class)
                .flatMap(channel -> channel.getGuild().map(guild -> guild.getId().asString()))
                .onErrorResume(resolveError -> {
                    LOGGER.warn("Failed to resolve guild id for ready channel {}", channelId, resolveError);
                    return Mono.empty();
                })
                .defaultIfEmpty("");
    }

    record ReadyConfig(boolean enabled, long delayMs) {
    }
}

