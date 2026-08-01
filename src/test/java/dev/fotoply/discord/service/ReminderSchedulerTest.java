package dev.fotoply.discord.service;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Collections;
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

        ReminderScheduler scheduler = new ReminderScheduler(reminderService);
        setField(scheduler, "scheduler", fakeScheduler);

        scheduler.start();

        verify(fakeScheduler).scheduleAtFixedRate(any(Runnable.class), anyLong(), eq(3_600_000L), eq(TimeUnit.MILLISECONDS));
        verify(reminderService).sendReminders(false, null);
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

        ReminderScheduler scheduler = new ReminderScheduler(reminderService);
        setField(scheduler, "scheduler", fakeScheduler);

        scheduler.start();

        verify(reminderService).sendReminders(false, null);
        verify(fakeScheduler).scheduleAtFixedRate(any(Runnable.class), anyLong(), eq(3_600_000L), eq(TimeUnit.MILLISECONDS));
    }

    @Test
    void runSweep_whenSendRemindersThrowsSynchronously_doesNotEscapeAndCancelTheSchedule() {
        ReminderService reminderService = mock(ReminderService.class);
        when(reminderService.sendReminders(false, null)).thenThrow(new IllegalStateException("store unavailable"));

        ReminderScheduler scheduler = new ReminderScheduler(reminderService);

        assertThatCode(scheduler::runSweep).doesNotThrowAnyException();
        verify(reminderService).sendReminders(false, null);
    }

    @Test
    void schedulerStop_whenInvoked_shutsDownExecutor() throws Exception {
        ReminderService reminderService = mock(ReminderService.class);
        ScheduledExecutorService fakeScheduler = mock(ScheduledExecutorService.class);
        when(fakeScheduler.shutdownNow()).thenReturn(Collections.emptyList());

        ReminderScheduler scheduler = new ReminderScheduler(reminderService);
        setField(scheduler, "scheduler", fakeScheduler);

        scheduler.stop();

        verify(fakeScheduler).shutdownNow();
    }

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
        assertThat(field.get(target)).isSameAs(value);
    }
}


