package dev.fotoply.discord.service;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.never;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.PollStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static dev.fotoply.discord.TestDates.dates;
import static dev.fotoply.discord.TestDates.date;

/** Delegation and defaults in {@link PollService}. */
class PollServiceTest {

    private PollStore pollStore;
    private ConfigService configService;
    private ReadyNotificationService readyNotificationService;
    private PollService service;

    @BeforeEach
    void setUp() {
        pollStore = mock(PollStore.class);
        configService = mock(ConfigService.class);
        readyNotificationService = mock(ReadyNotificationService.class);
        service = new PollService(pollStore, configService, readyNotificationService, Clock.systemUTC());
    }

    @Test
    void formatDateLabel_whenIsoDate_returnsWeekdayPrefixedLabel() {
        assertThat(service.formatDateLabel(date("2026-04-19"))).isEqualTo("Sun 2026-04-19");
    }

    // ---------------------------------------------------------------- delegation

    @Test
    void toggleAllVotes_whenStoreAccepts_propagatesStoreResult() throws Exception {
        when(pollStore.toggleAll("poll-1", "user-1")).thenReturn(true);
        when(pollStore.toggleAll("poll-closed", "user-1")).thenReturn(false);

        assertThat(service.toggleAllVotes("poll-1", "user-1")).isTrue();
        assertThat(service.toggleAllVotes("poll-closed", "user-1")).isFalse();
    }

    @Test
    void cancelReadyNotification_whenCalled_cancelsPendingNotificationForPoll() {
        service.cancelReadyNotification("poll-1");

        verify(readyNotificationService).cancelPending("poll-1");
    }

    @Test
    void recordPollActivity_whenCalled_subscribesToActivityNotification() {
        when(readyNotificationService.onPollActivity("poll-1")).thenReturn(Mono.empty());

        service.recordPollActivity("poll-1");

        verify(readyNotificationService).onPollActivity("poll-1");
    }

    @Test
    void resolveWeekendsOnly_whenRequestedExplicitly_ignoresTheChannelDefault() {
        when(configService.isWeekendsOnlyDefault("c")).thenReturn(true);

        assertThat(service.resolveWeekendsOnly("c", false)).isFalse();
        assertThat(service.resolveWeekendsOnly("c", true)).isTrue();
    }

    @Test
    void resolveWeekendsOnly_whenNotRequested_usesTheChannelDefault() {
        when(configService.isWeekendsOnlyDefault("on")).thenReturn(true);
        when(configService.isWeekendsOnlyDefault("off")).thenReturn(false);

        assertThat(service.resolveWeekendsOnly("on", null)).isTrue();
        assertThat(service.resolveWeekendsOnly("off", null)).isFalse();
    }

    // ---------------------------------------------------------------- guilds

    @Test
    void listOpenPollsInGuild_returnsOnlyThatGuildsPolls() {
        Poll ours = new Poll("ours", "c1", "creator", dates("2026-04-19"), null, 0L);
        ours.setGuildId("guild-1");
        Poll theirs = new Poll("theirs", "c2", "creator", dates("2026-04-19"), null, 0L);
        theirs.setGuildId("guild-2");
        Poll guildless = new Poll("guildless", "c3", "creator", dates("2026-04-19"), null, 0L);
        when(pollStore.openPolls()).thenReturn(List.of(ours, theirs, guildless));

        assertThat(service.listOpenPollsInGuild("guild-1")).containsExactly(ours);
    }

    /** Outside a guild there is no guild to list for; in particular, guildless polls do not all match. */
    @Test
    void listOpenPollsInGuild_whenNoGuild_listsNothing() {
        assertThat(service.listOpenPollsInGuild(null)).isEmpty();
        verify(pollStore, never()).openPolls();
    }

    @Test
    void createPollForDateRange_passesTheGuildOnToTheStore() throws Exception {
        service.createPollForDateRange("c1", "guild-1", "creator", dates("2026-04-19"), Set.of("r1"));

        verify(pollStore).createPoll("c1", "guild-1", "creator", dates("2026-04-19"), Set.of("r1"));
    }

    @Test
    void setPollGuild_recordsTheGuildInTheStore() throws Exception {
        service.setPollGuild("poll-1", "guild-1");

        verify(pollStore).setGuildId("poll-1", "guild-1");
    }

    /** The ready check runs detached from whoever triggered it, so its failures must end there too. */
    @Test
    void recordPollActivity_whenReadyEvaluationFails_swallowsTheError() {
        when(readyNotificationService.onPollActivity("poll-1")).thenReturn(Mono.error(new RuntimeException("member lookup failed")));

        assertThatCode(() -> service.recordPollActivity("poll-1")).doesNotThrowAnyException();
        verify(readyNotificationService).onPollActivity("poll-1");
    }
}
