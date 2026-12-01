// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.schedule;

import io.github.wjiangzhi.zakobakadsl.config.AdslConfig;
import io.github.wjiangzhi.zakobakadsl.host.BackupEvent;
import io.github.wjiangzhi.zakobakadsl.host.ServerStateService;
import io.github.wjiangzhi.zakobakadsl.model.ServerEventType;
import io.github.wjiangzhi.zakobakadsl.model.ServerState;
import io.github.wjiangzhi.zakobakadsl.persist.StateStore;
import io.github.wjiangzhi.zakobakadsl.testing.Fixtures;
import io.github.wjiangzhi.zakobakadsl.testing.MutableClock;
import io.github.wjiangzhi.zakobakadsl.testing.RecordingSink;
import io.github.wjiangzhi.zakobakadsl.testing.VirtualExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 调度行为测试：使用虚拟时钟与虚拟延迟执行器，不等待真实时间。
 */
class SchedulerEngineTest {
    @TempDir
    Path home;

    private MutableClock clock;
    private RecordingSink sink;
    private VirtualExecutor executor;
    private AtomicReference<ServerState> serverState;
    private ServerStateService states;
    private StateStore store;
    private AdslConfig config;
    private SchedulerEngine engine;

    @BeforeEach
    void setUp() {
        clock = MutableClock.utc("2026-11-28T00:00:00Z");
        sink = new RecordingSink();
        executor = new VirtualExecutor();
        serverState = new AtomicReference<>(new ServerState(true, 0, true, true));
        states = new ServerStateService();
        states.attachPort("test", serverState::get);
        config = Fixtures.config(ZoneOffset.UTC, home);
        store = StateStore.open(home.resolve("state.txt"), true);
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
    }

    @AfterEach
    void tearDown() {
        engine.close();
        store.close();
    }

    private void load(String source) {
        engine.load(List.of(Fixtures.script(source)));
    }

    @Test
    void assignmentsAreVisibleBeforeTheWorkerRuns() {
        executor.runImmediately = false;
        load("""
            main {
                val x = 0
                if (true) -> {
                    sendMessage.toAdmins("before " + x)
                    x = 1
                    sendMessage.toAdmins("after " + x)
                }
                if (x == 0) -> { backupJob.commit() }
                if (x == 1) -> { sendMessage.toPlayers("visible") }
            }
            """);
        engine.tick();
        executor.registered.forEach(action -> action.action().run());
        assertEquals(0, sink.commits);
        assertEquals(List.of("before 0", "after 1"), sink.adminMessages);
        assertEquals(List.of("visible"), sink.playerMessages);
    }

    @Test
    void delayedActionSurvivesRestartWithItsOriginalDeadline() {
        config = new AdslConfig(config.enabled(), config.zone(), home, config.configFile(),
            config.directory(), config.stateFile(), config.tickMillis(), config.catchUp(),
            config.messagePrefix(), config.repository(), config.source(), config.guardMaxTriggers(),
            config.guardWindowSeconds(), config.guardSuspend(), true, false, 5, "");
        executor.runImmediately = false;
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        String source = "lifecycle(day) { if (true) -> { backupJob.commit(30s) } }";
        load(source);
        engine.tick();
        assertEquals(List.of(30_000L), executor.delays());
        engine.close();

        clock.advanceSeconds(10);
        store = StateStore.open(home.resolve("state.txt"), true);
        executor.clear();
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load(source);
        engine.tick();
        load(source);
        assertEquals(List.of(20_000L), executor.delays());
        clock.advanceSeconds(20);
        executor.registered.get(0).action().run();
        assertEquals(1, sink.commits);
        engine.close();

        store = StateStore.open(home.resolve("state.txt"), true);
        executor.clear();
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load(source);
        engine.tick();
        assertTrue(executor.registered.isEmpty());
    }

    @Test
    void hourlyCatchUpOnlyRunsForATargetInTheCurrentHour() {
        clock.advanceTo("2026-11-28T15:10:00Z");
        load("""
            lifecycle(1h) {
                if (time.is(14, 0, 0)) -> { backupJob.commit() }
                if (time.is(15, 0, 0)) -> { sendMessage.toAdmins("current hour") }
            }
            """);
        engine.tick();
        assertEquals(0, sink.commits);
        assertEquals(List.of("current hour"), sink.adminMessages);
        clock.advanceMinutes(60);
        engine.tick();
        assertEquals(List.of("current hour"), sink.adminMessages);
    }

    // ------------------------------------------------------------------ cron

    @Test
    void cronFiresOnceOnTheMatchingSecond() {
        clock = MutableClock.utc("2026-11-28T03:59:59Z");
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("main { cron { \"0 0 4 * * *\" } -> backupJob.commit(now) }");

        engine.tick();
        assertEquals(0, sink.commits);

        clock.advanceSeconds(1);
        engine.tick();
        assertEquals(1, sink.commits);

        clock.advanceSeconds(1);
        engine.tick();
        assertEquals(1, sink.commits, "the same instant must not fire twice");
    }

    @Test
    void multipleExpressionsHitAtTheSameInstantRunOnce() {
        clock = MutableClock.utc("2026-11-28T03:59:59Z");
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("""
            main { cron {
                "0 0 4 * * *",
                "0 0 4 * * *"
            } -> backupJob.commit(now) }
            """);
        clock.advanceSeconds(1);
        engine.tick();
        assertEquals(1, sink.commits);
    }

    @Test
    void missedCronOccurrencesMergeIntoSingleCatchUp() {
        clock = MutableClock.utc("2026-11-28T03:59:59Z");
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("main { cron { \"0 0 4 * * *\" } -> backupJob.commit(now) }");

        // 调度器在 04:00 到 04:05 之间没有运行
        clock.advanceMinutes(5);
        engine.tick();
        assertEquals(1, sink.commits);

        clock.advanceSeconds(1);
        engine.tick();
        assertEquals(1, sink.commits);
    }

    @Test
    void cronActionsKeepTheirDeclaredDelay() {
        clock = MutableClock.utc("2026-11-28T03:59:59Z");
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("""
            main { cron { "0 0 4 * * *" } -> {
                sendMessage.toPlayers(now, "soon")
                backupJob.commit(30s)
            } }
            """);
        clock.advanceSeconds(1);
        engine.tick();
        assertEquals(List.of(0L, 30_000L), executor.delays());
        assertEquals(List.of("soon"), sink.playerMessages);
    }

    // ------------------------------------------------------------------ interval

    @Test
    void intervalFiresAfterThePeriodAndMergesMisses() {
        load("main { interval(1h) -> backupJob.commit(now) }");
        engine.tick();
        assertEquals(0, sink.commits);

        clock.advanceMinutes(59);
        engine.tick();
        assertEquals(0, sink.commits);

        clock.advanceMinutes(1);
        engine.tick();
        assertEquals(1, sink.commits);

        // 停机五小时：只回补一次
        clock.advanceMinutes(300);
        engine.tick();
        assertEquals(2, sink.commits);
        clock.advanceSeconds(1);
        engine.tick();
        assertEquals(2, sink.commits);
    }

