package dev.fotoply.discord.listeners;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.service.PollService;
import discord4j.core.object.component.ActionRow;
import discord4j.core.object.component.SelectMenu;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The paging window of the first-date menu and the pairing of the two menus. */
class WhenSetupMenusTest {

    private final PollService pollService = mock(PollService.class);

    private List<SelectMenu> menus(WhenSetup setup, int upcoming) {
        when(pollService.listUpcomingUtcDates(90)).thenReturn(upcomingDates(upcoming));
        when(pollService.listUpcomingUtcDates(120)).thenReturn(upcomingDates(upcoming));
        List<ActionRow> rows = WhenSetupMenus.build(pollService, setup);
        return rows.stream().map(row -> (SelectMenu) row.getChildren().getFirst()).toList();
    }

    private List<SelectMenu.Option> firstOptions(int pageStart, LocalDate firstDate, int upcoming) {
        return menus(new WhenSetup(null, false, pageStart, firstDate), upcoming).getFirst().getOptions();
    }

    @Test
    void build_whenAllDatesFitOnOnePage_omitsBothNavigationEntries() {
        List<SelectMenu.Option> options = firstOptions(0, null, 10);

        assertThat(values(options)).isEqualTo(isoDates(10));
    }

    @Test
    void build_whenMoreDatesThanPageSize_showsTwentyThreeDatesAndNextOnly() {
        List<SelectMenu.Option> options = firstOptions(0, null, 30);

        assertThat(options).hasSize(24);
        assertThat(values(options).subList(0, 23)).isEqualTo(isoDates(30).subList(0, 23));
        assertThat(options.getLast().getValue()).isEqualTo(InteractionIds.NAV_FIRST_NEXT);
        assertThat(values(options)).doesNotContain(InteractionIds.NAV_FIRST_PREV);
    }

    @Test
    void build_whenPagedIntoTheMiddle_showsBothNavigationEntriesAroundTheWindow() {
        List<SelectMenu.Option> options = firstOptions(5, null, 30);

        assertThat(options).hasSize(25);
        assertThat(options.getFirst().getValue()).isEqualTo(InteractionIds.NAV_FIRST_PREV);
        assertThat(options.getLast().getValue()).isEqualTo(InteractionIds.NAV_FIRST_NEXT);
        assertThat(values(options).subList(1, 24)).isEqualTo(isoDates(30).subList(5, 28));
    }

    @Test
    void build_whenWindowEndsExactlyOnLastDate_omitsNextEntry() {
        List<SelectMenu.Option> options = firstOptions(7, null, 30);

        assertThat(values(options)).doesNotContain(InteractionIds.NAV_FIRST_NEXT);
        assertThat(options.getFirst().getValue()).isEqualTo(InteractionIds.NAV_FIRST_PREV);
        assertThat(values(options).subList(1, 24)).isEqualTo(isoDates(30).subList(7, 30));
        assertThat(options).hasSize(24);
    }

    @Test
    void build_whenPageStartBeyondEnd_clampsToLastDateAndEncodesTheClampedStart() {
        List<SelectMenu> menus = menus(new WhenSetup(null, false, 500, null), 30);

        assertThat(menus.getFirst().getOptions()).hasSize(2);
        assertThat(menus.getFirst().getOptions().getFirst().getValue()).isEqualTo(InteractionIds.NAV_FIRST_PREV);
        assertThat(menus.getFirst().getOptions().getLast().getValue()).isEqualTo(isoDates(30).getLast());
        assertThat(WhenSetup.parseFirst(menus.getFirst().getCustomId())).contains(new WhenSetup(null, false, 29, null));
    }

    @Test
    void build_whenNoDatesAreOffered_returnsMenusWithoutOptions() {
        List<SelectMenu> menus = menus(new WhenSetup(null, false, 0, null), 0);

        assertThat(menus.getFirst().getOptions()).isEmpty();
        assertThat(WhenSetup.parseFirst(menus.getFirst().getCustomId())).contains(new WhenSetup(null, false, 0, null));
    }

    @Test
    void build_whenSelectionOnPage_marksOnlyThatDateAsDefault() {
        List<SelectMenu.Option> options = firstOptions(0, upcomingDates(10).get(3), 10);

        assertThat(options.get(3).isDefault()).isTrue();
        assertThat(options).filteredOn(SelectMenu.Option::isDefault).hasSize(1);
    }

    @Test
    void build_whenNoSelection_marksNothingAsDefault() {
        assertThat(firstOptions(0, null, 10)).noneMatch(SelectMenu.Option::isDefault);
    }

    @Test
    void build_whenSelectionOnAnotherPage_marksNothingAsDefaultButKeepsItInThePlaceholder() {
        List<SelectMenu> menus = menus(new WhenSetup(null, false, 0, upcomingDates(30).get(25)), 30);

        assertThat(menus.getFirst().getOptions()).noneMatch(SelectMenu.Option::isDefault);
        assertThat(menus.getFirst().getPlaceholder()).contains("First date: Sun 2026-04-26");
    }

    @Test
    void build_whenDateOnPage_labelsItWithTheWeekdayLabel() {
        assertThat(firstOptions(0, null, 1).getFirst().getLabel()).isEqualTo("Wed 2026-04-01");
    }

    @Test
    void build_whenFirstDateChosen_bothMenusCarryItAndTheLastMenuStartsThere() {
        List<SelectMenu> menus = menus(new WhenSetup("5", true, 23, upcomingDates(60).get(4)), 60);

        assertThat(menus.get(1).isDisabled()).isFalse();
        assertThat(WhenSetup.parseLast(menus.get(1).getCustomId())).contains(new WhenSetup("5", true, 0, upcomingDates(60).get(4)));
        assertThat(WhenSetup.parseFirst(menus.get(0).getCustomId())).contains(new WhenSetup("5", true, 23, upcomingDates(60).get(4)));
        assertThat(menus.get(1).getOptions().getFirst().getValue()).isEqualTo(isoDates(60).get(4));
    }

    @Test
    void build_whenNoFirstDateChosen_theLastMenuIsDisabledWithAPlaceholderOption() {
        List<SelectMenu> menus = menus(new WhenSetup(null, false, 0, null), 30);

        assertThat(menus.get(1).isDisabled()).isTrue();
        assertThat(menus.get(1).getOptions()).extracting(SelectMenu.Option::getValue).containsExactly("disabled");
    }

    @Test
    void customIds_ofTheBuiltMenus_areDistinctWithinTheMessage() {
        List<SelectMenu> menus = menus(new WhenSetup("5", false, 0, null), 30);

        assertThat(menus.get(0).getCustomId()).isNotEqualTo(menus.get(1).getCustomId());
    }

    private static List<LocalDate> upcomingDates(int count) {
        List<LocalDate> dates = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            dates.add(LocalDate.of(2026, 4, 1).plusDays(i));
        }
        return dates;
    }

    private static List<String> isoDates(int count) {
        return upcomingDates(count).stream().map(LocalDate::toString).toList();
    }

    private static List<String> values(List<SelectMenu.Option> options) {
        return options.stream().map(SelectMenu.Option::getValue).toList();
    }
}
