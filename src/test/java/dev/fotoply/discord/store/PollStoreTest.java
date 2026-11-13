package dev.fotoply.discord.store;

import static org.assertj.core.api.Assertions.assertThatCode;
import java.nio.file.Files;
import org.junit.jupiter.api.Disabled;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fotoply.discord.ChannelConfigKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static dev.fotoply.discord.TestDates.dates;
import static dev.fotoply.discord.TestDates.date;

/** Behaviour of {@link PollStore}; schema/migration concerns live in PollStoreMigrationTest. */
class PollStoreTest {

    @TempDir
    Path tempDir;

    // ---------------------------------------------------------------- lifecycle

    @Test
    void pollLifecycle_createPoll_whenValidInputsProvided_initializesIdentityAndMetadata() throws Exception {
        Path db = tempDir.resolve("create.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-a", "creator-a", dates("2026-04-19", "2026-04-20"), Set.of("role-1"));

            assertThat(poll.getId()).isNotBlank();
            assertThat(poll.getCreatorId()).isEqualTo("creator-a");
            assertThat(poll.getChannelId()).isEqualTo("channel-a");
            assertThat(poll.getDates()).containsExactly(date("2026-04-19"), date("2026-04-20"));
            assertThat(poll.votersFor(date("2026-04-19"))).isEmpty();
            assertThat(poll.getNoneVoters()).isEmpty();
            assertThat(poll.getViewMode()).isEqualTo(Poll.ViewMode.LIST);
            assertThat(poll.isClosed()).isFalse();
            assertThat(poll.getRoleIds()).containsExactly("role-1");
        }
    }

    @Test
    void pollLifecycle_reload_whenMetadataMutated_persistsAcrossReload() throws Exception {
        Path db = tempDir.resolve("lifecycle.db");
        String pollId;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-1", "creator", dates("2026-04-19"), Set.of("r1", "r2"));
            pollId = poll.getId();

            store.toggleVote(pollId, date("2026-04-19"), "u1");
            store.setMessageAndChannel(pollId, "channel-2", "message-1");
            store.setViewMode(pollId, Poll.ViewMode.GRID);
            store.setReminderMessageIds(pollId, List.of("reminder-1", "reminder-2"));
            store.markReadyNotified(pollId, 12345L, List.of());
            assertThat(store.closePoll(pollId)).isTrue();
            assertThat(store.reopenPoll(pollId)).isTrue();
            assertThat(store.openPolls()).extracting(Poll::getId).contains(pollId);
        }

        try (PollStore reloaded = new PollStore(new ObjectMapper(), db)) {
            Poll hydrated = reloaded.findById(pollId).orElseThrow();
            assertThat(hydrated.getChannelId()).isEqualTo("channel-2");
            assertThat(hydrated.getMessageId()).isEqualTo("message-1");
            assertThat(hydrated.getViewMode()).isEqualTo(Poll.ViewMode.GRID);
            assertThat(hydrated.getReminderMessageIds()).containsExactly("reminder-1", "reminder-2");
            assertThat(hydrated.getReadyNotifiedAt()).isEqualTo(12345L);
            assertThat(hydrated.votersFor(date("2026-04-19"))).contains("u1");
            assertThat(hydrated.getRoleIds()).containsExactlyInAnyOrder("r1", "r2");

            assertThat(reloaded.closePoll(pollId)).isTrue();
            assertThat(reloaded.openPolls()).extracting(Poll::getId).doesNotContain(pollId);
            reloaded.deletePoll(pollId);
            assertThat(reloaded.findById(pollId)).isEmpty();
        }
    }

    @Test
    void pollLifecycle_closeAndReopen_whenMissingOrAlreadyInState_returnFalse() throws Exception {
        Path db = tempDir.resolve("close-reopen-guards.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", dates("2026-04-19"), null);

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
    void pollLifecycle_setViewMode_whenSwitchedBothWays_persistsGridAndList() throws Exception {
        Path db = tempDir.resolve("view-mode.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-1", "creator-1", dates("2026-04-19"), null);

            store.setViewMode(poll.getId(), Poll.ViewMode.GRID);
            assertThat(store.findById(poll.getId()).orElseThrow().getViewMode()).isEqualTo(Poll.ViewMode.GRID);

            store.setViewMode(poll.getId(), Poll.ViewMode.LIST);
            assertThat(store.findById(poll.getId()).orElseThrow().getViewMode()).isEqualTo(Poll.ViewMode.LIST);
        }
    }

    /** Existing databases are read without migration, so what is written must stay exactly what older builds wrote. */
    @Test
    void pollStorage_whenDatesVotesAndReadyDatesWritten_usesIsoTextAndTheNoneMarker() throws Exception {
        Path db = tempDir.resolve("stored-format.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", dates("2026-04-20", "2026-04-19"), null);
            store.toggleVote(poll.getId(), date("2026-04-19"), "u1");
            store.toggleNone(poll.getId(), "u2");
            store.markReadyNotified(poll.getId(), 1L, dates("2026-04-19", "2026-04-20"));

            try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
                 Statement stmt = conn.createStatement()) {
                assertThat(column(stmt, "SELECT date FROM poll_dates ORDER BY date"))
                        .containsExactly("2026-04-19", "2026-04-20", "__none__");
                assertThat(column(stmt, "SELECT date || ':' || user_id FROM poll_votes ORDER BY date"))
                        .containsExactly("2026-04-19:u1", "__none__:u2");
                assertThat(column(stmt, "SELECT ready_notified_dates FROM polls"))
                        .containsExactly("[\"2026-04-19\",\"2026-04-20\"]");
            }
        }
    }

    private static List<String> column(Statement stmt, String sql) throws Exception {
        List<String> values = new java.util.ArrayList<>();
        try (java.sql.ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                values.add(rs.getString(1));
            }
        }
        return values;
    }

    @Test
    void pollWorkflow_createVoteCloseReopenReload_whenRealisticFlowExecuted_persistsExpectedState() throws Exception {
        Path db = tempDir.resolve("workflow.db");
        String pollId;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-a", "creator-a", dates("2026-04-19", "2026-04-20"), Set.of("role-1"));
            pollId = poll.getId();

            assertThat(store.toggleVote(pollId, date("2026-04-19"), "u1")).isTrue();
            assertThat(store.toggleNone(pollId, "u2")).isTrue();
            assertThat(store.toggleVote(pollId, date("2026-04-20"), "u2")).isTrue();

            store.setMessageAndChannel(pollId, "channel-b", "message-1");
            assertThat(store.closePoll(pollId)).isTrue();
            assertThat(store.toggleVote(pollId, date("2026-04-19"), "u3")).isFalse();
            assertThat(store.reopenPoll(pollId)).isTrue();
            assertThat(store.toggleAll(pollId, "u3")).isTrue();
        }

        try (PollStore reloaded = new PollStore(new ObjectMapper(), db)) {
            Poll hydrated = reloaded.findById(pollId).orElseThrow();

            assertThat(hydrated.isClosed()).isFalse();
            assertThat(hydrated.getChannelId()).isEqualTo("channel-b");
            assertThat(hydrated.getMessageId()).isEqualTo("message-1");
            assertThat(hydrated.getRoleIds()).containsExactly("role-1");
            assertThat(hydrated.votersFor(date("2026-04-19"))).contains("u1", "u3");
            assertThat(hydrated.votersFor(date("2026-04-20"))).contains("u2", "u3");
            assertThat(hydrated.getNoneVoters()).doesNotContain("u2", "u3");
        }
    }

    // ---------------------------------------------------------------- voting

    @Test
    void pollVoting_toggleVote_whenNoneAndDateMixed_enforcesMutualExclusion() throws Exception {
        Path db = tempDir.resolve("toggle-vote.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", dates("2026-04-19", "2026-04-20"), null);

            assertThat(store.toggleVote(poll.getId(), date("2026-04-19"), "u1")).isTrue();
            assertThat(store.toggleNone(poll.getId(), "u1")).isTrue();

            Poll updated = store.findById(poll.getId()).orElseThrow();
            assertThat(updated.getNoneVoters()).contains("u1");
            assertThat(updated.votersFor(date("2026-04-19"))).doesNotContain("u1");

            assertThat(store.toggleVote(poll.getId(), date("2026-04-20"), "u1")).isTrue();
            Poll afterSecondToggle = store.findById(poll.getId()).orElseThrow();
            assertThat(afterSecondToggle.votersFor(date("2026-04-20"))).contains("u1");
            assertThat(afterSecondToggle.getNoneVoters()).doesNotContain("u1");
        }
    }

    @Test
    void pollVoting_toggleVote_whenSameDateToggledTwice_removesTheVote() throws Exception {
        Path db = tempDir.resolve("toggle-off.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-1", "creator-1", dates("2026-04-19"), null);

            store.toggleVote(poll.getId(), date("2026-04-19"), "user-1");
            assertThat(store.findById(poll.getId()).orElseThrow().votersFor(date("2026-04-19"))).contains("user-1");

            store.toggleVote(poll.getId(), date("2026-04-19"), "user-1");
            assertThat(store.findById(poll.getId()).orElseThrow().votersFor(date("2026-04-19"))).doesNotContain("user-1");
        }
    }

    @Test
    void pollVoting_toggleAll_whenInvokedTwice_selectsThenDeselectsAndClearsNone() throws Exception {
        Path db = tempDir.resolve("toggle-all.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", dates("2026-04-19", "2026-04-20", "2026-04-21"), null);
            store.toggleNone(poll.getId(), "u1");

            assertThat(store.toggleAll(poll.getId(), "u1")).isTrue();
            Poll afterSelectAll = store.findById(poll.getId()).orElseThrow();
            assertThat(afterSelectAll.getNoneVoters()).doesNotContain("u1");
            assertThat(afterSelectAll.votersFor(date("2026-04-19"))).contains("u1");
            assertThat(afterSelectAll.votersFor(date("2026-04-20"))).contains("u1");
            assertThat(afterSelectAll.votersFor(date("2026-04-21"))).contains("u1");

            assertThat(store.toggleAll(poll.getId(), "u1")).isTrue();
            Poll afterDeselectAll = store.findById(poll.getId()).orElseThrow();
            assertThat(afterDeselectAll.votersFor(date("2026-04-19"))).doesNotContain("u1");
            assertThat(afterDeselectAll.votersFor(date("2026-04-20"))).doesNotContain("u1");
            assertThat(afterDeselectAll.votersFor(date("2026-04-21"))).doesNotContain("u1");
        }
    }

    @Test
    void pollVoting_toggleAll_whenSomeDatesAlreadySelected_selectsTheRemainingOnes() throws Exception {
        Path db = tempDir.resolve("all-dates-selected.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-1", "creator-1", dates("2026-04-19", "2026-04-20", "2026-04-21"), null);

            store.toggleVote(poll.getId(), date("2026-04-19"), "user-1");
            store.toggleVote(poll.getId(), date("2026-04-20"), "user-1");

            store.toggleAll(poll.getId(), "user-1");

            Poll updated = store.findById(poll.getId()).orElseThrow();
            assertThat(updated.votersFor(date("2026-04-19"))).contains("user-1");
            assertThat(updated.votersFor(date("2026-04-20"))).contains("user-1");
            assertThat(updated.votersFor(date("2026-04-21"))).contains("user-1");
        }
    }

    @Test
    void pollVoting_toggleVote_whenStoreReopened_persistsImmediatelyWithoutSnapshotFlush() throws Exception {
        Path db = tempDir.resolve("toggle-immediate-persist.db");
        String pollId;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", dates("2026-04-19"), null);
            pollId = poll.getId();
            assertThat(store.toggleVote(pollId, date("2026-04-19"), "u1")).isTrue();
        }

        try (PollStore reloaded = new PollStore(new ObjectMapper(), db)) {
            Poll poll = reloaded.findById(pollId).orElseThrow();
            assertThat(poll.votersFor(date("2026-04-19"))).contains("u1");
        }
    }

    @Test
    void pollVoting_toggleVote_whenConcurrentRequestsApplied_persistsThreadSafeFinalState() throws Exception {
        Path db = tempDir.resolve("toggle-concurrent.db");
        String pollId;
        int toggleCount = 25;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", dates("2026-04-19"), null);
            pollId = poll.getId();

            ExecutorService pool = Executors.newFixedThreadPool(8);
            try {
                List<Future<Boolean>> futures = new ArrayList<>();
                for (int i = 0; i < toggleCount; i++) {
                    futures.add(pool.submit(() -> store.toggleVote(pollId, date("2026-04-19"), "u1")));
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
            assertThat(poll.votersFor(date("2026-04-19"))).contains("u1");
        }
    }

    @Test
    void pollVoting_multiplePollsSharingDates_keepSelectionsIndependent() throws Exception {
        Path db = tempDir.resolve("multi-poll-dates.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll1 = store.createPoll("channel-1", "creator-1", dates("2026-04-19", "2026-04-20"), null);
            Poll poll2 = store.createPoll("channel-2", "creator-2", dates("2026-04-19", "2026-04-20"), null);

            store.toggleVote(poll1.getId(), date("2026-04-19"), "user-1");
            store.toggleVote(poll2.getId(), date("2026-04-20"), "user-1");

            Poll updated1 = store.findById(poll1.getId()).orElseThrow();
            Poll updated2 = store.findById(poll2.getId()).orElseThrow();

            assertThat(updated1.votersFor(date("2026-04-19"))).contains("user-1");
            assertThat(updated1.votersFor(date("2026-04-20"))).isEmpty();
            assertThat(updated2.votersFor(date("2026-04-19"))).isEmpty();
            assertThat(updated2.votersFor(date("2026-04-20"))).contains("user-1");
        }
    }

    @Test
    void pollVoting_toggleVote_whenDateNotOnAnOpenPoll_isRejected() throws Exception {
        Path db = tempDir.resolve("unknown-date-vote.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-1", "creator-1", dates("2026-04-19"), null);

            // Deliberately on an *open* poll: the closed-poll guard short-circuits the date guard,
            // so only this case actually exercises isKnownPollDate returning false.
            assertThat(store.toggleVote(poll.getId(), date("2026-04-20"), "user-1")).isFalse();
            assertThat(store.findById(poll.getId()).orElseThrow().voters()).isEmpty();
        }
    }

    @Test
    void pollGuards_operations_whenMissingInvalidOrClosed_returnFailureWithoutThrowing() throws Exception {
        Path db = tempDir.resolve("guarded-ops.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", dates("2026-04-19"), null);
            store.closePoll(poll.getId());

            assertThat(store.toggleVote("missing", date("2026-04-19"), "u1")).isFalse();
            assertThat(store.toggleVote(poll.getId(), date("2026-04-19"), "u1")).isFalse();
            assertThat(store.toggleNone("missing", "u1")).isFalse();
            assertThat(store.toggleNone(poll.getId(), "u1")).isFalse();
            assertThat(store.toggleAll("missing", "u1")).isFalse();
            assertThat(store.toggleAll(poll.getId(), "u1")).isFalse();

            store.setMessageAndChannel("missing", "ch", "msg");
            store.setViewMode("missing", Poll.ViewMode.GRID);
            store.setReminderMessageIds("missing", List.of("rem"));
            store.markReadyNotified("missing", 1L, List.of());
            store.deletePoll("missing");
        }
    }

    // ---------------------------------------------------------------- reads

    @Test
    void pollReads_findById_whenCallerMutatesReturnedPoll_doesNotMutateStoredState() throws Exception {
        Path db = tempDir.resolve("detached-read.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll created = store.createPoll("channel", "creator", dates("2026-04-19"), null);
            String pollId = created.getId();

            Poll detached = store.findById(pollId).orElseThrow();
            detached.setClosed(true);
            detached.setMessageId("mutated-message");
            detached.addVote(date("2026-04-19"), "u1");

            Poll reRead = store.findById(pollId).orElseThrow();
            assertThat(reRead.isClosed()).isFalse();
            assertThat(reRead.getMessageId()).isNull();
            assertThat(reRead.votersFor(date("2026-04-19"))).doesNotContain("u1");
        }
    }

    @Test
    void pollReads_findById_whenPollAbsent_returnsEmpty() throws Exception {
        Path db = tempDir.resolve("not-found.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            assertThat(store.findById("non-existent-id")).isEmpty();
        }
    }

    @Test
    void pollReads_findByMessageId_locatesPollAndHandlesMissingOrNullIds() throws Exception {
        Path db = tempDir.resolve("find-by-message.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-1", "creator-1", dates("2026-04-19"), null);
            store.setMessageAndChannel(poll.getId(), "channel-1", "message-555");

            Optional<Poll> found = store.findByMessageId("message-555");
            assertThat(found).isPresent();
            assertThat(found.orElseThrow().getId()).isEqualTo(poll.getId());

            assertThat(store.findByMessageId("non-existent-message")).isEmpty();
            // A poll that was never posted has a null message id, so the lookup must not blow up.
            assertThat(store.findByMessageId(null)).isEmpty();
        }
    }

    @Test
    void pollReads_openPolls_whenMixedOpenAndClosedPresent_returnsOnlyOpenNewestFirst() throws Exception {
        Path db = tempDir.resolve("open-polls-order.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll oldestOpen = store.createPoll("channel-a", "creator-a", dates("2026-04-19"), null);
            Thread.sleep(2L);
            Poll closed = store.createPoll("channel-a", "creator-a", dates("2026-04-20"), null);
            Thread.sleep(2L);
            Poll newestOpen = store.createPoll("channel-a", "creator-a", dates("2026-04-21"), null);

            assertThat(store.closePoll(closed.getId())).isTrue();

            List<Poll> open = store.openPolls();
            assertThat(open).extracting(Poll::getId).containsExactly(newestOpen.getId(), oldestOpen.getId());
            assertThat(open).allMatch(p -> !p.isClosed());
        }
    }

    @Test
    void pollReads_allPolls_includesClosedPollsToo() throws Exception {
        Path db = tempDir.resolve("all-polls.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll open = store.createPoll("channel-1", "creator-1", dates("2026-04-19"), null);
            Poll closed = store.createPoll("channel-2", "creator-2", dates("2026-04-20"), null);
            store.closePoll(closed.getId());

            assertThat(store.allPolls())
                    .map(Poll::getId)
                    .containsExactlyInAnyOrder(open.getId(), closed.getId());
        }
    }

    @Test
    void pollReads_listPolls_whenDatabaseEmpty_returnsEmptyLists() throws Exception {
        Path db = tempDir.resolve("empty-list.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            assertThat(store.openPolls()).isEmpty();
            assertThat(store.allPolls()).isEmpty();
        }
    }

    @Test
    void pollReads_listPolls_whenPollHasNoVotes_hydratesEmptySelections() throws Exception {
        Path db = tempDir.resolve("list-no-votes.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            store.createPoll("channel-1", "creator-1", dates("2026-04-19", "2026-04-20"), null);

            List<Poll> openPolls = store.openPolls();
            assertThat(openPolls).hasSize(1);
            assertThat(openPolls.getFirst().votersFor(date("2026-04-19"))).isEmpty();
            assertThat(openPolls.getFirst().votersFor(date("2026-04-20"))).isEmpty();
        }
    }

    @Test
    void pollReads_findById_whenOptionalFieldsUnset_returnsNullsAndEmptyRoles() throws Exception {
        Path db = tempDir.resolve("null-fields.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-1", "creator-1", dates("2026-04-19"), null);

            Poll retrieved = store.findById(poll.getId()).orElseThrow();
            assertThat(retrieved.getMessageId()).isNull();
            assertThat(retrieved.getReminderMessageIds()).isEmpty();
            assertThat(retrieved.getReadyNotifiedAt()).isNull();
            assertThat(retrieved.getRoleIds()).isEmpty();
        }
    }

    // ---------------------------------------------------------------- persistence edge cases

    @Test
    void pollPersistence_setReminderMessageIds_whenCleared_persistsNothingAcrossReload() throws Exception {
        Path db = tempDir.resolve("reminder-null.db");
        String pollId;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", dates("2026-04-19"), null);
            pollId = poll.getId();
            store.setReminderMessageIds(pollId, List.of("rem-1"));
            assertThat(store.findById(pollId).orElseThrow().getReminderMessageIds()).containsExactly("rem-1");
            store.setReminderMessageIds(pollId, List.of());
        }

        try (PollStore reloaded = new PollStore(new ObjectMapper(), db)) {
            assertThat(reloaded.findById(pollId).orElseThrow().getReminderMessageIds()).isEmpty();
        }
    }

    @Test
    void pollHydration_reload_whenRolesJsonInvalid_ignoresInvalidRolesSafely() throws Exception {
        Path db = tempDir.resolve("invalid-roles.db");
        String pollId;
        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", dates("2026-04-19"), Set.of("r1"));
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
    void pollDeletion_deletePoll_removesPollAndItsVotes() throws Exception {
        Path db = tempDir.resolve("delete-poll.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-1", "creator-1", dates("2026-04-19"), null);
            store.toggleVote(poll.getId(), date("2026-04-19"), "user-1");

            store.deletePoll(poll.getId());

            assertThat(store.findById(poll.getId())).isEmpty();
        }
    }

    // ---------------------------------------------------------------- channel config

    @Test
    void channelConfig_setUpdateShowClear_supportsFullRoundTrip() throws Exception {
        Path db = tempDir.resolve("channel-config.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            assertThat(store.getChannelConfig("c1", ChannelConfigKeys.REMINDERS_ENABLED)).isEmpty();

            store.setChannelConfig("c1", ChannelConfigKeys.REMINDERS_ENABLED, "true");
            assertThat(store.getChannelConfig("c1", ChannelConfigKeys.REMINDERS_ENABLED)).contains("true");

            store.setChannelConfig("c1", ChannelConfigKeys.REMINDERS_ENABLED, "false");
            assertThat(store.getChannelConfig("c1", ChannelConfigKeys.REMINDERS_ENABLED)).contains("false");

            store.clearChannelConfig("c1", ChannelConfigKeys.REMINDERS_ENABLED);
            assertThat(store.getChannelConfig("c1", ChannelConfigKeys.REMINDERS_ENABLED)).isEmpty();
        }
    }

    @Test
    void channelConfig_multipleKeys_areStoredIndependently() throws Exception {
        Path db = tempDir.resolve("channel-config-multi.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            store.setChannelConfig("channel-1", ChannelConfigKeys.REMINDERS_ENABLED, "true");
            store.setChannelConfig("channel-1", ChannelConfigKeys.REMINDERS_INTERVAL_HOURS, "24");
            store.setChannelConfig("channel-1", ChannelConfigKeys.READY_ENABLED, "false");

            assertThat(store.getChannelConfig("channel-1", ChannelConfigKeys.REMINDERS_ENABLED)).contains("true");
            assertThat(store.getChannelConfig("channel-1", ChannelConfigKeys.REMINDERS_INTERVAL_HOURS)).contains("24");
            assertThat(store.getChannelConfig("channel-1", ChannelConfigKeys.READY_ENABLED)).contains("false");
            assertThat(store.getChannelConfig("channel-1", "unset-key")).isEmpty();
        }
    }

    @Test
    void channelConfig_methods_whenConnectionClosed_swallowFailures() throws Exception {
        Path db = tempDir.resolve("closed-connection.db");
        PollStore store = new PollStore(new ObjectMapper(), db);
        store.close();

        // Methods should swallow SQL failures and stay non-throwing even on closed connection.
        assertThat(store.getChannelConfig("c1", ChannelConfigKeys.DEFAULT_ROLE)).isEmpty();
        store.setChannelConfig("c1", ChannelConfigKeys.DEFAULT_ROLE, "x");
        store.clearChannelConfig("c1", ChannelConfigKeys.DEFAULT_ROLE);
        store.close();
    }

    // ---------------------------------------------------------------- volume

    @Test
    void pollLoad_whenManyPollsAndVotesStored_hydratesThemAll() throws Exception {
        Path db = tempDir.resolve("large-dataset.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-1", "creator-1",
                    dates("2026-04-01", "2026-04-02", "2026-04-03", "2026-04-04", "2026-04-05"), null);

            for (int i = 0; i < 50; i++) {
                for (LocalDate date : dates("2026-04-01", "2026-04-02", "2026-04-03")) {
                    store.toggleVote(poll.getId(), date, "user-" + i);
                }
            }

            for (int i = 0; i < 29; i++) {
                store.createPoll("channel-" + i, "creator-" + i, dates("2026-04-19"), null);
            }

            Poll retrieved = store.findById(poll.getId()).orElseThrow();
            assertThat(retrieved.votersFor(date("2026-04-01"))).hasSize(50);
            assertThat(retrieved.votersFor(date("2026-04-02"))).hasSize(50);
            assertThat(retrieved.votersFor(date("2026-04-03"))).hasSize(50);
            assertThat(retrieved.votersFor(date("2026-04-04"))).isEmpty();
            assertThat(store.allPolls()).hasSize(30);
        }
    }

    // ---------------------------------------------------------------- list hydration

    @Test
    void pollLoad_openPolls_whenSeveralPollsStored_hydratesDatesVotesAndPerPollMetadata() throws Exception {
        Path db = tempDir.resolve("open-polls-hydration.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll grid = store.createPoll("channel-grid", "creator", dates("2026-04-19", "2026-04-20"), Set.of("r1"));
            Poll list = store.createPoll("channel-list", "creator", dates("2026-05-01"), null);

            store.setViewMode(grid.getId(), Poll.ViewMode.GRID);
            store.toggleVote(grid.getId(), date("2026-04-19"), "voter-1");
            store.toggleVote(grid.getId(), date("2026-04-19"), "voter-2");
            store.toggleVote(list.getId(), date("2026-05-01"), "voter-3");
            // Set after voting: a vote resets this marker.
            store.markReadyNotified(grid.getId(), 7777L, List.of());

            Poll loadedGrid = byId(store.openPolls(), grid.getId());
            Poll loadedList = byId(store.openPolls(), list.getId());

            assertThat(loadedGrid.getViewMode()).isEqualTo(Poll.ViewMode.GRID);
            assertThat(loadedGrid.getReadyNotifiedAt()).isEqualTo(7777L);
            assertThat(loadedGrid.getDates()).containsExactly(date("2026-04-19"), date("2026-04-20"));
            assertThat(loadedGrid.votersFor(date("2026-04-19"))).containsExactlyInAnyOrder("voter-1", "voter-2");
            assertThat(loadedGrid.getRoleIds()).containsExactly("r1");

            // The second poll matters: loading two at once is what exercises the multi-id parameter binding.
            assertThat(loadedList.getViewMode()).isEqualTo(Poll.ViewMode.LIST);
            assertThat(loadedList.getReadyNotifiedAt()).isNull();
            assertThat(loadedList.getDates()).containsExactly(date("2026-05-01"));
            assertThat(loadedList.votersFor(date("2026-05-01"))).containsExactly("voter-3");
        }
    }

    // ---------------------------------------------------------------- ready-notification state

    @Test
    void readyNotification_markReadyNotified_whenReloaded_keepsTimestampAndCommonDates() throws Exception {
        Path db = tempDir.resolve("ready-mark.db");
        String pollId;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            pollId = store.createPoll("channel", "creator", dates("2026-04-19", "2026-04-20"), null).getId();
            store.markReadyNotified(pollId, 4242L, dates("2026-04-20"));

            Poll found = store.findById(pollId).orElseThrow();
            assertThat(found.getReadyNotifiedAt()).isEqualTo(4242L);
            assertThat(found.getReadyNotifiedDates()).containsExactly(date("2026-04-20"));
        }

        try (PollStore reloaded = new PollStore(new ObjectMapper(), db)) {
            Poll listed = byId(reloaded.openPolls(), pollId);
            assertThat(listed.getReadyNotifiedAt()).isEqualTo(4242L);
            assertThat(listed.getReadyNotifiedDates()).containsExactly(date("2026-04-20"));
        }
    }

    @Test
    void readyNotification_newPoll_hasNoNotifiedDates() throws Exception {
        try (PollStore store = new PollStore(new ObjectMapper(), tempDir.resolve("ready-fresh.db"))) {
            String pollId = store.createPoll("channel", "creator", dates("2026-04-19"), null).getId();

            assertThat(store.findById(pollId).orElseThrow().getReadyNotifiedDates()).isNull();
            assertThat(byId(store.openPolls(), pollId).getReadyNotifiedDates()).isNull();
        }
    }

    /**
     * Whether a vote edit is worth a fresh "all set" message is decided by comparing the common dates
     * against the ones the creator was told about, so the store must not wipe that record on each vote.
     */
    @Test
    void readyNotification_toggleVote_whenVoteChanges_keepsTheReadyNotificationRecord() throws Exception {
        try (PollStore store = new PollStore(new ObjectMapper(), tempDir.resolve("ready-keep-toggle-vote.db"))) {
            Poll poll = store.createPoll("channel", "creator", dates("2026-01-01", "2026-01-02"), Set.of());
            store.toggleVote(poll.getId(), date("2026-01-01"), "u1");
            store.markReadyNotified(poll.getId(), 123L, dates("2026-01-01"));

            assertThat(store.toggleVote(poll.getId(), date("2026-01-02"), "u1")).isTrue();

            Poll reloaded = store.findById(poll.getId()).orElseThrow();
            assertThat(reloaded.getReadyNotifiedAt()).isEqualTo(123L);
            assertThat(reloaded.getReadyNotifiedDates()).containsExactly(date("2026-01-01"));
        }
    }

    @Test
    void readyNotification_toggleAll_whenSelectionChanges_keepsTheReadyNotificationRecord() throws Exception {
        try (PollStore store = new PollStore(new ObjectMapper(), tempDir.resolve("ready-keep-toggle-all.db"))) {
            Poll poll = store.createPoll("channel", "creator", dates("2026-04-19", "2026-04-20"), null);
            store.markReadyNotified(poll.getId(), 4242L, List.of());

            assertThat(store.toggleAll(poll.getId(), "u1")).isTrue();

            assertThat(store.findById(poll.getId()).orElseThrow().getReadyNotifiedAt()).isEqualTo(4242L);
        }
    }

    @Test
    void readyNotification_whenStoredDatesAreNotValidJson_loadsThemAsUnknown() throws Exception {
        Path db = tempDir.resolve("ready-bad-json.db");
        String pollId;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            pollId = store.createPoll("channel", "creator", dates("2026-04-19"), null).getId();
            store.markReadyNotified(pollId, 4242L, dates("2026-04-19"));
        }

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement stmt = conn.createStatement()) {
            stmt.execute("UPDATE polls SET ready_notified_dates = 'not json' WHERE id = '" + pollId + "'");
        }

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            assertThat(store.findById(pollId).orElseThrow().getReadyNotifiedDates()).isNull();
            assertThat(byId(store.openPolls(), pollId).getReadyNotifiedDates()).isNull();
        }
    }

    // ---------------------------------------------------------------- vote guards

    @Test
    void voting_toggleVote_whenPollUnknown_returnsFalseWithoutTouchingAnything() throws Exception {
        Path db = tempDir.resolve("toggle-unknown-poll.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            assertThat(store.toggleVote("no-such-poll", date("2026-04-19"), "u1")).isFalse();
            assertThat(store.toggleAll("no-such-poll", "u1")).isFalse();
        }
    }

    /**
     * Legacy databases can hold votes for dates that were never in poll_dates. A date is "known" if
     * either table mentions it, so those stranded votes stay removable instead of being stuck forever.
     */
    @Test
    void voting_toggleVote_whenDateOnlyExistsAsAnOrphanVote_stillLetsTheVoterWithdraw() throws Exception {
        Path db = tempDir.resolve("orphan-vote-date.db");
        String pollId;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            pollId = store.createPoll("channel", "creator", dates("2026-04-19"), null).getId();
        }

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement stmt = conn.createStatement()) {
            stmt.execute("INSERT INTO poll_votes(poll_id, date, user_id) VALUES ('" + pollId + "', '2026-05-05', 'u2')");
        }

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            assertThat(store.findById(pollId).orElseThrow().votersFor(date("2026-05-05"))).contains("u2");

            assertThat(store.toggleVote(pollId, date("2026-05-05"), "u2")).isTrue();
            assertThat(store.findById(pollId).orElseThrow().votersFor(date("2026-05-05"))).isEmpty();

            assertThat(store.toggleVote(pollId, date("2026-06-01"), "u1")).isFalse();
        }
    }

    @Test
    void pollLoad_openPolls_whenVoteRefersToAnUnlistedDate_stillSurfacesThatVote() throws Exception {
        Path db = tempDir.resolve("orphan-vote-listing.db");
        String pollId;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            pollId = store.createPoll("channel", "creator", dates("2026-04-19"), null).getId();
        }

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement stmt = conn.createStatement()) {
            stmt.execute("INSERT INTO poll_votes(poll_id, date, user_id) VALUES ('" + pollId + "', '2026-05-05', 'u2')");
        }

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll loaded = byId(store.openPolls(), pollId);

            assertThat(loaded.getDates()).containsExactly(date("2026-04-19"));
            assertThat(loaded.votersFor(date("2026-05-05"))).containsExactly("u2");
            assertThat(loaded.voters()).contains("u2");
        }
    }

    // ---------------------------------------------------------------- transactions

    @Test
    void transaction_inTransaction_whenOperationThrows_rollsBackEverythingItHadAlreadyWritten() throws Exception {
        Path db = tempDir.resolve("rollback.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", dates("2026-04-19"), null);

            try {
                store.inTransaction(() -> {
                    store.markReadyNotified(poll.getId(), 4242L, List.of());
                    store.setMessageAndChannel(poll.getId(), "channel-2", "message-1");
                    throw new IllegalStateException("boom");
                });
                throw new AssertionError("inTransaction should propagate the failure");
            } catch (IllegalStateException expected) {
                assertThat(expected).hasMessage("boom");
            }

            Poll reloaded = store.findById(poll.getId()).orElseThrow();
            assertThat(reloaded.getReadyNotifiedAt()).isNull();
            assertThat(reloaded.getMessageId()).isNull();
            assertThat(reloaded.getChannelId()).isEqualTo("channel");
        }
    }

    @Test
    void transaction_inTransaction_whenOperationSucceeds_persistsEveryWrite() throws Exception {
        Path db = tempDir.resolve("commit.db");
        String pollId;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            pollId = store.createPoll("channel", "creator", dates("2026-04-19"), null).getId();

            store.inTransaction(() -> {
                store.markReadyNotified(pollId, 4242L, List.of());
                store.setMessageAndChannel(pollId, "channel-2", "message-1");
            });
        }

        try (PollStore reloaded = new PollStore(new ObjectMapper(), db)) {
            Poll poll = reloaded.findById(pollId).orElseThrow();
            assertThat(poll.getReadyNotifiedAt()).isEqualTo(4242L);
            assertThat(poll.getMessageId()).isEqualTo("message-1");
        }
    }

    /**
     * SQLite has no nested transactions, so an inner {@code inTransaction} must leave commit and
     * rollback to whichever call actually opened the transaction - otherwise a failing inner block
     * would roll back writes the outer block still intends to keep.
     */
    @Test
    void transaction_inTransaction_whenNestedOperationThrows_defersRollbackToTheOuterTransaction() throws Exception {
        Path db = tempDir.resolve("nested-rollback.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            String pollId = store.createPoll("channel", "creator", dates("2026-04-19"), null).getId();

            store.inTransaction(() -> {
                store.markReadyNotified(pollId, 4242L, List.of());

                assertThatThrownBy(() -> store.inTransaction(() -> {
                    throw new IllegalStateException("inner boom");
                })).isInstanceOf(IllegalStateException.class).hasMessage("inner boom");
            });

            // The inner failure was swallowed by the test, so the outer transaction committed.
            assertThat(store.findById(pollId).orElseThrow().getReadyNotifiedAt()).isEqualTo(4242L);
        }
    }

    // ---------------------------------------------------------------- failure tolerance

    @Test
    void pollLoad_readMethods_whenConnectionClosed_returnEmptyResultsInsteadOfThrowing() throws Exception {
        Path db = tempDir.resolve("closed-reads.db");
        PollStore store = new PollStore(new ObjectMapper(), db);
        String pollId = store.createPoll("channel", "creator", dates("2026-04-19"), null).getId();
        store.setMessageAndChannel(pollId, "channel", "message-1");
        store.close();

        assertThat(store.findById(pollId)).isEmpty();
        assertThat(store.findByMessageId("message-1")).isEmpty();
        assertThat(store.openPolls()).isEmpty();
        assertThat(store.allPolls()).isEmpty();
    }

    @Test
    void pollLoad_openPolls_whenRelatedTablesMissing_stillReturnsThePollsWithoutDatesOrVotes() throws Exception {
        Path db = tempDir.resolve("missing-child-tables.db");
        String pollId;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            pollId = store.createPoll("channel", "creator", dates("2026-04-19"), null).getId();
            store.toggleVote(pollId, date("2026-04-19"), "u1");

            try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
                 Statement stmt = conn.createStatement()) {
                stmt.execute("DROP TABLE poll_votes");
                stmt.execute("DROP TABLE poll_dates");
            }

            Poll loaded = byId(store.openPolls(), pollId);

            assertThat(loaded.getDates()).isEmpty();
            assertThat(loaded.getNoneVoters()).isEmpty();
        }
    }

    // ---------------------------------------------------------------- roles column

    @Test
    void pollLoad_openPolls_whenRolesColumnBlankOrEmptyOrCorrupt_treatsPollAsUnscoped() throws Exception {
        Path db = tempDir.resolve("roles-parsing.db");
        String blankId;
        String emptyId;
        String corruptId;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            blankId = store.createPoll("channel", "creator", dates("2026-04-19"), Set.of("r1")).getId();
            emptyId = store.createPoll("channel", "creator", dates("2026-04-19"), Set.of("r1")).getId();
            corruptId = store.createPoll("channel", "creator", dates("2026-04-19"), Set.of("r1")).getId();
        }

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement stmt = conn.createStatement()) {
            stmt.execute("UPDATE polls SET roles = '   ' WHERE id = '" + blankId + "'");
            stmt.execute("UPDATE polls SET roles = '[]' WHERE id = '" + emptyId + "'");
            stmt.execute("UPDATE polls SET roles = 'not json' WHERE id = '" + corruptId + "'");
        }

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            List<Poll> polls = store.openPolls();

            assertThat(byId(polls, blankId).getRoleIds()).isEmpty();
            assertThat(byId(polls, emptyId).getRoleIds()).isEmpty();
            assertThat(byId(polls, corruptId).getRoleIds()).isEmpty();
        }
    }

    @Test
    void voting_toggle_whenPollClosed_isRejected() throws Exception {
        Path db = tempDir.resolve("closed-poll-voting.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel", "creator", dates("2026-04-19"), null);
            assertThat(store.closePoll(poll.getId())).isTrue();

            assertThat(store.toggleVote(poll.getId(), date("2026-04-19"), "u1")).isFalse();
            assertThat(store.toggleAll(poll.getId(), "u1")).isFalse();
        }
    }

    /**
     * Nested calls must not commit or roll back at the inner level; only the outermost call owns the
     * transaction boundary it opened.
     */
    @Test
    void transaction_inTransaction_whenNested_leavesTheBoundaryToTheOutermostCall() throws Exception {
        Path db = tempDir.resolve("nested-transaction.db");
        String pollId;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            pollId = store.createPoll("channel", "creator", dates("2026-04-19"), null).getId();

            store.inTransaction(() -> store.inTransaction(() -> store.markReadyNotified(pollId, 4242L, List.of())));
            assertThat(store.findById(pollId).orElseThrow().getReadyNotifiedAt()).isEqualTo(4242L);

            try {
                store.inTransaction(() -> {
                    store.inTransaction(() -> store.markReadyNotified(pollId, 9999L, List.of()));
                    throw new IllegalStateException("outer boom");
                });
                throw new AssertionError("inTransaction should propagate the failure");
            } catch (IllegalStateException expected) {
                assertThat(expected).hasMessage("outer boom");
            }

            assertThat(store.findById(pollId).orElseThrow().getReadyNotifiedAt()).isEqualTo(4242L);
        }
    }

    private static Poll byId(List<Poll> polls, String pollId) {
        return polls.stream()
                .filter(poll -> poll.getId().equals(pollId))
                .findFirst()
                .orElseThrow(() -> new AssertionError("poll " + pollId + " missing from " + polls.size() + " loaded polls"));
    }

    // ---------------------------------------------------------------- guild and reminder time

    @Test
    void pollLifecycle_createPoll_whenGuildGiven_persistsItForEveryWayOfLoadingThePoll() throws Exception {
        Path db = tempDir.resolve("guild.db");
        String inGuild;
        String outsideGuild;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll created = store.createPoll("channel-1", "guild-1", "creator", dates("2026-04-19"), null);
            assertThat(created.getGuildId()).isEqualTo("guild-1");
            inGuild = created.getId();
            outsideGuild = store.createPoll("channel-2", "creator", dates("2026-04-19"), null).getId();
        }

        try (PollStore reloaded = new PollStore(new ObjectMapper(), db)) {
            assertThat(reloaded.findById(inGuild).orElseThrow().getGuildId()).isEqualTo("guild-1");
            assertThat(reloaded.findById(outsideGuild).orElseThrow().getGuildId()).isNull();
            assertThat(reloaded.openPolls()).filteredOn(poll -> poll.getId().equals(inGuild))
                    .extracting(Poll::getGuildId).containsExactly("guild-1");
            assertThat(reloaded.openPolls()).filteredOn(poll -> poll.getId().equals(outsideGuild))
                    .extracting(Poll::getGuildId).containsOnlyNulls();
        }
    }

    @Test
    void pollLifecycle_setGuildId_assignsTheGuildToAnExistingPoll() throws Exception {
        try (PollStore store = new PollStore(new ObjectMapper(), tempDir.resolve("set-guild.db"))) {
            Poll poll = store.createPoll("channel-1", "creator", dates("2026-04-19"), null);
            Poll untouched = store.createPoll("channel-1", "creator", dates("2026-04-19"), null);

            store.setGuildId(poll.getId(), "guild-9");

            assertThat(store.findById(poll.getId()).orElseThrow().getGuildId()).isEqualTo("guild-9");
            assertThat(store.findById(untouched.getId()).orElseThrow().getGuildId()).isNull();
        }
    }

    @Test
    void pollLifecycle_pollScopedToTheRoleWithTheIdOfItsGuild_isReadWithoutRoleOnceTheGuildIsKnown() throws Exception {
        try (PollStore store = new PollStore(new ObjectMapper(), tempDir.resolve("everyone.db"))) {
            Poll everyone = store.createPoll("channel-1", "creator", dates("2026-04-19"), Set.of("guild-9"));
            Poll realRole = store.createPoll("channel-1", "guild-9", "creator", dates("2026-04-19"), Set.of("role-1"));
            Poll everyoneAmongOthers = store.createPoll("channel-1", "guild-9", "creator", dates("2026-04-19"), new LinkedHashSet<>(List.of("guild-9", "role-1")));

            assertThat(store.findById(everyone.getId()).orElseThrow().getRoleIds())
                    .as("without a guild on record the id cannot be told from a role").containsExactly("guild-9");
            store.setGuildId(everyone.getId(), "guild-9");

            assertThat(store.findById(everyone.getId()).orElseThrow().getRoleIds()).isEmpty();
            assertThat(store.findById(realRole.getId()).orElseThrow().getRoleIds()).containsExactly("role-1");
            assertThat(store.findById(everyoneAmongOthers.getId()).orElseThrow().getRoleIds()).containsExactly("guild-9", "role-1");
        }
    }

    @Test
    void pollLifecycle_setLastRemindedAt_isKeptPerPollForEveryWayOfLoadingIt() throws Exception {
        try (PollStore store = new PollStore(new ObjectMapper(), tempDir.resolve("reminded.db"))) {
            Poll reminded = store.createPoll("channel-1", "creator", dates("2026-04-19"), null);
            Poll neverReminded = store.createPoll("channel-1", "creator", dates("2026-04-19"), null);
            assertThat(reminded.getLastRemindedAt()).isNull();

            store.setLastRemindedAt(reminded.getId(), 1_700_000_000_000L);

            assertThat(store.findById(reminded.getId()).orElseThrow().getLastRemindedAt()).isEqualTo(1_700_000_000_000L);
            assertThat(store.findById(neverReminded.getId()).orElseThrow().getLastRemindedAt()).isNull();
            assertThat(store.openPolls()).filteredOn(poll -> poll.getId().equals(reminded.getId()))
                    .extracting(Poll::getLastRemindedAt).containsExactly(1_700_000_000_000L);
            assertThat(store.openPolls()).filteredOn(poll -> poll.getId().equals(neverReminded.getId()))
                    .extracting(Poll::getLastRemindedAt).containsOnlyNulls();
        }
    }

    /** Settings belong to a channel; two channels never see each other's values. */
    @Test
    void channelConfig_isKeptPerChannel() throws Exception {
        try (PollStore store = new PollStore(new ObjectMapper(), tempDir.resolve("config-per-channel.db"))) {
            store.setChannelConfig("channel-1", ChannelConfigKeys.READY_ENABLED, "false");
            store.setChannelConfig("channel-2", ChannelConfigKeys.READY_ENABLED, "true");
            store.setChannelConfig("channel-1", ChannelConfigKeys.READY_ENABLED, "true");
            store.clearChannelConfig("channel-2", ChannelConfigKeys.READY_ENABLED);

            assertThat(store.getChannelConfig("channel-1", ChannelConfigKeys.READY_ENABLED)).contains("true");
            assertThat(store.getChannelConfig("channel-2", ChannelConfigKeys.READY_ENABLED)).isEmpty();
        }
    }

    // ---------------------------------------------------------------- known issues

    @Test
    @Disabled("Known issue: a database path without a directory part (WHEN_DB_PATH=when.db) fails with a NullPointerException")
    void dbInit_constructor_whenPathHasNoDirectory_opensInTheWorkingDirectory() throws Exception {
        Path bare = Path.of("poll-store-test-bare-filename.db");
        try {
            assertThatCode(() -> new PollStore(new ObjectMapper(), bare).close()).doesNotThrowAnyException();
        } finally {
            Files.deleteIfExists(bare);
            Files.deleteIfExists(Path.of(bare + "-wal"));
            Files.deleteIfExists(Path.of(bare + "-shm"));
        }
    }

    @Test
    @Disabled("Known issue: createPoll writes the poll and its dates in separate transactions, so a failure in between leaves an orphan")
    void pollLifecycle_createPoll_whenItFailsHalfway_leavesNothingBehind() throws Exception {
        try (PollStore store = new PollStore(new ObjectMapper(), tempDir.resolve("atomic-create.db"))) {
            // Any failure after the first INSERT will do; a repeated date is the easiest to provoke.
            assertThatThrownBy(() -> store.createPoll("channel-1", "creator", dates("2031-01-01", "2031-01-01"), null))
                    .isInstanceOf(Exception.class);

            assertThat(store.allPolls()).isEmpty();
        }
    }
}
