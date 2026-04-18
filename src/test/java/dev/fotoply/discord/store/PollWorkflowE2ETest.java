package dev.fotoply.discord.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class PollWorkflowE2ETest {

    @TempDir
    Path tempDir;

    @Test
    void pollWorkflow_createVoteCloseReopenReload_whenRealisticFlowExecuted_persistsExpectedState() throws Exception {
        Path db = tempDir.resolve("workflow.db");
        String pollId;

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-a", "creator-a", List.of("2026-04-19", "2026-04-20"), Set.of("role-1"));
            pollId = poll.getId();

            assertThat(store.toggleVote(pollId, "2026-04-19", "u1")).isTrue();
            assertThat(store.toggleVote(pollId, Poll.NONE, "u2")).isTrue();
            assertThat(store.toggleVote(pollId, "2026-04-20", "u2")).isTrue();

            store.setMessageAndChannel(pollId, "channel-b", "message-1");
            assertThat(store.closePoll(pollId)).isTrue();
            assertThat(store.toggleVote(pollId, "2026-04-19", "u3")).isFalse();
            assertThat(store.reopenPoll(pollId)).isTrue();
            assertThat(store.toggleAll(pollId, "u3")).isTrue();
            store.persistPollSnapshot(pollId);
        }

        try (PollStore reloaded = new PollStore(new ObjectMapper(), db)) {
            Poll hydrated = reloaded.findById(pollId).orElseThrow();

            assertThat(hydrated.isClosed()).isFalse();
            assertThat(hydrated.getChannelId()).isEqualTo("channel-b");
            assertThat(hydrated.getMessageId()).isEqualTo("message-1");
            assertThat(hydrated.getRoleIds()).containsExactly("role-1");
            assertThat(hydrated.getSelections().get("2026-04-19")).contains("u1", "u3");
            assertThat(hydrated.getSelections().get("2026-04-20")).contains("u2", "u3");
            assertThat(hydrated.getSelections().get(Poll.NONE)).doesNotContain("u2", "u3");
        }
    }

    @Test
    void pollWorkflow_toggleAll_whenUserPreviouslySelectedNone_clearsNoneAndThenTogglesBackOff() throws Exception {
        Path db = tempDir.resolve("toggle-all-workflow.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.createPoll("channel-a", "creator-a", List.of("2026-04-19", "2026-04-20", "2026-04-21"), null);

            assertThat(store.toggleVote(poll.getId(), Poll.NONE, "u1")).isTrue();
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
    void pollWorkflow_openPolls_whenMixedOpenAndClosedPresent_returnsOnlyOpenNewestFirst() throws Exception {
        Path db = tempDir.resolve("open-polls-order.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll oldestOpen = store.createPoll("channel-a", "creator-a", List.of("2026-04-19"), null);
            Thread.sleep(2L);
            Poll closed = store.createPoll("channel-a", "creator-a", List.of("2026-04-20"), null);
            Thread.sleep(2L);
            Poll newestOpen = store.createPoll("channel-a", "creator-a", List.of("2026-04-21"), null);

            assertThat(store.closePoll(closed.getId())).isTrue();

            List<Poll> open = store.openPolls();
            assertThat(open).extracting(Poll::getId).containsExactly(newestOpen.getId(), oldestOpen.getId());
            assertThat(open).allMatch(p -> !p.isClosed());
        }
    }
}

