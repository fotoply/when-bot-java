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

    /**
     * A slot stays live for exactly one hour after its anchor, so a sweep landing on the hour mark is
     * already outside the window it would otherwise have matched.
     */
    @Test
    void reminderDue_currentSlot_whenExactlyOneHourPastAnchor_hasLeftTheWindow() {
        assertThat(ReminderService.currentSlot(6, "06:00", Instant.parse("2026-04-17T06:59:59Z"))).isNotNull();
        assertThat(ReminderService.currentSlot(6, "06:00", Instant.parse("2026-04-17T07:00:00Z"))).isNull();
    }

    @Test
    void reminderDue_currentSlot_whenAtTheAnchorInstant_returnsThatSlot() {
        Instant anchor = Instant.parse("2026-04-17T06:00:00Z");

        assertThat(ReminderService.currentSlot(6, "06:00", anchor)).isEqualTo(Long.toString(anchor.toEpochMilli()));
    }

    @Test
    void reminderDue_currentSlot_whenNowPrecedesTheAnchorTime_walksBackToThePreviousSlot() {
        Instant beforeAnchor = Instant.parse("2026-04-17T00:30:00Z");
        Instant expectedAnchor = Instant.parse("2026-04-17T00:00:00Z");

        assertThat(ReminderService.currentSlot(6, "18:00", beforeAnchor))
                .isEqualTo(Long.toString(expectedAnchor.toEpochMilli()));
    }

    @Test
    void reminderDue_currentSlot_whenStartTimeUnparseable_returnsNullInsteadOfThrowing() {
        assertThat(ReminderService.currentSlot(6, "not-a-time", Instant.parse("2026-04-17T06:30:00Z"))).isNull();
    }

    @Test
    void reminderDecision_shouldSendReminder_whenForceEnabled_bypassesDisabledAndDueChecks() {
        Instant now = Instant.parse("2026-04-17T12:00:00Z");

        assertThat(ReminderService.shouldSendReminder(false, false, 24, null, null, null, now)).isFalse();
        assertThat(ReminderService.shouldSendReminder(true, false, 24, null, now.toEpochMilli(), null, now)).isTrue();
    }

    @Test
    void reminderDecision_shouldSendReminder_whenEnabledAndNotForced_defersToTheDueCheck() {
        Instant now = Instant.parse("2026-04-17T12:00:00Z");

        assertThat(ReminderService.shouldSendReminder(false, true, 24, null, now.minusSeconds(23 * 3600).toEpochMilli(), null, now))
                .isFalse();
        assertThat(ReminderService.shouldSendReminder(false, true, 24, null, now.minusSeconds(24 * 3600).toEpochMilli(), null, now))
                .isTrue();
    }

}



