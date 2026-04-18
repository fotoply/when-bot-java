package dev.fotoply.discord.listeners.slash;

import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import reactor.core.publisher.Mono;

public interface SlashCommandHandler {
    String commandName();

    Mono<Void> handle(ChatInputInteractionEvent event);
}

