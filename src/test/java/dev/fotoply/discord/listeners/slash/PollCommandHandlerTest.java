package dev.fotoply.discord.listeners.slash;

import dev.fotoply.discord.DeferredReplies;
import dev.fotoply.discord.listeners.PollAttachmentService;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.service.ReminderService;
import dev.fotoply.discord.store.Poll;
import discord4j.common.util.Snowflake;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.object.command.ApplicationCommandInteractionOption;
import discord4j.core.object.command.ApplicationCommandInteractionOptionValue;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.MessageChannel;
import discord4j.core.spec.MessageCreateMono;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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
    void repost_whenReminderServiceAbsent_stillReposts() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        Poll poll = openPollWithMessage(null);
        when(pollService.findPoll(POLL_ID)).thenReturn(Optional.of(poll));
        when(attachmentService.buildGridImageFile(any(), any(), any())).thenReturn(Mono.just(Optional.empty()));

        MessageChannel channel = targetChannel("5005");
        ChatInputInteractionEvent event = repostEvent(channel);

        subscribeExpectingNoError(new PollCommandHandler(pollService, attachmentService, null).handle(event));

        verify(pollService).linkPollMessage(POLL_ID, TARGET_CHANNEL_ID, "5005");
        verify(event.deferReply()).withEphemeral(true);
        verify(event).editReply("Poll reposted.");
    }

    /** An open poll that was never posted has nothing to clean up, so no delete may be attempted. */
    @Test
    void repost_whenOpenPollHasNoPreviousMessage_skipsTheDelete() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        ReminderService reminderService = mock(ReminderService.class);
        when(reminderService.nonRespondersForPoll(any())).thenReturn(Mono.just(Set.of()));

        Poll poll = openPollWithMessage(null);
        when(pollService.findPoll(POLL_ID)).thenReturn(Optional.of(poll));
        when(attachmentService.buildGridImageFile(any(), any(), any())).thenReturn(Mono.just(Optional.empty()));

        MessageChannel channel = targetChannel("5006");
        ChatInputInteractionEvent event = repostEvent(channel);

        subscribeExpectingNoError(new PollCommandHandler(pollService, attachmentService, reminderService).handle(event));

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
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        ReminderService reminderService = mock(ReminderService.class);
        when(reminderService.nonRespondersForPoll(any())).thenReturn(Mono.just(Set.of()));

        Poll poll = openPollWithMessage("3003");
        when(pollService.findPoll(POLL_ID)).thenReturn(Optional.of(poll));
        when(attachmentService.buildGridImageFile(any(), any(), any())).thenReturn(Mono.just(Optional.empty()));

        MessageChannel channel = targetChannel("5007");
        ChatInputInteractionEvent event = repostEvent(channel);
        when(event.getClient().getChannelById(Snowflake.of(SOURCE_CHANNEL_ID)).ofType(MessageChannel.class))
                .thenReturn(Mono.error(new RuntimeException("message already gone")));

        subscribeExpectingNoError(new PollCommandHandler(pollService, attachmentService, reminderService).handle(event));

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
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        ReminderService reminderService = mock(ReminderService.class);
        when(reminderService.nonRespondersForPoll(any())).thenReturn(Mono.just(Set.of()));

        Poll poll = openPollWithMessage(null);
        when(pollService.findPoll(POLL_ID)).thenReturn(Optional.of(poll));
        when(attachmentService.buildGridImageFile(any(), any(), any())).thenReturn(Mono.just(Optional.empty()));
        doThrow(new IllegalStateException("database is locked"))
                .when(pollService).linkPollMessage(POLL_ID, TARGET_CHANNEL_ID, "5008");

        MessageChannel channel = targetChannel("5008");
        ChatInputInteractionEvent event = repostEvent(channel);

        PollCommandHandler handler = new PollCommandHandler(pollService, attachmentService, reminderService);

        handler.handle(event).block();

        verify(event).editReply("Failed to repost poll.");
        verify(event, never()).editReply("Poll reposted.");
    }

    @Test
    void commandName_isPoll() {
        assertThat(new PollCommandHandler(mock(PollService.class), mock(PollAttachmentService.class), null).commandName())
                .isEqualTo("poll");
    }

    private static Poll openPollWithMessage(String messageId) {
        Poll poll = new Poll(POLL_ID, SOURCE_CHANNEL_ID, CREATOR_ID, List.of("2026-04-19"), null, 0L);
        poll.setMessageId(messageId);
        return poll;
    }

    private static MessageChannel targetChannel(String newMessageId) {
        MessageChannel channel = mock(MessageChannel.class);
        MessageCreateMono createMono = completedMessageCreateMono(newMessageId);
        when(channel.getId()).thenReturn(Snowflake.of(TARGET_CHANNEL_ID));
        when(channel.createMessage(anyString())).thenReturn(createMono);
        when(createMono.withComponents(anyList())).thenReturn(createMono);
        return channel;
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
        when(event.getInteraction().getGuildId()).thenReturn(Optional.empty());
        when(event.getInteraction().getChannel().ofType(MessageChannel.class)).thenReturn(Mono.just(channel));
        DeferredReplies.stub(event);
        return event;
    }

    @SuppressWarnings("unchecked")
    private static MessageCreateMono completedMessageCreateMono(String messageId) {
        MessageCreateMono createMono = mock(MessageCreateMono.class);
        Message sent = mock(Message.class, RETURNS_DEEP_STUBS);
        when(sent.getId()).thenReturn(Snowflake.of(messageId));
        org.mockito.Mockito.doAnswer(invocation -> {
            CoreSubscriber<? super Message> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onNext(sent);
            subscriber.onComplete();
            return null;
        }).when(createMono).subscribe((CoreSubscriber<? super Message>) any());
        org.mockito.Mockito.doAnswer(invocation -> {
            Subscriber<? super Message> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onNext(sent);
            subscriber.onComplete();
            return null;
        }).when(createMono).subscribe((Subscriber<? super Message>) any());
        when(createMono.flatMap(any(Function.class))).thenAnswer(invocation -> {
            Function<Message, Publisher<?>> mapper = invocation.getArgument(0);
            return Mono.from(mapper.apply(sent));
        });
        return createMono;
    }

    private static void subscribeExpectingNoError(Mono<Void> result) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        result.subscribe(ignored -> {
        }, error::set);
        assertThat(error.get()).isNull();
    }
}
