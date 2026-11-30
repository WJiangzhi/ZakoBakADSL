// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.schedule;

import io.github.wjiangzhi.zakobakadsl.util.Log;

import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 基于单个调度线程的延迟动作执行器。
 *
 * <p>单线程是刻意的：动作本身都是非阻塞的提交与消息调用，串行执行可以让
 * “延迟动作之间的顺序”与登记顺序一致，也避免了为每个动作创建等待线程。
 */
public final class ThreadedDelayedExecutor implements DelayedExecutor {
    private final ScheduledExecutorService worker;

    public ThreadedDelayedExecutor(String threadName) {
        this.worker = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, threadName);
            thread.setDaemon(true);
            return thread;
        });
    }

    @Override
    public void schedule(long delayMillis, Runnable action) {
        trySchedule(delayMillis, action);
    }

    @Override
    public boolean trySchedule(long delayMillis, Runnable action) {
        return scheduleCancellable(delayMillis, action).accepted();
    }

    @Override
    public Handle scheduleCancellable(long delayMillis, Runnable action) {
        long delay = Math.max(0L, delayMillis);
        try {
            ScheduledFuture<?> future = worker.schedule(() -> {
                try {
                    action.run();
                } catch (RuntimeException | LinkageError failure) {
                    Log.error("Delayed automation action failed", failure);
                }
            }, delay, TimeUnit.MILLISECONDS);
            return new Handle() {
                @Override
                public boolean cancel() {
                    return future.cancel(false);
                }

                @Override
                public boolean isDone() {
                    return future.isDone() || future.isCancelled();
                }
            };
        } catch (RejectedExecutionException stopping) {
            Log.warn("Delayed action rejected because the executor is stopping");
            return Handle.REJECTED;
        }
    }

    @Override
    public void close() {
        worker.shutdownNow();
    }
}
