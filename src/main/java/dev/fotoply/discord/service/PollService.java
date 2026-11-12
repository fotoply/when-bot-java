package dev.fotoply.discord.service;

import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.PollStore;
import dev.fotoply.discord.util.DateUtil;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.LocalDate;
import java.util.*;

@Service
public class PollService {

    private static final Logger LOGGER = LoggerFactory.getLogger(PollService.class);

    private final PollStore pollStore;
    private final ConfigService configService;
    private final ReadyNotificationService readyNotificationService;
    private final Clock clock;

    public PollService(
            PollStore pollStore,
            ConfigService configService,
            ReadyNotificationService readyNotificationService,
            Clock clock
    ) {
        this.pollStore = pollStore;
        this.configService = configService;
        this.readyNotificationService = readyNotificationService;
        this.clock = clock;
    }

    public List<LocalDate> listUpcomingUtcDates(int days) {
        return DateUtil.nextUtcDates(LocalDate.now(clock), days);
    }

    public String formatDateLabel(LocalDate date) {
        return DateUtil.label(date);
    }

    public List<LocalDate> buildDateRangeInclusive(LocalDate first, LocalDate last) {
        return DateUtil.buildInclusiveRange(first, last);
    }

    /** An explicit choice on the command wins; otherwise the channel default applies. */
    public boolean resolveWeekendsOnly(String channelId, @Nullable Boolean requested) {
        if (requested != null) {
            return requested;
        }
        return configService.isWeekendsOnlyDefault(channelId);
    }

    public Optional<String> findDefaultRoleForChannel(String channelId) {
        return configService.getDefaultRole(channelId);
    }

    /** @param guildId the guild the poll is created in, or null outside a guild */
    public Poll createPollForDateRange(String channelId, @Nullable String guildId, String creatorId, List<LocalDate> range,
                                       Set<String> roleIds) throws Exception {
        return pollStore.createPoll(channelId, guildId, creatorId, range, roleIds);
    }

    public List<Poll> listOpenPolls() {
        return pollStore.openPolls();
    }

    /** Open polls of one guild. Polls are never shown across guilds, so no guild means no polls. */
    public List<Poll> listOpenPollsInGuild(@Nullable String guildId) {
        if (guildId == null) {
            return List.of();
        }
        return pollStore.openPolls().stream().filter(poll -> guildId.equals(poll.getGuildId())).toList();
    }

    public void setPollGuild(String pollId, String guildId) throws Exception {
        pollStore.setGuildId(pollId, guildId);
    }

    public Optional<Poll> findPoll(String pollId) {
        return pollStore.findById(pollId);
    }

    public Optional<Poll> findPollByMessage(String messageId) {
        return pollStore.findByMessageId(messageId);
    }

    public void linkPollMessage(String pollId, String channelId, String messageId) throws Exception {
        pollStore.setMessageAndChannel(pollId, channelId, messageId);
    }

    public void removePoll(String pollId) throws Exception {
        pollStore.deletePoll(pollId);
    }

    public boolean toggleDateVote(String pollId, LocalDate date, String userId) throws Exception {
        return pollStore.toggleVote(pollId, date, userId);
    }

    public boolean toggleNoneVote(String pollId, String userId) throws Exception {
        return pollStore.toggleNone(pollId, userId);
    }

    public boolean toggleAllVotes(String pollId, String userId) throws Exception {
        return pollStore.toggleAll(pollId, userId);
    }

    public void setPollViewMode(String pollId, Poll.ViewMode viewMode) throws Exception {
        pollStore.setViewMode(pollId, viewMode);
    }

    public boolean closePollIfOpen(String pollId) throws Exception {
        return pollStore.closePoll(pollId);
    }

    public void reopenPollById(String pollId) throws Exception {
        pollStore.reopenPoll(pollId);
    }

    public void recordPollActivity(String pollId) {
        readyNotificationService.onPollActivity(pollId)
                .onErrorResume(error -> {
                    LOGGER.warn("Failed evaluating the ready notification for poll {}", pollId, error);
                    return Mono.empty();
                })
                .subscribe();
    }

    public void cancelReadyNotification(String pollId) {
        readyNotificationService.cancelPending(pollId);
    }
}
