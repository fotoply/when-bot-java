package dev.fotoply.discord.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fotoply.discord.ChannelConfigKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static dev.fotoply.discord.TestDates.dates;
import static dev.fotoply.discord.TestDates.date;

class PollStoreExampleDataTest {

    @TempDir
    Path tempDir;

    @Test
    void exampleData_allPolls_whenFixtureLoaded_hydratesRealisticState() throws Exception {
        Path dbPath = copyExampleDatabase(tempDir);

        try (PollStore store = new PollStore(new ObjectMapper(), dbPath)) {

            List<Poll> all = store.allPolls();
            assertThat(all).hasSize(55);
            assertThat(store.openPolls()).hasSize(1);

            assertThat(all).anyMatch(Poll::isClosed);
            assertThat(all).anyMatch(p -> !p.isClosed());
            assertThat(pollsWithoutNoneRow(dbPath)).isZero();
            assertThat(all).anyMatch(p -> p.getReminderMessageId() != null && !p.getReminderMessageId().isBlank());

            String delayMs = store.getChannelConfig("517400705095434248", ChannelConfigKeys.READY_DELAY_MS).orElse(null);
            assertThat(delayMs).isEqualTo("2000");
        }
    }

    @Test
    void exampleData_createPoll_whenLegacyFixtureMigrated_createsPollSuccessfully() throws Exception {
        Path dbPath = copyExampleDatabase(tempDir);
        try (PollStore store = new PollStore(new ObjectMapper(), dbPath)) {
            int before = store.allPolls().size();
            Poll created = store.createPoll("1270802811323551839", "132588829663035392", dates("2026-04-17", "2026-04-18"), null);

            assertThat(created.getId()).isNotBlank();
            assertThat(store.findById(created.getId())).isPresent();
            assertThat(store.allPolls()).hasSize(before + 1);
            assertThat(created.getDates()).containsExactly(date("2026-04-17"), date("2026-04-18"));
        }
    }

    /** Every stored poll carries the row that lets people answer "none of these dates". */
    private static int pollsWithoutNoneRow(Path dbPath) throws Exception {
        try (java.sql.Connection connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
             java.sql.Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(
                     "SELECT COUNT(*) FROM polls WHERE id NOT IN (SELECT poll_id FROM poll_dates WHERE date = '__none__')")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private Path copyExampleDatabase(Path targetDir) throws Exception {
        Path sourceBase = Path.of("example-data");
        Path db = targetDir.resolve("when.db");

        Files.copy(sourceBase.resolve("when.db"), db, StandardCopyOption.REPLACE_EXISTING);
        copyIfExists(sourceBase.resolve("when.db-shm"), targetDir.resolve("when.db-shm"));
        copyIfExists(sourceBase.resolve("when.db-wal"), targetDir.resolve("when.db-wal"));

        return db;
    }

    private void copyIfExists(Path source, Path target) throws Exception {
        if (Files.exists(source)) {
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}




