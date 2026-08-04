package dev.fotoply.discord.listeners;

import dev.fotoply.discord.listeners.slash.SlashCommandHandler;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.event.domain.interaction.ButtonInteractionEvent;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SlashCommandListenerRoutingTest {

    private PollInteractionHandler pollInteractionHandler;
    private WhenSelectInteractionHandler whenSelectInteractionHandler;
    private PollReconciliationHandler pollReconciliationHandler;

    @BeforeEach
    void setUp() {
        pollInteractionHandler = mock(PollInteractionHandler.class);
        whenSelectInteractionHandler = mock(WhenSelectInteractionHandler.class);
        pollReconciliationHandler = mock(PollReconciliationHandler.class);
    }

    @Test
    void slashRouting_whenMatchingHandlerPresent_delegatesToHandler() {
        SlashCommandHandler handler = mock(SlashCommandHandler.class);
        when(handler.commandName()).thenReturn("ping");

        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class);
        when(event.getCommandName()).thenReturn("ping");
        when(handler.handle(event)).thenReturn(Mono.empty());

        SlashCommandListener listener = new SlashCommandListener(
                mock(GatewayDiscordClient.class),
                pollInteractionHandler,
                whenSelectInteractionHandler,
                pollReconciliationHandler,
                List.of(handler),
                false
        );

        listener.handleSlash(event).block();

        verify(handler).handle(event);
    }

    @Test
    void slashRouting_whenHandlerMissing_returnsNoOp() {
        SlashCommandHandler handler = mock(SlashCommandHandler.class);
        when(handler.commandName()).thenReturn("ping");

        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class);
        when(event.getCommandName()).thenReturn("unknown");

        SlashCommandListener listener = new SlashCommandListener(
                mock(GatewayDiscordClient.class),
                pollInteractionHandler,
                whenSelectInteractionHandler,
                pollReconciliationHandler,
                List.of(handler),
                false
        );

        listener.handleSlash(event).block();

        verify(handler, never()).handle(event);
    }

    /**
     * Two beans claiming the same command name would blow up the map build with a duplicate-key
     * error and take the whole context down; the listener keeps the last one instead.
     */
    @Test
    void slashRouting_whenTwoHandlersShareACommandName_theLastOneWins() {
        SlashCommandHandler first = mock(SlashCommandHandler.class);
        SlashCommandHandler second = mock(SlashCommandHandler.class);
        when(first.commandName()).thenReturn("ping");
        when(second.commandName()).thenReturn("ping");

        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class);
        when(event.getCommandName()).thenReturn("ping");
        when(second.handle(event)).thenReturn(Mono.empty());

        SlashCommandListener listener = new SlashCommandListener(
                mock(GatewayDiscordClient.class),
                pollInteractionHandler,
                whenSelectInteractionHandler,
                pollReconciliationHandler,
                List.of(first, second),
                false
        );

        listener.handleSlash(event).block();

        verify(second).handle(event);
        verify(first, never()).handle(event);
    }

    @Test
    void buttonRouting_whenAnyButtonEvent_delegatesToButtonHandler() {
        SlashCommandHandler handler = mock(SlashCommandHandler.class);
        when(handler.commandName()).thenReturn("ping");

        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class);
        when(pollInteractionHandler.handleButton(event)).thenReturn(Mono.empty());

        SlashCommandListener listener = new SlashCommandListener(
                mock(GatewayDiscordClient.class),
                pollInteractionHandler,
                whenSelectInteractionHandler,
                pollReconciliationHandler,
                List.of(handler),
                false
        );

        listener.handleButton(event).block();

        verify(pollInteractionHandler).handleButton(event);
    }
}

