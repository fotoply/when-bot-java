package dev.fotoply.discord.listeners;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.service.PermissionService;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.service.PollUpdateBatchService;
import dev.fotoply.discord.store.Poll;
import discord4j.common.util.Snowflake;
import discord4j.core.event.domain.interaction.ButtonInteractionEvent;
import discord4j.core.event.domain.interaction.MessageInteractionEvent;
import discord4j.core.object.entity.Member;
import discord4j.core.object.entity.Message;
import discord4j.core.spec.InteractionApplicationCommandCallbackReplyMono;
import discord4j.core.spec.InteractionCallbackSpecDeferEditMono;
import discord4j.rest.util.Permission;
import discord4j.rest.util.PermissionSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.reactivestreams.Subscriber;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;

import java.util.List;
import java.util.Optional;

import static org.mockito.Mockito.*;

@Timeout(5)
class PollInteractionHandlerTest {

    private PollService pollService;
    private PollUpdateBatchService pollUpdateBatchService;
    private PollInteractionHandler handler;

    @BeforeEach
    void setUp() {
        pollService = mock(PollService.class);
        pollUpdateBatchService = mock(PollUpdateBatchService.class);
        handler = new PollInteractionHandler(pollService, new PermissionService(), pollUpdateBatchService);
    }

    @Test
    void buttonToggle_whenThreeRapidVoteTogglesForSamePoll_schedulesRefreshForEachToggle() throws Exception {
        when(pollService.toggleDateVote("poll-rapid", "2026-04-19", "user-1")).thenReturn(true);

        for (int i = 0; i < 3; i++) {
            ButtonInteractionEvent event = mock(ButtonInteractionEvent.class, RETURNS_DEEP_STUBS);
            when(event.getCustomId()).thenReturn(InteractionIds.TOGGLE_PREFIX + "poll-rapid:2026-04-19");
            when(event.getInteraction().getUser().getId().asString()).thenReturn("user-1");
            handler.handleButton(event).block();
        }

        verify(pollService, times(3)).toggleDateVote("poll-rapid", "2026-04-19", "user-1");
        verify(pollUpdateBatchService, times(3)).scheduleRefresh("poll-rapid");
    }

    @Test
    @SuppressWarnings("unchecked")
    void buttonViewToggle_viewAction_whenOpenPoll_flushesImmediately() throws Exception {
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class);
        InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
        Poll poll = new Poll("poll-1", "channel-1", "creator-1", List.of("2026-04-19"), null, 0L);

        doAnswer(invocation -> {
            CoreSubscriber<? super Void> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onComplete();
            return null;
        }).when(deferEditMono).subscribe((CoreSubscriber<? super Void>) any());

        when(event.getCustomId()).thenReturn(InteractionIds.VIEW_PREFIX + "poll-1");
        when(event.deferEdit()).thenReturn(deferEditMono);
        when(deferEditMono.then(any(Mono.class))).thenReturn(Mono.empty());
        when(pollService.findPoll("poll-1")).thenReturn(Optional.of(poll));
        when(pollUpdateBatchService.flushNow("poll-1")).thenReturn(Mono.empty());

        handler.handleButton(event).block();

