// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.lang.eval;

import io.github.wjiangzhi.zakobakadsl.lang.Parser;
import io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes;
import io.github.wjiangzhi.zakobakadsl.lang.Lexer;
import io.github.wjiangzhi.zakobakadsl.model.ServerState;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EvaluatorTest {
    private final Evaluator evaluator = new Evaluator();

    private static Nodes.Expr expression(String source) {
        // 借用一个 lifecycle 条件承载表达式，避免单独实现表达式解析入口
        Nodes.Program program = new Parser("test.bsza",
            new Lexer("test.bsza", "lifecycle(day) { cond { " + source + " } -> backupJob.commit(now) }")
                .tokenize()).parseProgram();
        Nodes.LifecycleBlock block = (Nodes.LifecycleBlock) program.statements().get(0);
        return ((Nodes.CondCondition) block.conditions().get(0)).guard();
    }

    private static EvalContext context(String isoInstant, ServerState state, boolean catchUp) {
        return EvalContext.of(Instant.parse(isoInstant), ZoneOffset.UTC, state, catchUp);
    }

    private static ServerState online(int players) {
        return new ServerState(true, players, true, true);
    }

    @Test
    void timeIsMatchesAtSecondPrecision() {
        Nodes.Expr guard = expression("time.is(\"20:00:00\")");
        assertTrue(evaluator.test(guard, context("2026-11-28T20:00:00Z", online(0), false)));
        assertTrue(evaluator.test(guard, context("2026-11-28T20:00:00.999Z", online(0), false)));
        assertFalse(evaluator.test(guard, context("2026-11-28T19:59:59.999Z", online(0), false)));
        assertFalse(evaluator.test(guard, context("2026-11-28T20:00:01Z", online(0), false)));
    }

    @Test
    void catchUpAcceptsOnlyTimesThatAlreadyPassed() {
        Nodes.Expr guard = expression("time.is(\"20:00:00\")");
        assertTrue(evaluator.test(guard, context("2026-11-28T20:00:05Z", online(0), true)));
        assertFalse(evaluator.test(guard, context("2026-11-28T19:59:59Z", online(0), true)));
    }

    @Test
    void supportsTimeAndDateProperties() {
        Nodes.Expr timeProperty = expression("time.is(time.hour, 0, 0)");
        assertTrue(evaluator.test(timeProperty, context("2026-11-28T20:00:00Z", online(0), false)));
        Nodes.Expr dateProperty = expression("date.year == 2026 && date.month == 11 && date.day == 28");
        assertTrue(evaluator.test(dateProperty, context("2026-11-28T10:00:00Z", online(0), false)));
    }

    @Test
    void readsWeekdayAndCentury() {
        assertTrue(evaluator.test(expression("date.weekday == 6 && date.century == 21"),
            context("2026-11-28T10:00:00Z", online(0), false)));
        assertTrue(evaluator.test(expression("date.century == 20"),
            context("2000-12-31T10:00:00Z", online(0), false)));
    }

    @Test
    void comparesDatesInBothWays() {
        Nodes.Expr equality = expression("date == Date(2026, 11, 28)");
        assertTrue(evaluator.test(equality, context("2026-11-28T10:00:00Z", online(0), false)));
        Nodes.Expr method = expression("date.is(2026, 11, 28)");
        assertTrue(evaluator.test(method, context("2026-11-28T23:59:59Z", online(0), false)));
        Nodes.Expr ordering = expression("date > Date(2026, 11, 27)");
        assertTrue(evaluator.test(ordering, context("2026-11-28T00:00:00Z", online(0), false)));
    }

    @Test
    void idleConversionCoversEveryUnitAndRounding() {
        EvalContext context = EvalContext.of(Instant.parse("2026-11-28T00:00:00Z"), ZoneOffset.UTC,
            online(0), false, 3_888_000_000L);
        assertTrue(evaluator.test(expression("idle.second == 3888000.0"), context));
        assertTrue(evaluator.test(expression("idle.minute == 64800.0"), context));
        assertTrue(evaluator.test(expression("idle.hour == 1080.0"), context));
        assertTrue(evaluator.test(expression("idle.day == 45.0"), context));
        assertTrue(evaluator.test(expression("idle.week > 6.4 && idle.week < 6.5"), context));
        assertTrue(evaluator.test(expression("idle.month == 1.5 && idle.month.roundOff == 2"), context));
        assertTrue(evaluator.test(expression("idle.year > 0.12 && idle.year < 0.13"), context));
        assertTrue(evaluator.test(expression("idle > 2h && now == 0s"), context));
    }

    @Test
    void readsServerState() {
        assertTrue(evaluator.test(expression("empty"), context("2026-11-28T10:00:00Z", online(0), false)));
        assertFalse(evaluator.test(expression("empty"), context("2026-11-28T10:00:00Z", online(1), false)));
        assertTrue(evaluator.test(expression("onlines >= 10"), context("2026-11-28T10:00:00Z", online(10), false)));
    }

    @Test
    void refusesToTreatUnavailableStateAsEmpty() {
        assertThrows(EvalException.class,
            () -> evaluator.test(expression("empty"), context("2026-11-28T10:00:00Z",
                ServerState.unavailable(), false)));
        assertThrows(EvalException.class,
            () -> evaluator.test(expression("onlines == 0"), context("2026-11-28T10:00:00Z",
                ServerState.unavailable(), false)));
    }

    @Test
    void shortCircuitsLogicalOperators() {
        // 右侧引用不可用状态，但左侧已经决定结果，因此不应触发状态读取
        assertTrue(evaluator.test(expression("true || empty"),
            context("2026-11-28T10:00:00Z", ServerState.unavailable(), false)));
        assertFalse(evaluator.test(expression("false && empty"),
            context("2026-11-28T10:00:00Z", ServerState.unavailable(), false)));
    }

    @Test
    void rejectsInvalidDateAtRuntime() {
        assertThrows(EvalException.class,
            () -> evaluator.eval(expression("date == Date(2026, 2, 30)"),
                context("2026-11-28T10:00:00Z", online(0), false)));
    }

    @Test
    void negatedTimeIsUsesExactSecondMatchingEvenUnderCatchUp() {
        Nodes.Expr standaloneNegated = expression("!time.is(\"20:00:00\")");
        assertTrue(evaluator.test(standaloneNegated, context("2026-11-28T20:00:05Z", online(0), true)));
        assertFalse(evaluator.test(standaloneNegated, context("2026-11-28T20:00:00.500Z", online(0), true)));

        Nodes.Program chainProgram = new Parser("test.bsza", new Lexer("test.bsza", """
            lifecycle(day) {
                if (time.is("12:00:00")) -> { backupJob.commit() }
                elif (time.is("20:00:00")) -> { backupJob.commit() }
                else -> { backupJob.commit() }
            }
            """).tokenize()).parseProgram();
        var branches = ((Nodes.LifecycleBlock) chainProgram.statements().get(0)).conditions();
        Nodes.Expr elifGuard = ((Nodes.IfCondition) branches.get(1)).guard();
        Nodes.Expr elseGuard = ((Nodes.IfCondition) branches.get(2)).guard();

        // 在 20:00:05 开启回补时：!time.is("12:00:00") 按整秒精确匹配为 true，正极性 time.is("20:00:00") 回补为 true
        assertTrue(evaluator.test(elifGuard, context("2026-11-28T20:00:05Z", online(0), true)));
        // else 分支全部处于否定极性下，20:05:00 时既不是 12:00:00 也不是 20:00:00，因此为 true
        assertTrue(evaluator.test(elseGuard, context("2026-11-28T20:05:00Z", online(0), false)));
        assertFalse(evaluator.test(elseGuard, context("2026-11-28T20:00:00.250Z", online(0), false)));
    }

    @Test
    void supportsDynamicTimeAndDateArgumentsAndRejectsMalformedValues() {
        Map<String, Value> validVars = Map.of(
            "tStr", new Value.StringValue("20:00:00"),
            "tVal", new Value.TimeValue(LocalTime.of(20, 0, 0)),
            "dVal", new Value.DateValue(LocalDate.of(2026, 11, 28)),
            "dStr", new Value.StringValue("2026-11-28"));
        EvalContext ctx = EvalContext.of(Instant.parse("2026-11-28T20:00:00.750Z"), ZoneOffset.UTC,
            online(0), false, 0L, validVars);
        assertTrue(evaluator.test(expression("time.is(tStr)"), ctx));
        assertTrue(evaluator.test(expression("time.is(tVal)"), ctx));
        assertTrue(evaluator.test(expression("date.is(dVal)"), ctx));
        assertTrue(evaluator.test(expression("date.is(dStr)"), ctx));
        // 防御性秒级截断比较
        assertTrue(evaluator.test(expression("time == tVal"), ctx));
        assertFalse(evaluator.test(expression("time > tVal"), ctx));

        EvalContext badVars = EvalContext.of(Instant.parse("2026-11-28T20:00:00Z"), ZoneOffset.UTC,
            online(0), false, 0L, Map.of(
                "badTime", new Value.StringValue("25:99:00"),
                "badDate", new Value.StringValue("2026/02/30")));
        assertThrows(EvalException.class, () -> evaluator.test(expression("time.is(badTime)"), badVars));
        assertThrows(EvalException.class, () -> evaluator.test(expression("date.is(badDate)"), badVars));
        assertThrows(EvalException.class, () -> evaluator.eval(expression("Time(badTime)"), badVars));
        assertThrows(EvalException.class, () -> evaluator.eval(expression("Date(badDate)"), badVars));
    }

    @Test
    void normalizesNegativeZeroAndComparesLargeIntegersWithDecimalsPrecisely() {
        EvalContext ctx = context("2026-11-28T10:00:00Z", online(0), false);
        assertTrue(evaluator.test(expression("-0.0 == 0"), ctx));
        assertTrue(evaluator.test(expression("-0.0 == 0.0"), ctx));
        assertFalse(evaluator.test(expression("-0.0 < 0"), ctx));
        assertFalse(evaluator.test(expression("-0.0 < 0.0"), ctx));
        assertEquals(new Value.StringValue("0.0"), evaluator.eval(expression("\"\" + -0.0"), ctx));

        // 2^53 + 1 (9007199254740993) 转为 double 会丢失精度变成 9007199254740992.0，求值器必须精确区分
        assertFalse(evaluator.test(expression("9007199254740993 == 9007199254740992.0"), ctx));
        assertTrue(evaluator.test(expression("9007199254740993 > 9007199254740992.0"), ctx));
        assertFalse(evaluator.test(expression("9223372036854775807 == 9223372036854775807.0"), ctx));
        assertTrue(evaluator.test(expression("9223372036854775807 < 9223372036854775807.0"), ctx));

        EvalContext nonFinite = EvalContext.of(Instant.parse("2026-11-28T10:00:00Z"), ZoneOffset.UTC,
            online(0), false, 0L, Map.of("nanVal", new Value.DecimalValue(Double.NaN),
                "infVal", new Value.DecimalValue(Double.POSITIVE_INFINITY)));
        assertThrows(EvalException.class, () -> evaluator.test(expression("nanVal == 0"), nonFinite));
        assertThrows(EvalException.class, () -> evaluator.test(expression("infVal > 0"), nonFinite));
    }

    @Test
    void evaluatesNumericAndDurationArithmeticAndTimeOrdering() {
        EvalContext ctx = context("2026-11-28T03:15:30.900Z",
            new ServerState(true, 4, true, true), false);
        assertTrue(evaluator.test(expression("1 + 2 * 3 == 7"), ctx));
        assertTrue(evaluator.test(expression("(10 - 4) / 2 == 3 && 10 % 3 == 1"), ctx));
        assertTrue(evaluator.test(expression("1.5 + 2 == 3.5 && 5 / 2.0 == 2.5"), ctx));
        assertTrue(evaluator.test(expression("10m + 5m == 15m && 1h - 15m == 45m"), ctx));
        assertTrue(evaluator.test(expression("15m * 2 == 30m && 2 * 15m == 30m && 1h / 4 == 15m"), ctx));
        assertTrue(evaluator.test(expression("1h / 15m == 4.0 && 70s % 1m == 10s"), ctx));
        assertTrue(evaluator.test(expression("time >= Time(\"02:00:00\") && time < Time(\"05:00:00\")"), ctx));
        assertFalse(evaluator.test(expression("time < Time(\"03:15:30\")"), ctx));
        assertTrue(evaluator.test(expression("time <= Time(\"03:15:30\")"), ctx));
        assertThrows(EvalException.class, () -> evaluator.eval(expression("10 / 0"), ctx));
        assertThrows(EvalException.class, () -> evaluator.eval(expression("10 % 0"), ctx));
        assertThrows(EvalException.class, () -> evaluator.eval(expression("5m - 10m"), ctx));
    }

    @Test
    void evaluatesRangesSetsTernaryInterpolationBuiltinsAndCondBlocks() {
        EvalContext ctx = context("2026-11-28T23:30:00Z", // 2026-11-28 is Saturday (SAT = 6)
            new ServerState(true, 4, true, true), false)
            .withRuntimeState(true, 120_000L, 600_000L);

        // 跨午夜时间区间与星期/集合
        assertTrue(evaluator.test(expression("time in Time(\"23:00:00\")..Time(\"05:00:00\")"), ctx));
        assertTrue(evaluator.test(expression("date.isWeekend && date.weekday == SAT && date.weekday in { SAT, SUN }"), ctx));
        assertTrue(evaluator.test(expression("onlines in 1..10 && !(onlines in { 1, 2, 3 })"), ctx));

        EvalContext daytime = context("2026-11-28T12:00:00Z",
            new ServerState(true, 0, true, true), false);
        assertFalse(evaluator.test(expression("time in Time(\"23:00:00\")..Time(\"05:00:00\")"), daytime));

        // 三元表达式与字符串插值
        assertEquals(new Value.StringValue("online=4"),
            evaluator.eval(expression("\"online=${empty ? 0 : onlines}\""), ctx));
        assertEquals(new Value.DurationValue(60_000L),
            evaluator.eval(expression("empty ? now : 1m"), ctx));

        // backup.* 与 server.uptime
        assertTrue(evaluator.test(expression("backup.running && backup.sinceLast == 2m && server.uptime == 10m"), ctx));
        assertTrue(evaluator.test(expression("backup.lastResult == \"none\" && backup.failStreak == 0"), ctx));

        EvalContext failedCtx = ctx.withRuntimeState(false, 120_000L, 600_000L, "failed", 3);
        assertTrue(evaluator.test(expression("backup.lastResult == \"failed\" && backup.failStreak == 3"), failedCtx));

        // cond 语句块（含局部变量与 return）
        var program = new Parser("test.bsza", new Lexer("test.bsza", """
            lifecycle(day) {
                cond {
                    val threshold = backup.running ? 10 : 2
                    if (onlines >= threshold) {
                        return true
                    }
                    return onlines == 4
                } -> backupJob.commit()
            }
            """).tokenize()).parseProgram();
        var condGuard = ((Nodes.CondCondition) ((Nodes.LifecycleBlock) program.statements().get(0))
            .conditions().get(0)).guard();
        assertTrue(evaluator.test(condGuard, ctx));
    }
}
