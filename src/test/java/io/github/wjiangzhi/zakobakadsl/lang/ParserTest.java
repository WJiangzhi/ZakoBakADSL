// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.lang;

import io.github.wjiangzhi.zakobakadsl.diag.DiagnosticException;
import io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ParserTest {

    private static Nodes.Program parse(String source) {
        return new Parser("test.bsza", new Lexer("test.bsza", source).tokenize()).parseProgram();
    }

    @Test
    void parsesSingleExpressionCronWithSingleAction() {
        Nodes.Program program = parse("main { cron { \"0 0 4 * * *\" } -> backupJob.commit(now) }");
        Nodes.CronBlock cron = assertInstanceOf(Nodes.CronBlock.class, program.statements().get(0));
        assertEquals(1, cron.entries().size());
        assertEquals(1, cron.action().calls().size());
        assertEquals("backupJob", cron.action().calls().get(0).namespace());
        assertEquals("commit", cron.action().calls().get(0).method());
    }

    @Test
    void topLevelSchedulesRequireMainButLifecycleMayContainThem() {
        assertRejected("cron(\"0 0 4 * * *\") -> { backupJob.commit() }", "inside main");
        assertRejected("event(server.empty) -> { backupJob.commit() }", "inside main");
        assertRejected("interval(1h) -> { backupJob.commit() }", "inside main");
        var program = parse("""
            main {
                cron("0 0 4 * * *") -> { backupJob.commit() }
                event(server.empty) -> { backupJob.commit() }
                interval(1h) -> { backupJob.commit() }
            }
            lifecycle(1h) {
                cron("0 0 4 * * *") -> { backupJob.commit() }
                event(server.empty) -> { backupJob.commit() }
                interval(1h) -> { backupJob.commit() }
            }
            """);
        assertEquals(4, program.statements().size());
        assertEquals(3, ((Nodes.LifecycleBlock) program.statements().get(3)).schedules().size());
        assertRejected("main { lifecycle(1h) {} }", "outside main");
    }

    @Test
    void parsesMainAndSingleCron() {
        Nodes.Program program = parse("main { cron(\"0 0 4 * * *\") -> { backupJob.commit(now) } }");
        Nodes.CronBlock cron = assertInstanceOf(Nodes.CronBlock.class, program.statements().get(0));
        assertEquals(1, cron.entries().size());
    }

    @Test
    void parsesMultipleExpressionsAndMultipleActions() {
        Nodes.Program program = parse("""
            main { cron {
                "0 0 4 * * *",
                "0 0 12 * * *"
            } -> {
                sendMessage.toPlayers(now, "hello")
                backupJob.commit(30s)
            } }
            """);
        Nodes.CronBlock cron = (Nodes.CronBlock) program.statements().get(0);
        assertEquals(2, cron.entries().size());
        assertEquals(2, cron.action().calls().size());
        Nodes.DurationLit delay = assertInstanceOf(Nodes.DurationLit.class,
            cron.action().calls().get(1).args().get(0));
        assertEquals(30_000L, delay.millis());
    }

    @Test
    void parsesAllConditionalBranchSpellingsAndRejectsOrphans() {
        var program = parse("""
            lifecycle(1h) {
                if (true) { backupJob.commit() }
                elif (false) { backupJob.commit() }
                elseif (false) -> { backupJob.commit() }
                else if (false) { backupJob.commit() }
                else { backupJob.commit() }
            }
            """);
        var lifecycle = (Nodes.LifecycleBlock) program.statements().get(0);
        assertEquals(5, lifecycle.conditions().size());
        assertThrows(DiagnosticException.class, () -> parse("lifecycle(1h) { else { backupJob.commit() } }"));
        assertThrows(DiagnosticException.class, () -> parse("lifecycle(1h) { if (true) {} else {} else {} }"));
    }

    @Test
    void parsesBothEventForms() {
        Nodes.Program program = parse("""
            main { event(server.empty) -> backupJob.commit(now) }
            main { event { backup.failed, backup.cancelled } -> sendMessage.toAdmins(now, "x") }
            """);
        Nodes.EventBlock single = (Nodes.EventBlock) program.statements().get(0);
        assertEquals("server.empty", single.events().get(0).name());
        Nodes.EventBlock many = (Nodes.EventBlock) program.statements().get(1);
        assertEquals(2, many.events().size());
    }

    @Test
    void parsesLifecycleWithBothConditionForms() {
        Nodes.Program program = parse("""
            lifecycle(day) {
                if (empty) {
                    backupJob.commit(now)
                }
                cond { onlines >= 10 } -> {
                    sendMessage.toAdmins(now, "ten")
                }
            }
            """);
        Nodes.LifecycleBlock block = (Nodes.LifecycleBlock) program.statements().get(0);
        assertEquals("day", block.kind());
        assertEquals(2, block.conditions().size());
        assertInstanceOf(Nodes.IfCondition.class, block.conditions().get(0));
        assertInstanceOf(Nodes.CondCondition.class, block.conditions().get(1));
    }

    @Test
    void givesLogicalOperatorsTheExpectedPrecedence() {
        Nodes.Program program = parse("""
            lifecycle(hour) {
                cond { empty && onlines > 3 || !empty } -> backupJob.commit(now)
            }
            """);
        Nodes.LifecycleBlock block = (Nodes.LifecycleBlock) program.statements().get(0);
        Nodes.Binary top = assertInstanceOf(Nodes.Binary.class,
            ((Nodes.CondCondition) block.conditions().get(0)).guard());
        assertEquals("||", top.op());
        assertInstanceOf(Nodes.Binary.class, top.left());
        assertEquals("&&", ((Nodes.Binary) top.left()).op());
        assertInstanceOf(Nodes.Unary.class, top.right());
    }

    @Test
    void rejectsNestedSchedulingBlocks() {
        var nested = parse("""
            lifecycle(day) {
                cron { "0 0 4 * * *" } -> backupJob.commit(now)
                event(server.empty) -> backupJob.commit(now)
                interval(1h) -> backupJob.commit(now)
            }
            """);
        assertEquals(3, ((Nodes.LifecycleBlock) nested.statements().get(0)).schedules().size());
        assertRejected("""
            main { cron { "0 0 4 * * *" } -> {
                lifecycle(day) {
                    cond { empty } -> backupJob.commit(now)
                }
            } }
            """, "Nested lifecycle");
        assertRejected("""
            lifecycle(day) {
                if (empty) {
                    if (onlines > 0) {
                        backupJob.commit(now)
                    }
                }
            }
            """, "Nested if");
    }

    @Test
    void rejectsIntervalWithoutFixedDuration() {
        assertRejected("main { interval(now) -> backupJob.commit(now) }", "interval(now) is not allowed");
        assertRejected("main { interval(0s) -> backupJob.commit(now) }", "greater than zero");
    }

    @Test
    void rejectsEmptyBlocks() {
        assertRejected("main { cron { } -> backupJob.commit(now) }", "at least one expression");
        assertRejected("main { event( ) -> backupJob.commit(now) }", "at least one event name");
    }

    @Test
    void rejectsTrailingGarbage() {
        assertRejected("backupJob.commit(now)", "Expected one of");
        assertRejected("main { backupJob.commit(now) }", "Expected one of: cron, interval, event, if, when");
        assertRejected("lifecycle(day) { backupJob.commit(now) }",
            "Expected one of: if, when, cond, cron, interval, event");
        assertRejected("lifecycle(day) { if (empty) { when(\"20:00:00\") { backupJob.commit() } } }", "Nested when");
    }

    @Test
    void validatesCalendarDatesAndDashSeparatorsInWhen() {
        var dashAndLeap = parse("""
            lifecycle(day) {
                when("2026-12-25") -> { backupJob.commit() }
                when("2024/02/29") -> { backupJob.commit() }
                when("*/02/29") -> { backupJob.commit() }
                when("any-02-29") -> { backupJob.commit() }
                when("2026-12-25 20:00:00") -> { backupJob.commit() }
            }
            """);
        var lifecycle = (Nodes.LifecycleBlock) dashAndLeap.statements().get(0);
        assertEquals(5, lifecycle.conditions().size());

        assertRejected("lifecycle(day) { when(\"2026/02/29\") { backupJob.commit() } }", "Invalid date");
        assertRejected("lifecycle(day) { when(\"2026-04-31\") { backupJob.commit() } }", "Invalid date");
        assertRejected("lifecycle(day) { when(\"*/02/30\") { backupJob.commit() } }", "Invalid date");
        assertRejected("lifecycle(day) { when(\"any/04/31\") { backupJob.commit() } }", "Invalid date");
        assertRejected("lifecycle(day) { when(\"2026/12-25\") { backupJob.commit() } }", "when expects");
    }

    @Test
    void desugarsConcreteWhenTimesToTimeIsForCatchUp() {
        var program = parse("""
            lifecycle(day) {
                when("20:00:00") -> { backupJob.commit() }
                when("*:00:00") -> { backupJob.commit() }
            }
            """);
        var lifecycle = (Nodes.LifecycleBlock) program.statements().get(0);
        var concrete = (Nodes.IfCondition) lifecycle.conditions().get(0);
        var call = assertInstanceOf(Nodes.CallExpr.class, concrete.guard());
        assertEquals("is", call.method());
        assertEquals("time", assertInstanceOf(Nodes.Name.class, call.target()).name());

        var wildcard = (Nodes.IfCondition) lifecycle.conditions().get(1);
        assertInstanceOf(Nodes.Binary.class, wildcard.guard());
    }

    private static void assertRejected(String source, String fragment) {
        DiagnosticException failure = assertThrows(DiagnosticException.class, () -> parse(source));
        assertTrue(failure.getMessage().contains(fragment),
            () -> "expected '" + fragment + "' in: " + failure.getMessage());
    }

    @Test
    void parsesNewSyntaxExtensionsAndRejectsInvalidForms() {
        var program = parse("""
            main {
                cron("0 */30 * * * *") if (!empty) cooldown(10m) -> {
                    if (!empty) {
                        sendMessage.toPlayers("backup in ${1}m")
                    } else {
                        sendMessage.toAdmins("quiet")
                    }
                    backupJob.commit(empty ? now : 1m)
                }
                interval(4h, after = 15m) if (!backup.running) -> backupJob.commit()
                interval(4h, next = true) -> backupJob.commit()
                event(backup.failed) cooldown(30m) -> failCount += 1
            }
            lifecycle(day) {
                if (time in Time("23:00:00")..Time("05:00:00") && date.weekday in { SAT, SUN }) in 20m cooldown(1h) -> {
                    backupJob.commit()
                }
                cond {
                    val threshold = empty ? 0 : 5
                    if (onlines >= threshold) {
                        return true
                    }
                    return false
                } in 5m -> backupJob.commit()
            }
            """);
        var cron = assertInstanceOf(Nodes.CronBlock.class, program.statements().get(0));
        assertTrue(cron.guard() != null && cron.cooldown() != null);
        assertEquals("__if", cron.action().calls().get(0).namespace());
        assertEquals(2, cron.action().calls().get(0).branches().size());

        var intervalAfter = assertInstanceOf(Nodes.IntervalBlock.class, program.statements().get(1));
        assertTrue(intervalAfter.initialDelay() != null && intervalAfter.guard() != null);
        var intervalNext = assertInstanceOf(Nodes.IntervalBlock.class, program.statements().get(2));
        assertTrue(intervalNext.nextFlag() != null);

        var event = assertInstanceOf(Nodes.EventBlock.class, program.statements().get(3));
        assertTrue(event.cooldown() != null);
        assertEquals("__variable", event.action().calls().get(0).namespace());

        var lifecycle = assertInstanceOf(Nodes.LifecycleBlock.class, program.statements().get(4));
        var ifCond = assertInstanceOf(Nodes.IfCondition.class, lifecycle.conditions().get(0));
        assertTrue(ifCond.sustain() != null && ifCond.cooldown() != null);
        var condCond = assertInstanceOf(Nodes.CondCondition.class, lifecycle.conditions().get(1));
        assertInstanceOf(Nodes.BlockExpr.class, condCond.guard());
        assertTrue(condCond.sustain() != null);

        assertRejected("main { interval(4h, after = 1m, next = true) -> backupJob.commit() }",
            "both 'after' and 'next'");
        assertRejected("""
            main {
                cron("0 0 * * * *") -> {
                    if (!empty) {
                        if (onlines > 1) {
                            backupJob.commit()
                        }
                    }
                }
            }
            """, "Nested if");
    }
}
