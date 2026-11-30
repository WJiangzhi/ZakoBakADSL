// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.cron;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * Spring 风格的 6 字段 Cron 表达式：秒 分 时 日 月 周。
 *
 * <p>支持通配符、数值、列表、范围、步长以及英文月份/星期名。不支持 {@code ?}、
 * {@code L}、{@code W}、{@code #}：这些是 Quartz 扩展，Spring 方言里没有对应语义，
 * 遇到时在加载阶段直接报错，避免静默地当成普通字符处理。
 *
 * <p>“日”与“星期”同时受限时按“或”合并（与 Unix cron、Spring 一致）。
 */
public final class CronExpression {
    /** 允许的最大回溯年数，用于终止不可满足的表达式。 */
    private static final int SEARCH_YEARS = 8;
    private static final int STEP_BUDGET = 500_000;

    private final CronField seconds;
    private final CronField minutes;
    private final CronField hours;
    private final CronField daysOfMonth;
    private final CronField months;
    private final CronField daysOfWeek;
    private final String source;

    CronExpression(CronField seconds, CronField minutes, CronField hours, CronField daysOfMonth,
                   CronField months, CronField daysOfWeek, String source) {
        this.seconds = seconds;
        this.minutes = minutes;
        this.hours = hours;
        this.daysOfMonth = daysOfMonth;
        this.months = months;
        this.daysOfWeek = daysOfWeek;
        this.source = source;
    }

    public String source() {
        return source;
    }

    /**
     * 下一个严格晚于 {@code after} 的触发时刻。
     *
     * @return 本地时间；表达式永远无法满足时返回 {@code null}
     */
    public LocalDateTime next(LocalDateTime after) {
        LocalDateTime cursor = after.plusSeconds(1).withNano(0);
        int budget = 0;
        while (true) {
            if (budget++ > STEP_BUDGET) return null;
            if (cursor.getYear() > after.getYear() + SEARCH_YEARS) return null;
            if (!months.matches(cursor.getMonthValue())) {
                cursor = cursor.withDayOfMonth(1).with(LocalTime.MIDNIGHT).plusMonths(1);
                continue;
            }
            if (!dayMatches(cursor)) {
                cursor = cursor.plusDays(1).with(LocalTime.MIDNIGHT);
                continue;
            }
            if (!hours.matches(cursor.getHour())) {
                cursor = cursor.plusHours(1).withMinute(0).withSecond(0);
                continue;
            }
            if (!minutes.matches(cursor.getMinute())) {
                cursor = cursor.plusMinutes(1).withSecond(0);
                continue;
            }
            if (!seconds.matches(cursor.getSecond())) {
                cursor = cursor.plusSeconds(1);
                continue;
            }
            return cursor;
        }
    }

    /**
     * 下一个严格晚于 {@code after} 的触发时刻。
     *
     * <p>夏令时处理：不存在的本地时间（春季跳变）前移到第一个有效时刻；重复的本地时间
     * （秋季回拨）只触发一次。
     */
    public Instant next(Instant after, ZoneId zone) {
        ZonedDateTime anchor = after.atZone(zone);
        LocalDateTime candidate = anchor.toLocalDateTime();
        for (int i = 0; i < 64; i++) {
            LocalDateTime next = next(candidate);
            if (next == null) return null;
            // 回拨造成的重复本地时间沿用当前偏移，跳变造成的缺失本地时间由 ofLocal 自动前移。
            ZonedDateTime resolved = ZonedDateTime.ofLocal(next, zone, anchor.getOffset());
            if (resolved.toInstant().isAfter(after)) return resolved.toInstant();
            candidate = next;
        }
        return null;
    }

    /** 该时刻是否命中表达式（秒级精确）。 */
    public boolean matches(ZonedDateTime moment) {
        return months.matches(moment.getMonthValue())
            && dayMatches(moment.toLocalDateTime())
            && hours.matches(moment.getHour())
            && minutes.matches(moment.getMinute())
            && seconds.matches(moment.getSecond());
    }

    private boolean dayMatches(LocalDateTime moment) {
        boolean dom = daysOfMonth.matches(moment.getDayOfMonth());
        boolean dow = daysOfWeek.matches(moment.getDayOfWeek().getValue() % 7);
        if (daysOfMonth.star() && daysOfWeek.star()) return true;
        if (daysOfMonth.star()) return dow;
        if (daysOfWeek.star()) return dom;
        return dom || dow;
    }

    @Override
    public String toString() {
        return source;
    }
}
