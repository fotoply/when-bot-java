package dev.fotoply.discord.service;

import org.junit.jupiter.api.Test;

import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReminderSchedulerTest {

    @Test
    void schedulerStart_whenInitialized_schedulesHourlySweepAndExecutesRunnable() throws Exception {
        ReminderService reminderService = mock(ReminderService.class);
        ScheduledExecutorService fakeScheduler = mock(ScheduledExecutorService.class);
        when(reminderService.sendReminders(false, null)).thenReturn(reactor.core.publisher.Mono.just(2));
        when(fakeScheduler.scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), eq(TimeUnit.MILLISECONDS)))
                .thenAnswer(invocation -> {
                    Runnable task = invocation.getArgument(0);
                    task.run();
                    return mock(ScheduledFuture.class);
                });

        ReminderScheduler scheduler = new ReminderScheduler(reminderService, expiryClosingNothing(), Clock.systemUTC());
        setField(scheduler, "scheduler", fakeScheduler);

        scheduler.start();

        verify(fakeScheduler).scheduleAtFixedRate(any(Runnable.class), anyLong(), eq(3_600_000L), eq(TimeUnit.MILLISECONDS));
        verify(reminderService).sendReminders(false, null);
    }

    @Test
    void schedulerStart_whenClockIsPartWayThroughTheHour_delaysUntilTheNextTopOfTheHour() throws Exception {
        ScheduledExecutorService fakeScheduler = mock(ScheduledExecutorService.class);
        Clock twentyPastTen = Clock.fixed(Instant.parse("2026-04-20T10:20:00Z"), ZoneOffset.UTC);
        ReminderScheduler scheduler = new ReminderScheduler(mock(ReminderService.class), expiryClosingNothing(), twentyPastTen);
        setField(scheduler, "scheduler", fakeScheduler);

        scheduler.start();

        verify(fakeScheduler).scheduleAtFixedRate(any(Runnable.class), eq(40 * 60_000L), eq(3_600_000L), eq(TimeUnit.MILLISECONDS));
    }

    @Test
    void schedulerStart_whenClockIsExactlyOnTheHour_delaysAFullHour() throws Exception {
        ScheduledExecutorService fakeScheduler = mock(ScheduledExecutorService.class);
        Clock tenSharp = Clock.fixed(Instant.parse("2026-04-20T10:00:00Z"), ZoneOffset.UTC);
        ReminderScheduler scheduler = new ReminderScheduler(mock(ReminderService.class), expiryClosingNothing(), tenSharp);
        setField(scheduler, "scheduler", fakeScheduler);

        scheduler.start();

        verify(fakeScheduler).scheduleAtFixedRate(any(Runnable.class), eq(3_600_000L), eq(3_600_000L), eq(TimeUnit.MILLISECONDS));
    }

    @Test
    void schedulerStart_whenReminderSweepFails_swallowsErrorAndKeepsScheduling() throws Exception {
        ReminderService reminderService = mock(ReminderService.class);
        ScheduledExecutorService fakeScheduler = mock(ScheduledExecutorService.class);
        when(reminderService.sendReminders(false, null)).thenReturn(reactor.core.publisher.Mono.error(new RuntimeException("boom")));
        when(fakeScheduler.scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), eq(TimeUnit.MILLISECONDS)))
                .thenAnswer(invocation -> {
                    Runnable task = invocation.getArgument(0);
                    task.run();
                    return mock(ScheduledFuture.class);
                });

        ReminderScheduler scheduler = new ReminderScheduler(reminderService, expiryClosingNothing(), Clock.systemUTC());
        setField(scheduler, "scheduler", fakeScheduler);

        scheduler.start();

        verify(reminderService).sendReminders(false, null);
        verify(fakeScheduler).scheduleAtFixedRate(any(Runnable.class), anyLong(), eq(3_600_000L), eq(TimeUnit.MILLISECONDS));
    }

    @Test
    void runSweep_whenSendRemindersThrowsSynchronously_doesNotEscapeAndCancelTheSchedule() {
        ReminderService reminderService = mock(ReminderService.class);
        when(reminderService.sendReminders(false, null)).thenThrow(new IllegalStateException("store unavailable"));

        ReminderScheduler scheduler = new ReminderScheduler(reminderService, expiryClosingNothing(), Clock.systemUTC());

        assertThatCode(scheduler::runSweep).doesNotThrowAnyException();
        verify(reminderService).sendReminders(false, null);
    }

    @Test
    void runSweep_closesExpiredPollsBeforeSendingReminders() {
        ReminderService reminderService = mock(ReminderService.class);
        PollExpiryService expiryService = mock(PollExpiryService.class);
        List<String> order = new ArrayList<>();
        when(expiryService.closeExpiredPolls()).thenReturn(Mono.fromSupplier(() -> {
            order.add("expire");
            return 1;
        }));
        when(reminderService.sendReminders(false, null)).thenReturn(Mono.fromSupplier(() -> {
            order.add("remind");
            return 0;
        }));

        new ReminderScheduler(reminderService, expiryService, Clock.systemUTC()).runSweep();

        assertThat(order).containsExactly("expire", "remind");
    }

    @Test
    void runSweep_whenClosingExpiredPollsFails_stillSendsReminders() {
        ReminderService reminderService = mock(ReminderService.class);
        PollExpiryService expiryService = mock(PollExpiryService.class);
        when(expiryService.closeExpiredPolls()).thenReturn(Mono.error(new IllegalStateException("store unavailable")));
        when(reminderService.sendReminders(false, null)).thenReturn(Mono.just(0));

        new ReminderScheduler(reminderService, expiryService, Clock.systemUTC()).runSweep();

        verify(reminderService).sendReminders(false, null);
    }

    @Test
    void runSweep_whenClosingExpiredPollsThrowsSynchronously_doesNotEscapeAndCancelTheSchedule() {
        ReminderService reminderService = mock(ReminderService.class);
        PollExpiryService expiryService = mock(PollExpiryService.class);
        when(expiryService.closeExpiredPolls()).thenThrow(new IllegalStateException("store unavailable"));

        ReminderScheduler scheduler = new ReminderScheduler(reminderService, expiryService, Clock.systemUTC());

        assertThatCode(scheduler::runSweep).doesNotThrowAnyException();
    }

    @Test
    void schedulerStop_whenInvoked_shutsDownExecutor() throws Exception {
        ReminderService reminderService = mock(ReminderService.class);
        ScheduledExecutorService fakeScheduler = mock(ScheduledExecutorService.class);
        when(fakeScheduler.shutdownNow()).thenReturn(Collections.emptyList());

        ReminderScheduler scheduler = new ReminderScheduler(reminderService, expiryClosingNothing(), Clock.systemUTC());
        setField(scheduler, "scheduler", fakeScheduler);

        scheduler.stop();

        verify(fakeScheduler).shutdownNow();
    }

    private static PollExpiryService expiryClosingNothing() {
        PollExpiryService expiryService = mock(PollExpiryService.class);
        when(expiryService.closeExpiredPolls()).thenReturn(Mono.just(0));
        return expiryService;
    }

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
        assertThat(field.get(target)).isSameAs(value);
    }
}


