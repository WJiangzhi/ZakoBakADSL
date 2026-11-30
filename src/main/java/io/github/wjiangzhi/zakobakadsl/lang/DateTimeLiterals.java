// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.lang;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalTime;

/**
 * 日期与时间字面量及分量的共享解析与校验工具。
 *
 * <p>供 {@link Parser}、{@link io.github.wjiangzhi.zakobakadsl.lang.check.Checker}
 * 与 {@link io.github.wjiangzhi.zakobakadsl.lang.eval.Evaluator} 共用，保证编译期与运行期语义一致。
 */
public final class DateTimeLiterals {
    /** 固定闰年，用于校验年份为通配符的 {@code when("any/month/day")} 日期模式。 */
    private static final int LEAP_YEAR = 2024;
    public static final int MAX_YEAR = 999_999_999;

    private DateTimeLiterals() {}

    /** 判断字符是否为半角 ASCII 数字 {@code '0'..'9'}。 */
    public static boolean isAsciiDigit(char c) {
        return c >= '0' && c <= '9';
    }

    /** 判断字符串是否由指定长度范围内的半角 ASCII 数字组成。 */
    public static boolean isAsciiDigits(String text, int minLen, int maxLen) {
        if (text == null || text.length() < minLen || text.length() > maxLen) return false;
        for (int i = 0; i < text.length(); i++) {
            if (!isAsciiDigit(text.charAt(i))) return false;
        }
        return true;
    }

    /** 解析无符号半角十进制整数，限制位数范围。 */
    public static int parseUnsignedAsciiInt(String text, int minLen, int maxLen) {
        if (!isAsciiDigits(text, minLen, maxLen)) {
            throw new IllegalArgumentException("Expected ASCII digits: " + text);
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException overflow) {
            throw new IllegalArgumentException("Component out of range: " + text, overflow);
        }
    }

    /**
     * 解析日期字符串（{@code YYYY/MM/DD} 或 {@code YYYY-MM-DD}，允许单数字月/日）。
     * 不允许在同一字符串中混用 {@code /} 与 {@code -}。
     */
    public static LocalDate parseDate(String text) {
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("Date string is empty");
        }
        boolean hasSlash = text.indexOf('/') >= 0;
        boolean hasDash = text.indexOf('-') >= 0;
        if (hasSlash == hasDash) {
            throw new IllegalArgumentException("Invalid date literal: \"" + text + "\" (expected YYYY/MM/DD or YYYY-MM-DD)");
        }
        String[] parts = text.split(hasSlash ? "/" : "-", -1);
        if (parts.length != 3) {
            throw new IllegalArgumentException("Invalid date literal: \"" + text + "\" (expected YYYY/MM/DD or YYYY-MM-DD)");
        }
        int year = parseUnsignedAsciiInt(parts[0], 1, 9);
        int month = parseUnsignedAsciiInt(parts[1], 1, 2);
        int day = parseUnsignedAsciiInt(parts[2], 1, 2);
        return ofDate(year, month, day);
    }

    /** 校验并构造 {@link LocalDate}（年份范围 {@code 1..999_999_999}）。 */
    public static LocalDate ofDate(int year, int month, int day) {
        if (year < 1 || year > MAX_YEAR) {
            throw new IllegalArgumentException("Invalid date: " + year + "-" + month + "-" + day);
        }
        try {
            return LocalDate.of(year, month, day);
        } catch (DateTimeException invalid) {
            throw new IllegalArgumentException("Invalid date: " + year + "-" + month + "-" + day, invalid);
        }
    }

    /**
     * 校验 {@code when(...)} 中的日期分量（{@code null} 表示 {@code *} 或 {@code any} 通配符）。
     * 年份具体时按真实日历年校验，年份通配但月日具体时按闰年校验。
     */
    public static void validateWhenDate(Integer year, Integer month, Integer day) {
        if (year != null && (year < 1 || year > MAX_YEAR)) {
            throw new IllegalArgumentException("when year out of range: " + year);
        }
        if (month != null && (month < 1 || month > 12)) {
            throw new IllegalArgumentException("when month out of range: " + month);
        }
        if (day != null && (day < 1 || day > 31)) {
            throw new IllegalArgumentException("when day out of range: " + day);
        }
        if (month != null && day != null) {
            int checkYear = year != null ? year : LEAP_YEAR;
            ofDate(checkYear, month, day);
        }
    }

    /** 解析时间字符串（{@code HH:mm:ss}，允许单数字分量如 {@code 0:0:0}）。 */
    public static LocalTime parseTime(String text) {
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("Time string is empty");
        }
        String[] parts = text.split(":", -1);
        if (parts.length != 3) {
            throw new IllegalArgumentException("Invalid time literal: \"" + text + "\" (expected HH:mm:ss)");
        }
        int hour = parseUnsignedAsciiInt(parts[0], 1, 2);
        int minute = parseUnsignedAsciiInt(parts[1], 1, 2);
        int second = parseUnsignedAsciiInt(parts[2], 1, 2);
        return ofTime(hour, minute, second);
    }

    /** 校验并构造 {@link LocalTime}（{@code 0..23}, {@code 0..59}, {@code 0..59}）。 */
    public static LocalTime ofTime(int hour, int minute, int second) {
        if (hour < 0 || hour > 23 || minute < 0 || minute > 59 || second < 0 || second > 59) {
            throw new IllegalArgumentException("Invalid time: " + hour + ":" + minute + ":" + second);
        }
        return LocalTime.of(hour, minute, second);
    }
}
