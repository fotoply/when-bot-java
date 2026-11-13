package dev.fotoply.discord.listeners.slash;

import dev.fotoply.discord.DeferredReplies;
import dev.fotoply.discord.service.PollMessageService;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.store.Poll;
import discord4j.common.util.Snowflake;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.object.command.ApplicationCommandInteractionOption;
import discord4j.core.object.command.ApplicationCommandInteractionOptionValue;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.MessageChannel;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static dev.fotoply.discord.TestDates.dates;

/**
 * Repost edge cases the end-to-end flow test cannot reach, because they need a poll message that
 * Discord refuses to delete, or a store that fails on write after the new message is already live.
 */
class PollCommandHandlerTest {

    private static final String POLL_ID = "poll-repost";
    private static final String CREATOR_ID = "creator-1";
    private static final String SOURCE_CHANNEL_ID = "1001";
    private static final String TARGET_CHANNEL_ID = "4004";

    @Test
    void repost_whenOpenPollHasNoPreviousMessage_postsViaTheMessageServiceAndLinksIt() throws Exception {
        PollService pollService = mock(PollService.class);
        PollMessageService messageService = mock(PollMessageService.class);
        Poll poll = openPollWithMessage(null);
        when(pollService.findPoll(POLL_ID)).thenReturn(Optional.of(poll));

        MessageChannel channel = targetChannel();
        Message posted5005 = postedMessage("5005");
        when(messageService.post(eq(channel), eq(poll), any())).thenReturn(Mono.just(posted5005));
        ChatInputInteractionEvent event = repostEvent(channel);

        subscribeExpectingNoError(new PollCommandHandler(pollService, messageService).handle(event));

        verify(messageService).post(eq(channel), eq(poll), any());
        verify(pollService).linkPollMessage(POLL_ID, TARGET_CHANNEL_ID, "5005");
        verify(event.deferReply()).withEphemeral(true);
        verify(event).editReply("Poll reposted.");
    }

    /** An open poll that was never posted has nothing to clean up, so no delete may be attempted. */
    @Test
    void repost_whenOpenPollHasNoPreviousMessage_skipsTheDelete() throws Exception {
        PollService pollService = mock(PollService.class);
        PollMessageService messageService = mock(PollMessageService.class);
        Poll poll = openPollWithMessage(null);
        when(pollService.findPoll(POLL_ID)).thenReturn(Optional.of(poll));

        MessageChannel channel = targetChannel();
        Message posted5006 = postedMessage("5006");
        when(messageService.post(eq(channel), eq(poll), any())).thenReturn(Mono.just(posted5006));
        ChatInputInteractionEvent event = repostEvent(channel);

        subscribeExpectingNoError(new PollCommandHandler(pollService, messageService).handle(event));

        verify(event.getClient(), never()).getChannelById(Snowflake.of(SOURCE_CHANNEL_ID));
        verify(pollService).linkPollMessage(POLL_ID, TARGET_CHANNEL_ID, "5006");
    }

    /**
     * Deleting the old message is best-effort - Discord may have lost it already - and must never
     * stop the repost from being acknowledged.
     */
    @Test
    void repost_whenDeletingThePreviousMessageFails_stillReposts() throws Exception {
        PollService pollService = mock(PollService.class);
        PollMessageService messageService = mock(PollMessageService.class);
        Poll poll = openPollWithMessage("3003");
        when(pollService.findPoll(POLL_ID)).thenReturn(Optional.of(poll));

        MessageChannel channel = targetChannel();
        Message posted5007 = postedMessage("5007");
        when(messageService.post(eq(channel), eq(poll), any())).thenReturn(Mono.just(posted5007));
        ChatInputInteractionEvent event = repostEvent(channel);
        when(event.getClient().getChannelById(Snowflake.of(SOURCE_CHANNEL_ID)).ofType(MessageChannel.class))
                .thenReturn(Mono.error(new RuntimeException("message already gone")));

        subscribeExpectingNoError(new PollCommandHandler(pollService, messageService).handle(event));

        // The delete runs on its own subscription, so give it a moment to fail before asserting.
        verify(event.getClient(), timeout(1_000).atLeastOnce()).getChannelById(Snowflake.of(SOURCE_CHANNEL_ID));
        verify(pollService).linkPollMessage(POLL_ID, TARGET_CHANNEL_ID, "5007");
        verify(event.deferReply()).withEphemeral(true);
        verify(event).editReply("Poll reposted.");
    }

