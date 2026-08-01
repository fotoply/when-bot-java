package dev.fotoply.discord.service;

import dev.fotoply.discord.ChannelConfigKeys;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.PollStore;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.object.entity.Member;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.GuildMessageChannel;
import discord4j.core.spec.legacy.LegacyMessageReferenceSpec;
import discord4j.discordjson.json.MessageReferenceData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class ReminderService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ReminderService.class);

    /** Guard rail for a single poll's reminder work, so one wedged channel cannot stall the sweep. */
    private static final Duration PER_POLL_TIMEOUT = Duration.ofSeconds(60);

    private final GatewayDiscordClient client;
    private final PollStore pollStore;

    public ReminderService(GatewayDiscordClient client, PollStore pollStore) {
        this.client = client;
        this.pollStore = pollStore;
    }

    static boolean shouldSendReminder(boolean force, boolean enabled, int intervalHours, String startTime, Long lastSentEpochMs,
                                      String lastSlot, Instant now) {
        if (force) {
            return true;
        }
        if (!enabled) {
            return false;
        }
        return isDue(intervalHours, startTime, lastSentEpochMs, lastSlot, now);
    }

    static boolean isDue(int intervalHours, String startTime, Long lastSentEpochMs, String lastSlot, Instant now) {
        if (startTime == null) {
            if (lastSentEpochMs == null) {
                return true;
            }
            long intervalMs = Math.max(1, intervalHours) * 3_600_000L;
            return now.toEpochMilli() - lastSentEpochMs >= intervalMs;
        }

        String slot = currentSlot(intervalHours, startTime, now);
        if (slot == null) {
            return false;
        }
        return !slot.equals(lastSlot);
    }

    static String currentSlot(int intervalHours, String startTime, Instant now) {
        try {
            LocalTime anchorTime = LocalTime.parse(startTime);
            LocalDate date = LocalDate.ofInstant(now, ZoneOffset.UTC);
            long nowEpoch = now.toEpochMilli();
            long anchor = date.atTime(anchorTime).toInstant(ZoneOffset.UTC).toEpochMilli();
            long interval = Math.max(1, intervalHours) * 3_600_000L;
            long delta = nowEpoch - anchor;
            if (delta < 0) {
                long stepsBack = ((-delta) + interval - 1) / interval;
                anchor -= stepsBack * interval;
                delta = nowEpoch - anchor;
            }
            long stepsForward = delta / interval;
            anchor += stepsForward * interval;
            long distance = nowEpoch - anchor;
            if (distance >= 3_600_000L) {
                return null;
            }
            return Long.toString(anchor);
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
                .doOnNext(poll -> LOGGER.info("Reminder sweep evaluating pollId={}, channelId={}, closed={}, roleScopeSize={}",
                        poll.getId(),
                        poll.getChannelId(),
                        poll.isClosed(),
                        poll.getRoleIds() == null ? 0 : poll.getRoleIds().size()))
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
        return reminderConfig(poll.getChannelId())
                .flatMap(config -> processPollReminder(poll, force, config));
    }

    private Mono<Integer> processPollReminder(Poll poll, boolean force, ReminderConfig config) {
        String channelId = poll.getChannelId();
        Instant now = Instant.now();
        boolean due = shouldSendReminder(force, config.enabled(), config.intervalHours(), config.startTime(), config.lastSentEpochMs(), config.lastSlot(), now);
        LOGGER.info("Reminder due check: pollId={}, channelId={}, force={}, enabled={}, intervalHours={}, startTime={}, lastSentEpochMs={}, lastSlot={}, due={}",
                poll.getId(),
                channelId,
                force,
                config.enabled(),
                config.intervalHours(),
                config.startTime(),
                config.lastSentEpochMs(),
                config.lastSlot(),
                due);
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
                                    .then(sendMentionMessages(channel, poll, nonResponders).defaultIfEmpty(""))
                                    .flatMap(firstReminderId -> {
                                        if (!firstReminderId.isBlank()) {
                                            try {
                                                pollStore.setReminderMessageId(poll.getId(), firstReminderId);
                                            } catch (Exception e) {
                                                LOGGER.warn("Failed to persist reminder message id for {}", poll.getId(), e);
                                            }
                                        }

                                        String nowEpoch = Long.toString(now.toEpochMilli());
                                        pollStore.setChannelConfig(config.guildId(), channelId, ChannelConfigKeys.REMINDERS_LAST_SENT, nowEpoch);
                                        if (config.startTime() != null) {
                                            String slot = currentSlot(config, now);
                                            if (slot != null) {
                                                pollStore.setChannelConfig(config.guildId(), channelId, ChannelConfigKeys.REMINDERS_LAST_SLOT, slot);
                                            }
                                        }

                                        return Mono.just(1);
                                    }))
                            .switchIfEmpty(Mono.just(0));
                });
    }

    protected Mono<Void> deleteTrackedReminder(Poll poll) {
        String previousMessageId = poll.getReminderMessageId();
        if (previousMessageId == null || previousMessageId.isBlank()) {
            return Mono.empty();
        }

        return client.getChannelById(Snowflake.of(poll.getChannelId()))
                .ofType(GuildMessageChannel.class)
                .flatMap(channel -> deleteTrackedReminder(channel, poll));
    }

    protected Mono<Void> deleteTrackedReminder(GuildMessageChannel channel, Poll poll) {
        String previousMessageId = poll.getReminderMessageId();
        if (previousMessageId == null || previousMessageId.isBlank()) {
            return Mono.empty();
        }

        return channel.getMessageById(Snowflake.of(previousMessageId))
                .flatMap(Message::delete)
                .onErrorResume(deleteError -> {
                    LOGGER.warn("Failed to delete prior reminder message {} for poll {}", previousMessageId, poll.getId(), deleteError);
                    return Mono.empty();
                })
                .then(Mono.fromRunnable(() -> {
                    try {
                        pollStore.setReminderMessageId(poll.getId(), null);
                    } catch (Exception e) {
                        LOGGER.warn("Failed clearing reminder message id for {}", poll.getId(), e);
                    }
                }));
    }

    protected Mono<String> sendMentionMessages(GuildMessageChannel channel, Poll poll, Set<String> userIds) {
        String prefix = "Reminder: please respond to the poll" + (poll.getMessageId() != null ? " above" : "") + "\n";

        List<String> chunks = splitMentions(userIds, 2000 - prefix.length());
        if (chunks.isEmpty()) {
            return Mono.empty();
        }

        if (poll.getMessageId() != null && !poll.getMessageId().isBlank()) {
            try {
                MessageReferenceData replyReference = new LegacyMessageReferenceSpec()
                        .setMessageId(Snowflake.of(poll.getMessageId()))
                        .setChannelId(channel.getId())
                        .setFailIfNotExists(false)
                        .asRequest();

                return Flux.fromIterable(chunks)
                        .concatMap(chunk -> channel.createMessage(prefix + chunk).withMessageReference(replyReference))
                        .onErrorResume(error -> {
                            LOGGER.warn("Failed replying to poll message {} for reminders, falling back to channel message", poll.getMessageId(), error);
                            return Flux.fromIterable(chunks).concatMap(chunk -> channel.createMessage(prefix + chunk));
                        })
                        .map(message -> message.getId().asString())
                        .next();
            } catch (Exception invalidReference) {
                LOGGER.warn("Invalid poll message reference {} for reminder reply", poll.getMessageId(), invalidReference);
            }
        }

        return Flux.fromIterable(chunks)
                .concatMap(chunk -> channel.createMessage(prefix + chunk))
                .map(message -> message.getId().asString())
                .next();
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

    protected Mono<ReminderConfig> reminderConfig(String channelId) {
        return guildIdForChannel(channelId).map(guildId -> readReminderConfig(guildId, channelId));
    }

    protected Mono<String> guildIdForChannel(String channelId) {
        return client.getChannelById(Snowflake.of(channelId))
                .ofType(GuildMessageChannel.class)
                .flatMap(channel -> channel.getGuild().map(guild -> guild.getId().asString()))
                .onErrorResume(resolveError -> {
                    LOGGER.warn("Failed to resolve guild id for reminder channel {}", channelId, resolveError);
                    return Mono.empty();
                })
                .defaultIfEmpty("");
    }

    private ReminderConfig readReminderConfig(String guildId, String channelId) {
        boolean enabled = pollStore.getChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_ENABLED)
                .map(Boolean::parseBoolean)
                .orElse(true);

        int intervalHours = pollStore.getChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_INTERVAL_HOURS)
                .map(raw -> {
                    try {
                        return Math.max(1, Integer.parseInt(raw));
                    } catch (NumberFormatException _) {
                        LOGGER.warn("Invalid reminders intervalHours '{}' for channel {}, falling back to 24", raw, channelId);
                        return 24;
                    }
                })
                .orElse(24);

        String startTime = pollStore.getChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_START_TIME)
                .map(String::trim)
                .filter(raw -> !raw.isBlank())
                .orElse(null);

        Long lastSent = pollStore.getChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_LAST_SENT)
                .flatMap(raw -> {
                    try {
                        return Optional.of(Long.parseLong(raw));
                    } catch (NumberFormatException _) {
                        LOGGER.warn("Invalid reminders lastSent '{}' for channel {}, treating as unset", raw, channelId);
                        return Optional.empty();
                    }
                })
                .orElse(null);

        String lastSlot = pollStore.getChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_LAST_SLOT).orElse(null);

        return new ReminderConfig(guildId, enabled, intervalHours, startTime, lastSent, lastSlot);
    }

    protected String currentSlot(ReminderConfig config, Instant now) {
        return currentSlot(config.intervalHours(), config.startTime(), now);
    }


    protected record ReminderConfig(
            String guildId,
            boolean enabled,
            int intervalHours,
            String startTime,
            Long lastSentEpochMs,
            String lastSlot
    ) {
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


