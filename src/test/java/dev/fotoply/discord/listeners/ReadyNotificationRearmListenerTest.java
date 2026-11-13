package dev.fotoply.discord.listeners;

import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.service.ReadyNotificationService;
import dev.fotoply.discord.store.Poll;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.event.domain.lifecycle.ReadyEvent;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

import static dev.fotoply.discord.TestDates.dates;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReadyNotificationRearmListenerTest {

    private final GatewayDiscordClient client = mock(GatewayDiscordClient.class);
    private final PollService pollService = mock(PollService.class);
    private final ReadyNotificationService readyNotificationService = mock(ReadyNotificationService.class);

    @Test
    void rearmOpenPolls_whenOnePollFails_stillChecksTheOthers() {
        doReturn(Flux.empty()).when(client).on(eq(ReadyEvent.class), any());
        when(pollService.listOpenPolls()).thenReturn(List.of(poll("broken"), poll("fine")));
        when(readyNotificationService.onPollActivity("broken")).thenReturn(Mono.error(new IllegalStateException("channel unreachable")));
        when(readyNotificationService.onPollActivity("fine")).thenReturn(Mono.empty());

        new ReadyNotificationRearmListener(client, pollService, readyNotificationService).rearmOpenPolls().block();

        verify(readyNotificationService).onPollActivity("fine");
    }

    @Test
    void readyEventStream_whenItFails_isSwallowedSoTheBotKeepsRunning() {
        doReturn(Flux.error(new IllegalStateException("gateway broke"))).when(client).on(eq(ReadyEvent.class), any());

        new ReadyNotificationRearmListener(client, pollService, readyNotificationService);

        verify(client).on(eq(ReadyEvent.class), any());
    }

    private static Poll poll(String pollId) {
        return new Poll(pollId, "1001", "creator", dates("2026-04-19"), null, 0L);
    }
}
