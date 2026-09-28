package dev.fotoply.discord.service;

import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.Locale;

public final class ConfigValues {

    private ConfigValues() {
    }

    public static Long parseDelayMillis(String input) {
        if (input == null || input.isBlank()) {
            return null;
        }

        String raw = input.trim().toLowerCase(Locale.ROOT);
        try {
            if (raw.matches("\\d+")) {
                return Math.multiplyExact(Long.parseLong(raw), 60_000L);
            }
            if (raw.matches("\\d+[smhd]")) {
                long value = Long.parseLong(raw.substring(0, raw.length() - 1));
                // The regex admits no other unit, so 'd' carries the default arm.
                long unitMillis = switch (raw.charAt(raw.length() - 1)) {
                    case 's' -> 1_000L;
                    case 'm' -> 60_000L;
                    case 'h' -> 3_600_000L;
                    default -> 86_400_000L;
                };
                return Math.multiplyExact(value, unitMillis);
            }
        } catch (NumberFormatException | ArithmeticException _) {
            // Too many digits for a long, or a delay that no longer fits in a long once in millis.
            return null;
        }
        return null;
    }

    public static String normalizeStartTime(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if ("clear".equalsIgnoreCase(value.trim())) {
            return "clear";
        }

        try {
            LocalTime parsed = LocalTime.parse(value.trim());
            if (parsed.getMinute() != 0) {
                return null;
            }
            return String.format(Locale.ROOT, "%02d:%02d", parsed.getHour(), parsed.getMinute());
        } catch (DateTimeParseException _) {
            return null;
        }
    }
}

