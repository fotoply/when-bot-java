package dev.fotoply.discord.service;

import dev.fotoply.discord.Env;
import dev.fotoply.discord.listeners.PollAttachmentService;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.util.PollRender;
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
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class PollUpdateBatchService {

    private static final Logger LOGGER = LoggerFactory.getLogger(PollUpdateBatchService.class);
    private static final long DEFAULT_BATCH_DELAY_MS = 750L;

    private final PollService pollService;
    private final PollAttachmentService pollAttachmentService;
    private final ReminderService reminderService;
    private final GatewayDiscordClient client;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final ConcurrentHashMap<String, ScheduledFuture<?>> pending = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, FlushState> flushStates = new ConcurrentHashMap<>();
    private final long batchDelayMs;

    @Autowired
    public PollUpdateBatchService(
            PollService pollService,
            PollAttachmentService pollAttachmentService,
            ReminderService reminderService,
            GatewayDiscordClient client
    ) {
        this.pollService = pollService;
        this.pollAttachmentService = pollAttachmentService;
        this.reminderService = reminderService;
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
        requestFlush(pollId)
                .doOnError(error -> LOGGER.warn("Poll refresh flush failed for {}", pollId, error))
                .onErrorComplete()
                .subscribe();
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

    // Every mutation of a FlushState happens inside a flushStates remapping function, so the map's
    // per-key lock is what keeps a poll to a single drain loop. Guarding the state with its own lock
    // instead leaves a window between "look the state up" and "claim it" in which one caller can
    // queue an update nobody drains, or two callers can each start a drain and edit the same message
    // at once - which is how a poll ends up with a stale or half-applied refresh.
    private Mono<Void> requestFlush(String pollId) {
        AtomicReference<CompletableFuture<Void>> completion = new AtomicReference<>();
        AtomicBoolean shouldStartDrain = new AtomicBoolean(false);

        FlushState state = flushStates.compute(pollId, (_, existing) -> {
            FlushState current = existing == null ? new FlushState() : existing;
            current.dirty = true;
            if (!current.running) {
                current.running = true;
                current.completion = new CompletableFuture<>();
                shouldStartDrain.set(true);
            }
            completion.set(current.completion);
            return current;
        });

        if (shouldStartDrain.get()) {
            // A drain that dies without releasing its state would strand the poll: the state stays
            // marked running so no later request starts a new drain, and every caller waiting on this
            // completion blocks forever. Retire the state and fail the waiters instead.
            drainFlushQueue(pollId, state)
                    .onErrorResume(error -> {
                        LOGGER.warn("Poll refresh drain failed for {}", pollId, error);
                        flushStates.remove(pollId, state);
                        state.completion.completeExceptionally(error);
                        return Mono.empty();
                    })
                    .subscribe();
        }
        return Mono.fromFuture(completion.get());
    }

    private Mono<Void> drainFlushQueue(String pollId, FlushState state) {
        return Mono.defer(() -> {
            AtomicBoolean keepDraining = new AtomicBoolean(false);

            flushStates.compute(pollId, (_, current) -> {
                if (current != state) {
                    // Shutdown dropped this state, or replaced it. Either way this drain is done.
                    return current;
                }
                if (current.dirty) {
                    current.dirty = false;
                    keepDraining.set(true);
                    return current;
                }
                current.running = false;
                // Retiring the state and releasing ownership in the same step is what stops a late
                // requestFlush from adopting a state that is already on its way out of the map.
                return null;
            });

            if (!keepDraining.get()) {
                state.completion.complete(null);
                return Mono.empty();
            }
            return flushPoll(pollId).then(drainFlushQueue(pollId, state));
        });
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
        Mono<Set<String>> nonRespondersMono = reminderService == null
                ? Mono.just(Set.of())
                : reminderService.nonRespondersForPoll(poll).defaultIfEmpty(Set.of());
        return nonRespondersMono.flatMap(nonResponders -> pollAttachmentService.buildGridImageFile(poll, guildId, client)
                .flatMap(gridImage -> {
                    MessageEditMono editMono = message.edit()
                            .withContentOrNull(PollRender.buildContent(poll, nonResponders))
                            .withComponents(PollRender.buildComponents(poll))
                            .withAttachmentsOrNull(List.of());
                    if (gridImage.isPresent()) {
                        editMono = editMono.withFiles(gridImage.get());
                    }
                    return editMono.then();
                }));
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
        flushStates.forEach((pollId, _) -> flushStates.computeIfPresent(pollId, (_, state) -> {
            state.running = false;
            state.dirty = false;
            state.completion.complete(null);
            return null;
        }));
        flushStates.clear();
    }

    private static final class FlushState {
        private boolean running;
        private boolean dirty;
        private CompletableFuture<Void> completion = CompletableFuture.completedFuture(null);
    }
}






