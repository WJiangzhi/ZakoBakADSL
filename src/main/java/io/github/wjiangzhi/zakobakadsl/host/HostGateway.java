// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.host;

import io.github.wjiangzhi.zakobakadsl.config.AdslConfig;
import io.github.wjiangzhi.zakobakadsl.util.Log;
import io.github.zct_studio.barusikozako.api.BackupRequest;
import io.github.zct_studio.barusikozako.api.BackupService;
import io.github.zct_studio.barusikozako.api.TaskEvent;
import io.github.zct_studio.barusikozako.api.TaskId;
import io.github.zct_studio.barusikozako.api.TaskResult;
import io.github.zct_studio.barusikozako.api.TaskState;
import io.github.zct_studio.barusikozako.api.TaskSubscription;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * 公共 API 的适配层：提交与取消备份、发送消息、订阅任务事件。
 *
 * <p>所有方法都尽快返回，不做 I/O 等待；仓库标识通过 {@code status()} 异步解析，
 * 解析失败时只在首次记录告警并给管理员一条提示，不会阻塞调度线程。
 */
public final class HostGateway implements ActionSink, AutoCloseable {
    private static final String TRIGGER_SOURCE = "zakobakadsl";
    private static final int MAX_TRACKED = 256;

    private final BackupService service;
    private final AdslConfig config;
    private final Object lock = new Object();
    /** 本扩展提交且尚未结束的任务，按提交顺序排列。 */
    private final LinkedHashMap<TaskId, Boolean> inFlight = new LinkedHashMap<>();
    private final Set<TaskId> startedTasks = new LinkedHashSet<>();
    private final Set<TaskId> terminalTasks = new LinkedHashSet<>();
    private final Map<TaskId, TaskState.Phase> phases = new LinkedHashMap<>();
    private final List<Runnable> pendingResolves = new ArrayList<>();
    private boolean resolving;
    private boolean unscopedSubscribeFailed;
    private boolean scopedSubscribeAttempted;

    private volatile Consumer<BackupEvent> backupEvents = event -> {};
    private volatile String repository;
    private volatile boolean eventsActive;
    private volatile boolean noticeSent;
    private volatile TaskSubscription subscription;
    private volatile boolean closed;

    public HostGateway(BackupService service, AdslConfig config) {
        this.service = service;
        this.config = config;
        String configured = config.repository();
        if (configured != null && !configured.isBlank()) repository = configured;
    }

    public void bindBackupEvents(Consumer<BackupEvent> sink) {
        this.backupEvents = sink == null ? event -> {} : sink;
    }

    /** 预热仓库标识并建立任务事件订阅。 */
    public void start() {
        if (closed) return;
        if (repository == null) resolveRepository(null);
        subscribe(Optional.empty());
    }

    // ------------------------------------------------------------------ 动作

    @Override
    public void sendAdmins(String message, String cause) {
        send(BackupService.MessageTarget.ADMINS, message, cause);
    }

    @Override
    public void sendPlayers(String message, String cause) {
        send(BackupService.MessageTarget.ALL, message, cause);
    }

    private void send(BackupService.MessageTarget target, String message, String cause) {
        try {
            service.sendMessage(target, message).whenComplete((delivered, failure) -> {
                if (failure != null) {
                    Log.warn("Unable to deliver an automation message ({0}): {1}", cause, causeOf(failure));
                } else {
                    Log.debug(() -> "Delivered automation message to " + delivered + " player(s) from " + cause);
                }
            });
        } catch (RuntimeException failure) {
            Log.warn("Unable to deliver an automation message ({0}): {1}", cause, causeOf(failure));
        }
    }

    @Override
    public void commit(String cause) {
        if (closed) return;
        String current = repository;
        if (current != null) {
            submit(current, cause);
            return;
        }
        resolveRepository(() -> submit(repository, cause));
    }

    @Override
    public void cancelLatest(String cause) {
        TaskId latest = null;
        synchronized (lock) {
            for (TaskId id : inFlight.keySet()) latest = id;
        }
        if (latest == null) {
            Log.info("backupJob.cancel({0}) ignored: no backup task of this extension is in flight", cause);
            return;
        }
        cancel(latest, cause);
    }

