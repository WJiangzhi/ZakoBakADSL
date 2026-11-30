// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.persist;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StateStoreTest {
    @TempDir
    Path home;

    @Test
    void roundTripsValuesWithSpecialCharacters() {
        Path file = home.resolve("state.txt");
        StateStore store = StateStore.open(file, true);
        store.put("cond|a.bsza|0|0", "2026-11-28");
        store.put("odd\tkey", "line1\nline2\\tail");
        store.flush();

        StateStore reopened = StateStore.open(file, true);
        assertEquals(Optional.of("2026-11-28"), reopened.get("cond|a.bsza|0|0"));
        assertEquals(Optional.of("line1\nline2\\tail"), reopened.get("odd\tkey"));
    }

    @Test
    void writesADeterministicHeaderAndSortedKeys() throws IOException {
        Path file = home.resolve("state.txt");
        StateStore store = StateStore.open(file, true);
        store.put("b", "2");
        store.put("a", "1");
        store.flush();

        var lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        assertEquals("# ZakoBakADSL trigger state v1", lines.get(0));
        assertEquals("a\t1", lines.get(1));
        assertEquals("b\t2", lines.get(2));
    }

    @Test
    void prunesKeysThatDoNotBelongToAnyBlock() {
        StateStore store = StateStore.open(home.resolve("state.txt"), true);
        store.put("cond|alive.bsza|0|0", "day-1");
        store.put("cond|removed.bsza|0|0", "day-1");
        store.put("int|alive.bsza|0", "12345");

        store.prune(key -> !key.startsWith("cond|") || key.startsWith("cond|alive"));

        assertTrue(store.get("cond|alive.bsza|0|0").isPresent());
        assertFalse(store.get("cond|removed.bsza|0|0").isPresent());
        assertTrue(store.get("int|alive.bsza|0").isPresent());
    }

    @Test
    void disabledStoreNeverTouchesTheDisk() {
        Path file = home.resolve("state.txt");
        StateStore store = StateStore.open(file, false);
        store.put("cond|x|0|0", "value");
        store.flush();
        assertFalse(Files.exists(file));
        assertTrue(store.get("cond|x|0|0").isEmpty());
    }

    @Test
    void flushIsIdempotentAndToleratesMissingParent() {
        Path file = home.resolve("nested").resolve("deeper").resolve("state.txt");
        StateStore store = StateStore.open(file, true);
        store.put("k", "v");
        store.flush();
        store.flush();
        assertTrue(Files.exists(file));
    }

    @Test
    void flushRespectsTheMinimumInterval() {
        Path file = home.resolve("state.txt");
        StateStore store = StateStore.open(file, true);
        store.put("k", "v");
        long now = 1_000_000L;
        store.flushIfDirty(now, 5_000);
        assertTrue(Files.exists(file));

        store.put("k2", "v2");
        store.flushIfDirty(now + 1_000, 5_000);
        assertTrue(store.get("k2").isPresent());
        // 第二次写入被节流，磁盘仍是第一次的内容，内存中仍然可见
        assertTrue(StateStore.open(file, true).get("k2").isEmpty());

        store.flushIfDirty(now + 5_000, 5_000);
        assertEquals(Optional.of("v2"), StateStore.open(file, true).get("k2"));
    }

    @Test
    void flushIfDirtyUsesCallerTimeBaseAndHandlesBackwardClockJumps() {
        Path file = home.resolve("state.txt");
        StateStore store = StateStore.open(file, true);
        store.put("initial", "1");
        // 手动 flush 不得用真实系统时间污染节流基准
        store.flush();

        long virtualNow = 100_000L;
        store.put("beforeJump", "2");
        store.flushIfDirty(virtualNow, 5_000);
        assertEquals(Optional.of("2"), StateStore.open(file, true).get("beforeJump"));

        // 时钟回拨后允许立刻落盘，并以回拨后的时间继续节流
        long jumpedBack = 20_000L;
        store.put("afterJump", "3");
        store.flushIfDirty(jumpedBack, 5_000);
        assertEquals(Optional.of("3"), StateStore.open(file, true).get("afterJump"));

        store.put("throttledAfterJump", "4");
        store.flushIfDirty(jumpedBack + 1_000, 5_000);
        assertTrue(StateStore.open(file, true).get("throttledAfterJump").isEmpty());
    }

    @Test
    void backsUpUnreadableStateFileBeforeOverwritingAndRefusesWhenBackupFails() throws IOException {
        Path file = home.resolve("state.txt");
        byte[] corruptBytes = new byte[]{(byte) 0xFF, (byte) 0xFE, 0x00, 0x41};
        Files.write(file, corruptBytes);

        // 先构造一个无法被替换的 .bak 非空目录，验证备份失败时绝不覆盖原文件
        Path bak = home.resolve("state.txt.bak");
        Files.createDirectories(bak);
        Files.writeString(bak.resolve("keep"), "lock", StandardCharsets.UTF_8);

        StateStore store = StateStore.open(file, true);
        store.put("fresh", "1");
        store.flush();
        assertTrue(java.util.Arrays.equals(corruptBytes, Files.readAllBytes(file)),
            "original file must not be overwritten if backup fails");

        // 移除阻碍后，再次落盘会先把损坏文件备份到 .bak 再写入新状态
        Files.delete(bak.resolve("keep"));
        Files.delete(bak);
        store.flush();

        assertTrue(Files.exists(bak));
        assertTrue(java.util.Arrays.equals(corruptBytes, Files.readAllBytes(bak)));
        assertEquals(Optional.of("1"), StateStore.open(file, true).get("fresh"));
    }

    @Test
    void cleansUpTemporaryFileWhenMoveFails() throws IOException {
        Path file = home.resolve("state.txt");
        StateStore store = StateStore.open(file, true);
        // 把目标路径变成非空目录，使临时文件写入成功但原子替换失败
        Files.createDirectories(file);
        Files.writeString(file.resolve("blocker"), "x", StandardCharsets.UTF_8);

        store.put("k", "v");
        store.flush();

        assertFalse(Files.exists(home.resolve("state.txt.tmp")),
            "temporary state file must be deleted when move fails");
    }
}
