package dev.fotoply.discord.service;

import org.junit.jupiter.api.Test;

import java.time.Duration;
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

    /**
     * lastSent is stamped after the poll's REST work, so the next day's sweep can reach the same poll a
     * few hundred milliseconds sooner. That must still count as due, or the reminder slips an hour.
     */
    @Test
    void reminderDue_isDue_whenNextSweepReachesThePollSlightlyEarlier_stillCountsAsDue() {
        Instant sweepStart = Instant.parse("2026-01-01T12:00:00Z");
        long lastSent = sweepStart.plusMillis(3_000).toEpochMilli();
        Instant now = sweepStart.plus(Duration.ofHours(24)).plusMillis(500);

        assertThat(ReminderService.isDue(24, null, lastSent, null, now)).isTrue();
    }

    /** The tolerance absorbs sweep jitter only; a full sweep early is still too early. */
    @Test
    void reminderDue_isDue_whenAWholeSweepEarly_isNotDue() {
        Instant now = Instant.parse("2026-01-02T11:00:00Z");
        long lastSent = Instant.parse("2026-01-01T12:00:00Z").toEpochMilli();

        assertThat(ReminderService.isDue(24, null, lastSent, null, now)).isFalse();
        assertThat(ReminderService.isDue(24, null, lastSent, null, now.plusMillis(ReminderService.SWEEP_TOLERANCE_MS))).isTrue();
    }

    @Test
    void reminderDue_isDue_whenIntervalLongerThanADayWithAnchor_waitsTheWholeInterval() {
        Instant day1 = Instant.parse("2026-01-01T09:00:00Z");
        String day1Slot = ReminderService.currentSlot(48, "09:00", day1);
        // Slots follow a fixed 48h cadence, so one of any two consecutive days is a slot day.
        Instant firstSlotDay = day1Slot != null ? day1 : day1.plus(Duration.ofHours(24));
        String slot = ReminderService.currentSlot(48, "09:00", firstSlotDay);
        assertThat(slot).isNotNull();

        assertThat(ReminderService.isDue(48, "09:00", null, slot, firstSlotDay.plus(Duration.ofHours(24)))).isFalse();
        assertThat(ReminderService.currentSlot(48, "09:00", firstSlotDay.plus(Duration.ofHours(24)))).isNull();
        assertThat(ReminderService.isDue(48, "09:00", null, slot, firstSlotDay.plus(Duration.ofHours(48)))).isTrue();
    }

    /** An interval that does not divide 24 keeps an even cadence across midnight. */
    @Test
    void reminderDue_currentSlot_whenIntervalDoesNotDivideADay_keepsAnEvenCadenceAcrossMidnight() {
        Instant start = Instant.parse("2026-01-01T09:00:00Z");
        long previous = -1;
        int slotsSeen = 0;
        for (int hour = 0; hour < 72; hour++) {
            String slot = ReminderService.currentSlot(5, "09:00", start.plus(Duration.ofHours(hour)));
            if (slot == null) {
                continue;
            }
            long current = Long.parseLong(slot);
            if (previous >= 0) {
                assertThat(current - previous).isEqualTo(Duration.ofHours(5).toMillis());
            }
            previous = current;
            slotsSeen++;
        }
        assertThat(slotsSeen).isGreaterThan(10);
    }
}
