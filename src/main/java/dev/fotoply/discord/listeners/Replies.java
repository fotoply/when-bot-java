package dev.fotoply.discord.listeners;

import discord4j.core.event.domain.interaction.DeferrableInteractionEvent;
import reactor.core.publisher.Mono;

/** Small helpers for replying to interactions. */
public final class Replies {

    private Replies() {
    }

    /** Replies with a message only the invoking user can see. */
    public static Mono<Void> ephemeral(DeferrableInteractionEvent event, String text) {
        return event.reply()
                .withEphemeral(true)
                .withContent(text);
    }
}
