package dev.fotoply.discord.util;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.store.Poll;
import discord4j.core.object.component.ActionRow;
import discord4j.core.object.component.Button;
import discord4j.core.object.component.TopLevelMessageComponent;
import discord4j.core.spec.MessageCreateFields;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.*;

public final class PollRender {

    public static final String GRID_IMAGE_FILENAME = "poll-grid.png";
    private static final Logger LOGGER = LoggerFactory.getLogger(PollRender.class);
    private static final int DISCORD_MESSAGE_LIMIT = 2000;
    private static final String TRUNCATED_MARKER = "... (truncated)\n";

    private PollRender() {
    }

    public static String buildContent(Poll poll) {
        return buildContent(poll, Set.of());
    }

    public static String buildContent(Poll poll, Collection<String> notYetVotedIds) {
        String roleMentionPrefix = roleMentionPrefix(poll);
        String notYetVotedLine = buildNotYetVotedLine(notYetVotedIds);

        if (poll.getViewMode() == Poll.ViewMode.GRID && !poll.isClosed()) {
            StringBuilder grid = new StringBuilder();
            grid.append(roleMentionPrefix);
            grid.append("Poll (grid view)");
            if (poll.isClosed()) {
                grid.append(" (closed)");
            }
            if (!notYetVotedLine.isEmpty()) {
                grid.append('\n').append(notYetVotedLine);
            }
            return grid.toString();
        }

        Set<String> allCurrentVoters = poll.voters();
        String header = buildHeader(roleMentionPrefix, poll);
        String votesLine = buildVotesLine(allCurrentVoters);
        Set<String> noneUsers = poll.getSelections().getOrDefault(Poll.NONE, Set.of());
        String notYetVotedSection = notYetVotedLine.isEmpty() ? null : notYetVotedLine + '\n';

        List<String> fullDateLines = buildDateLinesFull(poll, allCurrentVoters);
        if (!noneUsers.isEmpty()) {
            fullDateLines.add(buildNoneLineWithMentions(noneUsers));
        }
        String fullContent = assembleContent(header, fullDateLines, votesLine, notYetVotedSection, false);
        if (fullContent.length() <= DISCORD_MESSAGE_LIMIT) {
            return fullContent;
        }

        List<String> compactDateLines = buildDateLinesCompact(poll, allCurrentVoters);
        if (!noneUsers.isEmpty()) {
            compactDateLines.add(buildNoneLineWithCount(noneUsers.size()));
        }
        String compactContent = assembleContent(header, compactDateLines, votesLine, notYetVotedSection, false);
        if (compactContent.length() <= DISCORD_MESSAGE_LIMIT) {
            return compactContent;
        }

        int availableForDates = DISCORD_MESSAGE_LIMIT - header.length() - votesLine.length();
        if (availableForDates < 0) {
            return overflowFallback(header, votesLine);
        }

        List<String> reducedDateLines = new ArrayList<>();
        int usedForDates = 0;
        for (int i = 0; i < compactDateLines.size(); i++) {
            String line = compactDateLines.get(i);
            int remaining = compactDateLines.size() - (i + 1);
            int reserveForMarker = remaining > 0 ? TRUNCATED_MARKER.length() : 0;
            if (usedForDates + line.length() + reserveForMarker > availableForDates) {
                break;
            }
            reducedDateLines.add(line);
            usedForDates += line.length();
        }

        boolean truncated = reducedDateLines.size() < compactDateLines.size();
        return assembleContent(header, reducedDateLines, votesLine, notYetVotedSection, truncated);
    }

    private static String buildHeader(String roleMentionPrefix, Poll poll) {
        return roleMentionPrefix + "Poll" + (poll.isClosed() ? " (closed)" : "") + '\n';
    }

    private static String buildVotesLine(Set<String> voters) {
        return "Votes: " + voters.stream().sorted().map(id -> "<@" + id + ">")
                .reduce((a, b) -> a + " " + b)
                .orElse("(none)");
    }

