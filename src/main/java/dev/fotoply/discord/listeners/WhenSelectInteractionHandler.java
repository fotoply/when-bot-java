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
    private static final String POST_FAILED = "Could not post the poll in this channel. "
            + "Check that the bot can see it and send messages there, then run /when again.";

    private final PollService pollService;
    private final PollMessageService pollMessageService;

    public WhenSelectInteractionHandler(PollService pollService, PollMessageService pollMessageService) {
        this.pollService = pollService;
        this.pollMessageService = pollMessageService;
    }

    public Mono<Void> handleSelect(SelectMenuInteractionEvent event) {
        String customId = event.getCustomId();
        // The bare ids belong to setup messages from before the state moved into the ids.
        boolean first = InteractionIds.WHEN_FIRST.equals(customId) || customId.startsWith(InteractionIds.WHEN_FIRST_PREFIX);
        boolean last = InteractionIds.WHEN_LAST.equals(customId) || customId.startsWith(InteractionIds.WHEN_LAST_PREFIX);
        if (!first && !last) {
            return Mono.empty();
        }
        // /when refuses to start outside a server, so a setup select without one is forged or left over.
        if (event.getInteraction().getGuildId().isEmpty()) {
            return Replies.ephemeral(event, WhenSetup.SERVER_ONLY);
        }
        return first ? onWhenFirstSelect(event) : onWhenLastSelect(event);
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
        if (WhenSetup.isEveryone(setup.roleId(), event.getInteraction().getGuildId())) {
            return Replies.ephemeral(event, WhenSetup.EVERYONE_REFUSED);
        }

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
        if (WhenSetup.isEveryone(setup.roleId(), event.getInteraction().getGuildId())) {
            return Replies.ephemeral(event, WhenSetup.EVERYONE_REFUSED);
        }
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
                        .switchIfEmpty(Mono.<MessageChannel>fromRunnable(() ->
                                LOGGER.warn("Poll creation requires a guild text channel for user {}", userId)))
                        .flatMap(channel -> createAndPost(event, setup, range, channel, userId))
                        .defaultIfEmpty(false)
                        .onErrorResume(lookupError -> {
                            LOGGER.warn("Failed resolving the channel to create a poll for user {}", userId, lookupError);
                            return Mono.just(false);
                        })
                        .flatMap(created -> created
                                ? event.deleteReply()
                                : event.editReply().withContentOrNull(POST_FAILED).withComponents(List.of()).then())
                        .onErrorResume(replyError -> {
                            LOGGER.warn("Failed answering the setup of user {}", userId, replyError);
                            return Mono.empty();
                        }));
    }

    /** Creates the poll and posts its message; false when no poll came out of it, with nothing left behind. */
    private Mono<Boolean> createAndPost(SelectMenuInteractionEvent event, WhenSetup setup, List<LocalDate> range,
                                        MessageChannel channel, String userId) {
        Poll poll;
        try {
            String guildId = event.getInteraction().getGuildId().map(Snowflake::asString).orElse(null);
            Set<String> roleIds = new LinkedHashSet<>();
            if (setup.roleId() != null) {
                roleIds.add(setup.roleId());
            } else {
                pollService.findDefaultRoleForChannel(channel.getId().asString())
                        .filter(roleId -> !roleId.equals(guildId))
                        .ifPresent(roleIds::add);
            }
            poll = pollService.createPollForDateRange(channel.getId().asString(), guildId, userId, range, roleIds);
        } catch (Exception creationError) {
            LOGGER.warn("Failed creating poll for user {} in channel {}", userId, channel.getId().asString(), creationError);
            return Mono.just(false);
        }

        Poll created = poll;
        return pollMessageService.post(channel, created, event.getInteraction().getGuildId())
                .flatMap(posted -> {
                    try {
                        pollService.linkPollMessage(created.getId(), channel.getId().asString(), posted.getId().asString());
                        pollService.recordPollActivity(created.getId());
                    } catch (Exception persistError) {
                        LOGGER.warn("Failed finalizing created poll {} for user {}", created.getId(), userId, persistError);
                        removeQuietly(created);
                        return posted.delete().onErrorResume(deleteError -> {
                            LOGGER.warn("Failed deleting the message of poll {} after finalizing failed", created.getId(), deleteError);
                            return Mono.empty();
                        }).thenReturn(false);
                    }
                    return Mono.just(true);
                })
                .onErrorResume(createError -> {
                    LOGGER.warn("Failed posting poll message for poll {}", created.getId(), createError);
                    removeQuietly(created);
                    return Mono.just(false);
                });
    }

    private void removeQuietly(Poll poll) {
        try {
            pollService.removePoll(poll.getId());
        } catch (Exception cleanupError) {
            LOGGER.warn("Failed cleaning up poll {} after it could not be created", poll.getId(), cleanupError);
        }
    }
}
