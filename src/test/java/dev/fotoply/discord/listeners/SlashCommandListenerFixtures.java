package dev.fotoply.discord.listeners;

import discord4j.core.event.domain.interaction.ButtonInteractionEvent;
import discord4j.core.object.entity.Member;
import discord4j.rest.util.PermissionSet;
import reactor.core.publisher.Mono;

import java.util.Optional;

import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

final class SlashCommandListenerFixtures {

    private SlashCommandListenerFixtures() {
    }

    static ButtonInteractionEvent closeButtonEvent(String pollId, String userId, PermissionSet permissions) {
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class, RETURNS_DEEP_STUBS);
        Member member = mock(Member.class);
        when(member.getBasePermissions()).thenReturn(Mono.just(permissions));

        when(event.getCustomId()).thenReturn(dev.fotoply.discord.InteractionIds.CLOSE_PREFIX + pollId);
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        return event;
    }
}





