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
}

