package dev.fotoply.discord.util;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.store.Poll;
import discord4j.core.object.component.ActionRow;
import discord4j.core.object.component.Button;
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
    void textRender_buildContent_whenNotYetVotedIsNull_omitsTheFooterEntirely() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);

        String content = PollRender.buildContent(poll, null);

        assertThat(content).doesNotContain("Not yet voted");
        assertThat(content).contains("Votes: ");
    }

    @Test
    void textRender_truncate_whenValueFitsOrBudgetIsGone_returnsWithoutEllipsis() {
        assertThat(PollRender.truncate("abcdef", 0)).isEmpty();
        assertThat(PollRender.truncate("abcdef", -1)).isEmpty();
        assertThat(PollRender.truncate("abcdef", 6)).isEqualTo("abcdef");
        assertThat(PollRender.truncate("abcdef", 10)).isEqualTo("abcdef");
    }

    /** Below four characters there is no room for "..." itself, so the ellipsis is dropped. */
    @Test
    void textRender_truncate_whenBudgetTooSmallForTheEllipsis_cutsWithoutIt() {
        assertThat(PollRender.truncate("abcdefgh", 3)).isEqualTo("abc");
        assertThat(PollRender.truncate("abcdefgh", 2)).isEqualTo("ab");
        assertThat(PollRender.truncate("abcdefgh", 4)).isEqualTo("a...");
    }

    @Test
    void textRender_truncate_whenCutLandsInsideAMention_dropsThatMentionWhole() {
        String value = "Votes: <@111111> <@222222>";

        assertThat(PollRender.truncate(value, 20)).isEqualTo("Votes: <@111111>...");
        assertThat(PollRender.truncate(value, 12)).isEqualTo("Votes:...");
    }

    @Test
    void textRender_cutBeforeSplitToken_whenTheTokenSitsExactlyOnABoundary_stillDropsItWhole() {
        // Token opens at index 0 - "no token found" is -1, not 0.
        assertThat(PollRender.cutBeforeSplitToken("<@1>abc", 2)).isZero();

        // Token closes exactly on the cut, so the cut would still split it.
        assertThat(PollRender.cutBeforeSplitToken("<@1>abc", 3)).isZero();

        // The nearest token opens after the cut and so is irrelevant; the cut stands.
        assertThat(PollRender.cutBeforeSplitToken("abc<de>", 2)).isEqualTo(2);
    }

    @Test
    void textRender_cutBeforeSplitToken_whenNoMentionOpensBeforeTheCut_keepsTheCutWhereItIs() {
        assertThat(PollRender.cutBeforeSplitToken("Votes: <@111>", 5)).isEqualTo(5);
        assertThat(PollRender.cutBeforeSplitToken("plain text with no tokens", 10)).isEqualTo(10);
    }

    @Test
    void textRender_cutBeforeSplitToken_whenTokenClosesBeforeTheCut_keepsTheCutWhereItIs() {
        assertThat(PollRender.cutBeforeSplitToken("<@111> tail", 10)).isEqualTo(10);
    }

    @Test
    void gridRender_buildGridImageFile_whenStreamReadWithZeroLength_readsNothingAndStaysPut() throws Exception {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.setViewMode(Poll.ViewMode.GRID);

        MessageCreateFields.File file = PollRender.buildGridImageFile(poll).orElseThrow();

        try (InputStream stream = file.inputStream()) {
            int available = stream.available();

            assertThat(stream.read(new byte[4], 0, 0)).isZero();
            assertThat(stream.available()).isEqualTo(available);
        }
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
    void gridRender_buildGridImageFile_whenStreamRead_yieldsTheImageBytesThemselves() throws Exception {
        Poll poll = new Poll("poll-stream-bytes", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.setViewMode(Poll.ViewMode.GRID);

        byte[] expected = GridImageRenderer.render(poll, List.of());
        MessageCreateFields.File file = PollRender.buildGridImageFile(poll).orElseThrow();

        try (InputStream stream = file.inputStream()) {
            for (int i = 0; i < expected.length; i++) {
                assertThat(stream.read()).as("byte %d", i).isEqualTo(expected[i] & 0xFF);
            }
            assertThat(stream.read()).isEqualTo(-1);
        }
    }

    @Test
    void gridRender_buildGridImageFile_whenReadIntoAnOffsetBuffer_fillsOnlyTheRequestedWindow() throws Exception {
        Poll poll = new Poll("poll-stream-bulk", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.setViewMode(Poll.ViewMode.GRID);

        byte[] expected = GridImageRenderer.render(poll, List.of());
        MessageCreateFields.File file = PollRender.buildGridImageFile(poll).orElseThrow();

        try (InputStream stream = file.inputStream()) {
            int availableBefore = stream.available();
            byte[] buffer = new byte[32];
            int count = stream.read(buffer, 4, 16);

            assertThat(count).isEqualTo(16);
            assertThat(java.util.Arrays.copyOfRange(buffer, 4, 20))
                    .isEqualTo(java.util.Arrays.copyOf(expected, 16));
            assertThat(buffer[3]).as("nothing may be written before the offset").isZero();
            assertThat(stream.available()).isEqualTo(availableBefore - 16);
        }
    }

    @Test
    void gridRender_buildGridImageFile_whenReadAsksForMoreThanRemains_returnsOnlyTheRemainder() throws Exception {
        Poll poll = new Poll("poll-stream-tail", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.setViewMode(Poll.ViewMode.GRID);

        byte[] expected = GridImageRenderer.render(poll, List.of());
        MessageCreateFields.File file = PollRender.buildGridImageFile(poll).orElseThrow();

        try (InputStream stream = file.inputStream()) {
            assertThat(stream.readNBytes(expected.length - 5)).hasSize(expected.length - 5);

            byte[] tail = new byte[32];
            int count = stream.read(tail, 0, 32);

            assertThat(count).isEqualTo(5);
            assertThat(java.util.Arrays.copyOf(tail, 5))
                    .isEqualTo(java.util.Arrays.copyOfRange(expected, expected.length - 5, expected.length));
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
        List<String> dates = twentyDates();
        Poll poll = new Poll("poll1", "channel1", "user1", dates, null, 0L);
        List<String> voters = snowflakes("10000000000000", 20);
        for (String date : dates) {
            poll.getSelections().get(date).addAll(voters);
        }

        String content = PollRender.buildContent(poll);

        // Per-date mentions do not fit, so the date rows fall back to counts - but the votes line
        // itself still names everyone.
        assertThat(content.length()).isLessThanOrEqualTo(2000);
        assertThat(content).contains("Votes: <@" + voters.getFirst() + ">");
        assertThat(content).doesNotContain("Votes: 20");
        assertThat(content).contains(": 20 votes");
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
    void components_buildComponents_whenDatesPresent_usesDayMonthButtonLabels() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);

        List<ActionRow> rows = PollRender.buildComponents(poll).stream().map(ActionRow.class::cast).toList();

        assertThat(rows).isNotEmpty();
        assertThat(rows.getFirst().getChildren().getFirst().getData().label().toString())
                .contains("Sun 19/04")
                .doesNotContain("2026");
    }

    /**
     * Exhaustive sweep of every poll size: no row may exceed Discord's five components, and all three
     * control buttons must survive exactly once whether they merge into the last date row or take a
     * row of their own.
     */
    @Test
    void components_buildComponents_atEveryPollSize_keepsRowsWithinFiveAndKeepsAllControls() {
        for (int dateCount = 0; dateCount <= 30; dateCount++) {
            List<String> dates = IntStream.range(0, dateCount)
                    .mapToObj(i -> java.time.LocalDate.of(2026, 4, 1).plusDays(i).toString())
                    .toList();
            Poll poll = new Poll("poll-" + dateCount, "channel1", "user1", dates, null, 0L);

            List<ActionRow> rows = PollRender.buildComponents(poll).stream().map(ActionRow.class::cast).toList();
            List<String> customIds = rows.stream()
                    .flatMap(row -> row.getChildren().stream())
                    .map(child -> ((Button) child).getCustomId())
                    .toList();

            assertThat(rows)
                    .as("poll with %d dates", dateCount)
                    .allSatisfy(row -> assertThat(row.getChildren()).hasSizeLessThanOrEqualTo(5));
            assertThat(customIds).as("poll with %d dates", dateCount).containsOnlyOnce(
                    InteractionIds.TOGGLE_ALL_PREFIX + poll.getId(),
                    InteractionIds.VIEW_PREFIX + poll.getId(),
                    InteractionIds.CLOSE_PREFIX + poll.getId());
            // One toggle button per real date, plus the synthetic "none of these dates" entry.
            assertThat(customIds.stream().filter(id -> id.startsWith(InteractionIds.TOGGLE_PREFIX)).toList())
                    .as("poll with %d dates", dateCount)
                    .hasSize(dateCount + 1);
        }
    }

    @Test
    void components_buildComponents_whenLastDateRowIsFull_givesControlsTheirOwnRow() {
        // 8 dates + "none" = 9 buttons: rows of 5 and 4, so the controls cannot merge into the last row.
        List<String> dates = IntStream.range(0, 8)
                .mapToObj(i -> java.time.LocalDate.of(2026, 4, 1).plusDays(i).toString())
                .toList();
        Poll poll = new Poll("poll-9-buttons", "channel1", "user1", dates, null, 0L);

        List<ActionRow> rows = PollRender.buildComponents(poll).stream().map(ActionRow.class::cast).toList();

        assertThat(rows).hasSize(3);
        assertThat(rows.get(0).getChildren()).hasSize(5);
        assertThat(rows.get(1).getChildren()).hasSize(4);
        assertThat(rows.get(2).getChildren()).hasSize(3);
    }

    @Test
    void components_buildComponents_whenButtonsExactlyFillTheirRows_addsNoEmptyRow() {
        // 4 dates + "none" = 5 buttons: exactly one full row, then the controls in their own row.
        List<String> dates = IntStream.range(0, 4)
                .mapToObj(i -> java.time.LocalDate.of(2026, 4, 1).plusDays(i).toString())
                .toList();
        Poll poll = new Poll("poll-5-buttons", "channel1", "user1", dates, null, 0L);

        List<ActionRow> rows = PollRender.buildComponents(poll).stream().map(ActionRow.class::cast).toList();

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).getChildren()).hasSize(5);
        assertThat(rows.get(1).getChildren()).hasSize(3);
        assertThat(rows).allSatisfy(row -> assertThat(row.getChildren()).isNotEmpty());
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
    void listRender_buildContent_whenRoleMentionsAndVotesOverflow_keepsRolesAndDatesAndShortensVotes() {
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

        assertThat(content).startsWith("<@&role-1-long-id>");
        assertThat(content).contains("Poll\n");
        assertThat(content).contains("Sun 19/04");
        assertThat(content).endsWith("...");
        assertThat(content.length()).isLessThanOrEqualTo(2000);
    }

    @Test
    void listRender_buildContent_whenVotesLineAloneOverflows_keepsDatesAndTruncatesVotesWithEllipsis() {
        Poll poll = new Poll("poll-overflow-truncate", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        for (int i = 1; i <= 700; i++) {
            poll.getSelections().get("2026-04-19").add("very-long-user-id-" + i);
        }

        String content = PollRender.buildContent(poll);

        // The date row is bounded and cheap, so it survives; the unbounded votes list is what is cut.
        assertThat(content).startsWith("Poll\n⭐ Sun 19/04: 700 votes\n");
        assertThat(content).contains("Votes: ");
        // Not exactly 2000: the cut backs off to the last whole mention rather than splitting one.
        assertThat(content.length()).isLessThanOrEqualTo(2000);
        assertThat(content).endsWith("...");
        assertNoSplitMentions(content);
    }

    @Test
    void listRender_buildContent_whenContentIsExactlyAtTheLimit_keepsTheFullView() {
        Poll poll = new Poll("poll-exact-limit", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        for (int i = 1; i <= 44; i++) {
            poll.getSelections().get("2026-04-19").add("10000000000000%04d".formatted(i));
        }
        // Sized so the full, mention-by-mention rendering comes to exactly 2000 characters.
        poll.getSelections().get("2026-04-19").add("z".repeat(16));

        String content = PollRender.buildContent(poll);

        assertThat(content).hasSize(2000);
        assertThat(content)
                .as("at exactly the limit the full view still fits, so no vote-count summary appears")
                .doesNotContain(" votes");
        assertThat(content).doesNotContain("...");
    }

    @Test
    void listRender_buildContent_whenTheHeaderEatsTheBudget_keepsAsManyDateRowsAsFitAndMarksTheRest() {
        List<String> dates = new ArrayList<>();
        for (int day = 1; day <= 20; day++) {
            dates.add("2026-05-%02d".formatted(day));
        }
        Set<String> roles = new LinkedHashSet<>(snowflakes("90000000000000", 80));

        Poll poll = new Poll("poll-date-budget", "channel1", "user1", dates, roles, 0L);
        poll.getSelections().get(dates.getFirst()).addAll(snowflakes("10000000000000", 30));

        String content = PollRender.buildContent(poll);

        long keptDateRows = content.lines().filter(line -> line.startsWith("- ") || line.startsWith("⭐ ")).count();
        assertThat(keptDateRows)
                .as("the budget should be filled with whole date rows, no more and no fewer")
                .isEqualTo(6);
        assertThat(content).contains("... (truncated)");
        assertThat(content.length()).isLessThanOrEqualTo(2000);
        assertNoSplitMentions(content);
    }

    /** Half a mention renders as broken literal text, so no {@code <...>} token may straddle a cut. */
    private static void assertNoSplitMentions(String content) {
        assertThat(content.replaceAll("<[^<>]*>", "")).doesNotContain("<");
    }

    @Test
    void listRender_buildContent_whenVotesLineIsTruncated_cutsWholeMentionsOnly() {
        Poll poll = new Poll("poll-split-mention", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        List<String> voters = snowflakes("10000000000000", 700);
        poll.getSelections().get("2026-04-19").addAll(voters);

        String content = PollRender.buildContent(poll);

        assertNoSplitMentions(content);
        assertThat(content).endsWith("...");
        assertThat(content.length()).isLessThanOrEqualTo(2000);
    }

    @Test
    void listRender_buildContent_whenRoleMentionsFillTheHeader_cutsWholeRoleMentionsOnly() {
        Set<String> roles = new LinkedHashSet<>(snowflakes("90000000000000", 120));
        Poll poll = new Poll("poll-split-role", "channel1", "user1", List.of("2026-04-19"), roles, 0L);
        poll.getSelections().get("2026-04-19").addAll(snowflakes("10000000000000", 40));

        String content = PollRender.buildContent(poll);

        assertNoSplitMentions(content);
        assertThat(content.length()).isLessThanOrEqualTo(2000);
    }

    @Test
    void listRender_buildContent_whenPollClosed_omitsNotYetVotedFooter() {
        Poll poll = new Poll("poll-closed-footer", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.setClosed(true);

        String content = PollRender.buildContent(poll, List.of("u4", "u5"));

        assertThat(content).startsWith("Poll (closed)");
        assertThat(content).doesNotContain("Not yet voted");
    }

    /** Realistic snowflake-sized ids, so the mention lists are as long as they are in a real guild. */
    private static List<String> snowflakes(String prefix, int count) {
        List<String> ids = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            ids.add(prefix + "%04d".formatted(i));
        }
        return ids;
    }

    @Test
    void listRender_buildContent_whenWeekendsOnly_marksEachSkippedStretchWithASubtleGapLine() {
        List<String> dates = List.of("2026-11-13", "2026-11-14", "2026-11-15", "2026-11-20", "2026-11-21", "2026-11-22");
        Poll poll = new Poll("poll-weekends", "channel1", "user1", dates, null, 0L);

        String content = PollRender.buildContent(poll);

        assertThat(content).isEqualTo("""
                Poll
                - Fri 13/11: (none)
                - Sat 14/11: (none)
                - Sun 15/11: (none)
                -# ...
                - Fri 20/11: (none)
                - Sat 21/11: (none)
                - Sun 22/11: (none)
                Votes: (none)""");
    }

    @Test
    void listRender_buildContent_whenCompactAndDatesSkipped_keepsTheGapLine() {
        List<String> dates = List.of("2026-11-15", "2026-11-20");
        Poll poll = new Poll("poll-weekends-compact", "channel1", "user1", dates, null, 0L);
        List<String> voters = snowflakes("30000000000000", 60);
        poll.getSelections().get("2026-11-15").addAll(voters);
        poll.getSelections().get("2026-11-20").addAll(voters);

        String content = PollRender.buildContent(poll);

        assertThat(content).contains("⭐ Sun 15/11: 60 votes\n" + PollRender.GAP_LINE + "⭐ Fri 20/11: 60 votes\n");
    }

    @Test
    void listRender_buildContent_whenDatesAreConsecutive_addsNoGapLine() {
        Poll poll = new Poll("poll-consecutive", "channel1", "user1", List.of("2026-11-14", "2026-11-15"), null, 0L);

        assertThat(PollRender.buildContent(poll)).doesNotContain("-#");
    }

    private static List<String> twentyDates() {
        List<String> dates = new ArrayList<>();
        for (int day = 1; day <= 20; day++) {
            dates.add("2026-04-%02d".formatted(day));
        }
        return dates;
    }

    @Test
    void listRender_buildContent_whenEverythingFits_keepsBothDatesAndFooter() {
        List<String> dates = twentyDates();
        Poll poll = new Poll("poll-footer-fits", "channel1", "user1", dates, null, 0L);
        poll.getSelections().get(dates.getFirst()).add("100000000000000001");

        String content = PollRender.buildContent(poll, List.of("200000000000000001"));

        assertThat(content).contains("Not yet voted: <@200000000000000001>");
        assertThat(content).contains("Wed 01/04").contains("Mon 20/04");
        assertThat(content.length()).isLessThanOrEqualTo(2000);
    }

    @Test
    void listRender_buildContent_whenFooterWouldNotFit_dropsFooterAndKeepsEveryDate() {
        List<String> dates = twentyDates();
        Poll poll = new Poll("poll-footer-overflow", "channel1", "user1", dates, null, 0L);
        for (String voter : snowflakes("10000000000000", 60)) {
            for (String date : dates) {
                poll.getSelections().get(date).add(voter);
            }
        }

        String content = PollRender.buildContent(poll, snowflakes("20000000000000", 10));

        // Dates are the poll; the footer is the part that gives way.
        assertThat(content).doesNotContain("Not yet voted");
        assertThat(content).doesNotContain("truncated");
        for (String date : dates) {
            assertThat(content).contains(DateUtil.dayMonthLabel(date));
        }
        assertThat(content.length()).isLessThanOrEqualTo(2000);
    }

    @Test
    void listRender_buildContent_whenVotesStillDoNotFitWithoutFooter_shortensVotesAndKeepsEveryDate() {
        List<String> dates = twentyDates();
        Poll poll = new Poll("poll-votes-shortened", "channel1", "user1", dates, null, 0L);
        for (String voter : snowflakes("10000000000000", 80)) {
            poll.getSelections().get(dates.getFirst()).add(voter);
        }

        String content = PollRender.buildContent(poll, snowflakes("20000000000000", 10));

        // Footer first, then the votes list - a poll caps out at 20 dates, so the dates always fit.
        assertThat(content).doesNotContain("Not yet voted");
        assertThat(content).doesNotContain("... (truncated)");
        for (String date : dates) {
            assertThat(content).contains(DateUtil.dayMonthLabel(date));
        }
        assertThat(content).contains("Votes: ");
        assertThat(content).endsWith("...");
        assertThat(content.length()).isLessThanOrEqualTo(2000);
    }
}

