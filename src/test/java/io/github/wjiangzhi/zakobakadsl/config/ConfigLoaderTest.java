// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.config;

import io.github.wjiangzhi.zakobakadsl.util.Log;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigLoaderTest {
    @TempDir
    Path home;

    @AfterEach
    void resetLogSink() {
        Log.setHostSink(null);
    }

    private Path write(String content) throws IOException {
        Path file = home.resolve("config/zakobakadsl/config.yml");
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    @Test
    void loadsEveryDocumentedKey() throws IOException {
        Path file = write("""
            enabled: false
            timezone: "Asia/Shanghai"
            directory: scripts
            tickMillis: 250
            catchUp: false
            messagePrefix: "[Auto] "
            integration.repository: local
            integration.source: worlds
            events.chainGuard.maxTriggers: 5
            events.chainGuard.windowSeconds: 30
            events.chainGuard.action: notify
            persistence.enabled: false
            persistence.file: state/custom.txt
            hotReload.enabled: false
            hotReload.intervalSeconds: 15
            server.slpFallback: 127.0.0.1:25565
            """);

        AdslConfig config = ConfigLoader.load(file, home);

        assertFalse(config.enabled());
        assertEquals(ZoneId.of("Asia/Shanghai"), config.zone());
        assertEquals(home.resolve("scripts"), config.directory());
        assertEquals(250, config.tickMillis());
        assertFalse(config.catchUp());
        assertEquals("[Auto] ", config.messagePrefix());
        assertEquals("local", config.repository());
        assertEquals("worlds", config.source());
        assertEquals(5, config.guardMaxTriggers());
        assertEquals(30, config.guardWindowSeconds());
        assertFalse(config.guardSuspend());
        assertFalse(config.persistenceEnabled());
        assertEquals(home.resolve("state/custom.txt"), config.stateFile());
        assertFalse(config.hotReload());
        assertEquals(15, config.hotReloadSeconds());
        assertEquals("127.0.0.1:25565", config.slpFallback());
    }

    @Test
    void appliesDefaultsAndClampsOutOfRangeValues() throws IOException {
        Path file = write("""
            tickMillis: 10
            events.chainGuard.maxTriggers: 999
            hotReload.intervalSeconds: 0
            """);

        AdslConfig config = ConfigLoader.load(file, home);

        assertTrue(config.enabled());
        assertEquals(100, config.tickMillis());
        assertEquals(100, config.guardMaxTriggers());
        assertEquals(1, config.hotReloadSeconds());
        assertTrue(config.catchUp());
        assertEquals("world", config.source());
        assertEquals(home.resolve("config/zakobakadsl/scripts"), config.directory());
        assertEquals(home.resolve("config/zakobakadsl/state.txt"), config.stateFile());
    }

    @Test
    void nestedSectionsDoNotOverwriteEachOther() {
        // 同一子键名出现在两个段落里，必须保留各自的完整路径
        var values = io.github.wjiangzhi.zakobakadsl.config.SimpleYaml.parse(java.util.List.of(
            "integration:",
            "  enabled: true",
            "  repository: local",
            "hotReload:",
            "  enabled: false",
            "# 缩进的注释不是键",
            "  intervalSeconds: 7"));
        org.junit.jupiter.api.Assertions.assertEquals("true", values.get("integration.enabled"));
        org.junit.jupiter.api.Assertions.assertEquals("false", values.get("hotReload.enabled"));
        org.junit.jupiter.api.Assertions.assertEquals("local", values.get("integration.repository"));
        org.junit.jupiter.api.Assertions.assertEquals("7", values.get("hotReload.intervalSeconds"));
        org.junit.jupiter.api.Assertions.assertFalse(values.containsKey("enabled"));
        org.junit.jupiter.api.Assertions.assertFalse(values.containsKey("# 缩进的注释不是键"));
    }

    @Test
    void unknownKeysAndBrokenValuesDoNotBreakLoading() throws IOException {
        Path file = write("""
            future.key: whatever
            tickMillis: not-a-number
            timezone: "Mars/Olympus"
            """);

        AdslConfig config = ConfigLoader.load(file, home);

        assertEquals(500, config.tickMillis());
        assertEquals(ZoneId.systemDefault(), config.zone());
    }

    @Test
    void theTemplateIsWrittenOnceAndParsesIntoTheDefaults() throws IOException {
        Path file = home.resolve("config/zakobakadsl/config.yml");
        ConfigTemplate.createIfMissing(file);
        assertTrue(Files.exists(file));
        String first = Files.readString(file);
        assertTrue(first.contains("tickMillis: 500"));

        // 再次调用不会覆盖用户修改
        Files.writeString(file, first.replace("tickMillis: 500", "tickMillis: 750"));
        ConfigTemplate.createIfMissing(file);
        assertTrue(Files.readString(file).contains("tickMillis: 750"));

        AdslConfig config = ConfigLoader.load(file, home);
        assertEquals(750, config.tickMillis());
        assertEquals("", config.repository());
        assertTrue(config.slpFallback().isEmpty());
    }

    @Test
    void stripsUtf8BomAndTreatsChildlessEmptyKeysAsEmptyScalars() throws IOException {
        Path file = write("\uFEFFenabled: false\n"
            + "timezone:\n"
            + "integration:\n"
            + "  repository:\n"
            + "  source: custom_world\n"
            + "server:\n"
            + "  slpFallback:\n");

        Map<String, String> raw = SimpleYaml.read(file);
        assertEquals("false", raw.get("enabled"));
        assertEquals("", raw.get("timezone"));
        assertEquals("", raw.get("integration.repository"));
        assertEquals("custom_world", raw.get("integration.source"));
        assertEquals("", raw.get("server.slpFallback"));
        assertFalse(raw.containsKey("integration"));
        assertFalse(raw.containsKey("server"));

        AdslConfig config = ConfigLoader.load(file, home);
        assertFalse(config.enabled());
        assertEquals(ZoneId.systemDefault(), config.zone());
        assertEquals("", config.repository());
        assertEquals("custom_world", config.source());
        assertEquals("", config.slpFallback());
    }

    @Test
    void warnsAndFallsBackOnInvalidBooleansIntegersTimezonesAndPaths() throws IOException {
        List<String> warnings = new ArrayList<>();
        Log.setHostSink((level, message) -> {
            if ("WARN".equals(level)) warnings.add(message);
        });

        Path file = write("enabled: maybe\n"
            + "catchUp: no\n"
            + "tickMillis: broken\n"
            + "timezone: \"UTC+25\"\n"
            + "directory: \"bad\0scripts\"\n"
            + "persistence.file: \"bad\0state.txt\"\n");

        AdslConfig config = ConfigLoader.load(file, home);

        assertTrue(config.enabled(), "broken boolean should fall back to true instead of silently returning false");
        assertFalse(config.catchUp(), "'no' should still parse as false");
        assertEquals(500, config.tickMillis());
        assertEquals(ZoneId.systemDefault(), config.zone());
        assertEquals(home.resolve("config/zakobakadsl/scripts").normalize(), config.directory());
        assertEquals(home.resolve("config/zakobakadsl/state.txt").normalize(), config.stateFile());

        assertTrue(warnings.stream().anyMatch(msg -> msg.contains("enabled")), () -> "warnings: " + warnings);
        assertTrue(warnings.stream().anyMatch(msg -> msg.contains("tickMillis")), () -> "warnings: " + warnings);
        assertTrue(warnings.stream().anyMatch(msg -> msg.contains("UTC+25")), () -> "warnings: " + warnings);
        assertTrue(warnings.stream().anyMatch(msg -> msg.contains("directory")), () -> "warnings: " + warnings);
        assertTrue(warnings.stream().anyMatch(msg -> msg.contains("persistence.file")), () -> "warnings: " + warnings);

        warnings.clear();
        Path second = write("timezone: \"Asia Shanghai\"\n");
        AdslConfig secondConfig = ConfigLoader.load(second, home);
        assertEquals(ZoneId.systemDefault(), secondConfig.zone());
        assertTrue(warnings.stream().anyMatch(msg -> msg.contains("Asia Shanghai")), () -> "warnings: " + warnings);
    }
}
