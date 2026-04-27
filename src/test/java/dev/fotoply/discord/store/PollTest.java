package dev.fotoply.discord.store;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PollTest {

    @Test
    void roleIds_whenUnsetOrCleared_returnsEmptyUnmodifiableSet() {
        Poll poll = new Poll("poll-a", "channel-a", "creator-a", List.of("2026-04-19"), null, 0L);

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
        Poll poll = new Poll("poll-b", "channel-b", "creator-b", List.of("2026-04-19"), Set.of("r1"), 0L);

        assertThatThrownBy(() -> poll.getRoleIds().add("r2"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void dates_whenNoneMissing_constructorAppendsSyntheticNone() {
        Poll poll = new Poll("poll-c", "channel-c", "creator-c", List.of("2026-04-19"), null, 0L);

        assertThat(poll.getDates()).containsExactly("2026-04-19", Poll.NONE);
        assertThat(poll.getRealDates()).containsExactly("2026-04-19");
        assertThat(poll.getSelections()).containsKeys("2026-04-19", Poll.NONE);
    }

    @Test
    void dates_whenNoneAlreadyPresent_constructorAvoidsDuplicateNone() {
        Poll poll = new Poll("poll-d", "channel-d", "creator-d", List.of("2026-04-19", Poll.NONE), null, 0L);

        assertThat(poll.getDates()).containsExactly("2026-04-19", Poll.NONE);
        assertThat(poll.getRealDates()).containsExactly("2026-04-19");
    }

    @Test
    void voters_whenSelectionsAcrossDatesAndNone_returnsUnionWithoutDuplicates() {
        Poll poll = new Poll("poll-e", "channel-e", "creator-e", List.of("2026-04-19", "2026-04-20"), null, 0L);
        poll.getSelections().get("2026-04-19").addAll(Set.of("u1", "u2"));
        poll.getSelections().get("2026-04-20").addAll(Set.of("u2", "u3"));
        poll.getSelections().get(Poll.NONE).add("u4");

        assertThat(poll.voters()).containsExactlyInAnyOrder("u1", "u2", "u3", "u4");
    }

    @Test
    void setChannelId_updatesChannelId() {
        Poll poll = new Poll("poll-f", "channel-f", "creator-f", List.of("2026-04-19"), null, 0L);

        assertThat(poll.getChannelId()).isEqualTo("channel-f");

        poll.setChannelId("channel-new");
        assertThat(poll.getChannelId()).isEqualTo("channel-new");
    }

    @Test
    void getCreatedAt_returnsConstructorValue() {
        long now = System.currentTimeMillis();
        Poll poll = new Poll("poll-g", "channel-g", "creator-g", List.of("2026-04-19"), null, now);

        assertThat(poll.getCreatedAt()).isEqualTo(now);
    }
}