    @Override
    public void cancelAll(String cause) {
        List<TaskId> ids;
        synchronized (lock) {
            ids = new ArrayList<>(inFlight.keySet());
        }
        if (ids.isEmpty()) {
            Log.info("backupJob.cancelAll({0}) ignored: no backup task of this extension is in flight", cause);
            return;
        }
        for (TaskId id : ids) cancel(id, cause);
    }

    private void cancel(TaskId id, String cause) {
        try {
            BackupService.Cancellation result = service.cancel(id);
            Log.info("Cancellation of {0} ({1}) returned {2}", id.value(), cause, result);
        } catch (RuntimeException failure) {
            Log.warn("Unable to cancel backup {0} ({1}): {2}", id.value(), cause, causeOf(failure));
        }
    }

    // ------------------------------------------------------------------ 提交

    private void submit(String repositoryId, String cause) {
        if (closed) return;
        if (repositoryId == null || repositoryId.isBlank()) {
            Log.warn("Cannot submit a backup: no repository is available for this integration");
            return;
        }
        String source = config.source() == null || config.source().isBlank() ? "world" : config.source();
        BackupRequest.Trigger trigger = new BackupRequest.Trigger(TRIGGER_SOURCE, cause, Map.of());
        BackupRequest.Backup request = new BackupRequest.Backup(repositoryId, source, trigger);
        try {
            BackupService.Submission submission = service.submit(request);
            if (submission instanceof BackupService.Submission.Accepted accepted) {
                synchronized (lock) {
                    inFlight.put(accepted.id(), Boolean.TRUE);
                    if (inFlight.size() > MAX_TRACKED) {
                        TaskId eldest = inFlight.keySet().iterator().next();
                        inFlight.remove(eldest);
                    }
                }
                accepted.completion().whenComplete((result, failure) -> finished(accepted.id(), result, failure));
                Log.info("Backup submitted ({0}): task {1} on repository {2}", cause, accepted.id().value(),
                    repositoryId);
            } else if (submission instanceof BackupService.Submission.Rejected rejected) {
                Log.warn("Backup submission was rejected ({0}): {1}", cause, rejected.reason());
                if (rejected.reason() == BackupService.Rejection.NOT_AUTHORIZED) {
                    notifyAuthorizationProblem();
                }
            }
        } catch (RuntimeException failure) {
            Log.warn("Backup submission failed ({0}): {1}", cause, causeOf(failure));
        }
    }

    private void finished(TaskId id, TaskResult result, Throwable failure) {
        synchronized (lock) {
            inFlight.remove(id);
        }
        if (closed || eventsActive) return; // 已关闭或订阅已经负责结果事件，避免重复
        if (result == null) {
            if (failure != null) emit(id, BackupEvent.Kind.FAILED);
            return;
        }
        BackupEvent.Kind kind = kindOf(result);
        if (kind != null) emit(id, kind);
    }

    static BackupEvent.Kind kindOf(TaskResult result) {
        if (result instanceof TaskResult.BackupCommitted) return BackupEvent.Kind.COMPLETED;
        if (result instanceof TaskResult.Failed) return BackupEvent.Kind.FAILED;
        if (result instanceof TaskResult.Cancelled) return BackupEvent.Kind.CANCELLED;
        // 提交结果不确定时不能当作成功；按未完成处理，便于管理员介入。
        if (result instanceof TaskResult.CommitUncertain) return BackupEvent.Kind.CANCELLED;
        return null;
    }

    // ------------------------------------------------------------------ 仓库解析

