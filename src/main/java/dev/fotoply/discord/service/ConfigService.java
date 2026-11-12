package dev.fotoply.discord.service;

import dev.fotoply.discord.ChannelConfigKeys;
import dev.fotoply.discord.store.PollStore;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Service
public class ConfigService {

    private final PollStore pollStore;

    public ConfigService(PollStore pollStore) {
        this.pollStore = pollStore;
    }

    public String remindersSummary(String guildId, String channelId) {
        boolean enabled = pollStore.getChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_ENABLED)
                .map(Boolean::parseBoolean)
                .orElse(true);
        int interval = pollStore.getChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_INTERVAL_HOURS)
                .flatMap(raw -> {
                    try {
                        return Optional.of(Math.max(1, Integer.parseInt(raw)));
                    } catch (NumberFormatException _) {
                        return Optional.empty();
                    }
                })
                .orElse(24);
        String startTime = pollStore.getChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_START_TIME).orElse("(unset)");

        return "Reminders config:\n- enabled: " + enabled + "\n- intervalHours: " + interval + "\n- startTime: " + startTime;
    }

    public @Nullable String setReminders(String guildId, String channelId, @Nullable Boolean enabled, @Nullable Long intervalHours,
                                         @Nullable String startTimeRaw, boolean updateStartTime) {
        if (enabled != null) {
            pollStore.setChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_ENABLED, Boolean.toString(enabled));
        }

        if (intervalHours != null) {
            // The slash command option is an unbounded Discord integer; narrowing it straight to int
            // would wrap large values back down into "remind every hour or two".
            int clamped = (int) Math.clamp(intervalHours, 1L, Integer.MAX_VALUE);
            pollStore.setChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_INTERVAL_HOURS, Integer.toString(clamped));
        }

        if (updateStartTime) {
            String normalized = ConfigValues.normalizeStartTime(startTimeRaw == null ? "" : startTimeRaw);
            if (normalized == null) {
                return "Invalid start_time. Use HH:mm with minutes at 00, or clear.";
            }
            if ("clear".equals(normalized)) {
                pollStore.clearChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_START_TIME);
                pollStore.clearChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_LAST_SLOT);
            } else {
                pollStore.setChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_START_TIME, normalized);
            }
        }

        return null;
    }

    public String readySummary(String guildId, String channelId) {
        boolean enabled = pollStore.getChannelConfig(guildId, channelId, ChannelConfigKeys.READY_ENABLED)
                .map(Boolean::parseBoolean)
                .orElse(true);
        long delayMs = pollStore.getChannelConfig(guildId, channelId, ChannelConfigKeys.READY_DELAY_MS)
                .flatMap(raw -> {
                    try {
                        return Optional.of(Long.parseLong(raw));
                    } catch (NumberFormatException _) {
                        return Optional.empty();
                    }
                })
                .orElse(300_000L);

        return "Ready config:\n- enabled: " + enabled + "\n- delayMs: " + delayMs;
    }

    public @Nullable String setReady(String guildId, String channelId, @Nullable Boolean enabled, @Nullable String delayRaw,
                                     boolean updateDelay) {
        if (enabled != null) {
            pollStore.setChannelConfig(guildId, channelId, ChannelConfigKeys.READY_ENABLED, Boolean.toString(enabled));
        }

        if (updateDelay) {
            Long parsed = ConfigValues.parseDelayMillis(delayRaw == null ? "" : delayRaw);
            if (parsed == null || parsed <= 0) {
                return "Invalid delay. Use number (minutes) or units like 30s, 5m, 1h, 1d.";
            }
            pollStore.setChannelConfig(guildId, channelId, ChannelConfigKeys.READY_DELAY_MS, Long.toString(parsed));
        }

        return null;
    }

    /** The channel's default for new polls' "weekends only" setting; off unless an admin turned it on. */
    public boolean isWeekendsOnlyDefault(String guildId, String channelId) {
        return pollStore.getChannelConfig(guildId, channelId, ChannelConfigKeys.WEEKENDS_ONLY)
                .map(Boolean::parseBoolean)
                .orElse(false);
    }

    public String weekendsOnlySummary(String guildId, String channelId) {
        return "Weekends-only config:\n- enabled: " + isWeekendsOnlyDefault(guildId, channelId);
    }

    public void setWeekendsOnlyDefault(String guildId, String channelId, boolean enabled) {
        pollStore.setChannelConfig(guildId, channelId, ChannelConfigKeys.WEEKENDS_ONLY, Boolean.toString(enabled));
    }

    public Optional<String> getDefaultRole(String guildId, String channelId) {
        return pollStore.getChannelConfig(guildId, channelId, ChannelConfigKeys.DEFAULT_ROLE);
    }

    public void clearDefaultRole(String guildId, String channelId) {
        pollStore.clearChannelConfig(guildId, channelId, ChannelConfigKeys.DEFAULT_ROLE);
    }

    public void setDefaultRole(String guildId, String channelId, String roleId) {
        pollStore.setChannelConfig(guildId, channelId, ChannelConfigKeys.DEFAULT_ROLE, roleId);
    }
}




