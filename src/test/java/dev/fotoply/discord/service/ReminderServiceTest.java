package dev.fotoply.discord.service;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class ReminderServiceTest {

    @Test
    void reminderDue_isDue_whenNoAnchor_usesIntervalThrottle() {
        Instant now = Instant.parse("2026-04-17T12:00:00Z");

        assertThat(ReminderService.isDue(24, null, null, null, now)).isTrue();
        assertThat(ReminderService.isDue(24, null, now.minusSeconds(23 * 3600).toEpochMilli(), null, now)).isFalse();
        assertThat(ReminderService.isDue(24, null, now.minusSeconds(24 * 3600).toEpochMilli(), null, now)).isTrue();
    }

    @Test
    void reminderDue_isDue_whenAnchorConfigured_requiresCurrentSlotAndChangesAcrossSlots() {
        Instant insideSlot = Instant.parse("2026-04-17T06:30:00Z");
        String slot = ReminderService.currentSlot(6, "06:00", insideSlot);
        assertThat(slot).isNotNull();

        assertThat(ReminderService.isDue(6, "06:00", null, null, insideSlot)).isTrue();
        assertThat(ReminderService.isDue(6, "06:00", null, slot, insideSlot)).isFalse();

        Instant nextSlot = Instant.parse("2026-04-17T12:05:00Z");
        assertThat(ReminderService.isDue(6, "06:00", null, slot, nextSlot)).isTrue();
    }

    @Test
    void reminderDue_currentSlot_whenOutsideHourWindow_returnsNullAndNotDue() {
        Instant outsideWindow = Instant.parse("2026-04-17T07:15:00Z");
        assertThat(ReminderService.currentSlot(6, "00:00", outsideWindow)).isNull();
        assertThat(ReminderService.isDue(6, "00:00", null, null, outsideWindow)).isFalse();
    }

    @Test
    void reminderDecision_shouldSendReminder_whenForceEnabled_bypassesDisabledAndDueChecks() {
        Instant now = Instant.parse("2026-04-17T12:00:00Z");

        assertThat(ReminderService.shouldSendReminder(false, false, 24, null, null, null, now)).isFalse();
        assertThat(ReminderService.shouldSendReminder(true, false, 24, null, now.toEpochMilli(), null, now)).isTrue();
    }

}



