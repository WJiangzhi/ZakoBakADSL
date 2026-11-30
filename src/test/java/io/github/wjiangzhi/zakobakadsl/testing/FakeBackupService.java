// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.testing;

import io.github.zct_studio.barusikozako.api.BackupRequest;
import io.github.zct_studio.barusikozako.api.BackupService;
import io.github.zct_studio.barusikozako.api.TaskEvent;
import io.github.zct_studio.barusikozako.api.TaskId;
import io.github.zct_studio.barusikozako.api.TaskResult;
import io.github.zct_studio.barusikozako.api.TaskState;
import io.github.zct_studio.barusikozako.api.TaskSubscription;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/** 内存版备份服务：用于验证提交、取消、仓库解析与事件映射。 */
public final class FakeBackupService implements BackupService {
    public final List<BackupRequest> submissions = new ArrayList<>();
    public final List<TaskId> cancelled = new ArrayList<>();
    public final List<String> messages = new ArrayList<>();
    public final Map<TaskId, CompletableFuture<TaskResult>> completions = new LinkedHashMap<>();
    public final List<String> logs = new ArrayList<>();

    public String repositoryId = "repo";
    public String sourceId = "world";
    public boolean statusAvailable = true;
    public boolean subscriptionAllowed = true;
    public Consumer<TaskEvent> listener;
    public boolean subscriptionClosed;

    private int sequence;

    @Override
    public Submission submit(BackupRequest request) {
        submissions.add(request);
        TaskId id = new TaskId("task-" + (++sequence));
        CompletableFuture<TaskResult> future = new CompletableFuture<>();
        completions.put(id, future);
        return new Submission.Accepted(id, future);
    }

    @Override
    public Cancellation cancel(TaskId id) {
        cancelled.add(id);
        return Cancellation.REQUESTED;
    }

    @Override
    public Optional<TaskState> task(TaskId id) {
        return Optional.empty();
    }

    @Override
    public CompletionStage<Page<RepositoryInfo>> repositories(PageRequest page) {
        return CompletableFuture.completedStage(new Page<>(List.of(new RepositoryInfo(repositoryId, repositoryId)),
            Optional.empty()));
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
        if (!subscriptionAllowed) {
            return CompletableFuture.failedStage(new SecurityException("subscription denied"));
        }
        this.listener = sink;
        return CompletableFuture.completedStage(new FakeSubscription());
    }

    @Override
    public CompletionStage<ServiceStatus> status() {
        if (!statusAvailable) {
            return CompletableFuture.failedStage(new IllegalStateException("status unavailable"));
        }
        return CompletableFuture.completedStage(new ServiceStatus(true, Optional.of("zstd"),
            Optional.of(new RepositoryInfo(repositoryId, repositoryId)), Optional.empty(), 0, Optional.empty()));
    }

    @Override
    public CompletionStage<Integer> sendMessage(MessageTarget target, String message) {
        messages.add(message);
        return CompletableFuture.completedStage(1);
    }

    @Override
    public void log(LogLevel level, String message) {
        logs.add(level + " " + message);
    }

    /** 模拟宿主推送的任务状态。 */
    public void publish(TaskState state) {
        if (listener != null) listener.accept(new TaskEvent.StateChanged(state));
    }

    private final class FakeSubscription implements TaskSubscription {
        private boolean started;

        @Override
        public List<TaskState> baseline() {
            return List.of();
        }

        @Override
        public Status start() {
            started = true;
            return new Status(State.ACTIVE, Optional.empty(), false);
        }

        @Override
        public Status status() {
            return new Status(started ? State.ACTIVE : State.AWAITING_START, Optional.empty(), false);
        }

        @Override
        public void close() {
            subscriptionClosed = true;
            listener = null;
        }
    }
}
