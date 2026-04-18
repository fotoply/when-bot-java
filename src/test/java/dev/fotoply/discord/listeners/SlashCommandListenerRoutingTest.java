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

    private PollButtonInteractionHandler pollButtonInteractionHandler;
    private WhenSelectInteractionHandler whenSelectInteractionHandler;
    private PollMessageContextHandler pollMessageContextHandler;
    private PollReconciliationHandler pollReconciliationHandler;

    @BeforeEach
    void setUp() {
        pollButtonInteractionHandler = mock(PollButtonInteractionHandler.class);
        whenSelectInteractionHandler = mock(WhenSelectInteractionHandler.class);
        pollMessageContextHandler = mock(PollMessageContextHandler.class);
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
                pollButtonInteractionHandler,
                whenSelectInteractionHandler,
                pollMessageContextHandler,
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
                pollButtonInteractionHandler,
                whenSelectInteractionHandler,
                pollMessageContextHandler,
                pollReconciliationHandler,
                List.of(handler),
                false
        );

        listener.handleSlash(event).block();

        verify(handler, never()).handle(event);
    }

    @Test
    void buttonRouting_whenAnyButtonEvent_delegatesToButtonHandler() {
        SlashCommandHandler handler = mock(SlashCommandHandler.class);
        when(handler.commandName()).thenReturn("ping");

        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class);
        when(pollButtonInteractionHandler.handleButton(event)).thenReturn(Mono.empty());

        SlashCommandListener listener = new SlashCommandListener(
                mock(GatewayDiscordClient.class),
                pollButtonInteractionHandler,
                whenSelectInteractionHandler,
                pollMessageContextHandler,
                pollReconciliationHandler,
                List.of(handler),
                false
        );

        listener.handleButton(event).block();

        verify(pollButtonInteractionHandler).handleButton(event);
    }
}

