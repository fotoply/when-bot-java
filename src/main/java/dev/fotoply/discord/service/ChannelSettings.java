package dev.fotoply.discord.service;

import org.jspecify.annotations.Nullable;

import java.util.Optional;

/**
 * Everything an admin can configure for a channel, with defaults already applied. Read through
 * {@link ConfigService#settings}, which is the only place that knows how the values are stored.
 */
public record ChannelSettings(Optional<String> defaultRole, Reminders reminders, Ready ready, boolean weekendsOnly) {

    /** @param startTime anchor time as {@code HH:mm} UTC, or null when reminders simply repeat every interval */
    public record Reminders(boolean enabled, int intervalHours, @Nullable String startTime) {
        public static final int DEFAULT_INTERVAL_HOURS = 24;
    }

    public record Ready(boolean enabled, long delayMs) {
        public static final long DEFAULT_DELAY_MS = 300_000L;
        public static final long MIN_DELAY_MS = 1_000L;
    }
}
