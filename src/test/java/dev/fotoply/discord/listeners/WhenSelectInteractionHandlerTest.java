package dev.fotoply.discord.listeners;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.service.PollMessageService;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.store.Poll;
import discord4j.common.util.Snowflake;
import discord4j.core.event.domain.interaction.SelectMenuInteractionEvent;
import discord4j.core.object.component.ActionRow;
import discord4j.core.object.component.SelectMenu;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.MessageChannel;
import discord4j.core.spec.InteractionCallbackSpecDeferEditMono;
import discord4j.core.spec.InteractionReplyEditMono;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static dev.fotoply.discord.TestDates.date;
import static dev.fotoply.discord.TestDates.dates;

class WhenSelectInteractionHandlerTest {

    private static final String EXPIRED = "This setup has expired. Run /when again.";
    private static final String UNAVAILABLE = "That date is no longer available. Run /when again.";

    private final PollService pollService = mock(PollService.class);
    private final PollMessageService messageService = mock(PollMessageService.class);

    private WhenSelectInteractionHandler handler() {
        return new WhenSelectInteractionHandler(pollService, messageService);
    }

    private static List<LocalDate> offered(int firstDay, int count) {
        List<LocalDate> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            out.add(LocalDate.of(2026, 5, 1).plusDays(firstDay - 1L + i));
        }
        return out;
    }

    private void offerDates(List<LocalDate> dates) {
        when(pollService.listUpcomingUtcDates(90)).thenReturn(dates);
        when(pollService.listUpcomingUtcDates(120)).thenReturn(dates);
    }

    private static SelectMenuInteractionEvent firstEvent(String customId, String... values) {
        SelectMenuInteractionEvent event = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCustomId()).thenReturn(customId);
        when(event.getValues()).thenReturn(List.of(values));
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of("9001")));
        return event;
    }

    @SuppressWarnings("unchecked")
    private static List<SelectMenu> editedMenus(SelectMenuInteractionEvent event) {
        ArgumentCaptor<List<ActionRow>> captor = ArgumentCaptor.forClass(List.class);
        verify(event.edit().withContent("Select a date range")).withComponents(captor.capture());
        return captor.getValue().stream().map(row -> (SelectMenu) row.getChildren().getFirst()).toList();
    }

    @Test
    void firstSelect_whenNextNavigationSelected_rendersTheNextPageAndKeepsTheState() {
        offerDates(offered(1, 60));
        WhenSetup setup = new WhenSetup("777", false, 0, date("2026-05-02"));
        SelectMenuInteractionEvent event = firstEvent(setup.firstCustomId(), InteractionIds.NAV_FIRST_NEXT);

        handler().handleSelect(event).block();

        List<SelectMenu> menus = editedMenus(event);
        assertThat(WhenSetup.parseFirst(menus.get(0).getCustomId())).contains(new WhenSetup("777", false, 23, date("2026-05-02")));
        assertThat(menus.get(0).getOptions().getFirst().getValue()).isEqualTo(InteractionIds.NAV_FIRST_PREV);
        // The chosen date is off the visible page but still shown, and the last menu stays usable.
        assertThat(menus.get(0).getPlaceholder()).contains("First date: " + dev.fotoply.discord.util.DateUtil.label(date("2026-05-02")));
        assertThat(menus.get(1).isDisabled()).isFalse();
        assertThat(menus.get(1).getOptions().getFirst().getValue()).isEqualTo("2026-05-02");
        assertThat(WhenSetup.parseLast(menus.get(1).getCustomId())).contains(new WhenSetup("777", false, 0, date("2026-05-02")));
    }

    @Test
    void firstSelect_whenPreviousNavigationSelected_pagesBackwardsByAFullPage() {
        offerDates(offered(1, 80));
        SelectMenuInteractionEvent event = firstEvent(new WhenSetup(null, false, 46, null).firstCustomId(), InteractionIds.NAV_FIRST_PREV);

        handler().handleSelect(event).block();

        List<SelectMenu> menus = editedMenus(event);
        assertThat(WhenSetup.parseFirst(menus.get(0).getCustomId())).contains(new WhenSetup(null, false, 23, null));
        // No date is chosen yet, so the placeholder must not claim one is and the last menu stays disabled.
        assertThat(menus.get(0).getPlaceholder()).contains("Choose first date");
        assertThat(menus.get(1).isDisabled()).isTrue();
    }

    @Test
    void firstSelect_whenPagingBackPastTheStart_staysOnTheFirstPage() {
        offerDates(offered(1, 60));
        SelectMenuInteractionEvent event = firstEvent(new WhenSetup(null, false, 5, null).firstCustomId(), InteractionIds.NAV_FIRST_PREV);

        handler().handleSelect(event).block();

        assertThat(WhenSetup.parseFirst(editedMenus(event).get(0).getCustomId())).contains(new WhenSetup(null, false, 0, null));
    }

    @Test
    void firstSelect_whenPagingForwardAtTheLimit_clampsToTheOfferedDates() {
        offerDates(offered(1, 60));
        SelectMenuInteractionEvent event = firstEvent(
                new WhenSetup(null, false, WhenSetup.MAX_PAGE_START, null).firstCustomId(), InteractionIds.NAV_FIRST_NEXT);

        handler().handleSelect(event).block();

        assertThat(WhenSetup.parseFirst(editedMenus(event).get(0).getCustomId())).contains(new WhenSetup(null, false, 59, null));
    }

    @Test
    void firstSelect_whenDateChosen_enablesTheLastMenuWithAtMostTwentyDatesFromTheChoice() {
        offerDates(offered(1, 25));
        SelectMenuInteractionEvent event = firstEvent(new WhenSetup("5", false, 0, null).firstCustomId(), "2026-05-01");

        handler().handleSelect(event).block();

        List<SelectMenu> menus = editedMenus(event);
        assertThat(menus.get(1).isDisabled()).isFalse();
        assertThat(menus.get(1).getOptions()).extracting(SelectMenu.Option::getValue)
                .containsExactlyElementsOf(offered(1, 20).stream().map(LocalDate::toString).toList());
        assertThat(WhenSetup.parseFirst(menus.get(0).getCustomId())).contains(new WhenSetup("5", false, 0, date("2026-05-01")));
        assertThat(menus.get(0).getOptions()).filteredOn(SelectMenu.Option::isDefault).extracting(SelectMenu.Option::getValue)
                .containsExactly("2026-05-01");
    }

    @Test
    void firstSelect_whenWeekendsOnly_offersOnlyWeekendDatesInBothMenus() {
        // Friday 2026-11-13 through Sunday 2026-11-22.
        List<LocalDate> upcoming = new ArrayList<>();
        for (int day = 13; day <= 22; day++) {
            upcoming.add(LocalDate.of(2026, 11, day));
        }
        offerDates(upcoming);
        SelectMenuInteractionEvent event = firstEvent(new WhenSetup(null, true, 0, null).firstCustomId(), "2026-11-13");

        handler().handleSelect(event).block();

        List<String> weekends = List.of("2026-11-13", "2026-11-14", "2026-11-15", "2026-11-20", "2026-11-21", "2026-11-22");
        List<SelectMenu> menus = editedMenus(event);
        assertThat(menus.get(0).getOptions()).extracting(SelectMenu.Option::getValue).containsExactlyElementsOf(weekends);
        assertThat(menus.get(1).getOptions()).extracting(SelectMenu.Option::getValue).containsExactlyElementsOf(weekends);
        assertThat(WhenSetup.parseLast(menus.get(1).getCustomId())).contains(new WhenSetup(null, true, 0, date("2026-11-13")));
    }

    @Test
    void firstSelect_whenNothingSelected_repliesThatNothingWasReceived() {
        SelectMenuInteractionEvent event = firstEvent(new WhenSetup(null, false, 0, null).firstCustomId());

        handler().handleSelect(event).block();

        verify(event.reply().withEphemeral(true)).withContent("No selection received.");
    }

    @Test
    void firstSelect_whenSelectedDateIsNotOnOffer_isRejectedWithoutEditing() {
        offerDates(offered(2, 30));
        SelectMenuInteractionEvent event = firstEvent(new WhenSetup(null, false, 0, null).firstCustomId(), "2026-05-01");

        handler().handleSelect(event).block();

        verify(event.reply().withEphemeral(true)).withContent(UNAVAILABLE);
        verify(event, never()).edit();
    }

    @Test
    void firstSelect_whenSelectedValueIsNotADate_isRejectedAsUnavailable() {
        offerDates(offered(1, 30));
        SelectMenuInteractionEvent event = firstEvent(new WhenSetup(null, false, 0, null).firstCustomId(), "not-a-date");

        handler().handleSelect(event).block();

        verify(event.reply().withEphemeral(true)).withContent(UNAVAILABLE);
    }

    @Test
    void firstSelect_whenEarlierChosenDateHasDroppedOutOfTheOffer_isRejectedEvenForPaging() {
        offerDates(offered(2, 60));
        SelectMenuInteractionEvent event = firstEvent(new WhenSetup(null, false, 0, date("2026-05-01")).firstCustomId(), InteractionIds.NAV_FIRST_NEXT);

        handler().handleSelect(event).block();

        verify(event.reply().withEphemeral(true)).withContent(UNAVAILABLE);
        verify(event, never()).edit();
    }

    @Test
    void firstSelect_whenCustomIdIsLegacyOrMalformed_repliesThatTheSetupExpired() {
        for (String id : List.of("when:first", "when:first:", "when:first:abc:0:0:", "when:first:1:2:0:", "when:first:1:0:01:",
                "when:first:1:0:0:2026-02-30", "when:first:1:0:0:2026-5-1", "when:first:1:0:0:2026-05-01:x")) {
            SelectMenuInteractionEvent event = firstEvent(id, "2026-05-01");

            handler().handleSelect(event).block();

            verify(event.reply().withEphemeral(true)).withContent(EXPIRED);
            verify(event, never()).edit();
        }
        verifyNoInteractions(pollService);
    }

    @Test
    void lastSelect_whenCustomIdIsLegacyOrMalformed_repliesThatTheSetupExpired() throws Exception {
        for (String id : List.of("when:last", "when:last:", "when:last:1:0:", "when:last:1:0:2026-13-01", "when:last:x:0:2026-05-01",
                "when:last:1:5:2026-05-01", "when:last:1:0:2026-05-01:0")) {
            SelectMenuInteractionEvent event = firstEvent(id, "2026-05-02");

            handler().handleSelect(event).block();

            verify(event.reply().withEphemeral(true)).withContent(EXPIRED);
            verify(event, never()).deferEdit();
        }
        verify(pollService, never()).createPollForDateRange(anyString(), any(), anyString(), anyList(), any());
    }

    @Test
    void lastSelect_whenLastDateIsNotIso_rejectsBeforeBuildingARange() {
        offerDates(offered(1, 60));
        SelectMenuInteractionEvent event = firstEvent(new WhenSetup(null, false, 0, date("2026-05-01")).lastCustomId(), "not-a-date");

        handler().handleSelect(event).block();

        verify(event.reply().withEphemeral(true)).withContent("Last date must be on or after first date.");
        verify(pollService, never()).buildDateRangeInclusive(any(), any());
    }

    @Test
    void lastSelect_whenLastDateIsBeforeFirstDate_rejects() {
        offerDates(dates("2026-04-20"));
        SelectMenuInteractionEvent event = firstEvent(new WhenSetup(null, false, 0, date("2026-04-20")).lastCustomId(), "2026-04-19");

        handler().handleSelect(event).block();

        verify(event.reply().withEphemeral(true)).withContent("Last date must be on or after first date.");
    }

    @Test
    void lastSelect_whenRangeIsEmpty_rejectsWithoutCreatingAPoll() throws Exception {
        offerDates(offered(1, 60));
        when(pollService.buildDateRangeInclusive(date("2026-05-01"), date("2026-05-01"))).thenReturn(List.of());
        SelectMenuInteractionEvent event = firstEvent(new WhenSetup(null, false, 0, date("2026-05-01")).lastCustomId(), "2026-05-01");

        handler().handleSelect(event).block();

        verify(event.reply().withEphemeral(true)).withContent("Range must be 1-20 days inclusive.");
        verify(pollService, never()).createPollForDateRange(anyString(), any(), anyString(), anyList(), any());
    }

    @Test
    void lastSelect_whenRangeLargerThanTwentyDays_rejectsWithoutCreatingAPoll() throws Exception {
        offerDates(offered(1, 60));
        when(pollService.buildDateRangeInclusive(date("2026-05-01"), date("2026-05-25")))
                .thenReturn(dev.fotoply.discord.util.DateUtil.buildInclusiveRange(date("2026-05-01"), date("2026-05-25")));
        SelectMenuInteractionEvent event = firstEvent(new WhenSetup(null, false, 0, date("2026-05-01")).lastCustomId(), "2026-05-25");

        handler().handleSelect(event).block();

        verify(event.reply().withEphemeral(true)).withContent("Range must be 1-20 days inclusive.");
        verify(pollService, never()).createPollForDateRange(anyString(), any(), anyString(), anyList(), any());
    }

    @Test
    void lastSelect_whenNoValueSelected_repliesThatNothingWasReceived() {
        SelectMenuInteractionEvent event = firstEvent(new WhenSetup(null, false, 0, date("2026-04-20")).lastCustomId());

        handler().handleSelect(event).block();

        verify(event.reply().withEphemeral(true)).withContent("No selection received.");
    }

    @Test
    void lastSelect_whenWeekendsOnlyAndRangeHasMoreThanTwentyWeekendDays_rejectsWithWeekendMessage() throws Exception {
        offerDates(dates("2026-11-13", "2026-11-14"));
        when(pollService.buildDateRangeInclusive(date("2026-11-13"), date("2027-03-01")))
                .thenReturn(dev.fotoply.discord.util.DateUtil.buildInclusiveRange(date("2026-11-13"), date("2027-03-01")));
        SelectMenuInteractionEvent event = firstEvent(new WhenSetup(null, true, 0, date("2026-11-13")).lastCustomId(), "2027-03-01");

        handler().handleSelect(event).block();

        verify(event.reply().withEphemeral(true)).withContent("Range must include 1-20 weekend days.");
        verify(pollService, never()).createPollForDateRange(anyString(), any(), anyString(), anyList(), any());
    }

    @Test
    void lastSelect_whenFirstDateHasDroppedOutOfTheOffer_isRejectedAndCreatesNothing() throws Exception {
        offerDates(offered(2, 30));
        SelectMenuInteractionEvent event = firstEvent(new WhenSetup(null, false, 0, date("2026-05-01")).lastCustomId(), "2026-05-03");

        handler().handleSelect(event).block();

        verify(event.reply().withEphemeral(true)).withContent(UNAVAILABLE);
        verify(event, never()).deferEdit();
        verify(pollService, never()).createPollForDateRange(anyString(), any(), anyString(), anyList(), any());
    }

    @Test
    void lastSelect_whenWeekendsOnly_createsThePollWithOnlyTheWeekendDates() throws Exception {
        offerDates(dates("2026-11-13", "2026-11-14", "2026-11-15", "2026-11-16", "2026-11-20", "2026-11-21", "2026-11-22"));
        when(pollService.buildDateRangeInclusive(date("2026-11-13"), date("2026-11-22")))
                .thenReturn(dev.fotoply.discord.util.DateUtil.buildInclusiveRange(date("2026-11-13"), date("2026-11-22")));
        when(pollService.createPollForDateRange(anyString(), any(), anyString(), anyList(), any())).thenThrow(new RuntimeException("stop here"));
        SelectMenuInteractionEvent event = completingLastEvent(new WhenSetup(null, true, 0, date("2026-11-13")), "2026-11-22", "u-weekend-create", "2003");

        handler().handleSelect(event).block();

        verify(pollService).createPollForDateRange(eq("2003"), any(), eq("u-weekend-create"),
                eq(dates("2026-11-13", "2026-11-14", "2026-11-15", "2026-11-20", "2026-11-21", "2026-11-22")), any());
    }

    @Test
    void lastSelect_whenRoleIsInTheSetup_createsThePollWithThatRoleAndIgnoresTheChannelDefault() throws Exception {
        offerDates(offered(1, 60));
        when(pollService.buildDateRangeInclusive(date("2026-05-01"), date("2026-05-01"))).thenReturn(dates("2026-05-01"));
        when(pollService.findDefaultRoleForChannel("2004")).thenReturn(Optional.of("999"));
        when(pollService.createPollForDateRange(anyString(), any(), anyString(), anyList(), any())).thenThrow(new RuntimeException("stop here"));
        SelectMenuInteractionEvent event = completingLastEvent(new WhenSetup("777", false, 0, date("2026-05-01")), "2026-05-01", "u6", "2004");

        handler().handleSelect(event).block();

        verify(pollService).createPollForDateRange(eq("2004"), any(), eq("u6"), eq(dates("2026-05-01")), eq(Set.of("777")));
    }

    @Test
    void lastSelect_whenNoRoleInTheSetup_appliesTheChannelDefaultRole() throws Exception {
        offerDates(offered(1, 60));
        when(pollService.buildDateRangeInclusive(date("2026-05-01"), date("2026-05-01"))).thenReturn(dates("2026-05-01"));
        when(pollService.findDefaultRoleForChannel("2005")).thenReturn(Optional.of("999"));
        when(pollService.createPollForDateRange(anyString(), any(), anyString(), anyList(), any())).thenThrow(new RuntimeException("stop here"));
        SelectMenuInteractionEvent event = completingLastEvent(new WhenSetup(null, false, 0, date("2026-05-01")), "2026-05-01", "u7", "2005");

        handler().handleSelect(event).block();

        verify(pollService).createPollForDateRange(eq("2005"), any(), eq("u7"), eq(dates("2026-05-01")), eq(new LinkedHashSet<>(List.of("999"))));
    }

    @Test
    void lastSelect_whenNoRoleAndNoChannelDefault_createsThePollWithoutRoles() throws Exception {
        offerDates(offered(1, 60));
        when(pollService.buildDateRangeInclusive(date("2026-05-01"), date("2026-05-01"))).thenReturn(dates("2026-05-01"));
        when(pollService.createPollForDateRange(anyString(), any(), anyString(), anyList(), any())).thenThrow(new RuntimeException("stop here"));
        SelectMenuInteractionEvent event = completingLastEvent(new WhenSetup(null, false, 0, date("2026-05-01")), "2026-05-01", "u8", "2006");

        handler().handleSelect(event).block();

        verify(pollService).createPollForDateRange(eq("2006"), any(), eq("u8"), eq(dates("2026-05-01")), eq(Set.of()));
    }

    private static SelectMenuInteractionEvent completingLastEvent(WhenSetup setup, String last, String userId, String channelId) {
        SelectMenuInteractionEvent event = firstEvent(setup.lastCustomId(), last);
        MessageChannel channel = mock(MessageChannel.class);
        InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.deferEdit()).thenReturn(deferEditMono);
        when(deferEditMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        InteractionReplyEditMono editMono = mock(InteractionReplyEditMono.class);
        when(event.editReply()).thenReturn(editMono);
        when(editMono.withContentOrNull(anyString())).thenReturn(editMono);
        when(editMono.withComponents(anyList())).thenReturn(editMono);
        when(editMono.then()).thenReturn(Mono.empty());
        when(event.getInteraction().getChannel()).thenReturn(Mono.just(channel));
        when(channel.getId()).thenReturn(Snowflake.of(channelId));
        return event;
    }

    @Test
    void lastSelect_whenPollIsCreated_postsItThroughTheMessageServiceAndLinksTheMessage() throws Exception {
        offerDates(offered(1, 60));
        Poll poll = new Poll("poll-posted", "2302", "u5", dates("2026-05-04"), null, 0L);
        when(pollService.buildDateRangeInclusive(date("2026-05-04"), date("2026-05-04"))).thenReturn(dates("2026-05-04"));
        when(pollService.createPollForDateRange(anyString(), any(), anyString(), anyList(), any())).thenReturn(poll);

        SelectMenuInteractionEvent event = completingLastEvent(new WhenSetup(null, false, 0, date("2026-05-04")), "2026-05-04", "u5", "2302");
        MessageChannel channel = event.getInteraction().getChannel().block();
        Message posted2303 = postedMessage("2303");
        when(messageService.post(eq(channel), eq(poll), any())).thenReturn(Mono.just(posted2303));
        when(event.deleteReply()).thenReturn(Mono.empty());

        handler().handleSelect(event).block();

        verify(pollService).linkPollMessage("poll-posted", "2302", "2303");
        // A freshly posted poll has to register as activity, or its ready notification never arms.
        verify(pollService).recordPollActivity("poll-posted");
        verify(event).deleteReply();
    }

    @Test
    void lastSelect_whenCreatePollThrows_isSwallowed() throws Exception {
        offerDates(offered(1, 60));
        when(pollService.buildDateRangeInclusive(date("2026-05-01"), date("2026-05-01"))).thenReturn(dates("2026-05-01"));
        when(pollService.createPollForDateRange(anyString(), any(), anyString(), anyList(), any())).thenThrow(new RuntimeException("create failed"));
        SelectMenuInteractionEvent event = completingLastEvent(new WhenSetup(null, false, 0, date("2026-05-01")), "2026-05-01", "u2", "2002");

        handler().handleSelect(event).block();

        verifyNoInteractions(messageService);
    }

    @Test
    void lastSelect_whenPostingFailsAndCleanupThrows_isSwallowed() throws Exception {
        offerDates(offered(1, 60));
        Poll poll = new Poll("poll-1", "2102", "u3", dates("2026-05-02"), null, 0L);
        when(pollService.buildDateRangeInclusive(date("2026-05-02"), date("2026-05-02"))).thenReturn(dates("2026-05-02"));
        when(pollService.createPollForDateRange(anyString(), any(), anyString(), anyList(), any())).thenReturn(poll);
        doThrow(new RuntimeException("cleanup failed")).when(pollService).removePoll("poll-1");
        SelectMenuInteractionEvent event = completingLastEvent(new WhenSetup(null, false, 0, date("2026-05-02")), "2026-05-02", "u3", "2102");
        when(messageService.post(any(), eq(poll), any())).thenReturn(Mono.error(new RuntimeException("post failed")));

        handler().handleSelect(event).block();

        verify(pollService).removePoll("poll-1");
    }

    @Test
    void select_whenThereIsNoGuild_repliesThatItOnlyWorksInAServer() {
        for (String id : List.of(new WhenSetup(null, false, 0, null).firstCustomId(),
                new WhenSetup(null, false, 0, date("2026-05-01")).lastCustomId(), InteractionIds.WHEN_FIRST, InteractionIds.WHEN_LAST)) {
            SelectMenuInteractionEvent event = firstEvent(id, "2026-05-01");
            when(event.getInteraction().getGuildId()).thenReturn(Optional.empty());

            handler().handleSelect(event).block();

            verify(event.reply().withEphemeral(true)).withContent("The /when command only works in a server.");
        }
        verifyNoInteractions(pollService);
    }

    @Test
    void select_whenTheSetupCarriesTheEveryoneRole_isRefused() throws Exception {
        for (String id : List.of(new WhenSetup("9001", false, 0, null).firstCustomId(),
                new WhenSetup("9001", false, 0, date("2026-05-01")).lastCustomId())) {
            SelectMenuInteractionEvent event = firstEvent(id, "2026-05-01");

            handler().handleSelect(event).block();

            verify(event.reply().withEphemeral(true)).withContent(WhenSetup.EVERYONE_REFUSED);
        }
        verifyNoInteractions(pollService);
    }

    @Test
    void lastSelect_whenTheChannelDefaultRoleIsTheEveryoneRole_createsThePollWithoutRoles() throws Exception {
        offerDates(offered(1, 60));
        when(pollService.buildDateRangeInclusive(date("2026-05-01"), date("2026-05-01"))).thenReturn(dates("2026-05-01"));
        when(pollService.findDefaultRoleForChannel("2007")).thenReturn(Optional.of("9001"));
        when(pollService.createPollForDateRange(anyString(), any(), anyString(), anyList(), any())).thenThrow(new RuntimeException("stop here"));
        SelectMenuInteractionEvent event = completingLastEvent(new WhenSetup(null, false, 0, date("2026-05-01")), "2026-05-01", "u9", "2007");
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of("9001")));

        handler().handleSelect(event).block();

        verify(pollService).createPollForDateRange(eq("2007"), eq("9001"), eq("u9"), eq(dates("2026-05-01")), eq(Set.of()));
    }

    @Test
    void lastSelect_whenLinkingThePostedMessageFails_isSwallowed() throws Exception {
        offerDates(offered(1, 60));
        Poll poll = new Poll("poll-2", "2202", "u4", dates("2026-05-03"), null, 0L);
        when(pollService.buildDateRangeInclusive(date("2026-05-03"), date("2026-05-03"))).thenReturn(dates("2026-05-03"));
        when(pollService.createPollForDateRange(anyString(), any(), anyString(), anyList(), any())).thenReturn(poll);
        doThrow(new RuntimeException("persist failed")).when(pollService).linkPollMessage("poll-2", "2202", "2203");
        SelectMenuInteractionEvent event = completingLastEvent(new WhenSetup(null, false, 0, date("2026-05-03")), "2026-05-03", "u4", "2202");
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of("9001")));
        Message posted2203 = postedMessage("2203");
        when(posted2203.delete()).thenReturn(Mono.empty());
        when(messageService.post(any(), eq(poll), eq(Optional.of(Snowflake.of("9001"))))).thenReturn(Mono.just(posted2203));

        handler().handleSelect(event).block();

        verify(pollService).linkPollMessage("poll-2", "2202", "2203");
        // Without its link the message would show buttons whose votes are never drawn, so neither stays.
        verify(pollService).removePoll("poll-2");
        verify(posted2203).delete();
        verify(event, never()).deleteReply();
    }

    @Test
    void lastSelect_whenLinkingFailsAndTheMessageCannotBeDeleted_stillRemovesThePoll() throws Exception {
        offerDates(offered(1, 60));
        Poll poll = new Poll("poll-3", "2402", "u10", dates("2026-05-03"), null, 0L);
        when(pollService.buildDateRangeInclusive(date("2026-05-03"), date("2026-05-03"))).thenReturn(dates("2026-05-03"));
        when(pollService.createPollForDateRange(anyString(), any(), anyString(), anyList(), any())).thenReturn(poll);
        doThrow(new RuntimeException("persist failed")).when(pollService).linkPollMessage("poll-3", "2402", "2403");
        doThrow(new RuntimeException("cleanup failed")).when(pollService).removePoll("poll-3");
        SelectMenuInteractionEvent event = completingLastEvent(new WhenSetup(null, false, 0, date("2026-05-03")), "2026-05-03", "u10", "2402");
        Message posted2403 = postedMessage("2403");
        when(posted2403.delete()).thenReturn(Mono.error(new RuntimeException("delete denied")));
        when(messageService.post(any(), eq(poll), any())).thenReturn(Mono.just(posted2403));

        handler().handleSelect(event).block();

        verify(pollService).removePoll("poll-3");
        verify(posted2403).delete();
    }

    private static Message postedMessage(String messageId) {
        Message sent = mock(Message.class);
        when(sent.getId()).thenReturn(Snowflake.of(messageId));
        return sent;
    }
}
