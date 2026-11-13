package dev.fotoply.discord.store;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fotoply.discord.Env;
import dev.fotoply.discord.util.DateUtil;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.Clock;
import java.time.LocalDate;
import java.util.*;

@Component
public class PollStore implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(PollStore.class);
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {
    };
    /**
     * What the date columns hold for the "none of these dates" answer. Every poll has one such row in
     * poll_dates, and each none-voter one in poll_votes; all other values are ISO dates.
     */
    private static final String NONE = "__none__";

    private final Connection connection;
    private final ObjectMapper mapper;
    private final Clock clock;

    @Autowired
    public PollStore(ObjectMapper mapper, Clock clock) throws Exception {
        this(mapper, Path.of(Env.getOrDefault("WHEN_DB_PATH", Path.of("data", "when.db").toString())), clock);
    }

    PollStore(ObjectMapper mapper, Path dbPath) throws Exception {
        this(mapper, dbPath, Clock.systemUTC());
    }

    PollStore(ObjectMapper mapper, Path dbPath, Clock clock) throws Exception {
        this.mapper = mapper;
        this.clock = clock;
        // A bare file name has no parent of its own; it lives in the working directory.
        Files.createDirectories(dbPath.toAbsolutePath().getParent());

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
                      created_at INTEGER NOT NULL,
                      guild_id TEXT NULL,
                      last_reminded_at INTEGER NULL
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
                      channel_id TEXT NOT NULL,
                      key TEXT NOT NULL,
                      value TEXT NOT NULL,
                      PRIMARY KEY (channel_id, key)
                    )
                    """);
        }

        // Backward-compatible migration path for legacy DBs from live instances.
        ensurePollsColumn("view_mode", "TEXT NOT NULL DEFAULT 'LIST'");
        ensurePollsColumn("reminder_message_id", "TEXT NULL");
        ensurePollsColumn("roles", "TEXT NULL");
        ensurePollsColumn("ready_notified_at", "INTEGER NULL");
        ensurePollsColumn("created_at", "INTEGER NOT NULL DEFAULT 0");
        ensurePollsColumn("guild_id", "TEXT NULL");
        if (columnExists("channel_config", "guild_id")) {
            rekeyChannelConfigByChannel();
        }
        if (ensurePollsColumn("last_reminded_at", "INTEGER NULL")) {
            moveReminderStateOntoPolls();
        }
        // Last, because the backfill loads polls and loading reads every column added above.
        if (ensurePollsColumn("ready_notified_dates", "TEXT NULL")) {
            backfillReadyNotifiedDates();
        }
    }

    /**
     * Channel ids are unique across Discord, so the guild id older builds kept in the key added
     * nothing. Rows written under an empty guild id (a failed guild lookup) lose to the real ones.
     */
    private void rekeyChannelConfigByChannel() throws Exception {
        inTransaction(() -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE channel_config RENAME TO channel_config_by_guild");
                statement.execute("""
                        CREATE TABLE channel_config (
                          channel_id TEXT NOT NULL,
                          key TEXT NOT NULL,
                          value TEXT NOT NULL,
                          PRIMARY KEY (channel_id, key)
                        )
                        """);
                statement.execute("""
                        INSERT OR REPLACE INTO channel_config(channel_id, key, value)
                        SELECT channel_id, key, value FROM channel_config_by_guild ORDER BY guild_id <> ''
                        """);
                statement.execute("DROP TABLE channel_config_by_guild");
            }
        });
    }

    /**
     * Older builds throttled reminders per channel, in channel_config. Every poll inherits the last
     * reminder time of its channel so nobody is reminded early after the upgrade.
     */
    private void moveReminderStateOntoPolls() throws Exception {
        inTransaction(() -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("""
                        UPDATE polls SET last_reminded_at = (
                          SELECT CAST(value AS INTEGER) FROM channel_config
                          WHERE channel_config.channel_id = polls.channel_id AND key = 'reminders.lastSent'
                        )
                        """);
                statement.execute("DELETE FROM channel_config WHERE key IN ('reminders.lastSent', 'reminders.lastSlot')");
            }
        });
    }

    /** Returns true only when the column was missing and has now been added. */
    private boolean ensurePollsColumn(String columnName, String definition) {
        if (columnExists("polls", columnName)) {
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

    private boolean columnExists(String table, String columnName) {
        boolean exists = false;
        try (Statement statement = connection.createStatement()) {
            ResultSet rs = statement.executeQuery("PRAGMA table_info(" + table + ")");
            while (!exists && rs.next()) {
                exists = columnName.equalsIgnoreCase(rs.getString("name"));
            }
        } catch (Exception e) {
            LOGGER.warn("Failed checking {} table info", table, e);
        }
        return exists;
    }

    public synchronized Poll createPoll(String channelId, String creatorId, List<LocalDate> dates, Set<String> roleIds) throws Exception {
        return createPoll(channelId, null, creatorId, dates, roleIds);
    }

    /** @param guildId the guild the poll belongs to, or null for a poll outside a guild */
    public synchronized Poll createPoll(String channelId, String guildId, String creatorId, List<LocalDate> dates, Set<String> roleIds) throws Exception {
        String pollId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        long now = clock.millis();
        Poll poll = new Poll(pollId, channelId, creatorId, dates, roleIds, now);
        poll.setGuildId(guildId);

        // One transaction, so a failure part-way leaves no open poll without its dates behind.
        inTransaction(() -> {
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO polls(id, channel_id, creator_id, message_id, closed, view_mode, reminder_message_id, roles, ready_notified_at, ready_notified_dates, created_at, guild_id) VALUES (?, ?, ?, NULL, 0, 'LIST', NULL, ?, NULL, NULL, ?, ?)")) {
                insert.setString(1, poll.getId());
                insert.setString(2, channelId);
                insert.setString(3, creatorId);
                insert.setString(4, roleIds == null || roleIds.isEmpty() ? null : mapper.writeValueAsString(roleIds));
                insert.setLong(5, now);
                insert.setString(6, guildId);
                insert.executeUpdate();
            }

            try (PreparedStatement insertDate = connection.prepareStatement("INSERT INTO poll_dates(poll_id, date) VALUES (?, ?)")) {
                for (LocalDate date : poll.getDates()) {
                    insertDate.setString(1, poll.getId());
                    insertDate.setString(2, DateUtil.formatIso(date));
                    insertDate.executeUpdate();
                }
                insertDate.setString(1, poll.getId());
                insertDate.setString(2, NONE);
                insertDate.executeUpdate();
            }
        });

        return poll;
    }

    public synchronized Optional<Poll> findById(String pollId) {
        return listPolls("WHERE id = ?", pollId).stream().findFirst();
    }

    public synchronized Optional<Poll> findByMessageId(String messageId) {
        return listPolls("WHERE message_id = ? LIMIT 1", messageId).stream().findFirst();
    }

    public synchronized List<Poll> openPolls() {
        return listPolls("WHERE closed = 0 ORDER BY created_at DESC");
    }

    public synchronized List<Poll> allPolls() {
        return listPolls("ORDER BY created_at DESC");
    }

    /** Toggles the user's vote for {@code date}; voting for a date withdraws their "none of these dates" answer. */
    public synchronized boolean toggleVote(String pollId, LocalDate date, String userId) throws Exception {
        return toggleAnswer(pollId, DateUtil.formatIso(date), userId);
    }

    /** Toggles the user's "none of these dates" answer; giving it withdraws all their date votes. */
    public synchronized boolean toggleNone(String pollId, String userId) throws Exception {
        return toggleAnswer(pollId, NONE, userId);
    }

    private boolean toggleAnswer(String pollId, String storedDate, String userId) throws Exception {
        if (!isPollOpen(pollId) || !isKnownPollDate(pollId, storedDate)) {
            return false;
        }

        boolean adding = !hasVote(pollId, storedDate, userId);

        inTransaction(() -> {
            if (adding) {
                insertVote(pollId, storedDate, userId);
                if (NONE.equals(storedDate)) {
                    removeNonNoneVotes(pollId, userId);
                } else {
                    deleteVote(pollId, NONE, userId);
                }
            } else {
                deleteVote(pollId, storedDate, userId);
            }
        });
        return true;
    }

    public synchronized boolean toggleAll(String pollId, String userId) throws Exception {
        if (!isPollOpen(pollId)) {
            return false;
        }

        boolean allSelected = allDatesSelected(pollId, userId);

        inTransaction(() -> {
            if (allSelected) {
                removeNonNoneVotes(pollId, userId);
            } else {
                insertVotesForAllDates(pollId, userId);
                deleteVote(pollId, NONE, userId);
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

    public synchronized void setReminderMessageIds(String pollId, List<String> reminderMessageIds) throws Exception {
        try (PreparedStatement update = connection.prepareStatement("UPDATE polls SET reminder_message_id = ? WHERE id = ?")) {
            update.setString(1, reminderMessageIds.isEmpty() ? null : mapper.writeValueAsString(reminderMessageIds));
            update.setString(2, pollId);
            update.executeUpdate();
        }
    }

    public synchronized void setGuildId(String pollId, String guildId) throws Exception {
        try (PreparedStatement update = connection.prepareStatement("UPDATE polls SET guild_id = ? WHERE id = ?")) {
            update.setString(1, guildId);
            update.setString(2, pollId);
            update.executeUpdate();
        }
    }

    public synchronized void setLastRemindedAt(String pollId, long remindedAt) throws Exception {
        try (PreparedStatement update = connection.prepareStatement("UPDATE polls SET last_reminded_at = ? WHERE id = ?")) {
            update.setLong(1, remindedAt);
            update.setString(2, pollId);
            update.executeUpdate();
        }
    }

    /** Records that the creator was told everyone responded, and which dates suited everyone then. */
    public synchronized void markReadyNotified(String pollId, long notifiedAt, List<LocalDate> dates) throws Exception {
        inTransaction(() -> {
            try (PreparedStatement update = connection.prepareStatement("UPDATE polls SET ready_notified_at = ? WHERE id = ?")) {
                update.setLong(1, notifiedAt);
                update.setString(2, pollId);
                update.executeUpdate();
            }
            writeReadyNotifiedDates(pollId, dates);
        });
    }

    private void writeReadyNotifiedDates(String pollId, List<LocalDate> dates) throws Exception {
        try (PreparedStatement update = connection.prepareStatement("UPDATE polls SET ready_notified_dates = ? WHERE id = ?")) {
            update.setString(1, mapper.writeValueAsString(dates.stream().map(DateUtil::formatIso).toList()));
            update.setString(2, pollId);
            update.executeUpdate();
        }
    }

    /**
     * The one place that turns polls rows into polls. {@code tail} is everything after
     * {@code SELECT * FROM polls} (WHERE / ORDER BY / LIMIT, with {@code ?} for {@code binds}); dates and
     * votes of the matching polls are loaded in one query each through the same tail.
     */
    private List<Poll> listPolls(String tail, String... binds) {
        String matchingIds = "(SELECT id FROM polls " + tail + ")";
        Map<String, List<LocalDate>> datesByPollId = loadDatesByPollId(matchingIds, binds);
        Map<String, Votes> votesByPollId = loadVotesByPollId(matchingIds, binds);

        List<Poll> polls = new ArrayList<>();
        try (PreparedStatement stmt = connection.prepareStatement("SELECT * FROM polls " + tail)) {
            bind(stmt, binds);
            ResultSet rs = stmt.executeQuery();
            while (rs.next()) {
                polls.add(readPoll(rs, datesByPollId, votesByPollId));
            }
        } catch (Exception e) {
            LOGGER.warn("Failed listing polls", e);
            return List.of();
        }
        return polls;
    }

    private Poll readPoll(ResultSet rs, Map<String, List<LocalDate>> datesByPollId,
                          Map<String, Votes> votesByPollId) throws Exception {
        String id = rs.getString("id");
        Poll poll = new Poll(id, rs.getString("channel_id"), rs.getString("creator_id"),
                datesByPollId.getOrDefault(id, List.of()), parseRoleIds(id, rs.getString("roles")), rs.getLong("created_at"));
        poll.setMessageId(rs.getString("message_id"));
        poll.setClosed(rs.getInt("closed") == 1);
        poll.setReminderMessageIds(parseReminderMessageIds(id, rs.getString("reminder_message_id")));
        poll.setViewMode("GRID".equalsIgnoreCase(rs.getString("view_mode")) ? Poll.ViewMode.GRID : Poll.ViewMode.LIST);
        long ready = rs.getLong("ready_notified_at");
        if (!rs.wasNull()) {
            poll.setReadyNotifiedAt(ready);
        }
        poll.setReadyNotifiedDates(parseReadyNotifiedDates(id, rs.getString("ready_notified_dates")));
        poll.setGuildId(rs.getString("guild_id"));
        // A poll scoped to @everyone (role id = guild id) predates that being refused; no member lists that
        // role, so it is read as having no role. A poll still without a guild gets this once it learns it.
        if (poll.getGuildId() != null && poll.getRoleIds().equals(Set.of(poll.getGuildId()))) {
            poll.setRoleIds(null);
        }
        long reminded = rs.getLong("last_reminded_at");
        if (!rs.wasNull()) {
            poll.setLastRemindedAt(reminded);
        }

        // Votes may name dates missing from poll_dates (legacy databases); they still show up.
        Votes votes = votesByPollId.getOrDefault(id, Votes.EMPTY);
        votes.byDate().forEach((date, users) -> users.forEach(user -> poll.addVote(date, user)));
        votes.none().forEach(poll::addNoneVote);
        return poll;
    }

    /** The votes of one poll as stored: per date, and the users who answered "none of these dates". */
    private record Votes(Map<LocalDate, Set<String>> byDate, Set<String> none) {
        static final Votes EMPTY = new Votes(Map.of(), Set.of());

        Votes() {
            this(new LinkedHashMap<>(), new LinkedHashSet<>());
        }
    }

    /** The stored date as a date, or null (after a warning) when it is neither an ISO date nor the none marker. */
    private static LocalDate dateOrSkip(String pollId, String stored, String column) {
        Optional<LocalDate> date = DateUtil.parseIso(stored);
        if (date.isEmpty()) {
            LOGGER.warn("Skipping value '{}' in {} of poll {}: it is not an ISO date", stored, column, pollId);
        }
        return date.orElse(null);
    }

    private Map<String, List<LocalDate>> loadDatesByPollId(String matchingIds, String[] binds) {
        Map<String, List<LocalDate>> datesByPollId = new HashMap<>();
        String sql = "SELECT poll_id, date FROM poll_dates WHERE poll_id IN " + matchingIds + " ORDER BY date ASC";
        try (PreparedStatement stmt = connection.prepareStatement(sql)) {
            bind(stmt, binds);
            ResultSet rs = stmt.executeQuery();
            while (rs.next()) {
                String pollId = rs.getString("poll_id");
                String stored = rs.getString("date");
                // The none marker is every poll's last row; it is not one of the dates on offer.
                LocalDate date = NONE.equals(stored) ? null : dateOrSkip(pollId, stored, "poll_dates.date");
                if (date != null) {
                    datesByPollId.computeIfAbsent(pollId, _ -> new ArrayList<>()).add(date);
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Failed loading poll dates", e);
        }
        return datesByPollId;
    }

    private Map<String, Votes> loadVotesByPollId(String matchingIds, String[] binds) {
        Map<String, Votes> votesByPollId = new HashMap<>();
        String sql = "SELECT poll_id, date, user_id FROM poll_votes WHERE poll_id IN " + matchingIds;
        try (PreparedStatement stmt = connection.prepareStatement(sql)) {
            bind(stmt, binds);
            ResultSet rs = stmt.executeQuery();
            while (rs.next()) {
                String pollId = rs.getString("poll_id");
                String stored = rs.getString("date");
                String userId = rs.getString("user_id");
                if (NONE.equals(stored)) {
                    votesByPollId.computeIfAbsent(pollId, _ -> new Votes()).none().add(userId);
                    continue;
                }
                LocalDate date = dateOrSkip(pollId, stored, "poll_votes.date");
                if (date != null) {
                    votesByPollId.computeIfAbsent(pollId, _ -> new Votes())
                            .byDate().computeIfAbsent(date, _ -> new LinkedHashSet<>()).add(userId);
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Failed loading poll votes", e);
        }
        return votesByPollId;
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

    /** Reads a JSON array of ids, or the single plain id that databases written before reminders spanned several messages hold. */
    private List<String> parseReminderMessageIds(String pollId, String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        if (!raw.startsWith("[")) {
            return List.of(raw);
        }
        try {
            return mapper.readValue(raw, STRING_LIST);
        } catch (Exception parseError) {
            LOGGER.warn("Failed parsing reminder_message_id JSON while loading poll {}", pollId, parseError);
            return List.of();
        }
    }

    private List<LocalDate> parseReadyNotifiedDates(String pollId, String raw) {
        if (raw == null) {
            return null;
        }
        try {
            return mapper.readValue(raw, STRING_LIST).stream()
                    .map(stored -> dateOrSkip(pollId, stored, "polls.ready_notified_dates"))
                    .filter(Objects::nonNull)
                    .toList();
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
            deleteVotes.setString(3, NONE);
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

    private void insertVotesForAllDates(String pollId, String userId) throws Exception {
        try (PreparedStatement insertVotes = connection.prepareStatement(
                "INSERT OR IGNORE INTO poll_votes(poll_id, date, user_id) " +
                        "SELECT ?, date, ? FROM poll_dates WHERE poll_id = ? AND date <> ?"
        )) {
            insertVotes.setString(1, pollId);
            insertVotes.setString(2, userId);
            insertVotes.setString(3, pollId);
            insertVotes.setString(4, NONE);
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
        // Legacy databases have no foreign key from poll_votes to poll_dates, so a vote can exist for a
        // date that poll_dates lacks; such a date is still known (it is shown) and must stay toggleable.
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

    private boolean allDatesSelected(String pollId, String userId) throws Exception {
        long totalDates;
        try (PreparedStatement totalStmt = connection.prepareStatement("SELECT COUNT(*) FROM poll_dates WHERE poll_id = ? AND date <> ?")) {
            totalStmt.setString(1, pollId);
            totalStmt.setString(2, NONE);
            ResultSet rs = totalStmt.executeQuery();
            rs.next(); // COUNT(*) always yields exactly one row.
            totalDates = rs.getLong(1);
        }

        long selectedDates;
        try (PreparedStatement selectedStmt = connection.prepareStatement("SELECT COUNT(DISTINCT date) FROM poll_votes WHERE poll_id = ? AND user_id = ? AND date <> ?")) {
            selectedStmt.setString(1, pollId);
            selectedStmt.setString(2, userId);
            selectedStmt.setString(3, NONE);
            ResultSet rs = selectedStmt.executeQuery();
            rs.next(); // COUNT(DISTINCT ...) always yields exactly one row.
            selectedDates = rs.getLong(1);
        }

        return selectedDates == totalDates;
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

    private static void bind(PreparedStatement stmt, String[] binds) throws Exception {
        for (int i = 0; i < binds.length; i++) {
            stmt.setString(i + 1, binds[i]);
        }
    }

    @FunctionalInterface
    interface SqlOperation {
        void run() throws Exception;
    }

    public synchronized Optional<String> getChannelConfig(String channelId, String key) {
        Optional<String> value = Optional.empty();
        try (PreparedStatement stmt = connection.prepareStatement("SELECT value FROM channel_config WHERE channel_id = ? AND key = ?")) {
            stmt.setString(1, channelId);
            stmt.setString(2, key);
            ResultSet rs = stmt.executeQuery();
            if (rs.next()) {
                value = Optional.ofNullable(rs.getString("value"));
            }
        } catch (Exception e) {
            LOGGER.warn("Failed reading channel config", e);
        }
        return value;
    }

    public synchronized void setChannelConfig(String channelId, String key, String value) {
        try (PreparedStatement stmt = connection.prepareStatement("INSERT INTO channel_config(channel_id, key, value) VALUES (?, ?, ?) ON CONFLICT(channel_id, key) DO UPDATE SET value = excluded.value")) {
            stmt.setString(1, channelId);
            stmt.setString(2, key);
            stmt.setString(3, value);
            stmt.executeUpdate();
        } catch (Exception e) {
            LOGGER.warn("Failed writing channel config", e);
        }
    }

    public synchronized void clearChannelConfig(String channelId, String key) {
        try (PreparedStatement stmt = connection.prepareStatement("DELETE FROM channel_config WHERE channel_id = ? AND key = ?")) {
            stmt.setString(1, channelId);
            stmt.setString(2, key);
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

