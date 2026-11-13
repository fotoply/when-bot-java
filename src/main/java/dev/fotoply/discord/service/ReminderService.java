package dev.fotoply.discord.service;

import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.PollStore;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.object.entity.Member;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.GuildMessageChannel;
import discord4j.core.spec.legacy.LegacyMessageReferenceSpec;
import discord4j.discordjson.json.MessageReferenceData;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class ReminderService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ReminderService.class);

    /** Guard rail for a single poll's reminder work, so one wedged channel cannot stall the sweep. */
    private static final Duration PER_POLL_TIMEOUT = Duration.ofSeconds(60);

    /** Half of the hourly sweep period; see {@link #isDue}. */
    static final long SWEEP_TOLERANCE_MS = 30 * 60_000L;

    /** People get a moment to answer a brand new poll before a scheduled sweep may nag them. */
    static final Duration NEW_POLL_COOLDOWN = Duration.ofMinutes(5);

    private final GatewayDiscordClient client;
    private final PollStore pollStore;
    private final ConfigService configService;
    private final Clock clock;

    public ReminderService(GatewayDiscordClient client, PollStore pollStore, ConfigService configService, Clock clock) {
        this.client = client;
        this.pollStore = pollStore;
        this.configService = configService;
        this.clock = clock;
    }

    /**
     * Whether a poll's non-responders should be reminded now. A forced reminder ignores the channel's
     * schedule altogether; everything else respects it, and leaves a freshly created poll alone.
     */
    static boolean shouldSendReminder(boolean force, ChannelSettings.Reminders settings, long createdAtEpochMs,
                                      @Nullable Long lastRemindedEpochMs, Instant now) {
        if (force) {
            return true;
        }
        if (!settings.enabled()) {
            return false;
        }
        if (now.toEpochMilli() - createdAtEpochMs < NEW_POLL_COOLDOWN.toMillis()) {
            return false;
        }
        return isDue(settings.intervalHours(), settings.startTime(), lastRemindedEpochMs, now);
    }

    static boolean isDue(int intervalHours, @Nullable String startTime, @Nullable Long lastRemindedEpochMs, Instant now) {
        if (startTime == null) {
            if (lastRemindedEpochMs == null) {
                return true;
            }
            long intervalMs = Math.max(1, intervalHours) * 3_600_000L;
            // The reminder time is stamped when the poll's turn comes in a sweep, so the next sweep can
            // reach the same poll a little sooner and find the interval not quite elapsed. Sweeps are
            // hourly, so anything within half a sweep of the interval belongs to this sweep rather
            // than the next one.
            return now.toEpochMilli() - lastRemindedEpochMs >= intervalMs - SWEEP_TOLERANCE_MS;
        }

        Long slot = currentSlot(intervalHours, startTime, now);
        if (slot == null) {
            return false;
        }
        // Due once per slot: a reminder sent before the slot opened does not count for it.
        return lastRemindedEpochMs == null || lastRemindedEpochMs < slot;
    }

    /** Start (epoch millis) of the reminder slot that is open at {@code now}, or null between slots. */
    static @Nullable Long currentSlot(int intervalHours, String startTime, Instant now) {
        try {
            // Slots are laid out from one fixed anchor (the start time on the epoch day) rather than from
            // today's start time. Re-anchoring every day would turn any interval of 24h or more into a
            // daily reminder, and leave a short uneven gap around midnight for intervals that do not
            // divide 24.
            long anchor = LocalTime.parse(startTime).toSecondOfDay() * 1_000L;
            long nowEpoch = now.toEpochMilli();
            long interval = Math.max(1, intervalHours) * 3_600_000L;
            long slot = anchor + Math.floorDiv(nowEpoch - anchor, interval) * interval;
            if (nowEpoch - slot >= 3_600_000L) {
                return null;
            }
            return slot;
        } catch (Exception parseError) {
            LOGGER.warn("Invalid reminder startTime '{}' for intervalHours {}", startTime, intervalHours, parseError);
            return null;
        }
    }

    public Mono<Integer> sendReminders(boolean force, String channelFilterId) {
        return Flux.defer(() -> {
                    List<Poll> openPolls = pollStore.openPolls();
                    LOGGER.info("Reminder sweep start: force={}, channelFilterId={}, openPollCount={}", force, channelFilterId, openPolls.size());
                    return Flux.fromIterable(openPolls);
                })
                .filter(poll -> channelFilterId == null || channelFilterId.equals(poll.getChannelId()))
                // Polls are processed one at a time to stay friendly to rate limits, so a single poll
                // that never completes would starve every channel behind it. Bound each one.
                .concatMap(poll -> processPollReminder(poll, force)
                        .timeout(perPollTimeout(), Mono.fromSupplier(() -> {
                            LOGGER.warn("Reminder processing timed out after {} for poll {}, continuing sweep", perPollTimeout(), poll.getId());
                            return 0;
                        }))
                        .onErrorResume(error -> {
                            LOGGER.warn("Reminder processing failed for poll {}", poll.getId(), error);
                            return Mono.just(0);
                        }))
                .reduce(0, Integer::sum)
                .defaultIfEmpty(0)
                .doOnNext(total -> LOGGER.info("Reminder sweep end: force={}, channelFilterId={}, pollBatchesReminded={}", force, channelFilterId, total));
    }

    protected Duration perPollTimeout() {
        return PER_POLL_TIMEOUT;
    }

    public Mono<PollResponseStatus> responseStatusForPoll(Poll poll) {
        return eligibleMembersForPoll(poll)
                .map(members -> {
                    Set<String> responders = poll.voters();
                    LinkedHashSet<String> eligible = new LinkedHashSet<>();
                    for (Member member : members) {
                        if (member.isBot()) {
                            continue;
                        }
                        if (!memberMatchesRoles(member, poll.getRoleIds())) {
                            continue;
                        }
                        eligible.add(member.getId().asString());
                    }
                    LinkedHashSet<String> missing = new LinkedHashSet<>();
                    for (String userId : eligible) {
                        if (!responders.contains(userId)) {
                            missing.add(userId);
                        }
                    }
                    LOGGER.info("Reminder response status: pollId={}, channelId={}, roleScope={}, fetchedMembers={}, eligibleCount={}, responderCount={}, nonResponderCount={}",
                            poll.getId(),
                            poll.getChannelId(),
                            poll.getRoleIds(),
                            members.size(),
                            eligible.size(),
                            responders.size(),
                            missing.size());
                    return new PollResponseStatus(Set.copyOf(eligible), Set.copyOf(responders), Set.copyOf(missing));
                });
    }

    private Mono<List<Member>> eligibleMembersForPoll(Poll poll) {
        return client.getChannelById(Snowflake.of(poll.getChannelId()))
                .ofType(GuildMessageChannel.class)
                .flatMap(channel -> channel.getMembers().collectList()
                        .doOnNext(channelMembers -> LOGGER.info(
                                "Reminder eligibility base members: channelId={}, pollId={}, channelMemberCount={}",
                                poll.getChannelId(), poll.getId(), channelMembers.size())))
                .defaultIfEmpty(List.of());
    }

    public Mono<Set<String>> nonRespondersForPoll(Poll poll) {
        return responseStatusForPoll(poll).map(PollResponseStatus::nonResponderIds);
    }

    /**
     * The non-responders for display in the poll message. The message is worth showing without that
     * list, so a member lookup that fails or comes back empty yields nobody rather than an error.
     */
    public Mono<Set<String>> nonRespondersForDisplay(Poll poll) {
        return nonRespondersForPoll(poll)
                .onErrorResume(error -> {
                    LOGGER.warn("Failed resolving who has not voted yet on poll {}, leaving the list out", poll.getId(), error);
                    return Mono.empty();
                })
                .defaultIfEmpty(Set.of());
    }

    protected boolean memberMatchesRoles(Member member, Set<String> targetRoleIds) {
        if (targetRoleIds == null || targetRoleIds.isEmpty()) {
            return true;
        }
        Set<String> memberRoles = member.getRoleIds().stream().map(Snowflake::asString).collect(Collectors.toSet());
        for (String roleId : targetRoleIds) {
            if (memberRoles.contains(roleId)) {
                return true;
            }
        }
        return false;
    }

    protected Mono<Integer> processPollReminder(Poll poll, boolean force) {
        String channelId = poll.getChannelId();
        ChannelSettings.Reminders settings = configService.settings(channelId).reminders();
        Instant now = clock.instant();
        boolean due = shouldSendReminder(force, settings, poll.getCreatedAt(), poll.getLastRemindedAt(), now);
        LOGGER.info("Reminder due check: pollId={}, channelId={}, force={}, settings={}, lastRemindedAt={}, due={}",
                poll.getId(), channelId, force, settings, poll.getLastRemindedAt(), due);
        if (!due) {
            return Mono.just(0);
        }

        return nonRespondersForPoll(poll)
                .flatMap(nonResponders -> {
                    LOGGER.info("Reminder non-responder set: pollId={}, channelId={}, nonResponderCount={}, nonResponderIds={}",
                            poll.getId(), channelId, nonResponders.size(), nonResponders);
                    if (nonResponders.isEmpty()) {
                        return deleteTrackedReminder(poll).thenReturn(0);
                    }

                    return client.getChannelById(Snowflake.of(channelId))
                            .ofType(GuildMessageChannel.class)
                            .flatMap(channel -> deleteTrackedReminder(channel, poll)
                                    .then(sendMentionMessages(channel, poll, nonResponders).defaultIfEmpty(List.of()))
                                    .flatMap(reminderIds -> {
                                        try {
                                            pollStore.setLastRemindedAt(poll.getId(), now.toEpochMilli());
                                            if (!reminderIds.isEmpty()) {
                                                pollStore.setReminderMessageIds(poll.getId(), reminderIds);
                                            }
                                        } catch (Exception e) {
                                            LOGGER.warn("Failed to persist reminder state for {}", poll.getId(), e);
                                        }
                                        return Mono.just(1);
                                    }))
                            .switchIfEmpty(Mono.just(0));
                });
    }

    public Mono<Void> deleteTrackedReminder(Poll poll) {
        if (poll.getReminderMessageIds().isEmpty()) {
            return Mono.empty();
        }

        // A channel that cannot be reached leaves nothing to delete; it must not stop a poll from closing.
        return client.getChannelById(Snowflake.of(poll.getChannelId()))
                .ofType(GuildMessageChannel.class)
                .flatMap(channel -> deleteTrackedReminder(channel, poll))
                .onErrorResume(lookupError -> {
                    LOGGER.warn("Failed to reach the channel to delete the reminder of poll {}", poll.getId(), lookupError);
                    return Mono.empty();
                });
    }

    protected Mono<Void> deleteTrackedReminder(GuildMessageChannel channel, Poll poll) {
        List<String> previousMessageIds = poll.getReminderMessageIds();
        if (previousMessageIds.isEmpty()) {
            return Mono.empty();
        }

        // One message that is already gone must not keep the others in the channel.
        return Flux.fromIterable(previousMessageIds)
                .concatMap(previousMessageId -> channel.getMessageById(Snowflake.of(previousMessageId))
                        .flatMap(Message::delete)
                        .onErrorResume(deleteError -> {
                            LOGGER.warn("Failed to delete prior reminder message {} for poll {}", previousMessageId, poll.getId(), deleteError);
                            return Mono.empty();
                        }))
                .then(Mono.fromRunnable(() -> {
                    try {
                        pollStore.setReminderMessageIds(poll.getId(), List.of());
                    } catch (Exception e) {
                        LOGGER.warn("Failed clearing reminder message id for {}", poll.getId(), e);
                    }
                }));
    }

    protected Mono<List<String>> sendMentionMessages(GuildMessageChannel channel, Poll poll, Set<String> userIds) {
        String prefix = "Reminder: please respond to the poll" + (poll.getMessageId() != null ? " above" : "") + "\n";

        List<String> chunks = splitMentions(userIds, 2000 - prefix.length());
        if (chunks.isEmpty()) {
            return Mono.empty();
        }

        MessageReferenceData replyReference = replyReferenceFor(channel, poll);

        return Flux.fromIterable(chunks)
                .concatMap(chunk -> sendMentionChunk(channel, prefix + chunk, replyReference))
                .map(message -> message.getId().asString())
                // Collecting all of them matters twice: every message has to be tracked to be removed
                // later, and next() would cancel the flux as soon as the first message lands, silently
                // dropping every non-responder who did not fit into it.
                .collectList();
    }

    /**
     * Falls back to a plain channel message per chunk. Retrying the whole batch instead would re-ping
     * everyone who was already mentioned by a chunk that went out fine.
     */
    private Mono<Message> sendMentionChunk(GuildMessageChannel channel, String content, @Nullable MessageReferenceData replyReference) {
        if (replyReference == null) {
            return channel.createMessage(content);
        }
        return Mono.defer(() -> channel.createMessage(content).withMessageReference(replyReference))
                .onErrorResume(error -> {
                    LOGGER.warn("Failed replying to the poll message for reminders, falling back to a channel message", error);
                    return channel.createMessage(content);
                });
    }

    private @Nullable MessageReferenceData replyReferenceFor(GuildMessageChannel channel, Poll poll) {
        String pollMessageId = poll.getMessageId();
        if (pollMessageId == null || pollMessageId.isBlank()) {
            return null;
        }
        try {
            return new LegacyMessageReferenceSpec()
                    .setMessageId(Snowflake.of(pollMessageId))
                    .setChannelId(channel.getId())
                    .setFailIfNotExists(false)
                    .asRequest();
        } catch (Exception invalidReference) {
            LOGGER.warn("Invalid poll message reference {} for reminder reply", pollMessageId, invalidReference);
            return null;
        }
    }

    protected List<String> splitMentions(Set<String> users, int maxLen) {
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String userId : users) {
            String mention = "<@" + userId + ">";
            int additional = current.isEmpty() ? mention.length() : mention.length() + 1;
            if (!current.isEmpty() && current.length() + additional > maxLen) {
                chunks.add(current.toString());
                current = new StringBuilder();
            }
            if (!current.isEmpty()) {
                current.append(' ');
            }
            current.append(mention);
        }
        if (!current.isEmpty()) {
            chunks.add(current.toString());
        }
        return chunks;
    }

    public record PollResponseStatus(
            Set<String> eligibleIds,
            Set<String> responderIds,
            Set<String> nonResponderIds
    ) {
        public boolean everyoneEligibleResponded() {
            return !eligibleIds.isEmpty() && nonResponderIds.isEmpty();
        }
    }
}


