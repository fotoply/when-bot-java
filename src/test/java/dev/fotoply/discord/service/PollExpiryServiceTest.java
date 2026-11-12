package dev.fotoply.discord.service;

import dev.fotoply.discord.store.Poll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static dev.fotoply.discord.TestDates.dates;

/**
 * The corners of poll expiry the end-to-end flow cannot reach: a poll that someone else closes at
 * the same moment, and a store or a Discord call that fails halfway through a sweep.
 */
class PollExpiryServiceTest {

    private static final LocalDate TODAY = LocalDate.parse("2026-04-20");
    private static final Instant NOON_TODAY = TODAY.atTime(12, 0).toInstant(ZoneOffset.UTC);

    private PollService pollService;
    private PollUpdateBatchService pollUpdateBatchService;
    private ReminderService reminderService;
    private PollExpiryService service;

    @BeforeEach
    void setUp() {
        pollService = mock(PollService.class);
        pollUpdateBatchService = mock(PollUpdateBatchService.class);
        reminderService = mock(ReminderService.class);
        when(reminderService.deleteTrackedReminder(any(Poll.class))).thenReturn(Mono.empty());
        when(pollUpdateBatchService.flushNow(anyString())).thenReturn(Mono.empty());
        service = new PollExpiryService(pollService, pollUpdateBatchService, reminderService, Clock.fixed(NOON_TODAY, ZoneOffset.UTC)) {
            @Override
            protected Duration perPollTimeout() {
                return Duration.ofMillis(200);
            }
        };
    }

    @Test
    void closeExpiredPolls_closesOnlyPollsWhoseLastDateHasPassed() throws Exception {
        Poll expired = poll("expired", "2026-04-18", "2026-04-19");
        Poll endsToday = poll("ends-today", "2026-04-19", "2026-04-20");
        Poll upcoming = poll("upcoming", "2026-04-25");
        when(pollService.listOpenPolls()).thenReturn(List.of(expired, endsToday, upcoming));
        when(pollService.closePollIfOpen("expired")).thenReturn(true);

        assertThat(service.closeExpiredPolls().block()).isEqualTo(1);

        // Closed first, so the redraw that follows shows the poll as closed.
        var order = inOrder(pollService, reminderService, pollUpdateBatchService);
        order.verify(pollService).closePollIfOpen("expired");
        order.verify(reminderService).deleteTrackedReminder(expired);
        order.verify(pollUpdateBatchService).flushNow("expired");
        verify(pollService, never()).closePollIfOpen("ends-today");
        verify(pollService, never()).closePollIfOpen("upcoming");
    }

    @Test
    void closeExpiredPolls_whenNothingIsOpen_closesNothing() {
        when(pollService.listOpenPolls()).thenReturn(List.of());

        assertThat(service.closeExpiredPolls().block()).isZero();
    }

    /** Someone pressed "Close poll" between the listing and the sweep reaching the poll. */
    @Test
    void closeExpiredPolls_whenPollWasClosedInTheMeantime_leavesItAlone() throws Exception {
        Poll expired = poll("raced", "2026-04-18");
        when(pollService.listOpenPolls()).thenReturn(List.of(expired));
        when(pollService.closePollIfOpen("raced")).thenReturn(false);

        assertThat(service.closeExpiredPolls().block()).isZero();

        verify(reminderService, never()).deleteTrackedReminder(any(Poll.class));
        verify(pollUpdateBatchService, never()).flushNow(anyString());
    }

    @Test
    void closeExpiredPolls_whenOnePollFails_carriesOnWithTheNext() throws Exception {
        Poll broken = poll("broken", "2026-04-18");
        Poll fine = poll("fine", "2026-04-18");
        when(pollService.listOpenPolls()).thenReturn(List.of(broken, fine));
        when(pollService.closePollIfOpen("broken")).thenThrow(new IllegalStateException("database is locked"));
        when(pollService.closePollIfOpen("fine")).thenReturn(true);

        assertThat(service.closeExpiredPolls().block()).isEqualTo(1);

        verify(pollUpdateBatchService).flushNow("fine");
    }

    /** One channel that never answers must not hold up every poll behind it, nor the reminders after. */
    @Test
    void closeExpiredPolls_whenRedrawingOnePollNeverCompletes_timesOutAndCarriesOn() throws Exception {
        Poll stuck = poll("stuck", "2026-04-18");
        Poll fine = poll("fine", "2026-04-18");
        when(pollService.listOpenPolls()).thenReturn(List.of(stuck, fine));
        when(pollService.closePollIfOpen(anyString())).thenReturn(true);
        when(pollUpdateBatchService.flushNow("stuck")).thenReturn(Mono.never());

        assertThat(service.closeExpiredPolls().block(Duration.ofSeconds(5))).isEqualTo(1);

        verify(pollUpdateBatchService).flushNow("fine");
    }

    /** Every subscription looks at the polls as they are then, not as they were when it was built. */
    @Test
    void closeExpiredPolls_whenSubscribedAgain_listsOpenPollsAgain() throws Exception {
        Poll expired = poll("later", "2026-04-18");
        when(pollService.listOpenPolls()).thenReturn(List.of()).thenReturn(List.of(expired));
        when(pollService.closePollIfOpen("later")).thenReturn(true);
        Mono<Integer> sweep = service.closeExpiredPolls();

        assertThat(sweep.block()).isZero();
        assertThat(sweep.block()).isEqualTo(1);
    }

    private static Poll poll(String id, String... isoDates) {
        return new Poll(id, "channel-1", "creator", dates(isoDates), null, 0L);
    }
}
