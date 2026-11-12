package dev.fotoply.discord.util;

import org.jspecify.annotations.Nullable;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class DateUtil {
    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_LOCAL_DATE;
    private static final DateTimeFormatter DAY_SHORT = DateTimeFormatter.ofPattern("EEE", Locale.ENGLISH);
    private static final DateTimeFormatter LABEL = DateTimeFormatter.ofPattern("EEE yyyy-MM-dd", Locale.ENGLISH);
    private static final DateTimeFormatter DAY_MONTH_LABEL = DateTimeFormatter.ofPattern("EEE dd/MM", Locale.ENGLISH);

    private DateUtil() {
    }

    public static boolean isValidIsoDate(@Nullable String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        try {
            LocalDate.parse(value, ISO);
            return true;
        } catch (DateTimeParseException _) {
            return false;
        }
    }

    public static List<String> buildInclusiveRange(String firstIso, String lastIso) {
        LocalDate first = LocalDate.parse(firstIso, ISO);
        LocalDate last = LocalDate.parse(lastIso, ISO);
        if (last.isBefore(first)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        LocalDate cursor = first;
        while (!cursor.isAfter(last)) {
            out.add(cursor.format(ISO));
            cursor = cursor.plusDays(1);
        }
        return out;
    }

    public static List<String> nextUtcDates(int days) {
        LocalDate todayUtc = LocalDate.now(ZoneOffset.UTC);
        List<String> out = new ArrayList<>(Math.max(0, days));
        for (int i = 0; i < days; i++) {
            out.add(todayUtc.plusDays(i).format(ISO));
        }
        return out;
    }

    /** Friday, Saturday and Sunday count as the weekend. */
    public static boolean isWeekend(String iso) {
        DayOfWeek day = LocalDate.parse(iso, ISO).getDayOfWeek();
        return day == DayOfWeek.FRIDAY || day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY;
    }

    /** The ISO dates in {@code dates} that fall on a {@link #isWeekend weekend}, order kept. */
    public static List<String> weekendsOnly(List<String> dates) {
        return dates.stream().filter(DateUtil::isWeekend).toList();
    }

    /**
     * True when {@code previous} and {@code next} are both dates and at least one calendar day lies
     * between them, i.e. the poll skips dates there. Anything that is not a date never forms a gap.
     */
    public static boolean isGapBetween(@Nullable String previous, @Nullable String next) {
        if (!isValidIsoDate(previous) || !isValidIsoDate(next)) {
            return false;
        }
        return LocalDate.parse(previous, ISO).plusDays(1).isBefore(LocalDate.parse(next, ISO));
    }

    public static String label(String iso) {
        return LocalDate.parse(iso, ISO).format(LABEL);
    }

    public static String dayShort(LocalDate date) {
        return date.format(DAY_SHORT);
    }

    public static String dayMonthLabel(String iso) {
        return LocalDate.parse(iso, ISO).format(DAY_MONTH_LABEL);
    }
}

