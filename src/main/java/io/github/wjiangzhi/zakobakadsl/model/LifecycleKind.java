// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.model;

import java.time.DayOfWeek;
import java.time.ZonedDateTime;
import java.time.temporal.WeekFields;
import java.util.Locale;

/**
 * 生命周期常量。
 *
 * <p>所有周期都以自然时间边界计算，与服务器启动时刻无关，且不受 JVM 默认 Locale 影响：
 * ISO 周固定使用 {@link WeekFields#ISO}，非 ISO 周固定以周日为起点。
 */
public enum LifecycleKind {
    SEC("sec"),
    MIN("min"),
    HOUR("hour"),
    DAY("day"),
    WEEK_UNISO("week_uniso"),
    WEEK("week"),
    MONTH("month"),
    YEAR("year"),
    CENTURY("century");

    /** 世纪按公历定义：1-100 年为 1 世纪，2001-2100 年为 21 世纪。 */
    private static final int YEARS_PER_CENTURY = 100;

    private final String literal;

    LifecycleKind(String literal) {
        this.literal = literal;
    }

    public String literal() {
        return literal;
    }

    /** 解析脚本文本；未知常量返回 {@code null}。 */
    public static LifecycleKind parse(String text) {
        for (LifecycleKind kind : values()) {
            if (kind.literal.equals(text)) return kind;
        }
        return null;
    }

    /** 当前时刻所属周期的标识，用于记录“本周期是否已经触发”。 */
    public String periodKey(ZonedDateTime moment) {
        return switch (this) {
            case SEC -> String.format(Locale.ROOT, "%04d-%02d-%02dT%02d:%02d:%02d%s",
                moment.getYear(), moment.getMonthValue(), moment.getDayOfMonth(),
                moment.getHour(), moment.getMinute(), moment.getSecond(), moment.getOffset().getId());
            case MIN -> String.format(Locale.ROOT, "%04d-%02d-%02dT%02d:%02d%s",
                moment.getYear(), moment.getMonthValue(), moment.getDayOfMonth(),
                moment.getHour(), moment.getMinute(), moment.getOffset().getId());
            case HOUR -> String.format(Locale.ROOT, "%04d-%02d-%02dT%02d%s",
                moment.getYear(), moment.getMonthValue(), moment.getDayOfMonth(),
                moment.getHour(), moment.getOffset().getId());
            case DAY -> String.format(Locale.ROOT, "%04d-%02d-%02d",
                moment.getYear(), moment.getMonthValue(), moment.getDayOfMonth());
            case WEEK -> {
                WeekFields iso = WeekFields.ISO;
                int weekYear = moment.get(iso.weekBasedYear());
                int week = moment.get(iso.weekOfWeekBasedYear());
                yield String.format(Locale.ROOT, "%04d-W%02d", weekYear, week);
            }
            case WEEK_UNISO -> {
                // 以周日为起点：把日期回退到本周的周日。
                ZonedDateTime sunday = moment;
                while (sunday.getDayOfWeek() != DayOfWeek.SUNDAY) sunday = sunday.minusDays(1);
                yield "S" + String.format(Locale.ROOT, "%04d-%02d-%02d",
                    sunday.getYear(), sunday.getMonthValue(), sunday.getDayOfMonth());
            }
            case MONTH -> String.format(Locale.ROOT, "%04d-%02d", moment.getYear(), moment.getMonthValue());
            case YEAR -> String.format(Locale.ROOT, "%04d", moment.getYear());
            case CENTURY -> "C" + (Math.floorDiv(moment.getYear() - 1, YEARS_PER_CENTURY) + 1);
        };
    }

    /** 该周期的起点，便于测试与状态清理。 */
    public ZonedDateTime start(ZonedDateTime moment) {
        return switch (this) {
            case SEC -> moment.withNano(0);
            case MIN -> moment.withSecond(0).withNano(0);
            case HOUR -> moment.withMinute(0).withSecond(0).withNano(0);
            case DAY -> moment.toLocalDate().atStartOfDay(moment.getZone());
            case WEEK -> moment.toLocalDate()
                .with(java.time.temporal.TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                .atStartOfDay(moment.getZone());
            case WEEK_UNISO -> moment.toLocalDate()
                .with(java.time.temporal.TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY))
                .atStartOfDay(moment.getZone());
            case MONTH -> moment.toLocalDate().withDayOfMonth(1).atStartOfDay(moment.getZone());
            case YEAR -> moment.toLocalDate().withDayOfYear(1).atStartOfDay(moment.getZone());
            case CENTURY -> {
                int centuryStart = Math.floorDiv(moment.getYear() - 1, YEARS_PER_CENTURY) * YEARS_PER_CENTURY + 1;
                yield moment.toLocalDate().withYear(centuryStart).withDayOfYear(1).atStartOfDay(moment.getZone());
            }
        };
    }
}
