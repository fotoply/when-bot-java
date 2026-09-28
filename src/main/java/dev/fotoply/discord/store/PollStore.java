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

@Component
public class PollStore implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(PollStore.class);
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {
    };

    private final Connection connection;
    private final ObjectMapper mapper;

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
                      ready_notified_dates TEXT NULL,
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
        if (ensurePollsColumn("ready_notified_dates", "TEXT NULL")) {
            backfillReadyNotifiedDates();
        }
    }

    /** Returns true only when the column was missing and has now been added. */
    private boolean ensurePollsColumn(String columnName, String definition) {
        if (pollsColumnExists(columnName)) {
            return false;
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE polls ADD COLUMN " + columnName + " " + definition);
            return true;
        } catch (Exception e) {
            LOGGER.warn("Failed to add polls.{} column during migration", columnName, e);
            return false;
        }
    }

    /**
     * Older builds cleared ready_notified_at on every vote, so a marker that is still set was set after
     * the last vote: the poll's current common dates are exactly the ones the creator was told about.
     */
    private void backfillReadyNotifiedDates() throws Exception {
        for (Poll poll : allPolls()) {
            if (poll.getReadyNotifiedAt() != null) {
                writeReadyNotifiedDates(poll.getId(), poll.datesEveryoneCanAttend());
            }
        }
    }

    private boolean pollsColumnExists(String columnName) {
        boolean exists = false;
        try (Statement statement = connection.createStatement()) {
            ResultSet rs = statement.executeQuery("PRAGMA table_info(polls)");
            while (!exists && rs.next()) {
                exists = columnName.equalsIgnoreCase(rs.getString("name"));
            }
        } catch (Exception e) {
            LOGGER.warn("Failed checking polls table info", e);
        }
        return exists;
    }

    public synchronized Poll createPoll(String channelId, String creatorId, List<String> realDates, Set<String> roleIds) throws Exception {
        String pollId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        long now = System.currentTimeMillis();
        Poll poll = new Poll(pollId, channelId, creatorId, realDates, roleIds, now);

        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO polls(id, channel_id, creator_id, message_id, closed, view_mode, reminder_message_id, roles, ready_notified_at, ready_notified_dates, created_at) VALUES (?, ?, ?, NULL, 0, 'LIST', NULL, ?, NULL, NULL, ?)")) {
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

        return poll;
    }

    public synchronized Optional<Poll> findById(String pollId) {
        Optional<Poll> found = Optional.empty();
        try (PreparedStatement stmt = connection.prepareStatement("SELECT * FROM polls WHERE id = ?")) {
            stmt.setString(1, pollId);
            ResultSet rs = stmt.executeQuery();
            if (rs.next()) {
                found = Optional.of(hydratePoll(rs));
            }
        } catch (Exception e) {
            LOGGER.warn("Failed reading poll {}", pollId, e);
            found = Optional.empty();
        }
        return found;
    }

    public synchronized Optional<Poll> findByMessageId(String messageId) {
        Optional<Poll> found = Optional.empty();
        try (PreparedStatement stmt = connection.prepareStatement("SELECT * FROM polls WHERE message_id = ? LIMIT 1")) {
            stmt.setString(1, messageId);
            ResultSet rs = stmt.executeQuery();
            if (rs.next()) {
                found = Optional.of(hydratePoll(rs));
            }
        } catch (Exception e) {
            LOGGER.warn("Failed reading poll by message {}", messageId, e);
            found = Optional.empty();
        }
        return found;
    }

    public synchronized List<Poll> openPolls() {
        return listPolls("SELECT * FROM polls WHERE closed = 0 ORDER BY created_at DESC");
    }

    public synchronized List<Poll> allPolls() {
        return listPolls("SELECT * FROM polls ORDER BY created_at DESC");
    }

    public synchronized boolean toggleVote(String pollId, String date, String userId) throws Exception {
        if (!isPollOpen(pollId) || !isKnownPollDate(pollId, date)) {
            return false;
        }

        boolean adding = !hasVote(pollId, date, userId);

        inTransaction(() -> {
            if (adding) {
                insertVote(pollId, date, userId);
                if (Poll.NONE.equals(date)) {
                    removeNonNoneVotes(pollId, userId);
                } else {
                    deleteVote(pollId, Poll.NONE, userId);
                }
            } else {
                deleteVote(pollId, date, userId);
            }
        });
        return true;
    }

    public synchronized boolean toggleAll(String pollId, String userId) throws Exception {
        if (!isPollOpen(pollId)) {
            return false;
        }

        boolean allSelected = allRealDatesSelected(pollId, userId);

        inTransaction(() -> {
            if (allSelected) {
                removeNonNoneVotes(pollId, userId);
            } else {
                insertVotesForAllRealDates(pollId, userId);
                deleteVote(pollId, Poll.NONE, userId);
            }
        });
        return true;
    }

    public synchronized void setMessageAndChannel(String pollId, String channelId, String messageId) throws Exception {
        try (PreparedStatement update = connection.prepareStatement("UPDATE polls SET channel_id = ?, message_id = ? WHERE id = ?")) {
            update.setString(1, channelId);
            update.setString(2, messageId);
            update.setString(3, pollId);
            update.executeUpdate();
        }
    }

    public synchronized void setViewMode(String pollId, Poll.ViewMode mode) throws Exception {
        try (PreparedStatement update = connection.prepareStatement("UPDATE polls SET view_mode = ? WHERE id = ?")) {
            update.setString(1, mode.name());
            update.setString(2, pollId);
            update.executeUpdate();
        }
    }

    public synchronized boolean closePoll(String pollId) throws Exception {
        try (PreparedStatement update = connection.prepareStatement("UPDATE polls SET closed = 1 WHERE id = ? AND closed = 0")) {
            update.setString(1, pollId);
            return update.executeUpdate() > 0;
        }
    }

    public synchronized boolean reopenPoll(String pollId) throws Exception {
        try (PreparedStatement update = connection.prepareStatement("UPDATE polls SET closed = 0 WHERE id = ? AND closed = 1")) {
            update.setString(1, pollId);
            return update.executeUpdate() > 0;
        }
    }

    public synchronized void deletePoll(String pollId) throws Exception {
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM polls WHERE id = ?")) {
            delete.setString(1, pollId);
            delete.executeUpdate();
        }
    }

    public synchronized void setReminderMessageId(String pollId, String reminderMessageId) throws Exception {
        try (PreparedStatement update = connection.prepareStatement("UPDATE polls SET reminder_message_id = ? WHERE id = ?")) {
            update.setString(1, reminderMessageId);
            update.setString(2, pollId);
            update.executeUpdate();
        }
    }

    /** Records that the creator was told everyone responded, and which dates suited everyone then. */
    public synchronized void markReadyNotified(String pollId, long notifiedAt, List<String> dates) throws Exception {
        inTransaction(() -> {
            try (PreparedStatement update = connection.prepareStatement("UPDATE polls SET ready_notified_at = ? WHERE id = ?")) {
                update.setLong(1, notifiedAt);
                update.setString(2, pollId);
                update.executeUpdate();
            }
            writeReadyNotifiedDates(pollId, dates);
        });
    }

    private void writeReadyNotifiedDates(String pollId, List<String> dates) throws Exception {
        try (PreparedStatement update = connection.prepareStatement("UPDATE polls SET ready_notified_dates = ? WHERE id = ?")) {
            update.setString(1, mapper.writeValueAsString(dates));
            update.setString(2, pollId);
            update.executeUpdate();
        }
    }

    private List<Poll> listPolls(String sql) {
        Map<String, PollRow> rowsById = new LinkedHashMap<>();
        try (PreparedStatement stmt = connection.prepareStatement(sql)) {
            ResultSet rs = stmt.executeQuery();
            while (rs.next()) {
                PollRow row = new PollRow(
                        rs.getString("id"),
                        rs.getString("channel_id"),
                        rs.getString("creator_id"),
                        rs.getLong("created_at"),
                        rs.getString("message_id"),
                        rs.getInt("closed") == 1,
                        rs.getString("reminder_message_id"),
                        rs.getString("view_mode"),
                        rs.getString("roles"),
                        rs.getLong("ready_notified_at"),
                        rs.wasNull(),
                        rs.getString("ready_notified_dates")
                );
                rowsById.put(row.id(), row);
            }
        } catch (Exception e) {
            LOGGER.warn("Failed listing polls", e);
            return List.of();
        }

        if (rowsById.isEmpty()) {
            return List.of();
        }

        Map<String, List<String>> datesByPollId = loadDatesByPollId(rowsById.keySet());
        Map<String, Map<String, Set<String>>> votesByPollId = loadVotesByPollId(rowsById.keySet());

        List<Poll> polls = new ArrayList<>(rowsById.size());
        for (PollRow row : rowsById.values()) {
            List<String> dates = new ArrayList<>(datesByPollId.getOrDefault(row.id(), List.of()));
            Poll poll = new Poll(row.id(), row.channelId(), row.creatorId(), dates, parseRoleIds(row.id(), row.rolesRaw()), row.createdAt());
            poll.setMessageId(row.messageId());
            poll.setClosed(row.closed());
            poll.setReminderMessageId(row.reminderMessageId());
            poll.setViewMode("GRID".equalsIgnoreCase(row.viewMode()) ? Poll.ViewMode.GRID : Poll.ViewMode.LIST);
            if (!row.readyWasNull()) {
                poll.setReadyNotifiedAt(row.readyNotifiedAt());
            }
            poll.setReadyNotifiedDates(parseReadyNotifiedDates(row.id(), row.readyDatesRaw()));

            Map<String, Set<String>> votesByDate = votesByPollId.getOrDefault(row.id(), Map.of());
            for (Map.Entry<String, Set<String>> entry : votesByDate.entrySet()) {
                poll.getSelections().computeIfAbsent(entry.getKey(), _ -> new LinkedHashSet<>()).addAll(entry.getValue());
            }
            polls.add(poll);
        }
        return polls;
    }

    private Map<String, List<String>> loadDatesByPollId(Set<String> pollIds) {
        Map<String, List<String>> datesByPollId = new HashMap<>();
        String sql = "SELECT poll_id, date FROM poll_dates WHERE poll_id IN (" + placeholders(pollIds.size()) + ") ORDER BY date ASC";
        try (PreparedStatement stmt = connection.prepareStatement(sql)) {
            bindIds(stmt, pollIds);
            ResultSet rs = stmt.executeQuery();
            while (rs.next()) {
                datesByPollId.computeIfAbsent(rs.getString("poll_id"), _ -> new ArrayList<>())
                        .add(rs.getString("date"));
            }
        } catch (Exception e) {
            LOGGER.warn("Failed loading poll dates", e);
        }
        return datesByPollId;
    }

    private Map<String, Map<String, Set<String>>> loadVotesByPollId(Set<String> pollIds) {
        Map<String, Map<String, Set<String>>> votesByPollId = new HashMap<>();
        String sql = "SELECT poll_id, date, user_id FROM poll_votes WHERE poll_id IN (" + placeholders(pollIds.size()) + ")";
        try (PreparedStatement stmt = connection.prepareStatement(sql)) {
            bindIds(stmt, pollIds);
            ResultSet rs = stmt.executeQuery();
            while (rs.next()) {
                String pollId = rs.getString("poll_id");
                String date = rs.getString("date");
                String userId = rs.getString("user_id");
                votesByPollId
                        .computeIfAbsent(pollId, _ -> new LinkedHashMap<>())
                        .computeIfAbsent(date, _ -> new LinkedHashSet<>())
                        .add(userId);
            }
        } catch (Exception e) {
            LOGGER.warn("Failed loading poll votes", e);
        }
        return votesByPollId;
    }

    private Poll hydratePoll(ResultSet rs) throws Exception {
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

        Set<String> roleIds = parseRoleIds(id, rs.getString("roles"));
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
        poll.setReadyNotifiedDates(parseReadyNotifiedDates(id, rs.getString("ready_notified_dates")));

        try (PreparedStatement voteStmt = connection.prepareStatement("SELECT date, user_id FROM poll_votes WHERE poll_id = ?")) {
            voteStmt.setString(1, id);
            ResultSet vrs = voteStmt.executeQuery();
            while (vrs.next()) {
                String date = vrs.getString("date");
                poll.getSelections().computeIfAbsent(date, _ -> new LinkedHashSet<>())
                        .add(vrs.getString("user_id"));
            }
        }

        return poll;
    }

    private Set<String> parseRoleIds(String pollId, String rolesRaw) {
        if (rolesRaw == null || rolesRaw.isBlank()) {
            return null;
        }
        try {
            List<String> parsed = mapper.readValue(rolesRaw, STRING_LIST);
            if (parsed.isEmpty()) {
                return null;
            }
            return new LinkedHashSet<>(parsed);
        } catch (Exception parseError) {
            LOGGER.warn("Failed parsing roles JSON while loading poll {}", pollId, parseError);
            return null;
        }
    }

    private List<String> parseReadyNotifiedDates(String pollId, String raw) {
        if (raw == null) {
            return null;
        }
        try {
            return mapper.readValue(raw, STRING_LIST);
        } catch (Exception parseError) {
            LOGGER.warn("Failed parsing ready_notified_dates JSON while loading poll {}", pollId, parseError);
            return null;
        }
    }

    private void deleteVote(String pollId, String date, String userId) throws Exception {
        try (PreparedStatement deleteVote = connection.prepareStatement("DELETE FROM poll_votes WHERE poll_id = ? AND date = ? AND user_id = ?")) {
            deleteVote.setString(1, pollId);
            deleteVote.setString(2, date);
            deleteVote.setString(3, userId);
            deleteVote.executeUpdate();
        }
    }

    private void removeNonNoneVotes(String pollId, String userId) throws Exception {
        try (PreparedStatement deleteVotes = connection.prepareStatement("DELETE FROM poll_votes WHERE poll_id = ? AND user_id = ? AND date <> ?")) {
            deleteVotes.setString(1, pollId);
            deleteVotes.setString(2, userId);
            deleteVotes.setString(3, Poll.NONE);
            deleteVotes.executeUpdate();
        }
    }

    private void insertVote(String pollId, String date, String userId) throws Exception {
        try (PreparedStatement insertVote = connection.prepareStatement("INSERT OR IGNORE INTO poll_votes(poll_id, date, user_id) VALUES (?, ?, ?)")) {
            insertVote.setString(1, pollId);
            insertVote.setString(2, date);
            insertVote.setString(3, userId);
            insertVote.executeUpdate();
        }
    }

    private void insertVotesForAllRealDates(String pollId, String userId) throws Exception {
        try (PreparedStatement insertVotes = connection.prepareStatement(
                "INSERT OR IGNORE INTO poll_votes(poll_id, date, user_id) " +
                        "SELECT ?, date, ? FROM poll_dates WHERE poll_id = ? AND date <> ?"
        )) {
            insertVotes.setString(1, pollId);
            insertVotes.setString(2, userId);
            insertVotes.setString(3, pollId);
            insertVotes.setString(4, Poll.NONE);
            insertVotes.executeUpdate();
        }
    }

    private boolean isPollOpen(String pollId) throws Exception {
        boolean open = false;
        try (PreparedStatement stmt = connection.prepareStatement("SELECT closed FROM polls WHERE id = ?")) {
            stmt.setString(1, pollId);
            ResultSet rs = stmt.executeQuery();
            if (rs.next()) {
                open = rs.getInt("closed") == 0;
            }
        }
        return open;
    }

    private boolean isKnownPollDate(String pollId, String date) throws Exception {
        try (PreparedStatement stmt = connection.prepareStatement(
                "SELECT 1 FROM poll_dates WHERE poll_id = ? AND date = ? " +
                        "UNION SELECT 1 FROM poll_votes WHERE poll_id = ? AND date = ? LIMIT 1"
        )) {
            stmt.setString(1, pollId);
            stmt.setString(2, date);
            stmt.setString(3, pollId);
            stmt.setString(4, date);
            ResultSet rs = stmt.executeQuery();
            return rs.next();
        }
    }

    private boolean hasVote(String pollId, String date, String userId) throws Exception {
        try (PreparedStatement stmt = connection.prepareStatement("SELECT 1 FROM poll_votes WHERE poll_id = ? AND date = ? AND user_id = ? LIMIT 1")) {
            stmt.setString(1, pollId);
            stmt.setString(2, date);
            stmt.setString(3, userId);
            ResultSet rs = stmt.executeQuery();
            return rs.next();
        }
    }

    private boolean allRealDatesSelected(String pollId, String userId) throws Exception {
        long totalRealDates;
        try (PreparedStatement totalStmt = connection.prepareStatement("SELECT COUNT(*) FROM poll_dates WHERE poll_id = ? AND date <> ?")) {
            totalStmt.setString(1, pollId);
            totalStmt.setString(2, Poll.NONE);
            ResultSet rs = totalStmt.executeQuery();
            rs.next(); // COUNT(*) always yields exactly one row.
            totalRealDates = rs.getLong(1);
        }

        long selectedRealDates;
        try (PreparedStatement selectedStmt = connection.prepareStatement("SELECT COUNT(DISTINCT date) FROM poll_votes WHERE poll_id = ? AND user_id = ? AND date <> ?")) {
            selectedStmt.setString(1, pollId);
            selectedStmt.setString(2, userId);
            selectedStmt.setString(3, Poll.NONE);
            ResultSet rs = selectedStmt.executeQuery();
            rs.next(); // COUNT(DISTINCT ...) always yields exactly one row.
            selectedRealDates = rs.getLong(1);
        }

        return selectedRealDates == totalRealDates;
    }

    void inTransaction(SqlOperation operation) throws Exception {
        boolean previousAutoCommit = connection.getAutoCommit();
        if (previousAutoCommit) {
            connection.setAutoCommit(false);
        }
        try {
            operation.run();
            if (previousAutoCommit) {
                connection.commit();
            }
        } catch (Exception e) {
            if (previousAutoCommit) {
                connection.rollback();
            }
            throw e;
        } finally {
            if (previousAutoCommit) {
                connection.setAutoCommit(true);
            }
        }
    }

    private static String placeholders(int count) {
        return String.join(",", Collections.nCopies(count, "?"));
    }

    private static void bindIds(PreparedStatement stmt, Set<String> ids) throws Exception {
        int idx = 1;
        for (String id : ids) {
            stmt.setString(idx++, id);
        }
    }

    private record PollRow(
            String id,
            String channelId,
            String creatorId,
            long createdAt,
            String messageId,
            boolean closed,
            String reminderMessageId,
            String viewMode,
            String rolesRaw,
            long readyNotifiedAt,
            boolean readyWasNull,
            String readyDatesRaw
    ) {
    }

    @FunctionalInterface
    interface SqlOperation {
        void run() throws Exception;
    }

    public synchronized Optional<String> getChannelConfig(String guildId, String channelId, String key) {
        Optional<String> value = Optional.empty();
        try (PreparedStatement stmt = connection.prepareStatement("SELECT value FROM channel_config WHERE guild_id = ? AND channel_id = ? AND key = ?")) {
            stmt.setString(1, guildId);
            stmt.setString(2, channelId);
            stmt.setString(3, key);
            ResultSet rs = stmt.executeQuery();
            if (rs.next()) {
                value = Optional.ofNullable(rs.getString("value"));
            }
        } catch (Exception e) {
            LOGGER.warn("Failed reading channel config", e);
        }
        return value;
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

