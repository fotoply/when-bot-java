package dev.fotoply.discord.service;

import dev.fotoply.discord.ChannelConfigKeys;
import dev.fotoply.discord.store.PollStore;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * Owns the per-channel settings: how they are stored, their defaults and their validation.
 * Channel ids are unique across Discord, so a channel id alone identifies its settings.
 */
@Service
public class ConfigService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ConfigService.class);
    private static final String CLEAR = "clear";

    private final PollStore pollStore;

    public ConfigService(PollStore pollStore) {
        this.pollStore = pollStore;
    }

    public ChannelSettings settings(String channelId) {
        return new ChannelSettings(
                getDefaultRole(channelId),
                reminderSettings(channelId),
                readySettings(channelId),
                isWeekendsOnlyDefault(channelId)
        );
    }

    private ChannelSettings.Reminders reminderSettings(String channelId) {
        boolean enabled = flag(channelId, ChannelConfigKeys.REMINDERS_ENABLED, true);
        int intervalHours = (int) Math.clamp(
                number(channelId, ChannelConfigKeys.REMINDERS_INTERVAL_HOURS, ChannelSettings.Reminders.DEFAULT_INTERVAL_HOURS),
                1L, Integer.MAX_VALUE);
        String startTime = pollStore.getChannelConfig(channelId, ChannelConfigKeys.REMINDERS_START_TIME)
                .map(String::trim)
                .filter(raw -> !raw.isEmpty())
                .orElse(null);
        return new ChannelSettings.Reminders(enabled, intervalHours, startTime);
    }

    private ChannelSettings.Ready readySettings(String channelId) {
        boolean enabled = flag(channelId, ChannelConfigKeys.READY_ENABLED, true);
        long delayMs = Math.max(ChannelSettings.Ready.MIN_DELAY_MS,
                number(channelId, ChannelConfigKeys.READY_DELAY_MS, ChannelSettings.Ready.DEFAULT_DELAY_MS));
        return new ChannelSettings.Ready(enabled, delayMs);
    }

    private boolean flag(String channelId, String key, boolean fallback) {
        return pollStore.getChannelConfig(channelId, key).map(Boolean::parseBoolean).orElse(fallback);
    }

    private long number(String channelId, String key, long fallback) {
        Optional<String> raw = pollStore.getChannelConfig(channelId, key);
        if (raw.isEmpty()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.get().trim());
        } catch (NumberFormatException _) {
            LOGGER.warn("Invalid {} '{}' for channel {}, falling back to {}", key, raw.get(), channelId, fallback);
            return fallback;
        }
    }

    public String remindersSummary(String channelId) {
        ChannelSettings.Reminders reminders = reminderSettings(channelId);
        return "Reminders config:\n- enabled: " + reminders.enabled()
                + "\n- intervalHours: " + reminders.intervalHours()
                + "\n- startTime: " + (reminders.startTime() == null ? "(unset)" : reminders.startTime());
    }

    /**
     * Applies the given options, or none of them: every value is validated before anything is
     * written, so an error message always means the settings are unchanged.
     *
     * @return a message for the user when a value is invalid, otherwise null
     */
    public @Nullable String setReminders(String channelId, @Nullable Boolean enabled, @Nullable Long intervalHours,
                                         @Nullable String startTimeRaw, boolean updateStartTime) {
        String startTime = null;
        if (updateStartTime) {
            startTime = ConfigValues.normalizeStartTime(startTimeRaw == null ? "" : startTimeRaw);
            if (startTime == null) {
                return "Invalid start_time. Use HH:mm with minutes at 00, or clear.";
            }
        }

        if (enabled != null) {
            pollStore.setChannelConfig(channelId, ChannelConfigKeys.REMINDERS_ENABLED, Boolean.toString(enabled));
        }
        if (intervalHours != null) {
            // The slash command option is an unbounded Discord integer; narrowing it straight to int
            // would wrap large values back down into "remind every hour or two".
            int clamped = (int) Math.clamp(intervalHours, 1L, Integer.MAX_VALUE);
            pollStore.setChannelConfig(channelId, ChannelConfigKeys.REMINDERS_INTERVAL_HOURS, Integer.toString(clamped));
        }
        if (CLEAR.equals(startTime)) {
            pollStore.clearChannelConfig(channelId, ChannelConfigKeys.REMINDERS_START_TIME);
        } else if (startTime != null) {
            pollStore.setChannelConfig(channelId, ChannelConfigKeys.REMINDERS_START_TIME, startTime);
        }
        return null;
    }

    public String readySummary(String channelId) {
        ChannelSettings.Ready ready = readySettings(channelId);
        return "Ready config:\n- enabled: " + ready.enabled() + "\n- delayMs: " + ready.delayMs();
    }

    /** Applies the given options, or none of them; see {@link #setReminders}. */
    public @Nullable String setReady(String channelId, @Nullable Boolean enabled, @Nullable String delayRaw, boolean updateDelay) {
        Long delayMs = null;
        if (updateDelay) {
            delayMs = ConfigValues.parseDelayMillis(delayRaw == null ? "" : delayRaw);
            if (delayMs == null || delayMs <= 0) {
                return "Invalid delay. Use number (minutes) or units like 30s, 5m, 1h, 1d.";
            }
        }

        if (enabled != null) {
            pollStore.setChannelConfig(channelId, ChannelConfigKeys.READY_ENABLED, Boolean.toString(enabled));
        }
        if (delayMs != null) {
            pollStore.setChannelConfig(channelId, ChannelConfigKeys.READY_DELAY_MS, Long.toString(delayMs));
        }
        return null;
    }

    /** The channel's default for new polls' "weekends only" setting; off unless an admin turned it on. */
    public boolean isWeekendsOnlyDefault(String channelId) {
        return flag(channelId, ChannelConfigKeys.WEEKENDS_ONLY, false);
    }

    public String weekendsOnlySummary(String channelId) {
        return "Weekends-only config:\n- enabled: " + isWeekendsOnlyDefault(channelId);
    }

    public void setWeekendsOnlyDefault(String channelId, boolean enabled) {
        pollStore.setChannelConfig(channelId, ChannelConfigKeys.WEEKENDS_ONLY, Boolean.toString(enabled));
    }

    public Optional<String> getDefaultRole(String channelId) {
        return pollStore.getChannelConfig(channelId, ChannelConfigKeys.DEFAULT_ROLE);
    }

    public void clearDefaultRole(String channelId) {
        pollStore.clearChannelConfig(channelId, ChannelConfigKeys.DEFAULT_ROLE);
    }

    public void setDefaultRole(String channelId, String roleId) {
        pollStore.setChannelConfig(channelId, ChannelConfigKeys.DEFAULT_ROLE, roleId);
    }
}
