package dev.fotoply.discord.listeners;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.service.PermissionService;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.service.PollUpdateBatchService;
import dev.fotoply.discord.store.Poll;
import discord4j.core.event.domain.interaction.ButtonInteractionEvent;
import discord4j.core.spec.InteractionCallbackSpecDeferEditMono;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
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
}



