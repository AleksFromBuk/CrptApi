package com.example.crpt;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

final class Config {
    private final Properties props = new Properties();

    static Config load() {
        Config c = new Config();
        c.loadResource("crpt.properties");           // из ресурсов jar
        c.loadIfExists(Path.of("crpt-local.properties")); // локальный файл рядом с jar/проектом
        return c;
    }

    private void loadResource(String name) {
        try (InputStream is = Config.class.getClassLoader().getResourceAsStream(name)) {
            if (is != null) props.load(is);
        } catch (IOException ignored) { }
    }

    private void loadIfExists(Path path) {
        try (InputStream is = Files.exists(path) ? Files.newInputStream(path) : null) {
            if (is != null) props.load(is);
        } catch (IOException ignored) { }
    }

    /** Вернёт значение с приоритетом: -Dprop -> ENV -> properties -> defaultValue */
    String get(String propName, String envName, String defaultValue) {
        String v = System.getProperty(propName);
        if (v != null && !v.isBlank()) return v.trim();
        v = System.getenv(envName);
        if (v != null && !v.isBlank()) return v.trim();
        v = props.getProperty(propName);
        if (v != null && !v.isBlank()) return v.trim();
        return defaultValue;
    }
    String require(String propName, String envName) {
        String v = get(propName, envName, null);
        if (v == null || v.isBlank()) {
            throw new IllegalStateException("Required config is missing: property '" + propName + "' or env '" + envName + "'");
        }
        return v;
    }


    private static boolean isBlank(String s) { return s == null || s.trim().isEmpty(); }
    private static boolean isNotBlank(String s) { return !isBlank(s); }
}
