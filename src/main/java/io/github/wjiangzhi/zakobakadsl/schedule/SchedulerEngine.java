// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.schedule;

import io.github.wjiangzhi.zakobakadsl.config.AdslConfig;
import io.github.wjiangzhi.zakobakadsl.diag.Diagnostic;
import io.github.wjiangzhi.zakobakadsl.diag.Pos;
import io.github.wjiangzhi.zakobakadsl.model.ActionKind;
import io.github.wjiangzhi.zakobakadsl.host.ActionSink;
import io.github.wjiangzhi.zakobakadsl.host.BackupEvent;
import io.github.wjiangzhi.zakobakadsl.host.ServerStateService;
import io.github.wjiangzhi.zakobakadsl.lang.eval.EvalContext;
import io.github.wjiangzhi.zakobakadsl.lang.eval.EvalException;
import io.github.wjiangzhi.zakobakadsl.lang.eval.Evaluator;
import io.github.wjiangzhi.zakobakadsl.lang.eval.Value;
import io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes;
import io.github.wjiangzhi.zakobakadsl.model.ActionCall;
import io.github.wjiangzhi.zakobakadsl.model.CompiledScript;
import io.github.wjiangzhi.zakobakadsl.model.ConditionSpec;
import io.github.wjiangzhi.zakobakadsl.model.CronSpec;
import io.github.wjiangzhi.zakobakadsl.model.EventSpec;
import io.github.wjiangzhi.zakobakadsl.model.IntervalSpec;
import io.github.wjiangzhi.zakobakadsl.model.LifecycleSpec;
import io.github.wjiangzhi.zakobakadsl.model.ServerEventType;
import io.github.wjiangzhi.zakobakadsl.model.ServerState;
import io.github.wjiangzhi.zakobakadsl.persist.StateStore;
import io.github.wjiangzhi.zakobakadsl.util.Log;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 调度引擎。
 *
 * <p>不依赖 Minecraft Tick：由独立的调度线程按固定间隔调用 {@link #tick()}，
 * 服务器暂停、卡顿或无人时仍然维护时间与任务状态。所有状态修改都在同一个锁内完成，
 * 因此“检查条件、登记动作、标记已触发”对同一个条件具备原子性。
 *
 * <p>延迟动作统一交给 {@link DelayedExecutor}，不阻塞调度线程；生命周期切换只重置
 * 触发状态，不会取消已经登记的延迟动作。
 */
public final class SchedulerEngine implements AutoCloseable {
    private static final String CONDITION_PREFIX = "cond|";
    private static final String INTERVAL_PREFIX = "int|";
    private static final String ACTION_PREFIX = "action|";
    private static final String COOLDOWN_PREFIX = "cd|";
    private static final String LAST_BACKUP_KEY = "meta|lastBackupCompleted";
    private static final String LAST_BACKUP_RESULT_KEY = "meta|lastBackupResult";
    private static final String BACKUP_FAIL_STREAK_KEY = "meta|backupFailStreak";
    private static final long STATE_FLUSH_MILLIS = 5_000L;

    private AdslConfig config;
    private final ZoneId zone;
    private final Clock clock;
    private final Instant runStart;
    private final ActionSink actions;
    private final ServerStateService serverState;
    private final DelayedExecutor delayed;
    private final StateStore stateStore;
    private final Evaluator evaluator = new Evaluator();
    private final StateStore variableStore;
    private final Map<String, Map<String, Value>> scriptVariables = new HashMap<>();
    private final Map<String, Set<String>> storedVariables = new HashMap<>();
    private final Map<String, CompiledScript> pendingVariables = new HashMap<>();

    private final Map<String, String> firedConditions = new HashMap<>();
    private final Map<String, Long> lastCooldownAt = new HashMap<>();
    private final Map<String, Instant> conditionTrueSince = new HashMap<>();
    private final List<CronRule> cronRules = new ArrayList<>();
    private final List<IntervalRule> intervalRules = new ArrayList<>();
    private final List<LifecycleRule> lifecycleRules = new ArrayList<>();
    private final List<EventRule> eventRules = new ArrayList<>();
    private final List<ScheduledEntry> scheduledActions = new ArrayList<>();
    private final List<Runnable> deferredActions = new ArrayList<>();
    private final Set<String> deferredKeys = new HashSet<>();
    private List<Diagnostic> lastDiagnostics = List.of();

    private Instant emptySince;
    private ServerState latestState = ServerState.unavailable();
    private boolean closed;
    private boolean restoredActions;
    private boolean loadedLastBackup;
    private int activeBackups;
    private Instant lastBackupCompletedAt;
    private String lastBackupResult = "none";
    private int backupFailStreak;
    private long nextActionId;
    private boolean startedDispatched;
    private boolean paused;
    private boolean stateNoticeLogged;
    private String stateNoticeSource = "";
    private int hotReloadSeconds;
    private long nextReloadCheckAt;
    private Runnable hotReload = () -> {};
    private boolean hasTicked;
    private long lastTickEpochMillis;

    public SchedulerEngine(AdslConfig config, Clock clock, ActionSink actions, ServerStateService serverState,
                           DelayedExecutor delayed, StateStore stateStore) {
        this.config = config;
        this.zone = config.zone();
        this.clock = clock;
        this.runStart = clock.instant();
        this.actions = actions;
        this.serverState = serverState;
        this.delayed = delayed;
        this.stateStore = stateStore;
        this.variableStore = StateStore.open(variablesFile(config), config.persistenceEnabled());
    }

    private static Path variablesFile(AdslConfig config) {
        Path stateFile = config.stateFile();
        if (stateFile != null) {
            Path parent = stateFile.getParent();
            if (parent != null) return parent.resolve("variables.txt");
            if (config.home() != null) return config.home().resolve("variables.txt");
            return stateFile.resolveSibling("variables.txt");
        }
        return config.home().resolve("config/zakobakadsl/variables.txt");
    }

    /** 启用热重载：每隔若干秒调用一次检查钩子。 */
    public synchronized void setHotReload(int intervalSeconds, Runnable check) {
        this.hotReloadSeconds = Math.max(0, intervalSeconds);
        this.hotReload = check == null ? () -> {} : check;
        this.nextReloadCheckAt = clock.instant().toEpochMilli() + this.hotReloadSeconds * 1000L;
    }

    // ------------------------------------------------------------------ 注册

    /**
     * 注册（或重新注册）全部脚本。
     *
     * <p>重新注册保留固定间隔的下一次触发时刻与触发记录：修改脚本不会让 interval 重新计时，
     * 也不会让当天已经触发过的条件再次触发。
     */
    public synchronized void load(List<CompiledScript> scripts) {
        if (closed) return;
        Instant now = clock.instant();
        if (!loadedLastBackup) {
            loadedLastBackup = true;
            stateStore.get(LAST_BACKUP_KEY).map(SchedulerEngine::parseInstant)
                .ifPresent(instant -> lastBackupCompletedAt = instant);
            stateStore.get(LAST_BACKUP_RESULT_KEY)
                .filter(v -> v.equals("none") || v.equals("completed") || v.equals("failed") || v.equals("cancelled"))
                .ifPresent(v -> lastBackupResult = v);
            stateStore.get(BACKUP_FAIL_STREAK_KEY).map(SchedulerEngine::parseLongOrNull)
                .filter(v -> v >= 0L && v <= Integer.MAX_VALUE)
                .ifPresent(v -> backupFailStreak = v.intValue());
        }
        Map<String, Instant> previousIntervals = new HashMap<>();
        for (IntervalRule rule : intervalRules) previousIntervals.put(rule.stateKey, rule.next);

        cronRules.clear();
        intervalRules.clear();
        lifecycleRules.clear();
        eventRules.clear();

        Set<String> liveConditions = new HashSet<>();
        Set<String> liveIntervals = new HashSet<>();
        Set<String> liveCooldowns = new HashSet<>();
        Set<String> liveStorageVariables = new HashSet<>();
        Set<String> liveScripts = new HashSet<>();
        for (CompiledScript script : scripts) {
            liveScripts.add(script.id());
            for (Nodes.Variable variable : script.variables()) {
                if (variable.mode().equals("storage")) {
                    liveStorageVariables.add(variableKey(script.id(), variable.name()));
                }
            }
            initializeVariables(script, now, false);
            for (CronSpec spec : script.crons()) {
                Instant[] next = new Instant[spec.expressions().size()];
                for (int i = 0; i < next.length; i++) {
                    next[i] = spec.expressions().get(i).next(now, zone);
                }
                cronRules.add(new CronRule(script.id(), spec, next));
                if (spec.cooldownMillis() > 0) liveCooldowns.add(cooldownKey("cron", script.id(), spec.index(), 0));
            }
            for (IntervalSpec spec : script.intervals()) {
                String key = intervalKey(script.id(), spec.index());
                liveIntervals.add(key);
                Instant next = previousIntervals.get(key);
                if (next == null) next = stateStore.get(key).map(SchedulerEngine::parseInstant).orElse(null);
                if (next == null) next = now.plusMillis(spec.initialDelayMillis());
                intervalRules.add(new IntervalRule(script.id(), spec, key, next));
                if (spec.cooldownMillis() > 0) liveCooldowns.add(cooldownKey("int", script.id(), spec.index(), 0));
            }
            for (LifecycleSpec spec : script.lifecycles()) {
                lifecycleRules.add(new LifecycleRule(script.id(), spec));
                for (ConditionSpec condition : spec.conditions()) {
                    String condKey = conditionKey(script.id(), spec.index(), condition.index());
                    liveConditions.add(condKey);
                    if (condition.cooldownMillis() > 0) {
                        liveCooldowns.add(cooldownKey("cond", script.id(), spec.index(), condition.index()));
                    }
                }
            }
            for (EventSpec spec : script.events()) {
                eventRules.add(new EventRule(script.id(), spec,
                    new ChainGuard(config.guardMaxTriggers(), config.guardWindowSeconds() * 1000L)));
                if (spec.cooldownMillis() > 0) liveCooldowns.add(cooldownKey("evt", script.id(), spec.index(), 0));
            }
        }
        cancelRemovedScriptDelayedActions(liveScripts);
        stateStore.prune(key -> (!key.startsWith(CONDITION_PREFIX) || liveConditions.contains(key))
            && (!key.startsWith(INTERVAL_PREFIX) || liveIntervals.contains(key))
            && (!key.startsWith(COOLDOWN_PREFIX) || liveCooldowns.contains(key)));
        variableStore.prune(liveStorageVariables::contains);
        firedConditions.keySet().retainAll(liveConditions);
        conditionTrueSince.keySet().retainAll(liveConditions);
        lastCooldownAt.keySet().retainAll(liveCooldowns);
        scriptVariables.keySet().retainAll(liveScripts);
        storedVariables.keySet().retainAll(liveScripts);
        pendingVariables.keySet().retainAll(liveScripts);
        if (!restoredActions) {
            restoredActions = true;
            restoreActions(now);
        }

        Log.info("Registered {0} cron, {1} interval, {2} lifecycle and {3} event block(s) from {4} script(s)",
            cronRules.size(), intervalRules.size(), lifecycleRules.size(), eventRules.size(), scripts.size());
        nextReloadCheckAt = now.toEpochMilli() + hotReloadSeconds * 1000L;
    }

    public synchronized int cronCount() {
        return cronRules.size();
    }

    public synchronized int intervalCount() {
        return intervalRules.size();
    }

    public synchronized int lifecycleCount() {
        return lifecycleRules.size();
    }

    public synchronized int eventCount() {
        return eventRules.size();
    }

    // ------------------------------------------------------------------ 调度

    /** 一次调度检查。生产环境由独立线程定时调用，测试可以按虚拟时间手动推进。 */
    public synchronized void tick() {
        if (closed) return;
        Instant now = clock.instant();
        long nowMillis = now.toEpochMilli();
        if (hasTicked && nowMillis < lastTickEpochMillis) {
            long intervalMillis = hotReloadSeconds * 1000L;
            if (hotReloadSeconds > 0 && nextReloadCheckAt - nowMillis > intervalMillis) {
                nextReloadCheckAt = nowMillis + intervalMillis;
            }
        }
        hasTicked = true;
        lastTickEpochMillis = nowMillis;
        ServerStateService.Refresh refresh = serverState.refresh();
        latestState = refresh.state();
        observeIdle(now, latestState);
        for (CompiledScript pending : List.copyOf(pendingVariables.values())) initializeVariables(pending, now, true);
        if (serverState.sessionLost()) {
            // 世界已卸载或服务端已停止：暂停派发，避免把动作投递给已经关闭的会话。
            if (!paused) {
                paused = true;
                activeBackups = 0;
                conditionTrueSince.clear();
                pauseScheduledActions();
                Log.info("Automation paused: the host session has ended; it resumes with the next session");
            }
            stateStore.flushIfDirty(nowMillis, STATE_FLUSH_MILLIS);
            variableStore.flushIfDirty(nowMillis, STATE_FLUSH_MILLIS);
            return;
        }
        if (paused) {
            paused = false;
            Log.info("Automation resumed on a live host session");
        }
        drainDeferredActions();
        for (ServerEventType type : refresh.events()) {
            if (type == ServerEventType.SERVER_STARTED) dispatchServerStarted(now);
            else dispatchEvent(type, now);
        }
        dispatchCron(now);
        dispatchInterval(now);
        evaluateLifecycle(now, refresh.state());
        maybeReload(now);
        stateStore.flushIfDirty(nowMillis, STATE_FLUSH_MILLIS);
        variableStore.flushIfDirty(nowMillis, STATE_FLUSH_MILLIS);
    }

    /** 宿主发布的服务器事件（任意线程调用）。 */
    public synchronized void onServerEvent(ServerEventType type) {
        if (closed || type == null) return;
        if (serverState.sessionLost()) {
            Log.warn("Server event {0} ignored because the host session has ended", type.literal());
            return;
        }
        // 事件频率由人数边沿决定（不是每 tick），保留一行便于核对事件是否真的到达
        Log.info("Server event: {0}", type.literal());
        Instant now = clock.instant();
        ServerStateService.Refresh refresh = serverState.refresh();
        latestState = refresh.state();
        observeIdle(now, latestState);
        if (serverState.sessionLost()) return;
        if (paused) {
            paused = false;
            Log.info("Automation resumed on a live host session");
        }
        drainDeferredActions();
        // 刷新可能同时观察到“世界已加载”，即使宿主只发了人数变化也要补上启动事件。
        for (ServerEventType derived : refresh.events()) {
            if (derived == ServerEventType.SERVER_STARTED) dispatchServerStarted(now);
        }
        if (type == ServerEventType.SERVER_STARTED) {
            dispatchServerStarted(now);
        } else {
            dispatchEvent(type, now);
        }
        // 在线人数变化可能让 empty / onlines 条件立刻成立，无需等待下一次 tick。
        evaluateLifecycle(now, refresh.state());
    }

    /** 宿主发布的备份任务事件（任意线程调用）。 */
    public synchronized void onBackupEvent(BackupEvent event) {
        if (closed || event == null || event.kind() == null || serverState.sessionLost()) return;
        Instant now = clock.instant();
        ServerEventType type = switch (event.kind()) {
            case STARTED -> {
                activeBackups++;
                yield ServerEventType.BACKUP_STARTED;
            }
            case COMPLETED -> {
                activeBackups = Math.max(0, activeBackups - 1);
                lastBackupCompletedAt = now;
                lastBackupResult = "completed";
                backupFailStreak = 0;
                stateStore.put(LAST_BACKUP_KEY, Long.toString(now.toEpochMilli()));
                stateStore.put(LAST_BACKUP_RESULT_KEY, lastBackupResult);
                stateStore.put(BACKUP_FAIL_STREAK_KEY, "0");
                yield ServerEventType.BACKUP_COMPLETED;
            }
            case FAILED -> {
                activeBackups = Math.max(0, activeBackups - 1);
                lastBackupResult = "failed";
                backupFailStreak++;
                stateStore.put(LAST_BACKUP_RESULT_KEY, lastBackupResult);
                stateStore.put(BACKUP_FAIL_STREAK_KEY, Integer.toString(backupFailStreak));
                yield ServerEventType.BACKUP_FAILED;
            }
            case CANCELLED -> {
                activeBackups = Math.max(0, activeBackups - 1);
                lastBackupResult = "cancelled";
                stateStore.put(LAST_BACKUP_RESULT_KEY, lastBackupResult);
                yield ServerEventType.BACKUP_CANCELLED;
            }
        };
        dispatchEvent(type, now);
    }

    private void dispatchCron(Instant now) {
        ServerState snapshot = latestState;
        for (CronRule rule : cronRules) {
            boolean due = false;
            for (int i = 0; i < rule.next.length; i++) {
                Instant scheduled = rule.next[i];
                if (scheduled == null || now.isBefore(scheduled)) continue;
                due = true;
                // 以当前时刻为基准重新计算，错过的多次命中合并为一次回补。
                rule.next[i] = rule.spec.expressions().get(i).next(now, zone);
            }
            if (!due) continue;
            if (rule.spec.guard() != null && !evalGuard(rule.spec.guard(), rule.spec.usesServerState(),
                snapshot, now, rule.scriptId, rule.spec.pos(), "Cron guard")) {
                continue;
            }
            String cdKey = cooldownKey("cron", rule.scriptId, rule.spec.index(), 0);
            if (isCoolingDown(cdKey, rule.spec.cooldownMillis(), now)) continue;
            recordCooldown(cdKey, rule.spec.cooldownMillis(), now);
            fire(rule.spec.action(), "cron " + rule.scriptId + "#" + rule.spec.index(), rule.scriptId);
        }
    }

    private void dispatchInterval(Instant now) {
        ServerState snapshot = latestState;
        for (IntervalRule rule : intervalRules) {
            Instant scheduled = rule.next;
            if (scheduled == null || now.isBefore(scheduled)) continue;
            long period = rule.spec.periodMillis();
            long behind = now.toEpochMilli() - scheduled.toEpochMilli();
            long missed = behind / period + 1;
            // 卡顿或停机期间错过多个周期时只回补一次，下一次从现在起算。
            rule.next = missed > 1 ? now.plusMillis(period) : scheduled.plusMillis(period);
            stateStore.put(rule.stateKey, Long.toString(rule.next.toEpochMilli()));
            if (rule.spec.guard() != null && !evalGuard(rule.spec.guard(), rule.spec.usesServerState(),
                snapshot, now, rule.scriptId, rule.spec.pos(), "Interval guard")) {
                continue;
            }
            String cdKey = cooldownKey("int", rule.scriptId, rule.spec.index(), 0);
            if (isCoolingDown(cdKey, rule.spec.cooldownMillis(), now)) continue;
            recordCooldown(cdKey, rule.spec.cooldownMillis(), now);
            fire(rule.spec.action(), "interval " + rule.scriptId + "#" + rule.spec.index(), rule.scriptId);
        }
    }

    private void evaluateLifecycle(Instant now, ServerState snapshot) {
        ZonedDateTime moment = now.atZone(zone);
        for (LifecycleRule rule : lifecycleRules) {
            String period = rule.spec.periodMillis() < 0 ? "server-run"
                : rule.spec.periodMillis() > 0 ? "duration:" + Math.floorDiv(now.toEpochMilli(), rule.spec.periodMillis())
                : rule.spec.kind().periodKey(moment);
            Set<Pos> selectedChains = new HashSet<>();
            for (ConditionSpec condition : rule.spec.conditions()) {
                if (condition.chain() != null && selectedChains.contains(condition.chain())) continue;
                String key = conditionKey(rule.scriptId, rule.spec.index(), condition.index());
                if (condition.usesServerState() && (snapshot == null || !snapshot.available())) {
                    conditionTrueSince.remove(key);
                    noteStateUnavailable();
                    continue;
                }
                boolean alreadyFired = condition.once() && (period.equals(firedConditions.get(key))
                    || (rule.spec.periodMillis() >= 0 && stateStore.get(key).filter(period::equals).isPresent()));
                // 回补只作用于 time.is(...)，且仅在当前生命周期内、条件从未触发时发生。
                boolean catchUp = config.catchUp() && condition.once() && !alreadyFired && condition.timeIsCondition();
                EvalContext context = evalContext(now, snapshot, catchUp, rule.scriptId);
                if (catchUp) {
                    Instant start = periodStart(rule.spec, moment);
                    context = context.withCatchUpTarget(second -> targetWithinPeriod(second, moment, start));
                }
                boolean matched;
                try {
                    matched = evaluator.test(condition.guard(), context);
                } catch (RuntimeException failure) {
                    conditionTrueSince.remove(key);
                    String detail = failure.getMessage();
                    String summary = detail == null || detail.isBlank()
                        ? failure.getClass().getSimpleName()
                        : failure.getClass().getSimpleName() + ": " + detail;
                    Log.warn("Condition evaluation failed in {0} at {1}: {2}", rule.scriptId,
                        condition.pos(), summary);
                    continue;
                }
                if (!matched) {
                    conditionTrueSince.remove(key);
                    continue;
                }
                if (condition.sustainMillis() > 0) {
                    Instant since = conditionTrueSince.get(key);
                    if (since == null || now.isBefore(since)) {
                        conditionTrueSince.put(key, now);
                        since = now;
                    }
                    if (now.toEpochMilli() - since.toEpochMilli() < condition.sustainMillis()) {
                        continue;
                    }
                }
                if (condition.chain() != null) selectedChains.add(condition.chain());
                if (alreadyFired) continue;
                String cdKey = cooldownKey("cond", rule.scriptId, rule.spec.index(), condition.index());
                if (isCoolingDown(cdKey, condition.cooldownMillis(), now)) continue;
                if (condition.once()) {
                    firedConditions.put(key, period);
                    if (rule.spec.periodMillis() >= 0) stateStore.put(key, period);
                }
                recordCooldown(cdKey, condition.cooldownMillis(), now);
                fire(condition.action(), "lifecycle " + (rule.spec.periodMillis() < 0 ? "server-run" : rule.spec.kind() == null ? rule.spec.periodMillis() + "ms" : rule.spec.kind().literal()) + " (" + key + ")",
                    rule.scriptId, mentionsPositiveEmptyOrIdle(condition.guard(), true));
            }
        }
    }

    private static boolean mentionsPositiveEmptyOrIdle(Nodes.Expr expr, boolean positive) {
        if (expr instanceof Nodes.Name name) {
            return positive && (name.name().equals("empty") || name.name().equals("idle"));
        }
        if (expr instanceof Nodes.Property property) return mentionsPositiveEmptyOrIdle(property.target(), positive);
        if (expr instanceof Nodes.Unary unary) {
            return mentionsPositiveEmptyOrIdle(unary.operand(), unary.op().equals("!") ? !positive : positive);
        }
        if (expr instanceof Nodes.Binary binary) {
            return mentionsPositiveEmptyOrIdle(binary.left(), positive)
                || mentionsPositiveEmptyOrIdle(binary.right(), positive);
        }
        if (expr instanceof Nodes.Ternary ternary) {
            return mentionsPositiveEmptyOrIdle(ternary.thenExpr(), positive)
                || mentionsPositiveEmptyOrIdle(ternary.elseExpr(), positive);
        }
        if (expr instanceof Nodes.BlockExpr block) {
            for (Nodes.CondStmt stmt : block.statements()) {
                if (stmt instanceof Nodes.CondReturn ret && mentionsPositiveEmptyOrIdle(ret.value(), positive)) {
                    return true;
                }
                if (stmt instanceof Nodes.CondIf condIf) {
                    for (Nodes.CondStmt s : condIf.thenBranch()) {
                        if (s instanceof Nodes.CondReturn ret && mentionsPositiveEmptyOrIdle(ret.value(), positive)) {
                            return true;
                        }
                    }
                    for (Nodes.CondStmt s : condIf.elseBranch()) {
                        if (s instanceof Nodes.CondReturn ret && mentionsPositiveEmptyOrIdle(ret.value(), positive)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private Instant periodStart(LifecycleSpec spec, ZonedDateTime moment) {
        long duration = spec.periodMillis();
        if (duration < 0) return runStart;
        if (duration == 0) return spec.kind().start(moment).toInstant();
        long millis = moment.toInstant().toEpochMilli();
        return Instant.ofEpochMilli(millis).minusMillis(Math.floorMod(millis, duration));
    }

    private boolean targetWithinPeriod(int second, ZonedDateTime moment, Instant start) {
        Instant now = moment.toInstant();
        LocalTime target = LocalTime.ofSecondOfDay(second);
        // Consider both offsets in an overlap and ignore local times skipped by a gap.
        for (int daysAgo = 0; daysAgo <= 2; daysAgo++) {
            LocalDateTime local = moment.toLocalDate().minusDays(daysAgo).atTime(target);
            for (var offset : zone.getRules().getValidOffsets(local)) {
                Instant occurrence = local.toInstant(offset);
                if (!occurrence.isBefore(start) && !occurrence.isAfter(now)) return true;
            }
        }
        return false;
    }

    private void initializeVariables(CompiledScript script, Instant now, boolean retry) {
        Map<String, Value> previous = scriptVariables.getOrDefault(script.id(), Map.of());
        Map<String, Value> values = new HashMap<>();
        Set<String> persistent = new HashSet<>();
        Set<String> deferred = new HashSet<>();
        boolean pending = false;
        for (Nodes.Variable variable : script.variables()) {
            String key = variableKey(script.id(), variable.name());
            try {
                Value value = null;
                if (retry && previous.containsKey(variable.name())) {
                    value = previous.get(variable.name());
                    if (variable.mode().equals("storage")) persistent.add(variable.name());
                } else if (variable.mode().equals("storage")) {
                    persistent.add(variable.name());
                    Optional<String> raw = variableStore.get(key);
                    if (raw.isPresent()) {
                        try {
                            value = decodeValue(raw.get());
                        } catch (RuntimeException corrupt) {
                            Log.warn("Ignoring corrupt stored variable {0} in {1}: {2}",
                                variable.name(), script.id(), corrupt.getMessage());
                            variableStore.remove(key);
                        }
                    }
                } else if (variable.mode().equals("val")) {
                    value = previous.get(variable.name());
                }
                if (value == null) {
                    ServerState state = latestState;
                    value = evaluator.eval(variable.value(), EvalContext.of(now, zone, state, false, idleMillis(now, state), values));
                    validateVariable(value);
                }
                values.put(variable.name(), value);
                if (persistent.contains(variable.name())) variableStore.put(key, encodeValue(value));
            } catch (RuntimeException failure) {
                if (isDeferredForServerState(variable.value(), deferred, failure)) {
                    deferred.add(variable.name());
                    pending = true;
                }
                if (!retry) Log.warn("Variable {0} in {1} could not be initialized: {2}", variable.name(), script.id(), failure.getMessage());
            }
        }
        scriptVariables.put(script.id(), values);
        storedVariables.put(script.id(), persistent);
        if (pending) pendingVariables.put(script.id(), script); else pendingVariables.remove(script.id());
    }

    private static boolean isDeferredForServerState(Nodes.Expr expr, Set<String> deferred, RuntimeException failure) {
        if (!(failure instanceof EvalException)) return false;
        String message = failure.getMessage();
        if ("Server state is unavailable".equals(message) || "Idle time is unavailable".equals(message)) {
            return mentionsServerState(expr) || mentionsAny(expr, deferred);
        }
        if (message != null && message.startsWith("Unknown identifier at runtime: ")) {
            String missing = message.substring("Unknown identifier at runtime: ".length());
            return deferred.contains(missing);
        }
        return false;
    }

    private static boolean mentionsServerState(Nodes.Expr expr) {
        return mentionsAny(expr, Set.of("empty", "onlines", "idle"));
    }

    private static boolean mentionsAny(Nodes.Expr expr, Set<String> names) {
        if (names.isEmpty()) return false;
        if (expr instanceof Nodes.Name name) return names.contains(name.name());
        if (expr instanceof Nodes.Property property) return mentionsAny(property.target(), names);
        if (expr instanceof Nodes.Unary unary) return mentionsAny(unary.operand(), names);
        if (expr instanceof Nodes.Binary binary) {
            return mentionsAny(binary.left(), names) || mentionsAny(binary.right(), names);
        }
        if (expr instanceof Nodes.FunctionCall call) {
            for (Nodes.Expr arg : call.args()) {
                if (mentionsAny(arg, names)) return true;
            }
            return false;
        }
        if (expr instanceof Nodes.CallExpr call) {
            if (mentionsAny(call.target(), names)) return true;
            for (Nodes.Expr arg : call.args()) {
                if (mentionsAny(arg, names)) return true;
            }
            return false;
        }
        return false;
    }

    private void assign(String scriptId, ActionCall call) {
        Map<String, Value> values = scriptVariables.get(scriptId);
        if (values == null || !values.containsKey(call.variable())) throw new IllegalStateException("Variable is unavailable: " + call.variable());
        Instant now = clock.instant();
        Value value = evaluator.eval(call.expression(), evalContext(now, latestState, false, scriptId));
        validateVariable(value);
        values.put(call.variable(), value);
        if (storedVariables.getOrDefault(scriptId, Set.of()).contains(call.variable()))
            variableStore.put(variableKey(scriptId, call.variable()), encodeValue(value));
    }

    private static void validateVariable(Value value) {
        if (value == null) throw new IllegalArgumentException("Variable value cannot be null");
    }

    private static String variableKey(String scriptId, String name) { return scriptId + "|" + name; }

    private static String encodeValue(Value value) {
        if (value instanceof Value.BooleanValue v) return "b:" + v.value();
        if (value instanceof Value.IntegerValue v) return "i:" + v.value();
        if (value instanceof Value.DecimalValue v) return "n:" + v.value();
        if (value instanceof Value.StringValue v) return "s:" + v.value();
        if (value instanceof Value.DurationValue v) return "d:" + v.millis();
        if (value instanceof Value.DateValue v) return "a:" + v.value();
        if (value instanceof Value.TimeValue v) return "t:" + v.value();
        throw new IllegalArgumentException("Unsupported variable type");
    }

    private static Value decodeValue(String encoded) {
        if (encoded.length() < 2 || encoded.charAt(1) != ':') throw new IllegalArgumentException("Invalid stored value");
        String value = encoded.substring(2);
        return switch (encoded.charAt(0)) {
            case 'b' -> {
                if ("true".equals(value)) yield new Value.BooleanValue(true);
                if ("false".equals(value)) yield new Value.BooleanValue(false);
                throw new IllegalArgumentException("Invalid stored boolean");
            }
            case 'i' -> new Value.IntegerValue(Long.parseLong(value));
            case 'n' -> new Value.DecimalValue(Double.parseDouble(value));
            case 's' -> new Value.StringValue(value);
            case 'd' -> new Value.DurationValue(Long.parseLong(value));
            case 'a' -> new Value.DateValue(java.time.LocalDate.parse(value));
            case 't' -> new Value.TimeValue(java.time.LocalTime.parse(value));
            default -> throw new IllegalArgumentException("Invalid stored value type");
        };
    }

    private void observeIdle(Instant now, ServerState state) {
        if (state == null || !state.available() || !state.worldLoaded()) {
            emptySince = null;
        } else if (!state.empty()) {
            emptySince = null;
            cancelEmptyTriggeredActions();
        } else if (emptySince == null || now.isBefore(emptySince)) {
            emptySince = now;
        }
    }

    private Long idleMillis(Instant now, ServerState state) {
        if (state == null || !state.available() || !state.worldLoaded()) return null;
        if (!state.empty()) return 0L;
        return emptySince == null ? null : Math.max(0L, now.toEpochMilli() - emptySince.toEpochMilli());
    }

    private void dispatchEvent(ServerEventType type, Instant now) {
        ServerState snapshot = latestState;
        for (EventRule rule : eventRules) {
            if (!rule.spec.events().contains(type)) continue;
            if (rule.suspended) continue;
            if (rule.spec.guard() != null && !evalGuard(rule.spec.guard(), rule.spec.usesServerState(),
                snapshot, now, rule.scriptId, rule.spec.pos(), "Event guard")) {
                continue;
            }
            String cdKey = cooldownKey("evt", rule.scriptId, rule.spec.index(), 0);
            if (isCoolingDown(cdKey, rule.spec.cooldownMillis(), now)) continue;
            if (rule.guard.exceeded(now)) {
                if (!rule.warned) {
                    rule.warned = true;
                    Log.warn("Event block {0}#{1} fired more than {2} time(s) within {3}s; "
                        + "{4} to break a possible trigger chain", rule.scriptId, rule.spec.index(),
                        config.guardMaxTriggers(), config.guardWindowSeconds(),
                        config.guardSuspend() ? "the block is suspended" : "the block keeps firing");
                }
                if (config.guardSuspend()) {
                    rule.suspended = true;
                    continue;
                }
            } else {
                rule.warned = false;
            }
            rule.guard.record(now);
            recordCooldown(cdKey, rule.spec.cooldownMillis(), now);
            fire(rule.spec.action(), "event " + type.literal() + " (" + rule.scriptId + "#" + rule.spec.index() + ")",
                rule.scriptId, type == ServerEventType.SERVER_EMPTY);
        }
    }

    private boolean evalGuard(Nodes.Expr guard, boolean usesState, ServerState snapshot, Instant now,
                              String scriptId, Pos pos, String label) {
        if (usesState && (snapshot == null || !snapshot.available())) {
            noteStateUnavailable();
            return false;
        }
        try {
            return evaluator.test(guard, evalContext(now, snapshot, false, scriptId));
        } catch (RuntimeException failure) {
            String detail = failure.getMessage();
            String summary = detail == null || detail.isBlank()
                ? failure.getClass().getSimpleName()
                : failure.getClass().getSimpleName() + ": " + detail;
            Log.warn("{0} evaluation failed in {1} at {2}: {3}", label, scriptId, pos, summary);
            return false;
        }
    }

    private EvalContext evalContext(Instant now, ServerState snapshot, boolean catchUp, String scriptId) {
        Long sinceLast = lastBackupCompletedAt == null ? null
            : Math.max(0L, now.toEpochMilli() - lastBackupCompletedAt.toEpochMilli());
        long uptime = Math.max(0L, now.toEpochMilli() - runStart.toEpochMilli());
        return EvalContext.of(now, zone, snapshot, catchUp, idleMillis(now, snapshot),
                scriptVariables.getOrDefault(scriptId, Map.of()))
            .withRuntimeState(activeBackups > 0, sinceLast, uptime, lastBackupResult, backupFailStreak);
    }

    private boolean isCoolingDown(String key, long cooldownMillis, Instant now) {
        if (cooldownMillis <= 0L) return false;
        Long last = lastCooldownAt.get(key);
        if (last == null) {
            last = stateStore.get(key).map(SchedulerEngine::parseLongOrNull).orElse(null);
            if (last != null) lastCooldownAt.put(key, last);
        }
        if (last == null) return false;
        long elapsed = now.toEpochMilli() - last;
        if (elapsed < 0L) {
            lastCooldownAt.remove(key);
            stateStore.remove(key);
            return false;
        }
        return elapsed < cooldownMillis;
    }

    private void recordCooldown(String key, long cooldownMillis, Instant now) {
        if (cooldownMillis <= 0L) return;
        long epoch = now.toEpochMilli();
        lastCooldownAt.put(key, epoch);
        stateStore.put(key, Long.toString(epoch));
    }

    private static String cooldownKey(String kind, String scriptId, int blockIndex, int subIndex) {
        return COOLDOWN_PREFIX + kind + "|" + scriptId + "|" + blockIndex + "|" + subIndex;
    }

    private static Long parseLongOrNull(String text) {
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private void dispatchServerStarted(Instant now) {
        if (startedDispatched) return;
        startedDispatched = true;
        serverState.markStarted();
        dispatchEvent(ServerEventType.SERVER_STARTED, now);
    }

    private void maybeReload(Instant now) {
        if (hotReloadSeconds <= 0) return;
        long epoch = now.toEpochMilli();
        long intervalMillis = hotReloadSeconds * 1000L;
        if (nextReloadCheckAt - epoch > intervalMillis) {
            nextReloadCheckAt = epoch + intervalMillis;
        }
        if (epoch < nextReloadCheckAt) return;
        nextReloadCheckAt = epoch + intervalMillis;
        try {
            hotReload.run();
        } catch (RuntimeException | LinkageError failure) {
            Log.warn("Script reload failed: {0}", failure.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------ 动作

    private void fire(ActionCall.ActionSpec action, String cause, String scriptId) {
        fire(action, cause, scriptId, false);
    }

    private void fire(ActionCall.ActionSpec action, String cause, String scriptId, boolean cancelOnNonEmpty) {
        if (action == null || action.isEmpty()) return;
        dispatchCalls(action.calls(), cause, scriptId, cancelOnNonEmpty, clock.instant());
    }

    private void dispatchCalls(List<ActionCall> calls, String cause, String scriptId, boolean cancelOnNonEmpty,
                               Instant now) {
        ServerState snapshot = latestState;
        for (ActionCall call : calls) {
            if (call.kind() == ActionKind.IF) {
                for (ActionCall.ActionBranch branch : call.branches()) {
                    if (branch.guard() == null || evalGuard(branch.guard(), branch.usesServerState(),
                        snapshot, now, scriptId, call.pos(), "Action if guard")) {
                        dispatchCalls(branch.calls(), cause, scriptId, cancelOnNonEmpty, now);
                        break;
                    }
                }
                continue;
            }
            if (call.kind() == ActionKind.ASSIGN) {
                execute(call, cause, scriptId);
                continue;
            }
            try {
                long delayMillis = call.delayExpression() != null
                    ? evalDelay(call.delayExpression(), now, scriptId)
                    : call.delayMillis();
                if (delayMillis == 0L && (call.kind() == ActionKind.CANCEL_PENDING
                    || call.kind() == ActionKind.CANCEL_ALL_PENDING)) {
                    execute(call, cause, scriptId);
                    continue;
                }
                String message = messageFor(call, scriptId);
                ActionCall resolved = new ActionCall(call.kind(), delayMillis, message, call.pos());
                long dueMillis = now.plusMillis(delayMillis).toEpochMilli();
                Instant dueAt = Instant.ofEpochMilli(dueMillis);
                if (delayMillis == 0 || !config.persistenceEnabled()) {
                    ScheduledEntry entry = delayMillis > 0
                        ? new ScheduledEntry(null, scriptId, cause, call.kind(), dueAt, cancelOnNonEmpty,
                            () -> execute(resolved, cause, scriptId))
                        : null;
                    if (entry != null) scheduledActions.add(entry);
                    DelayedExecutor.Handle handle = delayed.scheduleCancellable(delayMillis, () -> {
                        if (entry != null && !completeEntry(entry)) return;
                        execute(resolved, cause, scriptId);
                    });
                    if (entry != null) entry.handle = handle;
                    if (!handle.accepted()) {
                        if (entry != null) scheduledActions.remove(entry);
                        if (config.persistenceEnabled()) {
                            persistPendingAction(now.toEpochMilli(), call.kind(), cause, message);
                        }
                        Log.warn("Action {0} ({1}) could not be scheduled because the executor is stopping",
                            call.kind().literal(), cause);
                    }
                    continue;
                }
                String key = persistPendingAction(dueMillis, call.kind(), cause, message);
                ScheduledEntry entry = new ScheduledEntry(key, scriptId, cause, call.kind(), dueAt, cancelOnNonEmpty,
                    () -> executePending(key, resolved, cause, scriptId));
                scheduledActions.add(entry);
                DelayedExecutor.Handle handle = delayed.scheduleCancellable(delayMillis, () -> {
                    if (!completeEntry(entry)) return;
                    executePending(key, resolved, cause, scriptId);
                });
                entry.handle = handle;
                if (!handle.accepted()) {
                    scheduledActions.remove(entry);
                    Log.warn("Delayed action {0} ({1}) kept in state store because the executor is stopping",
                        call.kind().literal(), cause);
                }
            } catch (RuntimeException failure) {
                Log.error("Unable to queue action (" + cause + ")", failure);
            }
        }
    }

    private long evalDelay(Nodes.Expr expression, Instant now, String scriptId) {
        Value value = evaluator.eval(expression, evalContext(now, latestState, false, scriptId));
        if (!(value instanceof Value.DurationValue duration)) {
            throw new IllegalArgumentException("Action delay must evaluate to a Duration");
        }
        if (duration.millis() < 0L) {
            throw new IllegalArgumentException("Action delay cannot be negative");
        }
        return duration.millis();
    }

    private synchronized boolean completeEntry(ScheduledEntry entry) {
        if (entry.cancelled) return false;
        entry.completed = true;
        scheduledActions.remove(entry);
        return true;
    }

    private void cancelRemovedScriptDelayedActions(Set<String> liveScripts) {
        int cancelled = 0;
        var it = scheduledActions.iterator();
        while (it.hasNext()) {
            ScheduledEntry entry = it.next();
            if (entry.scriptId == null || entry.scriptId.isEmpty() || liveScripts.contains(entry.scriptId)) continue;
            entry.cancelled = true;
            if (entry.handle != null) entry.handle.cancel();
            if (entry.key != null) {
                stateStore.remove(entry.key);
                deferredKeys.remove(entry.key);
            }
            it.remove();
            cancelled++;
        }
        if (cancelled > 0) {
            Log.info("Cancelled {0} pending delayed action(s) for removed script(s)", cancelled);
        }
    }

    private void cancelEmptyTriggeredActions() {
        var it = scheduledActions.iterator();
        while (it.hasNext()) {
            ScheduledEntry entry = it.next();
            if (!entry.cancelOnNonEmpty) continue;
            entry.cancelled = true;
            if (entry.handle != null) entry.handle.cancel();
            if (entry.key != null) {
                stateStore.remove(entry.key);
                deferredKeys.remove(entry.key);
            }
            it.remove();
            Log.info("Cancelled delayed action {0} ({1}) because players are online",
                entry.kind.literal(), entry.cause);
        }
    }

    private void pauseScheduledActions() {
        var it = scheduledActions.iterator();
        while (it.hasNext()) {
            ScheduledEntry entry = it.next();
            if (entry.handle != null) entry.handle.cancel();
            if (entry.key != null) {
                if (deferredKeys.add(entry.key)) {
                    deferredActions.add(entry.deferredTask);
                }
            } else {
                entry.cancelled = true;
            }
            it.remove();
        }
    }

    private void cancelInMemoryHandlesOnly() {
        for (ScheduledEntry entry : scheduledActions) {
            entry.cancelled = true;
            if (entry.handle != null) entry.handle.cancel();
        }
        scheduledActions.clear();
    }

    private String persistPendingAction(long dueEpochMillis, ActionKind kind, String cause, String message) {
        String key = ACTION_PREFIX + ++nextActionId;
        stateStore.put(key, dueEpochMillis + "\t" + kind.name() + "\t"
            + Base64.getEncoder().encodeToString(cause.getBytes(StandardCharsets.UTF_8))
            + "\t" + (message == null ? "" : message));
        return key;
    }

    private void restoreActions(Instant now) {
        List<PendingAction> pending = new ArrayList<>();
        stateStore.snapshot().forEach((key, value) -> {
            if (!key.startsWith(ACTION_PREFIX)) return;
            try {
                long id = Long.parseLong(key.substring(ACTION_PREFIX.length()));
                String[] fields = value.split("\t", 4);
                ActionKind kind = ActionKind.valueOf(fields[1]);
                if (kind == ActionKind.ASSIGN) throw new IllegalArgumentException("Cannot delay assignment");
                String cause = new String(Base64.getDecoder().decode(fields[2]), StandardCharsets.UTF_8);
                pending.add(new PendingAction(id, Long.parseLong(fields[0]), kind, cause, fields[3]));
                nextActionId = Math.max(nextActionId, id);
            } catch (RuntimeException failure) {
                Log.warn("Ignoring invalid delayed action record: {0}", key);
                stateStore.remove(key);
            }
        });
        pending.sort(Comparator.comparingLong(PendingAction::due).thenComparingLong(PendingAction::id));
        for (PendingAction action : pending) {
            long remaining = Math.max(0L, action.due() - now.toEpochMilli());
            schedulePending(ACTION_PREFIX + action.id(), action.kind(), action.message(), action.cause(),
                remaining, Instant.ofEpochMilli(action.due()));
        }
    }

    private void schedulePending(String key, ActionKind kind, String message, String cause, long delayMillis,
                                 Instant dueAt) {
        ActionCall call = new ActionCall(kind, delayMillis, message, Pos.NONE);
        ScheduledEntry entry = new ScheduledEntry(key, "", cause, kind, dueAt, false,
            () -> executePending(key, call, cause, ""));
        scheduledActions.add(entry);
        DelayedExecutor.Handle handle = delayed.scheduleCancellable(delayMillis, () -> {
            if (!completeEntry(entry)) return;
            executePending(key, call, cause, "");
        });
        entry.handle = handle;
        if (!handle.accepted()) {
            scheduledActions.remove(entry);
            Log.warn("Restored delayed action {0} ({1}) kept in state store because the executor is stopping",
                kind.literal(), cause);
        }
    }

    private void drainDeferredActions() {
        if (deferredActions.isEmpty()) return;
        List<Runnable> ready = new ArrayList<>(deferredActions);
        deferredActions.clear();
        deferredKeys.clear();
        for (Runnable action : ready) {
            if (!delayed.trySchedule(0L, action)) {
                deferredActions.add(action);
            }
        }
    }

    private synchronized void executePending(String key, ActionCall call, String cause, String scriptId) {
        if (closed) return;
        if (paused || serverState.sessionLost()) {
            if (deferredKeys.add(key)) {
                deferredActions.add(() -> executePending(key, call, cause, scriptId));
            }
            return;
        }
        deferredKeys.remove(key);
        executeNow(call, cause, scriptId);
        stateStore.remove(key);
    }

    private record PendingAction(long id, long due, ActionKind kind, String cause, String message) {}

    private synchronized void execute(ActionCall call, String cause, String scriptId) {
        if (closed) return;
        if (call.kind() != ActionKind.ASSIGN && (paused || serverState.sessionLost())) {
            if (config.persistenceEnabled()) {
                try {
                    String message = messageFor(call, scriptId);
                    String key = persistPendingAction(clock.instant().toEpochMilli(), call.kind(), cause, message);
                    ActionCall resolved = new ActionCall(call.kind(), 0L, message, call.pos());
                    deferredActions.add(() -> executePending(key, resolved, cause, scriptId));
                } catch (RuntimeException failure) {
                    Log.error("Unable to defer action (" + cause + ")", failure);
                }
            } else {
                deferredActions.add(() -> execute(call, cause, scriptId));
            }
            return;
        }
        executeNow(call, cause, scriptId);
    }

    private void executeNow(ActionCall call, String cause, String scriptId) {
        try {
            switch (call.kind()) {
                case ASSIGN -> assign(scriptId, call);
                case IF -> {}
                case SEND_ADMINS -> actions.sendAdmins(prefix(messageFor(call, scriptId)), cause);
                case SEND_PLAYERS -> actions.sendPlayers(prefix(messageFor(call, scriptId)), cause);
                case COMMIT -> actions.commit(cause);
                case CANCEL -> actions.cancelLatest(cause);
                case CANCEL_ALL -> actions.cancelAll(cause);
                case CANCEL_PENDING -> cancelPendingActions(scriptId, cause);
                case CANCEL_ALL_PENDING -> cancelPendingActions(null, cause);
            }
        } catch (RuntimeException | LinkageError failure) {
            // 单个 Java 方法失败不会停止调度引擎。
            Log.error("Automation action " + call.kind().literal() + " failed (" + cause + ")", failure);
        }
    }

    private void cancelPendingActions(String targetScriptId, String cause) {
        int cancelled = 0;
        var it = scheduledActions.iterator();
        while (it.hasNext()) {
            ScheduledEntry entry = it.next();
            if (targetScriptId != null && !targetScriptId.equals(entry.scriptId)) {
                continue;
            }
            entry.cancelled = true;
            if (entry.handle != null) entry.handle.cancel();
            if (entry.key != null) {
                stateStore.remove(entry.key);
                deferredKeys.remove(entry.key);
            }
            it.remove();
            cancelled++;
        }
        if (cancelled > 0) {
            Log.info("Cancelled {0} pending delayed action(s) ({1})", cancelled, cause);
        }
    }

    private String messageFor(ActionCall call, String scriptId) {
        if (call.expression() == null) return call.message();
        Instant now = clock.instant();
        Value value = evaluator.eval(call.expression(), evalContext(now, latestState, false, scriptId));
        if (!(value instanceof Value.StringValue text)) throw new IllegalArgumentException("Message must be a string");
        if (text.value().length() > 512) throw new IllegalArgumentException("Message exceeds 512 characters");
        return text.value();
    }

    private String prefix(String message) {
        String prefix = config.messagePrefix();
        if (prefix == null || prefix.isEmpty()) return message == null ? "" : message;
        return prefix + (message == null ? "" : message);
    }

    private void noteStateUnavailable() {
        String source = serverState.sourceName();
        if (stateNoticeLogged && source.equals(stateNoticeSource)) return;
        stateNoticeLogged = true;
        stateNoticeSource = source;
        Log.warn("Server state is unavailable (source: {0}); conditions that use empty/onlines are skipped "
            + "instead of being treated as an empty server", source);
    }

    public synchronized long lastTickEpochMillis() {
        return lastTickEpochMillis;
    }

    /**
     * 热更新可安全在线变更的配置项（{@code catchUp}、{@code messagePrefix}、{@code events.chainGuard.*}、
     * {@code hotReload.*}）。
     *
     * <p>需要重启才能生效的项（{@code enabled}、{@code timezone}、{@code tickMillis}、{@code directory}、
     * {@code persistence.*}）若发生变化会记录告警提示，但不会破坏当前运行会话。
     */
    public synchronized void updateConfig(AdslConfig updated) {
        if (closed || updated == null) return;
        AdslConfig previous = this.config;
        List<String> restartRequired = new ArrayList<>();
        if (previous.enabled() != updated.enabled()) restartRequired.add("enabled");
        if (!previous.zone().equals(updated.zone())) restartRequired.add("timezone");
        if (previous.tickMillis() != updated.tickMillis()) restartRequired.add("tickMillis");
        if (!previous.directory().equals(updated.directory())) restartRequired.add("directory");
        if (previous.persistenceEnabled() != updated.persistenceEnabled()) restartRequired.add("persistence.enabled");
        if (!previous.stateFile().equals(updated.stateFile())) restartRequired.add("persistence.file");
        if (!restartRequired.isEmpty()) {
            Log.warn("Config hot-reload noticed restart-only option change(s) ({0}); keeping active values until restart",
                String.join(", ", restartRequired));
        }
        this.config = new AdslConfig(
            previous.enabled(), previous.zone(), previous.home(), previous.configFile(),
            previous.directory(), previous.stateFile(), previous.tickMillis(),
            updated.catchUp(), updated.messagePrefix(), updated.repository(), updated.source(),
            updated.guardMaxTriggers(), updated.guardWindowSeconds(), updated.guardSuspend(),
            previous.persistenceEnabled(), updated.hotReload(), updated.hotReloadSeconds(),
            previous.slpFallback());
        this.hotReloadSeconds = updated.hotReload() ? updated.hotReloadSeconds() : 0;
        long nowMillis = clock.instant().toEpochMilli();
        if (this.hotReloadSeconds > 0) {
            long intervalMillis = this.hotReloadSeconds * 1000L;
            if (nextReloadCheckAt - nowMillis > intervalMillis || nextReloadCheckAt <= 0L) {
                nextReloadCheckAt = nowMillis + intervalMillis;
            }
        }
        long windowMillis = updated.guardWindowSeconds() * 1000L;
        for (EventRule rule : eventRules) {
            rule.guard.reconfigure(updated.guardMaxTriggers(), windowMillis);
            if (!updated.guardSuspend()) {
                rule.suspended = false;
            }
        }
    }

    /** 记录最近一次脚本加载/重载产生的诊断信息，用于运行状态快照。 */
    public synchronized void recordDiagnostics(List<Diagnostic> diagnostics) {
        this.lastDiagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
    }

    /** 生成当前调度器的只读运行状态快照。 */
    public synchronized StatusSnapshot statusSnapshot() {
        Instant now = clock.instant();
        List<CronStatus> crons = new ArrayList<>(cronRules.size());
        for (CronRule rule : cronRules) {
            List<Instant> nexts = new ArrayList<>(rule.next.length);
            for (Instant instant : rule.next) {
                if (instant != null) nexts.add(instant);
            }
            crons.add(new CronStatus(rule.scriptId, rule.spec.index(), nexts));
        }
        List<IntervalStatus> intervals = new ArrayList<>(intervalRules.size());
        for (IntervalRule rule : intervalRules) {
            intervals.add(new IntervalStatus(rule.scriptId, rule.spec.index(), rule.spec.periodMillis(), rule.next));
        }
        List<PendingActionStatus> pending = new ArrayList<>(scheduledActions.size());
        for (ScheduledEntry entry : scheduledActions) {
            if (entry.cancelled || entry.completed) continue;
            pending.add(new PendingActionStatus(entry.key, entry.scriptId, entry.cause,
                entry.kind, entry.dueAt, entry.cancelOnNonEmpty));
        }
        List<SuspendedEventStatus> suspended = new ArrayList<>();
        for (EventRule rule : eventRules) {
            if (rule.suspended) {
                suspended.add(new SuspendedEventStatus(rule.scriptId, rule.spec.index(),
                    rule.spec.events(), rule.guard.recentCount(now)));
            }
        }
        Map<String, Map<String, String>> variables = new HashMap<>();
        for (Map.Entry<String, Map<String, Value>> scriptEntry : scriptVariables.entrySet()) {
            Map<String, String> formatted = new HashMap<>();
            for (Map.Entry<String, Value> varEntry : scriptEntry.getValue().entrySet()) {
                formatted.put(varEntry.getKey(), formatValue(varEntry.getValue()));
            }
            variables.put(scriptEntry.getKey(), Map.copyOf(formatted));
        }
        return new StatusSnapshot(now, paused, closed, latestState, crons, intervals, pending,
            suspended, Map.copyOf(variables), lastDiagnostics);
    }

    private static String formatValue(Value value) {
        if (value instanceof Value.BooleanValue v) return Boolean.toString(v.value());
        if (value instanceof Value.IntegerValue v) return Long.toString(v.value());
        if (value instanceof Value.DecimalValue v) return Double.toString(v.value());
        if (value instanceof Value.StringValue v) return "\"" + v.value() + "\"";
        if (value instanceof Value.DurationValue v) return v.millis() + "ms";
        if (value instanceof Value.DateValue v) return v.value().toString();
        if (value instanceof Value.TimeValue v) return v.value().toString();
        return String.valueOf(value);
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        cancelInMemoryHandlesOnly();
        stateStore.flush();
        variableStore.close();
    }

    // ------------------------------------------------------------------ 运行状态快照

    public record CronStatus(String scriptId, int index, List<Instant> nextFires) {
        public CronStatus { nextFires = List.copyOf(nextFires); }
    }

    public record IntervalStatus(String scriptId, int index, long periodMillis, Instant nextFire) {}

    public record PendingActionStatus(String key, String scriptId, String cause, ActionKind kind,
                                      Instant dueAt, boolean cancelOnNonEmpty) {}

    public record SuspendedEventStatus(String scriptId, int index, Set<ServerEventType> events, int recentTriggers) {
        public SuspendedEventStatus { events = Set.copyOf(events); }
    }

    public record StatusSnapshot(Instant capturedAt, boolean paused, boolean closed, ServerState serverState,
                                 List<CronStatus> crons, List<IntervalStatus> intervals,
                                 List<PendingActionStatus> pendingActions, List<SuspendedEventStatus> suspendedEvents,
                                 Map<String, Map<String, String>> variables, List<Diagnostic> lastDiagnostics) {
        public StatusSnapshot {
            crons = List.copyOf(crons);
            intervals = List.copyOf(intervals);
            pendingActions = List.copyOf(pendingActions);
            suspendedEvents = List.copyOf(suspendedEvents);
            variables = Map.copyOf(variables);
            lastDiagnostics = List.copyOf(lastDiagnostics);
        }

        /** 生成面向管理员命令或排障日志的可读状态报告。 */
        public String formatReport() {
            StringBuilder out = new StringBuilder();
            out.append("ZakoBakADSL Status @ ").append(capturedAt)
                .append(" [paused=").append(paused)
                .append(", closed=").append(closed)
                .append(", state=").append(serverState == null || !serverState.available()
                    ? "unavailable" : "online=" + serverState.onlineCount())
                .append("]\n");
            out.append("Crons (").append(crons.size()).append("): ");
            for (CronStatus c : crons) {
                out.append(c.scriptId()).append("#").append(c.index()).append("->").append(c.nextFires()).append("; ");
            }
            out.append("\nIntervals (").append(intervals.size()).append("): ");
            for (IntervalStatus i : intervals) {
                out.append(i.scriptId()).append("#").append(i.index()).append("->").append(i.nextFire()).append("; ");
            }
            out.append("\nPending Actions (").append(pendingActions.size()).append("): ");
            for (PendingActionStatus p : pendingActions) {
                out.append(p.kind().literal()).append("@").append(p.dueAt()).append("(").append(p.cause()).append("); ");
            }
            out.append("\nSuspended Events (").append(suspendedEvents.size()).append("): ");
            for (SuspendedEventStatus s : suspendedEvents) {
                out.append(s.scriptId()).append("#").append(s.index()).append(s.events()).append("; ");
            }
            out.append("\nDiagnostics (").append(lastDiagnostics.size()).append(")");
            for (Diagnostic d : lastDiagnostics) {
                out.append("\n  ").append(d.file()).append(":").append(d.pos()).append(" ").append(d.message());
            }
            return out.toString();
        }
    }

    // ------------------------------------------------------------------ 内部结构

    private static final class ScheduledEntry {
        private final String key;
        private final String scriptId;
        private final String cause;
        private final ActionKind kind;
        private final Instant dueAt;
        private final boolean cancelOnNonEmpty;
        private final Runnable deferredTask;
        private DelayedExecutor.Handle handle;
        private boolean cancelled;
        private boolean completed;

        private ScheduledEntry(String key, String scriptId, String cause, ActionKind kind, Instant dueAt,
                               boolean cancelOnNonEmpty, Runnable deferredTask) {
            this.key = key;
            this.scriptId = scriptId;
            this.cause = cause;
            this.kind = kind;
            this.dueAt = dueAt;
            this.cancelOnNonEmpty = cancelOnNonEmpty;
            this.deferredTask = deferredTask;
        }
    }

    private static String conditionKey(String scriptId, int blockIndex, int conditionIndex) {
        return CONDITION_PREFIX + scriptId + "|" + blockIndex + "|" + conditionIndex;
    }

    private static String intervalKey(String scriptId, int blockIndex) {
        return INTERVAL_PREFIX + scriptId + "|" + blockIndex;
    }

    private static Instant parseInstant(String text) {
        try {
            return Instant.ofEpochMilli(Long.parseLong(text.trim()));
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static final class CronRule {
        private final String scriptId;
        private final CronSpec spec;
        private final Instant[] next;

        private CronRule(String scriptId, CronSpec spec, Instant[] next) {
            this.scriptId = scriptId;
            this.spec = spec;
            this.next = next;
        }
    }

    private static final class IntervalRule {
        private final String scriptId;
        private final IntervalSpec spec;
        private final String stateKey;
        private Instant next;

        private IntervalRule(String scriptId, IntervalSpec spec, String stateKey, Instant next) {
            this.scriptId = scriptId;
            this.spec = spec;
            this.stateKey = stateKey;
            this.next = next;
        }
    }

    private static final class LifecycleRule {
        private final String scriptId;
        private final LifecycleSpec spec;

        private LifecycleRule(String scriptId, LifecycleSpec spec) {
            this.scriptId = scriptId;
            this.spec = spec;
        }
    }

    private static final class EventRule {
        private final String scriptId;
        private final EventSpec spec;
        private final ChainGuard guard;
        private boolean suspended;
        private boolean warned;

        private EventRule(String scriptId, EventSpec spec, ChainGuard guard) {
            this.scriptId = scriptId;
            this.spec = spec;
            this.guard = guard;
        }
    }

    /** 事件链保护：滑动窗口内的触发次数上限。 */
    private static final class ChainGuard {
        private int maxTriggers;
        private long windowMillis;
        private final ArrayDeque<Instant> recent = new ArrayDeque<>();

        private ChainGuard(int maxTriggers, long windowMillis) {
            this.maxTriggers = maxTriggers;
            this.windowMillis = windowMillis;
        }

        private void reconfigure(int maxTriggers, long windowMillis) {
            this.maxTriggers = maxTriggers;
            this.windowMillis = windowMillis;
        }

        private int recentCount(Instant now) {
            prune(now);
            return recent.size();
        }

        private boolean exceeded(Instant now) {
            prune(now);
            return recent.size() >= maxTriggers;
        }

        private void record(Instant now) {
            prune(now);
            recent.addLast(now);
        }

        private void prune(Instant now) {
            long epoch = now.toEpochMilli();
            while (!recent.isEmpty() && recent.peekLast().toEpochMilli() > epoch) {
                recent.pollLast();
            }
            while (!recent.isEmpty() && epoch - recent.peekFirst().toEpochMilli() > windowMillis) {
                recent.pollFirst();
            }
        }
    }

    /** 便于测试：当前变量持久化快照。 */
    synchronized Map<String, String> variableSnapshot() {
        return variableStore.snapshot();
    }

    /** 便于测试与诊断：当前所有触发记录的键。 */
    public synchronized Set<String> conditionKeys() {
        Set<String> keys = new HashSet<>();
        for (LifecycleRule rule : lifecycleRules) {
            for (ConditionSpec condition : rule.spec.conditions()) {
                keys.add(conditionKey(rule.scriptId, rule.spec.index(), condition.index()));
            }
        }
        return keys;
    }

    /** 便于测试：某个任务是否被记录为“本周期已触发”。 */
    public synchronized boolean isTriggered(String scriptId, int blockIndex, int conditionIndex) {
        String key = conditionKey(scriptId, blockIndex, conditionIndex);
        return stateStore.get(key).isPresent();
    }

    /** 便于日志：最近一次 tick 所处理的脚本数量概览。 */
    public synchronized String summary() {
        return cronRules.size() + " cron / " + intervalRules.size() + " interval / "
            + lifecycleRules.size() + " lifecycle / " + eventRules.size() + " event";
    }
}
