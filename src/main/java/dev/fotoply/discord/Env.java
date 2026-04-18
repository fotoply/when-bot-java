package dev.fotoply.discord;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

public final class Env {
    private Env() {
    }

    private static final Path DEFAULT_DOT_ENV_PATH = Path.of(".env").toAbsolutePath().normalize();
    private static volatile Path dotEnvPath = DEFAULT_DOT_ENV_PATH;
    private static volatile Map<String, String> dotEnvCache;

    public static String require(String key) {
        String value = lookup(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    """
                            Missing required configuration: %s
                            Checked sources in order: process environment, JVM system properties, and .env file at %s
                            Set it before startup, for example in PowerShell:
                            $env:%s="<value>"
                            Or add it to .env file at %s with the format:
                            %s=<value>
                            """.formatted(key, dotEnvPath, key, dotEnvPath, key)
            );
        }
        return value;
    }

    public static String getOrDefault(String key, String fallback) {
        String value = lookup(key);
        return (value == null || value.isBlank()) ? fallback : value;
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

    private static Map<String, String> loadDotEnv() {
        Map<String, String> local = dotEnvCache;
        if (local != null) {
            return local;
        }

        synchronized (Env.class) {
            if (dotEnvCache != null) {
                return dotEnvCache;
            }

            dotEnvCache = readDotEnv(dotEnvPath);
            return dotEnvCache;
        }
    }

    private static Map<String, String> readDotEnv(Path path) {
        if (!Files.exists(path)) {
            return Map.of();
        }

        try (var reader = Files.newBufferedReader(path)) {
            Properties properties = new Properties();
            properties.load(reader);
            Map<String, String> values = new HashMap<>();
            for (String key : properties.stringPropertyNames()) {
                values.put(key, properties.getProperty(key));
            }
            return Collections.unmodifiableMap(values);
        } catch (Exception _) {
            // Ignore malformed property files and continue with other config sources.
            return Map.of();
        }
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