    @Test
    void intervalIsUnaffectedByCalendarBoundaries() {
        clock = MutableClock.utc("2026-11-28T23:30:00Z");
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("main { interval(2h) -> backupJob.commit(now) }");

        clock.advanceMinutes(60);
        engine.tick();
        assertEquals(0, sink.commits, "crossing midnight must not trigger early");

        clock.advanceMinutes(60);
        engine.tick();
        assertEquals(1, sink.commits);
    }

    // ------------------------------------------------------------------ lifecycle

    @Test
    void lifecycleConditionFiresOnlyOncePerPeriod() {
        load("""
            lifecycle(day) {
                cond { onlines >= 5 } -> backupJob.commit(now)
            }
            """);
        serverState.set(new ServerState(true, 4, true, true));
        engine.tick();
        assertEquals(0, sink.commits);

        serverState.set(new ServerState(true, 5, true, true));
        engine.tick();
        assertEquals(1, sink.commits);

        // 条件持续成立、甚至反复变化，也不得再次触发
        serverState.set(new ServerState(true, 6, true, true));
        engine.tick();
        serverState.set(new ServerState(true, 3, true, true));
        engine.tick();
        serverState.set(new ServerState(true, 9, true, true));
        engine.tick();
        assertEquals(1, sink.commits);
    }

    @Test
    void lifecycleConditionsAreIndependent() {
        load("""
            lifecycle(day) {
                cond { onlines >= 2 } -> backupJob.commit(now)
                cond { onlines >= 2 } -> sendMessage.toAdmins(now, "two")
                if (onlines >= 2) { sendMessage.toAdmins(now, "two via if") }
            }
            """);
        serverState.set(new ServerState(true, 2, true, true));
        engine.tick();
        assertEquals(1, sink.commits);
        assertEquals(2, sink.adminMessages.size());
    }

    @Test
    void lifecycleCanContainCronEventAndInterval() {
        clock = MutableClock.utc("2026-11-28T03:59:59Z");
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("""
            lifecycle(1h) {
                cron("0 0 4 * * *") -> { sendMessage.toAdmins("cron") }
                interval(1s) -> { sendMessage.toAdmins("interval") }
                event(server.empty) -> { sendMessage.toAdmins("event") }
            }
            """);
        assertEquals(1, engine.cronCount());
        assertEquals(1, engine.intervalCount());
        assertEquals(1, engine.eventCount());
        clock.advanceSeconds(1);
        engine.tick();
        engine.onServerEvent(ServerEventType.SERVER_EMPTY);
        assertEquals(List.of("cron", "interval", "event"), sink.adminMessages);
    }

    @Test
    void mainConditionsWithArrowResetOnServerRestart() {
        String source = """
            main {
                if (true) -> { backupJob.commit() }
                when ("*:any:00") -> { sendMessage.toAdmins("time") }
            }
            """;
        load(source);
        engine.tick();
        engine.tick();
        assertEquals(1, sink.commits);
        assertEquals(1, sink.adminMessages.size());
        engine.close();
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load(source);
        engine.tick();
        assertEquals(2, sink.commits);
        assertEquals(2, sink.adminMessages.size());
    }

    @Test
    void ifElifElseSelectsFirstMatchingBranch() {
        load("""
            lifecycle(1h) {
                if (onlines >= 3) { sendMessage.toAdmins("if") }
                elif (onlines >= 2) { sendMessage.toAdmins("elif") }
                elseif (onlines >= 1) { sendMessage.toAdmins("elseif") }
                else { sendMessage.toAdmins("else") }
            }
            """);
        for (int count = 0; count <= 3; count++) {
            serverState.set(new ServerState(true, count, true, true));
            engine.tick();
        }
        assertEquals(List.of("else", "elseif", "elif", "if"), sink.adminMessages);
    }

    @Test
    void changingVariableCannotRunAnotherBranchInSameChain() {
        load("""
            val count = 1
            lifecycle(1h) {
                if (count == 1) { count = 2 }
                elif (count == 2) { backupJob.commit() }
            }
            """);
        engine.tick();
        assertEquals(0, sink.commits);
        engine.tick();
        assertEquals(1, sink.commits);
    }

    @Test
    void onceBranchRemainsSelectedEvenAfterItHasFired() {
        load("""
            lifecycle(1h) {
                if (true) -> { sendMessage.toAdmins("first") }
                else { sendMessage.toAdmins("wrong") }
            }
            """);
        engine.tick();
        engine.tick();
        assertEquals(List.of("first"), sink.adminMessages);
        clock.advanceMinutes(60);
        engine.tick();
        assertEquals(List.of("first", "first"), sink.adminMessages);
    }

    @Test
    void elifAndElseArrowsHaveIndependentOnceState() {
        load("""
            lifecycle(1h) {
                if (onlines >= 2) -> { sendMessage.toAdmins("first") }
                elif (onlines == 1) -> { sendMessage.toAdmins("second") }
                else -> { sendMessage.toAdmins("third") }
            }
            """);
        engine.tick();
        engine.tick();
        serverState.set(new ServerState(true, 1, true, true));
        engine.tick();
        engine.tick();
        serverState.set(new ServerState(true, 2, true, true));
        engine.tick();
        engine.tick();
        assertEquals(List.of("third", "second", "first"), sink.adminMessages);
    }

    @Test
    void unavailableStateDoesNotSelectElse() {
        load("lifecycle(1h) { if (empty) { backupJob.commit() } else { sendMessage.toAdmins(\"wrong\") } }");
        serverState.set(ServerState.unavailable());
        engine.tick();
        assertEquals(0, sink.commits);
        assertTrue(sink.adminMessages.isEmpty());
    }

    @Test
    void arrowConditionsRunOnceAndPlainConditionsRepeat() {
        load("""
            lifecycle(1h) {
                if (true) -> { backupJob.commit() }
                if (true) { sendMessage.toAdmins("repeat") }
            }
            """);
        engine.tick();
        engine.tick();
        assertEquals(1, sink.commits);
        assertEquals(2, sink.adminMessages.size());
        clock.advanceMinutes(60);
        engine.tick();
        assertEquals(2, sink.commits);
    }

    @Test
    void variablesSupportAssignmentConditionsAndPersistence() {
        config = Fixtures.withPersistence(config, true);
        engine.close();
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        String script = """
            val count = 1
            val fraction = 1.0
            val label = "hello"
            val savedDate = Date("2026/11/28")
            val savedTime = Time("0:0:0")
            val delay = 2h
            const val suffix = " world"
            storage val saved = 3
            lifecycle(1h) {
                if (count == 1 && fraction == 1.0 && saved == 3 && savedDate == date && savedTime.hour == 0 && delay == 2h) -> {
                    count = 2
                    saved = 4
                    label = label + suffix
                    sendMessage.toAdmins(label)
                }
                if (count == 2 && saved == 4) -> { backupJob.commit() }
            }
            """;
        load(script);
        engine.tick();
        assertEquals("hello world", sink.adminMessages.get(0));
        assertEquals(1, sink.commits);
        engine.close();
        assertTrue(Files.exists(home.resolve("variables.txt")));
        assertFalse(Files.exists(home.resolve("config/zakobakadsl/variables.txt")));
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("""
            val count = 1
            storage val saved = 3
            lifecycle(1h) {
                if (count == 1 && saved == 4) { backupJob.commit() }
            }
            """);
        engine.tick();
        assertEquals(2, sink.commits);
    }

