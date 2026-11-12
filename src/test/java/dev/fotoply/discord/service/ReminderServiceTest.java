package dev.fotoply.discord.service;

import java.util.List;
import java.util.ArrayList;
import java.time.ZoneOffset;
import java.time.DayOfWeek;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class ReminderServiceTest {

    private static final ChannelSettings.Reminders DAILY = new ChannelSettings.Reminders(true, 24, null);
    private static final ChannelSettings.Reminders DISABLED = new ChannelSettings.Reminders(false, 24, null);

    @Test
    void reminderDue_isDue_whenNoAnchor_usesIntervalThrottle() {
        Instant now = Instant.parse("2026-04-17T12:00:00Z");

        assertThat(ReminderService.isDue(24, null, null, now)).isTrue();
        assertThat(ReminderService.isDue(24, null, now.minusSeconds(23 * 3600).toEpochMilli(), now)).isFalse();
        assertThat(ReminderService.isDue(24, null, now.minusSeconds(24 * 3600).toEpochMilli(), now)).isTrue();
    }

    @Test
    void reminderDue_isDue_whenAnchorConfigured_isDueOncePerSlot() {
        Instant insideSlot = Instant.parse("2026-04-17T06:30:00Z");
        Long slot = ReminderService.currentSlot(6, "06:00", insideSlot);
        assertThat(slot).isEqualTo(Instant.parse("2026-04-17T06:00:00Z").toEpochMilli());

        assertThat(ReminderService.isDue(6, "06:00", null, insideSlot)).isTrue();
        // Reminded at the very start of this slot, or later in it: the slot is used up.
        assertThat(ReminderService.isDue(6, "06:00", slot, insideSlot)).isFalse();
        assertThat(ReminderService.isDue(6, "06:00", slot + 60_000L, insideSlot)).isFalse();

        Instant nextSlot = Instant.parse("2026-04-17T12:05:00Z");
        assertThat(ReminderService.isDue(6, "06:00", slot + 60_000L, nextSlot)).isTrue();
    }

    /** A reminder forced by hand shortly before a slot opens must not swallow that slot. */
    @Test
    void reminderDue_isDue_whenLastRemindedJustBeforeTheSlotOpened_isStillDueInTheSlot() {
        Instant insideSlot = Instant.parse("2026-04-17T06:30:00Z");
        long justBeforeSlot = Instant.parse("2026-04-17T05:59:59Z").toEpochMilli();

        assertThat(ReminderService.isDue(6, "06:00", justBeforeSlot, insideSlot)).isTrue();
    }

    @Test
    void reminderDue_currentSlot_whenOutsideHourWindow_returnsNullAndNotDue() {
        Instant outsideWindow = Instant.parse("2026-04-17T07:15:00Z");
        assertThat(ReminderService.currentSlot(6, "00:00", outsideWindow)).isNull();
        assertThat(ReminderService.isDue(6, "00:00", null, outsideWindow)).isFalse();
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

        assertThat(ReminderService.currentSlot(6, "06:00", anchor)).isEqualTo(anchor.toEpochMilli());
    }

    @Test
    void reminderDue_currentSlot_whenNowPrecedesTheAnchorTime_walksBackToThePreviousSlot() {
        Instant beforeAnchor = Instant.parse("2026-04-17T00:30:00Z");
        Instant expectedAnchor = Instant.parse("2026-04-17T00:00:00Z");

        assertThat(ReminderService.currentSlot(6, "18:00", beforeAnchor)).isEqualTo(expectedAnchor.toEpochMilli());
    }

    @Test
    void reminderDue_currentSlot_whenStartTimeUnparseable_returnsNullInsteadOfThrowing() {
        assertThat(ReminderService.currentSlot(6, "not-a-time", Instant.parse("2026-04-17T06:30:00Z"))).isNull();
    }

    @Test
    void reminderDecision_shouldSendReminder_whenForceEnabled_bypassesDisabledCooldownAndDueChecks() {
        Instant now = Instant.parse("2026-04-17T12:00:00Z");
        long longAgo = now.minus(Duration.ofDays(30)).toEpochMilli();

        assertThat(ReminderService.shouldSendReminder(false, DISABLED, longAgo, null, now)).isFalse();
        // Forced: reminders are off, the poll is brand new and it was reminded this very instant.
        assertThat(ReminderService.shouldSendReminder(true, DISABLED, now.toEpochMilli(), now.toEpochMilli(), now)).isTrue();
    }

    @Test
    void reminderDecision_shouldSendReminder_whenEnabledAndNotForced_defersToTheDueCheck() {
        Instant now = Instant.parse("2026-04-17T12:00:00Z");
        long longAgo = now.minus(Duration.ofDays(30)).toEpochMilli();

        assertThat(ReminderService.shouldSendReminder(false, DAILY, longAgo, now.minusSeconds(23 * 3600).toEpochMilli(), now))
                .isFalse();
        assertThat(ReminderService.shouldSendReminder(false, DAILY, longAgo, now.minusSeconds(24 * 3600).toEpochMilli(), now))
                .isTrue();
    }

    /** Nobody should be nagged about a poll they have barely had the chance to see. */
    @Test
    void reminderDecision_shouldSendReminder_whenPollIsYoungerThanTheCooldown_waits() {
        Instant now = Instant.parse("2026-04-17T12:00:00Z");
        long cooldownMs = ReminderService.NEW_POLL_COOLDOWN.toMillis();
        assertThat(cooldownMs).isEqualTo(Duration.ofMinutes(5).toMillis());

        assertThat(ReminderService.shouldSendReminder(false, DAILY, now.toEpochMilli(), null, now)).isFalse();
        assertThat(ReminderService.shouldSendReminder(false, DAILY, now.toEpochMilli() - cooldownMs + 1, null, now)).isFalse();
        assertThat(ReminderService.shouldSendReminder(false, DAILY, now.toEpochMilli() - cooldownMs, null, now)).isTrue();
    }

    /**
     * The reminder time is stamped while the sweep is under way, so the next day's sweep can reach the
     * same poll a few hundred milliseconds sooner. That must still count as due, or the reminder slips
     * an hour.
     */
    @Test
    void reminderDue_isDue_whenNextSweepReachesThePollSlightlyEarlier_stillCountsAsDue() {
        Instant sweepStart = Instant.parse("2026-01-01T12:00:00Z");
        long lastReminded = sweepStart.plusMillis(3_000).toEpochMilli();
        Instant now = sweepStart.plus(Duration.ofHours(24)).plusMillis(500);

        assertThat(ReminderService.isDue(24, null, lastReminded, now)).isTrue();
    }

    /** The tolerance absorbs sweep jitter only; a full sweep early is still too early. */
    @Test
    void reminderDue_isDue_whenAWholeSweepEarly_isNotDue() {
        Instant now = Instant.parse("2026-01-02T11:00:00Z");
        long lastReminded = Instant.parse("2026-01-01T12:00:00Z").toEpochMilli();

        assertThat(ReminderService.isDue(24, null, lastReminded, now)).isFalse();
        assertThat(ReminderService.isDue(24, null, lastReminded, now.plusMillis(ReminderService.SWEEP_TOLERANCE_MS))).isTrue();
    }

    @Test
    void reminderDue_isDue_whenIntervalLongerThanADayWithAnchor_waitsTheWholeInterval() {
        Instant day1 = Instant.parse("2026-01-01T09:00:00Z");
        // Slots follow a fixed 48h cadence, so one of any two consecutive days is a slot day.
        Instant firstSlotDay = ReminderService.currentSlot(48, "09:00", day1) != null ? day1 : day1.plus(Duration.ofHours(24));
        Long slot = ReminderService.currentSlot(48, "09:00", firstSlotDay);
        assertThat(slot).isNotNull();

        assertThat(ReminderService.isDue(48, "09:00", slot, firstSlotDay.plus(Duration.ofHours(24)))).isFalse();
        assertThat(ReminderService.currentSlot(48, "09:00", firstSlotDay.plus(Duration.ofHours(24)))).isNull();
        assertThat(ReminderService.isDue(48, "09:00", slot, firstSlotDay.plus(Duration.ofHours(48)))).isTrue();
    }

    /** An interval that does not divide 24 keeps an even cadence across midnight. */
    @Test
    void reminderDue_currentSlot_whenIntervalDoesNotDivideADay_keepsAnEvenCadenceAcrossMidnight() {
        Instant start = Instant.parse("2026-01-01T09:00:00Z");
        long previous = -1;
        int slotsSeen = 0;
        for (int hour = 0; hour < 72; hour++) {
            Long slot = ReminderService.currentSlot(5, "09:00", start.plus(Duration.ofHours(hour)));
            if (slot == null) {
                continue;
            }
            if (previous >= 0) {
                assertThat(slot - previous).isEqualTo(Duration.ofHours(5).toMillis());
            }
            previous = slot;
            slotsSeen++;
        }
        assertThat(slotsSeen).isGreaterThan(10);
    }

    /**
     * An admin who sets a weekly interval with a start time expects the first reminder at the next
     * start time, whatever day that is, and weekly from then on.
     */
    @Test
    @Disabled("Known issue: slots are anchored to 1970-01-01, so a 168h interval can only ever remind on Thursdays")
    void reminderDue_isDue_whenIntervalIsAWeek_firstFiresAtTheNextStartTimeWhateverTheWeekday() {
        Instant mondayAtStartTime = Instant.parse("2026-11-16T18:00:00Z");

        List<DayOfWeek> daysTheFirstReminderCanFireOn = new ArrayList<>();
        for (int day = 0; day < 7; day++) {
            Instant atStartTime = mondayAtStartTime.plus(Duration.ofDays(day));
            if (ReminderService.isDue(168, "18:00", null, atStartTime)) {
                daysTheFirstReminderCanFireOn.add(atStartTime.atZone(ZoneOffset.UTC).getDayOfWeek());
            }
        }

        assertThat(daysTheFirstReminderCanFireOn).containsExactly(DayOfWeek.values());
    }
}