    /**
     * The new message is already live at this point, so a store failure has to surface rather than
     * be reported as a success the database does not agree with. The reply is already deferred, so
     * the failure is the answer the user gets instead of a spinner that never resolves.
     */
    @Test
    void repost_whenLinkingTheNewMessageFails_reportsTheFailure() throws Exception {
        PollService pollService = mock(PollService.class);
        PollMessageService messageService = mock(PollMessageService.class);
        Poll poll = openPollWithMessage(null);
        when(pollService.findPoll(POLL_ID)).thenReturn(Optional.of(poll));
        doThrow(new IllegalStateException("database is locked"))
                .when(pollService).linkPollMessage(POLL_ID, TARGET_CHANNEL_ID, "5008");

        MessageChannel channel = targetChannel();
        Message posted5008 = postedMessage("5008");
        when(messageService.post(eq(channel), eq(poll), any())).thenReturn(Mono.just(posted5008));
        ChatInputInteractionEvent event = repostEvent(channel);

        PollCommandHandler handler = new PollCommandHandler(pollService, messageService);

        handler.handle(event).block();

        verify(event).editReply("Failed to repost poll.");
        verify(event, never()).editReply("Poll reposted.");
    }

    @Test
    void commandName_isPoll() {
        assertThat(new PollCommandHandler(mock(PollService.class), mock(PollMessageService.class)).commandName())
                .isEqualTo("poll");
    }

    private static Poll openPollWithMessage(String messageId) {
        Poll poll = new Poll(POLL_ID, SOURCE_CHANNEL_ID, CREATOR_ID, dates("2026-04-19"), null, 0L);
        poll.setMessageId(messageId);
        return poll;
    }

    private static MessageChannel targetChannel() {
        MessageChannel channel = mock(MessageChannel.class);
        when(channel.getId()).thenReturn(Snowflake.of(TARGET_CHANNEL_ID));
        return channel;
    }

    private static Message postedMessage(String messageId) {
        Message sent = mock(Message.class);
        when(sent.getId()).thenReturn(Snowflake.of(messageId));
        return sent;
    }

    /** A {@code /poll repost id:<POLL_ID>} invocation that falls back to the current channel. */
    private static ChatInputInteractionEvent repostEvent(MessageChannel channel) {
        ApplicationCommandInteractionOptionValue idValue = mock(ApplicationCommandInteractionOptionValue.class);
        when(idValue.asString()).thenReturn(POLL_ID);

        ApplicationCommandInteractionOption idOption = mock(ApplicationCommandInteractionOption.class);
        when(idOption.getValue()).thenReturn(Optional.of(idValue));

        ApplicationCommandInteractionOption subcommand = mock(ApplicationCommandInteractionOption.class);
        when(subcommand.getName()).thenReturn("repost");
        when(subcommand.getOption("id")).thenReturn(Optional.of(idOption));
        when(subcommand.getOption("channel")).thenReturn(Optional.empty());

        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCommandName()).thenReturn("poll");
        when(event.getOptions()).thenReturn(List.of(subcommand));
        when(event.getInteraction().getUser().getId().asString()).thenReturn(CREATOR_ID);
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of("9001")));
        when(event.getInteraction().getChannel().ofType(MessageChannel.class)).thenReturn(Mono.just(channel));
        DeferredReplies.stub(event);
        return event;
    }

    private static void subscribeExpectingNoError(Mono<Void> result) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        result.subscribe(ignored -> {
        }, error::set);
        assertThat(error.get()).isNull();
    }
}