    private void resolveRepository(Runnable then) {
        String known = null;
        boolean shouldQuery = false;
        boolean rejectedClosed = false;
        synchronized (lock) {
            if (closed) {
                rejectedClosed = then != null;
            } else if (repository != null) {
                known = repository;
            } else {
                if (then != null) pendingResolves.add(then);
                if (!resolving) {
                    resolving = true;
                    shouldQuery = true;
                }
            }
        }
        if (rejectedClosed) {
            Log.warn("Dropped pending backup action because the host gateway is closed");
            return;
        }
        if (known != null) {
            if (then != null && !closed) then.run();
            return;
        }
        if (!shouldQuery) return;
        try {
            CompletionStage<BackupService.ServiceStatus> stage = service.status();
            if (stage == null) {
                onResolveFailed(new IllegalStateException("status() returned null"), true);
                return;
            }
            stage.whenComplete((status, failure) -> {
                if (failure != null || status == null) {
                    onResolveFailed(failure, false);
                    return;
                }
                String id = status.repository().map(BackupService.RepositoryInfo::id).orElse(null);
                if (id == null || id.isBlank()) {
                    onResolveEmpty();
                    return;
                }
                List<Runnable> callbacks;
                boolean retrySubscribe = false;
                boolean wasClosed = false;
                synchronized (lock) {
                    resolving = false;
                    if (closed) {
                        wasClosed = true;
                        callbacks = drainPendingResolvesLocked();
                    } else {
                        repository = id;
                        callbacks = drainPendingResolvesLocked();
                        if (unscopedSubscribeFailed && !scopedSubscribeAttempted) {
                            scopedSubscribeAttempted = true;
                            retrySubscribe = true;
                        }
                    }
                }
                if (wasClosed) {
                    if (!callbacks.isEmpty()) {
                        Log.warn("Dropped {0} pending backup action(s) because the host gateway is closed",
                            callbacks.size());
                    }
                    return;
                }
                Log.info("Using backup repository {0}", id);
                if (retrySubscribe && !closed) {
                    subscribe(Optional.of(id));
                }
                for (Runnable callback : callbacks) {
                    if (closed) break;
                    try {
                        callback.run();
                    } catch (RuntimeException callbackFailure) {
                        Log.warn("Pending backup action failed: {0}", causeOf(callbackFailure));
                    }
                }
            });
        } catch (RuntimeException failure) {
            onResolveFailed(failure, true);
        }
    }

    private void onResolveFailed(Throwable failure, boolean synchronous) {
        List<Runnable> dropped;
        boolean warnSubscribe;
        synchronized (lock) {
            resolving = false;
            dropped = drainPendingResolvesLocked();
            warnSubscribe = !closed && unscopedSubscribeFailed && !scopedSubscribeAttempted;
        }
        if (synchronous) {
            Log.warn("Unable to query the backup service status: {0}", causeOf(failure));
        } else {
            Log.warn("Unable to resolve the backup repository: {0}", causeOf(failure));
        }
        if (!dropped.isEmpty()) {
            Log.warn("Dropped {0} pending backup action(s) because the backup repository could not be resolved",
                dropped.size());
        }
        if (warnSubscribe) {
            Log.warn("Backup task events are unavailable because no repository could be resolved. Only tasks "
                + "submitted by this extension will report results.");
        }
    }

    private void onResolveEmpty() {
        List<Runnable> dropped;
        boolean warnSubscribe;
        synchronized (lock) {
            resolving = false;
            dropped = drainPendingResolvesLocked();
            warnSubscribe = !closed && unscopedSubscribeFailed && !scopedSubscribeAttempted;
        }
        Log.warn("The backup API did not report a repository; set integration.repository in the config");
        if (!dropped.isEmpty()) {
            Log.warn("Dropped {0} pending backup action(s) because no backup repository was reported",
                dropped.size());
        }
        if (warnSubscribe) {
            Log.warn("Backup task events are unavailable because no repository was reported. Only tasks "
                + "submitted by this extension will report results.");
        }
    }

    private List<Runnable> drainPendingResolvesLocked() {
        if (pendingResolves.isEmpty()) return List.of();
        List<Runnable> drained = new ArrayList<>(pendingResolves);
        pendingResolves.clear();
        return drained;
    }

    private void notifyAuthorizationProblem() {
        if (noticeSent) return;
        noticeSent = true;
        send(BackupService.MessageTarget.ADMINS,
            "[Automation] Backup submission was rejected: check api.yml authorisation for zakobakadsl",
            "authorization notice");
    }

    // ------------------------------------------------------------------ 事件订阅

