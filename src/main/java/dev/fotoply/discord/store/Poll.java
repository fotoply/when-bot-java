package dev.fotoply.discord.store;

import java.util.*;

public class Poll {

    public static final String NONE = "__none__";
    private final String id;
    private final String creatorId;
    private final long createdAt;
    private final List<String> dates;
    private final Map<String, Set<String>> selections;
    private String channelId;
    private String messageId;
    private boolean closed;
    private ViewMode viewMode = ViewMode.LIST;
    private String reminderMessageId;
    private Set<String> roleIds;
    private Long readyNotifiedAt;
    private List<String> readyNotifiedDates;

    public Poll(String id, String channelId, String creatorId, List<String> dates, Set<String> roleIds, long createdAt) {
        this.id = id;
        this.channelId = channelId;
        this.creatorId = creatorId;
        this.createdAt = createdAt;
        this.roleIds = roleIds == null || roleIds.isEmpty() ? null : new LinkedHashSet<>(roleIds);

        this.dates = new ArrayList<>(dates);
        if (!this.dates.contains(NONE)) {
            this.dates.add(NONE);
        }

        this.selections = new LinkedHashMap<>();
        for (String date : this.dates) {
            selections.put(date, new LinkedHashSet<>());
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

    public String getReminderMessageId() {
        return reminderMessageId;
    }

    public void setReminderMessageId(String reminderMessageId) {
        this.reminderMessageId = reminderMessageId;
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
    public List<String> getReadyNotifiedDates() {
        return readyNotifiedDates;
    }

    public void setReadyNotifiedDates(List<String> readyNotifiedDates) {
        this.readyNotifiedDates = readyNotifiedDates == null ? null : List.copyOf(readyNotifiedDates);
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public List<String> getDates() {
        return Collections.unmodifiableList(dates);
    }

    public List<String> getRealDates() {
        return dates.stream().filter(date -> !NONE.equals(date)).toList();
    }

    public Map<String, Set<String>> getSelections() {
        return selections;
    }

    public Set<String> voters() {
        LinkedHashSet<String> users = new LinkedHashSet<>();
        for (Set<String> values : selections.values()) {
            users.addAll(values);
        }
        return users;
    }

    /** Real dates every current voter picked; empty while nobody has voted. */
    public List<String> datesEveryoneCanAttend() {
        Set<String> voters = voters();
        if (voters.isEmpty()) {
            return List.of();
        }
        return getRealDates().stream()
                .filter(date -> selections.getOrDefault(date, Set.of()).containsAll(voters))
                .toList();
    }

    public enum ViewMode {
        LIST,
        GRID
    }
}
