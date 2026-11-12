package dev.fotoply.discord.util;

import org.jspecify.annotations.Nullable;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

public final class DateUtil {
    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_LOCAL_DATE;
    private static final DateTimeFormatter DAY_SHORT = DateTimeFormatter.ofPattern("EEE", Locale.ENGLISH);
    private static final DateTimeFormatter LABEL = DateTimeFormatter.ofPattern("EEE yyyy-MM-dd", Locale.ENGLISH);
    private static final DateTimeFormatter DAY_MONTH_LABEL = DateTimeFormatter.ofPattern("EEE dd/MM", Locale.ENGLISH);

    private DateUtil() {
    }

    /** The date {@code value} spells in ISO form (yyyy-MM-dd), or empty when it is not one. The one way text becomes a date. */
    public static Optional<LocalDate> parseIso(@Nullable String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(LocalDate.parse(value, ISO));
        } catch (DateTimeParseException _) {
            return Optional.empty();
        }
    }

    /** The ISO form (yyyy-MM-dd) of {@code date}; the inverse of {@link #parseIso}. */
    public static String formatIso(LocalDate date) {
        return date.format(ISO);
    }

    public static List<LocalDate> buildInclusiveRange(LocalDate first, LocalDate last) {
        List<LocalDate> out = new ArrayList<>();
        LocalDate cursor = first;
        while (!cursor.isAfter(last)) {
            out.add(cursor);
            cursor = cursor.plusDays(1);
        }
        return out;
    }

    public static List<LocalDate> nextUtcDates(LocalDate todayUtc, int days) {
        List<LocalDate> out = new ArrayList<>(Math.max(0, days));
        for (int i = 0; i < days; i++) {
            out.add(todayUtc.plusDays(i));
        }
        return out;
    }

    /** Friday, Saturday and Sunday count as the weekend. */
    public static boolean isWeekend(LocalDate date) {
        DayOfWeek day = date.getDayOfWeek();
        return day == DayOfWeek.FRIDAY || day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY;
    }

    /** The dates in {@code dates} that fall on a {@link #isWeekend weekend}, order kept. */
    public static List<LocalDate> weekendsOnly(List<LocalDate> dates) {
        return dates.stream().filter(DateUtil::isWeekend).toList();
    }

    /** True when at least one calendar day lies between {@code previous} and {@code next}, i.e. the poll skips dates there. */
    public static boolean isGapBetween(LocalDate previous, LocalDate next) {
        return previous.plusDays(1).isBefore(next);
    }

    public static String label(LocalDate date) {
        return date.format(LABEL);
    }

    public static String dayShort(LocalDate date) {
        return date.format(DAY_SHORT);
    }

    public static String dayMonthLabel(LocalDate date) {
        return date.format(DAY_MONTH_LABEL);
    }
}

