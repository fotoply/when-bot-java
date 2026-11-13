package dev.fotoply.discord.store;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.fotoply.discord.ChannelConfigKeys;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static dev.fotoply.discord.TestDates.date;
import static dev.fotoply.discord.TestDates.dates;

/** Schema creation and legacy-database upgrades, separated from ordinary store behaviour. */
class PollStoreMigrationTest {

    @TempDir
    Path tempDir;

    @Test
    void dbInit_constructor_whenNestedPathProvided_createsSchemaPragmasAndParentDirectories() throws Exception {
        Path db = tempDir.resolve("nested").resolve("folder").resolve("schema.db");

        try (PollStore ignored = new PollStore(new ObjectMapper(), db);
             Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath())) {
            assertThat(db.getParent()).exists();
            assertThat(tableExists(conn, "polls")).isTrue();
            assertThat(tableExists(conn, "poll_dates")).isTrue();
            assertThat(tableExists(conn, "poll_votes")).isTrue();
            assertThat(tableExists(conn, "channel_config")).isTrue();

            assertThat(stringPragma(conn, "journal_mode")).isEqualToIgnoringCase("wal");
        }
    }

    @Test
    void dbMigration_constructor_whenLegacySchemaLoaded_addsMissingColumnsIdempotentlyAndHydratesLegacyRows() throws Exception {
        Path db = tempDir.resolve("legacy.db");

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE polls (id TEXT PRIMARY KEY, channel_id TEXT NOT NULL, creator_id TEXT NOT NULL, message_id TEXT NULL, closed INTEGER NOT NULL DEFAULT 0)");
            stmt.execute("CREATE TABLE poll_dates (poll_id TEXT NOT NULL, date TEXT NOT NULL, PRIMARY KEY (poll_id, date))");
            stmt.execute("CREATE TABLE poll_votes (poll_id TEXT NOT NULL, date TEXT NOT NULL, user_id TEXT NOT NULL, PRIMARY KEY (poll_id, date, user_id))");
            stmt.execute("CREATE TABLE channel_config (guild_id TEXT NOT NULL, channel_id TEXT NOT NULL, key TEXT NOT NULL, value TEXT NOT NULL, PRIMARY KEY (guild_id, channel_id, key))");

            stmt.execute("INSERT INTO polls(id, channel_id, creator_id, message_id, closed) VALUES ('p1', 'c1', 'u1', 'm1', 0)");
            stmt.execute("INSERT INTO poll_dates(poll_id, date) VALUES ('p1', '2026-04-19')");
            stmt.execute("INSERT INTO poll_votes(poll_id, date, user_id) VALUES ('p1', '2026-05-05', 'u2')");
            stmt.execute("INSERT INTO poll_votes(poll_id, date, user_id) VALUES ('p1', 'legacy-extra-date', 'u3')");
            stmt.execute("UPDATE polls SET closed = 0 WHERE id = 'p1'");
        }

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.findById("p1").orElseThrow();
            assertThat(poll.getDates()).containsExactly(date("2026-04-19"));
            assertThat(poll.votersFor(date("2026-05-05"))).containsExactly("u2");
            assertThat(poll.voters()).doesNotContain("u3");

            assertThat(columnExists(db, "polls", "view_mode")).isTrue();
            assertThat(columnExists(db, "polls", "reminder_message_id")).isTrue();
            assertThat(columnExists(db, "polls", "roles")).isTrue();
            assertThat(columnExists(db, "polls", "ready_notified_at")).isTrue();
            assertThat(columnExists(db, "polls", "created_at")).isTrue();
        }

        try (PollStore ignored = new PollStore(new ObjectMapper(), db)) {
            assertThat(columnExists(db, "polls", "view_mode")).isTrue();
        }
    }

    /** Legacy databases have no foreign key, so a vote for a date missing from poll_dates is still a shown date. */
    @Test
    void dbMigration_toggleVote_whenLegacyVoteDateMissingFromPollDates_stillTogglesIt() throws Exception {
        Path db = tempDir.resolve("legacy-orphan-vote.db");

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE polls (id TEXT PRIMARY KEY, channel_id TEXT NOT NULL, creator_id TEXT NOT NULL, message_id TEXT NULL, closed INTEGER NOT NULL DEFAULT 0)");
            stmt.execute("CREATE TABLE poll_dates (poll_id TEXT NOT NULL, date TEXT NOT NULL, PRIMARY KEY (poll_id, date))");
            stmt.execute("CREATE TABLE poll_votes (poll_id TEXT NOT NULL, date TEXT NOT NULL, user_id TEXT NOT NULL, PRIMARY KEY (poll_id, date, user_id))");
            stmt.execute("INSERT INTO polls(id, channel_id, creator_id, message_id, closed) VALUES ('p1', 'c1', 'u1', 'm1', 0)");
            stmt.execute("INSERT INTO poll_dates(poll_id, date) VALUES ('p1', '2026-04-19')");
            stmt.execute("INSERT INTO poll_votes(poll_id, date, user_id) VALUES ('p1', '2026-05-05', 'u2')");
        }

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            assertThat(store.toggleVote("p1", date("2026-05-05"), "u2")).isTrue();
            assertThat(store.findById("p1").orElseThrow().votersFor(date("2026-05-05"))).isEmpty();
        }
    }

    /** Nothing in the stored data is trusted to be a date: a value that is neither an ISO date nor the none marker is dropped, loudly. */
    @Test
    void dbMigration_load_whenStoredValueIsNotAnIsoDateOrNone_skipsItAndLogsAWarning() throws Exception {
        Path db = tempDir.resolve("garbage-dates.db");
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        Logger storeLogger = (Logger) LoggerFactory.getLogger(PollStore.class);
        logs.start();
        storeLogger.addAppender(logs);

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            String pollId = store.createPoll("c1", "u1", dates("2026-04-19", "2026-04-20"), null).getId();
            store.toggleVote(pollId, date("2026-04-19"), "u2");
            store.toggleNone(pollId, "u3");
            try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
                 Statement stmt = conn.createStatement()) {
                stmt.execute("INSERT INTO poll_dates(poll_id, date) VALUES ('" + pollId + "', 'sometime-in-may')");
                stmt.execute("INSERT INTO poll_votes(poll_id, date, user_id) VALUES ('" + pollId + "', 'sometime-in-may', 'u4')");
                stmt.execute("UPDATE polls SET ready_notified_at = 5, ready_notified_dates = '[\"2026-04-19\",\"soon\"]' WHERE id = '" + pollId + "'");
            }

            Poll poll = store.findById(pollId).orElseThrow();

            assertThat(poll.getDates()).containsExactly(date("2026-04-19"), date("2026-04-20"));
            assertThat(poll.votersFor(date("2026-04-19"))).containsExactly("u2");
            assertThat(poll.getNoneVoters()).containsExactly("u3");
            assertThat(poll.voters()).containsExactlyInAnyOrder("u2", "u3");
            assertThat(poll.getReadyNotifiedDates()).containsExactly(date("2026-04-19"));
            assertThat(logs.list).filteredOn(event -> event.getLevel() == Level.WARN)
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .anyMatch(message -> message.contains("'sometime-in-may'") && message.contains("poll_dates.date"))
                    .anyMatch(message -> message.contains("'sometime-in-may'") && message.contains("poll_votes.date"))
                    .anyMatch(message -> message.contains("'soon'") && message.contains("ready_notified_dates"));
        } finally {
            storeLogger.detachAppender(logs);
        }
    }

    /**
     * Older builds cleared ready_notified_at on every vote, so a marker that survived to the upgrade
     * was set after the last vote. Backfilling the current common dates keeps those polls from pinging
     * their creators again right after the upgrade.
     */
    @Test
    void dbMigration_constructor_whenReadyDatesColumnMissing_backfillsCommonDatesForNotifiedPolls() throws Exception {
        Path db = tempDir.resolve("ready-dates-backfill.db");

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE polls (id TEXT PRIMARY KEY, channel_id TEXT NOT NULL, creator_id TEXT NOT NULL, message_id TEXT NULL, closed INTEGER NOT NULL DEFAULT 0, view_mode TEXT NOT NULL DEFAULT 'LIST', reminder_message_id TEXT NULL, roles TEXT NULL, ready_notified_at INTEGER NULL, created_at INTEGER NOT NULL DEFAULT 0)");
            stmt.execute("CREATE TABLE poll_dates (poll_id TEXT NOT NULL, date TEXT NOT NULL, PRIMARY KEY (poll_id, date))");
            stmt.execute("CREATE TABLE poll_votes (poll_id TEXT NOT NULL, date TEXT NOT NULL, user_id TEXT NOT NULL, PRIMARY KEY (poll_id, date, user_id))");

            stmt.execute("INSERT INTO polls(id, channel_id, creator_id, ready_notified_at) VALUES ('notified', 'c1', 'u1', 555)");
            stmt.execute("INSERT INTO polls(id, channel_id, creator_id, ready_notified_at) VALUES ('pending', 'c1', 'u1', NULL)");
            for (String poll : List.of("notified", "pending")) {
                stmt.execute("INSERT INTO poll_dates(poll_id, date) VALUES ('" + poll + "', '2026-04-19')");
                stmt.execute("INSERT INTO poll_dates(poll_id, date) VALUES ('" + poll + "', '2026-04-20')");
                stmt.execute("INSERT INTO poll_dates(poll_id, date) VALUES ('" + poll + "', '__none__')");
                stmt.execute("INSERT INTO poll_votes(poll_id, date, user_id) VALUES ('" + poll + "', '2026-04-19', 'a')");
                stmt.execute("INSERT INTO poll_votes(poll_id, date, user_id) VALUES ('" + poll + "', '2026-04-20', 'a')");
                stmt.execute("INSERT INTO poll_votes(poll_id, date, user_id) VALUES ('" + poll + "', '2026-04-20', 'b')");
            }
        }

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            assertThat(columnExists(db, "polls", "ready_notified_dates")).isTrue();
            assertThat(store.findById("notified").orElseThrow().getReadyNotifiedDates()).containsExactly(date("2026-04-20"));
            assertThat(store.findById("pending").orElseThrow().getReadyNotifiedDates()).isNull();
        }
    }

    /**
     * Databases written before a reminder could span several messages hold one plain id in
     * reminder_message_id; newer ones hold a JSON array. Both must read as the list of tracked messages,
     * and the first write after the upgrade turns a plain id into an array.
     */
    @Test
    void dbMigration_constructor_whenReminderMessageIdIsPlainOrJson_readsBothShapes() throws Exception {
        Path db = tempDir.resolve("reminder-ids.db");

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            for (String id : List.of("plain", "array", "blank", "broken", "none")) {
                store.createPoll("c1", "u1", dates("2026-04-19"), null);
            }
        }
        List<String> pollIds = new ArrayList<>();
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement stmt = conn.createStatement()) {
            try (ResultSet rs = stmt.executeQuery("SELECT id FROM polls ORDER BY rowid")) {
                while (rs.next()) {
                    pollIds.add(rs.getString(1));
                }
            }
            String[] stored = {"'123456'", "'[\"11\",\"22\",\"33\"]'", "'  '", "'[\"11\"'", "NULL"};
            for (int i = 0; i < stored.length; i++) {
                stmt.execute("UPDATE polls SET reminder_message_id = " + stored[i] + " WHERE id = '" + pollIds.get(i) + "'");
            }
        }

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            assertThat(store.findById(pollIds.get(0)).orElseThrow().getReminderMessageIds()).containsExactly("123456");
            assertThat(store.findById(pollIds.get(1)).orElseThrow().getReminderMessageIds()).containsExactly("11", "22", "33");
            assertThat(store.findById(pollIds.get(2)).orElseThrow().getReminderMessageIds()).isEmpty();
            assertThat(store.findById(pollIds.get(3)).orElseThrow().getReminderMessageIds()).isEmpty();
            assertThat(store.findById(pollIds.get(4)).orElseThrow().getReminderMessageIds()).isEmpty();

            store.setReminderMessageIds(pollIds.get(0), List.of("123456", "123457"));
            assertThat(store.findById(pollIds.get(0)).orElseThrow().getReminderMessageIds()).containsExactly("123456", "123457");
        }
    }

    /**
     * Older databases keyed channel settings by guild and channel and kept the reminder throttle in
     * there too. Upgrading must keep every setting, prefer a real guild's row over one written under
     * an empty guild id, and hand each poll its channel's last reminder time.
     */
    @Test
    void dbMigration_constructor_whenChannelConfigKeyedByGuild_rekeysByChannelAndMovesReminderStateOntoPolls() throws Exception {
        Path db = tempDir.resolve("config-by-guild.db");

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE polls (id TEXT PRIMARY KEY, channel_id TEXT NOT NULL, creator_id TEXT NOT NULL, message_id TEXT NULL, closed INTEGER NOT NULL DEFAULT 0, view_mode TEXT NOT NULL DEFAULT 'LIST', reminder_message_id TEXT NULL, roles TEXT NULL, ready_notified_at INTEGER NULL, ready_notified_dates TEXT NULL, created_at INTEGER NOT NULL DEFAULT 0)");
            stmt.execute("CREATE TABLE poll_dates (poll_id TEXT NOT NULL, date TEXT NOT NULL, PRIMARY KEY (poll_id, date))");
            stmt.execute("CREATE TABLE poll_votes (poll_id TEXT NOT NULL, date TEXT NOT NULL, user_id TEXT NOT NULL, PRIMARY KEY (poll_id, date, user_id))");
            stmt.execute("CREATE TABLE channel_config (guild_id TEXT NOT NULL, channel_id TEXT NOT NULL, key TEXT NOT NULL, value TEXT NOT NULL, PRIMARY KEY (guild_id, channel_id, key))");

            stmt.execute("INSERT INTO polls(id, channel_id, creator_id, closed) VALUES ('open-reminded', 'c1', 'u1', 0)");
            stmt.execute("INSERT INTO polls(id, channel_id, creator_id, closed) VALUES ('closed-reminded', 'c1', 'u1', 1)");
            stmt.execute("INSERT INTO polls(id, channel_id, creator_id, closed) VALUES ('open-never-reminded', 'c2', 'u1', 0)");

            stmt.execute("INSERT INTO channel_config VALUES ('g1', 'c1', 'reminders.enabled', 'false')");
            stmt.execute("INSERT INTO channel_config VALUES ('', 'c1', 'reminders.enabled', 'true')");
            stmt.execute("INSERT INTO channel_config VALUES ('', 'c1', 'reminders.lastSent', '111')");
            stmt.execute("INSERT INTO channel_config VALUES ('g1', 'c1', 'reminders.lastSent', '222')");
            stmt.execute("INSERT INTO channel_config VALUES ('g1', 'c1', 'reminders.lastSlot', '333')");
            stmt.execute("INSERT INTO channel_config VALUES ('g1', 'c2', 'default_role', 'role-7')");
            stmt.execute("INSERT INTO channel_config VALUES ('', 'c3', 'ready.delayMs', '2000')");
        }

        // Opened twice: the second start must find nothing left to migrate and change nothing.
        for (int start = 1; start <= 2; start++) {
            try (PollStore store = new PollStore(new ObjectMapper(), db)) {
                assertThat(columnExists(db, "channel_config", "guild_id")).isFalse();
                assertThat(columnExists(db, "polls", "guild_id")).isTrue();
                assertThat(columnExists(db, "polls", "last_reminded_at")).isTrue();

                assertThat(store.getChannelConfig("c1", ChannelConfigKeys.REMINDERS_ENABLED)).contains("false");
                assertThat(store.getChannelConfig("c2", ChannelConfigKeys.DEFAULT_ROLE)).contains("role-7");
                assertThat(store.getChannelConfig("c3", ChannelConfigKeys.READY_DELAY_MS)).contains("2000");
                assertThat(store.getChannelConfig("c1", "reminders.lastSent")).isEmpty();
                assertThat(store.getChannelConfig("c1", "reminders.lastSlot")).isEmpty();

                assertThat(store.findById("open-reminded").orElseThrow().getLastRemindedAt()).isEqualTo(222L);
                assertThat(store.findById("closed-reminded").orElseThrow().getLastRemindedAt()).isEqualTo(222L);
                assertThat(store.findById("open-never-reminded").orElseThrow().getLastRemindedAt()).isNull();
                assertThat(store.findById("open-reminded").orElseThrow().getGuildId()).isNull();

                // The migrated table takes writes like a fresh one.
                store.setChannelConfig("c1", ChannelConfigKeys.REMINDERS_ENABLED, "false");
                assertThat(store.getChannelConfig("c1", ChannelConfigKeys.REMINDERS_ENABLED)).contains("false");
            }
        }
    }

    /**
     * Migration runs against databases this build has never seen, so neither probing for a column
     * nor adding one may be allowed to abort startup. Failing the {@code PRAGMA table_info} probe is
     * the worse case: the store then believes the column is missing and issues an {@code ALTER TABLE}
     * that the database rejects as a duplicate.
     */
    @Test
    void dbMigration_constructor_whenColumnProbeAndAlterBothFail_stillOpensTheStore() throws Exception {
        Path db = tempDir.resolve("migration-failure.db");
        AtomicInteger statementsCreated = new AtomicInteger();

        try (Connection real = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath())) {
            Connection flaky = spy(real);
            // Statements 1 and 2 build the schema; the third is the first column probe, and the
            // duplicate-column ALTER it provokes fails on its own.
            doAnswer(invocation -> {
                if (statementsCreated.incrementAndGet() == 3) {
                    throw new SQLException("connection went away mid-probe");
                }
                return invocation.callRealMethod();
            }).when(flaky).createStatement();

            try (MockedStatic<DriverManager> drivers = Mockito.mockStatic(DriverManager.class)) {
                drivers.when(() -> DriverManager.getConnection(anyString())).thenReturn(flaky);

                try (PollStore store = new PollStore(new ObjectMapper(), db)) {
                    Poll poll = store.createPoll("channel", "creator", dates("2026-04-19"), null);

                    assertThat(store.findById(poll.getId())).isPresent();
                }
            }
        }

        assertThat(columnExists(db, "polls", "view_mode")).isTrue();
    }

    @Test
    void dbMigration_constructor_whenSchemaAlreadyCurrent_attemptsNoColumnAlters() throws Exception {
        Path db = tempDir.resolve("already-migrated.db");

        try (PollStore ignored = new PollStore(new ObjectMapper(), db)) {
            assertThat(columnExists(db, "polls", "view_mode")).isTrue();
        }

        List<String> executed = new ArrayList<>();
        try (Connection real = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath())) {
            // A Mockito spy cannot wrap a live SQLite statement - it copies the handle's fields and
            // leaves the native pointer behind - so record through a plain JDK proxy instead.
            Connection recording = recordingConnection(real, executed);

            try (MockedStatic<DriverManager> drivers = Mockito.mockStatic(DriverManager.class)) {
                drivers.when(() -> DriverManager.getConnection(anyString())).thenReturn(recording);

                try (PollStore ignored = new PollStore(new ObjectMapper(), db)) {
                    assertThat(executed).isNotEmpty();
                }
            }
        }

        assertThat(executed)
                .withFailMessage("Reopening a current schema must not re-run migrations, but ran: %s",
                        executed.stream().filter(sql -> sql.startsWith("ALTER TABLE")).toList())
                .noneMatch(sql -> sql.startsWith("ALTER TABLE"));
    }

    /** Shutdown runs from a {@code @PreDestroy}, where throwing would just noise up the logs. */
    @Test
    void dbShutdown_close_whenTheConnectionRefusesToClose_doesNotThrow() throws Exception {
        Path db = tempDir.resolve("close-failure.db");

        try (Connection real = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath())) {
            Connection flaky = spy(real);
            doThrow(new SQLException("close refused")).when(flaky).close();

            try (MockedStatic<DriverManager> drivers = Mockito.mockStatic(DriverManager.class)) {
                drivers.when(() -> DriverManager.getConnection(anyString())).thenReturn(flaky);

                PollStore store = new PollStore(new ObjectMapper(), db);

                assertThatCode(store::close).doesNotThrowAnyException();
            }
        }
    }

    private static Connection recordingConnection(Connection delegate, List<String> executed) {
        ClassLoader loader = PollStoreMigrationTest.class.getClassLoader();
        return (Connection) Proxy.newProxyInstance(loader, new Class<?>[]{Connection.class}, (_, method, args) -> {
            Object result = invoke(delegate, method, args);
            if (!"createStatement".equals(method.getName())) {
                return result;
            }
            Statement statement = (Statement) result;
            return Proxy.newProxyInstance(loader, new Class<?>[]{Statement.class}, (_, call, callArgs) -> {
                if ("execute".equals(call.getName()) && callArgs != null && callArgs.length > 0
                        && callArgs[0] instanceof String sql) {
                    executed.add(sql);
                }
                return invoke(statement, call, callArgs);
            });
        });
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException wrapped) {
            throw wrapped.getCause();
        }
    }

    private static boolean tableExists(Connection conn, String table) throws Exception {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='" + table + "'")) {
            return rs.next();
        }
    }

    private static boolean columnExists(Path db, String table, String column) throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) {
                    return true;
                }
            }
            return false;
        }
    }

    private static String stringPragma(Connection conn, String pragma) throws Exception {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("PRAGMA " + pragma)) {
            return rs.next() ? rs.getString(1) : "";
        }
    }
}
