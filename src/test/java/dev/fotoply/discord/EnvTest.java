package dev.fotoply.discord;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EnvTest {

    @AfterEach
    void cleanup() {
        System.clearProperty("ENV_TEST_KEY");
        Env.resetDotEnvPathForTesting();
    }

    @Test
    void envResolve_resolve_whenSourcesPresent_usesPrecedenceAndSkipsBlanks() {
        Properties properties = new Properties();
        properties.setProperty("GUILD_ID", "sys");

        assertThat(Env.resolve("GUILD_ID", Map.of("GUILD_ID", "env"), properties, Map.of("GUILD_ID", "dot")))
                .isEqualTo("env");

        assertThat(Env.resolve("GUILD_ID", Map.of("GUILD_ID", "   "), properties, Map.of("GUILD_ID", "dot")))
                .isEqualTo("sys");

        Properties blankProperties = new Properties();
        blankProperties.setProperty("GUILD_ID", "\t");
        assertThat(Env.resolve("GUILD_ID", Map.of(), blankProperties, Map.of("GUILD_ID", "dot")))
                .isEqualTo("dot");
    }

    @Test
    void envResolve_resolve_whenEverySourceIsBlankOrMissing_resolvesToNull() {
        Properties blankProperties = new Properties();
        blankProperties.setProperty("GUILD_ID", " ");

        assertThat(Env.resolve("GUILD_ID", Map.of("GUILD_ID", " "), blankProperties, Map.of("GUILD_ID", "  ")))
                .isNull();
        assertThat(Env.resolve("GUILD_ID", Map.of(), new Properties(), Map.of())).isNull();
    }

    @Test
    void envResolve_resolve_whenDotEnvContainsGuildId_returnsDotEnvValue() {
        assertThat(Env.resolve("GUILD_ID", Map.of(), new Properties(), Map.of("GUILD_ID", "123456789")))
                .isEqualTo("123456789");
    }

    @Test
    void envRead_getOrDefault_whenDotEnvFileProvided_readsPropertiesFormat(@TempDir Path tempDir) throws Exception {
        Path dotEnv = tempDir.resolve("test.env");
        Files.writeString(dotEnv, "ENV_TEST_KEY=from_file\n");

        Env.setDotEnvPathForTesting(dotEnv);

        assertThat(Env.getOrDefault("ENV_TEST_KEY", "fallback")).isEqualTo("from_file");
    }

    @Test
    void envRequire_require_whenKeyMissing_throwsHelpfulError(@TempDir Path tempDir) {
        Env.setDotEnvPathForTesting(tempDir.resolve("missing.env"));

        assertThatThrownBy(() -> Env.require("ENV_TEST_KEY"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Missing required configuration: ENV_TEST_KEY")
                .hasMessageContaining("Checked sources in order");
    }

    @Test
    void envRequire_require_whenSystemPropertySet_returnsSystemValue(@TempDir Path tempDir) {
        Env.setDotEnvPathForTesting(tempDir.resolve("missing.env"));
        System.setProperty("ENV_TEST_KEY", "from-system");

        assertThat(Env.require("ENV_TEST_KEY")).isEqualTo("from-system");
    }

    @Test
    void envGetOrDefault_getOrDefault_whenNoSources_returnsFallback(@TempDir Path tempDir) {
        Env.setDotEnvPathForTesting(tempDir.resolve("missing.env"));

        assertThat(Env.getOrDefault("ENV_TEST_KEY", "fallback")).isEqualTo("fallback");
    }

    @Test
    void envRead_getOrDefault_whenDotEnvMalformed_ignoresFileAndUsesFallback(@TempDir Path tempDir) throws Exception {
        Path dotEnv = tempDir.resolve("bad.env");
        Files.writeString(dotEnv, "\u0000\u0001\u0002");
        Env.setDotEnvPathForTesting(dotEnv);

        assertThat(Env.getOrDefault("ENV_TEST_KEY", "fallback")).isEqualTo("fallback");
    }

    @Test
    void envRead_getOrDefault_whenDotEnvPathIsDirectory_handlesReadFailureAndUsesFallback(@TempDir Path tempDir) {
        Env.setDotEnvPathForTesting(tempDir);

        assertThat(Env.getOrDefault("ENV_TEST_KEY", "fallback")).isEqualTo("fallback");
    }

    @Test
    @Disabled("Known issue: .env is parsed as a Java properties file, where a backslash is an escape character")
    void dotEnv_whenValueIsAWindowsPath_keepsItsBackslashes(@TempDir Path tempDir) throws Exception {
        Path dotEnv = tempDir.resolve(".env");
        Files.writeString(dotEnv, "ENV_TEST_KEY=C:\\bots\\when\\data\\when.db\n");
        Env.setDotEnvPathForTesting(dotEnv);

        assertThat(Env.getOrDefault("ENV_TEST_KEY", "unset")).isEqualTo("C:\\bots\\when\\data\\when.db");
    }

    /** A trailing space after a pasted token is invisible in an editor and breaks the login. */
    @Test
    @Disabled("Known issue: trailing whitespace in .env becomes part of the value")
    void dotEnv_whenValueHasTrailingWhitespace_ignoresIt(@TempDir Path tempDir) throws Exception {
        Path dotEnv = tempDir.resolve(".env");
        Files.writeString(dotEnv, "ENV_TEST_KEY=abc.def.ghi  \n");
        Env.setDotEnvPathForTesting(dotEnv);

        assertThat(Env.require("ENV_TEST_KEY")).isEqualTo("abc.def.ghi");
    }
}
