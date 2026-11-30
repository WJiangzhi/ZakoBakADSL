// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.persist;

import io.github.wjiangzhi.zakobakadsl.util.Log;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * 触发记录与间隔进度的持久化。
 *
 * <p>格式是 {@code key<TAB>value} 的纯文本，键值都做转义，按字典序写入，
 * 便于人工比对与版本控制。写入使用临时文件加原子替换，避免进程崩溃留下半个文件。
 *
 * <p>持久化失败不会影响调度：只在首次失败时告警，之后继续在内存里工作。
 */
public final class StateStore implements AutoCloseable {
    private static final String HEADER = "# ZakoBakADSL trigger state v1";

    private final Path file;
    private final boolean enabled;
    private final Map<String, String> values = new LinkedHashMap<>();
    private boolean dirty;
    private boolean hasFlushed;
    private long lastFlushMillis;
    private boolean loadFailed;
    private boolean failureLogged;

    private StateStore(Path file, boolean enabled) {
        this.file = file;
        this.enabled = enabled;
    }

    /** 打开（或创建）状态文件。 */
    public static StateStore open(Path file, boolean enabled) {
        StateStore store = new StateStore(file, enabled);
        if (enabled) store.load();
        return store;
    }

    private void load() {
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            for (String line : lines) {
                if (line.isBlank() || line.startsWith("#")) continue;
                int tab = line.indexOf('\t');
                if (tab <= 0) continue;
                values.put(unescape(line.substring(0, tab)), unescape(line.substring(tab + 1)));
            }
            Log.debug(() -> "Loaded " + values.size() + " automation state entries");
        } catch (NoSuchFileException missing) {
            // 首次启动时状态文件尚不存在，属于正常情况。
        } catch (IOException unreadable) {
            loadFailed = true;
            Log.warn("Unable to read automation state from {0}: {1}", file, unreadable.getClass().getSimpleName());
        }
    }

    public synchronized Optional<String> get(String key) {
        return Optional.ofNullable(values.get(key));
    }

    public synchronized void put(String key, String value) {
        if (!enabled) return;
        if (value.equals(values.put(key, value))) return;
        dirty = true;
    }

    public synchronized void remove(String key) {
        if (!enabled) return;
        if (values.remove(key) != null) dirty = true;
    }

    /** 删除不再适用的记录（脚本被删除或结构变化）。 */
    public synchronized void prune(Predicate<String> keep) {
        if (!enabled) return;
        List<String> stale = new ArrayList<>();
        for (String key : values.keySet()) {
            if (!keep.test(key)) stale.add(key);
        }
        if (stale.isEmpty()) return;
        stale.forEach(values::remove);
        dirty = true;
    }

    /** 每 {@code intervalMillis} 最多落盘一次，避免频繁写盘；全部基于调用方提供的同一时间基准。 */
    public synchronized void flushIfDirty(long nowMillis, long intervalMillis) {
        if (!enabled || !dirty) return;
        if (hasFlushed) {
            if (nowMillis < lastFlushMillis) {
                // 时钟回拨：同步回退基准时间并允许当前脏数据落盘。
                lastFlushMillis = nowMillis;
            } else if (nowMillis - lastFlushMillis < intervalMillis) {
                return;
            }
        }
        if (doFlush()) {
            hasFlushed = true;
            lastFlushMillis = nowMillis;
        }
    }

    public synchronized void flush() {
        doFlush();
    }

    private boolean doFlush() {
        if (!enabled || !dirty) return false;
        Path target = file.toAbsolutePath();
        Path parent = target.getParent();
        Path temp = target.resolveSibling(target.getFileName() + ".tmp");
        try {
            if (parent != null) Files.createDirectories(parent);
            if (loadFailed && Files.exists(target)) {
                Path backup = target.resolveSibling(target.getFileName() + ".bak");
                Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING);
                Log.warn("Backed up unreadable automation state {0} to {1}", file, backup);
            }
            StringBuilder out = new StringBuilder(HEADER).append('\n');
            for (Map.Entry<String, String> entry : new TreeMap<>(values).entrySet()) {
                out.append(escape(entry.getKey())).append('\t').append(escape(entry.getValue())).append('\n');
            }
            Files.writeString(temp, out.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            loadFailed = false;
            dirty = false;
            failureLogged = false;
            return true;
        } catch (IOException failure) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // 临时文件清理失败不影响主流程
            }
            if (!failureLogged) {
                failureLogged = true;
                Log.warn("Unable to persist automation state to {0}: {1}", file, failure.getMessage());
            }
            return false;
        }
    }

    public synchronized Map<String, String> snapshot() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    @Override
    public void close() {
        flush();
    }

    private static String escape(String text) {
        StringBuilder out = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '\t' -> out.append("\\t");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    private static String unescape(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != '\\' || i + 1 >= text.length()) {
                out.append(c);
                continue;
            }
            char next = text.charAt(++i);
            switch (next) {
                case '\\' -> out.append('\\');
                case 't' -> out.append('\t');
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                default -> out.append(next);
            }
        }
        return out.toString();
    }
}
