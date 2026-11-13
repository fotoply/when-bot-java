package dev.fotoply.discord.listeners;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.event.domain.lifecycle.ReadyEvent;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.Channel;
import discord4j.core.object.entity.channel.GuildMessageChannel;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.service.ReminderService;
import dev.fotoply.discord.store.Poll;
import java.util.List;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import static dev.fotoply.discord.TestDates.dates;

class PollReconciliationHandlerTest {

    private final ReminderService reminderService = mock(ReminderService.class);

    PollReconciliationHandlerTest() {
        when(reminderService.deleteTrackedReminder(any(Poll.class))).thenReturn(Mono.empty());
    }

    @Test
    void reconcileOpenPolls_whenPollHasNoMessageId_autoClosesIt() throws Exception {
        PollService pollService = mock(PollService.class);
        Poll poll = poll("poll-missing-message", null);
        when(pollService.listOpenPolls()).thenReturn(List.of(poll));
        when(pollService.closePollIfOpen("poll-missing-message")).thenReturn(true);

        new PollReconciliationHandler(pollService, reminderService).reconcileOpenPolls(mock(ReadyEvent.class)).block();

        verify(pollService).closePollIfOpen("poll-missing-message");
        verify(reminderService).deleteTrackedReminder(poll);
    }

    /** Someone else closed the poll in the meantime: there is nothing left to clean up here. */
    @Test
    void reconcileOpenPolls_whenPollWithoutMessageWasAlreadyClosed_leavesItsReminderAlone() throws Exception {
        PollService pollService = mock(PollService.class);
        Poll poll = poll("poll-already-closed", null);
        when(pollService.listOpenPolls()).thenReturn(List.of(poll));
        when(pollService.closePollIfOpen("poll-already-closed")).thenReturn(false);

        new PollReconciliationHandler(pollService, reminderService).reconcileOpenPolls(mock(ReadyEvent.class)).block();

        verify(pollService).closePollIfOpen("poll-already-closed");
        verify(reminderService, never()).deleteTrackedReminder(poll);
    }

