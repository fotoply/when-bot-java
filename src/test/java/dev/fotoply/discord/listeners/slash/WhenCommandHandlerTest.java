package dev.fotoply.discord.listeners.slash;

import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import discord4j.common.util.Snowflake;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.object.component.SelectMenu;
import dev.fotoply.discord.service.PollService;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class WhenCommandHandlerTest {

    @Test
    void handle_whenRoleProvided_buildsTwoSelectRowsAndStoresRole() {
        PollService pollService = mock(PollService.class);
        WhenCommandHandler handler = new WhenCommandHandler(pollService);
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        List<String> upcomingDates = List.of("2026-04-18", "2026-04-19");
        List<SelectMenu.Option> firstPage = List.of(SelectMenu.Option.of("2026-04-18", "2026-04-18"));

        when(event.getInteraction().getUser().getId().asString()).thenReturn("u-when");
        when(event.getInteraction().getChannelId()).thenReturn(Snowflake.of("555"));
        when(event.getOptionAsSnowflake("role")).thenReturn(Optional.of(Snowflake.of("777")));
        when(pollService.listUpcomingUtcDates(90)).thenReturn(upcomingDates);
        when(pollService.buildFirstDateOptionsPage(upcomingDates, 0, null)).thenReturn(firstPage);

        handler.handle(event).block();

        verify(pollService).startWhenSession("u-when", "555", "777");
        verify(pollService).listUpcomingUtcDates(90);
        verify(pollService).buildFirstDateOptionsPage(upcomingDates, 0, null);
        verify(event.reply()).withEphemeral(true);
        verify(event.reply().withEphemeral(true)).withContent("Select a date range");
    }

    @Test
    void handle_whenRoleMissing_storesNullRoleAndStillReplies() {
        PollService pollService = mock(PollService.class);
        WhenCommandHandler handler = new WhenCommandHandler(pollService);
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        List<String> upcomingDates = List.of("2026-04-18");
        List<SelectMenu.Option> firstPage = List.of(SelectMenu.Option.of("2026-04-18", "2026-04-18"));

        when(event.getInteraction().getUser().getId().asString()).thenReturn("u-when-no-role");
        when(event.getInteraction().getChannelId()).thenReturn(Snowflake.of("555"));
        when(event.getOptionAsSnowflake("role")).thenReturn(Optional.empty());
        when(pollService.listUpcomingUtcDates(90)).thenReturn(upcomingDates);
        when(pollService.buildFirstDateOptionsPage(upcomingDates, 0, null)).thenReturn(firstPage);

        handler.handle(event).block();

        verify(pollService).startWhenSession("u-when-no-role", "555", null);
        verify(event.reply()).withEphemeral(true);
        verify(event.reply().withEphemeral(true)).withContent("Select a date range");
    }
}





