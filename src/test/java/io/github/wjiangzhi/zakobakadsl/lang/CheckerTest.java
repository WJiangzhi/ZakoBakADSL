// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.lang;

import io.github.wjiangzhi.zakobakadsl.diag.Diagnostic;
import io.github.wjiangzhi.zakobakadsl.lang.check.Checker;
import io.github.wjiangzhi.zakobakadsl.model.CompiledScript;
import io.github.wjiangzhi.zakobakadsl.testing.Fixtures;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CheckerTest {

    private static Diagnostic firstDiagnostic(String source) {
        List<Diagnostic> diagnostics = Fixtures.diagnostics(source);
        assertTrue(!diagnostics.isEmpty(), "expected a diagnostic");
        return diagnostics.get(0);
    }

    @Test
    void reportsUnknownMethodWithPosition() {
        Diagnostic diagnostic = firstDiagnostic("""
            main { cron { "0 0 4 * * *" } -> backupJob.start(now) }
            """);
        assertEquals(Diagnostic.Kind.METHOD, diagnostic.kind());
        assertTrue(diagnostic.message().startsWith("Unknown method: backupJob.start"));
        assertEquals(1, diagnostic.pos().line());
        assertTrue(diagnostic.pos().column() > 1);
        assertTrue(diagnostic.format().startsWith("[Automation/ERROR]\ntest.bsza:1:"));
    }

    @Test
    void rejectsWrongArgumentCountAndPositionalTypes() {
        assertTrue(firstDiagnostic("""
            main { cron { "0 0 4 * * *" } -> sendMessage.toAdmins() }
            """).message().contains("expects"));
        assertTrue(firstDiagnostic("""
            main { cron { "0 0 4 * * *" } -> sendMessage.toAdmins(now) }
            """).message().contains("must be a string literal"));
        assertTrue(firstDiagnostic("""
            main { cron { "0 0 4 * * *" } -> backupJob.commit(empty) }
            """).message().contains("must be a duration literal"));
        assertTrue(firstDiagnostic("""
            main { cron { "0 0 4 * * *" } -> sendMessage.toAdmins(now, onlines) }
            """).message().contains("must be a string literal"));
    }

    @Test
    void actionDelayCanBeOmitted() {
        Checker.Result result = Fixtures.compile("""
            main { cron("0 0 4 * * *") -> {
                backupJobs.commit()
                sendMessage.toPlayers("hello")
            } }
            """);
        assertTrue(result.diagnostics().isEmpty());
        var calls = result.script().crons().get(0).action().calls();
        assertEquals(0, calls.get(0).delayMillis());
        assertEquals("hello", calls.get(1).message());
    }

    @Test
    void rejectsTimeEqualityButAllowsTimeOrdering() {
        assertTrue(firstDiagnostic("""
            lifecycle(day) { cond { time == time } -> backupJob.commit(now) }
            """).message().contains("Time does not support '=='"));
        assertTrue(firstDiagnostic("""
            lifecycle(day) { cond { time != Time("12:00:00") } -> backupJob.commit(now) }
            """).message().contains("Time does not support '!='"));
        CompiledScript ordered = Fixtures.script("""
            lifecycle(day) {
                if (time >= Time("02:30:00") && time < Time("05:45:00")) { backupJob.commit(now) }
            }
            """);
        assertEquals(1, ordered.lifecycles().get(0).conditions().size());
    }

    @Test
    void rejectsUnknownEventAndLifecycleConstant() {
        assertTrue(firstDiagnostic("main { event(server.online) -> backupJob.commit(now) }")
            .message().contains("Unknown event: server.online"));
        assertTrue(firstDiagnostic("""
            lifecycle(daily) { cond { empty } -> backupJob.commit(now) }
            """).message().contains("Unknown lifecycle constant: daily"));
    }

    @Test
    void validatesDatesWhileLoading() {
        assertTrue(firstDiagnostic("""
            lifecycle(year) { if (date == Date(2026, 2, 30)) { backupJob.commit(now) } }
            """).message().contains("Invalid date: 2026-2-30"));
    }

    @Test
    void rejectsUnknownIdentifiersAndProperties() {
        assertTrue(firstDiagnostic("""
            lifecycle(day) { cond { players > 0 } -> backupJob.commit(now) }
            """).message().contains("Unknown identifier: players"));
        assertTrue(firstDiagnostic("""
            lifecycle(day) { cond { time.ticks > 0 } -> backupJob.commit(now) }
            """).message().contains("Unknown property: time.ticks"));
        assertTrue(firstDiagnostic("""
            lifecycle(day) { cond { onlines.isEmpty() } -> backupJob.commit(now) }
            """).message().contains("Unknown method: onlines.isEmpty"));
    }

    @Test
    void requiresBooleanConditions() {
        assertTrue(firstDiagnostic("""
            lifecycle(day) { cond { onlines } -> backupJob.commit(now) }
            """).message().contains("must be a Boolean expression"));
    }

    @Test
    void dropsOnlyTheInvalidCronBlock() {
        Checker.Result result = Fixtures.compile("""
            main { cron { "0 0 4 * * *" } -> backupJob.commit(now) }
            main { cron { "0 0 4 * *" } -> backupJob.commit(now) }
            lifecycle(day) { cond { empty } -> backupJob.commit(now) }
            """);
        assertEquals(1, result.diagnostics().size());
        assertEquals(Diagnostic.Kind.CRON, result.diagnostics().get(0).kind());
        assertEquals(1, result.script().crons().size());
        assertEquals(1, result.script().lifecycles().size());
    }

    @Test
    void capsMessageLength() {
        String message = "x".repeat(600);
        assertTrue(firstDiagnostic("""
            main { cron { "0 0 4 * * *" } -> sendMessage.toAdmins(now, "%s") }
            """.formatted(message)).message().contains("longer than 512"));
    }

    @Test
    void acceptsTheFullReferenceScript() {
        CompiledScript script = Fixtures.script("""
            // 每天三个固定时间执行备份
            main { cron {
                "0 0 4 * * *",
                "0 0 12 * * *",
                "0 0 20 * * *"
            } -> {
                sendMessage.toPlayers(now, "将在30秒后备份")
                backupJob.commit(30s)
            } }

            lifecycle(day) {
                cond { empty } -> backupJob.commit(now)
            }

            lifecycle(hour) {
                if (time.is(time.hour, 0, 0)) {
                    backupJob.commit(now)
                }
            }

            lifecycle(day) {
                if (time.is("20:00:00")) {
                    backupJob.commit(4h)
                }
            }

            lifecycle(week_uniso) {
                cond { empty } -> backupJob.commit(now)
            }

            lifecycle(month) {
                cond { onlines > 0 } -> {
                    sendMessage.toAdmins(now, "本月已有玩家上线")
                }
            }

            lifecycle(year) {
                if (date == Date(2027, 1, 1)) {
                    backupJob.commit(now)
                }
            }

            main { interval(6h) -> backupJob.commit(now) }

            main { event(backup.completed) -> {
                sendMessage.toAdmins(now, "备份成功")
            } }

            main { event(backup.failed) -> sendMessage.toAdmins(now, "备份失败，请检查日志") }
            """);
        assertEquals(1, script.crons().size());
        assertEquals(1, script.intervals().size());
        assertEquals(6, script.lifecycles().size());
        assertEquals(2, script.events().size());
        assertTrue(script.lifecycles().stream()
            .anyMatch(block -> block.conditions().get(0).timeIsCondition()));
    }

    @Test
    void tracksTimeIsPolarityAcrossStandaloneAndChainedBranches() {
        CompiledScript script = Fixtures.script("""
            lifecycle(day) {
                if (time.is("20:00:00")) -> { backupJob.commit() }
                elif (empty) -> { backupJob.commit() }
                elif (time.is("21:00:00")) -> { backupJob.commit() }
                else -> { backupJob.commit() }

                if (!time.is("22:00:00")) -> { backupJob.commit() }
                when("23:00:00") -> { backupJob.commit() }
                when("2026-12-25 23:30:00") -> { backupJob.commit() }
                when("*:00:00") -> { backupJob.commit() }
            }
            """);
        var conditions = script.lifecycles().get(0).conditions();
        assertEquals(8, conditions.size());
        assertTrue(conditions.get(0).timeIsCondition(), "if (time.is) must enable catchUp");
        assertFalse(conditions.get(1).timeIsCondition(), "elif (empty) with negated time.is must not enable catchUp");
        assertTrue(conditions.get(2).timeIsCondition(), "elif (time.is) has positive time.is and must enable catchUp");
        assertFalse(conditions.get(3).timeIsCondition(), "else with negated time.is must not enable catchUp");
        assertFalse(conditions.get(4).timeIsCondition(), "standalone !time.is must not enable catchUp");
        assertTrue(conditions.get(5).timeIsCondition(), "concrete when(HH:mm:ss) must enable catchUp");
        assertTrue(conditions.get(6).timeIsCondition(), "concrete when(date time) must enable catchUp");
        assertFalse(conditions.get(7).timeIsCondition(), "wildcard when(*:00:00) must not enable catchUp");
    }

    @Test
    void deduplicatesDiagnosticsAcrossIfElifElseChains() {
        Checker.Result unknownInIf = Fixtures.compile("""
            lifecycle(day) {
                if (missing > 0) { backupJob.commit() }
                elif (empty) { backupJob.commit() }
                else { backupJob.commit() }
            }
            """);
        assertEquals(1, unknownInIf.diagnostics().size());
        assertTrue(unknownInIf.diagnostics().get(0).message().contains("Unknown identifier: missing"));
        assertTrue(unknownInIf.script().lifecycles().get(0).conditions().isEmpty());

        Checker.Result nonBooleanIf = Fixtures.compile("""
            lifecycle(day) {
                if (onlines) { backupJob.commit() }
                elif (empty) { backupJob.commit() }
                else { backupJob.commit() }
            }
            """);
        assertEquals(1, nonBooleanIf.diagnostics().size());
        assertTrue(nonBooleanIf.diagnostics().get(0).message().contains("must be a Boolean expression"));
    }

    @Test
    void infersConcreteVariableTypesAndRejectsInvalidOperations() {
        assertTrue(firstDiagnostic("""
            val x = 1
            val y = x + true
            """).message().contains("Operator '+' expects numeric, Duration or String"));

        assertTrue(firstDiagnostic("""
            val x = 1
            lifecycle(day) { if (x && empty) { backupJob.commit() } }
            """).message().contains("expects Boolean operands"));

        assertTrue(firstDiagnostic("""
            val s = "abc"
            lifecycle(day) { if (s > 5) { backupJob.commit() } }
            """).message().contains("expects Integer, Decimal, Duration, Date or Time"));

        assertTrue(firstDiagnostic("""
            val x = 1
            lifecycle(day) { if (empty) { x = "text" } }
            """).message().contains("Cannot assign String to variable 'x' of type Integer"));

        assertTrue(firstDiagnostic("""
            val x = 1
            lifecycle(day) { if (empty) { x = 1.0 } }
            """).message().contains("Cannot assign Decimal to variable 'x' of type Integer"));

        assertTrue(firstDiagnostic("""
            val t = Time("12:00:00")
            lifecycle(day) { if (t == time) { backupJob.commit() } }
            """).message().contains("Time does not support '=='"));

        CompiledScript valid = Fixtures.script("""
            const val d = Date(2027, 1, 1)
            val t = Time("12:00:00")
            storage val target = "20:00:00"
            lifecycle(day) {
                if (date.is(d) && d.is(2027, 1, 1) && t.is("12:00:00") && time.is(t) && time.is(target)) {
                    backupJob.commit()
                }
            }
            """);
        assertEquals(1, valid.lifecycles().get(0).conditions().size());
    }

    @Test
    void validatesDateAndTimeLiteralsAtCompileTime() {
        assertTrue(firstDiagnostic("""
            val t = Time(24, 0, 0)
            """).message().contains("Invalid time: 24:0:0"));
        assertTrue(firstDiagnostic("""
            val t = Time(12, 60, 0)
            """).message().contains("Invalid time: 12:60:0"));
        assertTrue(firstDiagnostic("""
            val t = Time(12, 0, -1)
            """).message().contains("Invalid time: 12:0:-1"));
        assertTrue(firstDiagnostic("""
            val t = Time("25:00:00")
            """).message().contains("Invalid time literal"));
        assertTrue(firstDiagnostic("""
            val d = Date("2026/02/29")
            """).message().contains("Invalid date literal"));
        assertTrue(firstDiagnostic("""
            val d = Date("2026/11-28")
            """).message().contains("Invalid date literal"));
    }

    @Test
    void rejectsReservedBooleanNamesButAllowsAnyIdentifier() {
        assertTrue(firstDiagnostic("val true = 1").message().contains("Duplicate or reserved variable: true"));
        assertTrue(firstDiagnostic("val false = 1").message().contains("Duplicate or reserved variable: false"));

        CompiledScript withAny = Fixtures.script("""
            val any = 5
            lifecycle(day) { if (any == 5) { backupJob.commit() } }
            """);
        assertEquals(1, withAny.variables().size());
    }

    @Test
    void variableDeclarationsDoNotShiftBlockIndices() {
        CompiledScript withoutVars = Fixtures.script("""
            main {
                cron("0 0 4 * * *") -> backupJob.commit()
                interval(1h) -> backupJob.commit()
                event(server.empty) -> backupJob.commit()
            }
            lifecycle(day) {
                if (empty) -> { backupJob.commit() }
                interval(2h) -> backupJob.commit()
            }
            """);
        CompiledScript withVars = Fixtures.script("""
            val a = 1
            const val b = "x"
            storage val c = 10s
            main {
                val d = 2.5
                cron("0 0 4 * * *") -> backupJob.commit()
                interval(1h) -> backupJob.commit()
                event(server.empty) -> backupJob.commit()
            }
            lifecycle(day) {
                if (empty) -> { backupJob.commit() }
                interval(2h) -> backupJob.commit()
            }
            """);
        assertEquals(withoutVars.crons().get(0).index(), withVars.crons().get(0).index());
        assertEquals(0, withVars.crons().get(0).index());
        assertEquals(1, withVars.intervals().get(0).index());
        assertEquals(2, withVars.events().get(0).index());
        assertEquals(3, withVars.lifecycles().get(0).index());
        assertEquals(4, withVars.intervals().get(1).index());
    }

    @Test
    void supportsArithmeticBooleanVarsConstFoldingAndGuardedEvents() {
        CompiledScript script = Fixtures.script("""
            const val cronExpr = "0 0 4 * * *"
            const val baseInterval = 30m
            const val period = baseInterval * 2
            const val delay = 15s + 15s
            const val maxFails = 3
            storage val failCount = 0
            storage val alerted = false

            main {
                cron(cronExpr) -> backupJob.commit(delay)
                interval(period) -> sendMessage.toAdmins(delay, "ok " + alerted)
                event(backup.failed) if (failCount + 1 >= maxFails && !alerted) -> {
                    failCount = failCount + 1
                    alerted = true
                    sendMessage.toAdmins("failed: " + failCount)
                }
            }

            lifecycle(period) {
                if (time >= Time("02:00:00") && time < Time("05:00:00") && !alerted) -> {
                    backupJob.commit(delay)
                }
            }
            """);
        assertEquals(1, script.crons().size());
        assertEquals(30_000L, script.crons().get(0).action().calls().get(0).delayMillis());
        assertEquals(1, script.intervals().size());
        assertEquals(3_600_000L, script.intervals().get(0).periodMillis());
        assertEquals(1, script.events().size());
        assertTrue(script.events().get(0).guard() != null);
        assertFalse(script.events().get(0).usesServerState());
        assertEquals(1, script.lifecycles().size());
        assertEquals(3_600_000L, script.lifecycles().get(0).periodMillis());

        // 非常量变量不可折叠到 interval / cron / 延迟参数
        assertTrue(firstDiagnostic("""
            val dynamicPeriod = 1h
            main { interval(dynamicPeriod) -> backupJob.commit() }
            """).message().contains("compile-time Duration constant"));
        assertTrue(firstDiagnostic("""
            val dynamicCron = "0 0 4 * * *"
            main { cron(dynamicCron) -> backupJob.commit() }
            """).message().contains("compile-time String constant"));
        assertTrue(firstDiagnostic("""
            main { event(backup.failed) if (123) -> backupJob.commit() }
            """).message().contains("must be a Boolean expression"));
    }

    @Test
    void checksCondBlocksRangesSetsBuiltinsIntervalOptionsAndDynamicDelays() {
        CompiledScript valid = Fixtures.script("""
            storage val failCount = 0
            main {
                cron("0 */30 * * * *") if (!empty && !backup.running) cooldown(5m) -> {
                    if (!empty) {
                        sendMessage.toPlayers("warn: ${onlines} players")
                    }
                    backupJob.commit(empty ? now : 1m30s)
                }
                interval(4h, after = 15m) if (backup.sinceLast >= 1h && server.uptime >= 10m) -> backupJob.commit()
                interval(4h, next = true) -> backupJob.commit()
                event(backup.failed) cooldown(1h) -> failCount += 1
            }
            lifecycle(day) {
                if (time in Time("23:00:00")..Time("05:00:00") && (date.isWeekend || date.weekday in { MON, FRI })) in 20m -> {
                    backupJob.commit()
                }
                cond {
                    val limit = empty ? 1 : 5
                    if (onlines >= limit) {
                        return true
                    } else {
                        return false
                    }
                } -> backupJob.commit()
            }
            """);
        assertTrue(valid.crons().get(0).usesServerState());
        assertEquals(300_000L, valid.crons().get(0).cooldownMillis());
        assertEquals(900_000L, valid.intervals().get(0).initialDelayMillis());
        assertEquals(4 * 3_600_000L, valid.intervals().get(1).initialDelayMillis());
        assertEquals(3_600_000L, valid.events().get(0).cooldownMillis());
        assertEquals(1_200_000L, valid.lifecycles().get(0).conditions().get(0).sustainMillis());
        assertTrue(valid.crons().get(0).action().calls().get(1).delayExpression() != null);

        // cond 块缺少 return 或部分分支未 return
        assertTrue(firstDiagnostic("""
            lifecycle(day) {
                cond {
                    val x = 1
                } -> backupJob.commit()
            }
            """).message().contains("must return a Boolean on all paths"));
        assertTrue(firstDiagnostic("""
            lifecycle(day) {
                cond {
                    if (empty) { return true }
                } -> backupJob.commit()
            }
            """).message().contains("must return a Boolean on all paths"));
        // cond 块禁止修改外部脚本变量
        assertTrue(firstDiagnostic("""
            val x = 0
            lifecycle(day) {
                cond {
                    x = 1
                    return true
                } -> backupJob.commit()
            }
            """).message().contains("cannot mutate script variable"));
        // 区间类型不匹配
        assertTrue(firstDiagnostic("""
            lifecycle(day) {
                if (time in 1..5) { backupJob.commit() }
            }
            """).message().contains("Range 'in start..end' expects"));
        // 非 Duration 动态延迟
        assertTrue(firstDiagnostic("""
            main { cron("0 0 * * * *") -> backupJob.commit(empty ? 1 : 2) }
            """).message().contains("Duration"));
    }

    @Test
    void checksBackupLastResultFailStreakAndScheduleCancelPendingActions() {
        CompiledScript script = Fixtures.script("""
            main {
                event(backup.failed) if (backup.lastResult == "failed" && backup.failStreak >= 2) -> {
                    schedule.cancelPending()
                    sendMessage.toAdmins("streak=${backup.failStreak}")
                }
                event(server.occupied) -> schedule.cancelAllPending()
            }
            """);
        assertEquals(2, script.events().size());
        assertTrue(firstDiagnostic("lifecycle(day) { if (backup.unknown) { backupJob.commit() } }")
            .message().contains("lastResult or failStreak"));
    }
}