    @Test
    void reconcileOpenPolls_whenStalePollWasAlreadyClosed_leavesItsReminderAlone() throws Exception {
        PollService pollService = mock(PollService.class);
        Poll poll = poll("poll-stale-already-closed", "5558");
        when(pollService.listOpenPolls()).thenReturn(List.of(poll));
        when(pollService.closePollIfOpen("poll-stale-already-closed")).thenReturn(false);

        ReadyEvent event = mock(ReadyEvent.class, RETURNS_DEEP_STUBS);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        when(event.getClient()).thenReturn(client);
        when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class))
                .thenReturn(Mono.error(new RuntimeException("Unknown Message")));

        new PollReconciliationHandler(pollService, reminderService).reconcileOpenPolls(event).block();

        verify(pollService).closePollIfOpen("poll-stale-already-closed");
        verify(reminderService, never()).deleteTrackedReminder(poll);
    }

    @Test
    void reconcileOpenPolls_whenUnknownMessageError_autoClosesStalePoll() throws Exception {
        PollService pollService = mock(PollService.class);
        Poll poll = poll("poll-stale", "5555");
        when(pollService.listOpenPolls()).thenReturn(List.of(poll));
        when(pollService.closePollIfOpen("poll-stale")).thenReturn(true);

        ReadyEvent event = mock(ReadyEvent.class, RETURNS_DEEP_STUBS);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        when(event.getClient()).thenReturn(client);
        when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class))
                .thenReturn(Mono.error(new RuntimeException("Unknown Message")));

        new PollReconciliationHandler(pollService, reminderService).reconcileOpenPolls(event).block();

        verify(pollService).closePollIfOpen("poll-stale");
        verify(reminderService).deleteTrackedReminder(poll);
    }

    @Test
    void reconcileOpenPolls_whenUnexpectedFetchError_doesNotAutoClose() throws Exception {
        PollService pollService = mock(PollService.class);
        Poll poll = poll("poll-transient", "5555");
        when(pollService.listOpenPolls()).thenReturn(List.of(poll));

        ReadyEvent event = mock(ReadyEvent.class, RETURNS_DEEP_STUBS);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        when(event.getClient()).thenReturn(client);
        when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class))
                .thenReturn(Mono.error(new RuntimeException("temporary fetch failure")));

        new PollReconciliationHandler(pollService, reminderService).reconcileOpenPolls(event).block();

        verify(pollService, never()).closePollIfOpen("poll-transient");
        verify(reminderService, never()).deleteTrackedReminder(any(Poll.class));
    }

    @Test
    void reconcileOpenPolls_whenMissingMessagePollCloseThrows_continuesWithoutFailure() throws Exception {
        PollService pollService = mock(PollService.class);
        Poll poll = poll("poll-close-fails", "  ");
        when(pollService.listOpenPolls()).thenReturn(List.of(poll));
        when(pollService.closePollIfOpen("poll-close-fails")).thenThrow(new RuntimeException("db locked"));

        new PollReconciliationHandler(pollService, reminderService).reconcileOpenPolls(mock(ReadyEvent.class)).block();

        verify(pollService).closePollIfOpen("poll-close-fails");
    }

    @Test
    void reconcileOpenPolls_whenUnknownMessageAndCloseThrows_continuesWithoutFailure() throws Exception {
        PollService pollService = mock(PollService.class);
        Poll poll = poll("poll-stale-close-fails", "5556");
        when(pollService.listOpenPolls()).thenReturn(List.of(poll));
        when(pollService.closePollIfOpen("poll-stale-close-fails")).thenThrow(new RuntimeException("write failed"));

        ReadyEvent event = mock(ReadyEvent.class, RETURNS_DEEP_STUBS);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        when(event.getClient()).thenReturn(client);
        when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class))
                .thenReturn(Mono.error(new RuntimeException("Unknown Message")));

        new PollReconciliationHandler(pollService, reminderService).reconcileOpenPolls(event).block();

        verify(pollService).closePollIfOpen("poll-stale-close-fails");
    }

    @Test
    void reconcileOpenPolls_whenUnknownChannelError_autoClosesStalePoll() throws Exception {
        PollService pollService = mock(PollService.class);
        Poll poll = poll("poll-stale-channel", "5555");
        when(pollService.listOpenPolls()).thenReturn(List.of(poll));
        when(pollService.closePollIfOpen("poll-stale-channel")).thenReturn(true);

        ReadyEvent event = mock(ReadyEvent.class, RETURNS_DEEP_STUBS);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        when(event.getClient()).thenReturn(client);
        when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class))
                .thenReturn(Mono.error(new RuntimeException("Unknown Channel")));

        new PollReconciliationHandler(pollService, reminderService).reconcileOpenPolls(event).block();

        verify(pollService).closePollIfOpen("poll-stale-channel");
    }

    @Test
    void reconcileOpenPolls_whenFetchErrorHasNoMessage_treatsItAsTransientAndKeepsThePoll() throws Exception {
        PollService pollService = mock(PollService.class);
        Poll poll = poll("poll-null-message-error", "5555");
        when(pollService.listOpenPolls()).thenReturn(List.of(poll));

        ReadyEvent event = mock(ReadyEvent.class, RETURNS_DEEP_STUBS);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        when(event.getClient()).thenReturn(client);
        when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class))
                .thenReturn(Mono.error(new RuntimeException()));

        new PollReconciliationHandler(pollService, reminderService).reconcileOpenPolls(event).block();

        verify(pollService, never()).closePollIfOpen("poll-null-message-error");
    }

    @Test
    void reconcileOpenPolls_whenRecordingTheGuildFails_stillChecksThePollMessageAndKeepsThePoll() throws Exception {
        PollService pollService = mock(PollService.class);
        Poll poll = poll("poll-guild-write-fails", "5557");
        when(pollService.listOpenPolls()).thenReturn(List.of(poll));
        doThrow(new RuntimeException("db locked")).when(pollService).setPollGuild("poll-guild-write-fails", "7001");

        ReadyEvent event = mock(ReadyEvent.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        when(event.getClient()).thenReturn(client);
        when(client.getChannelById(Snowflake.of("1001"))).thenReturn(Mono.<Channel>just(channel));
        when(channel.getGuildId()).thenReturn(Snowflake.of("7001"));
        when(channel.getMessageById(Snowflake.of("5557"))).thenReturn(Mono.just(mock(Message.class)));

        new PollReconciliationHandler(pollService, reminderService).reconcileOpenPolls(event).block();

        verify(pollService).setPollGuild("poll-guild-write-fails", "7001");
        verify(channel).getMessageById(Snowflake.of("5557"));
        verify(pollService, never()).closePollIfOpen("poll-guild-write-fails");
    }

    private static Poll poll(String pollId, String messageId) {
        Poll poll = new Poll(pollId, "1001", "creator", dates("2026-04-19"), null, 0L);
        poll.setMessageId(messageId);
        return poll;
    }
}
