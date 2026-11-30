// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.testing;

import io.github.wjiangzhi.zakobakadsl.schedule.DelayedExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 虚拟延迟执行器。
 *
 * <p>{@code runImmediately=true} 时动作在登记处立即执行，便于断言触发结果；
 * 同时记录每次登记的延迟，便于断言“延迟参数独立于触发时刻”。
 */
public final class VirtualExecutor implements DelayedExecutor {
    public record Registered(long delayMillis, Runnable action, AtomicBoolean cancelled, AtomicBoolean done) {
        public Registered(long delayMillis, Runnable action) {
            this(delayMillis, action, new AtomicBoolean(), new AtomicBoolean());
        }

        public boolean isCancelled() {
            return cancelled.get();
        }
    }

    public final List<Registered> registered = new ArrayList<>();
    public boolean runImmediately = true;
    public boolean reject = false;

    @Override
    public void schedule(long delayMillis, Runnable action) {
        scheduleCancellable(delayMillis, action);
    }

    @Override
    public boolean trySchedule(long delayMillis, Runnable action) {
        return scheduleCancellable(delayMillis, action).accepted();
    }

    @Override
    public Handle scheduleCancellable(long delayMillis, Runnable action) {
        if (reject) return Handle.REJECTED;
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicBoolean done = new AtomicBoolean();
        Runnable guarded = () -> {
            if (cancelled.get()) return;
            try {
                action.run();
            } finally {
                done.set(true);
            }
        };
        registered.add(new Registered(delayMillis, guarded, cancelled, done));
        if (runImmediately) guarded.run();
        return new Handle() {
            @Override
            public boolean cancel() {
                return !done.get() && cancelled.compareAndSet(false, true);
            }

            @Override
            public boolean isDone() {
                return done.get() || cancelled.get();
            }
        };
    }

    public void runPending() {
        for (Registered item : List.copyOf(registered)) {
            if (!item.cancelled().get() && !item.done().get()) {
                item.action().run();
            }
        }
    }

    public List<Long> delays() {
        return registered.stream().map(Registered::delayMillis).toList();
    }

    public void clear() {
        registered.clear();
    }
}