    private static String buildNotYetVotedLine(Collection<String> notYetVotedIds) {
        if (notYetVotedIds == null || notYetVotedIds.isEmpty()) {
            return "";
        }
        String mentions = notYetVotedIds.stream().filter(Objects::nonNull).distinct().sorted().map(id -> "<@" + id + ">")
                .reduce((a, b) -> a + " " + b)
                .orElse("");
        return mentions.isEmpty() ? "" : "Not yet voted: " + mentions;
    }

    private static List<String> buildDateLinesFull(Poll poll, Set<String> allCurrentVoters) {
        List<String> lines = new ArrayList<>();
        for (String date : poll.getRealDates()) {
            Set<String> voters = poll.getSelections().getOrDefault(date, Set.of());
            boolean all = !allCurrentVoters.isEmpty() && voters.containsAll(allCurrentVoters);
            String mentions = voters.stream().sorted().map(id -> "<@" + id + ">")
                    .reduce((a, b) -> a + " " + b)
                    .orElse("(none)");
            lines.add((all ? "⭐ " : "- ") + displayDate(date) + ": " + mentions + '\n');
        }
        return lines;
    }

    private static List<String> buildDateLinesCompact(Poll poll, Set<String> allCurrentVoters) {
        List<String> lines = new ArrayList<>();
        for (String date : poll.getRealDates()) {
            Set<String> voters = poll.getSelections().getOrDefault(date, Set.of());
            // Dropping the mentions must not drop the "everyone is available" marker: the compact
            // view is exactly the case where it is hardest to spot the winning date by eye.
            boolean all = !allCurrentVoters.isEmpty() && voters.containsAll(allCurrentVoters);
            lines.add((all ? "⭐ " : "- ") + displayDate(date) + ": " + voters.size() + " votes\n");
        }
        return lines;
    }

    private static String buildNoneLineWithMentions(Set<String> noneUsers) {
        String mentions = noneUsers.stream().sorted().map(id -> "<@" + id + ">")
                .reduce((a, b) -> a + " " + b)
                .orElse("");
        return "- None of these dates: " + mentions + '\n';
    }

    private static String buildNoneLineWithCount(int noneVoteCount) {
        return "- None of these dates: " + noneVoteCount + " votes\n";
    }

    private static String assembleContent(String header, List<String> dateLines, String votesLine, @Nullable String footerLine, boolean addTruncationMarker) {
        StringBuilder out = new StringBuilder(header);
        dateLines.forEach(out::append);
        if (addTruncationMarker) {
            out.append(TRUNCATED_MARKER);
        }
        out.append(votesLine);
        if (footerLine != null) {
            out.append('\n').append(footerLine);
        }
        return out.toString();
    }

    private static String overflowFallback(String header, String votesLine) {
        String headerAndVotes = header + votesLine;
        if (headerAndVotes.length() <= DISCORD_MESSAGE_LIMIT) {
            return headerAndVotes;
        }
        if (votesLine.length() <= DISCORD_MESSAGE_LIMIT) {
            return votesLine;
        }
        return votesLine.substring(0, DISCORD_MESSAGE_LIMIT - 3) + "...";
    }

    private static String roleMentionPrefix(Poll poll) {
        Set<String> roleIds = poll.getRoleIds();
        if (roleIds == null || roleIds.isEmpty()) {
            return "";
        }
        return roleIds.stream().sorted().map(id -> "<@&" + id + ">")
                .reduce((a, b) -> a + " " + b)
                .orElse("") + '\n';
    }

    public static Optional<MessageCreateFields.File> buildGridImageFile(Poll poll) {
        return buildGridImageFile(poll, List.of());
    }

    public static Optional<MessageCreateFields.File> buildGridImageFile(Poll poll, List<GridImageRenderer.RowProfile> profiles) {
        if (poll.getViewMode() != Poll.ViewMode.GRID && !poll.isClosed()) {
            return Optional.empty();
        }

        try {
            byte[] png = GridImageRenderer.render(poll, profiles);
            if (png.length == 0) {
                LOGGER.warn("Grid renderer returned empty PNG bytes for poll {}", poll.getId());
                return Optional.empty();
            }
            return Optional.of(new ReusableGridFile(png));
        } catch (RuntimeException error) {
            LOGGER.warn("Failed to build grid image for poll {}", poll.getId(), error);
            return Optional.empty();
        }
    }