    @Test
    void persistedValuesRetainAllSupportedTypes() {
        config = Fixtures.withPersistence(config, true);
        engine.close();
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("""
            storage val a = 7
            storage val b = 1.0
            storage val c = "before"
            storage val d = Date("2026/11/28")
            storage val e = Time("00:00:00")
            storage val f = 1h
            lifecycle(1h) { if (true) -> {
                a = -4
                b = 2.5
                c = "after"
                d = Date("2026/11/29")
                e = Time("12:30:00")
                f = 2h
            } }
            """);
        engine.tick();
        engine.close();
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("""
            storage val a = 0
            storage val b = 0.0
            storage val c = ""
            storage val d = Date("2000/1/1")
            storage val e = Time("00:00:00")
            storage val f = now
            lifecycle(1h) { if (a == -4 && b == 2.5 && c == "after" && d == Date("2026/11/29") && e.is("12:30:00") && f == 2h) { backupJob.commit() } }
            """);
        engine.tick();
        assertEquals(1, sink.commits);
    }

    @Test
    void disabledPersistenceDoesNotTouchVariablesOnDisk() {
        // 默认 Fixtures.config 的 persistenceEnabled 为 false
        assertFalse(config.persistenceEnabled());
        load("""
            storage val saved = 10
            lifecycle(1h) {
                if (saved == 10) -> {
                    saved = 20
                    backupJob.commit()
                }
            }
            """);
        engine.tick();
        assertEquals(1, sink.commits);
        engine.close();
        assertFalse(Files.exists(home.resolve("variables.txt")));
        assertFalse(Files.exists(home.resolve("config/zakobakadsl/variables.txt")));
    }

    @Test
    void corruptStoredVariableFallsBackToInitializerWithoutInfiniteRetry() throws IOException {
        Path customState = home.resolve("custom").resolve("state.txt");
        Path customVars = customState.resolveSibling("variables.txt");
        Files.createDirectories(customVars.getParent());
        Files.writeString(customVars, """
            # ZakoBakADSL trigger state v1
            test.bsza|saved\tnot-a-valid-encoded-value
            test.bsza|brokenInt\ti:not_a_number
            """, StandardCharsets.UTF_8);

        AdslConfig customConfig = new AdslConfig(true, ZoneOffset.UTC, home, home.resolve("config.yml"),
            home.resolve("automation"), customState, 500, true, "", "", "world", 8, 60, true, true, false, 5, "");
        StateStore customStore = StateStore.open(customState, true);
        engine.close();
        engine = new SchedulerEngine(customConfig, clock, sink, states, executor, customStore);
        try {
            load("""
                storage val saved = 42
                storage val brokenInt = 9
                val invalidDate = Date("9999/" + "99/99")
                lifecycle(1h) {
                    if (saved == 42 && brokenInt == 9) -> { backupJob.commit() }
                }
                """);
            assertEquals("i:42", engine.variableSnapshot().get("test.bsza|saved"));
            assertEquals("i:9", engine.variableSnapshot().get("test.bsza|brokenInt"));
            engine.tick();
            engine.tick();
            assertEquals(1, sink.commits);
        } finally {
            customStore.close();
        }
    }

    @Test
    void idleVariableInitializesAfterServerStateBecomesAvailable() {
        load("""
            val initiallyIdle = idle
            lifecycle(1h) { if (initiallyIdle == now) -> { backupJob.commit() } }
            """);
        engine.tick();
        assertEquals(1, sink.commits);
    }

    @Test
    void variablesKeepDistinctDecimalAndSupportStringConversions() {
        load("""
            val integer = -1
            val decimal = 1.0
            val value = "number " + decimal
            val myDate = Date("2026-11-28")
            val myTime = Time("00:00:00")
            lifecycle(1h) {
                if (integer < 0 && decimal == 1.0 && myDate == date && myTime.is(time.hour, time.minute, time.second)) -> {
                    sendMessage.toAdmins(value)
                }
            }
            """);
        engine.tick();
        assertEquals("number 1.0", sink.adminMessages.get(0));
    }

    @Test
    void assigningConstantRejectsItsBlock() {
        var compiled = Fixtures.compile("""
            const val a = 1
            lifecycle(1h) {
                if (true) { a = 2 }
                if (true) { backupJob.commit() }
            }
            """);
        assertEquals(1, compiled.diagnostics().size());
        assertTrue(compiled.diagnostics().get(0).message().contains("const val"));
        engine.load(List.of(compiled.script()));
        engine.tick();
        assertEquals(1, sink.commits);
    }

    @Test
    void idleTracksEmptyTimeAndResetsOnPlayersOrUnknownState() {
        load("""
            lifecycle(1d) {
                if (idle.minute >= 1.5) { backupJob.commit() }
                if (idle.minute.roundOff == 2) { sendMessage.toAdmins("rounded") }
            }
            """);
        engine.tick();
        clock.advanceSeconds(90);
        engine.tick();
        assertEquals(1, sink.commits);
        assertEquals(1, sink.adminMessages.size());
        serverState.set(new ServerState(true, 1, true, true));
        engine.tick();
        serverState.set(new ServerState(true, 0, true, true));
        engine.tick();
        assertEquals(1, sink.commits);
        clock.advanceSeconds(90);
        engine.tick();
        assertEquals(2, sink.commits);
        serverState.set(ServerState.unavailable());
        engine.tick();
        serverState.set(new ServerState(true, 0, true, true));
        engine.tick();
        assertEquals(2, sink.commits);
    }

    @Test
    void whenPatternsMatchDatesAndTimes() {
        load("""
            lifecycle(1d) {
                when ("any/11/28") -> { backupJob.commit() }
                when ("*:any:00") -> { sendMessage.toAdmins("midnight") }
            }
            """);
        engine.tick();
        engine.tick();
        assertEquals(1, sink.commits);
        assertEquals(1, sink.adminMessages.size());
        clock.advanceDays(1);
        engine.tick();
        assertEquals(1, sink.commits);
        assertEquals(2, sink.adminMessages.size());
    }

    @Test
    void lifecycleResetsWhenThePeriodChanges() {
        load("""
            lifecycle(day) {
                cond { empty } -> backupJob.commit(now)
            }
            """);
        engine.tick();
        assertEquals(1, sink.commits);

        engine.tick();
        assertEquals(1, sink.commits);

        clock.advanceDays(1);
        engine.tick();
        assertEquals(2, sink.commits);
    }

    @Test
    void lifecycleHonoursDifferentPeriodBoundaries() {
        load("""
            lifecycle(hour) {
                cond { empty } -> backupJob.commit(now)
            }
            """);
        engine.tick();
        assertEquals(1, sink.commits);
        clock.advanceMinutes(30);
        engine.tick();
        assertEquals(1, sink.commits);
        clock.advanceMinutes(30);
        engine.tick();
        assertEquals(2, sink.commits);
    }

