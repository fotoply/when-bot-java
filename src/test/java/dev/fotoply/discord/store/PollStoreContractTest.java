package dev.fotoply.discord.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fotoply.discord.ChannelConfigKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class PollStoreContractTest {

    @TempDir
    Path tempDir;

    @Test
    void pollLifecycle_createPoll_whenValidInputsProvided_initializesIdentityMetadataAndSyntheticNone() throws Exception {
        Path db = tempDir.resolve("create.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-a", "creator-a", List.of("2026-04-19", "2026-04-20"), Set.of("role-1"));

            assertThat(poll.getId()).isNotBlank();
            assertThat(poll.getCreatorId()).isEqualTo("creator-a");
            assertThat(poll.getChannelId()).isEqualTo("channel-a");
            assertThat(poll.getDates()).contains("2026-04-19", "2026-04-20", Poll.NONE);
            assertThat(poll.getSelections()).containsKeys("2026-04-19", "2026-04-20", Poll.NONE);
            assertThat(poll.getViewMode()).isEqualTo(Poll.ViewMode.LIST);
            assertThat(poll.isClosed()).isFalse();
            assertThat(poll.getRoleIds()).containsExactly("role-1");
        }
    }

    @Test
    void pollVoting_toggleVote_whenNoneAndDateMixed_enforcesMutualExclusion() throws Exception {
        Path db = tempDir.resolve("toggle-vote.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", List.of("2026-04-19", "2026-04-20"), null);

            assertThat(store.toggleVote(poll.getId(), "2026-04-19", "u1")).isTrue();
            assertThat(store.toggleVote(poll.getId(), Poll.NONE, "u1")).isTrue();

            Poll updated = store.findById(poll.getId()).orElseThrow();
            assertThat(updated.getSelections().get(Poll.NONE)).contains("u1");
            assertThat(updated.getSelections().get("2026-04-19")).doesNotContain("u1");

            assertThat(store.toggleVote(poll.getId(), "2026-04-20", "u1")).isTrue();
            Poll afterSecondToggle = store.findById(poll.getId()).orElseThrow();
            assertThat(afterSecondToggle.getSelections().get("2026-04-20")).contains("u1");
            assertThat(afterSecondToggle.getSelections().get(Poll.NONE)).doesNotContain("u1");
        }
    }

    @Test
    void pollVoting_toggleAll_whenInvokedTwice_selectsThenDeselectsAndClearsNone() throws Exception {
        Path db = tempDir.resolve("toggle-all.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", List.of("2026-04-19", "2026-04-20", "2026-04-21"), null);
            store.toggleVote(poll.getId(), Poll.NONE, "u1");

            assertThat(store.toggleAll(poll.getId(), "u1")).isTrue();
            Poll afterSelectAll = store.findById(poll.getId()).orElseThrow();
            assertThat(afterSelectAll.getSelections().get(Poll.NONE)).doesNotContain("u1");
            assertThat(afterSelectAll.getSelections().get("2026-04-19")).contains("u1");
            assertThat(afterSelectAll.getSelections().get("2026-04-20")).contains("u1");
            assertThat(afterSelectAll.getSelections().get("2026-04-21")).contains("u1");

            assertThat(store.toggleAll(poll.getId(), "u1")).isTrue();
            Poll afterDeselectAll = store.findById(poll.getId()).orElseThrow();
            assertThat(afterDeselectAll.getSelections().get("2026-04-19")).doesNotContain("u1");
            assertThat(afterDeselectAll.getSelections().get("2026-04-20")).doesNotContain("u1");
            assertThat(afterDeselectAll.getSelections().get("2026-04-21")).doesNotContain("u1");
        }
    }

    @Test
    void pollReads_findById_whenCallerMutatesReturnedPoll_doesNotMutateStoredState() throws Exception {
        Path db = tempDir.resolve("detached-read.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll created = store.createPoll("channel", "creator", List.of("2026-04-19"), null);
            String pollId = created.getId();

            Poll detached = store.findById(pollId).orElseThrow();
            detached.setClosed(true);
            detached.setMessageId("mutated-message");
            detached.getSelections().get("2026-04-19").add("u1");

            Poll reRead = store.findById(pollId).orElseThrow();
            assertThat(reRead.isClosed()).isFalse();
            assertThat(reRead.getMessageId()).isNull();
            assertThat(reRead.getSelections().get("2026-04-19")).doesNotContain("u1");
        }
    }

    @Test
    void pollVoting_toggleVote_whenStoreReopened_persistsImmediatelyWithoutSnapshotFlush() throws Exception {
        Path db = tempDir.resolve("toggle-immediate-persist.db");
        String pollId;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", List.of("2026-04-19"), null);
            pollId = poll.getId();
            assertThat(store.toggleVote(pollId, "2026-04-19", "u1")).isTrue();
        }

        try (PollStore reloaded = new PollStore(new ObjectMapper(), db)) {
            Poll poll = reloaded.findById(pollId).orElseThrow();
            assertThat(poll.getSelections().get("2026-04-19")).contains("u1");
        }
    }

    @Test
    void pollVoting_toggleVote_whenConcurrentRequestsApplied_persistsThreadSafeFinalState() throws Exception {
        Path db = tempDir.resolve("toggle-concurrent.db");
        String pollId;
        int toggleCount = 25;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", List.of("2026-04-19"), null);
            pollId = poll.getId();

            ExecutorService pool = Executors.newFixedThreadPool(8);
            try {
                List<Future<Boolean>> futures = new ArrayList<>();
                for (int i = 0; i < toggleCount; i++) {
                    futures.add(pool.submit(() -> store.toggleVote(pollId, "2026-04-19", "u1")));
                }

                for (Future<Boolean> future : futures) {
                    assertThat(future.get(5, TimeUnit.SECONDS)).isTrue();
                }
            } finally {
                pool.shutdownNow();
            }
        }

        try (PollStore reloaded = new PollStore(new ObjectMapper(), db)) {
            Poll poll = reloaded.findById(pollId).orElseThrow();
            assertThat(poll.getSelections().get("2026-04-19")).contains("u1");
        }
    }

    @Test
    void pollVoting_whenWritesApplied_persistImmediatelyAcrossReload() throws Exception {
        Path db = tempDir.resolve("snapshot-flush.db");
        String pollId;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", List.of("2026-04-19", "2026-04-20"), null);
            pollId = poll.getId();
            assertThat(store.toggleVote(pollId, "2026-04-19", "u1")).isTrue();
        }

        try (PollStore reloaded = new PollStore(new ObjectMapper(), db)) {
            Poll poll = reloaded.findById(pollId).orElseThrow();
            assertThat(poll.getSelections().get("2026-04-19")).contains("u1");
        }
    }

    @Test
    void pollGuards_operations_whenMissingInvalidOrClosed_returnFailureWithoutThrowing() throws Exception {
        Path db = tempDir.resolve("guarded-ops.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", List.of("2026-04-19"), null);
            store.closePoll(poll.getId());

            assertThat(store.toggleVote("missing", "2026-04-19", "u1")).isFalse();
            assertThat(store.toggleVote(poll.getId(), "2026-04-19", "u1")).isFalse();
            assertThat(store.toggleVote(poll.getId(), "not-a-date", "u1")).isFalse();
            assertThat(store.toggleAll("missing", "u1")).isFalse();
            assertThat(store.toggleAll(poll.getId(), "u1")).isFalse();

            store.setMessageAndChannel("missing", "ch", "msg");
            store.setViewMode("missing", Poll.ViewMode.GRID);
            store.setReminderMessageId("missing", "rem");
            store.setReadyNotifiedAt("missing", 1L);
            store.deletePoll("missing");
        }
    }

    @Test
    void pollLifecycle_reload_whenMetadataMutated_persistsAcrossReload() throws Exception {
        Path db = tempDir.resolve("lifecycle.db");
        String pollId;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-1", "creator", List.of("2026-04-19"), Set.of("r1", "r2"));
            pollId = poll.getId();

            store.toggleVote(pollId, "2026-04-19", "u1");
            store.setMessageAndChannel(pollId, "channel-2", "message-1");
            store.setViewMode(pollId, Poll.ViewMode.GRID);
            store.setReminderMessageId(pollId, "reminder-1");
            store.setReadyNotifiedAt(pollId, 12345L);
            assertThat(store.closePoll(pollId)).isTrue();
            assertThat(store.reopenPoll(pollId)).isTrue();
            assertThat(store.openPolls()).extracting(Poll::getId).contains(pollId);
        }

        try (PollStore reloaded = new PollStore(new ObjectMapper(), db)) {
            Poll hydrated = reloaded.findById(pollId).orElseThrow();
            assertThat(hydrated.getChannelId()).isEqualTo("channel-2");
            assertThat(hydrated.getMessageId()).isEqualTo("message-1");
            assertThat(hydrated.getViewMode()).isEqualTo(Poll.ViewMode.GRID);
            assertThat(hydrated.getReminderMessageId()).isEqualTo("reminder-1");
            assertThat(hydrated.getReadyNotifiedAt()).isEqualTo(12345L);
            assertThat(hydrated.getSelections().get("2026-04-19")).contains("u1");
            assertThat(hydrated.getRoleIds()).containsExactlyInAnyOrder("r1", "r2");

            assertThat(reloaded.closePoll(pollId)).isTrue();
            assertThat(reloaded.openPolls()).extracting(Poll::getId).doesNotContain(pollId);
            reloaded.deletePoll(pollId);
            assertThat(reloaded.findById(pollId)).isEmpty();
        }
    }

    @Test
    void channelConfig_setShowClear_whenRoundTripExecuted_supportsRoundTrip() throws Exception {
        Path db = tempDir.resolve("channel-config.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            assertThat(store.getChannelConfig("g1", "c1", ChannelConfigKeys.DEFAULT_ROLE)).isEmpty();

            store.setChannelConfig("g1", "c1", ChannelConfigKeys.DEFAULT_ROLE, "123");
            assertThat(store.getChannelConfig("g1", "c1", ChannelConfigKeys.DEFAULT_ROLE)).contains("123");

            store.clearChannelConfig("g1", "c1", ChannelConfigKeys.DEFAULT_ROLE);
            assertThat(store.getChannelConfig("g1", "c1", ChannelConfigKeys.DEFAULT_ROLE)).isEmpty();
        }
    }

    @Test
    void dbInit_constructor_whenNestedPathProvided_createsSchemaPragmasAndParentDirectories() throws Exception {
        Path db = tempDir.resolve("nested").resolve("folder").resolve("schema.db");

        try (PollStore ignored = new PollStore(new ObjectMapper(), db);
             Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath())) {
            assertThat(db.getParent()).exists();
            assertThat(tableExists(conn, "polls")).isTrue();
            assertThat(tableExists(conn, "poll_dates")).isTrue();
            assertThat(tableExists(conn, "poll_votes")).isTrue();
            assertThat(tableExists(conn, "channel_config")).isTrue();

            assertThat(stringPragma(conn, "journal_mode")).isEqualToIgnoringCase("wal");
        }
    }

    @Test
    void dbMigration_constructor_whenLegacySchemaLoaded_addsMissingColumnsIdempotentlyAndHydratesLegacyRows() throws Exception {
        Path db = tempDir.resolve("legacy.db");

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE polls (id TEXT PRIMARY KEY, channel_id TEXT NOT NULL, creator_id TEXT NOT NULL, message_id TEXT NULL, closed INTEGER NOT NULL DEFAULT 0)");
            stmt.execute("CREATE TABLE poll_dates (poll_id TEXT NOT NULL, date TEXT NOT NULL, PRIMARY KEY (poll_id, date))");
            stmt.execute("CREATE TABLE poll_votes (poll_id TEXT NOT NULL, date TEXT NOT NULL, user_id TEXT NOT NULL, PRIMARY KEY (poll_id, date, user_id))");
            stmt.execute("CREATE TABLE channel_config (guild_id TEXT NOT NULL, channel_id TEXT NOT NULL, key TEXT NOT NULL, value TEXT NOT NULL, PRIMARY KEY (guild_id, channel_id, key))");

            stmt.execute("INSERT INTO polls(id, channel_id, creator_id, message_id, closed) VALUES ('p1', 'c1', 'u1', 'm1', 0)");
            stmt.execute("INSERT INTO poll_dates(poll_id, date) VALUES ('p1', '2026-04-19')");
            stmt.execute("INSERT INTO poll_votes(poll_id, date, user_id) VALUES ('p1', 'legacy-extra-date', 'u2')");
            stmt.execute("UPDATE polls SET closed = 0 WHERE id = 'p1'");
        }

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.findById("p1").orElseThrow();
            assertThat(poll.getSelections()).containsKey("legacy-extra-date");
            assertThat(poll.getSelections().get("legacy-extra-date")).contains("u2");

            assertThat(columnExists(db, "polls", "view_mode")).isTrue();
            assertThat(columnExists(db, "polls", "reminder_message_id")).isTrue();
            assertThat(columnExists(db, "polls", "roles")).isTrue();
            assertThat(columnExists(db, "polls", "ready_notified_at")).isTrue();
            assertThat(columnExists(db, "polls", "created_at")).isTrue();
        }

        try (PollStore ignored = new PollStore(new ObjectMapper(), db)) {
            assertThat(columnExists(db, "polls", "view_mode")).isTrue();
        }
    }

    @Test
    void pollHydration_reload_whenRolesJsonInvalid_ignoresInvalidRolesSafely() throws Exception {
        Path db = tempDir.resolve("invalid-roles.db");
        String pollId;
        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", List.of("2026-04-19"), Set.of("r1"));
            pollId = poll.getId();
        }

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement stmt = conn.createStatement()) {
            stmt.execute("UPDATE polls SET roles = 'not-json' WHERE id = '" + pollId + "'");
        }

        try (PollStore reloaded = new PollStore(new ObjectMapper(), db)) {
            Poll poll = reloaded.findById(pollId).orElseThrow();
            assertThat(poll.getRoleIds()).isEmpty();
        }
    }

    @Test
    void pollPersistence_setReadyNotifiedAt_whenNullValueProvided_persistsNullAcrossReload() throws Exception {
        Path db = tempDir.resolve("ready-null.db");
        String pollId;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", List.of("2026-04-19"), null);
            pollId = poll.getId();
            store.setReadyNotifiedAt(pollId, 999L);
            store.setReadyNotifiedAt(pollId, null);
        }

        try (PollStore reloaded = new PollStore(new ObjectMapper(), db)) {
            assertThat(reloaded.findById(pollId).orElseThrow().getReadyNotifiedAt()).isNull();
        }
    }

    @Test
    void pollPersistence_setReminderMessageId_whenCleared_persistsNullAcrossReload() throws Exception {
        Path db = tempDir.resolve("reminder-null.db");
        String pollId;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", List.of("2026-04-19"), null);
            pollId = poll.getId();
            store.setReminderMessageId(pollId, "rem-1");
            store.setReminderMessageId(pollId, null);
        }

        try (PollStore reloaded = new PollStore(new ObjectMapper(), db)) {
            assertThat(reloaded.findById(pollId).orElseThrow().getReminderMessageId()).isNull();
        }
    }

    @Test
    void pollLifecycle_closeAndReopen_whenMissingOrAlreadyInState_returnFalse() throws Exception {
        Path db = tempDir.resolve("close-reopen-guards.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", List.of("2026-04-19"), null);

            assertThat(store.closePoll("missing-poll")).isFalse();
            assertThat(store.reopenPoll("missing-poll")).isFalse();

            assertThat(store.reopenPoll(poll.getId())).isFalse();
            assertThat(store.closePoll(poll.getId())).isTrue();
            assertThat(store.closePoll(poll.getId())).isFalse();
            assertThat(store.reopenPoll(poll.getId())).isTrue();
            assertThat(store.reopenPoll(poll.getId())).isFalse();
        }
    }

    @Test
    void channelConfig_methods_whenConnectionClosed_swallowFailures() throws Exception {
        Path db = tempDir.resolve("closed-connection.db");
        PollStore store = new PollStore(new ObjectMapper(), db);
        store.close();

        // Methods should swallow SQL failures and stay non-throwing even on closed connection.
        assertThat(store.getChannelConfig("g1", "c1", ChannelConfigKeys.DEFAULT_ROLE)).isEmpty();
        store.setChannelConfig("g1", "c1", ChannelConfigKeys.DEFAULT_ROLE, "x");
        store.clearChannelConfig("g1", "c1", ChannelConfigKeys.DEFAULT_ROLE);
        store.close();
    }

    private static boolean tableExists(Connection conn, String table) throws Exception {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='" + table + "'")) {
            return rs.next();
        }
    }

    private static boolean columnExists(Path db, String table, String column) throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) {
                    return true;
                }
            }
            return false;
        }
    }

    private static String stringPragma(Connection conn, String pragma) throws Exception {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("PRAGMA " + pragma)) {
            return rs.next() ? rs.getString(1) : "";
        }
    }
}