    private void subscribe(Optional<String> repositoryId) {
        if (closed) return;
        try {
            service.subscribe(repositoryId, this::onTaskEvent).whenComplete((created, failure) -> {
                if (failure != null) {
                    if (closed) return;
                    if (repositoryId.isEmpty()) {
                        String fallbackRepo = null;
                        boolean deferUntilResolved = false;
                        synchronized (lock) {
                            if (closed) return;
                            if (repository != null && !scopedSubscribeAttempted) {
                                scopedSubscribeAttempted = true;
                                fallbackRepo = repository;
                            } else if (repository == null) {
                                unscopedSubscribeFailed = true;
                                deferUntilResolved = resolving;
                            }
                        }
                        if (fallbackRepo != null) {
                            subscribe(Optional.of(fallbackRepo));
                            return;
                        }
                        if (deferUntilResolved) {
                            return;
                        }
                    }
                    Log.warn("Backup task events are unavailable: {0}. Only tasks submitted by this extension "
                        + "will report results.", causeOf(failure));
                    return;
                }
                if (created == null) return;
                if (closed) {
                    closeQuietly(created);
                    return;
                }
                try {
                    created.baseline(); // 注册之前的历史事件不补发
                    TaskSubscription.Status status = created.start();
                    if (status.state() != TaskSubscription.State.ACTIVE) {
                        Log.warn("Backup task subscription did not activate: {0}", status.state());
                        closeQuietly(created);
                        return;
                    }
                } catch (RuntimeException startFailure) {
                    Log.warn("Backup task subscription failed to start: {0}", causeOf(startFailure));
                    closeQuietly(created);
                    return;
                }
                boolean closedConcurrently = false;
                TaskSubscription previous = null;
                synchronized (lock) {
                    if (closed) {
                        closedConcurrently = true;
                    } else {
                        previous = subscription;
                        subscription = created;
                        eventsActive = true;
                    }
                }
                if (closedConcurrently) {
                    closeQuietly(created);
                    return;
                }
                if (previous != null && previous != created) {
                    closeQuietly(previous);
                }
                Log.info("Subscribed to backup task events");
            });
        } catch (RuntimeException failure) {
            Log.warn("Backup task events are unavailable: {0}", causeOf(failure));
        }
    }

    private void onTaskEvent(TaskEvent event) {
        if (closed) return;
        if (!(event instanceof TaskEvent.StateChanged changed)) return;
        TaskState state = changed.state();
        if (state.operation() != BackupRequest.Kind.BACKUP) return;
        TaskId id = state.id();
        BackupEvent.Kind derived = null;
        // 事件回调来自宿主线程：只在锁内推导状态，回调到调度器时已经释放锁，
        // 避免与调度线程（持有调度锁后调用本类）形成锁顺序反转。
        synchronized (lock) {
            if (closed) return;
            TaskState.Phase previous = phases.put(id, state.phase());
            if (state.phase() != TaskState.Phase.TERMINAL) {
                if (phases.size() > MAX_TRACKED) {
                    TaskId eldest = phases.keySet().iterator().next();
                    phases.remove(eldest);
                }
                // 只有在本扩展观察到 QUEUED 之后才认为“开始执行”，避免补发注册前的历史事件。
                if (previous == TaskState.Phase.QUEUED && !terminalTasks.contains(id) && startedTasks.add(id)) {
                    if (startedTasks.size() > MAX_TRACKED) {
                        TaskId eldest = startedTasks.iterator().next();
                        startedTasks.remove(eldest);
                    }
                    derived = BackupEvent.Kind.STARTED;
                }
            } else {
                phases.remove(id);
                startedTasks.remove(id);
                if (terminalTasks.add(id)) {
                    if (terminalTasks.size() > MAX_TRACKED) {
                        TaskId eldest = terminalTasks.iterator().next();
                        terminalTasks.remove(eldest);
                    }
                    derived = state.result().map(HostGateway::kindOf).orElse(null);
                }
            }
        }
        if (derived != null && !closed) emit(id, derived);
    }

    private void emit(TaskId id, BackupEvent.Kind kind) {
        try {
            backupEvents.accept(new BackupEvent(id, kind));
        } catch (RuntimeException failure) {
            Log.warn("Automation event handler failed: {0}", causeOf(failure));
        }
    }

    private static String causeOf(Throwable failure) {
        if (failure == null) return "unknown";
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }

    private static void closeQuietly(TaskSubscription target) {
        try {
            target.close();
        } catch (RuntimeException ignored) {
            // 关闭订阅失败不影响退出流程
        }
    }

    int startedTaskCount() {
        synchronized (lock) {
            return startedTasks.size();
        }
    }

    @Override
    public void close() {
        TaskSubscription current;
        List<Runnable> dropped;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            eventsActive = false;
            current = subscription;
            subscription = null;
            dropped = drainPendingResolvesLocked();
        }
        if (!dropped.isEmpty()) {
            Log.warn("Dropped {0} pending backup action(s) because the host gateway is closing", dropped.size());
        }
        if (current != null) {
            closeQuietly(current);
        }
    }
}
