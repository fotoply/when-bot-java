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
    private static final String ELLIPSIS = "...";
    /**
     * Marks dates the poll skips (e.g. weekdays in a weekends-only poll). Discord's {@code -#} subtext
     * renders it small and greyed out, so it hints at the gap without competing with the dates.
     */
    static final String GAP_LINE = "-# ...\n";

    private PollRender() {
    }

    public static String buildContent(Poll poll) {
        return buildContent(poll, Set.of());
    }

    public static String buildContent(Poll poll, Collection<String> notYetVotedIds) {
        String roleMentionPrefix = roleMentionPrefix(poll);
        // Nobody can vote on a closed poll, so pinging the people who never did is only noise.
        String notYetVotedLine = poll.isClosed() ? "" : buildNotYetVotedLine(notYetVotedIds);

        if (poll.getViewMode() == Poll.ViewMode.GRID && !poll.isClosed()) {
            StringBuilder grid = new StringBuilder(roleMentionPrefix).append("Poll (grid view)");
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

        // The dates are the poll, so everything else gives way to them in turn. The "not yet voted"
        // footer goes first, whole, before a single date line does.
        String withoutFooter = assembleContent(header, compactDateLines, votesLine, null, false);
        if (withoutFooter.length() <= DISCORD_MESSAGE_LIMIT) {
            return withoutFooter;
        }

        // Then the votes list, which is the part that grows without limit. The dates are budgeted
        // first and the votes list only gets what is left over. A poll holds at most 20 dates plus the
        // "none" row, so in practice every date survives and only the votes list is ever shortened;
        // dropping date rows below is the guard for anything that somehow carries more.
        int availableForDates = DISCORD_MESSAGE_LIMIT - header.length();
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
        int usedForMarker = truncated ? TRUNCATED_MARKER.length() : 0;
        String shortenedVotes = truncate(votesLine, availableForDates - usedForDates - usedForMarker);
        // The outer truncate only bites when the header alone is over the limit, which takes a role
        // mention list long enough that there is nothing sensible left to show anyway.
        return truncate(assembleContent(header, reducedDateLines, shortenedVotes, null, truncated), DISCORD_MESSAGE_LIMIT);
    }

    private static String buildHeader(String roleMentionPrefix, Poll poll) {
        return roleMentionPrefix + "Poll" + (poll.isClosed() ? " (closed)" : "") + '\n';
    }

    /** Sorted, space separated {@code <@id>} mentions, or {@code null} when there is nothing to mention. */
    private static @Nullable String mentions(Collection<String> ids) {
        return ids.stream()
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .map(id -> "<@" + id + ">")
                .reduce((a, b) -> a + " " + b)
                .orElse(null);
    }

    private static String buildVotesLine(Set<String> voters) {
        return "Votes: " + Objects.requireNonNullElse(mentions(voters), "(none)");
    }

    private static String buildNotYetVotedLine(@Nullable Collection<String> notYetVotedIds) {
        if (notYetVotedIds == null) {
            return "";
        }
        String mentions = mentions(notYetVotedIds);
        return mentions == null ? "" : "Not yet voted: " + mentions;
    }

    private static List<String> buildDateLinesFull(Poll poll, Set<String> allCurrentVoters) {
        List<String> lines = new ArrayList<>();
        String previous = null;
        for (String date : poll.getRealDates()) {
            addGapLineIfSkipped(lines, previous, date);
            previous = date;
            Set<String> voters = poll.getSelections().getOrDefault(date, Set.of());
            boolean all = !allCurrentVoters.isEmpty() && voters.containsAll(allCurrentVoters);
            String mentions = Objects.requireNonNullElse(mentions(voters), "(none)");
            lines.add((all ? "⭐ " : "- ") + displayDate(date) + ": " + mentions + '\n');
        }
        return lines;
    }

    private static List<String> buildDateLinesCompact(Poll poll, Set<String> allCurrentVoters) {
        List<String> lines = new ArrayList<>();
        String previous = null;
        for (String date : poll.getRealDates()) {
            addGapLineIfSkipped(lines, previous, date);
            previous = date;
            Set<String> voters = poll.getSelections().getOrDefault(date, Set.of());
            // Dropping the mentions must not drop the "everyone is available" marker: the compact
            // view is exactly the case where it is hardest to spot the winning date by eye.
            boolean all = !allCurrentVoters.isEmpty() && voters.containsAll(allCurrentVoters);
            lines.add((all ? "⭐ " : "- ") + displayDate(date) + ": " + voters.size() + " votes\n");
        }
        return lines;
    }

    private static void addGapLineIfSkipped(List<String> lines, @Nullable String previous, String date) {
        if (DateUtil.isGapBetween(previous, date)) {
            lines.add(GAP_LINE);
        }
    }

    private static String buildNoneLineWithMentions(Set<String> noneUsers) {
        return "- None of these dates: " + Objects.requireNonNullElse(mentions(noneUsers), "") + '\n';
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

    /**
     * Shortens {@code value} to at most {@code maxLength} characters. Discord renders a mention like
     * {@code <@123>} or {@code <#123>} as a name only while the whole token is intact, so a cut that
     * lands inside one leaves visible garbage behind; the cut is moved back to drop that mention whole.
     */
    static String truncate(String value, int maxLength) {
        if (maxLength <= 0) {
            return "";
        }
        if (value.length() <= maxLength) {
            return value;
        }
        boolean roomForEllipsis = maxLength > ELLIPSIS.length();
        int cut = roomForEllipsis ? maxLength - ELLIPSIS.length() : maxLength;
        String kept = value.substring(0, cutBeforeSplitToken(value, cut)).stripTrailing();
        return roomForEllipsis ? kept + ELLIPSIS : kept;
    }

    /** Moves {@code cut} back before any {@code <...>} token it would land inside. */
    static int cutBeforeSplitToken(String value, int cut) {
        int openedAt = value.lastIndexOf('<', cut - 1);
        if (openedAt < 0) {
            return cut;
        }
        // A token that closes before the cut is fully included, so only a later '>' means a split.
        int closedAt = value.indexOf('>', openedAt);
        return closedAt >= cut ? openedAt : cut;
    }

    private static String roleMentionPrefix(Poll poll) {
        return poll.getRoleIds().stream().sorted().map(id -> "<@&" + id + ">")
                .reduce((a, b) -> a + " " + b)
                .map(prefix -> prefix + '\n')
                .orElse("");
    }

    public static Optional<MessageCreateFields.File> buildGridImageFile(Poll poll) {
        return buildGridImageFile(poll, List.of());
    }

    public static Optional<MessageCreateFields.File> buildGridImageFile(Poll poll, List<GridImageRenderer.RowProfile> profiles) {
        if (poll.getViewMode() != Poll.ViewMode.GRID && !poll.isClosed()) {
            return Optional.empty();
        }

        try {
            // render() either returns encoded bytes or throws; it never returns an empty array.
            return Optional.of(new ReusableGridFile(GridImageRenderer.render(poll, profiles)));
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

        // There is always at least the "none of these dates" button, so rows is never empty. A last row
        // of two or fewer buttons leaves room for all three controls without spilling past five.
        if (rows.getLast().getChildren().size() <= 2) {
            List<Button> merged = new ArrayList<>();
            rows.getLast().getChildren().stream().map(Button.class::cast).forEach(merged::add);
            merged.addAll(controls);
            rows.set(rows.size() - 1, ActionRow.of(merged));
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
