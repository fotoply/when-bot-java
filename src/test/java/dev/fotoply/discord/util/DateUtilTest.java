package dev.fotoply.discord.util;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DateUtilTest {

    @Test
    void dateValidation_isValidIsoDate_whenValuesProvided_validatesIsoDates() {
        assertThat(DateUtil.isValidIsoDate("2026-02-28")).isTrue();
        assertThat(DateUtil.isValidIsoDate("2024-02-29")).isTrue();
        assertThat(DateUtil.isValidIsoDate("2025-02-29")).isFalse();
        assertThat(DateUtil.isValidIsoDate("2026/02/28")).isFalse();
        assertThat(DateUtil.isValidIsoDate("")).isFalse();
        assertThat(DateUtil.isValidIsoDate(null)).isFalse();
    }

    @Test
    void dateRange_buildInclusiveRange_whenBoundsProvided_buildsInclusiveRange() {
        List<String> range = DateUtil.buildInclusiveRange("2026-04-17", "2026-04-20");
        assertThat(range).containsExactly("2026-04-17", "2026-04-18", "2026-04-19", "2026-04-20");
        assertThat(DateUtil.buildInclusiveRange("2026-04-21", "2026-04-20")).isEmpty();
    }

    @Test
    void dateLabel_labelAndDayShort_whenDateProvided_formatsWeekdayTitleCase() {
        assertThat(DateUtil.label("2026-04-20")).startsWith("Mon ");
        assertThat(DateUtil.dayShort(LocalDate.of(2026, 4, 21))).isEqualTo("Tue");
        assertThat(DateUtil.dayMonthLabel("2026-04-20")).isEqualTo("Mon 20/04");
    }

    @Test
    void dateRange_buildInclusiveRange_whenCrossingMonthYearBoundaries_buildsExpectedRange() {
        assertThat(DateUtil.buildInclusiveRange("2026-01-30", "2026-02-02"))
                .containsExactly("2026-01-30", "2026-01-31", "2026-02-01", "2026-02-02");

        assertThat(DateUtil.buildInclusiveRange("2025-12-30", "2026-01-02"))
                .containsExactly("2025-12-30", "2025-12-31", "2026-01-01", "2026-01-02");
    }

    @Test
    void dateRange_buildInclusiveRange_whenLargeRangeRequested_isDeterministic() {
        List<String> first = DateUtil.buildInclusiveRange("2026-01-01", "2026-04-10");
        List<String> second = DateUtil.buildInclusiveRange("2026-01-01", "2026-04-10");

        assertThat(first).hasSize(100);
        assertThat(second).containsExactlyElementsOf(first);
    }

    @Test
    void nextUtcDates_whenNonPositiveDays_returnsEmpty() {
        assertThat(DateUtil.nextUtcDates(0)).isEmpty();
        assertThat(DateUtil.nextUtcDates(-5)).isEmpty();
    }

    @Test
    void isWeekend_countsFridaySaturdayAndSundayOnly() {
        // 2026-11-09 is a Monday.
        assertThat(DateUtil.isWeekend("2026-11-09")).isFalse();
        assertThat(DateUtil.isWeekend("2026-11-10")).isFalse();
        assertThat(DateUtil.isWeekend("2026-11-11")).isFalse();
        assertThat(DateUtil.isWeekend("2026-11-12")).isFalse();
        assertThat(DateUtil.isWeekend("2026-11-13")).isTrue();
        assertThat(DateUtil.isWeekend("2026-11-14")).isTrue();
        assertThat(DateUtil.isWeekend("2026-11-15")).isTrue();
    }

    @Test
    void weekendsOnly_whenRangeSpansTwoWeekends_keepsFridayThroughSundayOfEach() {
        List<String> range = DateUtil.buildInclusiveRange("2026-11-13", "2026-11-22");

        assertThat(DateUtil.weekendsOnly(range)).containsExactly(
                "2026-11-13", "2026-11-14", "2026-11-15",
                "2026-11-20", "2026-11-21", "2026-11-22");
    }

    @Test
    void isGapBetween_onlyWhenDatesSkipAtLeastOneDay() {
        assertThat(DateUtil.isGapBetween("2026-11-15", "2026-11-20")).isTrue();
        assertThat(DateUtil.isGapBetween("2026-11-15", "2026-11-17")).isTrue();
        assertThat(DateUtil.isGapBetween("2026-11-15", "2026-11-16")).isFalse();
        assertThat(DateUtil.isGapBetween("2026-11-15", "2026-11-15")).isFalse();
        assertThat(DateUtil.isGapBetween("2026-12-31", "2027-01-01")).isFalse();
    }

    @Test
    void isGapBetween_whenEitherSideIsNotADate_isNeverAGap() {
        assertThat(DateUtil.isGapBetween(null, "2026-11-20")).isFalse();
        assertThat(DateUtil.isGapBetween("2026-11-15", null)).isFalse();
        assertThat(DateUtil.isGapBetween("2026-11-15", "__none__")).isFalse();
        assertThat(DateUtil.isGapBetween("__none__", "2026-11-20")).isFalse();
    }
}

