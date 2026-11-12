package dev.fotoply.discord.util;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static dev.fotoply.discord.TestDates.date;
import static dev.fotoply.discord.TestDates.dates;
import static org.assertj.core.api.Assertions.assertThat;

class DateUtilTest {

    @Test
    void dateParsing_parseIso_whenValuesProvided_parsesOnlyIsoDates() {
        assertThat(DateUtil.parseIso("2026-02-28")).contains(date("2026-02-28"));
        assertThat(DateUtil.parseIso("2024-02-29")).contains(date("2024-02-29"));
        assertThat(DateUtil.parseIso("2025-02-29")).isEmpty();
        assertThat(DateUtil.parseIso("2026/02/28")).isEmpty();
        assertThat(DateUtil.parseIso("2026-2-8")).isEmpty();
        assertThat(DateUtil.parseIso("__none__")).isEmpty();
        assertThat(DateUtil.parseIso("")).isEmpty();
        assertThat(DateUtil.parseIso("  ")).isEmpty();
        assertThat(DateUtil.parseIso(null)).isEmpty();
    }

    @Test
    void dateParsing_formatIso_whenDateProvided_isTheInverseOfParseIso() {
        assertThat(DateUtil.formatIso(date("2026-02-08"))).isEqualTo("2026-02-08");
        assertThat(DateUtil.parseIso(DateUtil.formatIso(date("2028-02-29")))).contains(date("2028-02-29"));
    }

    @Test
    void dateRange_buildInclusiveRange_whenBoundsProvided_buildsInclusiveRange() {
        List<LocalDate> range = DateUtil.buildInclusiveRange(date("2026-04-17"), date("2026-04-20"));
        assertThat(range).containsExactlyElementsOf(dates("2026-04-17", "2026-04-18", "2026-04-19", "2026-04-20"));
        assertThat(DateUtil.buildInclusiveRange(date("2026-04-21"), date("2026-04-20"))).isEmpty();
    }

    @Test
    void dateLabel_labelAndDayShort_whenDateProvided_formatsWeekdayTitleCase() {
        assertThat(DateUtil.label(date("2026-04-20"))).isEqualTo("Mon 2026-04-20");
        assertThat(DateUtil.dayShort(LocalDate.of(2026, 4, 21))).isEqualTo("Tue");
        assertThat(DateUtil.dayMonthLabel(date("2026-04-20"))).isEqualTo("Mon 20/04");
    }

    @Test
    void dateRange_buildInclusiveRange_whenCrossingMonthYearBoundaries_buildsExpectedRange() {
        assertThat(DateUtil.buildInclusiveRange(date("2026-01-30"), date("2026-02-02")))
                .containsExactlyElementsOf(dates("2026-01-30", "2026-01-31", "2026-02-01", "2026-02-02"));

        assertThat(DateUtil.buildInclusiveRange(date("2025-12-30"), date("2026-01-02")))
                .containsExactlyElementsOf(dates("2025-12-30", "2025-12-31", "2026-01-01", "2026-01-02"));
    }

    @Test
    void dateRange_buildInclusiveRange_whenLargeRangeRequested_isDeterministic() {
        List<LocalDate> first = DateUtil.buildInclusiveRange(date("2026-01-01"), date("2026-04-10"));
        List<LocalDate> second = DateUtil.buildInclusiveRange(date("2026-01-01"), date("2026-04-10"));

        assertThat(first).hasSize(100);
        assertThat(second).containsExactlyElementsOf(first);
    }

    @Test
    void nextUtcDates_whenNonPositiveDays_returnsEmpty() {
        assertThat(DateUtil.nextUtcDates(LocalDate.parse("2026-04-20"), 0)).isEmpty();
        assertThat(DateUtil.nextUtcDates(LocalDate.parse("2026-04-20"), -5)).isEmpty();
    }

    @Test
    void nextUtcDates_whenDaysRequested_startsTodayAndCountsUp() {
        assertThat(DateUtil.nextUtcDates(date("2026-04-30"), 3))
                .containsExactly(date("2026-04-30"), date("2026-05-01"), date("2026-05-02"));
    }

    @Test
    void isWeekend_countsFridaySaturdayAndSundayOnly() {
        // 2026-11-09 is a Monday.
        assertThat(DateUtil.isWeekend(date("2026-11-09"))).isFalse();
        assertThat(DateUtil.isWeekend(date("2026-11-10"))).isFalse();
        assertThat(DateUtil.isWeekend(date("2026-11-11"))).isFalse();
        assertThat(DateUtil.isWeekend(date("2026-11-12"))).isFalse();
        assertThat(DateUtil.isWeekend(date("2026-11-13"))).isTrue();
        assertThat(DateUtil.isWeekend(date("2026-11-14"))).isTrue();
        assertThat(DateUtil.isWeekend(date("2026-11-15"))).isTrue();
    }

    @Test
    void weekendsOnly_whenRangeSpansTwoWeekends_keepsFridayThroughSundayOfEach() {
        List<LocalDate> range = DateUtil.buildInclusiveRange(date("2026-11-13"), date("2026-11-22"));

        assertThat(DateUtil.weekendsOnly(range)).containsExactlyElementsOf(dates(
                "2026-11-13", "2026-11-14", "2026-11-15",
                "2026-11-20", "2026-11-21", "2026-11-22"));
    }

    @Test
    void isGapBetween_onlyWhenDatesSkipAtLeastOneDay() {
        assertThat(DateUtil.isGapBetween(date("2026-11-15"), date("2026-11-20"))).isTrue();
        assertThat(DateUtil.isGapBetween(date("2026-11-15"), date("2026-11-17"))).isTrue();
        assertThat(DateUtil.isGapBetween(date("2026-11-15"), date("2026-11-16"))).isFalse();
        assertThat(DateUtil.isGapBetween(date("2026-11-15"), date("2026-11-15"))).isFalse();
        assertThat(DateUtil.isGapBetween(date("2026-12-31"), date("2027-01-01"))).isFalse();
    }
}
