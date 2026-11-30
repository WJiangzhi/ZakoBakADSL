// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.config;

import io.github.wjiangzhi.zakobakadsl.util.Log;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 极简平面 YAML 读取器。
 *
 * <p>只支持 {@code key: value}、按缩进表达的一层或多层段落，以及 {@code #} 注释：
 * 段落展开成 {@code parent.child} 的平面键，不引入完整 YAML 解析器。值可以用单引号或双引号包裹，
 * 未加引号时保留原始文本（因此 {@code messagePrefix: "&7[自动]"} 里的字符不会被吃掉）。
 */
public final class SimpleYaml {
    private SimpleYaml() {}

    private record Entry(int indent, String key, String rawValue) {}

    public static Map<String, String> read(Path file) throws IOException {
        return parse(Files.readAllLines(file, StandardCharsets.UTF_8));
    }

    public static Map<String, String> parse(List<String> lines) {
        Map<String, String> values = new LinkedHashMap<>();
        if (lines == null || lines.isEmpty()) return values;

        List<Entry> entries = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String raw = lines.get(i);
            if (raw == null) continue;
            if (i == 0 && !raw.isEmpty() && raw.charAt(0) == '\uFEFF') {
                raw = raw.substring(1);
            }
            String trimmed = strip(raw);
            String content = trimmed.stripLeading();
            // 缩进的注释同样是注释，不能当成键
            if (content.isEmpty() || content.startsWith("#")) continue;
            int indent = trimmed.length() - content.length();
            int colon = content.indexOf(':');
            if (colon <= 0) continue;
            String key = content.substring(0, colon).trim();
            String value = content.substring(colon + 1).trim();
            if (key.isEmpty()) continue;
            entries.add(new Entry(indent, key, value));
        }

        // 段标题栈：嵌套键展开成 a.b.c，避免 integration.enabled 与 hotReload.enabled 互相覆盖
        List<String> path = new ArrayList<>();
        List<Integer> indents = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            while (!indents.isEmpty() && entry.indent() <= indents.get(indents.size() - 1)) {
                indents.remove(indents.size() - 1);
                path.remove(path.size() - 1);
            }
            if (entry.rawValue().isEmpty()) {
                boolean hasChildren = i + 1 < entries.size() && entries.get(i + 1).indent() > entry.indent();
                if (hasChildren) {
                    path.add(entry.key());
                    indents.add(entry.indent());
                    continue;
                }
                String fullKey = path.isEmpty() ? entry.key() : String.join(".", path) + "." + entry.key();
                values.put(fullKey, "");
                continue;
            }
            String fullKey = path.isEmpty() ? entry.key() : String.join(".", path) + "." + entry.key();
            values.put(fullKey, unquote(entry.rawValue()));
        }
        return values;
    }

    /** 去掉行尾空白；不处理行内注释，避免吞掉消息模板里的 # 字符。 */
    private static String strip(String line) {
        int end = line.length();
        while (end > 0 && Character.isWhitespace(line.charAt(end - 1))) end--;
        return line.substring(0, end);
    }

    private static String unquote(String value) {
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return value.substring(1, value.length() - 1);
            }
        }
        return value;
    }

    public static boolean bool(Map<String, String> values, String key, boolean fallback) {
        String value = values.get(key);
        if (value == null || value.isBlank()) return fallback;
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "true", "yes", "on", "1" -> true;
            case "false", "no", "off", "0" -> false;
            default -> {
                Log.warn("Invalid boolean for " + key + " ('" + value + "'); using default " + fallback);
                yield fallback;
            }
        };
    }

    public static int integer(Map<String, String> values, String key, int fallback) {
        String value = values.get(key);
        if (value == null || value.isBlank()) return fallback;
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException notANumber) {
            Log.warn("Invalid integer for " + key + " ('" + value + "'); using default " + fallback);
            return fallback;
        }
    }

    public static String string(Map<String, String> values, String key, String fallback) {
        String value = values.get(key);
        return value == null ? fallback : value;
    }
}
