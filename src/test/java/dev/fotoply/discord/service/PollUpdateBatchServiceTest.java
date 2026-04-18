package dev.fotoply.discord.service;

import dev.fotoply.discord.listeners.PollAttachmentService;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.PollStore;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.object.entity.Guild;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.GuildMessageChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PollUpdateBatchServiceTest {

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
        verify(pollStore, never()).persistPollSnapshot("poll-1");
        verify(pollService, never()).recordPollActivity("poll-1");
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

        // Ensure cancel+flush path does not leave a delayed duplicate execution behind.
        Thread.sleep(250L);
        verify(pollStore, times(1)).persistPollSnapshot("poll-1");
        verify(pollService, times(1)).recordPollActivity("poll-1");

        assertEquals(1, messageEditCount.get());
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
        protected Mono<Void> editPollMessage(Poll poll, Message message, Optional<Snowflake> guildId) {
            messageEditCount.incrementAndGet();
            return Mono.empty();
        }
    }
}


