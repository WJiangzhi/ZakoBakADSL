// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.host;

import io.github.zct_studio.barusikozako.api.BackupRequest;
import io.github.zct_studio.barusikozako.api.BackupService;
import io.github.zct_studio.barusikozako.api.SnapshotRef;
import io.github.zct_studio.barusikozako.api.TaskEvent;
import io.github.zct_studio.barusikozako.api.TaskId;
import io.github.zct_studio.barusikozako.api.TaskResult;
import io.github.zct_studio.barusikozako.api.TaskState;
import io.github.zct_studio.barusikozako.api.TaskSubscription;
import io.github.wjiangzhi.zakobakadsl.config.AdslConfig;
import io.github.wjiangzhi.zakobakadsl.testing.FakeBackupService;
import io.github.wjiangzhi.zakobakadsl.testing.Fixtures;
import io.github.wjiangzhi.zakobakadsl.util.Log;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HostGatewayTest {
    @TempDir
    Path home;

    private FakeBackupService service;
    private AdslConfig config;
    private HostGateway gateway;
    private final List<BackupEvent> events = new ArrayList<>();

    @BeforeEach
    void setUp() {
        service = new FakeBackupService();
        config = Fixtures.config(ZoneOffset.UTC, home);
        gateway = new HostGateway(service, config);
        gateway.bindBackupEvents(events::add);
    }

    @Test
    void resolvesTheRepositoryFromStatusAndSubmits() {
        gateway.start();
        gateway.commit("cron test.bsza#0");

        assertEquals(1, service.submissions.size());
        BackupRequest.Backup backup = (BackupRequest.Backup) service.submissions.get(0);
        assertEquals("repo", backup.repositoryId());
        assertEquals("world", backup.sourceId());
        assertEquals("zakobakadsl", backup.trigger().source());
        assertEquals("cron test.bsza#0", backup.trigger().reason());
    }

    @Test
    void usesTheConfiguredRepositoryWhenPresent() {
        config = new AdslConfig(config.enabled(), config.zone(), config.home(), config.configFile(),
            config.directory(), config.stateFile(), config.tickMillis(), config.catchUp(), config.messagePrefix(),
            "explicit", config.source(), config.guardMaxTriggers(), config.guardWindowSeconds(),
            config.guardSuspend(), config.persistenceEnabled(), config.hotReload(), config.hotReloadSeconds(),
            config.slpFallback());
        gateway = new HostGateway(service, config);
        gateway.commit("test");

        assertEquals(1, service.submissions.size());
        assertEquals("explicit", service.submissions.get(0).repositoryId());
    }

    @Test
    void toleratesAnUnavailableStatusAndDoesNotSubmit() {
        service.statusAvailable = false;
        gateway.start();
        gateway.commit("test");
        assertTrue(service.submissions.isEmpty());
    }

    @Test
    void cancelLatestTargetsTheMostRecentUnfinishedTask() {
        gateway.start();
        gateway.commit("first");
        gateway.commit("second");

        gateway.cancelLatest("cancel");
        assertEquals(List.of("task-2"), service.cancelled.stream().map(TaskId::value).toList());

        // 完成最新的任务后，回退到上一个仍未完成的任务
        service.completions.get(new TaskId("task-2"))
            .complete(new TaskResult.Cancelled());
        gateway.cancelLatest("cancel again");
        assertEquals(List.of("task-2", "task-1"), service.cancelled.stream().map(TaskId::value).toList());
    }

    @Test
    void cancelAllTargetsEveryInFlightTask() {
        gateway.start();
        gateway.commit("one");
        gateway.commit("two");
        gateway.commit("three");
        service.completions.get(new TaskId("task-2")).complete(new TaskResult.Cancelled());

        gateway.cancelAll("cancel all");
        assertEquals(List.of("task-1", "task-3"), service.cancelled.stream().map(TaskId::value).toList());
    }

    @Test
    void cancelIsIgnoredWhenNothingIsInFlight() {
        gateway.start();
        gateway.cancelLatest("cancel");
        gateway.cancelAll("cancel all");
        assertTrue(service.cancelled.isEmpty());
    }

    @Test
    void reportsResultsThroughCompletionWhenSubscriptionIsDenied() {
        service.subscriptionAllowed = false;
        gateway.start();
        gateway.commit("test");

        service.completions.get(new TaskId("task-1"))
            .complete(new TaskResult.BackupCommitted(new SnapshotRef("repo", "s1")));

        assertEquals(1, events.size());
        assertEquals(BackupEvent.Kind.COMPLETED, events.get(0).kind());
    }

    @Test
    void mapsSubscriptionStatesToStartedAndTerminalEvents() {
        gateway.start();
        service.publish(queued("task-1"));
        service.publish(running("task-1"));
        service.publish(terminal("task-1", new TaskResult.BackupCommitted(new SnapshotRef("repo", "s1"))));

        assertEquals(List.of(BackupEvent.Kind.STARTED, BackupEvent.Kind.COMPLETED),
            events.stream().map(BackupEvent::kind).toList());

        // 同一任务的终态重复推送不得重复上报
        service.publish(terminal("task-1", new TaskResult.BackupCommitted(new SnapshotRef("repo", "s1"))));
        assertEquals(2, events.size());
    }

    @Test
    void ignoresNonBackupTasksAndRepeatedTerminalStates() {
        gateway.start();
        TaskId id = new TaskId("task-9");
        service.publish(new TaskState(id, BackupRequest.Kind.VERIFY, "repo", TaskState.Phase.TERMINAL, 0,
            OptionalLong.empty(), java.util.Optional.of(
                new TaskResult.VerificationComplete(BackupRequest.VerificationLevel.QUICK, 1, 1)), Duration.ZERO));
        assertTrue(events.isEmpty());

        service.publish(terminal("task-2", new TaskResult.Failed(TaskResult.Failure.IO)));
        service.publish(terminal("task-2", new TaskResult.Failed(TaskResult.Failure.IO)));
        assertEquals(1, events.size());
        assertEquals(BackupEvent.Kind.FAILED, events.get(0).kind());
    }

    @AfterEach
    void tearDown() {
        gateway.close();
        Log.setHostSink(null);
    }

    @Test
    void mapsUncertainCommitToCancelled() {
        gateway.start();
        service.publish(terminal("task-3", new TaskResult.CommitUncertain()));
        assertEquals(BackupEvent.Kind.CANCELLED, events.get(0).kind());
    }

    @Test
    void queuesConcurrentCommitsWhileStatusIsResolving() {
        AsyncHostService async = new AsyncHostService();
        gateway = new HostGateway(async, config);
        gateway.bindBackupEvents(events::add);

        gateway.start();
        gateway.commit("first");
        gateway.commit("second");
        assertTrue(async.submissions.isEmpty(), "commits must wait for repository resolution");

        async.statusFuture.complete(new BackupService.ServiceStatus(true, Optional.of("zstd"),
            Optional.of(new BackupService.RepositoryInfo("async-repo", "async-repo")),
            Optional.empty(), 0, Optional.empty()));

        assertEquals(2, async.submissions.size(), "all queued commits must run once resolved");
        BackupRequest.Backup first = (BackupRequest.Backup) async.submissions.get(0);
        BackupRequest.Backup second = (BackupRequest.Backup) async.submissions.get(1);
        assertEquals("async-repo", first.repositoryId());
        assertEquals("first", first.trigger().reason());
        assertEquals("second", second.trigger().reason());
    }

    @Test
    void warnsWhenQueuedCommitsAreDroppedOnFailedResolution() {
        List<String> warnings = new ArrayList<>();
        Log.setHostSink((level, message) -> {
            if ("WARN".equals(level)) warnings.add(message);
        });
        AsyncHostService async = new AsyncHostService();
        gateway = new HostGateway(async, config);

        gateway.start();
        gateway.commit("dropped-1");
        gateway.commit("dropped-2");
        async.statusFuture.completeExceptionally(new IllegalStateException("offline"));

        assertTrue(async.submissions.isEmpty());
        assertTrue(warnings.stream().anyMatch(msg -> msg.contains("Dropped 2 pending backup action(s)")),
            () -> "warnings: " + warnings);
    }

    @Test
    void removesStartedTasksOnTerminalAndCapsTrackingSet() {
        gateway.start();
        for (int i = 1; i <= 10; i++) {
            String id = "done-" + i;
            service.publish(queued(id));
            service.publish(running(id));
            assertEquals(1, gateway.startedTaskCount());
            service.publish(terminal(id, new TaskResult.BackupCommitted(new SnapshotRef("repo", "s" + i))));
            assertEquals(0, gateway.startedTaskCount(), "TERMINAL must evict id from startedTasks");
        }

        for (int i = 1; i <= 300; i++) {
            String id = "stuck-" + i;
            service.publish(queued(id));
            service.publish(running(id));
        }
        assertTrue(gateway.startedTaskCount() <= 256,
            "startedTasks must be bounded even when tasks never reach TERMINAL");
    }

    @Test
    void closeBeforeAsyncSubscribeAndResolvePreventsLateLeaksAndSubmits() {
        AsyncHostService async = new AsyncHostService();
        gateway = new HostGateway(async, config);
        gateway.bindBackupEvents(events::add);

        gateway.start();
        gateway.commit("before-close");
        gateway.close();

        AtomicBoolean lateClosed = new AtomicBoolean();
        Consumer<TaskEvent> capturedSink = async.lastSink;
        async.unscopedSubscribeFuture.complete(new FakeTaskSubscription(lateClosed));
        async.statusFuture.complete(new BackupService.ServiceStatus(true, Optional.of("zstd"),
            Optional.of(new BackupService.RepositoryInfo("async-repo", "async-repo")),
            Optional.empty(), 0, Optional.empty()));

        assertTrue(lateClosed.get(), "late-arriving subscription must be closed immediately");
        assertTrue(async.submissions.isEmpty(), "late status completion must not submit after close");
        if (capturedSink != null) {
            capturedSink.accept(new TaskEvent.StateChanged(
                terminal("late-task", new TaskResult.BackupCommitted(new SnapshotRef("async-repo", "s1")))));
        }
        assertTrue(events.isEmpty(), "closed gateway must ignore late task events");
    }

    @Test
    void retriesScopedSubscriptionAfterDelayedRepositoryResolution() {
        AsyncHostService async = new AsyncHostService();
        async.scopedFuture = new CompletableFuture<>();
        gateway = new HostGateway(async, config);
        gateway.bindBackupEvents(events::add);

        gateway.start();
        // 全局订阅先失败，此时 status() 尚未完成、repository 仍未知
        async.unscopedSubscribeFuture.completeExceptionally(new SecurityException("unscoped denied"));
        assertTrue(async.scopedRepositorySubscribed == null);

        // status() 随后解析出仓库，应自动触发按仓库范围的回退订阅
        async.statusFuture.complete(new BackupService.ServiceStatus(true, Optional.of("zstd"),
            Optional.of(new BackupService.RepositoryInfo("scoped-repo", "scoped-repo")),
            Optional.empty(), 0, Optional.empty()));
        assertEquals(Optional.of("scoped-repo"), async.scopedRepositorySubscribed);

        AtomicBoolean closedFlag = new AtomicBoolean();
        async.scopedFuture.complete(new FakeTaskSubscription(closedFlag));
        assertFalse(closedFlag.get());

        async.lastSink.accept(new TaskEvent.StateChanged(
            terminal("scoped-1", new TaskResult.BackupCommitted(new SnapshotRef("scoped-repo", "s1")))));
        assertEquals(List.of(BackupEvent.Kind.COMPLETED), events.stream().map(BackupEvent::kind).toList());
    }

    private static final class FakeTaskSubscription implements TaskSubscription {
        private final AtomicBoolean closed;

        private FakeTaskSubscription(AtomicBoolean closed) {
            this.closed = closed;
        }

        @Override public List<TaskState> baseline() { return List.of(); }

        @Override public Status start() { return new Status(State.ACTIVE, Optional.empty(), false); }

        @Override public Status status() { return new Status(State.ACTIVE, Optional.empty(), false); }

        @Override public void close() { closed.set(true); }
    }

    private static final class AsyncHostService implements BackupService {
        final List<BackupRequest> submissions = new ArrayList<>();
        final CompletableFuture<ServiceStatus> statusFuture = new CompletableFuture<>();
        final CompletableFuture<TaskSubscription> unscopedSubscribeFuture = new CompletableFuture<>();
        CompletableFuture<TaskSubscription> scopedFuture = new CompletableFuture<>();
        Optional<String> scopedRepositorySubscribed;
        Consumer<TaskEvent> lastSink;
        private int seq;

        @Override
        public Submission submit(BackupRequest request) {
            submissions.add(request);
            return new Submission.Accepted(new TaskId("async-" + (++seq)), new CompletableFuture<>());
        }

        @Override public Cancellation cancel(TaskId id) { return Cancellation.REQUESTED; }

        @Override public Optional<TaskState> task(TaskId id) { return Optional.empty(); }

        @Override
        public CompletionStage<Page<RepositoryInfo>> repositories(PageRequest page) {
            return CompletableFuture.completedStage(new Page<>(List.of(), Optional.empty()));
        }

        @Override
        public CompletionStage<Page<SnapshotInfo>> snapshots(String repository, PageRequest page) {
            return CompletableFuture.completedStage(new Page<>(List.of(), Optional.empty()));
        }

        @Override
        public CompletionStage<List<CapabilityState>> capabilities() {
            return CompletableFuture.completedStage(List.of());
        }

        @Override
        public CompletionStage<TaskSubscription> subscribe(Optional<String> repository, Consumer<TaskEvent> sink) {
            this.lastSink = sink;
            if (repository.isEmpty()) return unscopedSubscribeFuture;
            this.scopedRepositorySubscribed = repository;
            return scopedFuture;
        }

        @Override
        public CompletionStage<ServiceStatus> status() {
            return statusFuture;
        }

        @Override
        public CompletionStage<Integer> sendMessage(MessageTarget target, String message) {
            return CompletableFuture.completedStage(1);
        }
    }

    private static TaskState queued(String id) {
        return new TaskState(new TaskId(id), BackupRequest.Kind.BACKUP, "repo", TaskState.Phase.QUEUED,
            0, OptionalLong.empty(), java.util.Optional.empty(), Duration.ZERO);
    }

    private static TaskState running(String id) {
        return new TaskState(new TaskId(id), BackupRequest.Kind.BACKUP, "repo", TaskState.Phase.RUNNING,
            0, OptionalLong.empty(), java.util.Optional.empty(), Duration.ZERO);
    }

    private static TaskState terminal(String id, TaskResult result) {
        return new TaskState(new TaskId(id), BackupRequest.Kind.BACKUP, "repo", TaskState.Phase.TERMINAL,
            0, OptionalLong.empty(), java.util.Optional.of(result), Duration.ZERO);
    }
}
