package dev.fotoply.discord.store;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SessionStoreTest {

    @Test
    void sessionState_getOrCreateAndClear_whenMultipleUsers_isolatesSessionsAndNormalizesFields() {
        SessionStore store = new SessionStore();

        SessionStore.Session a = store.getOrCreate("a");
        a.setFirstDate("2026-04-17");
        a.setRoleIds(List.of("r1", "r1", "r2"));
        a.setFirstDateStartIndex(-99);

        SessionStore.Session b = store.getOrCreate("b");

        assertThat(a.getFirstDate()).isEqualTo("2026-04-17");
        assertThat(a.getRoleIds()).containsExactlyInAnyOrder("r1", "r2");
        assertThat(a.getFirstDateStartIndex()).isZero();
        assertThat(b.getFirstDate()).isNull();
        assertThat(b.getRoleIds()).isEmpty();

        store.clear("a");
        assertThat(store.get("a")).isNull();
    }

    @Test
    void sessionState_setRoleIds_whenNullAndBlankProvided_filtersInvalidEntriesAndPreservesPositiveIndex() {
        SessionStore store = new SessionStore();
        SessionStore.Session session = store.getOrCreate("c");

        session.setRoleIds(Arrays.asList(null, "", "   ", "r1", "r1", "r2"));
        session.setFirstDateStartIndex(4);

        assertThat(session.getRoleIds()).containsExactlyInAnyOrder("r1", "r2");
        assertThat(session.getFirstDateStartIndex()).isEqualTo(4);
    }
}