    @Test
    void catchesUpATimeConditionAfterAMissedCheck() {
        clock = MutableClock.utc("2026-11-28T20:00:04Z");
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("""
            lifecycle(day) {
                if (time.is("20:00:00")) -> {
                    backupJob.commit(now)
                }
            }
            """);
        engine.tick();
        assertEquals(1, sink.commits, "a check missed inside the period is caught up once");

        clock.advanceSeconds(1);
        engine.tick();
        assertEquals(1, sink.commits);

        // 第二天早上：目标时刻还没到，不应触发
        clock.advanceTo("2026-11-29T10:00:00Z");
        engine.tick();
        assertEquals(1, sink.commits);

        // 第二天 20:00 之后恢复：新周期内第一次求值，回补一次
        clock.advanceTo("2026-11-29T20:00:01Z");
        engine.tick();
        assertEquals(2, sink.commits);
    }

    @Test
    void catchUpCanBeDisabled() {
        AdslConfig noCatchUp = new AdslConfig(config.enabled(), config.zone(), config.home(), config.configFile(),
            config.directory(), config.stateFile(), config.tickMillis(), false, config.messagePrefix(),
            config.repository(), config.source(), config.guardMaxTriggers(), config.guardWindowSeconds(),
            config.guardSuspend(), config.persistenceEnabled(), config.hotReload(), config.hotReloadSeconds(),
            config.slpFallback());
        clock = MutableClock.utc("2026-11-28T20:00:04Z");
        store.close();
        store = StateStore.open(home.resolve("state2.txt"), true);
        engine = new SchedulerEngine(noCatchUp, clock, sink, states, executor, store);
        load("""
            lifecycle(day) {
                if (time.is("20:00:00")) -> {
                    backupJob.commit(now)
                }
            }
            """);
        engine.tick();
        assertEquals(0, sink.commits);
    }

    @Test
    void combinedConditionWaitsForServerState() {
        clock = MutableClock.utc("2026-11-28T20:00:04Z");
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("""
            lifecycle(day) {
                cond { time.is("20:00:00") && empty } -> backupJob.commit(now)
            }
            """);
        serverState.set(new ServerState(true, 2, true, true));
        engine.tick();
        assertEquals(0, sink.commits, "players are still online");

        serverState.set(new ServerState(true, 0, true, true));
        engine.tick();
        assertEquals(1, sink.commits);

        clock.advanceSeconds(1);
        engine.tick();
        assertEquals(1, sink.commits);
    }

    @Test
    void unavailableServerStateSkipsDependentConditions() {
        load("""
            lifecycle(day) {
                cond { empty } -> backupJob.commit(now)
            }
            """);
        serverState.set(ServerState.unavailable());
        engine.tick();
        assertEquals(0, sink.commits, "an unavailable state must never be treated as an empty server");

        serverState.set(new ServerState(true, 0, true, true));
        engine.tick();
        assertEquals(1, sink.commits);
    }

    @Test
    void triggersArePersistedAcrossRestarts() {
        load("""
            lifecycle(day) {
                cond { empty } -> backupJob.commit(now)
            }
            """);
        engine.tick();
        assertEquals(1, sink.commits);
        engine.close();
        store.close();

        StateStore reopened = StateStore.open(home.resolve("state.txt"), true);
        SchedulerEngine second = new SchedulerEngine(config, clock, sink, states, executor, reopened);
        try {
            second.load(List.of(Fixtures.script("""
                lifecycle(day) {
                    cond { empty } -> backupJob.commit(now)
                }
                """)));
            second.tick();
            assertEquals(1, sink.commits, "the same period must not fire again after a restart");
        } finally {
            second.close();
            reopened.close();
        }
        // tearDown 会再次关闭 engine/store，这里保持对象可用即可
        store = reopened;
    }

    // ------------------------------------------------------------------ event

    @Test
    void serverEmptyFiresOnlyOnTheEdge() {
        load("main { event(server.empty) -> backupJob.commit(now) }");
        serverState.set(new ServerState(true, 1, true, true));
        engine.tick();
        assertEquals(0, sink.commits);

        serverState.set(new ServerState(true, 0, true, true));
        engine.tick();
        assertEquals(1, sink.commits);

        engine.tick();
        assertEquals(1, sink.commits, "a stable empty server does not repeat the event");

        serverState.set(new ServerState(true, 3, true, true));
        engine.tick();
        serverState.set(new ServerState(true, 0, true, true));
        engine.tick();
        assertEquals(2, sink.commits);
    }

    @Test
    void serverStartedFiresOnceWhenTheWorldLoads() {
        load("main { event(server.started) -> sendMessage.toAdmins(now, \"ready\") }");
        serverState.set(new ServerState(true, 0, true, false));
        engine.tick();
        assertTrue(sink.adminMessages.isEmpty());

        serverState.set(new ServerState(true, 0, true, true));
        engine.tick();
        assertEquals(1, sink.adminMessages.size());

        engine.tick();
        assertEquals(1, sink.adminMessages.size());
    }

    @Test
    void hostServerEventsAreDispatchedImmediately() {
        load("main { event(server.empty) -> backupJob.commit(now) }");
        engine.onServerEvent(ServerEventType.SERVER_EMPTY);
        assertEquals(1, sink.commits);
    }

    @Test
    void backupEventsReachMatchingBlocks() {
        load("""
            main { event {
                backup.failed,
                backup.cancelled
            } -> sendMessage.toAdmins(now, "not finished") }
            """);
        engine.onBackupEvent(new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("t1"),
            BackupEvent.Kind.COMPLETED));
        assertTrue(sink.adminMessages.isEmpty());

