package dev.fotoply.discord.service;

import dev.fotoply.discord.Env;
import dev.fotoply.discord.store.Poll;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.GuildMessageChannel;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class PollUpdateBatchService {

    private static final Logger LOGGER = LoggerFactory.getLogger(PollUpdateBatchService.class);
    private static final long DEFAULT_BATCH_DELAY_MS = 750L;

    private final PollService pollService;
    private final PollMessageService pollMessageService;
    private final GatewayDiscordClient client;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final ConcurrentHashMap<String, ScheduledFuture<?>> pending = new ConcurrentHashMap<>();
    private final Map<String, PollRounds> rounds = new HashMap<>();
    private final long batchDelayMs;

    @Autowired
    public PollUpdateBatchService(
            PollService pollService,
            PollMessageService pollMessageService,
            GatewayDiscordClient client
    ) {
        this.pollService = pollService;
        this.pollMessageService = pollMessageService;
        this.client = client;
        this.batchDelayMs = Math.max(0L, resolveBatchDelayMs());
    }

    public void scheduleRefresh(String pollId) {
        cancel(pollId);

        if (batchDelayMs <= 0L) {
            subscribeToFlush(pollId);
            return;
        }

        AtomicReference<ScheduledFuture<?>> futureRef = new AtomicReference<>();
        ScheduledFuture<?> future = scheduler.schedule(() -> {
            try {
                subscribeToFlush(pollId);
            } finally {
                pending.remove(pollId, futureRef.get());
            }
        }, batchDelayMs, TimeUnit.MILLISECONDS);
        futureRef.set(future);
        pending.put(pollId, future);
    }

    private void subscribeToFlush(String pollId) {
        requestFlush(pollId).onErrorComplete().subscribe();
    }

    public Mono<Void> flushNow(String pollId) {
        cancel(pollId);
        return requestFlush(pollId);
    }

    public void cancel(String pollId) {
        ScheduledFuture<?> future = pending.remove(pollId);
        if (future != null) {
            future.cancel(false);
        }
    }

    /**
     * Asks for a refresh of the poll and returns a Mono that completes once a refresh that started
     * after this call has finished. A poll has at most one round running and at most one queued, and
     * both live in {@link #rounds} under the monitor, which is only ever held for a few field
     * reads/writes: a request joins the queued round (creating it if needed), and a round is started
     * only when none is running, so two rounds of one poll can never overlap and a request that
     * arrives mid-round is always covered by the round that follows it.
     */
    private Mono<Void> requestFlush(String pollId) {
        Round toRun = null;
        Round joined;
        synchronized (this) {
            PollRounds poll = rounds.computeIfAbsent(pollId, _ -> new PollRounds());
            if (poll.queued == null) {
                poll.queued = new Round();
            }
            joined = poll.queued;
            if (poll.running == null) {
                poll.running = joined;
                poll.queued = null;
                toRun = joined;
            }
        }
        if (toRun != null) {
            run(pollId, toRun);
        }
        // The sink hands every waiter its own subscription, so one waiter cancelling cannot cancel
        // the refresh or fail the other waiters.
        return joined.done.asMono();
    }

    private void run(String pollId, Round round) {
        Mono.defer(() -> flushPoll(pollId)).subscribe(
                null,
                error -> {
                    LOGGER.warn("Poll refresh failed for {}", pollId, error);
                    finish(pollId, round, error);
                },
                () -> finish(pollId, round, null));
    }

    // Releases the round's waiters and then either starts the queued follow-up or retires the poll's
    // entry. Failing here still leaves the poll usable: the entry is already advanced or removed.
    private void finish(String pollId, Round round, Throwable error) {
        Round next = null;
        synchronized (this) {
            PollRounds poll = rounds.get(pollId);
            if (poll != null && poll.running == round) {
                next = poll.queued;
                poll.running = next;
                poll.queued = null;
                if (next == null) {
                    rounds.remove(pollId);
                }
            }
        }
        if (error == null) {
            round.done.tryEmitEmpty();
        } else {
            round.done.tryEmitError(error);
        }
        if (next != null) {
            run(pollId, next);
        }
    }

    protected Mono<Void> flushPoll(String pollId) {
        Poll poll = pollService.findPoll(pollId).orElse(null);
        if (poll == null) {
            return Mono.empty();
        }

        return refreshPollMessage(pollId)
                .then(Mono.<Void>fromRunnable(() -> pollService.recordPollActivity(pollId)))
                .onErrorResume(error -> {
                    LOGGER.warn("Failed flushing poll {}", pollId, error);
                    return Mono.fromRunnable(() -> {
                    });
                });
    }

    private Mono<Void> refreshPollMessage(String pollId) {
        Poll poll = pollService.findPoll(pollId).orElse(null);
        if (poll == null) {
            return Mono.empty();
        }
        if (poll.getMessageId() == null || poll.getMessageId().isBlank()) {
            return Mono.empty();
        }

        return client.getChannelById(Snowflake.of(poll.getChannelId()))
                .ofType(GuildMessageChannel.class)
                .flatMap(channel -> channel.getMessageById(Snowflake.of(poll.getMessageId()))
                        .flatMap(message -> channel.getGuild()
                                .map(guild -> Optional.of(guild.getId()))
                                .defaultIfEmpty(Optional.empty())
                                .flatMap(guildId -> editPollMessage(poll, message, guildId))))
                .onErrorResume(error -> {
                    LOGGER.warn("Failed refreshing poll message for {}", pollId, error);
                    return Mono.fromRunnable(() -> {
                    });
                });
    }

    protected Mono<Void> editPollMessage(Poll poll, Message message, Optional<Snowflake> guildId) {
        return pollMessageService.edit(message, poll, guildId);
    }

    private static long resolveBatchDelayMs() {
        String raw = Env.getOrDefault("WHEN_POLL_UPDATE_BATCH_DELAY_MS", String.valueOf(DEFAULT_BATCH_DELAY_MS));
        try {
            return Long.parseLong(raw.trim());
        } catch (Exception parseError) {
            LOGGER.warn("Invalid WHEN_POLL_UPDATE_BATCH_DELAY_MS '{}', falling back to {}", raw, DEFAULT_BATCH_DELAY_MS, parseError);
            return DEFAULT_BATCH_DELAY_MS;
        }
    }

    @PreDestroy
    public void stop() {
        scheduler.shutdownNow();
        pending.clear();
        List<Round> released = new ArrayList<>();
        synchronized (this) {
            rounds.values().forEach(poll -> {
                released.add(poll.running);
                if (poll.queued != null) {
                    released.add(poll.queued);
                }
            });
            rounds.clear();
        }
        // A refresh that is still in flight finds its entry gone and does not start a follow-up.
        released.forEach(round -> round.done.tryEmitEmpty());
    }

    private static final class PollRounds {
        private Round running;
        private Round queued;
    }

    private static final class Round {
        private final Sinks.Empty<Void> done = Sinks.empty();
    }
}
