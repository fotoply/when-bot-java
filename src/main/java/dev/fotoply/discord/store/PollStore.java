package dev.fotoply.discord.store;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fotoply.discord.Env;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class PollStore implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(PollStore.class);
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {
    };

    private final Connection connection;
    private final ObjectMapper mapper;
    private final Map<String, Poll> pollsById = new ConcurrentHashMap<>();

    @Autowired
    public PollStore(ObjectMapper mapper) throws Exception {
        this(mapper, Path.of(Env.getOrDefault("WHEN_DB_PATH", Path.of("data", "when.db").toString())));
    }

    PollStore(ObjectMapper mapper, Path dbPath) throws Exception {
        this.mapper = mapper;
        Files.createDirectories(dbPath.getParent());

        connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA foreign_keys=ON");
            statement.execute("PRAGMA journal_mode=WAL");
            statement.execute("PRAGMA busy_timeout=5000");
        }
        initializeSchema();
        loadAll();
    }

    private void initializeSchema() throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS polls (
                      id TEXT PRIMARY KEY,
                      channel_id TEXT NOT NULL,
                      creator_id TEXT NOT NULL,
                      message_id TEXT NULL,
                      closed INTEGER NOT NULL DEFAULT 0,
                      view_mode TEXT NOT NULL DEFAULT 'LIST',
                      reminder_message_id TEXT NULL,
                      roles TEXT NULL,
                      ready_notified_at INTEGER NULL,
                      created_at INTEGER NOT NULL
                    )
                    """);

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS poll_dates (
                      poll_id TEXT NOT NULL,
                      date TEXT NOT NULL,
                      PRIMARY KEY (poll_id, date),
                      FOREIGN KEY (poll_id) REFERENCES polls(id) ON DELETE CASCADE
                    )
                    """);

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS poll_votes (
                      poll_id TEXT NOT NULL,
                      date TEXT NOT NULL,
                      user_id TEXT NOT NULL,
                      PRIMARY KEY (poll_id, date, user_id),
                      FOREIGN KEY (poll_id, date) REFERENCES poll_dates(poll_id, date) ON DELETE CASCADE
                    )
                    """);

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS channel_config (
                      guild_id TEXT NOT NULL,
                      channel_id TEXT NOT NULL,
                      key TEXT NOT NULL,
                      value TEXT NOT NULL,
                      PRIMARY KEY (guild_id, channel_id, key)
                    )
                    """);
        }

        // Backward-compatible migration path for legacy DBs from live instances.
        ensurePollsColumn("view_mode", "TEXT NOT NULL DEFAULT 'LIST'");
        ensurePollsColumn("reminder_message_id", "TEXT NULL");
        ensurePollsColumn("roles", "TEXT NULL");
        ensurePollsColumn("ready_notified_at", "INTEGER NULL");
        ensurePollsColumn("created_at", "INTEGER NOT NULL DEFAULT 0");
    }

    private void ensurePollsColumn(String columnName, String definition) {
        if (pollsColumnExists(columnName)) {
            return;
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE polls ADD COLUMN " + columnName + " " + definition);
        } catch (Exception e) {
            LOGGER.warn("Failed to add polls.{} column during migration", columnName, e);
        }
    }

    private boolean pollsColumnExists(String columnName) {
        try (Statement statement = connection.createStatement()) {
            ResultSet rs = statement.executeQuery("PRAGMA table_info(polls)");
            while (rs.next()) {
                if (columnName.equalsIgnoreCase(rs.getString("name"))) {
                    return true;
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Failed checking polls table info", e);
        }
        return false;
    }

    private void loadAll() throws Exception {
        try (PreparedStatement pollsStmt = connection.prepareStatement("SELECT * FROM polls")) {
            ResultSet rs = pollsStmt.executeQuery();
            while (rs.next()) {
                String id = rs.getString("id");
                String channelId = rs.getString("channel_id");
                String creatorId = rs.getString("creator_id");
                long createdAt = rs.getLong("created_at");

                List<String> dates = new ArrayList<>();
                try (PreparedStatement dateStmt = connection.prepareStatement("SELECT date FROM poll_dates WHERE poll_id = ? ORDER BY date ASC")) {
                    dateStmt.setString(1, id);
                    ResultSet drs = dateStmt.executeQuery();
                    while (drs.next()) {
                        dates.add(drs.getString("date"));
                    }
                }

                Set<String> roleIds = null;
                String rolesRaw = rs.getString("roles");
                if (rolesRaw != null && !rolesRaw.isBlank()) {
                    try {
                        List<String> parsed = mapper.readValue(rolesRaw, STRING_LIST);
                        if (!parsed.isEmpty()) {
                            roleIds = new LinkedHashSet<>(parsed);
                        }
                    } catch (Exception parseError) {
                        LOGGER.warn("Failed parsing roles JSON while loading poll {}", id, parseError);
                    }
                }

                Poll poll = new Poll(id, channelId, creatorId, dates, roleIds, createdAt);
                poll.setMessageId(rs.getString("message_id"));
                poll.setClosed(rs.getInt("closed") == 1);
                poll.setReminderMessageId(rs.getString("reminder_message_id"));

                String view = rs.getString("view_mode");
                poll.setViewMode("GRID".equalsIgnoreCase(view) ? Poll.ViewMode.GRID : Poll.ViewMode.LIST);

                long ready = rs.getLong("ready_notified_at");
                if (!rs.wasNull()) {
                    poll.setReadyNotifiedAt(ready);
                }

                try (PreparedStatement voteStmt = connection.prepareStatement("SELECT date, user_id FROM poll_votes WHERE poll_id = ?")) {
                    voteStmt.setString(1, id);
                    ResultSet vrs = voteStmt.executeQuery();
                    while (vrs.next()) {
                        String date = vrs.getString("date");
                        poll.getSelections().computeIfAbsent(date, _ -> new LinkedHashSet<>())
                                .add(vrs.getString("user_id"));
                    }
                }

                pollsById.put(id, poll);
            }
        }
    }

    public synchronized Poll createPoll(String channelId, String creatorId, List<String> realDates, Set<String> roleIds) throws Exception {
        String pollId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        long now = System.currentTimeMillis();
        Poll poll = new Poll(pollId, channelId, creatorId, realDates, roleIds, now);

        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO polls(id, channel_id, creator_id, message_id, closed, view_mode, reminder_message_id, roles, ready_notified_at, created_at) VALUES (?, ?, ?, NULL, 0, 'LIST', NULL, ?, NULL, ?)")) {
            insert.setString(1, poll.getId());
            insert.setString(2, channelId);
            insert.setString(3, creatorId);
            insert.setString(4, roleIds == null || roleIds.isEmpty() ? null : mapper.writeValueAsString(roleIds));
            insert.setLong(5, now);
            insert.executeUpdate();
        }

        try (PreparedStatement insertDate = connection.prepareStatement("INSERT INTO poll_dates(poll_id, date) VALUES (?, ?)")) {
            for (String date : poll.getDates()) {
                insertDate.setString(1, poll.getId());
                insertDate.setString(2, date);
                insertDate.executeUpdate();
            }
        }

        pollsById.put(poll.getId(), poll);
        return poll;
    }

    public synchronized Optional<Poll> findById(String pollId) {
        return Optional.ofNullable(pollsById.get(pollId));
    }

    public synchronized Optional<Poll> findByMessageId(String messageId) {
        return pollsById.values().stream().filter(p -> messageId.equals(p.getMessageId())).findFirst();
    }

    public synchronized List<Poll> openPolls() {
        return pollsById.values().stream()
                .filter(p -> !p.isClosed())
                .sorted(Comparator.comparingLong(Poll::getCreatedAt).reversed())
                .toList();
    }

    public synchronized List<Poll> allPolls() {
        return pollsById.values().stream()
                .sorted(Comparator.comparingLong(Poll::getCreatedAt).reversed())
                .toList();
    }

    public synchronized boolean toggleVote(String pollId, String date, String userId) {
        Poll poll = pollsById.get(pollId);
        if (poll == null || poll.isClosed() || !poll.getSelections().containsKey(date)) {
            return false;
        }

        Set<String> selected = poll.getSelections().get(date);
        boolean adding = !selected.contains(userId);
        if (adding) {
            selected.add(userId);
            if (Poll.NONE.equals(date)) {
                for (String d : poll.getRealDates()) {
                    poll.getSelections().get(d).remove(userId);
                }
            } else {
                poll.getSelections().get(Poll.NONE).remove(userId);
            }
        } else {
            selected.remove(userId);
        }

        clearReadyNotificationState(pollId);
        return true;
    }

    public synchronized boolean toggleAll(String pollId, String userId) {
        Poll poll = pollsById.get(pollId);
        if (poll == null || poll.isClosed()) {
            return false;
        }

        List<String> realDates = poll.getRealDates();
        boolean allSelected = realDates.stream().allMatch(date -> poll.getSelections().get(date).contains(userId));

        for (String date : realDates) {
            if (allSelected) {
                poll.getSelections().get(date).remove(userId);
            } else {
                poll.getSelections().get(date).add(userId);
            }
        }

        if (!allSelected) {
            poll.getSelections().get(Poll.NONE).remove(userId);
        }

        clearReadyNotificationState(pollId);
        return true;
    }

    public synchronized void persistPollSnapshot(String pollId) throws Exception {
        Poll poll = pollsById.get(pollId);
        if (poll == null) {
            return;
        }

        boolean previousAutoCommit = connection.getAutoCommit();
        if (previousAutoCommit) {
            connection.setAutoCommit(false);
        }

        try {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE polls SET channel_id = ?, message_id = ?, closed = ?, view_mode = ?, reminder_message_id = ?, roles = ?, ready_notified_at = ? WHERE id = ?")) {
                update.setString(1, poll.getChannelId());
                update.setString(2, poll.getMessageId());
                update.setInt(3, poll.isClosed() ? 1 : 0);
                update.setString(4, poll.getViewMode().name());
                update.setString(5, poll.getReminderMessageId());
                update.setString(6, poll.getRoleIds().isEmpty() ? null : mapper.writeValueAsString(poll.getRoleIds()));
                if (poll.getReadyNotifiedAt() == null) {
                    update.setNull(7, java.sql.Types.BIGINT);
                } else {
                    update.setLong(7, poll.getReadyNotifiedAt());
                }
                update.setString(8, pollId);
                update.executeUpdate();
            }

            try (PreparedStatement deleteVotes = connection.prepareStatement("DELETE FROM poll_votes WHERE poll_id = ?")) {
                deleteVotes.setString(1, pollId);
                deleteVotes.executeUpdate();
            }

            try (PreparedStatement ensureDate = connection.prepareStatement("INSERT OR IGNORE INTO poll_dates(poll_id, date) VALUES (?, ?)")) {
                try (PreparedStatement insertVote = connection.prepareStatement("INSERT OR IGNORE INTO poll_votes(poll_id, date, user_id) VALUES (?, ?, ?)")) {
                    for (Map.Entry<String, Set<String>> entry : poll.getSelections().entrySet()) {
                        String date = entry.getKey();
                        ensureDate.setString(1, pollId);
                        ensureDate.setString(2, date);
                        ensureDate.executeUpdate();

                        for (String userId : entry.getValue()) {
                            insertVote.setString(1, pollId);
                            insertVote.setString(2, date);
                            insertVote.setString(3, userId);
                            insertVote.executeUpdate();
                        }
                    }
                }
            }

            if (previousAutoCommit) {
                connection.commit();
            }
        } catch (Exception e) {
            if (previousAutoCommit) {
                try {
                    connection.rollback();
                } catch (Exception rollbackError) {
                    LOGGER.warn("Failed rolling back poll snapshot flush for {}", pollId, rollbackError);
                }
            }
            throw e;
        } finally {
            if (previousAutoCommit) {
                connection.setAutoCommit(true);
            }
        }
    }

    private void clearReadyNotificationState(String pollId) {
        Poll poll = pollsById.get(pollId);
        if (poll != null) {
            poll.setReadyNotifiedAt(null);
        }
    }

    public synchronized void setMessageAndChannel(String pollId, String channelId, String messageId) throws Exception {
        Poll poll = pollsById.get(pollId);
        if (poll == null) {
            return;
        }

        try (PreparedStatement update = connection.prepareStatement("UPDATE polls SET channel_id = ?, message_id = ? WHERE id = ?")) {
            update.setString(1, channelId);
            update.setString(2, messageId);
            update.setString(3, pollId);
            update.executeUpdate();
        }

        poll.setChannelId(channelId);
        poll.setMessageId(messageId);
    }

    public synchronized void setViewMode(String pollId, Poll.ViewMode mode) throws Exception {
        Poll poll = pollsById.get(pollId);
        if (poll == null) {
            return;
        }
        try (PreparedStatement update = connection.prepareStatement("UPDATE polls SET view_mode = ? WHERE id = ?")) {
            update.setString(1, mode.name());
            update.setString(2, pollId);
            update.executeUpdate();
        }
        poll.setViewMode(mode);
    }

    public synchronized boolean closePoll(String pollId) throws Exception {
        Poll poll = pollsById.get(pollId);
        if (poll == null || poll.isClosed()) {
            return false;
        }
        poll.setClosed(true);
        persistPollSnapshot(pollId);
        return true;
    }

    public synchronized boolean reopenPoll(String pollId) throws Exception {
        Poll poll = pollsById.get(pollId);
        if (poll == null || !poll.isClosed()) {
            return false;
        }
        poll.setClosed(false);
        persistPollSnapshot(pollId);
        return true;
    }

    public synchronized void deletePoll(String pollId) throws Exception {
        pollsById.remove(pollId);
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM polls WHERE id = ?")) {
            delete.setString(1, pollId);
            delete.executeUpdate();
        }
    }

    public synchronized void setReminderMessageId(String pollId, String reminderMessageId) throws Exception {
        Poll poll = pollsById.get(pollId);
        if (poll == null) {
            return;
        }
        try (PreparedStatement update = connection.prepareStatement("UPDATE polls SET reminder_message_id = ? WHERE id = ?")) {
            update.setString(1, reminderMessageId);
            update.setString(2, pollId);
            update.executeUpdate();
        }
        poll.setReminderMessageId(reminderMessageId);
    }

    public synchronized void setReadyNotifiedAt(String pollId, Long value) throws Exception {
        Poll poll = pollsById.get(pollId);
        if (poll == null) {
            return;
        }
        try (PreparedStatement update = connection.prepareStatement("UPDATE polls SET ready_notified_at = ? WHERE id = ?")) {
            if (value == null) {
                update.setNull(1, java.sql.Types.BIGINT);
            } else {
                update.setLong(1, value);
            }
            update.setString(2, pollId);
            update.executeUpdate();
        }
        poll.setReadyNotifiedAt(value);
    }

    public synchronized Optional<String> getChannelConfig(String guildId, String channelId, String key) {
        try (PreparedStatement stmt = connection.prepareStatement("SELECT value FROM channel_config WHERE guild_id = ? AND channel_id = ? AND key = ?")) {
            stmt.setString(1, guildId);
            stmt.setString(2, channelId);
            stmt.setString(3, key);
            ResultSet rs = stmt.executeQuery();
            if (rs.next()) {
                return Optional.ofNullable(rs.getString("value"));
            }
        } catch (Exception e) {
            LOGGER.warn("Failed reading channel config", e);
        }
        return Optional.empty();
    }

    public synchronized void setChannelConfig(String guildId, String channelId, String key, String value) {
        try (PreparedStatement stmt = connection.prepareStatement("INSERT INTO channel_config(guild_id, channel_id, key, value) VALUES (?, ?, ?, ?) ON CONFLICT(guild_id, channel_id, key) DO UPDATE SET value = excluded.value")) {
            stmt.setString(1, guildId);
            stmt.setString(2, channelId);
            stmt.setString(3, key);
            stmt.setString(4, value);
            stmt.executeUpdate();
        } catch (Exception e) {
            LOGGER.warn("Failed writing channel config", e);
        }
    }

    public synchronized void clearChannelConfig(String guildId, String channelId, String key) {
        try (PreparedStatement stmt = connection.prepareStatement("DELETE FROM channel_config WHERE guild_id = ? AND channel_id = ? AND key = ?")) {
            stmt.setString(1, guildId);
            stmt.setString(2, channelId);
            stmt.setString(3, key);
            stmt.executeUpdate();
        } catch (Exception e) {
            LOGGER.warn("Failed clearing channel config", e);
        }
    }

    @Override
    @PreDestroy
    public synchronized void close() {
        try {
            connection.close();
        } catch (Exception e) {
            LOGGER.warn("Failed closing poll store connection", e);
        }
    }
}

