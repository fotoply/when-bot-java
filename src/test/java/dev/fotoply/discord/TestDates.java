package dev.fotoply.discord;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;

/** Keeps the many tests that spell dates as ISO text readable now that the domain works on {@link LocalDate}. */
public final class TestDates {

    private TestDates() {
    }

    public static LocalDate date(String iso) {
        return LocalDate.parse(iso);
    }

    public static List<LocalDate> dates(String... iso) {
        return Arrays.stream(iso).map(LocalDate::parse).toList();
    }
}
