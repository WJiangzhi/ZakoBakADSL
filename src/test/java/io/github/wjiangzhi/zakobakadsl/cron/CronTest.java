// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.cron;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CronTest {
    private static final ZoneId UTC = ZoneOffset.UTC;

    private static Instant next(String expression, String afterIso) {
        return CronParser.parse(expression).next(Instant.parse(afterIso), UTC);
    }

    @Test
    void parsesTheSixFieldForm() {
        CronExpression expression = CronParser.parse("0 0 4 * * *");
        assertEquals("0 0 4 * * *", expression.source());
        assertNotNull(expression.next(LocalDateTime.parse("2026-11-28T00:00:00")));
    }

    @Test
    void rejectsFiveAndSevenFieldExpressions() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> CronParser.parse("0 4 * * *"))
            .getMessage().contains("found 5"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> CronParser.parse("0 0 4 * * * 2026"))
            .getMessage().contains("found 7"));
    }

    @Test
    void rejectsQuartzSpecificSyntax() {
        for (String expression : new String[]{
            "0 0 4 ? * *", "0 0 4 L * *", "0 0 4 15W * *", "0 0 4 * * 6#3", "0 0 4 L-3 * *"}) {
            assertThrows(IllegalArgumentException.class, () -> CronParser.parse(expression), expression);
        }
    }

    @Test
    void rejectsOutOfRangeValuesAndBadSteps() {
        assertThrows(IllegalArgumentException.class, () -> CronParser.parse("60 0 4 * * *"));
        assertThrows(IllegalArgumentException.class, () -> CronParser.parse("0 0 24 * * *"));
        assertThrows(IllegalArgumentException.class, () -> CronParser.parse("0 0 4 32 * *"));
        assertThrows(IllegalArgumentException.class, () -> CronParser.parse("0 0 4 * 13 *"));
        assertThrows(IllegalArgumentException.class, () -> CronParser.parse("*/0 * * * * *"));
        assertThrows(IllegalArgumentException.class, () -> CronParser.parse("0 0 4 * * 9"));
        assertThrows(IllegalArgumentException.class, () -> CronParser.parse("5-1 * * * * *"));
    }

    @Test
    void advancesToTheNextDailyTime() {
        assertEquals(Instant.parse("2026-11-28T04:00:00Z"), next("0 0 4 * * *", "2026-11-28T03:59:59Z"));
        // 命中时刻本身不再返回，避免同一秒钟重复触发
        assertEquals(Instant.parse("2026-11-29T04:00:00Z"), next("0 0 4 * * *", "2026-11-28T04:00:00Z"));
    }

    @Test
    void supportsListsRangesStepsAndNames() {
        assertEquals(Instant.parse("2026-11-28T12:00:00Z"), next("0 0 4,12,20 * * *", "2026-11-28T04:00:00Z"));
        assertEquals(Instant.parse("2026-11-28T10:00:00Z"), next("0 0 9-11 * * *", "2026-11-28T09:01:00Z"));
        assertEquals(Instant.parse("2026-11-28T00:15:00Z"), next("0 */15 * * * *", "2026-11-28T00:07:00Z"));
        assertEquals(Instant.parse("2027-01-01T00:00:00Z"), next("0 0 0 1 JAN *", "2026-12-31T23:00:00Z"));
        assertEquals(Instant.parse("2026-11-30T09:00:00Z"), next("0 0 9 * * MON", "2026-11-27T10:00:00Z"));
        assertEquals(Instant.parse("2026-11-29T09:00:00Z"), next("0 0 9 * * 0", "2026-11-28T10:00:00Z"));
        assertEquals(Instant.parse("2026-11-29T09:00:00Z"), next("0 0 9 * * 7", "2026-11-28T10:00:00Z"));
    }

    @Test
    void combinesDayOfMonthAndDayOfWeekWithOr() {
        // 12 月 15 日与每个周一取更早的一个
        assertEquals(Instant.parse("2026-12-07T00:00:00Z"), next("0 0 0 15 * MON", "2026-12-01T00:00:00Z"));
    }

    @Test
    void handlesLeapYearsAndShortMonths() {
        assertEquals(Instant.parse("2028-02-29T00:00:00Z"), next("0 0 0 29 2 *", "2026-01-01T00:00:00Z"));
        assertEquals(Instant.parse("2026-12-31T00:00:00Z"), next("0 0 0 31 * *", "2026-11-01T00:00:00Z"));
    }

    @Test
    void returnsNullForImpossibleDates() {
        assertNull(CronParser.parse("0 0 0 30 2 *").next(Instant.parse("2026-01-01T00:00:00Z"), UTC));
    }

    @Test
    void skipsNonexistentLocalTimeOnSpringForward() {
        ZoneId newYork = ZoneId.of("America/New_York");
        // 2026-03-08 02:30 不存在，映射到第一个有效时刻 03:30 EDT
        Instant result = CronParser.parse("0 30 2 * * *").next(Instant.parse("2026-03-08T05:00:00Z"), newYork);
        assertEquals(Instant.parse("2026-03-08T07:30:00Z"), result);
    }

    @Test
    void firesOnceOnFallBackOverlap() {
        ZoneId newYork = ZoneId.of("America/New_York");
        // 2026-11-01 01:30 出现两次（EDT 与 EST），只触发第一次
        Instant first = CronParser.parse("0 30 1 * * *").next(Instant.parse("2026-11-01T04:00:00Z"), newYork);
        assertEquals(Instant.parse("2026-11-01T05:30:00Z"), first);
        Instant second = CronParser.parse("0 30 1 * * *").next(first, newYork);
        assertEquals(Instant.parse("2026-11-02T06:30:00Z"), second);
    }

    @Test
    void keepsFiringThroughTheRepeatedHourOfTheFallBack() {
        ZoneId newYork = ZoneId.of("America/New_York");
        // 06:00Z 是回拨后第二次出现的 01:00（EST），秒级规则仍应每秒推进
        Instant secondPass = Instant.parse("2026-11-01T06:00:00Z");
        assertEquals(Instant.parse("2026-11-01T06:00:01Z"),
            CronParser.parse("* * * * * *").next(secondPass, newYork));
    }

    @Test
    void skipsTheMissingHourOfTheSpringForwardForFrequentRules() {
        ZoneId newYork = ZoneId.of("America/New_York");
        // 01:59:59 EST 之后本地时间直接跳到 03:00:00 EDT
        Instant beforeGap = Instant.parse("2026-03-08T06:59:59Z");
        assertEquals(Instant.parse("2026-03-08T07:00:00Z"),
            CronParser.parse("* * * * * *").next(beforeGap, newYork));
    }

    @Test
    void matchesSecondsPrecisely() {
        CronExpression expression = CronParser.parse("30 0 4 * * *");
        assertTrue(expression.matches(ZonedDateTime.of(2026, 11, 28, 4, 0, 30, 999_000_000, UTC)));
        assertFalse(expression.matches(ZonedDateTime.of(2026, 11, 28, 4, 0, 31, 0, UTC)));
    }

    @Test
    void handlesDayOfWeekStepsWithoutSpillingIntoSundayAlias() {
        // 2026-11-29 是周日 (0)，11-30 周一 (1)，12-01 周二 (2)，12-02 周三 (3)，12-03 周四 (4)，12-04 周五 (5)，12-05 周六 (6)
        CronExpression monStep2 = CronParser.parse("0 0 9 * * MON/2");
        assertFalse(monStep2.matches(ZonedDateTime.of(2026, 11, 29, 9, 0, 0, 0, UTC)), "MON/2 must not match Sunday");
        assertTrue(monStep2.matches(ZonedDateTime.of(2026, 11, 30, 9, 0, 0, 0, UTC)), "Monday");
        assertFalse(monStep2.matches(ZonedDateTime.of(2026, 12, 1, 9, 0, 0, 0, UTC)), "Tuesday");
        assertTrue(monStep2.matches(ZonedDateTime.of(2026, 12, 2, 9, 0, 0, 0, UTC)), "Wednesday");
        assertFalse(monStep2.matches(ZonedDateTime.of(2026, 12, 3, 9, 0, 0, 0, UTC)), "Thursday");
        assertTrue(monStep2.matches(ZonedDateTime.of(2026, 12, 4, 9, 0, 0, 0, UTC)), "Friday");
        assertFalse(monStep2.matches(ZonedDateTime.of(2026, 12, 5, 9, 0, 0, 0, UTC)), "Saturday");

        // 7/2 先把起始 7 归一化为 0 (周日)，再展开为 {0, 2, 4, 6}
        CronExpression sevenStep2 = CronParser.parse("0 0 9 * * 7/2");
        assertTrue(sevenStep2.matches(ZonedDateTime.of(2026, 11, 29, 9, 0, 0, 0, UTC)), "Sunday");
        assertFalse(sevenStep2.matches(ZonedDateTime.of(2026, 11, 30, 9, 0, 0, 0, UTC)), "Monday");
        assertTrue(sevenStep2.matches(ZonedDateTime.of(2026, 12, 1, 9, 0, 0, 0, UTC)), "Tuesday");
        assertTrue(sevenStep2.matches(ZonedDateTime.of(2026, 12, 3, 9, 0, 0, 0, UTC)), "Thursday");
        assertTrue(sevenStep2.matches(ZonedDateTime.of(2026, 12, 5, 9, 0, 0, 0, UTC)), "Saturday");

        // 显式范围 5-7 仍将 7 映射为周日 {5, 6, 0}
        CronExpression friToSun = CronParser.parse("0 0 9 * * 5-7");
        assertTrue(friToSun.matches(ZonedDateTime.of(2026, 12, 4, 9, 0, 0, 0, UTC)), "Friday");
        assertTrue(friToSun.matches(ZonedDateTime.of(2026, 12, 5, 9, 0, 0, 0, UTC)), "Saturday");
        assertTrue(friToSun.matches(ZonedDateTime.of(2026, 11, 29, 9, 0, 0, 0, UTC)), "Sunday");
        assertFalse(friToSun.matches(ZonedDateTime.of(2026, 11, 30, 9, 0, 0, 0, UTC)), "Monday");

        // 周字段只有 7 个不同取值，*/7 允许，*/8 拒绝
        assertNotNull(CronParser.parse("0 0 9 * * */7"));
        assertThrows(IllegalArgumentException.class, () -> CronParser.parse("0 0 9 * * */8"));
    }
}
