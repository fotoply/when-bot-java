package dev.fotoply.discord.store;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static dev.fotoply.discord.TestDates.dates;
import static dev.fotoply.discord.TestDates.date;

class PollTest {

    @Test
    void roleIds_whenUnsetOrCleared_returnsEmptyUnmodifiableSet() {
        Poll poll = new Poll("poll-a", "channel-a", "creator-a", dates("2026-04-19"), null, 0L);

        assertThat(poll.getRoleIds()).isEmpty();

        poll.setRoleIds(new LinkedHashSet<>(Set.of("r1", "r2")));
        assertThat(poll.getRoleIds()).containsExactlyInAnyOrder("r1", "r2");

        poll.setRoleIds(Set.of());
        assertThat(poll.getRoleIds()).isEmpty();

        poll.setRoleIds(null);
        assertThat(poll.getRoleIds()).isEmpty();
    }

    @Test
    void roleIds_getterReturnsUnmodifiableSet() {
        Poll poll = new Poll("poll-b", "channel-b", "creator-b", dates("2026-04-19"), Set.of("r1"), 0L);

        assertThatThrownBy(() -> poll.getRoleIds().add("r2"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void dates_whenGivenOutOfOrder_constructorKeepsThemSorted() {
        Poll poll = new Poll("poll-c", "channel-c", "creator-c",
                dates("2026-04-21", "2026-04-19", "2026-04-20"), null, 0L);

        assertThat(poll.getDates()).containsExactly(date("2026-04-19"), date("2026-04-20"), date("2026-04-21"));
    }

    @Test
    void votes_whenNobodyHasVoted_everyDateAndTheNoneAnswerHaveNoVoters() {
        Poll poll = new Poll("poll-d", "channel-d", "creator-d", dates("2026-04-19"), null, 0L);

        assertThat(poll.votersFor(date("2026-04-19"))).isEmpty();
        assertThat(poll.votersFor(date("2026-05-01"))).isEmpty();
        assertThat(poll.getNoneVoters()).isEmpty();
        assertThat(poll.voters()).isEmpty();
    }

    @Test
    void votes_whenDateIsNotOffered_stillCountsTheVoterButDoesNotOfferTheDate() {
        Poll poll = new Poll("poll-d2", "channel-d", "creator-d", dates("2026-04-19"), null, 0L);

        poll.addVote(date("2026-05-01"), "u1");

        assertThat(poll.getDates()).containsExactly(date("2026-04-19"));
        assertThat(poll.votersFor(date("2026-05-01"))).containsExactly("u1");
        assertThat(poll.voters()).containsExactly("u1");
    }

    @Test
    void votes_getters_returnUnmodifiableViews() {
        Poll poll = new Poll("poll-d3", "channel-d", "creator-d", dates("2026-04-19"), null, 0L);

        assertThatThrownBy(() -> poll.votersFor(date("2026-04-19")).add("u1")).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> poll.getNoneVoters().add("u1")).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> poll.getDates().add(date("2026-04-20"))).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void voters_whenSelectionsAcrossDatesAndNone_returnsUnionWithoutDuplicates() {
        Poll poll = new Poll("poll-e", "channel-e", "creator-e", dates("2026-04-19", "2026-04-20"), null, 0L);
        poll.addVote(date("2026-04-19"), "u1");
        poll.addVote(date("2026-04-19"), "u2");
        poll.addVote(date("2026-04-20"), "u2");
        poll.addVote(date("2026-04-20"), "u3");
        poll.addNoneVote("u4");

        assertThat(poll.voters()).containsExactlyInAnyOrder("u1", "u2", "u3", "u4");
    }

    @Test
    void setChannelId_updatesChannelId() {
        Poll poll = new Poll("poll-f", "channel-f", "creator-f", dates("2026-04-19"), null, 0L);

        assertThat(poll.getChannelId()).isEqualTo("channel-f");

        poll.setChannelId("channel-new");
        assertThat(poll.getChannelId()).isEqualTo("channel-new");
    }

    @Test
    void getCreatedAt_returnsConstructorValue() {
        long now = System.currentTimeMillis();
        Poll poll = new Poll("poll-g", "channel-g", "creator-g", dates("2026-04-19"), null, now);

        assertThat(poll.getCreatedAt()).isEqualTo(now);
    }

    @Test
    void datesEveryoneCanAttend_whenNobodyVoted_isEmpty() {
        Poll poll = new Poll("poll-h", "channel", "creator", dates("2026-04-19"), null, 0L);

        assertThat(poll.datesEveryoneCanAttend()).isEmpty();
    }

    @Test
    void datesEveryoneCanAttend_listsOnlyDatesEveryVoterPicked() {
        Poll poll = new Poll("poll-i", "channel", "creator", dates("2026-04-19", "2026-04-20", "2026-04-21"), null, 0L);
        poll.addVote(date("2026-04-19"), "a");
        poll.addVote(date("2026-04-19"), "b");
        poll.addVote(date("2026-04-20"), "a");
        poll.addVote(date("2026-04-21"), "a");
        poll.addVote(date("2026-04-21"), "b");

        assertThat(poll.datesEveryoneCanAttend()).containsExactly(date("2026-04-19"), date("2026-04-21"));

        // Someone who can make none of the dates means no date suits everyone.
        poll.addNoneVote("c");
        assertThat(poll.datesEveryoneCanAttend()).isEmpty();
    }

    @Test
    void readyNotifiedDates_whenSetOrCleared_storesAnImmutableCopy() {
        Poll poll = new Poll("poll-j", "channel", "creator", dates("2026-04-19"), null, 0L);
        List<LocalDate> dates = new java.util.ArrayList<>(dates("2026-04-19"));

        poll.setReadyNotifiedDates(dates);
        dates.clear();

        assertThat(poll.getReadyNotifiedDates()).containsExactly(date("2026-04-19"));
        assertThatThrownBy(() -> poll.getReadyNotifiedDates().add(date("2026-04-20"))).isInstanceOf(UnsupportedOperationException.class);

        poll.setReadyNotifiedDates(null);
        assertThat(poll.getReadyNotifiedDates()).isNull();
    }

    @Test
    void isExpired_onlyOnceEveryDateLiesBeforeToday() {
        Poll poll = new Poll("poll-exp", "channel", "creator", dates("2026-04-18", "2026-04-20"), null, 0L);

        assertThat(poll.isExpired(LocalDate.parse("2026-04-19"))).isFalse();
        // The last date itself is still a day people can be asked about.
        assertThat(poll.isExpired(LocalDate.parse("2026-04-20"))).isFalse();
        assertThat(poll.isExpired(LocalDate.parse("2026-04-21"))).isTrue();
        assertThat(poll.isExpired(LocalDate.parse("2027-01-01"))).isTrue();
    }

    @Test
    void isExpired_whenPollHasNoDates_neverExpires() {
        Poll poll = new Poll("poll-exp-none", "channel", "creator", List.of(), null, 0L);

        assertThat(poll.isExpired(LocalDate.parse("2099-01-01"))).isFalse();
    }

    @Test
    void guildAndReminderTime_areUnsetUntilAssigned() {
        Poll poll = new Poll("poll-meta", "channel", "creator", dates("2026-04-19"), null, 0L);
        assertThat(poll.getGuildId()).isNull();
        assertThat(poll.getLastRemindedAt()).isNull();

        poll.setGuildId("guild-1");
        poll.setLastRemindedAt(42L);

        assertThat(poll.getGuildId()).isEqualTo("guild-1");
        assertThat(poll.getLastRemindedAt()).isEqualTo(42L);
    }
}
