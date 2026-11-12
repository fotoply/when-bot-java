package dev.fotoply.discord.service;

import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.PollStore;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.object.entity.Guild;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.GuildMessageChannel;
import discord4j.core.spec.MessageCreateFields;
import discord4j.core.spec.MessageEditMono;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jspecify.annotations.NonNull;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.mockito.ArgumentCaptor;
import static dev.fotoply.discord.TestDates.dates;
import static dev.fotoply.discord.TestDates.date;

class PollUpdateBatchServiceTest {

    @TempDir
    Path tempDir;

    private PollUpdateBatchService service;

    private static PollUpdateBatchService newBatchUpdateService(PollService pollService, PollAttachmentService attachmentService, GatewayDiscordClient client) {
        ReminderService reminderService = mock(ReminderService.class);
        when(reminderService.nonRespondersForDisplay(any())).thenReturn(Mono.just(Set.of()));
        return new PollUpdateBatchService(pollService, new PollMessageService(reminderService, attachmentService, client), client);
    }

    private static PollUpdateBatchService newBatchUpdateService(PollService pollService, PollAttachmentService attachmentService, GatewayDiscordClient client, long delayMs) {
        return withBatchDelay(delayMs, () -> {
            ReminderService reminderService = mock(ReminderService.class);
            when(reminderService.nonRespondersForDisplay(any())).thenReturn(Mono.just(Set.of()));
            return new PollUpdateBatchService(pollService, new PollMessageService(reminderService, attachmentService, client), client);
        });
    }

    /**
     * The batch delay is read from the environment inside the constructor, so a subclass cannot take
     * it as a parameter - it has to be in place while {@code super(...)} runs.
     */
    private static <T extends PollUpdateBatchService> T withBatchDelay(long delayMs, Supplier<T> constructor) {
        String previous = System.getProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
        System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", String.valueOf(delayMs));
        try {
            return constructor.get();
        } finally {
            if (previous == null) {
                System.clearProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
            } else {
                System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", previous);
            }
        }
    }

    @AfterEach
    void cleanup() {
        if (service != null) {
            service.stop();
        }
    }

    @Test
    void flushNow_whenThePollHasNoMessageYet_stillRecordsActivity() {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-no-reminders", "channel-1", "creator-1", dates("2026-04-19"), null, System.currentTimeMillis());
        when(pollService.findPoll("poll-no-reminders")).thenReturn(Optional.of(poll));

        service = newBatchUpdateService(pollService, attachmentService, client, 25L);
        service.flushNow("poll-no-reminders").block();

        verify(pollService, times(1)).recordPollActivity("poll-no-reminders");
    }

    /** Nobody is waiting to vote, so there is no footer, but the edit still has to happen. */
    @Test
    void flushNow_whenNobodyIsPending_editsTheMessageWithoutFiles() {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Message message = mock(Message.class);
        Guild guild = mock(Guild.class);
        MessageEditMono editMono = mock(MessageEditMono.class);

        Poll poll = new Poll("poll-no-reminder-edit", "1001", "creator-1", dates("2026-04-19"), null, System.currentTimeMillis());
        poll.setMessageId("2002");
        when(pollService.findPoll("poll-no-reminder-edit")).thenReturn(Optional.of(poll));
        when(attachmentService.buildGridImageFile(any(), any(), any())).thenReturn(Mono.just(Optional.empty()));
        when(client.getChannelById(any(Snowflake.class))).thenReturn(Mono.just(channel));
        when(channel.getMessageById(any(Snowflake.class))).thenReturn(Mono.just(message));
        when(channel.getGuild()).thenReturn(Mono.just(guild));
        when(guild.getId()).thenReturn(Snowflake.of("3003"));
        when(message.edit()).thenReturn(editMono);
        when(editMono.withContentOrNull(anyString())).thenReturn(editMono);
        when(editMono.withComponents(anyList())).thenReturn(editMono);
        when(editMono.withAttachmentsOrNull(anyList())).thenReturn(editMono);
        when(editMono.then()).thenReturn(Mono.empty());

        service = newBatchUpdateService(pollService, attachmentService, client, 10L);
        service.flushNow("poll-no-reminder-edit").block();

        verify(editMono).withContentOrNull(anyString());
        verify(editMono, never()).withFiles(any(MessageCreateFields.File.class));
        verify(pollService).recordPollActivity("poll-no-reminder-edit");
    }

