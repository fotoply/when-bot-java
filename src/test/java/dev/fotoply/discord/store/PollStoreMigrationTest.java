package dev.fotoply.discord.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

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
            stmt.execute("INSERT INTO poll_votes(poll_id, date, user_id) VALUES ('p1', 'legacy-extra-date', 'u2')");
            stmt.execute("UPDATE polls SET closed = 0 WHERE id = 'p1'");
        }

        try (PollStore store = new PollStore(new ObjectMapper(), db)) {
            Poll poll = store.findById("p1").orElseThrow();
            assertThat(poll.getSelections()).containsKey("legacy-extra-date");
            assertThat(poll.getSelections().get("legacy-extra-date")).contains("u2");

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
