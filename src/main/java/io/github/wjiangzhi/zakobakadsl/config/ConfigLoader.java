// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.config;

import io.github.wjiangzhi.zakobakadsl.util.Log;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** 读取 {@code config/zakobakadsl/config.yml}，做范围收敛并对可疑取值给出提示。 */
public final class ConfigLoader {
    private static final Set<String> KNOWN_KEYS = Set.of(
        "enabled", "timezone", "directory", "tickMillis", "catchUp", "messagePrefix",
        "integration.repository", "integration.source",
        "events.chainGuard.maxTriggers", "events.chainGuard.windowSeconds", "events.chainGuard.action",
        "persistence.enabled", "persistence.file",
        "hotReload.enabled", "hotReload.intervalSeconds",
        "server.slpFallback");

    private ConfigLoader() {}

    public static AdslConfig load(Path configFile, Path home) throws IOException {
        Map<String, String> values = SimpleYaml.read(configFile);
        Set<String> unknown = new LinkedHashSet<>(values.keySet());
        unknown.removeAll(KNOWN_KEYS);
        if (!unknown.isEmpty()) {
            Log.warn("Ignoring unknown configuration keys: " + String.join(", ", unknown));
        }

        ZoneId zone = resolveZone(SimpleYaml.string(values, "timezone", ""));

        Path defaultDirectory = home.resolve("config").resolve("zakobakadsl").resolve("scripts").normalize();
        String directory = SimpleYaml.string(values, "directory", "config/zakobakadsl/scripts").trim();
        Path scriptDirectory = directory.isEmpty()
            ? defaultDirectory
            : resolve(home, directory, defaultDirectory, "directory");

        Path defaultStateFile = home.resolve("config").resolve("zakobakadsl").resolve("state.txt").normalize();
        String statePath = SimpleYaml.string(values, "persistence.file", "").trim();
        Path stateFile = statePath.isEmpty()
            ? defaultStateFile
            : resolve(home, statePath, defaultStateFile, "persistence.file");

        int tickMillis = clamp(SimpleYaml.integer(values, "tickMillis", 500), 100, 5_000, "tickMillis");
        int maxTriggers = clamp(SimpleYaml.integer(values, "events.chainGuard.maxTriggers", 8), 1, 100,
            "events.chainGuard.maxTriggers");
        int windowSeconds = clamp(SimpleYaml.integer(values, "events.chainGuard.windowSeconds", 60), 1, 86_400,
            "events.chainGuard.windowSeconds");
        String guardAction = SimpleYaml.string(values, "events.chainGuard.action", "suspend").trim().toLowerCase();
        if (!guardAction.equals("suspend") && !guardAction.equals("notify")) {
            Log.warn("events.chainGuard.action must be 'suspend' or 'notify'; falling back to 'suspend'");
            guardAction = "suspend";
        }
        int reloadSeconds = clamp(SimpleYaml.integer(values, "hotReload.intervalSeconds", 5), 1, 3_600,
            "hotReload.intervalSeconds");

        String source = SimpleYaml.string(values, "integration.source", "world").trim();
        if (source.isEmpty()) source = "world";

        return new AdslConfig(
            SimpleYaml.bool(values, "enabled", true),
            zone,
            home,
            configFile,
            scriptDirectory,
            stateFile,
            tickMillis,
            SimpleYaml.bool(values, "catchUp", true),
            SimpleYaml.string(values, "messagePrefix", ""),
            SimpleYaml.string(values, "integration.repository", "").trim(),
            source,
            maxTriggers,
            windowSeconds,
            guardAction.equals("suspend"),
            SimpleYaml.bool(values, "persistence.enabled", true),
            SimpleYaml.bool(values, "hotReload.enabled", true),
            reloadSeconds,
            SimpleYaml.string(values, "server.slpFallback", "").trim());
    }

    private static ZoneId resolveZone(String configured) {
        if (configured == null || configured.isBlank()) return ZoneId.systemDefault();
        try {
            return ZoneId.of(configured.trim());
        } catch (DateTimeException invalid) {
            Log.warn("Invalid timezone '" + configured + "'; falling back to the system default "
                + ZoneId.systemDefault());
            return ZoneId.systemDefault();
        }
    }

    private static Path resolve(Path home, String path, Path fallback, String key) {
        try {
            Path candidate = Path.of(path);
            return candidate.isAbsolute() ? candidate.normalize() : home.resolve(candidate).normalize();
        } catch (InvalidPathException invalid) {
            Log.warn("Invalid path for " + key + " ('" + path + "'); falling back to " + fallback);
            return fallback;
        }
    }

    private static int clamp(int value, int min, int max, String key) {
        if (value < min) {
            Log.warn(key + "=" + value + " is below the minimum; using " + min);
            return min;
        }
        if (value > max) {
            Log.warn(key + "=" + value + " exceeds the maximum; using " + max);
            return max;
        }
        return value;
    }
}
