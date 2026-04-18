package dev.fotoply.discord.util;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.store.Poll;
import discord4j.core.object.component.ActionRow;
import discord4j.core.object.component.Button;
import discord4j.core.object.component.TopLevelMessageComponent;
import discord4j.core.spec.MessageCreateFields;

import java.io.ByteArrayInputStream;
import java.util.*;

public final class PollRender {

    public static final String GRID_IMAGE_FILENAME = "poll-grid.png";

    private PollRender() {
    }

    public static String buildContent(Poll poll) {
        String roleMentionPrefix = roleMentionPrefix(poll);

        if (poll.getViewMode() == Poll.ViewMode.GRID && !poll.isClosed()) {
            StringBuilder grid = new StringBuilder();
            grid.append(roleMentionPrefix);
            grid.append("Poll (grid view)");
            if (poll.isClosed()) {
                grid.append(" (closed)");
            }
            return grid.toString();
        }

        StringBuilder builder = new StringBuilder();
        builder.append(roleMentionPrefix);
        builder.append("Poll");
        if (poll.isClosed()) {
            builder.append(" (closed)");
        }
        builder.append('\n');

        Set<String> allCurrentVoters = poll.voters();

        for (String date : poll.getRealDates()) {
            Set<String> voters = poll.getSelections().getOrDefault(date, Set.of());
            boolean all = !allCurrentVoters.isEmpty() && voters.containsAll(allCurrentVoters);
            builder.append(all ? "⭐ " : "- ")
                    .append(displayDate(date))
                    .append(": ")
                    .append(voters.stream().sorted().map(id -> "<@" + id + ">")
                            .reduce((a, b) -> a + " " + b).orElse("(none)"))
                    .append('\n');
        }

        Set<String> noneUsers = poll.getSelections().getOrDefault(Poll.NONE, Set.of());
        if (!noneUsers.isEmpty()) {
            builder.append("- None of these dates: ")
                    .append(noneUsers.stream().sorted().map(id -> "<@" + id + ">").reduce((a, b) -> a + " " + b).orElse(""))
                    .append('\n');
        }

        builder.append("Votes: ")
                .append(allCurrentVoters.stream().sorted().map(id -> "<@" + id + ">")
                        .reduce((a, b) -> a + " " + b).orElse("(none)"));

        String content = builder.toString();
        if (content.length() <= 2000) {
            return content;
        }

        StringBuilder compact = new StringBuilder();
        compact.append(roleMentionPrefix);
        compact.append("Poll");
        if (poll.isClosed()) {
            compact.append(" (closed)");
        }
        compact.append('\n');
        for (String date : poll.getRealDates()) {
            compact.append("- ").append(displayDate(date)).append(": ")
                    .append(poll.getSelections().getOrDefault(date, Set.of()).size())
                    .append(" votes\n");
        }
        compact.append("Votes: ").append(allCurrentVoters.size());
        if (compact.length() <= 2000) {
            return compact.toString();
        }
        return compact.substring(0, 1983) + "... (truncated)";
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
                return Optional.empty();
            }
            return Optional.of(MessageCreateFields.File.of(GRID_IMAGE_FILENAME, new ByteArrayInputStream(png)));
        } catch (RuntimeException _) {
            // Fall back to text-only rendering if image generation fails.
            return Optional.empty();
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
