package dev.fotoply.discord.service;

import dev.fotoply.discord.Env;
import dev.fotoply.discord.listeners.PollAttachmentService;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.PollStore;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.GuildMessageChannel;
import discord4j.core.spec.MessageEditMono;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import dev.fotoply.discord.util.PollRender;

@Service
public class PollUpdateBatchService {

    private static final Logger LOGGER = LoggerFactory.getLogger(PollUpdateBatchService.class);
    private static final long DEFAULT_BATCH_DELAY_MS = 750L;

    private final PollService pollService;
    private final PollStore pollStore;
    private final PollAttachmentService pollAttachmentService;
    private final GatewayDiscordClient client;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final ConcurrentHashMap<String, ScheduledFuture<?>> pending = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, FlushState> flushStates = new ConcurrentHashMap<>();
    private final long batchDelayMs;

    @Autowired
    public PollUpdateBatchService(
            PollService pollService,
            PollStore pollStore,
            PollAttachmentService pollAttachmentService,
            GatewayDiscordClient client
    ) {
        this(pollService, pollStore, pollAttachmentService, client, resolveBatchDelayMs());
    }

    PollUpdateBatchService(
            PollService pollService,
            PollStore pollStore,
            PollAttachmentService pollAttachmentService,
            GatewayDiscordClient client,
            long batchDelayMs
    ) {
        this.pollService = pollService;
        this.pollStore = pollStore;
        this.pollAttachmentService = pollAttachmentService;
        this.client = client;
        this.batchDelayMs = Math.max(0L, batchDelayMs);
    }

    public void scheduleRefresh(String pollId) {
        cancel(pollId);

        if (batchDelayMs <= 0L) {
            requestFlush(pollId).subscribe(
                    _ -> {
                    },
                    error -> LOGGER.warn("Poll refresh flush failed for {}", pollId, error)
            );
            return;
        }

        AtomicReference<ScheduledFuture<?>> futureRef = new AtomicReference<>();
        ScheduledFuture<?> future = scheduler.schedule(() -> {
            try {
                requestFlush(pollId).subscribe(
                        _ -> {
                        },
                        error -> LOGGER.warn("Poll refresh flush failed for {}", pollId, error)
                );
            } finally {
                pending.remove(pollId, futureRef.get());
            }
        }, batchDelayMs, TimeUnit.MILLISECONDS);
        futureRef.set(future);
        pending.put(pollId, future);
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

    private Mono<Void> requestFlush(String pollId) {
        FlushState state = flushStates.computeIfAbsent(pollId, _ -> new FlushState());
        boolean shouldStartDrain = false;
        CompletableFuture<Void> completion;
        synchronized (state) {
            state.dirty = true;
            if (!state.running) {
                state.running = true;
                state.completion = new CompletableFuture<>();
                shouldStartDrain = true;
            }
            completion = state.completion;
        }

        if (shouldStartDrain) {
            drainFlushQueue(pollId, state).subscribe();
        }
        return Mono.fromFuture(completion);
    }

    private Mono<Void> drainFlushQueue(String pollId, FlushState state) {
        return Mono.defer(() -> {
            boolean shouldFlush;
            synchronized (state) {
                shouldFlush = state.dirty;
                state.dirty = false;
            }
            if (!shouldFlush) {
                synchronized (state) {
                    state.running = false;
                    state.completion.complete(null);
                }
                flushStates.remove(pollId, state);
                return Mono.empty();
            }
            return flushPoll(pollId).then(drainFlushQueue(pollId, state));
        });
    }

    protected Mono<Void> flushPoll(String pollId) {
        Poll poll = pollService.findPoll(pollId).orElse(null);
        if (poll == null) {
            return Mono.<Void>empty();
        }

        return Mono.fromRunnable(() -> {
                    try {
                        pollStore.persistPollSnapshot(pollId);
                    } catch (Exception e) {
                        throw new PollRefreshException("Failed to persist poll snapshot for " + pollId, e);
                    }
                })
                .then(refreshPollMessage(pollId))
                .then(Mono.<Void>fromRunnable(() -> pollService.recordPollActivity(pollId)))
                .onErrorResume(error -> {
                    if (error instanceof PollRefreshException refreshError) {
                        LOGGER.warn(refreshError.getMessage(), refreshError.getCause());
                    } else {
                        LOGGER.warn("Failed flushing poll {}", pollId, error);
                    }
                    return Mono.<Void>fromRunnable(() -> {
                    });
                });
    }

    private Mono<Void> refreshPollMessage(String pollId) {
        Poll poll = pollService.findPoll(pollId).orElse(null);
        if (poll == null) {
            return Mono.<Void>empty();
        }
        if (poll.getMessageId() == null || poll.getMessageId().isBlank()) {
            return Mono.<Void>empty();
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
                    return Mono.<Void>fromRunnable(() -> {
                    });
                });
    }

    protected Mono<Void> editPollMessage(Poll poll, Message message, Optional<Snowflake> guildId) {
        return pollAttachmentService.buildGridImageFile(poll, guildId, client)
                .flatMap(gridImage -> {
                    MessageEditMono editMono = message.edit()
                            .withContentOrNull(PollRender.buildContent(poll))
                            .withComponents(PollRender.buildComponents(poll))
                            .withAttachmentsOrNull(List.of());
                    if (gridImage.isPresent()) {
                        editMono = editMono.withFiles(gridImage.get());
                    }
                    return editMono.then();
                });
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
        flushStates.forEach((_, state) -> {
            synchronized (state) {
                state.running = false;
                state.dirty = false;
                state.completion.complete(null);
            }
        });
        flushStates.clear();
    }

    private static final class FlushState {
        private boolean running;
        private boolean dirty;
        private CompletableFuture<Void> completion = CompletableFuture.completedFuture(null);
    }

    private static final class PollRefreshException extends RuntimeException {
        private PollRefreshException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}






