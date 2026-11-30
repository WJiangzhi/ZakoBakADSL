// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.cron;

import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Spring 6 字段 Cron 的解析器。
 *
 * <p>字段顺序：秒 分 时 日 月 周。每个字段接受：{@code *}、数值、范围 {@code a-b}、
 * 列表 {@code a,b,c}、步长 {@code *}{@code /n} 与 {@code a-b}{@code /n}，
 * 月份支持 {@code JAN}..{@code DEC}，星期支持 {@code SUN}..{@code SAT}（0 与 7 均表示周日）。
 */
public final class CronParser {
    private static final Map<String, Integer> MONTH_NAMES = new LinkedHashMap<>();
    private static final Map<String, Integer> DAY_NAMES = new LinkedHashMap<>();

    static {
        String[] months = {"JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC"};
        for (int i = 0; i < months.length; i++) MONTH_NAMES.put(months[i], i + 1);
        String[] days = {"SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT"};
        for (int i = 0; i < days.length; i++) DAY_NAMES.put(days[i], i);
    }

    private CronParser() {}

    /**
     * 解析一个表达式。
     *
     * @throws IllegalArgumentException 表达式不符合 Spring 6 字段方言
     */
    public static CronExpression parse(String expression) {
        String text = expression == null ? "" : expression.trim();
        if (text.isEmpty()) throw new IllegalArgumentException("expression is empty");
        String[] fields = text.split("\\s+");
        if (fields.length != 6) {
            if (fields.length == 5) {
                throw new IllegalArgumentException(
                    "expected 6 fields (second minute hour day-of-month month day-of-week) but found 5; "
                        + "Unix 5-field expressions are not supported");
            }
            if (fields.length == 7) {
                throw new IllegalArgumentException(
                    "expected 6 fields but found 7; the trailing year field is Quartz-specific");
            }
            throw new IllegalArgumentException("expected 6 fields but found " + fields.length);
        }
        CronField seconds = parseField(fields[0], "second", 0, 59, Map.of(), false);
        CronField minutes = parseField(fields[1], "minute", 0, 59, Map.of(), false);
        CronField hours = parseField(fields[2], "hour", 0, 23, Map.of(), false);
        CronField daysOfMonth = parseField(fields[3], "day-of-month", 1, 31, Map.of(), false);
        CronField months = parseField(fields[4], "month", 1, 12, MONTH_NAMES, false);
        CronField daysOfWeek = parseField(fields[5], "day-of-week", 0, 7, DAY_NAMES, true);
        return new CronExpression(seconds, minutes, hours, daysOfMonth, months, daysOfWeek, text);
    }

    private static CronField parseField(String raw, String label, int min, int max,
                                        Map<String, Integer> names, boolean dayOfWeek) {
        String text = raw.trim();
        if (text.isEmpty()) throw new IllegalArgumentException(label + " field is empty");
        rejectSpecialSyntax(text, label);
        int canonicalMax = dayOfWeek ? 6 : max;
        BitSet bits = new BitSet(max - min + 1);
        for (String element : text.split(",", -1)) {
            String part = element.trim();
            if (part.isEmpty()) throw new IllegalArgumentException(label + " field contains an empty list element");
            int step = 1;
            String base = part;
            int slash = part.indexOf('/');
            if (slash >= 0) {
                base = part.substring(0, slash).trim();
                String stepText = part.substring(slash + 1).trim();
                step = parseNumber(stepText, label);
                if (step < 1) throw new IllegalArgumentException(label + " step must be at least 1, found " + step);
                if (step > canonicalMax - min + 1) {
                    throw new IllegalArgumentException(label + " step " + step + " exceeds the field range");
                }
            }
            if (base.equals("*")) {
                addRange(bits, min, canonicalMax, step, min);
            } else if (base.contains("-")) {
                String[] bounds = base.split("-", -1);
                if (bounds.length != 2) {
                    throw new IllegalArgumentException(label + " range '" + part + "' must have exactly two bounds");
                }
                int from = value(bounds[0], label, min, max, names);
                int to = value(bounds[1], label, min, max, names);
                if (from > to) {
                    throw new IllegalArgumentException(label + " range '" + part + "' ends before it starts");
                }
                addRange(bits, from, to, step, min);
            } else {
                int single = value(base, label, min, max, names);
                if (slash >= 0) {
                    if (dayOfWeek && single == 7) single = 0;
                    addRange(bits, single, canonicalMax, step, min);
                } else {
                    bits.set(single - min);
                }
            }
        }
        if (dayOfWeek && max == 7 && bits.get(7)) {
            bits.clear(7);
            bits.set(0);
        }
        if (bits.isEmpty()) throw new IllegalArgumentException(label + " field matches no value");
        return new CronField(bits, min, canonicalMax, text.equals("*"), text);
    }

    /** 明确拒绝 Quartz 专属语法，而不是把它当成普通字符猜一个结果。 */
    private static void rejectSpecialSyntax(String text, String label) {
        if (text.indexOf('?') >= 0) {
            throw new IllegalArgumentException("'?' is Quartz-specific and not part of the Spring dialect");
        }
        if (text.indexOf('#') >= 0) {
            throw new IllegalArgumentException("'#' is Quartz-specific and not part of the Spring dialect");
        }
        String upper = text.toUpperCase(Locale.ROOT);
        for (String element : upper.split(",", -1)) {
            String base = element.contains("/") ? element.substring(0, element.indexOf('/')) : element;
            if (base.equals("L") || base.equals("W") || base.matches("L-?\\d*") || base.matches("\\d+L")
                || base.matches("\\d+W")) {
                throw new IllegalArgumentException(
                    "'" + base + "' is Quartz-specific and not part of the Spring dialect for the " + label + " field");
            }
        }
    }

    private static void addRange(BitSet bits, int from, int to, int step, int origin) {
        for (int value = from; value <= to; value += step) bits.set(value - origin);
    }

    private static int value(String token, String label, int min, int max, Map<String, Integer> names) {
        String trimmed = token.trim();
        Integer named = names.get(trimmed.toUpperCase(Locale.ROOT));
        int value = named != null ? named : parseNumber(trimmed, label);
        if (value < min || value > max) {
            throw new IllegalArgumentException(
                label + " value " + value + " is outside the allowed range " + min + "-" + max);
        }
        return value;
    }

    private static int parseNumber(String text, String label) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException notANumber) {
            throw new IllegalArgumentException(
                label + " field expects a number or a known name, found '" + text + "'");
        }
    }
}
