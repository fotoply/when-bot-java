package dev.fotoply.discord;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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
    void envRead_getOrDefault_whenDotEnvFileProvided_readsItsKeyValueLines(@TempDir Path tempDir) throws Exception {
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
    void dotEnv_whenValueIsAWindowsPath_keepsItsBackslashes(@TempDir Path tempDir) throws Exception {
        Path dotEnv = tempDir.resolve(".env");
        Files.writeString(dotEnv, "ENV_TEST_KEY=C:\\bots\\when\\data\\when.db\n");
        Env.setDotEnvPathForTesting(dotEnv);

        assertThat(Env.getOrDefault("ENV_TEST_KEY", "unset")).isEqualTo("C:\\bots\\when\\data\\when.db");
    }

    @Test
    void dotEnv_commentsBlankLinesAndLinesWithoutAKey_areSkipped() {
        Map<String, String> values = Env.parseDotEnv(List.of(
                "# a comment",
                "   # an indented comment",
                "",
                "   ",
                "not a setting",
                "=value without a key",
                "#GUILD_ID=<your-server-id>",
                "KEPT=yes"));

        assertThat(values).containsExactly(Map.entry("KEPT", "yes"));
    }

    @Test
    void dotEnv_whitespaceAroundKeyAndValue_isDropped_andTheValueStartsAfterTheFirstEqualsSign() {
        Map<String, String> values = Env.parseDotEnv(List.of(
                "  SPACED  =  a value with spaces inside  ",
                "URL=https://example.org/?a=b&c=d",
                "EMPTY="));

        assertThat(values).containsOnly(
                Map.entry("SPACED", "a value with spaces inside"),
                Map.entry("URL", "https://example.org/?a=b&c=d"),
                Map.entry("EMPTY", ""));
    }

    @Test
    void dotEnv_onePairOfQuotesAroundAValue_isRemoved_andAnythingElseIsKeptAsWritten() {
        Map<String, String> values = Env.parseDotEnv(List.of(
                "DOUBLE=\"C:\\Program Files\\when\\when.db\"",
                "SINGLE='  padded  '",
                "NESTED=\"'both'\"",
                "LONE_DOUBLE=\"",
                "LONE_SINGLE='",
                "OPEN_ONLY=\"abc",
                "CLOSE_ONLY=abc'",
                "MIXED=\"abc'",
                "MIXED_BACK='abc\"",
                "INSIDE=it's \"fine\" here"));

        assertThat(values).containsOnly(
                Map.entry("DOUBLE", "C:\\Program Files\\when\\when.db"),
                Map.entry("SINGLE", "  padded  "),
                Map.entry("NESTED", "'both'"),
                Map.entry("LONE_DOUBLE", "\""),
                Map.entry("LONE_SINGLE", "'"),
                Map.entry("OPEN_ONLY", "\"abc"),
                Map.entry("CLOSE_ONLY", "abc'"),
                Map.entry("MIXED", "\"abc'"),
                Map.entry("MIXED_BACK", "'abc\""),
                Map.entry("INSIDE", "it's \"fine\" here"));
    }

    @Test
    void dotEnv_whenAKeyIsGivenTwice_theLastOneWins() {
        assertThat(Env.parseDotEnv(List.of("KEY=first", "KEY=second"))).containsExactly(Map.entry("KEY", "second"));
    }

    /** A trailing space after a pasted token is invisible in an editor and breaks the login. */
    @Test
    void dotEnv_whenValueHasTrailingWhitespace_ignoresIt(@TempDir Path tempDir) throws Exception {
        Path dotEnv = tempDir.resolve(".env");
        Files.writeString(dotEnv, "ENV_TEST_KEY=abc.def.ghi  \n");
        Env.setDotEnvPathForTesting(dotEnv);

        assertThat(Env.require("ENV_TEST_KEY")).isEqualTo("abc.def.ghi");
    }
}
