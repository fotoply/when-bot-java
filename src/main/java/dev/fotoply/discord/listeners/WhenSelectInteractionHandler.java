package dev.fotoply.discord.listeners;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.service.ReminderService;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.SessionStore;
import dev.fotoply.discord.util.DateUtil;
import dev.fotoply.discord.util.PollRender;
import discord4j.common.util.Snowflake;
import discord4j.core.event.domain.interaction.SelectMenuInteractionEvent;
import discord4j.core.object.component.ActionRow;
import discord4j.core.object.component.SelectMenu;
import discord4j.core.object.entity.channel.MessageChannel;
import discord4j.core.spec.MessageCreateMono;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class WhenSelectInteractionHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(WhenSelectInteractionHandler.class);

    private final PollService pollService;
    private final PollAttachmentService pollAttachmentService;
    private final ReminderService reminderService;

    public WhenSelectInteractionHandler(PollService pollService, PollAttachmentService pollAttachmentService, ReminderService reminderService) {
        this.pollService = pollService;
        this.pollAttachmentService = pollAttachmentService;
        this.reminderService = reminderService;
    }

    public Mono<Void> handleSelect(SelectMenuInteractionEvent event) {
        if (InteractionIds.WHEN_FIRST.equals(event.getCustomId())) {
            return onWhenFirstSelect(event);
        }
        if (InteractionIds.WHEN_LAST.equals(event.getCustomId())) {
            return onWhenLastSelect(event);
        }
        return Mono.empty();
    }

    private Mono<Void> onWhenFirstSelect(SelectMenuInteractionEvent event) {
        String userId = event.getInteraction().getUser().getId().asString();
        String channelId = event.getInteraction().getChannelId().asString();
        SessionStore.Session session = pollService.getOrCreateWhenSession(userId, channelId);

        if (event.getValues().isEmpty()) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("No selection received.");
        }

        String selected = event.getValues().getFirst();
        List<String> candidates = forSession(session, pollService.listUpcomingUtcDates(90));

        if (InteractionIds.NAV_FIRST_PREV.equals(selected) || InteractionIds.NAV_FIRST_NEXT.equals(selected)) {
            int shift = InteractionIds.NAV_FIRST_NEXT.equals(selected) ? 23 : -23;
            session.setFirstDateStartIndex(session.getFirstDateStartIndex() + shift);

            String selectedFirst = session.getFirstDate();
            String firstPlaceholder = selectedFirst == null ? "Choose first date" : "First date: " + pollService.formatDateLabel(selectedFirst);
            SelectMenu first = SelectMenu.of(InteractionIds.WHEN_FIRST,
                            pollService.buildFirstDateOptionsPage(candidates, session.getFirstDateStartIndex(), selectedFirst))
                    .withPlaceholder(firstPlaceholder)
                    .withMinValues(1)
                    .withMaxValues(1);

            SelectMenu last = SelectMenu.of(InteractionIds.WHEN_LAST, List.of(SelectMenu.Option.of("Select first date first", "disabled")))
                    .disabled()
                    .withMinValues(1)
                    .withMaxValues(1)
                    .withPlaceholder("Choose last date");

            return event.edit()
                    .withContent("Select a date range")
                    .withComponents(List.of(ActionRow.of(first), ActionRow.of(last)));
        }

        if (!pollService.isIsoDate(selected)) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Invalid first date.");
        }

        session.setFirstDate(selected);
        List<SelectMenu.Option> options = new ArrayList<>();
        List<String> all = forSession(session, pollService.listUpcomingUtcDates(120));
        int start = Math.max(0, all.indexOf(selected));
        for (int i = 0; i < 20 && start + i < all.size(); i++) {
            String date = all.get(start + i);
            options.add(SelectMenu.Option.of(pollService.formatDateLabel(date), date));
        }

        SelectMenu first = SelectMenu.of(InteractionIds.WHEN_FIRST,
                        pollService.buildFirstDateOptionsPage(candidates, session.getFirstDateStartIndex(), selected))
                .withPlaceholder("First date: " + pollService.formatDateLabel(selected))
                .withMinValues(1)
                .withMaxValues(1);

        SelectMenu last = SelectMenu.of(InteractionIds.WHEN_LAST, options)
                .withPlaceholder("Choose last date")
                .withMinValues(1)
                .withMaxValues(1)
                .disabled(false);

        return event.edit()
                .withContent("Select a date range")
                .withComponents(List.of(ActionRow.of(first), ActionRow.of(last)));
    }

    /** Narrows {@code dates} to the weekend days when the setup is weekends only. */
    private static List<String> forSession(SessionStore.Session session, List<String> dates) {
        return session.isWeekendsOnly() ? DateUtil.weekendsOnly(dates) : dates;
    }

    private Mono<Void> onWhenLastSelect(SelectMenuInteractionEvent event) {
        String userId = event.getInteraction().getUser().getId().asString();
        String sessionChannelId = event.getInteraction().getChannelId().asString();
        SessionStore.Session session = pollService.findWhenSession(userId, sessionChannelId);
        if (session == null || session.getFirstDate() == null) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Select first date before selecting last date.");
        }

        if (event.getValues().isEmpty()) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("No selection received.");
        }

        String first = session.getFirstDate();
        String last = event.getValues().getFirst();
        if (!pollService.isIsoDate(last) || last.compareTo(first) < 0) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Last date must be on or after first date.");
        }

        List<String> range = forSession(session, pollService.buildDateRangeInclusive(first, last));
        if (range.isEmpty() || range.size() > 20) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent(session.isWeekendsOnly()
                            ? "Range must include 1-20 weekend days."
                            : "Range must be 1-20 days inclusive.");
        }

        return event.deferEdit()
                .then(event.getInteraction().getChannel()
                        .ofType(MessageChannel.class)
                        .flatMap(channel -> {
                            try {
                                String guildId = event.getInteraction().getGuildId().map(Snowflake::asString).orElse(null);
                                if (session.getRoleIds().isEmpty() && guildId != null) {
                                    pollService.findDefaultRoleForChannel(guildId, channel.getId().asString())
                                            .ifPresent(role -> session.getRoleIds().add(role));
                                }

                                Poll poll = pollService.createPollForDateRange(channel.getId().asString(), userId, range, session.getRoleIds());
                                Mono<Set<String>> nonRespondersMono = reminderService == null
                                        ? Mono.just(Set.of())
                                        : reminderService.nonRespondersForPoll(poll).defaultIfEmpty(Set.of());
                                return nonRespondersMono
                                        .flatMap(nonResponders -> pollAttachmentService.buildGridImageFile(poll, event.getInteraction().getGuildId(), event.getClient())
                                                .flatMap(gridImage -> {
                                                    MessageCreateMono createMono = channel.createMessage(PollRender.buildContent(poll, nonResponders))
                                                            .withComponents(PollRender.buildComponents(poll));
                                                    if (gridImage.isPresent()) {
                                                        createMono = createMono.withFiles(gridImage.get());
                                                    }
                                                    return createMono;
                                                }))
                                        .flatMap(posted -> {
                                            try {
                                                pollService.linkPollMessage(poll.getId(), channel.getId().asString(), posted.getId().asString());
                                                pollService.clearWhenSession(userId, sessionChannelId);
                                                pollService.recordPollActivity(poll.getId());
                                            } catch (Exception persistError) {
                                                LOGGER.warn("Failed finalizing created poll {} for user {}", poll.getId(), userId, persistError);
                                                return Mono.empty();
                                            }
                                            return event.deleteReply().onErrorResume(deleteError -> {
                                                LOGGER.warn("Failed deleting deferred setup reply for poll {}", poll.getId(), deleteError);
                                                return Mono.empty();
                                            });
                                        })
                                        .onErrorResume(createError -> {
                                            LOGGER.warn("Failed posting poll message for poll {}", poll.getId(), createError);
                                            try {
                                                pollService.removePoll(poll.getId());
                                            } catch (Exception cleanupError) {
                                                LOGGER.warn("Failed cleaning up poll {} after post error", poll.getId(), cleanupError);
                                            }
                                            return Mono.empty();
                                        });
                            } catch (Exception creationError) {
                                LOGGER.warn("Failed creating poll for user {} in channel {}", userId, channel.getId().asString(), creationError);
                                return Mono.empty();
                            }
                        })
                        .switchIfEmpty(Mono.fromRunnable(() -> LOGGER.warn("Poll creation requires a guild text channel for user {}", userId))));
    }
}

