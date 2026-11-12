package dev.fotoply.discord.service;

import static org.mockito.ArgumentMatchers.any;
import dev.fotoply.discord.ChannelConfigKeys;
import dev.fotoply.discord.store.PollStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConfigServiceTest {

    private static final String CHANNEL_ID = "channel-1";

    private PollStore pollStore;
    private ConfigService configService;

    @BeforeEach
    void setUp() {
        pollStore = mock(PollStore.class);
        configService = new ConfigService(pollStore);
    }

    @Test
    void remindersSummary_whenUnset_usesDefaults() {
        when(pollStore.getChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_ENABLED)).thenReturn(Optional.empty());
        when(pollStore.getChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_INTERVAL_HOURS)).thenReturn(Optional.empty());
        when(pollStore.getChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_START_TIME)).thenReturn(Optional.empty());

        String summary = configService.remindersSummary(CHANNEL_ID);

        assertThat(summary)
                .contains("enabled: true")
                .contains("intervalHours: 24")
                .contains("startTime: (unset)");
    }

    @Test
    void remindersSummary_whenIntervalIsZero_clampsToOneHour() {
        when(pollStore.getChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_ENABLED)).thenReturn(Optional.of("false"));
        when(pollStore.getChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_INTERVAL_HOURS)).thenReturn(Optional.of("0"));
        when(pollStore.getChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_START_TIME)).thenReturn(Optional.of("08:00"));

        String summary = configService.remindersSummary(CHANNEL_ID);

        assertThat(summary)
                .contains("enabled: false")
                .contains("intervalHours: 1")
                .contains("startTime: 08:00");
    }

    @Test
    void remindersSummary_whenIntervalMalformed_fallsBackToDefaultInterval() {
        when(pollStore.getChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_ENABLED)).thenReturn(Optional.of("true"));
        when(pollStore.getChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_INTERVAL_HOURS)).thenReturn(Optional.of("not-a-number"));
        when(pollStore.getChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_START_TIME)).thenReturn(Optional.of("09:00"));

        String summary = configService.remindersSummary(CHANNEL_ID);

        assertThat(summary)
                .contains("enabled: true")
                .contains("intervalHours: 24")
                .contains("startTime: 09:00");
    }

    @Test
    void setReminders_whenIntervalAndClearStart_updatesAndClearsDependentState() {
        String error = configService.setReminders(CHANNEL_ID, true, 0L, "clear", true);

        assertThat(error).isNull();
        verify(pollStore).setChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_ENABLED, "true");
        verify(pollStore).setChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_INTERVAL_HOURS, "1");
        verify(pollStore).clearChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_START_TIME);
    }

    @Test
    void setReminders_whenIntervalHoursOverflowsInt_clampsInsteadOfWrappingToAnHour() {
        // The command option is a plain Discord integer, so an admin can submit far more than an int
        // holds. Narrowing that without clamping wraps a "practically never" interval into hourly spam.
        String error = configService.setReminders(CHANNEL_ID, null, 4_294_967_297L, null, false);

        assertThat(error).isNull();
        verify(pollStore).setChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_INTERVAL_HOURS,
                Integer.toString(Integer.MAX_VALUE));
    }

    @Test
    void setReminders_whenStartTimeInvalid_returnsValidationError() {
        String error = configService.setReminders(CHANNEL_ID, null, null, "08:30", true);

        assertThat(error).isEqualTo("Invalid start_time. Use HH:mm with minutes at 00, or clear.");
        verify(pollStore, never()).setChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_START_TIME, "08:30");
    }

    /** Discord omits the option entirely rather than sending an empty string, so null reaches here. */
    @Test
    void setReminders_whenStartTimeRequestedButOptionAbsent_returnsValidationError() {
        String error = configService.setReminders(CHANNEL_ID, null, null, null, true);

        assertThat(error).isEqualTo("Invalid start_time. Use HH:mm with minutes at 00, or clear.");
        verify(pollStore, never()).clearChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_START_TIME);
    }

    @Test
    void setReady_whenDelayRequestedButOptionAbsent_returnsValidationError() {
        String error = configService.setReady(CHANNEL_ID, null, null, true);

        assertThat(error).isEqualTo("Invalid delay. Use number (minutes) or units like 30s, 5m, 1h, 1d.");
        verify(pollStore, never()).setChannelConfig(eq(CHANNEL_ID), eq(ChannelConfigKeys.READY_DELAY_MS), anyString());
    }

    @Test
    void setReminders_whenUpdateStartTimeFalse_doesNotTouchStartTimeConfig() {
        String error = configService.setReminders(CHANNEL_ID, false, 6L, "11:00", false);

        assertThat(error).isNull();
        verify(pollStore).setChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_ENABLED, "false");
        verify(pollStore).setChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_INTERVAL_HOURS, "6");
        verify(pollStore, never()).setChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_START_TIME, "11:00");
        verify(pollStore, never()).clearChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_START_TIME);
    }

    @Test
    void setReminders_whenStartTimeValid_setsChannelConfig() {
        String error = configService.setReminders(CHANNEL_ID, null, null, "08:00", true);

        assertThat(error).isNull();
        verify(pollStore).setChannelConfig(CHANNEL_ID, ChannelConfigKeys.REMINDERS_START_TIME, "08:00");
    }

    @Test
    void readySummary_whenUnset_usesDefaults() {
        when(pollStore.getChannelConfig(CHANNEL_ID, ChannelConfigKeys.READY_ENABLED)).thenReturn(Optional.empty());
        when(pollStore.getChannelConfig(CHANNEL_ID, ChannelConfigKeys.READY_DELAY_MS)).thenReturn(Optional.empty());

        String summary = configService.readySummary(CHANNEL_ID);

        assertThat(summary)
                .contains("enabled: true")
                .contains("delayMs: 300000");
    }

    @Test
    void readySummary_whenDelayMalformed_fallsBackToDefaultDelay() {
        when(pollStore.getChannelConfig(CHANNEL_ID, ChannelConfigKeys.READY_ENABLED)).thenReturn(Optional.of("false"));
        when(pollStore.getChannelConfig(CHANNEL_ID, ChannelConfigKeys.READY_DELAY_MS)).thenReturn(Optional.of("oops"));

        String summary = configService.readySummary(CHANNEL_ID);

        assertThat(summary)
                .contains("enabled: false")
                .contains("delayMs: 300000");
    }

    @Test
    void readySummary_whenDelayConfigured_reportsTheStoredValue() {
        when(pollStore.getChannelConfig(CHANNEL_ID, ChannelConfigKeys.READY_ENABLED)).thenReturn(Optional.of("true"));
        when(pollStore.getChannelConfig(CHANNEL_ID, ChannelConfigKeys.READY_DELAY_MS)).thenReturn(Optional.of("45000"));

        String summary = configService.readySummary(CHANNEL_ID);

        assertThat(summary)
                .contains("enabled: true")
                .contains("delayMs: 45000");
    }

    @Test
    void setReady_whenDelayInvalid_returnsValidationError() {
        String error = configService.setReady(CHANNEL_ID, null, "0s", true);

        assertThat(error).isEqualTo("Invalid delay. Use number (minutes) or units like 30s, 5m, 1h, 1d.");
    }

    @Test
    void setReady_whenDelayIsBlank_returnsValidationError() {
        String error = configService.setReady(CHANNEL_ID, null, "", true);

        assertThat(error).isEqualTo("Invalid delay. Use number (minutes) or units like 30s, 5m, 1h, 1d.");
    }

    @Test
    void setReady_whenEnabledAndDelayProvided_persistsValues() {
        String error = configService.setReady(CHANNEL_ID, false, "2h", true);

        assertThat(error).isNull();
        verify(pollStore).setChannelConfig(CHANNEL_ID, ChannelConfigKeys.READY_ENABLED, "false");
        verify(pollStore).setChannelConfig(CHANNEL_ID, ChannelConfigKeys.READY_DELAY_MS, "7200000");
    }

    @Test
    void setReady_whenUpdateDelayFalse_doesNotPersistDelay() {
        String error = configService.setReady(CHANNEL_ID, true, "15m", false);

        assertThat(error).isNull();
        verify(pollStore).setChannelConfig(CHANNEL_ID, ChannelConfigKeys.READY_ENABLED, "true");
        verify(pollStore, never()).setChannelConfig(CHANNEL_ID, ChannelConfigKeys.READY_DELAY_MS, "900000");
    }

    @Test
    void defaultRoleMethods_delegateToPollStore() {
        when(pollStore.getChannelConfig(CHANNEL_ID, ChannelConfigKeys.DEFAULT_ROLE)).thenReturn(Optional.of("role-7"));

        Optional<String> role = configService.getDefaultRole(CHANNEL_ID);
        configService.setDefaultRole(CHANNEL_ID, "role-9");
        configService.clearDefaultRole(CHANNEL_ID);

        assertThat(role).contains("role-7");
        verify(pollStore).setChannelConfig(CHANNEL_ID, ChannelConfigKeys.DEFAULT_ROLE, "role-9");
        verify(pollStore).clearChannelConfig(CHANNEL_ID, ChannelConfigKeys.DEFAULT_ROLE);
    }

    @Test
    void weekendsOnlyDefault_whenUnset_isOff() {
        when(pollStore.getChannelConfig(CHANNEL_ID, ChannelConfigKeys.WEEKENDS_ONLY)).thenReturn(Optional.empty());

        assertThat(configService.isWeekendsOnlyDefault(CHANNEL_ID)).isFalse();
        assertThat(configService.weekendsOnlySummary(CHANNEL_ID)).isEqualTo("Weekends-only config:\n- enabled: false");
    }

    @Test
    void weekendsOnlyDefault_whenStoredTrue_isOn() {
        when(pollStore.getChannelConfig(CHANNEL_ID, ChannelConfigKeys.WEEKENDS_ONLY)).thenReturn(Optional.of("true"));

        assertThat(configService.isWeekendsOnlyDefault(CHANNEL_ID)).isTrue();
        assertThat(configService.weekendsOnlySummary(CHANNEL_ID)).isEqualTo("Weekends-only config:\n- enabled: true");
    }

    @Test
    void setWeekendsOnlyDefault_storesTheFlag() {
        configService.setWeekendsOnlyDefault(CHANNEL_ID, true);
        configService.setWeekendsOnlyDefault(CHANNEL_ID, false);

        verify(pollStore).setChannelConfig(CHANNEL_ID, ChannelConfigKeys.WEEKENDS_ONLY, "true");
        verify(pollStore).setChannelConfig(CHANNEL_ID, ChannelConfigKeys.WEEKENDS_ONLY, "false");
    }

    // ---------------------------------------------------------------- typed settings

    @Test
    void settings_whenNothingConfigured_usesDefaults() {
        ChannelSettings settings = configService.settings(CHANNEL_ID);

        assertThat(settings.defaultRole()).isEmpty();
        assertThat(settings.reminders()).isEqualTo(new ChannelSettings.Reminders(true, 24, null));
        assertThat(settings.ready()).isEqualTo(new ChannelSettings.Ready(true, 300_000L));
        assertThat(settings.weekendsOnly()).isFalse();
    }

    @Test
    void settings_whenConfigured_readsEveryValueOfThatChannel() {
        stub(ChannelConfigKeys.DEFAULT_ROLE, "role-1");
        stub(ChannelConfigKeys.REMINDERS_ENABLED, "false");
        stub(ChannelConfigKeys.REMINDERS_INTERVAL_HOURS, " 12 ");
        stub(ChannelConfigKeys.REMINDERS_START_TIME, "  08:00  ");
        stub(ChannelConfigKeys.READY_ENABLED, "false");
        stub(ChannelConfigKeys.READY_DELAY_MS, "2000");
        stub(ChannelConfigKeys.WEEKENDS_ONLY, "true");

        ChannelSettings settings = configService.settings(CHANNEL_ID);

        assertThat(settings.defaultRole()).contains("role-1");
        assertThat(settings.reminders()).isEqualTo(new ChannelSettings.Reminders(false, 12, "08:00"));
        assertThat(settings.ready()).isEqualTo(new ChannelSettings.Ready(false, 2_000L));
        assertThat(settings.weekendsOnly()).isTrue();
        assertThat(configService.settings("another-channel").reminders().enabled()).isTrue();
    }

    /** Hand-edited or corrupted values must not take a sweep down; they read as "not configured". */
    @Test
    void settings_whenStoredValuesAreGarbage_fallsBackToDefaults() {
        stub(ChannelConfigKeys.REMINDERS_INTERVAL_HOURS, "not-a-number");
        stub(ChannelConfigKeys.REMINDERS_START_TIME, "   ");
        stub(ChannelConfigKeys.READY_DELAY_MS, "soon");

        ChannelSettings settings = configService.settings(CHANNEL_ID);

        assertThat(settings.reminders().intervalHours()).isEqualTo(24);
        assertThat(settings.reminders().startTime()).isNull();
        assertThat(settings.ready().delayMs()).isEqualTo(300_000L);
    }

    @Test
    void settings_whenStoredNumbersAreOutOfRange_clampsThem() {
        stub(ChannelConfigKeys.REMINDERS_INTERVAL_HOURS, "0");
        stub(ChannelConfigKeys.READY_DELAY_MS, "10");
        assertThat(configService.settings(CHANNEL_ID).reminders().intervalHours()).isEqualTo(1);
        assertThat(configService.settings(CHANNEL_ID).ready().delayMs()).isEqualTo(1_000L);

        stub(ChannelConfigKeys.REMINDERS_INTERVAL_HOURS, "99999999999");
        assertThat(configService.settings(CHANNEL_ID).reminders().intervalHours()).isEqualTo(Integer.MAX_VALUE);
    }

    @Test
    void setReminders_whenStartTimeInvalid_changesNothingAtAll() {
        String error = configService.setReminders(CHANNEL_ID, false, 6L, "08:30", true);

        assertThat(error).isEqualTo("Invalid start_time. Use HH:mm with minutes at 00, or clear.");
        verify(pollStore, never()).setChannelConfig(any(), any(), any());
        verify(pollStore, never()).clearChannelConfig(any(), any());
    }

    @Test
    void setReady_whenDelayInvalid_changesNothingAtAll() {
        String error = configService.setReady(CHANNEL_ID, false, "soon", true);

        assertThat(error).isEqualTo("Invalid delay. Use number (minutes) or units like 30s, 5m, 1h, 1d.");
        verify(pollStore, never()).setChannelConfig(any(), any(), any());
    }

    @Test
    void setReady_whenOnlyDelayGiven_leavesTheEnabledFlagAlone() {
        String error = configService.setReady(CHANNEL_ID, null, "5m", true);

        assertThat(error).isNull();
        verify(pollStore).setChannelConfig(CHANNEL_ID, ChannelConfigKeys.READY_DELAY_MS, "300000");
        verify(pollStore, never()).setChannelConfig(eq(CHANNEL_ID), eq(ChannelConfigKeys.READY_ENABLED), anyString());
    }

    private void stub(String key, String value) {
        when(pollStore.getChannelConfig(CHANNEL_ID, key)).thenReturn(Optional.of(value));
    }
}
