package dev.fotoply.discord;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Env {
    private static final Logger LOGGER = LoggerFactory.getLogger(Env.class);
    private static final Path DEFAULT_DOT_ENV_PATH = Path.of(".env").toAbsolutePath().normalize();
    private static volatile Path dotEnvPath = DEFAULT_DOT_ENV_PATH;
    private static volatile Map<String, String> dotEnvCache;
    private Env() {
    }

    public static String require(String key) {
        String value = lookup(key);
        // lookup() already discards blank values from every source, so null is the only "unset".
        if (value == null) {
            throw new IllegalStateException("""
                    Missing required configuration: %s
                    Checked sources in order: process environment, JVM system properties, and .env file at %s
                    Set it before startup, for example in PowerShell:
                    $env:%s="<value>"
                    Or add it to .env file at %s with the format:
                    %s=<value>
                    """.formatted(key, dotEnvPath, key, dotEnvPath, key));
        }
        return value;
    }

    public static String getOrDefault(String key, String fallback) {
        String value = lookup(key);
        return value == null ? fallback : value;
    }

    private static String lookup(String key) {
        return resolve(key, System.getenv(), System.getProperties(), loadDotEnv());
    }

    static String resolve(String key, Map<String, String> environment, Properties systemProperties, Map<String, String> dotEnvValues) {
        String env = environment.get(key);
        if (env != null && !env.isBlank()) {
            return env;
        }

        String property = systemProperties.getProperty(key);
        if (property != null && !property.isBlank()) {
            return property;
        }

        String dotEnv = dotEnvValues.get(key);
        if (dotEnv != null && !dotEnv.isBlank()) {
            return dotEnv;
        }

        return null;
    }

    private static synchronized Map<String, String> loadDotEnv() {
        if (dotEnvCache == null) {
            dotEnvCache = readDotEnv(dotEnvPath);
        }
        return dotEnvCache;
    }

    private static Map<String, String> readDotEnv(Path path) {
        if (!Files.exists(path)) {
            return Map.of();
        }

        try {
            return parseDotEnv(Files.readAllLines(path));
        } catch (Exception readError) {
            LOGGER.warn("Failed reading .env file at {}", path, readError);
            return Map.of();
        }
    }

    /**
     * One {@code KEY=value} per line; blank lines and lines starting with {@code #} are skipped. The value is
     * everything after the first {@code =}, taken literally: a backslash is a backslash, so Windows paths survive.
     * Whitespace around key and value is dropped (a trailing space after a pasted token is invisible in an
     * editor), and so is one pair of quotes around the value.
     */
    static Map<String, String> parseDotEnv(List<String> lines) {
        Map<String, String> values = new HashMap<>();
        for (String line : lines) {
            String trimmed = line.strip();
            int separator = trimmed.indexOf('=');
            if (trimmed.startsWith("#") || separator < 1) {
                continue;
            }
            values.put(trimmed.substring(0, separator).strip(), unquote(trimmed.substring(separator + 1).strip()));
        }
        return Collections.unmodifiableMap(values);
    }

    private static String unquote(String value) {
        boolean quoted = value.length() >= 2
                && (value.startsWith("\"") && value.endsWith("\"") || value.startsWith("'") && value.endsWith("'"));
        return quoted ? value.substring(1, value.length() - 1) : value;
    }

    static synchronized void setDotEnvPathForTesting(Path path) {
        dotEnvPath = path.toAbsolutePath().normalize();
        dotEnvCache = null;
    }

    static synchronized void resetDotEnvPathForTesting() {
        dotEnvPath = DEFAULT_DOT_ENV_PATH;
        dotEnvCache = null;
    }
}
