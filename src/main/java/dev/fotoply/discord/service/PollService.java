package dev.fotoply.discord.service;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.PollStore;
import dev.fotoply.discord.store.SessionStore;
import dev.fotoply.discord.util.DateUtil;
import discord4j.core.object.component.SelectMenu;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
public class PollService {

    private final PollStore pollStore;
    private final SessionStore sessionStore;
    private final ConfigService configService;
    private final ReadyNotificationService readyNotificationService;

    public PollService(
            PollStore pollStore,
            SessionStore sessionStore,
            ConfigService configService,
            ReadyNotificationService readyNotificationService
    ) {
        this.pollStore = pollStore;
        this.sessionStore = sessionStore;
        this.configService = configService;
        this.readyNotificationService = readyNotificationService;
    }

    public SessionStore.Session startWhenSession(String userId, String channelId, @Nullable String roleId, boolean weekendsOnly) {
        SessionStore.Session session = sessionStore.getOrCreate(userId, channelId);
        Set<String> selectedRoleIds = new HashSet<>();
        if (roleId != null && !roleId.isBlank()) {
            selectedRoleIds.add(roleId);
        }
        session.setRoleIds(selectedRoleIds);
        session.setWeekendsOnly(weekendsOnly);
        // A fresh /when starts from nothing; a first date left over from an abandoned setup would
        // otherwise pair with whatever last date gets picked next.
        session.setFirstDate(null);
        session.setFirstDateStartIndex(0);
        return session;
    }

    public SessionStore.Session getOrCreateWhenSession(String userId, String channelId) {
        return sessionStore.getOrCreate(userId, channelId);
    }

    public SessionStore.@Nullable Session findWhenSession(String userId, String channelId) {
        return sessionStore.get(userId, channelId);
    }

    public void clearWhenSession(String userId, String channelId) {
        sessionStore.clear(userId, channelId);
    }

    public List<String> listUpcomingUtcDates(int days) {
        return DateUtil.nextUtcDates(days);
    }

    public boolean isIsoDate(String value) {
        return DateUtil.isValidIsoDate(value);
    }

    public String formatDateLabel(String value) {
        return DateUtil.label(value);
    }

    public List<String> buildDateRangeInclusive(String first, String last) {
        return DateUtil.buildInclusiveRange(first, last);
    }

    /**
     * An explicit choice on the command wins; otherwise the channel default applies. Outside a guild
     * there are no channel settings, so the setting is off.
     */
    public boolean resolveWeekendsOnly(@Nullable String guildId, String channelId, @Nullable Boolean requested) {
        if (requested != null) {
            return requested;
        }
        return guildId != null && configService.isWeekendsOnlyDefault(guildId, channelId);
    }

    public Optional<String> findDefaultRoleForChannel(String guildId, String channelId) {
        return configService.getDefaultRole(guildId, channelId);
    }

    public Poll createPollForDateRange(String channelId, String creatorId, List<String> range, Set<String> roleIds) throws Exception {
        return pollStore.createPoll(channelId, creatorId, range, roleIds);
    }

    public List<Poll> listOpenPolls() {
        return pollStore.openPolls();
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

    public boolean toggleDateVote(String pollId, String date, String userId) throws Exception {
        return pollStore.toggleVote(pollId, date, userId);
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
        readyNotificationService.onPollActivity(pollId).subscribe();
    }

    public void cancelReadyNotification(String pollId) {
        readyNotificationService.cancelPending(pollId);
    }

    public List<SelectMenu.Option> buildFirstDateOptionsPage(List<String> allDates, int startIndex, String selectedFirstDate) {
        int pageSize = 23;
        int start = Math.max(0, Math.min(startIndex, Math.max(0, allDates.size() - 1)));
        int end = Math.min(start + pageSize, allDates.size());

        List<SelectMenu.Option> options = new ArrayList<>();
        if (start > 0) {
            options.add(SelectMenu.Option.of("Previous page", InteractionIds.NAV_FIRST_PREV));
        }
        for (int i = start; i < end; i++) {
            String date = allDates.get(i);
            SelectMenu.Option option = SelectMenu.Option.of(DateUtil.label(date), date);
            if (selectedFirstDate != null && selectedFirstDate.equals(date)) {
                option = option.withDefault(true);
            }
            options.add(option);
        }
        if (end < allDates.size()) {
            options.add(SelectMenu.Option.of("Next page", InteractionIds.NAV_FIRST_NEXT));
        }
        return options;
    }
}









