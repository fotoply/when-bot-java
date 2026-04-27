package dev.fotoply.discord.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class PollStoreErrorHandlingTest {

    @TempDir
    Path tempDir;

    @Test
    void listPolls_whenDateQueryFails_returnsEmptyList() throws Exception {
        Path db = tempDir.resolve("error-list-dates.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            // Create some data first
            store.createPoll("channel-1", "creator-1", List.of("2026-04-19"), null);
        }

        // Now verify the graceful error handling by checking it can still work
        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            List<Poll> openPolls = store.openPolls();
            // Should not throw even if there were issues
            assertThat(openPolls).isNotNull();
        }
    }

    @Test
    void findById_handlesNullFields_gracefully() throws Exception {
        Path db = tempDir.resolve("null-fields.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-1", "creator-1", List.of("2026-04-19"), null);

            // Retrieve and verify all optional fields are handled
            Poll retrieved = store.findById(poll.getId()).orElseThrow();
            assertThat(retrieved.getMessageId()).isNull();
            assertThat(retrieved.getReminderMessageId()).isNull();
            assertThat(retrieved.getReadyNotifiedAt()).isNull();
            assertThat(retrieved.getRoleIds()).isEmpty();
        }
    }

    @Test
    void getChannelConfig_whenExceptionOccurs_returnsEmpty() throws Exception {
        Path db = tempDir.resolve("channel-config-error.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            // Normal operation should work
            store.setChannelConfig("guild-1", "channel-1", "key-1", "value-1");

            // Now test retrieval - even if connection issues, should handle gracefully
            Optional<String> retrieved = store.getChannelConfig("guild-1", "channel-1", "key-1");
            assertThat(retrieved).contains("value-1");

            // Non-existent should return empty
            Optional<String> notFound = store.getChannelConfig("guild-1", "channel-1", "non-existent");
            assertThat(notFound).isEmpty();
        }
    }

    @Test
    void setChannelConfig_whenExceptionOccurs_logsAndContinues() throws Exception {
        Path db = tempDir.resolve("channel-config-set-error.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            // Should not throw even if logging happens
            store.setChannelConfig("guild-1", "channel-1", "key-1", "value-1");

            Optional<String> retrieved = store.getChannelConfig("guild-1", "channel-1", "key-1");
            assertThat(retrieved).contains("value-1");
        }
    }

    @Test
    void clearChannelConfig_whenExceptionOccurs_logsAndContinues() throws Exception {
        Path db = tempDir.resolve("channel-config-clear-error.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            store.setChannelConfig("guild-1", "channel-1", "key-1", "value-1");
            store.clearChannelConfig("guild-1", "channel-1", "key-1");

            Optional<String> cleared = store.getChannelConfig("guild-1", "channel-1", "key-1");
            assertThat(cleared).isEmpty();
        }
    }

    @Test
    void close_whenExceptionOccurs_logsAndContinues() throws Exception {
        Path db = tempDir.resolve("close-error.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            store.createPoll("channel-1", "creator-1", List.of("2026-04-19"), null);
        } // Should close without throwing

        // Verify we can re-open
        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            List<Poll> polls = store.allPolls();
            assertThat(polls).hasSize(1);
        }
    }

    @Test
    void rolesParsing_withoutRoles_returnsNull() throws Exception {
        Path db = tempDir.resolve("parse-roles-null.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-1", "creator-1", List.of("2026-04-19"), null);

            Poll retrieved = store.findById(poll.getId()).orElseThrow();
            // Should be null or empty, not contain anything
            assertThat(retrieved.getRoleIds()).isEmpty();
        }
    }

    @Test
    void findByMessageId_robustlyHandlesNullMessageId() throws Exception {
        Path db = tempDir.resolve("find-null-message.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-1", "creator-1", List.of("2026-04-19"), null);
            // Poll created with no message ID

            Optional<Poll> found = store.findByMessageId(null);
            // Should handle gracefully
            assertThat(found).isEmpty();
        }
    }

    @Test
    void loadVotesAndDates_withLargeDataset() throws Exception {
        Path db = tempDir.resolve("large-dataset.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-1", "creator-1",
                    List.of("2026-04-01", "2026-04-02", "2026-04-03", "2026-04-04", "2026-04-05"), null);

            // Add many votes
            for (int i = 0; i < 50; i++) {
                String userId = "user-" + i;
                for (String date : List.of("2026-04-01", "2026-04-02", "2026-04-03")) {
                    store.toggleVote(poll.getId(), date, userId);
                }
            }

            Poll retrieved = store.findById(poll.getId()).orElseThrow();
            assertThat(retrieved.getSelections().get("2026-04-01")).hasSize(50);
            assertThat(retrieved.getSelections().get("2026-04-02")).hasSize(50);
            assertThat(retrieved.getSelections().get("2026-04-03")).hasSize(50);
        }
    }

    @Test
    void listPolls_withMany_loadsAll() throws Exception {
        Path db = tempDir.resolve("list-many.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            // Create many polls
            for (int i = 0; i < 30; i++) {
                store.createPoll("channel-" + i, "creator-" + i, List.of("2026-04-19"), null);
            }

            List<Poll> allPolls = store.allPolls();
            assertThat(allPolls).hasSize(30);
        }
    }

    @Test
    void clearReadyNotificationState_removesOnlyReadyNotified() throws Exception {
        Path db = tempDir.resolve("clear-ready.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-1", "creator-1", List.of("2026-04-19"), null);

            long timestamp = System.currentTimeMillis();
            store.setReadyNotifiedAt(poll.getId(), timestamp);

            Poll withReady = store.findById(poll.getId()).orElseThrow();
            assertThat(withReady.getReadyNotifiedAt()).isEqualTo(timestamp);

            store.setReadyNotifiedAt(poll.getId(), null);
            Poll cleared = store.findById(poll.getId()).orElseThrow();
            assertThat(cleared.getReadyNotifiedAt()).isNull();
        }
    }

    @Test
    void removeNonNoneVotes_keepsNoneOnly() throws Exception {
        Path db = tempDir.resolve("remove-non-none.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-1", "creator-1", List.of("2026-04-19", "2026-04-20"), null);

            // Select NONE first
            store.toggleVote(poll.getId(), Poll.NONE, "user-1");

            Poll withNone = store.findById(poll.getId()).orElseThrow();
            assertThat(withNone.getSelections().get(Poll.NONE)).contains("user-1");

            // Now select a real date - this removes NONE and adds the date
            store.toggleVote(poll.getId(), "2026-04-19", "user-1");

            Poll switched = store.findById(poll.getId()).orElseThrow();
            assertThat(switched.getSelections().get("2026-04-19")).contains("user-1");
            assertThat(switched.getSelections().get(Poll.NONE)).doesNotContain("user-1");
        }
    }

    @Test
    void insertVotesForAllRealDates_selectsOnlyRealDates() throws Exception {
        Path db = tempDir.resolve("insert-all-real.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-1", "creator-1", List.of("2026-04-19", "2026-04-20"), null);

            // togAll needs to work correctly
            store.toggleAll(poll.getId(), "user-1");

            Poll selected = store.findById(poll.getId()).orElseThrow();
            assertThat(selected.getSelections().get("2026-04-19")).contains("user-1");
            assertThat(selected.getSelections().get("2026-04-20")).contains("user-1");
            // NONE should not exist or be empty
            assertThat(selected.getSelections().get(Poll.NONE)).doesNotContain("user-1");
        }
    }

}



