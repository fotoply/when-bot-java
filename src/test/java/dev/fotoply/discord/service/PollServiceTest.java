package dev.fotoply.discord.service;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.store.PollStore;
import dev.fotoply.discord.store.SessionStore;
import discord4j.core.object.component.SelectMenu;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Paging arithmetic and session bookkeeping in {@link PollService}. */
class PollServiceTest {

    private PollStore pollStore;
    private SessionStore sessionStore;
    private ConfigService configService;
    private ReadyNotificationService readyNotificationService;
    private PollService service;

    @BeforeEach
    void setUp() {
        pollStore = mock(PollStore.class);
        sessionStore = new SessionStore();
        configService = mock(ConfigService.class);
        readyNotificationService = mock(ReadyNotificationService.class);
        service = new PollService(pollStore, sessionStore, configService, readyNotificationService);
    }

    // ---------------------------------------------------------------- session

    @Test
    void startWhenSession_whenSessionAlreadyPaged_resetsPageBackToFirstAndReturnsSession() {
        SessionStore.Session existing = sessionStore.getOrCreate("user-1", "channel-1");
        existing.setFirstDateStartIndex(23);
        existing.setRoleIds(Set.of("stale-role"));

        SessionStore.Session started = service.startWhenSession("user-1", "channel-1", "role-1", false);

        assertThat(started).isSameAs(existing);
        assertThat(started.getFirstDateStartIndex()).isZero();
        assertThat(started.getRoleIds()).containsExactly("role-1");
    }

    /**
     * A first date left over from an abandoned setup would otherwise pair with whatever last date gets
     * picked next, for instance from a still-visible older setup message.
     */
    @Test
    void startWhenSession_whenPreviousSetupChoseAFirstDate_forgetsIt() {
        service.getOrCreateWhenSession("user-1", "channel-1").setFirstDate("2026-01-01");

        SessionStore.Session fresh = service.startWhenSession("user-1", "channel-1", null, false);

        assertThat(fresh.getFirstDate()).isNull();
    }

    @Test
    void whenSession_whenSameUserSetsUpInTwoChannels_keepsTheSetupsApart() {
        service.startWhenSession("user-1", "channel-a", "role-a", false);
        service.startWhenSession("user-1", "channel-b", null, false);
        service.getOrCreateWhenSession("user-1", "channel-a").setFirstDate("2026-01-01");

        assertThat(service.findWhenSession("user-1", "channel-a").getRoleIds()).containsExactly("role-a");
        assertThat(service.findWhenSession("user-1", "channel-b").getRoleIds()).isEmpty();
        assertThat(service.findWhenSession("user-1", "channel-b").getFirstDate()).isNull();

        service.clearWhenSession("user-1", "channel-a");

        assertThat(service.findWhenSession("user-1", "channel-a")).isNull();
        assertThat(service.findWhenSession("user-1", "channel-b")).isNotNull();
    }

    @Test
    void startWhenSession_whenRoleIdBlankOrNull_leavesRoleSelectionEmpty() {
        assertThat(service.startWhenSession("user-blank", "channel", "  ", false).getRoleIds()).isEmpty();
        assertThat(service.startWhenSession("user-null", "channel", null, false).getRoleIds()).isEmpty();
    }

    @Test
    void formatDateLabel_whenIsoDate_returnsWeekdayPrefixedLabel() {
        assertThat(service.formatDateLabel("2026-04-19")).isEqualTo("Sun 2026-04-19");
    }

    // ---------------------------------------------------------------- delegation

    @Test
    void toggleAllVotes_whenStoreAccepts_propagatesStoreResult() throws Exception {
        when(pollStore.toggleAll("poll-1", "user-1")).thenReturn(true);
        when(pollStore.toggleAll("poll-closed", "user-1")).thenReturn(false);

        assertThat(service.toggleAllVotes("poll-1", "user-1")).isTrue();
        assertThat(service.toggleAllVotes("poll-closed", "user-1")).isFalse();
    }

    @Test
    void cancelReadyNotification_whenCalled_cancelsPendingNotificationForPoll() {
        service.cancelReadyNotification("poll-1");

        verify(readyNotificationService).cancelPending("poll-1");
    }

    @Test
    void recordPollActivity_whenCalled_subscribesToActivityNotification() {
        when(readyNotificationService.onPollActivity("poll-1")).thenReturn(Mono.empty());

        service.recordPollActivity("poll-1");

        verify(readyNotificationService).onPollActivity("poll-1");
    }

    // ---------------------------------------------------------------- first-date paging

    @Test
    void buildFirstDateOptionsPage_whenAllDatesFitOnOnePage_omitsBothNavigationEntries() {
        List<String> dates = isoDates(10);

        List<SelectMenu.Option> options = service.buildFirstDateOptionsPage(dates, 0, null);

        assertThat(options).hasSize(10);
        assertThat(values(options)).isEqualTo(dates);
    }

    @Test
    void buildFirstDateOptionsPage_whenMoreDatesThanPageSize_showsTwentyThreeDatesAndNextOnly() {
        List<String> dates = isoDates(30);

        List<SelectMenu.Option> options = service.buildFirstDateOptionsPage(dates, 0, null);

        assertThat(options).hasSize(24);
        assertThat(values(options).subList(0, 23)).isEqualTo(dates.subList(0, 23));
        assertThat(options.getLast().getValue()).isEqualTo(InteractionIds.NAV_FIRST_NEXT);
        assertThat(values(options)).doesNotContain(InteractionIds.NAV_FIRST_PREV);
    }

