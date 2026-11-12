package dev.fotoply.discord.listeners;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.service.PollMessageService;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.util.DateUtil;
import discord4j.common.util.Snowflake;
import discord4j.core.event.domain.interaction.SelectMenuInteractionEvent;
import discord4j.core.object.entity.channel.MessageChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class WhenSelectInteractionHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(WhenSelectInteractionHandler.class);

    private static final String UNAVAILABLE = "That date is no longer available. Run /when again.";

    private final PollService pollService;
    private final PollMessageService pollMessageService;

    public WhenSelectInteractionHandler(PollService pollService, PollMessageService pollMessageService) {
        this.pollService = pollService;
        this.pollMessageService = pollMessageService;
    }

    public Mono<Void> handleSelect(SelectMenuInteractionEvent event) {
        String customId = event.getCustomId();
        // The bare ids belong to setup messages from before the state moved into the ids.
        if (InteractionIds.WHEN_FIRST.equals(customId) || customId.startsWith(InteractionIds.WHEN_FIRST_PREFIX)) {
            return onWhenFirstSelect(event);
        }
        if (InteractionIds.WHEN_LAST.equals(customId) || customId.startsWith(InteractionIds.WHEN_LAST_PREFIX)) {
            return onWhenLastSelect(event);
        }
        return Mono.empty();
    }

    /** Old setup messages and tampered ids carry no usable state, so there is nothing safe to act on. */
    private static Mono<Void> replyExpired(SelectMenuInteractionEvent event) {
        return Replies.ephemeral(event, "This setup has expired. Run /when again.");
    }

    private Mono<Void> onWhenFirstSelect(SelectMenuInteractionEvent event) {
        Optional<WhenSetup> parsed = WhenSetup.parseFirst(event.getCustomId());
        if (parsed.isEmpty()) {
            return replyExpired(event);
        }
        WhenSetup setup = parsed.get();

        if (event.getValues().isEmpty()) {
            return Replies.ephemeral(event, "No selection received.");
        }

        String selected = event.getValues().getFirst();
        List<LocalDate> candidates = WhenSetupMenus.firstDateCandidates(pollService, setup);
        boolean navigation = InteractionIds.NAV_FIRST_PREV.equals(selected) || InteractionIds.NAV_FIRST_NEXT.equals(selected);
        // The menu may have been on screen for days: dates that dropped out of the offer are refused.
        Optional<LocalDate> chosen = navigation ? Optional.empty() : DateUtil.parseIso(selected).filter(candidates::contains);
        boolean stale = (setup.firstDate() != null && !candidates.contains(setup.firstDate()))
                || (!navigation && chosen.isEmpty());
        if (stale) {
            return Replies.ephemeral(event, UNAVAILABLE);
        }

        WhenSetup next;
        if (navigation) {
            int shift = InteractionIds.NAV_FIRST_NEXT.equals(selected) ? WhenSetupMenus.FIRST_PAGE_SIZE : -WhenSetupMenus.FIRST_PAGE_SIZE;
            next = setup.withPageStart(Math.max(0, Math.min(setup.pageStart() + shift, WhenSetup.MAX_PAGE_START)));
        } else {
            next = setup.withFirstDate(chosen.orElseThrow());
        }

        return event.edit()
                .withContent("Select a date range")
                .withComponents(WhenSetupMenus.build(pollService, next));
    }

    private Mono<Void> onWhenLastSelect(SelectMenuInteractionEvent event) {
        Optional<WhenSetup> parsed = WhenSetup.parseLast(event.getCustomId());
        if (parsed.isEmpty()) {
            return replyExpired(event);
        }
        WhenSetup setup = parsed.get();
        String userId = event.getInteraction().getUser().getId().asString();

        if (event.getValues().isEmpty()) {
            return Replies.ephemeral(event, "No selection received.");
        }

        // The menu may have been on screen for days: a first date that dropped out of the offer would
        // start the poll in the past.
        if (!WhenSetupMenus.firstDateCandidates(pollService, setup).contains(setup.firstDate())) {
            return Replies.ephemeral(event, UNAVAILABLE);
        }

        LocalDate first = setup.firstDate();
        Optional<LocalDate> last = DateUtil.parseIso(event.getValues().getFirst());
        if (last.isEmpty() || last.get().isBefore(first)) {
            return Replies.ephemeral(event, "Last date must be on or after first date.");
        }

        List<LocalDate> fullRange = pollService.buildDateRangeInclusive(first, last.get());
        List<LocalDate> range = setup.weekendsOnly() ? DateUtil.weekendsOnly(fullRange) : fullRange;
        if (range.isEmpty() || range.size() > 20) {
            return Replies.ephemeral(event, setup.weekendsOnly()
                    ? "Range must include 1-20 weekend days."
                    : "Range must be 1-20 days inclusive.");
        }

        return event.deferEdit()
                .then(event.getInteraction().getChannel()
                        .ofType(MessageChannel.class)
                        .flatMap(channel -> {
                            try {
                                String guildId = event.getInteraction().getGuildId().map(Snowflake::asString).orElse(null);
                                Set<String> roleIds = new LinkedHashSet<>();
                                if (setup.roleId() != null) {
                                    roleIds.add(setup.roleId());
                                } else {
                                    pollService.findDefaultRoleForChannel(channel.getId().asString()).ifPresent(roleIds::add);
                                }

                                Poll poll = pollService.createPollForDateRange(channel.getId().asString(), guildId, userId, range, roleIds);
                                return pollMessageService.post(channel, poll, event.getInteraction().getGuildId())
                                        .flatMap(posted -> {
                                            try {
                                                pollService.linkPollMessage(poll.getId(), channel.getId().asString(), posted.getId().asString());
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
