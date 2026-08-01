package dev.fotoply.discord.util;

import dev.fotoply.discord.store.Poll;
import discord4j.core.object.component.ActionRow;
import discord4j.core.spec.MessageCreateFields;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PollRenderTest {

    @Test
    void gridRender_buildGridImageFile_whenViewModeGrid_buildsAttachment() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.setViewMode(Poll.ViewMode.GRID);

        Optional<MessageCreateFields.File> file = PollRender.buildGridImageFile(poll);

        assertThat(file).isPresent();
        assertThat(file.orElseThrow().name()).isEqualTo(PollRender.GRID_IMAGE_FILENAME);
        assertThat(file.orElseThrow().description()).isNull();
    }

    @Test
    void gridRender_buildContent_whenViewModeGrid_hidesTextDateList() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.setViewMode(Poll.ViewMode.GRID);
        poll.getSelections().get("2026-04-19").add("u1");

        String content = PollRender.buildContent(poll);

        assertThat(content).startsWith("Poll (grid view)");
        assertThat(content).doesNotContain("2026-04-19:");
        assertThat(content).doesNotContain("Votes:");
    }

    @Test
    void gridRender_buildContent_whenNotYetVotedIdsProvided_includesMissingFooter() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), Set.of("1234567890"), 0L);
        poll.setViewMode(Poll.ViewMode.GRID);

        String content = PollRender.buildContent(poll, List.of("u4", "u5"));

        assertThat(content).startsWith("<@&1234567890>\nPoll (grid view)\nNot yet voted: <@u4> <@u5>");
    }

    @Test
    void gridRender_buildGridImageFile_whenViewModeList_returnsEmpty() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.setViewMode(Poll.ViewMode.LIST);

        assertThat(PollRender.buildGridImageFile(poll)).isEmpty();
    }

    @Test
    void gridRender_buildGridImageFile_whenRendererThrowsRuntime_returnsEmpty() {
        Poll poll = mock(Poll.class);
        when(poll.getViewMode()).thenReturn(Poll.ViewMode.GRID);
        when(poll.isClosed()).thenReturn(false);
        when(poll.getId()).thenReturn("poll-grid-fail");
        when(poll.voters()).thenThrow(new RuntimeException("render failure"));

        assertThat(PollRender.buildGridImageFile(poll)).isEmpty();
    }

    @Test
    void gridRender_buildGridImageFile_whenClosedAndViewModeList_buildsAttachment() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.setViewMode(Poll.ViewMode.LIST);
        poll.setClosed(true);

        Optional<MessageCreateFields.File> file = PollRender.buildGridImageFile(poll);

        assertThat(file).isPresent();
        assertThat(file.orElseThrow().name()).isEqualTo(PollRender.GRID_IMAGE_FILENAME);
    }

    @Test
    void gridRender_buildGridImageFile_whenInputStreamReadMultipleTimes_eachReadHasBytes() throws Exception {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.setViewMode(Poll.ViewMode.GRID);

        MessageCreateFields.File file = PollRender.buildGridImageFile(poll).orElseThrow();
        byte[] firstRead;
        byte[] secondRead;
        try (InputStream first = file.inputStream()) {
            firstRead = first.readAllBytes();
        }
        try (InputStream second = file.inputStream()) {
            secondRead = second.readAllBytes();
        }

        assertThat(firstRead.length).isGreaterThan(0);
        assertThat(secondRead.length).isGreaterThan(0);
        assertThat(secondRead).isEqualTo(firstRead);
    }

    @Test
    void gridRender_buildGridImageFile_whenSingleStreamDrainedTwice_replaysFullImage() throws Exception {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.setViewMode(Poll.ViewMode.GRID);

        MessageCreateFields.File file = PollRender.buildGridImageFile(poll).orElseThrow();

        // Discord4J hands the same stream to a retried request, so a second drain of one stream is
        // what decides whether a retry uploads the image or a 0-byte attachment.
        try (InputStream stream = file.inputStream()) {
            byte[] firstPass = stream.readAllBytes();
            byte[] secondPass = stream.readAllBytes();

            assertThat(firstPass.length).isGreaterThan(0);
            assertThat(secondPass).isEqualTo(firstPass);
        }
    }

    @Test
    void gridRender_buildGridImageFile_whenStreamReadByteByByte_endsEachPassAtEof() throws Exception {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.setViewMode(Poll.ViewMode.GRID);

        MessageCreateFields.File file = PollRender.buildGridImageFile(poll).orElseThrow();

        try (InputStream stream = file.inputStream()) {
            int available = stream.available();
            int read = 0;
            while (stream.read() != -1) {
                read++;
            }

            assertThat(read).isEqualTo(available);
            assertThat(stream.available()).isEqualTo(available);
        }
    }

    @Test
    void roleMention_buildContent_whenRoleSpecificPoll_includesRoleMentionPrefix() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), Set.of("1234567890"), 0L);

        String content = PollRender.buildContent(poll);

        assertThat(content).startsWith("<@&1234567890>\nPoll\n");
    }

    @Test
    void roleMention_buildContent_whenNonRolePoll_keepsHeaderUnchanged() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);

        String content = PollRender.buildContent(poll);

        assertThat(content).startsWith("Poll\n");
        assertThat(content).doesNotContain("<@&");
    }

    @Test
    void roleMention_buildContent_whenCompactOrTruncated_keepsRoleMentionPrefix() {
        List<String> dates = IntStream.range(0, 700)
                .mapToObj(i -> "date-" + i)
                .toList();
        Poll poll = new Poll("poll1", "channel1", "user1", dates, Set.of("1234567890"), 0L);

        String content = PollRender.buildContent(poll);

        assertThat(content).startsWith("<@&1234567890>\nPoll\n");
        assertThat(content.length()).isLessThanOrEqualTo(2000);
    }

    @Test
    void listRender_buildContent_whenClosed_includesClosedHeaderAndNoneLine() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.setClosed(true);
        poll.getSelections().get(Poll.NONE).add("u2");

        String content = PollRender.buildContent(poll);

        assertThat(content).startsWith("Poll (closed)\n");
        assertThat(content).contains("- None of these dates: <@u2>");
    }

    @Test
    void listRender_buildContent_whenClosedAndViewModeGrid_stillShowsDateList() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.setViewMode(Poll.ViewMode.GRID);
        poll.setClosed(true);
        poll.getSelections().get("2026-04-19").add("u1");

        String content = PollRender.buildContent(poll);

        assertThat(content).startsWith("Poll (closed)\n");
        assertThat(content).contains("Sun 19/04:");
        assertThat(content).contains("Votes:");
        assertThat(content).doesNotContain("Poll (grid view)");
    }

    @Test
    void listRender_buildContent_whenDateIsNonIso_rendersRawDateLabel() {
        Poll poll = new Poll("poll-non-iso", "channel1", "user1", List.of("not-a-date"), null, 0L);
        poll.getSelections().get("not-a-date").add("u1");

        String content = PollRender.buildContent(poll);

        assertThat(content).contains("not-a-date: <@u1>");
    }

    @Test
    void listRender_buildContent_whenAllRealVotersOnDate_marksStarHighlight() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19", "2026-04-20"), null, 0L);
        poll.getSelections().get("2026-04-19").addAll(Set.of("u1", "u2"));
        poll.getSelections().get("2026-04-20").add("u1");

        String content = PollRender.buildContent(poll);

        assertThat(content).contains("⭐ Sun 19/04:");
        assertThat(content).contains("- Mon 20/04:");
    }

    @Test
    void listRender_buildContent_whenVotersExist_includesVotesMentionsFooter() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.getSelections().get("2026-04-19").addAll(Set.of("u2", "u1"));

        String content = PollRender.buildContent(poll);

        assertThat(content).contains("Votes: <@u1> <@u2>");
    }

    @Test
    void listRender_buildContent_whenNotYetVotedIdsProvided_includesMissingFooter() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), Set.of("1234567890"), 0L);
        poll.getSelections().get("2026-04-19").add("u1");

        String content = PollRender.buildContent(poll, List.of("u3", "u2"));

        assertThat(content).contains("Not yet voted: <@u2> <@u3>");
    }

    @Test
    void listRender_buildContent_whenContentOverLimit_keepsVotesMentionsAndCompactsDates() {
        List<String> dates = IntStream.rangeClosed(1, 160)
                .mapToObj(i -> "2026-05-" + String.format("%02d", (i % 28) + 1) + "-" + i)
                .toList();
        Poll poll = new Poll("poll1", "channel1", "user1", dates, null, 0L);
        for (String date : dates) {
            poll.getSelections().put(date, new LinkedHashSet<>(Set.of("u1", "u2")));
        }

        String content = PollRender.buildContent(poll);

        assertThat(content.length()).isLessThanOrEqualTo(2000);
        assertThat(content).contains("Votes: <@u1> <@u2>");
        assertThat(content).doesNotContain("Votes: 2");
        assertThat(content).contains("2026-05-", ": 2 votes");
    }

    @Test
    void listRender_buildContent_whenCompactAndAllVotersOnDate_marksStarHighlight() {
        List<String> dates = IntStream.rangeClosed(1, 160)
                .mapToObj(i -> "2026-05-" + String.format("%02d", (i % 28) + 1) + "-" + i)
                .toList();
        Poll poll = new Poll("poll-compact-star", "channel1", "user1", dates, null, 0L);
        for (String date : dates) {
            poll.getSelections().put(date, new LinkedHashSet<>(Set.of("u1", "u2")));
        }
        poll.getSelections().put(dates.getFirst(), new LinkedHashSet<>(Set.of("u1")));

        String content = PollRender.buildContent(poll);

        assertThat(content.length()).isLessThanOrEqualTo(2000);
        assertThat(content).contains("- " + dates.getFirst() + ": 1 votes");
        assertThat(content).contains("⭐ " + dates.get(1) + ": 2 votes");
    }

    @Test
    void listRender_buildContent_whenCompactAndNobodyVoted_leavesEveryDateUnstarred() {
        List<String> dates = IntStream.rangeClosed(1, 260)
                .mapToObj(i -> "2026-07-" + String.format("%02d", (i % 28) + 1) + "-" + i)
                .toList();
        Poll poll = new Poll("poll-compact-empty", "channel1", "user1", dates, null, 0L);

        String content = PollRender.buildContent(poll);

        assertThat(content).contains(": 0 votes");
        assertThat(content).doesNotContain("⭐");
    }

    @Test
    void listRender_buildContent_whenTruncating_prioritizesDroppingDateLinesBeforeVotesFooter() {
        List<String> dates = IntStream.rangeClosed(1, 260)
                .mapToObj(i -> "2026-06-" + String.format("%02d", (i % 28) + 1) + "-" + i)
                .toList();
        Poll poll = new Poll("poll-priority", "channel1", "user1", dates, null, 0L);
        for (String date : dates) {
            poll.getSelections().put(date, new LinkedHashSet<>(Set.of("u1", "u2", "u3", "u4")));
        }

        String content = PollRender.buildContent(poll);

        assertThat(content.length()).isLessThanOrEqualTo(2000);
        assertThat(content).contains("... (truncated)");
        assertThat(content).contains("Votes: <@u1> <@u2> <@u3> <@u4>");
        assertThat(content).doesNotContain("Votes: 4");
    }

    @Test
    void components_buildComponents_whenDatesPresent_usesDayMonthButtonLabels() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);

        List<ActionRow> rows = PollRender.buildComponents(poll).stream().map(ActionRow.class::cast).toList();

        assertThat(rows).isNotEmpty();
        assertThat(rows.getFirst().getChildren().getFirst().getData().label().toString())
                .contains("Sun 19/04")
                .doesNotContain("2026");
    }

    @Test
    void components_buildComponents_whenPollClosed_returnsNoComponents() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.setClosed(true);

        assertThat(PollRender.buildComponents(poll)).isEmpty();
    }

    @Test
    void components_buildComponents_whenManyDates_keepsActionRowsWithinFiveButtons() {
        List<String> dates = IntStream.rangeClosed(1, 12).mapToObj(i -> "2026-05-" + String.format("%02d", i)).toList();
        Poll poll = new Poll("poll1", "channel1", "user1", dates, null, 0L);

        List<discord4j.core.object.component.TopLevelMessageComponent> components = PollRender.buildComponents(poll);
        List<ActionRow> rows = components.stream().map(ActionRow.class::cast).toList();

        assertThat(rows).isNotEmpty();
        assertThat(rows).allMatch(row -> row.getChildren().size() <= 5);
    }

    @Test
    void components_buildComponents_whenLastDateRowHasRoom_mergesControlButtonsIntoLastRow() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);

        List<ActionRow> rows = PollRender.buildComponents(poll).stream().map(ActionRow.class::cast).toList();

        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().getChildren()).hasSize(5);
    }

    @Test
    void components_buildComponents_whenNoRealDates_keepsNoneButtonAndControlsWithinRows() {
        Poll poll = new Poll("poll-empty-dates", "channel1", "user1", List.of(), null, 0L);

        List<ActionRow> rows = PollRender.buildComponents(poll).stream().map(ActionRow.class::cast).toList();

        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().getChildren()).hasSize(4);
        assertThat(rows.getFirst().getChildren().getFirst().getData().label().toString()).contains("None of these dates");
    }

    @Test
    void components_buildComponents_whenLastDateRowFull_addsSeparateControlsRow() {
        List<String> dates = new ArrayList<>();
        for (int i = 1; i <= 7; i++) {
            dates.add("2026-04-" + String.format("%02d", i));
        }
        Poll poll = new Poll("poll1", "channel1", "user1", dates, null, 0L);

        List<ActionRow> rows = PollRender.buildComponents(poll).stream().map(ActionRow.class::cast).toList();

        assertThat(rows).hasSize(3);
        assertThat(rows.get(2).getChildren()).hasSize(3);
    }

    @Test
    void listRender_buildContent_whenFullMentionsTooLong_usesCompactCountsIncludingNoneVotes() {
        List<String> dates = List.of("2026-04-19", "2026-04-20", "2026-04-21", "2026-04-22");
        Poll poll = new Poll("poll-compact", "channel1", "user1", dates, null, 0L);

        Set<String> voters = new HashSet<>();
        for (int i = 1; i <= 120; i++) {
            voters.add("u" + i);
        }
        for (String date : dates) {
            poll.getSelections().put(date, new LinkedHashSet<>(voters));
        }
        poll.getSelections().get(Poll.NONE).addAll(Set.of("u999", "u998"));

        String content = PollRender.buildContent(poll);

        assertThat(content).contains("- None of these dates: 2 votes");
        assertThat(content).contains("Votes: ");
        assertThat(content.length()).isLessThanOrEqualTo(2000);
    }

    @Test
    void listRender_buildContent_whenHeaderPushesOverLimit_butVotesFit_returnsVotesOnlyLine() {
        List<String> dates = List.of("2026-04-19");
        Set<String> roles = new LinkedHashSet<>();
        for (int i = 1; i <= 60; i++) {
            roles.add("role-" + i + "-long-id");
        }
        Poll poll = new Poll("poll-overflow-votes", "channel1", "user1", dates, roles, 0L);

        for (int i = 1; i <= 180; i++) {
            poll.getSelections().get("2026-04-19").add("v" + i);
        }

        String content = PollRender.buildContent(poll);

        assertThat(content).startsWith("Votes: ");
        assertThat(content).doesNotContain("Poll");
        assertThat(content.length()).isLessThanOrEqualTo(2000);
        assertThat(content).doesNotEndWith("...");
    }

    @Test
    void listRender_buildContent_whenVotesLineStillOverLimit_truncatesWithEllipsis() {
        Poll poll = new Poll("poll-overflow-truncate", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        for (int i = 1; i <= 700; i++) {
            poll.getSelections().get("2026-04-19").add("very-long-user-id-" + i);
        }

        String content = PollRender.buildContent(poll);

        assertThat(content).startsWith("Votes: ");
        assertThat(content.length()).isEqualTo(2000);
        assertThat(content).endsWith("...");
    }
}