        engine.onBackupEvent(new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("t2"),
            BackupEvent.Kind.FAILED));
        assertEquals(List.of("not finished"), sink.adminMessages);
    }

    @Test
    void eventChainGuardSuspendsRunawayBlocks() {
        config = Fixtures.withGuard(config, 3, 60);
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("main { event(backup.completed) -> backupJob.commit(now) }");

        for (int i = 0; i < 5; i++) {
            engine.onBackupEvent(new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("t" + i),
                BackupEvent.Kind.COMPLETED));
        }
        assertEquals(3, sink.commits, "the block is suspended after the configured limit");
    }

    // ------------------------------------------------------------------ 其他

    @Test
    void reloadKeepsIntervalProgressAndTriggerRecords() {
        load("""
            main { interval(1h) -> backupJob.commit(now) }
            lifecycle(day) {
                cond { empty } -> sendMessage.toAdmins(now, "daily")
            }
            """);
        engine.tick();
        assertEquals(1, sink.adminMessages.size());

        clock.advanceMinutes(30);
        engine.load(List.of(Fixtures.script("""
            main { interval(1h) -> backupJob.commit(now) }
            lifecycle(day) {
                cond { empty } -> sendMessage.toAdmins(now, "daily edited")
            }
            """)));

        // 已触发的条件不会因为重载再次触发
        engine.tick();
        assertEquals(1, sink.adminMessages.size());

        // interval 从未重置：再等 30 分钟仍然触发
        clock.advanceMinutes(30);
        engine.tick();
        assertEquals(1, sink.commits);
    }

    @Test
    void messagePrefixIsApplied() {
        config = new AdslConfig(true, config.zone(), config.home(), config.configFile(), config.directory(),
            config.stateFile(), config.tickMillis(), config.catchUp(), "[Auto] ", config.repository(),
            config.source(), config.guardMaxTriggers(), config.guardWindowSeconds(), config.guardSuspend(),
            config.persistenceEnabled(), config.hotReload(), config.hotReloadSeconds(), config.slpFallback());
        clock = MutableClock.utc("2026-11-28T23:59:59Z");
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("main { cron { \"0 0 0 * * *\" } -> sendMessage.toPlayers(now, \"hi\") }");
        clock.advanceSeconds(1);
        engine.tick();
        assertEquals(List.of("[Auto] hi"), sink.playerMessages);
    }

    @Test
    void triggerStateIsPrunedWhenScriptsDisappear() {
        load("""
            lifecycle(day) {
                cond { empty } -> backupJob.commit(now)
            }
            """);
        engine.tick();
        assertTrue(engine.isTriggered("test.bsza", 0, 0));

        engine.load(List.of());
        assertFalse(engine.isTriggered("test.bsza", 0, 0));
    }

    @Test
    void pausesSchedulingWhenTheHostSessionEnds() {
        var healthy = new java.util.concurrent.atomic.AtomicBoolean(true);
        ServerStateService live = new ServerStateService();
        live.attachPort("test", () -> {
            if (!healthy.get()) throw new IllegalStateException("the host session has ended");
            return new ServerState(true, 0, true, true);
        });
        SchedulerEngine session = new SchedulerEngine(config, clock, sink, live, executor, store);
        try {
            session.load(List.of(Fixtures.script("main { interval(1m) -> backupJob.commit(now) }")));
            session.tick();
            clock.advanceMinutes(1);
            session.tick();
            assertEquals(1, sink.commits);

            // 世界卸载后宿主上下文会拒绝查询：连续失败达到阈值即暂停派发
            healthy.set(false);
            for (int i = 0; i < 31; i++) {
                clock.advanceSeconds(5);
                session.tick();
            }
            int beforePause = sink.commits;
            clock.advanceMinutes(10);
            session.tick();
            assertEquals(beforePause, sink.commits, "a paused session must not dispatch actions");

            // 新会话恢复查询后继续工作，期间错过的间隔合并为一次
            healthy.set(true);
            session.tick();
            clock.advanceSeconds(1);
            session.tick();
            assertEquals(beforePause + 1, sink.commits);
        } finally {
            session.close();
        }
    }

    @Test
    void engineUsesTheInjectedClockOnly() {
        engine.tick();
        long observed = engine.lastTickEpochMillis();
        assertEquals(clock.instant().toEpochMilli(), observed);
        assertTrue(Clock.systemUTC().instant().toEpochMilli() > observed);
    }

    @Test
    void ignoresEntrypointsAfterClose() {
        load("""
            main {
                event(server.empty) -> backupJob.commit(now)
                event(backup.failed) -> sendMessage.toAdmins(now, "failed")
            }
            lifecycle(day) {
                cond { empty } -> sendMessage.toPlayers(now, "daily")
            }
            """);
        engine.close();

        engine.tick();
        engine.onServerEvent(ServerEventType.SERVER_EMPTY);
        engine.onBackupEvent(new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("t-closed"),
            BackupEvent.Kind.FAILED));

        assertEquals(0, sink.commits);
        assertTrue(sink.adminMessages.isEmpty());
        assertTrue(sink.playerMessages.isEmpty());
        assertTrue(executor.registered.isEmpty());
    }

    @Test
    void delayedActionDeferredDuringSessionLossPreservesRecordAndRunsWhenResumed() {
        config = Fixtures.withPersistence(config, true);
        executor.runImmediately = false;
        AtomicBoolean healthy = new AtomicBoolean(true);
        ServerStateService live = new ServerStateService();
        live.attachPort("test", () -> {
            if (!healthy.get()) throw new IllegalStateException("session ended");
            return new ServerState(true, 0, true, true);
        });
        engine.close();
        engine = new SchedulerEngine(config, clock, sink, live, executor, store);
        load("lifecycle(day) { if (true) -> { backupJob.commit(30s) } }");
        engine.tick();
        assertEquals(1, executor.registered.size());
        assertTrue(store.snapshot().keySet().stream().anyMatch(k -> k.startsWith("action|")));

        // 进入会话丢失状态
        healthy.set(false);
        for (int i = 0; i < 31; i++) {
            clock.advanceSeconds(1);
            engine.tick();
        }
        assertTrue(live.sessionLost());

        // 到点触发延迟回调：不得向失效会话提交，也不得删除持久化记录
        executor.registered.get(0).action().run();
        assertEquals(0, sink.commits);
        assertTrue(store.snapshot().keySet().stream().anyMatch(k -> k.startsWith("action|")));

        // 会话恢复后自动补发并清理持久化记录
        executor.runImmediately = true;
        healthy.set(true);
        engine.tick();
        assertEquals(1, sink.commits);
        assertFalse(store.snapshot().keySet().stream().anyMatch(k -> k.startsWith("action|")));
    }

    @Test
    void delayedActionRejectedByStoppingExecutorRemainsPersistedForNextStart() {
        config = Fixtures.withPersistence(config, true);
        ThreadedDelayedExecutor stoppingExecutor = new ThreadedDelayedExecutor("test-delayed");
        stoppingExecutor.close();
        assertFalse(stoppingExecutor.trySchedule(100L, () -> {}));

        engine.close();
        engine = new SchedulerEngine(config, clock, sink, states, stoppingExecutor, store);
        load("lifecycle(day) { if (true) -> { backupJob.commit(30s) } }");
        engine.tick();
        assertEquals(0, sink.commits);
        assertTrue(store.snapshot().keySet().stream().anyMatch(k -> k.startsWith("action|")));
        engine.close();
        store.close();

        // 下一次启动时恢复该未执行的延迟动作
        store = StateStore.open(home.resolve("state.txt"), true);
        clock.advanceSeconds(35);
        executor.clear();
        executor.runImmediately = true;
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("lifecycle(day) { if (true) -> { backupJob.commit(30s) } }");
        assertEquals(1, sink.commits);
        assertFalse(store.snapshot().keySet().stream().anyMatch(k -> k.startsWith("action|")));
    }

    @Test
    void backwardClockJumpDoesNotStallHotReloadOrLockChainGuard() {
        AdslConfig guardConfig = new AdslConfig(true, ZoneOffset.UTC, home, config.configFile(), config.directory(),
            config.stateFile(), 500, true, "", "", "world", 2, 60, false, true, true, 5, "");
        engine.close();
        engine = new SchedulerEngine(guardConfig, clock, sink, states, executor, store);
        AtomicInteger reloads = new AtomicInteger();
        engine.setHotReload(5, reloads::incrementAndGet);
        load("""
            main {
                interval(10s) -> sendMessage.toAdmins(now, "tick")
                event(backup.completed) -> backupJob.commit(now)
            }
            """);

        // 先在较晚时间运行：记录事件窗口与热重载下次检查时刻
        clock.advanceSeconds(10);
        engine.tick();
        assertEquals(1, reloads.get());
        engine.onBackupEvent(new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("b1"),
            BackupEvent.Kind.COMPLETED));
        engine.onBackupEvent(new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("b2"),
            BackupEvent.Kind.COMPLETED));
        assertEquals(2, sink.commits);

        // 时钟回拨两小时：热重载应在 5 秒内恢复检查，事件保护窗口也不得被未来时间戳锁死
        clock.advance(Duration.ofHours(-2));
        engine.tick();
        clock.advanceSeconds(5);
        engine.tick();
        assertEquals(2, reloads.get(), "hot reload must not stall after a backward clock jump");

        AdslConfig suspendGuardConfig = Fixtures.withGuard(guardConfig, 3, 60);
        suspendGuardConfig = new AdslConfig(true, ZoneOffset.UTC, home, config.configFile(), config.directory(),
            config.stateFile(), 500, true, "", "", "world", 3, 60, true, true, false, 5, "");
        SchedulerEngine guarded = new SchedulerEngine(suspendGuardConfig, clock, sink, states, executor, store);
        try {
            guarded.load(List.of(Fixtures.script("main { event(backup.completed) -> backupJob.commit(now) }")));
            guarded.onBackupEvent(new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("g1"),
                BackupEvent.Kind.COMPLETED));
            guarded.onBackupEvent(new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("g2"),
                BackupEvent.Kind.COMPLETED));
            clock.advance(Duration.ofHours(-1));
            guarded.onBackupEvent(new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("g3"),
                BackupEvent.Kind.COMPLETED));
            guarded.onBackupEvent(new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("g4"),
                BackupEvent.Kind.COMPLETED));
            assertEquals(6, sink.commits, "future timestamps before backward jump must be pruned from ChainGuard");
        } finally {
            guarded.close();
        }
    }

    @Test
    void prunesStaleIntervalAndVariableKeysWhenScriptsOrDeclarationsDisappear() {
        config = Fixtures.withPersistence(config, true);
        executor.runImmediately = false;
        engine.close();
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("""
            storage val keepVar = 1
            storage val dropVar = 2
            main { interval(1m) -> sendMessage.toAdmins(now, "periodic") }
            lifecycle(day) { if (true) -> { backupJob.commit(30s) } }
            """);
        clock.advanceMinutes(1);
        engine.tick();
        assertTrue(store.get("int|test.bsza|0").isPresent());
        assertTrue(store.snapshot().keySet().stream().anyMatch(k -> k.startsWith("action|")));
        assertTrue(engine.variableSnapshot().containsKey("test.bsza|keepVar"));
        assertTrue(engine.variableSnapshot().containsKey("test.bsza|dropVar"));

        // 重载脚本：删除 interval 与 dropVar，保留 keepVar；未到期的 action| 仍须保留
        load("""
            storage val keepVar = 1
            lifecycle(day) { if (true) -> { backupJob.commit(30s) } }
            """);
        assertTrue(store.get("int|test.bsza|0").isEmpty());
        assertTrue(store.snapshot().keySet().stream().anyMatch(k -> k.startsWith("action|")));
        assertTrue(engine.variableSnapshot().containsKey("test.bsza|keepVar"));
        assertFalse(engine.variableSnapshot().containsKey("test.bsza|dropVar"));

        // 全部脚本删除后，interval / cond / storage 变量都应被清理
        engine.load(List.of());
        assertTrue(engine.variableSnapshot().isEmpty());
    }

    @Test
    void dstAutumnFallbackFiresSubDayArrowLifecycleOncePerActualHour() {
        ZoneId newYork = ZoneId.of("America/New_York");
        // 2026-11-01 05:10Z = 01:10-04:00 (EDT), 06:10Z = 01:10-05:00 (EST)
        clock = new MutableClock(Instant.parse("2026-11-01T05:10:00Z"), newYork);
        AdslConfig nyConfig = Fixtures.withPersistence(Fixtures.config(newYork, home), true);
        engine.close();
        engine = new SchedulerEngine(nyConfig, clock, sink, states, executor, store);
        load("""
            lifecycle(hour) {
                if (true) -> { backupJob.commit() }
            }
            lifecycle(min) {
                if (true) -> { sendMessage.toAdmins("min") }
            }
            lifecycle(sec) {
                if (true) -> { sendMessage.toPlayers("sec") }
            }
            """);

        // 第一个 01:10:00（EDT -04:00）
        engine.tick();
        engine.tick();
        assertEquals(1, sink.commits);
        assertEquals(1, sink.adminMessages.size());
        assertEquals(1, sink.playerMessages.size());

        // 同一小时内 01:40:00（EDT -04:00）：hour 不重发，min/sec 进入新分秒
        clock.advanceMinutes(30);
        engine.tick();
        assertEquals(1, sink.commits);

        // 回拨进入重复的第二个 01:10:00（EST -05:00，即 05:10Z 之后整 1 小时 = 06:10Z）
        clock.set(Instant.parse("2026-11-01T06:10:00Z"));
        engine.tick();
        engine.tick();
        assertEquals(2, sink.commits, "repeated DST hour must have a distinct period key and fire once");
        assertEquals(3, sink.adminMessages.size(), "repeated 01:10 in -05:00 must not collide with 01:10 in -04:00");
        assertEquals(3, sink.playerMessages.size(), "repeated 01:10:00 in -05:00 must not collide with 01:10:00 in -04:00");
    }

    @Test
    void ifElifElseWithTimeIsAndWhenCatchUpIndependently() {
        serverState.set(new ServerState(true, 1, true, true));
        load("""
            lifecycle(day) {
                if (time.is("00:05:00")) -> { sendMessage.toAdmins("morning") }
                elif (time.is("00:15:00")) -> { sendMessage.toAdmins("quarter") }
                elif (empty) -> { sendMessage.toAdmins("empty") }
                when ("00:25:00") -> { sendMessage.toAdmins("when-catchup") }
            }
            """);

        // 00:06:00 错过 00:05:00：if 分支回补触发一次，后续分支不触发
        clock.advanceMinutes(6);
        engine.tick();
        assertEquals(List.of("morning"), sink.adminMessages);

        // 00:16:00 错过 00:15:00：if 分支已触发不再占住链，elif(time.is("00:15:00")) 回补触发一次
        clock.advanceMinutes(10);
        engine.tick();
        assertEquals(List.of("morning", "quarter"), sink.adminMessages);

        // 00:20:00 空服：前两个时间分支均已触发且当前时刻不匹配，elif(empty) 正常触发
        clock.advanceMinutes(4);
        serverState.set(new ServerState(true, 0, true, true));
        engine.tick();
        assertEquals(List.of("morning", "quarter", "empty"), sink.adminMessages);

        // 00:26:00 错过 00:25:00：when("00:25:00") 同样支持回补触发
        clock.advanceMinutes(6);
        engine.tick();
        assertEquals(List.of("morning", "quarter", "empty", "when-catchup"), sink.adminMessages);
    }

    @Test
    void guardedEventsBooleanStorageAndArithmeticCounterWorkEndToEnd() {
        config = Fixtures.withPersistence(config, true);
        engine.close();
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("""
            const val threshold = 3
            storage val failCount = 0
            storage val notified = false
            main {
                event(backup.failed) if (!notified) -> {
                    failCount = failCount + 1
                }
                event(backup.failed) if (failCount >= threshold && !notified) -> {
                    notified = true
                    sendMessage.toAdmins("failed=" + failCount + ", notified=" + notified)
                }
                event(backup.completed) if (failCount > 0) -> {
                    failCount = 0
                    notified = false
                }
            }
            """);
        engine.tick();
        var failed = new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("f1"), BackupEvent.Kind.FAILED);
        engine.onBackupEvent(failed);
        engine.onBackupEvent(failed);
        assertTrue(sink.adminMessages.isEmpty());
        engine.onBackupEvent(failed);
        assertEquals(List.of("failed=3, notified=true"), sink.adminMessages);
        engine.onBackupEvent(failed);
        assertEquals(1, sink.adminMessages.size(), "notified=true must guard against repeated alerts");

        // 重启后 Boolean storage 变量应保持 true
        engine.close();
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("""
            storage val notified = false
            lifecycle(1h) { if (notified) -> { backupJob.commit() } }
            """);
        engine.tick();
        assertEquals(1, sink.commits);
    }

    @Test
    void cancelsDelayedActionsOnPlayerOnlineAndScriptRemoval() {
        config = Fixtures.withPersistence(config, true);
        executor.runImmediately = false;
        engine.close();
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("""
            lifecycle(day) {
                if (empty) -> { backupJob.commit(30s) }
            }
            """);
        // 空服触发 30s 延迟备份
        engine.tick();
        assertEquals(1, executor.registered.size());
        assertEquals(1, engine.statusSnapshot().pendingActions().size());
        assertTrue(store.snapshot().keySet().stream().anyMatch(k -> k.startsWith("action|")));

        // 倒计时期间有玩家上线：自动取消该空服延迟任务并清除持久化记录
        serverState.set(new ServerState(true, 1, true, true));
        engine.tick();
        assertTrue(executor.registered.get(0).isCancelled());
        assertTrue(engine.statusSnapshot().pendingActions().isEmpty());
        assertFalse(store.snapshot().keySet().stream().anyMatch(k -> k.startsWith("action|")));
        executor.runPending();
        assertEquals(0, sink.commits);

        // 脚本被删除时，取消其尚未执行的延迟动作
        executor.clear();
        load("""
            main { interval(1m) -> backupJob.commit(30s) }
            """);
        clock.advanceMinutes(1);
        engine.tick();
        assertEquals(1, executor.registered.size());
        assertEquals(1, engine.statusSnapshot().pendingActions().size());
        engine.load(List.of());
        assertTrue(executor.registered.get(0).isCancelled());
        assertTrue(engine.statusSnapshot().pendingActions().isEmpty());
        executor.runPending();
        assertEquals(0, sink.commits);
    }

    @Test
    void hotReloadsSafeConfigAndExposesStatusSnapshot() {
        executor.runImmediately = false;
        load("""
            val counter = 1
            main {
                cron("0 0 4 * * *") -> backupJob.commit()
                interval(5m) -> sendMessage.toAdmins(30s, "ping")
                event(backup.completed) -> backupJob.commit()
            }
            """);
        engine.recordDiagnostics(List.of());
        clock.advanceMinutes(5);
        engine.tick();

        // 热更新 messagePrefix 和 guardMaxTriggers
        AdslConfig updated = new AdslConfig(true, ZoneOffset.UTC, home, config.configFile(), config.directory(),
            config.stateFile(), 500, false, "[Hot] ", "", "world", 1, 60, true, false, true, 10, "");
        engine.updateConfig(updated);

        // 触发事件两次使 ChainGuard 挂起该事件块
        var completed = new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("c1"),
            BackupEvent.Kind.COMPLETED);
        engine.onBackupEvent(completed);
        engine.onBackupEvent(completed);

        SchedulerEngine.StatusSnapshot snapshot = engine.statusSnapshot();
        assertFalse(snapshot.paused());
        assertFalse(snapshot.closed());
        assertEquals(1, snapshot.crons().size());
        assertEquals(1, snapshot.intervals().size());
        assertEquals(1, snapshot.pendingActions().size());
        assertEquals(1, snapshot.suspendedEvents().size());
        assertEquals("1", snapshot.variables().get("test.bsza").get("counter"));
        String report = snapshot.formatReport();
        assertTrue(report.contains("Crons (1)"));
        assertTrue(report.contains("Pending Actions (1)"));
        assertTrue(report.contains("Suspended Events (1)"));

        // 执行已排队的延迟消息：应使用热更新后的 [Hot] 前缀
        executor.runPending();
        assertEquals(List.of("[Hot] ping"), sink.adminMessages);
    }

    @Test
    void intervalAfterAndNextOptionsControlInitialExecution() {
        load("""
            main {
                interval(1h, next = false) -> sendMessage.toAdmins("immediate")
                interval(1h, next = true) -> sendMessage.toAdmins("next-only")
                interval(1h, after = 5m) -> sendMessage.toAdmins("after-5m")
            }
            """);
        // 注册当刻：next=false 立即触发；after=5m 和 next=true 不触发
        engine.tick();
        assertEquals(List.of("immediate"), sink.adminMessages);

        clock.advanceMinutes(5);
        engine.tick();
        assertEquals(List.of("immediate", "after-5m"), sink.adminMessages);

        clock.advanceMinutes(55);
        engine.tick();
        assertEquals(List.of("immediate", "after-5m", "immediate", "next-only"), sink.adminMessages);
    }

    @Test
    void cronAndIntervalGuardsAndCooldownsAndSteadyStateSustainWork() {
        config = Fixtures.withPersistence(config, true);
        engine.close();
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        serverState.set(new ServerState(true, 0, true, true));

        load("""
            storage val failCount = 0
            main {
                cron("0 * * * * *") if (!empty) -> sendMessage.toAdmins("cron-guarded")
                interval(1m, next = false) if (onlines >= 2) cooldown(5m) -> sendMessage.toAdmins("int-cd")
                event(server.empty) cooldown(10m) -> sendMessage.toAdmins("evt-cd")
                event(backup.failed) -> failCount += 1
            }
            lifecycle(day) {
                if (onlines >= 3) in 2m -> { sendMessage.toAdmins("sustained") }
            }
            """);
        // 当前空服：cron guard 阻止触发，interval guard 阻止触发，sustained 未满足
        clock.advanceMinutes(1);
        engine.tick();
        assertTrue(sink.adminMessages.isEmpty());

        // 在线人数变为 3（00:01）：interval guard 通过并进入 5m 冷却，sustained 开始计时
        serverState.set(new ServerState(true, 3, true, true));
        clock.advanceMinutes(1);
        engine.tick();
        assertEquals(List.of("cron-guarded", "int-cd"), sink.adminMessages);

        // 在线人数短暂跌落至 1（00:02）：重置 sustained 计时；int-cd 仍在 5m 冷却中；cron(!empty) 正常再次触发
        serverState.set(new ServerState(true, 1, true, true));
        clock.advanceMinutes(1);
        engine.tick();
        assertEquals(List.of("cron-guarded", "int-cd", "cron-guarded"), sink.adminMessages);

        // 恢复 3 人（00:03）-> 持续到 00:05 满 2 分钟：sustained 终于触发
        serverState.set(new ServerState(true, 3, true, true));
        clock.advanceMinutes(1);
        engine.tick();
        assertFalse(sink.adminMessages.contains("sustained"));
        clock.advanceMinutes(1);
        engine.tick();
        assertFalse(sink.adminMessages.contains("sustained"));
        clock.advanceMinutes(1);
        engine.tick();
        assertTrue(sink.adminMessages.contains("sustained"));

        // 事件冷却测试：两次 server.empty 在 10m 内只触发一次
        engine.onServerEvent(ServerEventType.SERVER_EMPTY);
        engine.onServerEvent(ServerEventType.SERVER_EMPTY);
        assertEquals(1, sink.adminMessages.stream().filter("evt-cd"::equals).count());

        // 单行复合赋值
        engine.onBackupEvent(new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("f1"),
            BackupEvent.Kind.FAILED));
        assertEquals("i:1", engine.variableSnapshot().get("test.bsza|failCount"));
    }

    @Test
    void actionBlockIfDynamicDelayBackupBuiltinsAndCondBlockWorkEndToEnd() {
        executor.runImmediately = false;
        serverState.set(new ServerState(true, 2, true, true));
        load("""
            main {
                cron("0 0 4 * * *") -> {
                    if (!empty) {
                        sendMessage.toPlayers("backup soon: online=${onlines}")
                    }
                    backupJob.commit(empty ? now : 1m)
                }
            }
            lifecycle(1h) {
                cond {
                    val minUptime = 5m
                    if (server.uptime < minUptime) {
                        return false
                    }
                    return !backup.running && backup.sinceLast >= 5m
                } -> sendMessage.toAdmins("ready")
            }
            """);

        // 00:00 ~ 00:05：server.uptime 未满 5m，cond 块返回 false
        engine.tick();
        executor.runPending();
        assertTrue(sink.adminMessages.isEmpty());

        // 推进到 00:10：uptime 达 10m，cond 块返回 true
        clock.advanceMinutes(10);
        engine.tick();
        executor.runPending();
        assertEquals(List.of("ready"), sink.adminMessages);

        // 备份开始期间 backup.running=true，再等 1 小时后因正在备份而不触发
        engine.onBackupEvent(new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("b1"),
            BackupEvent.Kind.STARTED));
        clock.advanceMinutes(60);
        engine.tick();
        executor.runPending();
        assertEquals(1, sink.adminMessages.size());

        // 备份完成：sinceLast 重置，再经过 5m 后可再次满足 cond
        engine.onBackupEvent(new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("b1"),
            BackupEvent.Kind.COMPLETED));
        clock.advanceMinutes(60);
        engine.tick();
        executor.runPending();
        assertEquals(2, sink.adminMessages.size());

        // 到达次日 04:00:00：有人在线时应发送玩家消息且 backupJob.commit 使用 1m (60000ms) 动态延迟（同时新 1h 周期内 cond 也会再次就绪）
        executor.clear();
        clock.set(Instant.parse("2026-11-29T04:00:00Z"));
        engine.tick();
        assertEquals(List.of(0L, 60_000L, 0L), executor.delays());
        executor.runPending();
        assertEquals(List.of("backup soon: online=2"), sink.playerMessages);
        assertEquals(1, sink.commits);
    }

    @Test
    void backupLastResultAndFailStreakTrackEventsAndPersistAcrossRestart() {
        config = Fixtures.withPersistence(config, true);
        engine.close();
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        load("""
            lifecycle(1h) {
                if (backup.lastResult == "none" && backup.failStreak == 0) -> { sendMessage.toAdmins("initial") }
                if (backup.lastResult == "failed" && backup.failStreak == 2) -> { sendMessage.toAdmins("two-fails") }
                if (backup.lastResult == "cancelled" && backup.failStreak == 2) -> { sendMessage.toAdmins("still-two") }
                if (backup.lastResult == "completed" && backup.failStreak == 0) -> { sendMessage.toAdmins("recovered") }
            }
            """);
        engine.tick();
        assertEquals(List.of("initial"), sink.adminMessages);

        engine.onBackupEvent(new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("b1"), BackupEvent.Kind.FAILED));
        engine.onBackupEvent(new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("b2"), BackupEvent.Kind.FAILED));
        engine.tick();
        assertEquals(List.of("initial", "two-fails"), sink.adminMessages);

        engine.onBackupEvent(new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("b3"), BackupEvent.Kind.CANCELLED));
        engine.tick();
        assertEquals(List.of("initial", "two-fails", "still-two"), sink.adminMessages);

        // 重启后恢复 lastResult="cancelled" 和 failStreak=2
        engine.close();
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        clock.advanceMinutes(60);
        load("""
            lifecycle(1h) {
                if (backup.lastResult == "cancelled" && backup.failStreak == 2) -> { sendMessage.toAdmins("restarted-two") }
                if (backup.lastResult == "completed" && backup.failStreak == 0) -> { sendMessage.toAdmins("recovered") }
            }
            """);
        engine.tick();
        assertEquals(List.of("initial", "two-fails", "still-two", "restarted-two"), sink.adminMessages);

        engine.onBackupEvent(new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("b4"), BackupEvent.Kind.COMPLETED));
        engine.tick();
        assertEquals(List.of("initial", "two-fails", "still-two", "restarted-two", "recovered"), sink.adminMessages);
    }

    @Test
    void scheduleCancelPendingAndCancelAllPendingCancelQueuedDelayedActions() {
        config = Fixtures.withPersistence(config, true);
        executor.runImmediately = false;
        engine.close();
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);

        var resA = io.github.wjiangzhi.zakobakadsl.script.ScriptCompiler.compile("a.bsza", home.resolve("a.bsza"), """
            main {
                interval(1m, next = false) -> backupJob.commit(30s)
                event(server.occupied) -> schedule.cancelPending()
            }
            """);
        assertTrue(resA.diagnostics().isEmpty());
        var resB = io.github.wjiangzhi.zakobakadsl.script.ScriptCompiler.compile("b.bsza", home.resolve("b.bsza"), """
            main {
                interval(1m, next = false) -> sendMessage.toAdmins(30s, "from-b")
                event(backup.cancelled) -> schedule.cancelAllPending()
            }
            """);
        assertTrue(resB.diagnostics().isEmpty());
        engine.load(List.of(resA.script(), resB.script()));
        engine.tick();
        assertEquals(2, executor.registered.size());
        assertEquals(2, engine.statusSnapshot().pendingActions().size());

        // schedule.cancelPending() 仅取消所属脚本 a.bsza 的延迟动作，保留 b.bsza 的延迟动作
        engine.onServerEvent(ServerEventType.SERVER_OCCUPIED);
        executor.runPending();
        assertEquals(0, sink.commits);
        assertEquals(List.of("from-b"), sink.adminMessages);
        assertTrue(engine.statusSnapshot().pendingActions().isEmpty());
        assertFalse(store.snapshot().keySet().stream().anyMatch(k -> k.startsWith("action|")));

        // 下一周期两边重新排队后，schedule.cancelAllPending() 取消所有脚本的延迟动作
        executor.clear();
        sink.adminMessages.clear();
        clock.advanceMinutes(1);
        engine.tick();
        assertEquals(2, executor.registered.size());
        engine.onBackupEvent(new BackupEvent(new io.github.zct_studio.barusikozako.api.TaskId("c1"),
            BackupEvent.Kind.CANCELLED));
        executor.runPending();
        assertEquals(0, sink.commits);
        assertTrue(sink.adminMessages.isEmpty());
        assertTrue(engine.statusSnapshot().pendingActions().isEmpty());
        assertFalse(store.snapshot().keySet().stream().anyMatch(k -> k.startsWith("action|")));
    }
}
