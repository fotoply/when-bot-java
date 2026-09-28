package dev.fotoply.discord.store;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class SessionStoreTest {

    private static final long TTL_MS = SessionStore.SESSION_TTL.toMillis();

    @Test
    void sessionState_getOrCreateAndClear_whenMultipleUsers_isolatesSessionsAndNormalizesFields() {
        SessionStore store = new SessionStore();

        SessionStore.Session a = store.getOrCreate("a", "channel");
        a.setFirstDate("2026-04-17");
        a.setRoleIds(List.of("r1", "r1", "r2"));
        a.setFirstDateStartIndex(-99);

        SessionStore.Session b = store.getOrCreate("b", "channel");

        assertThat(a.getFirstDate()).isEqualTo("2026-04-17");
        assertThat(a.getRoleIds()).containsExactlyInAnyOrder("r1", "r2");
        assertThat(a.getFirstDateStartIndex()).isZero();
        assertThat(b.getFirstDate()).isNull();
        assertThat(b.getRoleIds()).isEmpty();

        store.clear("a", "channel");
        assertThat(store.get("a", "channel")).isNull();
    }

    @Test
    void sessionState_getOrCreate_whenSameUserInTwoChannels_keepsIndependentSessions() {
        SessionStore store = new SessionStore();

        SessionStore.Session first = store.getOrCreate("u", "channel-1");
        SessionStore.Session second = store.getOrCreate("u", "channel-2");

        assertThat(first).isNotSameAs(second);
        assertThat(store.getOrCreate("u", "channel-1")).isSameAs(first);
        assertThat(store.get("u", "channel-2")).isSameAs(second);
    }

    @Test
    void sessionState_setRoleIds_whenNullAndBlankProvided_filtersInvalidEntriesAndPreservesPositiveIndex() {
        SessionStore store = new SessionStore();
        SessionStore.Session session = store.getOrCreate("c", "channel");

        session.setRoleIds(Arrays.asList(null, "", "   ", "r1", "r1", "r2"));
        session.setFirstDateStartIndex(4);

        assertThat(session.getRoleIds()).containsExactlyInAnyOrder("r1", "r2");
        assertThat(session.getFirstDateStartIndex()).isEqualTo(4);
    }

    @Test
    void sessionExpiry_get_whenIdleForTheWholeTtl_forgetsTheSession() {
        AtomicLong clock = new AtomicLong(1_000L);
        SessionStore store = new SessionStore(clock::get);
        store.getOrCreate("u", "channel");

        clock.addAndGet(TTL_MS);

        assertThat(store.get("u", "channel")).isNull();
        assertThat(store.size()).isZero();
    }

    @Test
    void sessionExpiry_get_whenTouchedWithinTheTtl_keepsTheSessionAlive() {
        AtomicLong clock = new AtomicLong(1_000L);
        SessionStore store = new SessionStore(clock::get);
        SessionStore.Session session = store.getOrCreate("u", "channel");

        clock.addAndGet(TTL_MS - 1);
        assertThat(store.get("u", "channel")).isSameAs(session);

        // The read above counts as activity, so the session lives on past its original deadline.
        clock.addAndGet(TTL_MS - 1);
        assertThat(store.get("u", "channel")).isSameAs(session);
    }

    /** Abandoned setups are never cleared explicitly, so creating any session sweeps out the stale ones. */
    @Test
    void sessionExpiry_getOrCreate_whenOtherSessionsWentStale_evictsThem() {
        AtomicLong clock = new AtomicLong(1_000L);
        SessionStore store = new SessionStore(clock::get);
        SessionStore.Session abandoned = store.getOrCreate("abandoned", "channel");
        store.getOrCreate("reused", "channel");

        clock.addAndGet(TTL_MS);
        SessionStore.Session fresh = store.getOrCreate("reused", "channel");
        store.getOrCreate("new", "channel");

        assertThat(store.size()).isEqualTo(2);
        assertThat(store.get("abandoned", "channel")).isNull();
        assertThat(store.getOrCreate("abandoned", "channel")).isNotSameAs(abandoned);
        assertThat(fresh).isNotNull();
    }
}
