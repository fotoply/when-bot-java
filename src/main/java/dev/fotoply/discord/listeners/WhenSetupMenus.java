package dev.fotoply.discord.listeners;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.util.DateUtil;
import discord4j.core.object.component.ActionRow;
import discord4j.core.object.component.SelectMenu;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Builds the two select menus of a /when setup. Both menus are always rendered together from the
 * same {@link WhenSetup}, so they can never disagree about what has been chosen.
 */
public final class WhenSetupMenus {

    static final int FIRST_DATE_DAYS = 90;
    static final int FIRST_PAGE_SIZE = 23;
    private static final int LAST_DATE_LOOKAHEAD_DAYS = 120;
    private static final int LAST_DATE_OPTIONS = 20;

    private WhenSetupMenus() {
    }

    /** The dates a first date can be chosen from: the next 90 UTC dates, weekend days only when the setup says so. */
    public static List<LocalDate> firstDateCandidates(PollService pollService, WhenSetup setup) {
        return narrow(setup, pollService.listUpcomingUtcDates(FIRST_DATE_DAYS));
    }

    /** The first-date menu above the last-date menu, rendered for {@code setup}. */
    public static List<ActionRow> build(PollService pollService, WhenSetup setup) {
        List<LocalDate> candidates = firstDateCandidates(pollService, setup);
        int start = Math.max(0, Math.min(setup.pageStart(), candidates.size() - 1));
        WhenSetup shown = setup.withPageStart(start);
        LocalDate chosen = shown.firstDate();

        SelectMenu first = SelectMenu.of(shown.firstCustomId(), firstDateOptions(candidates, start, chosen))
                .withPlaceholder(chosen == null ? "Choose first date" : "First date: " + DateUtil.label(chosen))
                .withMinValues(1)
                .withMaxValues(1);

        SelectMenu last;
        if (chosen == null) {
            last = SelectMenu.of(shown.lastCustomId(), List.of(SelectMenu.Option.of("Select first date first", "disabled")))
                    .disabled();
        } else {
            last = SelectMenu.of(shown.lastCustomId(), lastDateOptions(pollService, shown, chosen));
        }
        last = last.withPlaceholder("Choose last date").withMinValues(1).withMaxValues(1);

        return List.of(ActionRow.of(first), ActionRow.of(last));
    }

    private static List<SelectMenu.Option> firstDateOptions(List<LocalDate> dates, int start, LocalDate chosen) {
        int end = Math.min(start + FIRST_PAGE_SIZE, dates.size());
        List<SelectMenu.Option> options = new ArrayList<>();
        if (start > 0) {
            options.add(SelectMenu.Option.of("Previous page", InteractionIds.NAV_FIRST_PREV));
        }
        for (int i = start; i < end; i++) {
            LocalDate date = dates.get(i);
            SelectMenu.Option option = SelectMenu.Option.of(DateUtil.label(date), DateUtil.formatIso(date));
            options.add(date.equals(chosen) ? option.withDefault(true) : option);
        }
        if (end < dates.size()) {
            options.add(SelectMenu.Option.of("Next page", InteractionIds.NAV_FIRST_NEXT));
        }
        return options;
    }

    private static List<SelectMenu.Option> lastDateOptions(PollService pollService, WhenSetup setup, LocalDate firstDate) {
        List<LocalDate> dates = narrow(setup, pollService.listUpcomingUtcDates(LAST_DATE_LOOKAHEAD_DAYS));
        int start = Math.max(0, dates.indexOf(firstDate));
        List<SelectMenu.Option> options = new ArrayList<>();
        for (int i = start; i < Math.min(start + LAST_DATE_OPTIONS, dates.size()); i++) {
            options.add(SelectMenu.Option.of(DateUtil.label(dates.get(i)), DateUtil.formatIso(dates.get(i))));
        }
        return options;
    }

    private static List<LocalDate> narrow(WhenSetup setup, List<LocalDate> dates) {
        return setup.weekendsOnly() ? DateUtil.weekendsOnly(dates) : dates;
    }
}