        verify(pollService).setPollViewMode("poll-1", Poll.ViewMode.GRID);
        verify(pollUpdateBatchService).flushNow("poll-1");
        verify(pollUpdateBatchService, never()).scheduleRefresh("poll-1");
        verify(event).deferEdit();
    }

    @Test
    @SuppressWarnings("unchecked")
    void messageContextReopen_whenPollAlreadyOpen_refreshesPollMessage() throws Exception {
        MessageInteractionEvent event = mock(MessageInteractionEvent.class, RETURNS_DEEP_STUBS);
        Member member = mock(Member.class);
        Message target = mock(Message.class);
        InteractionApplicationCommandCallbackReplyMono replyMono = mock(InteractionApplicationCommandCallbackReplyMono.class);
        Poll poll = new Poll("poll-open", "channel-1", "creator-1", List.of("2026-04-19"), null, 0L);

        doAnswer(invocation -> {
            CoreSubscriber<? super Void> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onComplete();
            return null;
        }).when(replyMono).subscribe((CoreSubscriber<? super Void>) any());

        when(event.getCommandName()).thenReturn("Reopen poll");
        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        when(member.getBasePermissions()).thenReturn(Mono.just(PermissionSet.of(Permission.ADMINISTRATOR)));
        when(event.reply()).thenReturn(replyMono);
        when(replyMono.withEphemeral(true)).thenReturn(replyMono);
        when(replyMono.withContent(anyString())).thenReturn(replyMono);
        when(event.getResolvedMessage()).thenReturn(target);
        when(target.getId()).thenReturn(Snowflake.of("1001"));
        when(pollService.findPollByMessage("1001")).thenReturn(Optional.of(poll));
        when(pollUpdateBatchService.flushNow("poll-open")).thenReturn(Mono.empty());

        handler.handleMessageContext(event).block();

        verify(pollUpdateBatchService).flushNow("poll-open");
        verify(pollService, never()).reopenPollById("poll-open");
    }

    @Test
    @SuppressWarnings("unchecked")
    void messageContextReopen_whenPollClosed_reopensAndFlushesImmediately() throws Exception {
        MessageInteractionEvent event = mock(MessageInteractionEvent.class, RETURNS_DEEP_STUBS);
        Member member = mock(Member.class);
        Message target = mock(Message.class);
        InteractionApplicationCommandCallbackReplyMono replyMono = mock(InteractionApplicationCommandCallbackReplyMono.class);
        Poll poll = new Poll("poll-closed", "channel-1", "creator-1", List.of("2026-04-19"), null, 0L);
        poll.setClosed(true);

        doAnswer(invocation -> {
            CoreSubscriber<? super Void> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onComplete();
            return null;
        }).when(replyMono).subscribe((CoreSubscriber<? super Void>) any());

        when(event.getCommandName()).thenReturn("Reopen poll");
        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        when(member.getBasePermissions()).thenReturn(Mono.just(PermissionSet.of(Permission.ADMINISTRATOR)));
        when(event.reply()).thenReturn(replyMono);
        when(replyMono.withEphemeral(true)).thenReturn(replyMono);
        when(replyMono.withContent(anyString())).thenReturn(replyMono);
        when(event.getResolvedMessage()).thenReturn(target);
        when(target.getId()).thenReturn(Snowflake.of("1002"));
        when(pollService.findPollByMessage("1002")).thenReturn(Optional.of(poll));
        when(pollUpdateBatchService.flushNow("poll-closed")).thenReturn(Mono.empty());

        handler.handleMessageContext(event).block();

        verify(pollService).reopenPollById("poll-closed");
        verify(pollUpdateBatchService).flushNow("poll-closed");
        verify(pollUpdateBatchService, never()).scheduleRefresh("poll-closed");
    }

    @Test
    void buttonToggle_whenToggleThrows_repliesWithFailureMessage() throws Exception {
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class, RETURNS_DEEP_STUBS);
        InteractionApplicationCommandCallbackReplyMono replyMono = mock(InteractionApplicationCommandCallbackReplyMono.class);

        when(event.getCustomId()).thenReturn(InteractionIds.TOGGLE_PREFIX + "poll-err:2026-04-19");
        when(event.getInteraction().getUser().getId().asString()).thenReturn("user-1");
        when(event.reply()).thenReturn(replyMono);
        when(replyMono.withEphemeral(true)).thenReturn(replyMono);
        when(replyMono.withContent(anyString())).thenReturn(replyMono);
        when(pollService.toggleDateVote("poll-err", "2026-04-19", "user-1")).thenThrow(new RuntimeException("db down"));

        handler.handleButton(event).block();

        verify(replyMono).withContent("Vote failed: db down");
        verify(pollUpdateBatchService, never()).scheduleRefresh("poll-err");
    }

    @Test
    void buttonToggleAll_whenToggleAllThrows_repliesWithFailureMessage() throws Exception {
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class, RETURNS_DEEP_STUBS);
        InteractionApplicationCommandCallbackReplyMono replyMono = mock(InteractionApplicationCommandCallbackReplyMono.class);

        when(event.getCustomId()).thenReturn(InteractionIds.TOGGLE_ALL_PREFIX + "poll-all-err");
        when(event.getInteraction().getUser().getId().asString()).thenReturn("user-2");
        when(event.reply()).thenReturn(replyMono);
        when(replyMono.withEphemeral(true)).thenReturn(replyMono);
        when(replyMono.withContent(anyString())).thenReturn(replyMono);
        when(pollService.toggleAllVotes("poll-all-err", "user-2")).thenThrow(new RuntimeException("store timeout"));

        handler.handleButton(event).block();

        verify(replyMono).withContent("Toggle all failed: store timeout");
        verify(pollUpdateBatchService, never()).scheduleRefresh("poll-all-err");
    }

    @Test
    void buttonViewToggle_whenSetViewModeThrows_repliesWithFailureMessage() throws Exception {
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class, RETURNS_DEEP_STUBS);
        InteractionApplicationCommandCallbackReplyMono replyMono = mock(InteractionApplicationCommandCallbackReplyMono.class);
        Poll poll = new Poll("poll-view-err", "channel-1", "creator-1", List.of("2026-04-19"), null, 0L);

        when(event.getCustomId()).thenReturn(InteractionIds.VIEW_PREFIX + "poll-view-err");
        when(event.reply()).thenReturn(replyMono);
        when(replyMono.withEphemeral(true)).thenReturn(replyMono);
        when(replyMono.withContent(anyString())).thenReturn(replyMono);
        when(pollService.findPoll("poll-view-err")).thenReturn(Optional.of(poll));
        doThrow(new RuntimeException("write failed")).when(pollService).setPollViewMode("poll-view-err", Poll.ViewMode.GRID);

        handler.handleButton(event).block();

        verify(replyMono).withContent("Failed to update view mode.");
        verify(pollUpdateBatchService, never()).flushNow("poll-view-err");
    }

    @Test
    @SuppressWarnings("unchecked")
    void messageContextReopen_whenReopenThrows_repliesWithFailureMessage() throws Exception {
        MessageInteractionEvent event = mock(MessageInteractionEvent.class, RETURNS_DEEP_STUBS);
        Member member = mock(Member.class);
        Message target = mock(Message.class);
        InteractionApplicationCommandCallbackReplyMono replyMono = mock(InteractionApplicationCommandCallbackReplyMono.class);
        Poll poll = new Poll("poll-reopen-err", "channel-1", "creator-1", List.of("2026-04-19"), null, 0L);
        poll.setClosed(true);

        doAnswer(invocation -> {
            CoreSubscriber<? super Void> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onComplete();
            return null;
        }).when(replyMono).subscribe((CoreSubscriber<? super Void>) any());
        doAnswer(invocation -> {
            Subscriber<? super Void> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onComplete();
            return null;
        }).when(replyMono).subscribe((Subscriber<? super Void>) any());

        when(event.getCommandName()).thenReturn("Reopen poll");
        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        when(member.getBasePermissions()).thenReturn(Mono.just(PermissionSet.of(Permission.ADMINISTRATOR)));
        when(event.reply()).thenReturn(replyMono);
        when(replyMono.withEphemeral(true)).thenReturn(replyMono);
        when(replyMono.withContent(anyString())).thenReturn(replyMono);
        when(event.getResolvedMessage()).thenReturn(target);
        when(target.getId()).thenReturn(Snowflake.of("9010"));
        when(pollService.findPollByMessage("9010")).thenReturn(Optional.of(poll));
        doThrow(new RuntimeException("cannot reopen")).when(pollService).reopenPollById("poll-reopen-err");

        handler.handleMessageContext(event).block();

        verify(replyMono).withContent("Failed to reopen poll.");
        verify(pollUpdateBatchService, never()).flushNow("poll-reopen-err");
    }

    @Test
    void buttonClose_whenCloseThrows_repliesWithFailureMessage() throws Exception {
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class, RETURNS_DEEP_STUBS);
        InteractionApplicationCommandCallbackReplyMono replyMono = mock(InteractionApplicationCommandCallbackReplyMono.class);
        Member member = mock(Member.class);
        Poll poll = new Poll("poll-close-err", "channel-1", "creator", List.of("2026-04-19"), null, 0L);

        when(event.getCustomId()).thenReturn(InteractionIds.CLOSE_PREFIX + "poll-close-err");
        when(event.getInteraction().getUser().getId().asString()).thenReturn("creator");
        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        when(member.getBasePermissions()).thenReturn(Mono.just(PermissionSet.none()));
        when(event.reply()).thenReturn(replyMono);
        doAnswer(invocation -> {
            CoreSubscriber<? super Void> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onComplete();
            return null;
        }).when(replyMono).subscribe((CoreSubscriber<? super Void>) any());
        doAnswer(invocation -> {
            Subscriber<? super Void> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onComplete();
            return null;
        }).when(replyMono).subscribe((Subscriber<? super Void>) any());
        when(replyMono.withEphemeral(true)).thenReturn(replyMono);
        when(replyMono.withContent(anyString())).thenReturn(replyMono);
        when(pollService.findPoll("poll-close-err")).thenReturn(Optional.of(poll));
        when(pollService.closePollIfOpen("poll-close-err")).thenThrow(new RuntimeException("close write failed"));

        handler.handleButton(event).block();

        verify(replyMono).withContent("Close failed.");
        verify(pollService, never()).cancelReadyNotification("poll-close-err");
        verify(pollUpdateBatchService, never()).flushNow("poll-close-err");
    }
}



