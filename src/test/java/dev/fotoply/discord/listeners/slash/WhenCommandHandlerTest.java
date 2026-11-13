package dev.fotoply.discord.listeners.slash;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.fotoply.discord.listeners.WhenSetup;
import dev.fotoply.discord.service.PollService;
import discord4j.common.util.Snowflake;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.object.component.ActionRow;
import discord4j.core.object.component.SelectMenu;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static dev.fotoply.discord.TestDates.dates;

class WhenCommandHandlerTest {

    @SuppressWarnings("unchecked")
    private static List<SelectMenu> repliedMenus(ChatInputInteractionEvent event) {
        ArgumentCaptor<List<ActionRow>> captor = ArgumentCaptor.forClass(List.class);
        verify(event.reply().withEphemeral(true).withContent("Select a date range")).withComponents(captor.capture());
        return captor.getValue().stream().map(row -> (SelectMenu) row.getChildren().getFirst()).toList();
    }

    @Test
    void handle_outsideAGuild_repliesThatItOnlyWorksInAServer() {
        PollService pollService = mock(PollService.class);
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getInteraction().getGuildId()).thenReturn(Optional.empty());

        new WhenCommandHandler(pollService).handle(event).block();

        verify(event.reply().withEphemeral(true)).withContent("The /when command only works in a server.");
        verifyNoInteractions(pollService);
    }

    @Test
    void handle_whenTheRoleIsTheEveryoneRole_refusesAndOffersNoMenus() {
        PollService pollService = mock(PollService.class);
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of("9001")));
        when(event.getOptionAsSnowflake("role")).thenReturn(Optional.of(Snowflake.of("9001")));

        new WhenCommandHandler(pollService).handle(event).block();

        verify(event.reply().withEphemeral(true)).withContent(WhenSetup.EVERYONE_REFUSED);
        verifyNoInteractions(pollService);
    }

    @Test
    void handle_whenRoleProvided_buildsTwoMenusThatCarryTheRole() {
        PollService pollService = mock(PollService.class);
        WhenCommandHandler handler = new WhenCommandHandler(pollService);
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);

        when(event.getInteraction().getChannelId()).thenReturn(Snowflake.of("555"));
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of("9001")));
        when(event.getOptionAsSnowflake("role")).thenReturn(Optional.of(Snowflake.of("777")));
        when(pollService.listUpcomingUtcDates(90)).thenReturn(dates("2026-04-18", "2026-04-19"));

        handler.handle(event).block();

        verify(event.reply()).withEphemeral(true);
        List<SelectMenu> menus = repliedMenus(event);
        assertThat(menus).hasSize(2);
        assertThat(WhenSetup.parseFirst(menus.get(0).getCustomId())).contains(new WhenSetup("777", false, 0, null));
        assertThat(menus.get(0).getOptions()).extracting(SelectMenu.Option::getValue).containsExactly("2026-04-18", "2026-04-19");
        assertThat(menus.get(1).isDisabled()).isTrue();
        assertThat(menus.get(1).getCustomId()).isEqualTo(new WhenSetup("777", false, 0, null).lastCustomId());
    }

    @Test
    void handle_whenRoleMissing_buildsMenusWithoutARoleAndStillReplies() {
        PollService pollService = mock(PollService.class);
        WhenCommandHandler handler = new WhenCommandHandler(pollService);
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);

        when(event.getInteraction().getChannelId()).thenReturn(Snowflake.of("555"));
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of("9001")));
        when(event.getOptionAsSnowflake("role")).thenReturn(Optional.empty());
        when(pollService.listUpcomingUtcDates(90)).thenReturn(dates("2026-04-18"));

        handler.handle(event).block();

        verify(event.reply()).withEphemeral(true);
        assertThat(WhenSetup.parseFirst(repliedMenus(event).get(0).getCustomId())).contains(new WhenSetup(null, false, 0, null));
    }

    @Test
    void handle_whenWeekendsOnlyRequested_offersOnlyFridayToSundayAsFirstDates() {
        PollService pollService = mock(PollService.class);
        WhenCommandHandler handler = new WhenCommandHandler(pollService);
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        // Thursday 2026-11-12 through Monday 2026-11-16.
        List<LocalDate> upcomingDates = dates("2026-11-12", "2026-11-13", "2026-11-14", "2026-11-15", "2026-11-16");

        when(event.getInteraction().getChannelId()).thenReturn(Snowflake.of("555"));
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of("9001")));
        when(event.getOptionAsSnowflake("role")).thenReturn(Optional.empty());
        when(event.getOptionAsBoolean("weekends_only")).thenReturn(Optional.of(true));
        when(pollService.resolveWeekendsOnly("555", true)).thenReturn(true);
        when(pollService.listUpcomingUtcDates(90)).thenReturn(upcomingDates);

        handler.handle(event).block();

        List<SelectMenu> menus = repliedMenus(event);
        assertThat(WhenSetup.parseFirst(menus.get(0).getCustomId())).contains(new WhenSetup(null, true, 0, null));
        assertThat(menus.get(0).getOptions()).extracting(SelectMenu.Option::getValue)
                .containsExactly("2026-11-13", "2026-11-14", "2026-11-15");
    }

    @Test
    void handle_whenWeekendsOnlyOmitted_letsTheServiceApplyTheChannelDefault() {
        PollService pollService = mock(PollService.class);
        WhenCommandHandler handler = new WhenCommandHandler(pollService);
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);

        when(event.getInteraction().getChannelId()).thenReturn(Snowflake.of("555"));
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of("9001")));
        when(event.getOptionAsSnowflake("role")).thenReturn(Optional.empty());
        when(event.getOptionAsBoolean("weekends_only")).thenReturn(Optional.empty());
        when(pollService.resolveWeekendsOnly("555", null)).thenReturn(true);
        when(pollService.listUpcomingUtcDates(90)).thenReturn(List.of());

        handler.handle(event).block();

        verify(pollService).resolveWeekendsOnly("555", null);
        assertThat(WhenSetup.parseFirst(repliedMenus(event).get(0).getCustomId())).contains(new WhenSetup(null, true, 0, null));
    }
}