    private static final class ReusableGridFile implements MessageCreateFields.File {
        private final byte[] png;

        private ReusableGridFile(byte[] png) {
            this.png = Arrays.copyOf(png, png.length);
        }

        @Override
        public String name() {
            return GRID_IMAGE_FILENAME;
        }

        @Override
        public String description() {
            return null;
        }

        @Override
        public InputStream inputStream() {
            return new ReplayableInputStream(png);
        }
    }

    /**
     * Discord4J turns a {@link MessageCreateFields.File} into a single {@code InputStream} when it
     * assembles the multipart body, and that same request object is re-sent by its rate limit retry
     * and by reactor-netty's connection retry. Netty drains the stream without closing it, so a plain
     * {@link ByteArrayInputStream} is already at EOF on the second attempt and Discord ends up storing
     * a 0-byte poll-grid.png. Rewinding once a read pass hits the end lets every attempt upload the
     * whole image; within a pass the usual read-until-minus-one contract is unchanged.
     */
    private static final class ReplayableInputStream extends InputStream {
        private final byte[] data;
        private int position;

        private ReplayableInputStream(byte[] data) {
            this.data = data;
        }

        @Override
        public int read() {
            if (position >= data.length) {
                position = 0;
                return -1;
            }
            return data[position++] & 0xFF;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            Objects.checkFromIndexSize(offset, length, buffer.length);
            if (length == 0) {
                return 0;
            }
            if (position >= data.length) {
                position = 0;
                return -1;
            }
            int count = Math.min(length, data.length - position);
            System.arraycopy(data, position, buffer, offset, count);
            position += count;
            return count;
        }

        @Override
        public int available() {
            return data.length - position;
        }
    }

    public static List<TopLevelMessageComponent> buildComponents(Poll poll) {
        if (poll.isClosed()) {
            return List.of();
        }

        List<Button> allButtons = new ArrayList<>();
        for (String date : poll.getRealDates()) {
            allButtons.add(Button.secondary(InteractionIds.TOGGLE_PREFIX + poll.getId() + ":" + date, displayDate(date)));
        }
        allButtons.add(Button.secondary(InteractionIds.TOGGLE_PREFIX + poll.getId() + ":" + Poll.NONE, "None of these dates"));

        List<ActionRow> rows = new ArrayList<>();
        for (int i = 0; i < allButtons.size(); i += 5) {
            rows.add(ActionRow.of(allButtons.subList(i, Math.min(i + 5, allButtons.size()))));
        }

        List<Button> controls = List.of(
                Button.primary(InteractionIds.TOGGLE_ALL_PREFIX + poll.getId(), "Toggle all"),
                Button.secondary(InteractionIds.VIEW_PREFIX + poll.getId(), "Switch view"),
                Button.danger(InteractionIds.CLOSE_PREFIX + poll.getId(), "Close poll")
        );

        if (!rows.isEmpty() && rows.getLast().getChildren().size() <= 2) {
            List<Button> merged = new ArrayList<>();
            rows.getLast().getChildren().stream().map(Button.class::cast).forEach(merged::add);
            int canTake = Math.min(5 - merged.size(), controls.size());
            merged.addAll(controls.subList(0, canTake));
            rows.set(rows.size() - 1, ActionRow.of(merged));

            if (canTake < controls.size()) {
                rows.add(ActionRow.of(controls.subList(canTake, controls.size())));
            }
        } else {
            rows.add(ActionRow.of(controls));
        }

        return new ArrayList<>(rows);
    }

    private static String displayDate(String date) {
        if (DateUtil.isValidIsoDate(date)) {
            return DateUtil.dayMonthLabel(date);
        }
        return date;
    }
}