    @Test
    void buildFirstDateOptionsPage_whenPagedIntoTheMiddle_showsBothNavigationEntriesAroundTheWindow() {
        List<String> dates = isoDates(30);

        List<SelectMenu.Option> options = service.buildFirstDateOptionsPage(dates, 5, null);

        assertThat(options).hasSize(25);
        assertThat(options.getFirst().getValue()).isEqualTo(InteractionIds.NAV_FIRST_PREV);
        assertThat(options.getLast().getValue()).isEqualTo(InteractionIds.NAV_FIRST_NEXT);
        assertThat(values(options).subList(1, 24)).isEqualTo(dates.subList(5, 28));
    }

    @Test
    void buildFirstDateOptionsPage_whenWindowEndsExactlyOnLastDate_omitsNextEntry() {
        List<String> dates = isoDates(30);

        List<SelectMenu.Option> options = service.buildFirstDateOptionsPage(dates, 7, null);

        assertThat(values(options)).doesNotContain(InteractionIds.NAV_FIRST_NEXT);
        assertThat(options.getFirst().getValue()).isEqualTo(InteractionIds.NAV_FIRST_PREV);
        assertThat(values(options).subList(1, 24)).isEqualTo(dates.subList(7, 30));
        assertThat(options).hasSize(24);
    }

    @Test
    void buildFirstDateOptionsPage_whenStartIndexBeyondEnd_clampsToLastDate() {
        List<String> dates = isoDates(30);

        List<SelectMenu.Option> options = service.buildFirstDateOptionsPage(dates, 500, null);

        assertThat(options).hasSize(2);
        assertThat(options.getFirst().getValue()).isEqualTo(InteractionIds.NAV_FIRST_PREV);
        assertThat(options.getLast().getValue()).isEqualTo(dates.getLast());
    }

    @Test
    void buildFirstDateOptionsPage_whenStartIndexNegative_clampsToFirstDate() {
        List<String> dates = isoDates(10);

        List<SelectMenu.Option> options = service.buildFirstDateOptionsPage(dates, -5, null);

        assertThat(values(options)).isEqualTo(dates);
    }

    @Test
    void buildFirstDateOptionsPage_whenDateListEmpty_returnsNoOptionsAtAll() {
        assertThat(service.buildFirstDateOptionsPage(List.of(), 0, null)).isEmpty();
    }

    @Test
    void buildFirstDateOptionsPage_whenSelectionOnPage_marksOnlyThatDateAsDefault() {
        List<String> dates = isoDates(10);

        List<SelectMenu.Option> options = service.buildFirstDateOptionsPage(dates, 0, dates.get(3));

        assertThat(options.get(3).isDefault()).isTrue();
        assertThat(options).filteredOn(SelectMenu.Option::isDefault).hasSize(1);
    }

    @Test
    void buildFirstDateOptionsPage_whenNoSelection_marksNothingAsDefault() {
        List<String> dates = isoDates(10);

        assertThat(service.buildFirstDateOptionsPage(dates, 0, null))
                .noneMatch(SelectMenu.Option::isDefault);
    }

    @Test
    void buildFirstDateOptionsPage_whenSelectionOnAnotherPage_marksNothingAsDefault() {
        List<String> dates = isoDates(30);

        assertThat(service.buildFirstDateOptionsPage(dates, 0, dates.get(25)))
                .noneMatch(SelectMenu.Option::isDefault);
    }

    @Test
    void buildFirstDateOptionsPage_whenDateOnPage_labelsItWithTheWeekdayLabel() {
        List<SelectMenu.Option> options = service.buildFirstDateOptionsPage(List.of("2026-04-19"), 0, null);

        assertThat(options.getFirst().getLabel()).isEqualTo("Sun 2026-04-19");
    }

    @Test
    void startWhenSession_storesTheWeekendsOnlyChoiceAndAFreshSetupReplacesIt() {
        assertThat(service.startWhenSession("user-w", "channel", null, true).isWeekendsOnly()).isTrue();
        assertThat(service.startWhenSession("user-w", "channel", null, false).isWeekendsOnly()).isFalse();
    }

    @Test
    void resolveWeekendsOnly_whenRequestedExplicitly_ignoresTheChannelDefault() {
        when(configService.isWeekendsOnlyDefault("g", "c")).thenReturn(true);

        assertThat(service.resolveWeekendsOnly("g", "c", false)).isFalse();
        assertThat(service.resolveWeekendsOnly(null, "c", true)).isTrue();
    }

    @Test
    void resolveWeekendsOnly_whenNotRequested_usesTheChannelDefault() {
        when(configService.isWeekendsOnlyDefault("g", "on")).thenReturn(true);
        when(configService.isWeekendsOnlyDefault("g", "off")).thenReturn(false);

        assertThat(service.resolveWeekendsOnly("g", "on", null)).isTrue();
        assertThat(service.resolveWeekendsOnly("g", "off", null)).isFalse();
    }

    @Test
    void resolveWeekendsOnly_whenOutsideAGuild_isOff() {
        assertThat(service.resolveWeekendsOnly(null, "c", null)).isFalse();
        org.mockito.Mockito.verifyNoInteractions(configService);
    }

    private static List<String> isoDates(int count) {
        List<String> dates = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            dates.add(java.time.LocalDate.of(2026, 4, 1).plusDays(i).toString());
        }
        return dates;
    }

    private static List<String> values(List<SelectMenu.Option> options) {
        return options.stream().map(SelectMenu.Option::getValue).toList();
    }
}
