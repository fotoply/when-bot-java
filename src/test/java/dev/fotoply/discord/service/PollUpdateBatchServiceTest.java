package dev.fotoply.discord.service;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.listeners.PollAttachmentService;
import dev.fotoply.discord.listeners.PollInteractionHandler;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.PollStore;
import dev.fotoply.discord.store.SessionStore;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.event.domain.interaction.ButtonInteractionEvent;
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

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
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

class PollUpdateBatchServiceTest {

    @TempDir
    Path tempDir;

    private PollUpdateBatchService service;

    @AfterEach
    void cleanup() {
        if (service != null) {
            service.stop();
        }
    }

    @Test
    void flushNow_whenPollExists_persistsSnapshotAndTriggersReadyActivity() throws Exception {
        PollService pollService = mock(PollService.class);
        PollStore pollStore = mock(PollStore.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-1", "channel-1", "creator-1", List.of("2026-04-19"), null, System.currentTimeMillis());
        when(pollService.findPoll("poll-1")).thenReturn(Optional.of(poll));

        service = new PollUpdateBatchService(pollService, pollStore, attachmentService, client, 25L);
        service.flushNow("poll-1").block();

        verify(pollStore, times(1)).persistPollSnapshot("poll-1");
        verify(pollService, times(1)).recordPollActivity("poll-1");
    }

    @Test
    void scheduleRefresh_whenDelayIsZero_flushesImmediately() throws Exception {
        PollService pollService = mock(PollService.class);
        PollStore pollStore = mock(PollStore.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-1", "channel-1", "creator-1", List.of("2026-04-19"), null, System.currentTimeMillis());
        when(pollService.findPoll("poll-1")).thenReturn(Optional.of(poll));

        service = new PollUpdateBatchService(pollService, pollStore, attachmentService, client, 0L);
        service.scheduleRefresh("poll-1");

        verify(pollStore, timeout(1_500).times(1)).persistPollSnapshot("poll-1");
        verify(pollService, timeout(1_500).times(1)).recordPollActivity("poll-1");
    }

    @Test
    void scheduleRefresh_whenCanceledBeforeDelay_doesNotFlush() throws Exception {
        PollService pollService = mock(PollService.class);
        PollStore pollStore = mock(PollStore.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-1", "channel-1", "creator-1", List.of("2026-04-19"), null, System.currentTimeMillis());
        when(pollService.findPoll("poll-1")).thenReturn(Optional.of(poll));

        service = new PollUpdateBatchService(pollService, pollStore, attachmentService, client, 350L);
        service.scheduleRefresh("poll-1");
        service.cancel("poll-1");

        Thread.sleep(500L);
        verify(pollStore, times(0)).persistPollSnapshot("poll-1");
        verify(pollService, times(0)).recordPollActivity("poll-1");
    }

    @Test
    void scheduleRefresh_whenBurstThenFlushedEarly_batchesToSingleSnapshotWriteAndSingleMessageEdit() throws Exception {
        PollService pollService = mock(PollService.class);
        PollStore pollStore = mock(PollStore.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Message message = mock(Message.class);
        Guild guild = mock(Guild.class);

        Poll poll = new Poll("poll-1", "1001", "creator-1", List.of("2026-04-19"), null, System.currentTimeMillis());
        poll.setMessageId("2002");
        when(pollService.findPoll("poll-1")).thenReturn(Optional.of(poll));

        when(client.getChannelById(any(Snowflake.class))).thenReturn(Mono.just(channel));
        when(channel.getMessageById(any(Snowflake.class))).thenReturn(Mono.just(message));
        when(channel.getGuild()).thenReturn(Mono.just(guild));
        when(guild.getId()).thenReturn(Snowflake.of("3003"));

        AtomicInteger messageEditCount = new AtomicInteger(0);
        service = new CountingPollUpdateBatchService(
                pollService,
                pollStore,
                attachmentService,
                client,
                120L,
                messageEditCount
        );

        service.scheduleRefresh("poll-1");
        service.scheduleRefresh("poll-1");
        service.scheduleRefresh("poll-1");
        service.flushNow("poll-1").block();

        verify(pollStore, times(1)).persistPollSnapshot("poll-1");
        verify(pollService, times(1)).recordPollActivity("poll-1");

        Thread.sleep(250L);
        verify(pollStore, times(1)).persistPollSnapshot("poll-1");
        verify(pollService, times(1)).recordPollActivity("poll-1");
        assertEquals(1, messageEditCount.get());
    }

    @Test
    void handleButton_whenThreeRapidVoteTogglesForSamePoll_schedulesRefreshForEachToggle() throws Exception {
        PollService pollService = mock(PollService.class);
        PollUpdateBatchService batchService = mock(PollUpdateBatchService.class);
        when(pollService.toggleDateVote("poll-rapid", "2026-04-19", "user-1")).thenReturn(true);

        PollInteractionHandler handler = new PollInteractionHandler(pollService, new PermissionService(), batchService);
        List<ButtonInteractionEvent> events = List.of(
                toggleEvent(),
                toggleEvent(),
                toggleEvent()
        );

        for (ButtonInteractionEvent event : events) {
            handler.handleButton(event);
        }

        verify(pollService, times(3)).toggleDateVote("poll-rapid", "2026-04-19", "user-1");
        verify(batchService, times(3)).scheduleRefresh("poll-rapid");
    }

    @Test
    void flushNow_whenSwitchViewHappensAfterScheduledFlushStarts_completesBothRefreshesWithValidOutput() throws Exception {
        Path db = tempDir.resolve("poll-update-batch-grid-race.db");
        String previousDbPath = System.getProperty("WHEN_DB_PATH");
        System.setProperty("WHEN_DB_PATH", db.toString());
        try (PollStore pollStore = new PollStore(new ObjectMapper())) {
            Poll poll = pollStore.createPoll("1001", "creator-1", List.of("2026-04-19", "2026-04-20"), null);
            pollStore.setMessageAndChannel(poll.getId(), "1001", "2002");
            pollStore.setViewMode(poll.getId(), Poll.ViewMode.GRID);

            ReadyNotificationService readyNotificationService = mock(ReadyNotificationService.class);
            when(readyNotificationService.onPollActivity(anyString())).thenReturn(Mono.empty());

            PollService pollService = new PollService(
                    pollStore,
                    new SessionStore(),
                    new ConfigService(pollStore),
                    readyNotificationService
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

            service = spy(new PollUpdateBatchService(
                    pollService,
                    pollStore,
                    attachmentService,
                    client,
                    1L
            ));

            assertThat(pollService.toggleDateVote(poll.getId(), "2026-04-19", "1")).isTrue();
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
    void flushNow_whenPollMissing_isNoOp() throws Exception {
        PollService pollService = mock(PollService.class);
        PollStore pollStore = mock(PollStore.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        when(pollService.findPoll("poll-missing")).thenReturn(Optional.empty());

        service = new PollUpdateBatchService(pollService, pollStore, attachmentService, client, 10L);
        service.flushNow("poll-missing").block();

        verify(pollStore, never()).persistPollSnapshot("poll-missing");
        verify(pollService, never()).recordPollActivity("poll-missing");
    }

    @Test
    void flushNow_whenSnapshotPersistFails_swallowsErrorAndSkipsActivityRecord() throws Exception {
        PollService pollService = mock(PollService.class);
        PollStore pollStore = mock(PollStore.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-persist-fail", "1001", "creator", List.of("2026-04-19"), null, System.currentTimeMillis());
        when(pollService.findPoll("poll-persist-fail")).thenReturn(Optional.of(poll));
        org.mockito.Mockito.doThrow(new RuntimeException("disk full"))
                .when(pollStore)
                .persistPollSnapshot("poll-persist-fail");

        service = new PollUpdateBatchService(pollService, pollStore, attachmentService, client, 10L);
        service.flushNow("poll-persist-fail").block();

        verify(pollStore).persistPollSnapshot("poll-persist-fail");
        verify(pollService, never()).recordPollActivity("poll-persist-fail");
    }

    @Test
    void flushNow_whenPollDisappearsBeforeMessageRefresh_stillRecordsActivity() throws Exception {
        PollService pollService = mock(PollService.class);
        PollStore pollStore = mock(PollStore.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-refresh-missing", "1001", "creator", List.of("2026-04-19"), null, System.currentTimeMillis());
        poll.setMessageId("2002");
        when(pollService.findPoll("poll-refresh-missing"))
                .thenReturn(Optional.of(poll))
                .thenReturn(Optional.empty());

        service = new PollUpdateBatchService(pollService, pollStore, attachmentService, client, 10L);
        service.flushNow("poll-refresh-missing").block();

        verify(pollStore).persistPollSnapshot("poll-refresh-missing");
        verify(pollService).recordPollActivity("poll-refresh-missing");
        verify(client, never()).getChannelById(any(Snowflake.class));
    }

    @Test
    void flushNow_whenPollHasBlankMessageId_skipsRemoteRefreshAndRecordsActivity() throws Exception {
        PollService pollService = mock(PollService.class);
        PollStore pollStore = mock(PollStore.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-blank-message", "1001", "creator", List.of("2026-04-19"), null, System.currentTimeMillis());
        poll.setMessageId("   ");
        when(pollService.findPoll("poll-blank-message")).thenReturn(Optional.of(poll), Optional.of(poll));

        service = new PollUpdateBatchService(pollService, pollStore, attachmentService, client, 10L);
        service.flushNow("poll-blank-message").block();

        verify(pollStore).persistPollSnapshot("poll-blank-message");
        verify(pollService).recordPollActivity("poll-blank-message");
        verify(client, never()).getChannelById(any(Snowflake.class));
    }

    @Test
    void flushNow_whenRemoteRefreshFails_stillRecordsActivity() throws Exception {
        PollService pollService = mock(PollService.class);
        PollStore pollStore = mock(PollStore.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-refresh-error", "1001", "creator", List.of("2026-04-19"), null, System.currentTimeMillis());
        poll.setMessageId("2002");
        when(pollService.findPoll("poll-refresh-error")).thenReturn(Optional.of(poll), Optional.of(poll));
        when(client.getChannelById(Snowflake.of("1001"))).thenReturn(Mono.error(new RuntimeException("network timeout")));

        service = new PollUpdateBatchService(pollService, pollStore, attachmentService, client, 10L);
        service.flushNow("poll-refresh-error").block();

        verify(pollStore).persistPollSnapshot("poll-refresh-error");
        verify(pollService).recordPollActivity("poll-refresh-error");
        verify(client).getChannelById(Snowflake.of("1001"));
    }

    @Test
    void flushNow_whenRecordPollActivityFails_swallowsErrorAfterPersistingSnapshot() throws Exception {
        PollService pollService = mock(PollService.class);
        PollStore pollStore = mock(PollStore.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Poll poll = new Poll("poll-activity-error", "1001", "creator", List.of("2026-04-19"), null, System.currentTimeMillis());
        when(pollService.findPoll("poll-activity-error")).thenReturn(Optional.of(poll), Optional.of(poll));
        org.mockito.Mockito.doThrow(new RuntimeException("activity write failed"))
                .when(pollService)
                .recordPollActivity("poll-activity-error");

        service = new PollUpdateBatchService(pollService, pollStore, attachmentService, client, 10L);
        service.flushNow("poll-activity-error").block();

        verify(pollStore).persistPollSnapshot("poll-activity-error");
        verify(pollService).recordPollActivity("poll-activity-error");
    }

    @Test
    void constructor_whenEnvBatchDelayIsInvalid_fallsBackWithoutThrowing() {
        String previous = System.getProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
        System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", "bad-value");
        try {
            PollService pollService = mock(PollService.class);
            PollStore pollStore = mock(PollStore.class);
            PollAttachmentService attachmentService = mock(PollAttachmentService.class);
            GatewayDiscordClient client = mock(GatewayDiscordClient.class);
            when(pollService.findPoll("poll-env")).thenReturn(Optional.empty());

            service = new PollUpdateBatchService(pollService, pollStore, attachmentService, client);
            service.scheduleRefresh("poll-env");
            service.cancel("poll-env");
        } finally {
            if (previous == null) {
                System.clearProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
            } else {
                System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", previous);
            }
        }
    }


    private static final class CountingPollUpdateBatchService extends PollUpdateBatchService {
        private final AtomicInteger messageEditCount;

        private CountingPollUpdateBatchService(
                PollService pollService,
                PollStore pollStore,
                PollAttachmentService pollAttachmentService,
                GatewayDiscordClient client,
                long batchDelayMs,
                AtomicInteger messageEditCount
        ) {
            super(pollService, pollStore, pollAttachmentService, client, batchDelayMs);
            this.messageEditCount = messageEditCount;
        }

        @Override
        protected Mono<@NonNull Void> editPollMessage(Poll poll, Message message, Optional<Snowflake> guildId) {
            messageEditCount.incrementAndGet();
            return Mono.empty();
        }
    }

    private static ButtonInteractionEvent toggleEvent() {
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCustomId()).thenReturn(InteractionIds.TOGGLE_PREFIX + "poll-rapid:2026-04-19");
        when(event.getInteraction().getUser().getId().asString()).thenReturn("user-1");
        return event;
    }
}


