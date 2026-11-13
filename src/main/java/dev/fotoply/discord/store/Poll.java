package dev.fotoply.discord.store;

import java.time.LocalDate;
import java.util.*;

public class Poll {

    private final String id;
    private final String creatorId;
    private final long createdAt;
    private final List<LocalDate> dates;
    private final Map<LocalDate, Set<String>> votes = new LinkedHashMap<>();
    private final Set<String> noneVoters = new LinkedHashSet<>();
    private String channelId;
    private String messageId;
    private boolean closed;
    private ViewMode viewMode = ViewMode.LIST;
    private List<String> reminderMessageIds = List.of();
    private Set<String> roleIds;
    private Long readyNotifiedAt;
    private List<LocalDate> readyNotifiedDates;
    private String guildId;
    private Long lastRemindedAt;

    public Poll(String id, String channelId, String creatorId, List<LocalDate> dates, Set<String> roleIds, long createdAt) {
        this.id = id;
        this.channelId = channelId;
        this.creatorId = creatorId;
        this.createdAt = createdAt;
        this.roleIds = roleIds == null || roleIds.isEmpty() ? null : new LinkedHashSet<>(roleIds);

        this.dates = dates.stream().sorted().toList();
        for (LocalDate date : this.dates) {
            votes.put(date, new LinkedHashSet<>());
        }
    }

    public String getId() {
        return id;
    }

    public String getChannelId() {
        return channelId;
    }

    public void setChannelId(String channelId) {
        this.channelId = channelId;
    }

    public String getCreatorId() {
        return creatorId;
    }

    public String getMessageId() {
        return messageId;
    }

    public void setMessageId(String messageId) {
        this.messageId = messageId;
    }

    public boolean isClosed() {
        return closed;
    }

    public void setClosed(boolean closed) {
        this.closed = closed;
    }

    public ViewMode getViewMode() {
        return viewMode;
    }

    public void setViewMode(ViewMode viewMode) {
        this.viewMode = viewMode;
    }

    /** Every message of the poll's current reminder, in the order they were sent. */
    public List<String> getReminderMessageIds() {
        return reminderMessageIds;
    }

    public void setReminderMessageIds(List<String> reminderMessageIds) {
        this.reminderMessageIds = List.copyOf(reminderMessageIds);
    }

    public Set<String> getRoleIds() {
        return roleIds == null ? Set.of() : Collections.unmodifiableSet(roleIds);
    }

    public void setRoleIds(Set<String> roleIds) {
        this.roleIds = roleIds == null || roleIds.isEmpty() ? null : new LinkedHashSet<>(roleIds);
    }

    public Long getReadyNotifiedAt() {
        return readyNotifiedAt;
    }

    public void setReadyNotifiedAt(Long readyNotifiedAt) {
        this.readyNotifiedAt = readyNotifiedAt;
    }

    /** The {@link #datesEveryoneCanAttend()} the creator was last told about, or null if never told. */
    public List<LocalDate> getReadyNotifiedDates() {
        return readyNotifiedDates;
    }

    public void setReadyNotifiedDates(List<LocalDate> readyNotifiedDates) {
        this.readyNotifiedDates = readyNotifiedDates == null ? null : List.copyOf(readyNotifiedDates);
    }

    /** The guild the poll was created in; null for polls outside a guild and for polls not yet backfilled. */
    public String getGuildId() {
        return guildId;
    }

    public void setGuildId(String guildId) {
        this.guildId = guildId;
    }

    /** When this poll's non-responders were last reminded, or null if they never were. */
    public Long getLastRemindedAt() {
        return lastRemindedAt;
    }

    public void setLastRemindedAt(Long lastRemindedAt) {
        this.lastRemindedAt = lastRemindedAt;
    }

    /** True once every date the poll offers lies before {@code today}: there is nothing left to answer. */
    public boolean isExpired(LocalDate today) {
        return !dates.isEmpty() && dates.getLast().isBefore(today);
    }

    public long getCreatedAt() {
        return createdAt;
    }

    /** The dates the poll offers, earliest first. */
    public List<LocalDate> getDates() {
        return dates;
    }

    /**
     * Who picked {@code date}. Legacy databases can hold votes for dates the poll does not offer; those
     * voters are returned here too, and count in {@link #voters()}.
     */
    public Set<String> votersFor(LocalDate date) {
        return Collections.unmodifiableSet(votes.getOrDefault(date, Set.of()));
    }

    /** Who answered "none of these dates". */
    public Set<String> getNoneVoters() {
        return Collections.unmodifiableSet(noneVoters);
    }

    public void addVote(LocalDate date, String userId) {
        votes.computeIfAbsent(date, _ -> new LinkedHashSet<>()).add(userId);
    }

    public void addNoneVote(String userId) {
        noneVoters.add(userId);
    }

    /** Everyone who has answered, whatever they answered. */
    public Set<String> voters() {
        LinkedHashSet<String> users = new LinkedHashSet<>();
        for (Set<String> values : votes.values()) {
            users.addAll(values);
        }
        users.addAll(noneVoters);
        return users;
    }

    /** Dates every current voter picked; empty while nobody has voted. */
    public List<LocalDate> datesEveryoneCanAttend() {
        Set<String> voters = voters();
        if (voters.isEmpty()) {
            return List.of();
        }
        return dates.stream()
                .filter(date -> votes.get(date).containsAll(voters))
                .toList();
    }

    public enum ViewMode {
        LIST,
        GRID
    }
}