    /**
     * A drain that blows up used to leave the poll marked "running" forever, so every later caller
     * blocked on a completion nobody would ever finish. The failure has to reach the caller instead.
     */
    @Test
    void flushNow_whenTheDrainFails_failsTheCallerInsteadOfHanging() {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        service = new PollUpdateBatchService(pollService, mock(PollMessageService.class), client) {
            @Override
            protected Mono<Void> flushPoll(String pollId) {
                return Mono.error(new IllegalStateException("drain exploded"));
            }
        };

        assertThatThrownBy(() -> service.flushNow("poll-drain-error").block(Duration.ofSeconds(5)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("drain exploded");

        // The failed state must be retired, so a later request can start a fresh drain.
        assertThatThrownBy(() -> service.flushNow("poll-drain-error").block(Duration.ofSeconds(5)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("drain exploded");
    }

    /**
     * A scheduled refresh has nobody waiting on it, so a failure there can only be logged - but it
     * must not escape as an unhandled reactor error either.
     */
    @Test
    void scheduleRefresh_whenTheFlushFails_swallowsTheErrorAfterLogging() {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        AtomicInteger flushAttempts = new AtomicInteger();

        service = withBatchDelay(0L, () -> new PollUpdateBatchService(pollService, mock(PollMessageService.class), client) {
            @Override
            protected Mono<Void> flushPoll(String pollId) {
                flushAttempts.incrementAndGet();
                return Mono.error(new IllegalStateException("scheduled flush exploded"));
            }
        });

        assertThatCode(() -> service.scheduleRefresh("poll-scheduled-error")).doesNotThrowAnyException();
        assertThat(flushAttempts.get()).isEqualTo(1);
    }

    /**
     * Shutdown has to release callers waiting on an in-flight flush, and the drain that comes back
     * afterwards must notice its state is gone rather than resurrect it.
     */
    @Test
    void stop_whileAFlushIsInFlight_completesWaitersAndDropsTheState() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        CountDownLatch flushStarted = new CountDownLatch(1);
        CountDownLatch releaseFlush = new CountDownLatch(1);
        AtomicInteger flushCount = new AtomicInteger();

        service = new PollUpdateBatchService(pollService, mock(PollMessageService.class), client) {
            @Override
            protected Mono<Void> flushPoll(String pollId) {
                return Mono.fromRunnable(() -> {
                    flushCount.incrementAndGet();
                    flushStarted.countDown();
                    try {
                        assertThat(releaseFlush.await(5, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
        };

        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> waiter = executor.submit(() -> service.flushNow("poll-stop-race").block(Duration.ofSeconds(5)));
        assertThat(flushStarted.await(5, TimeUnit.SECONDS)).isTrue();

        service.stop();
        releaseFlush.countDown();

        waiter.get(5, TimeUnit.SECONDS);
        executor.shutdownNow();
        assertThat(flushCount.get()).isEqualTo(1);
    }

    @Test
    void stop_whileAFlushIsWedged_completesTheWaiterWithoutTheFlushEverFinishing() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        CountDownLatch flushSubscribed = new CountDownLatch(1);

        service = new PollUpdateBatchService(pollService, mock(PollMessageService.class), client) {
            @Override
            protected Mono<Void> flushPoll(String pollId) {
                return Mono.<Void>never().doOnSubscribe(_ -> flushSubscribed.countDown());
            }
        };

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> waiter = executor.submit(() -> service.flushNow("poll-wedged").block(Duration.ofSeconds(5)));
            assertThat(flushSubscribed.await(5, TimeUnit.SECONDS)).isTrue();

            service.stop();

            assertThatCode(() -> waiter.get(5, TimeUnit.SECONDS)).doesNotThrowAnyException();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void scheduleRefresh_withTheDefaultBatchDelay_doesNotFlushImmediately() {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        AtomicInteger flushCount = new AtomicInteger();

        String previous = System.getProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
        System.clearProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
        try {
            service = new PollUpdateBatchService(pollService, mock(PollMessageService.class), client) {
                @Override
                protected Mono<Void> flushPoll(String pollId) {
                    flushCount.incrementAndGet();
                    return Mono.empty();
                }
            };

            service.scheduleRefresh("poll-default-delay");

            assertThat(flushCount.get()).isZero();
        } finally {
            if (previous != null) {
                System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", previous);
            }
        }
    }

    @Test
    void scheduleRefresh_whenTheConfiguredDelayIsNotANumber_stillBatchesInsteadOfFlushingAtOnce() {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        AtomicInteger flushCount = new AtomicInteger();

        service = withBatchDelay(0L, () -> {
            System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", "not-a-number");
            return new PollUpdateBatchService(pollService, mock(PollMessageService.class), client) {
                @Override
                protected Mono<Void> flushPoll(String pollId) {
                    flushCount.incrementAndGet();
                    return Mono.empty();
                }
            };
        });

        service.scheduleRefresh("poll-bad-delay");

        assertThat(flushCount.get()).isZero();
    }

    @Test
    void flushNow_whenPollExists_triggersReadyActivity() {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-1", "channel-1", "creator-1", dates("2026-04-19"), null, System.currentTimeMillis());
        when(pollService.findPoll("poll-1")).thenReturn(Optional.of(poll));

        service = newBatchUpdateService(pollService, attachmentService, client, 25L);
        service.flushNow("poll-1").block();

        verify(pollService, times(1)).recordPollActivity("poll-1");
    }

    @Test
    void scheduleRefresh_whenDelayIsZero_flushesImmediately() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-1", "channel-1", "creator-1", dates("2026-04-19"), null, System.currentTimeMillis());
        when(pollService.findPoll("poll-1")).thenReturn(Optional.of(poll));

        service = newBatchUpdateService(pollService, attachmentService, client, 0L);
        service.scheduleRefresh("poll-1");

        verify(pollService, timeout(1_500).times(1)).recordPollActivity("poll-1");
    }

    @Test
    void scheduleRefresh_whenCanceledBeforeDelay_doesNotFlush() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-1", "channel-1", "creator-1", dates("2026-04-19"), null, System.currentTimeMillis());
        when(pollService.findPoll("poll-1")).thenReturn(Optional.of(poll));

        service = newBatchUpdateService(pollService, attachmentService, client, 350L);
        service.scheduleRefresh("poll-1");
        service.cancel("poll-1");

        Thread.sleep(500L);
        verify(pollService, times(0)).recordPollActivity("poll-1");
    }

    @Test
    void scheduleRefresh_whenBurstThenFlushedEarly_batchesToSingleMessageEdit() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Message message = mock(Message.class);
        Guild guild = mock(Guild.class);

        Poll poll = new Poll("poll-1", "1001", "creator-1", dates("2026-04-19"), null, System.currentTimeMillis());
        poll.setMessageId("2002");
        when(pollService.findPoll("poll-1")).thenReturn(Optional.of(poll));

        when(client.getChannelById(any(Snowflake.class))).thenReturn(Mono.just(channel));
        when(channel.getMessageById(any(Snowflake.class))).thenReturn(Mono.just(message));
        when(channel.getGuild()).thenReturn(Mono.just(guild));
        when(guild.getId()).thenReturn(Snowflake.of("3003"));

        AtomicInteger messageEditCount = new AtomicInteger(0);
        service = withBatchDelay(120L, () -> new CountingPollUpdateBatchService(
                pollService,
                client,
                messageEditCount
        ));

        service.scheduleRefresh("poll-1");
        service.scheduleRefresh("poll-1");
        service.scheduleRefresh("poll-1");
        service.flushNow("poll-1").block();

        verify(pollService, times(1)).recordPollActivity("poll-1");

        Thread.sleep(250L);
        verify(pollService, times(1)).recordPollActivity("poll-1");
        assertEquals(1, messageEditCount.get());
    }

    @Test
    void flushNow_whenSwitchViewHappensAfterScheduledFlushStarts_completesBothRefreshesWithValidOutput() throws Exception {
        Path db = tempDir.resolve("poll-update-batch-grid-race.db");
        String previousDbPath = System.getProperty("WHEN_DB_PATH");
        System.setProperty("WHEN_DB_PATH", db.toString());
        try (PollStore pollStore = new PollStore(new ObjectMapper(), Clock.systemUTC())) {
            Poll poll = pollStore.createPoll("1001", "creator-1", dates("2026-04-19", "2026-04-20"), null);
            pollStore.setMessageAndChannel(poll.getId(), "1001", "2002");
            pollStore.setViewMode(poll.getId(), Poll.ViewMode.GRID);

            ReadyNotificationService readyNotificationService = mock(ReadyNotificationService.class);
            when(readyNotificationService.onPollActivity(anyString())).thenReturn(Mono.empty());

            PollService pollService = new PollService(
                    pollStore,
                    new ConfigService(pollStore),
                    readyNotificationService,
                    Clock.systemUTC()
            );
            PollAttachmentService attachmentService = new PollAttachmentService();

            GatewayDiscordClient client = mock(GatewayDiscordClient.class);
            GuildMessageChannel channel = mock(GuildMessageChannel.class);
            Message message = mock(Message.class);
            Guild guild = mock(Guild.class);
            MessageEditMono editMono = mock(MessageEditMono.class);
            AtomicInteger editCalls = new AtomicInteger(0);
            CountDownLatch firstEditStarted = new CountDownLatch(1);
            CountDownLatch firstEditEnteredThen = new CountDownLatch(1);
            CountDownLatch releaseEdits = new CountDownLatch(1);

            when(client.getChannelById(any(Snowflake.class))).thenReturn(Mono.just(channel));
            when(channel.getMessageById(any(Snowflake.class))).thenReturn(Mono.just(message));
            when(channel.getGuild()).thenReturn(Mono.just(guild));
            when(guild.getId()).thenReturn(Snowflake.of("3003"));
            when(client.getGuildById(any(Snowflake.class))).thenReturn(Mono.empty());
            when(client.getUserById(any(Snowflake.class))).thenReturn(Mono.empty());
            when(message.edit()).thenAnswer(_ -> {
                int calls = editCalls.incrementAndGet();
                if (calls == 1) {
                    firstEditStarted.countDown();
                }
                return editMono;
            });
            when(editMono.withContentOrNull(anyString())).thenReturn(editMono);
            when(editMono.withComponents(anyList())).thenReturn(editMono);
            when(editMono.withAttachmentsOrNull(anyList())).thenReturn(editMono);
            when(editMono.withFiles(any(MessageCreateFields.File.class))).thenReturn(editMono);
            when(editMono.then()).thenReturn(Mono.fromRunnable(() -> {
                firstEditEnteredThen.countDown();
                try {
                    releaseEdits.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            }));

            service = spy(newBatchUpdateService(
                    pollService,
                    attachmentService,
                    client,
                    1L
            ));

            assertThat(pollService.toggleDateVote(poll.getId(), date("2026-04-19"), "1")).isTrue();
            service.scheduleRefresh(poll.getId());
            assertThat(firstEditStarted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(firstEditEnteredThen.await(2, TimeUnit.SECONDS)).isTrue();

            pollService.setPollViewMode(poll.getId(), Poll.ViewMode.LIST);
            var executor = Executors.newSingleThreadExecutor();
            Future<?> flushFuture = executor.submit(() -> service.flushNow(poll.getId()).block());
            releaseEdits.countDown();
            flushFuture.get(2, TimeUnit.SECONDS);
            executor.shutdownNow();

            ArgumentCaptor<MessageCreateFields.File> fileCaptor = ArgumentCaptor.forClass(MessageCreateFields.File.class);
            verify(editMono, atLeastOnce()).withFiles(fileCaptor.capture());

            List<Integer> capturedGridFileSizes = new ArrayList<>();
            for (MessageCreateFields.File file : fileCaptor.getAllValues()) {
                try (InputStream inputStream = file.inputStream()) {
                    capturedGridFileSizes.add(inputStream.readAllBytes().length);
                }
            }

            assertThat(capturedGridFileSizes).isNotEmpty();
            assertThat(capturedGridFileSizes).allMatch(size -> size > 0);
            assertThat(editCalls.get()).isEqualTo(2);
        } finally {
            if (previousDbPath == null) {
                System.clearProperty("WHEN_DB_PATH");
            } else {
                System.setProperty("WHEN_DB_PATH", previousDbPath);
            }
        }
    }

    @Test
    void flushNow_whenCallersRaceOnTheSamePoll_keepsFlushesSerialAndDropsNone() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger peakInFlight = new AtomicInteger();
        AtomicInteger flushCount = new AtomicInteger();

        service = new PollUpdateBatchService(pollService, mock(PollMessageService.class), client) {
            @Override
            protected Mono< Void> flushPoll(String pollId) {
                return Mono.fromRunnable(() -> {
                    peakInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                    try {
                        Thread.sleep(2L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    } finally {
                        inFlight.decrementAndGet();
                        flushCount.incrementAndGet();
                    }
                });
            }
        };

        int callers = 16;
        ExecutorService executor = Executors.newFixedThreadPool(callers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> callerResults = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
            callerResults.add(executor.submit(() -> {
                start.await();
                // A caller only returns once a flush that saw its request has finished; a dropped
                // request would hang here instead of completing.
                service.flushNow("poll-concurrent").block(Duration.ofSeconds(5));
                return null;
            }));
        }
        start.countDown();
        for (Future<?> callerResult : callerResults) {
            callerResult.get(10, TimeUnit.SECONDS);
        }
        executor.shutdownNow();

        assertThat(peakInFlight.get()).isEqualTo(1);
        assertThat(flushCount.get()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void flushNow_whenPollMissing_isNoOp() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        when(pollService.findPoll("poll-missing")).thenReturn(Optional.empty());

        service = newBatchUpdateService(pollService, attachmentService, client, 10L);
        service.flushNow("poll-missing").block();

        verify(pollService, never()).recordPollActivity("poll-missing");
    }

    @Test
    void flushNow_whenPollDisappearsBeforeMessageRefresh_stillRecordsActivity() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-refresh-missing", "1001", "creator", dates("2026-04-19"), null, System.currentTimeMillis());
        poll.setMessageId("2002");
        when(pollService.findPoll("poll-refresh-missing"))
                .thenReturn(Optional.of(poll))
                .thenReturn(Optional.empty());

        service = newBatchUpdateService(pollService, attachmentService, client, 10L);
        service.flushNow("poll-refresh-missing").block();

        verify(pollService).recordPollActivity("poll-refresh-missing");
        verify(client, never()).getChannelById(any(Snowflake.class));
    }

    @Test
    void flushNow_whenPollHasBlankMessageId_skipsRemoteRefreshAndRecordsActivity() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-blank-message", "1001", "creator", dates("2026-04-19"), null, System.currentTimeMillis());
        poll.setMessageId("   ");
        when(pollService.findPoll("poll-blank-message")).thenReturn(Optional.of(poll), Optional.of(poll));

        service = newBatchUpdateService(pollService, attachmentService, client, 10L);
        service.flushNow("poll-blank-message").block();

        verify(pollService).recordPollActivity("poll-blank-message");
        verify(client, never()).getChannelById(any(Snowflake.class));
    }

    @Test
    void flushNow_whenRemoteRefreshFails_stillRecordsActivity() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-refresh-error", "1001", "creator", dates("2026-04-19"), null, System.currentTimeMillis());
        poll.setMessageId("2002");
        when(pollService.findPoll("poll-refresh-error")).thenReturn(Optional.of(poll), Optional.of(poll));
        when(client.getChannelById(Snowflake.of("1001"))).thenReturn(Mono.error(new RuntimeException("network timeout")));

        service = newBatchUpdateService(pollService, attachmentService, client, 10L);
        service.flushNow("poll-refresh-error").block();

        verify(pollService).recordPollActivity("poll-refresh-error");
        verify(client).getChannelById(Snowflake.of("1001"));
    }

    @Test
    void flushNow_whenRecordPollActivityFails_swallowsError() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-activity-error", "1001", "creator", dates("2026-04-19"), null, System.currentTimeMillis());
        when(pollService.findPoll("poll-activity-error")).thenReturn(Optional.of(poll), Optional.of(poll));
        org.mockito.Mockito.doThrow(new RuntimeException("activity write failed"))
                .when(pollService)
                .recordPollActivity("poll-activity-error");

        service = newBatchUpdateService(pollService, attachmentService, client, 10L);
        service.flushNow("poll-activity-error").block();

        verify(pollService).recordPollActivity("poll-activity-error");
    }

    @Test
    void constructor_whenEnvBatchDelayIsInvalid_fallsBackWithoutThrowing() {
        String previous = System.getProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
        System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", "bad-value");
        try {
            PollService pollService = mock(PollService.class);
            PollAttachmentService attachmentService = mock(PollAttachmentService.class);
            GatewayDiscordClient client = mock(GatewayDiscordClient.class);
            when(pollService.findPoll("poll-env")).thenReturn(Optional.empty());

            service = newBatchUpdateService(pollService, attachmentService, client);
            service.scheduleRefresh("poll-env");
            service.cancel("poll-env");

            // The fallback is the 750ms default, so the scheduled flush is still pending when we
            // cancel it - an unparsed delay of 0 would have flushed immediately instead.
            verify(pollService, never()).recordPollActivity("poll-env");
        } finally {
            if (previous == null) {
                System.clearProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
            } else {
                System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", previous);
            }
        }
    }

    @Test
    void stop_withActiveFlushesInProgress_gracefullyCompletesAndShutdown() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-cleanup", "channel-1", "creator-1", dates("2026-04-19"), null, System.currentTimeMillis());
        when(pollService.findPoll("poll-cleanup")).thenReturn(Optional.of(poll));

        service = newBatchUpdateService(pollService, attachmentService, client, 10L);

        // Trigger two separate flushes with immediate mode
        service.flushNow("poll-cleanup").subscribe();
        service.flushNow("poll-cleanup").subscribe();

        // Give brief time for flush to start
        Thread.sleep(20);

        // Service should shutdown gracefully even with flushes in flight
        service.stop();

        // Verify the service shut down without throwing
        verify(pollService, atLeastOnce()).recordPollActivity("poll-cleanup");
    }

    @Test
    void scheduleRefresh_withMultipleFastRefreshes_batchesUpdates() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-1", "1001", "creator-1", dates("2026-04-19"), null, System.currentTimeMillis());
        // No message ID = will skip the remote refresh
        when(pollService.findPoll("poll-1")).thenReturn(Optional.of(poll));

        service = newBatchUpdateService(
                pollService,
                attachmentService,
                client,
                50L
        );

        // Schedule three rapid refreshes - should batch to single activity record
        service.scheduleRefresh("poll-1");
        service.scheduleRefresh("poll-1");
        service.scheduleRefresh("poll-1");

        // Wait for batch to process
        Thread.sleep(150L);

        // Clean shutdown
        service.stop();

        // Batching is the whole point: three refreshes inside one window must collapse into a
        // single flush. atLeast(1) would pass on three separate flushes, which is the bug.
        verify(pollService, times(1)).recordPollActivity("poll-1");
    }

    @Test
    void cancelThenSchedule_replacesScheduledTask() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-1", "channel-1", "creator-1", dates("2026-04-19"), null, System.currentTimeMillis());
        when(pollService.findPoll("poll-1")).thenReturn(Optional.of(poll));

        service = newBatchUpdateService(pollService, attachmentService, client, 50L);

        // Schedule, cancel, then re-schedule
        service.scheduleRefresh("poll-1");
        service.cancel("poll-1");
        service.scheduleRefresh("poll-1");

        Thread.sleep(150L);

        // Should still flush after re-schedule
        verify(pollService, timeout(500).times(1)).recordPollActivity("poll-1");
    }

    @Test
    void cancel_whenNothingScheduled_doesNotThrow() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        service = newBatchUpdateService(pollService, attachmentService, client, 50L);

        // Canceling non-existent poll should be safe
        assertThatCode(() -> service.cancel("non-existent-poll")).doesNotThrowAnyException();
        assertThatCode(service::stop).doesNotThrowAnyException();
        verifyNoInteractions(pollService);
    }


    /** A flush whose first run is held open by the test until released; later runs finish at once. */
    private static final class GatedService extends PollUpdateBatchService {
        final AtomicInteger started = new AtomicInteger();
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger peak = new AtomicInteger();
        final CountDownLatch firstStarted = new CountDownLatch(1);
        private final Sinks.Empty<Void> gate = Sinks.empty();

        GatedService() {
            super(mock(PollService.class), mock(PollMessageService.class), mock(GatewayDiscordClient.class));
        }

        void release() {
            gate.tryEmitEmpty();
        }

        @Override
        protected Mono<Void> flushPoll(String pollId) {
            return Mono.defer(() -> {
                int run = started.incrementAndGet();
                peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                if (run == 1) {
                    firstStarted.countDown();
                }
                return (run == 1 ? gate.asMono() : Mono.<Void>empty()).doOnTerminate(inFlight::decrementAndGet);
            });
        }
    }

    /** Runs the first refresh on a worker thread and returns once it is blocked inside flushPoll. */
    private static Future<?> startBlockedFirstRefresh(GatedService gated, ExecutorService executor, String pollId) throws InterruptedException {
        Future<?> first = executor.submit(() -> gated.flushNow(pollId).block(Duration.ofSeconds(5)));
        assertThat(gated.firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
        return first;
    }

    /** Regression: a waiter that cancels must not fail the other waiters or abort the refresh. */
    @Test
    void flushNow_whenOneWaiterCancels_otherWaitersOnTheSameRefreshStillComplete() throws Exception {
        GatedService gated = new GatedService();
        service = gated;
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> first = startBlockedFirstRefresh(gated, executor, "poll-cancel-waiter");

            // Both join the single follow-up round that is queued behind the running one.
            AtomicInteger completed = new AtomicInteger();
            AtomicInteger failed = new AtomicInteger();
            reactor.core.Disposable cancelled = service.flushNow("poll-cancel-waiter").subscribe();
            CountDownLatch survivorDone = new CountDownLatch(1);
            service.flushNow("poll-cancel-waiter").subscribe(
                    _ -> { }, _ -> failed.incrementAndGet(), () -> {
                        completed.incrementAndGet();
                        survivorDone.countDown();
                    });
            cancelled.dispose();

            gated.release();
            first.get(5, TimeUnit.SECONDS);

            assertThat(survivorDone.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(completed.get()).isEqualTo(1);
            assertThat(failed.get()).isZero();
            assertThat(gated.started.get()).isEqualTo(2);
        } finally {
            executor.shutdownNow();
        }
    }

    /** The same guarantee for waiters of the round that is already running. */
    @Test
    void flushNow_whenOneWaiterOfTheRunningRefreshCancels_theRefreshStillCompletesTheOther() {
        GatedService gated = new GatedService();
        service = gated;

        Mono<Void> running = service.flushNow("poll-cancel-running");
        assertThat(gated.started.get()).isEqualTo(1);
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        reactor.core.Disposable cancelled = running.subscribe();
        running.subscribe(_ -> { }, _ -> failed.incrementAndGet(), completed::incrementAndGet);
        cancelled.dispose();

        gated.release();

        assertThat(completed.get()).isEqualTo(1);
        assertThat(failed.get()).isZero();
        assertThat(gated.started.get()).isEqualTo(1);
    }

    /** Any number of requests during a running refresh collapse into exactly one more refresh. */
    @Test
    void flushNow_whenManyRequestsArriveDuringARunningRefresh_runsExactlyOneMoreAfterIt() throws Exception {
        GatedService gated = new GatedService();
        service = gated;
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> first = startBlockedFirstRefresh(gated, executor, "poll-collapse");

            AtomicInteger completed = new AtomicInteger();
            for (int i = 0; i < 10; i++) {
                service.flushNow("poll-collapse").subscribe(_ -> { }, _ -> { }, completed::incrementAndGet);
            }
            assertThat(gated.started.get()).isEqualTo(1);
            assertThat(completed.get()).isZero();

            gated.release();
            first.get(5, TimeUnit.SECONDS);

            assertThat(completed.get()).isEqualTo(10);
            assertThat(gated.started.get()).isEqualTo(2);
            assertThat(gated.peak.get()).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    /** A waiter must only be released by a refresh that started after it asked, never by the running one. */
    @Test
    void flushNow_whenCalledDuringARunningRefresh_doesNotCompleteUntilALaterRefreshHasRun() throws Exception {
        GatedService gated = new GatedService();
        service = gated;
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> first = startBlockedFirstRefresh(gated, executor, "poll-later-round");
            AtomicInteger startedWhenLateWaiterCompleted = new AtomicInteger(-1);
            service.flushNow("poll-later-round").subscribe(_ -> { }, _ -> { },
                    () -> startedWhenLateWaiterCompleted.set(gated.started.get()));

            gated.release();
            first.get(5, TimeUnit.SECONDS);

            assertThat(startedWhenLateWaiterCompleted.get()).isEqualTo(2);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void flushNow_whenAnotherPollIsBlocked_otherPollsStillRefresh() throws Exception {
        GatedService gated = new GatedService();
        service = gated;
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> blocked = startBlockedFirstRefresh(gated, executor, "poll-blocked");

            service.flushNow("poll-free").block(Duration.ofSeconds(5));

            assertThat(gated.started.get()).isEqualTo(2);
            gated.release();
            blocked.get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void flushNow_whenTheFlushThrowsSynchronously_failsTheCallerAndLaterRequestsStillRun() {
        AtomicInteger attempts = new AtomicInteger();
        service = new PollUpdateBatchService(mock(PollService.class), mock(PollMessageService.class), mock(GatewayDiscordClient.class)) {
            @Override
            protected Mono<Void> flushPoll(String pollId) {
                if (attempts.incrementAndGet() == 1) {
                    throw new IllegalStateException("flush threw");
                }
                return Mono.empty();
            }
        };

        assertThatThrownBy(() -> service.flushNow("poll-throws").block(Duration.ofSeconds(5)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("flush threw");
        service.flushNow("poll-throws").block(Duration.ofSeconds(5));

        assertThat(attempts.get()).isEqualTo(2);
    }

    /** Waiters queued behind a running refresh are released by shutdown too, and nothing runs afterwards. */
    @Test
    void stop_whileARequestIsQueuedBehindARunningFlush_releasesItWithoutRunningAnotherFlush() throws Exception {
        GatedService gated = new GatedService();
        service = gated;
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> first = startBlockedFirstRefresh(gated, executor, "poll-stop-queued");
            CountDownLatch queuedReleased = new CountDownLatch(1);
            service.flushNow("poll-stop-queued").subscribe(_ -> { }, _ -> { }, queuedReleased::countDown);

            service.stop();

            assertThat(queuedReleased.await(5, TimeUnit.SECONDS)).isTrue();
            gated.release();
            first.get(5, TimeUnit.SECONDS);
            assertThat(gated.started.get()).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    /** A refresh that was abandoned by shutdown must not disturb the refresh of a poll's new life. */
    @Test
    void stop_thenANewRequest_isNotDisturbedWhenTheAbandonedRefreshFinishesLater() {
        List<Sinks.Empty<Void>> gates = new ArrayList<>();
        service = new PollUpdateBatchService(mock(PollService.class), mock(PollMessageService.class), mock(GatewayDiscordClient.class)) {
            @Override
            protected Mono<Void> flushPoll(String pollId) {
                Sinks.Empty<Void> gate = Sinks.empty();
                gates.add(gate);
                return gate.asMono();
            }
        };
        service.flushNow("poll-new-life").subscribe();
        service.stop();
        AtomicInteger completed = new AtomicInteger();
        service.flushNow("poll-new-life").subscribe(null, _ -> { }, completed::incrementAndGet);
        assertThat(gates).hasSize(2);

        gates.get(0).tryEmitEmpty();
        assertThat(completed.get()).isZero();

        // A request now must queue behind the still-running new refresh rather than start a second one.
        service.flushNow("poll-new-life").subscribe();
        assertThat(gates).hasSize(2);

        gates.get(1).tryEmitEmpty();
        assertThat(completed.get()).isEqualTo(1);
        assertThat(gates).hasSize(3);
    }

    private static final class CountingPollUpdateBatchService extends PollUpdateBatchService {
        private final AtomicInteger messageEditCount;

        private CountingPollUpdateBatchService(
                PollService pollService,
                GatewayDiscordClient client,
                AtomicInteger messageEditCount
        ) {
            super(pollService, mock(PollMessageService.class), client);
            this.messageEditCount = messageEditCount;
        }

        @Override
        protected Mono<Void> editPollMessage(Poll poll, Message message, Optional<Snowflake> guildId) {
            messageEditCount.incrementAndGet();
            return Mono.empty();
        }
    }

}


