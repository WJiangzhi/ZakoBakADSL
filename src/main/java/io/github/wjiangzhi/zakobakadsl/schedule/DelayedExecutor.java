// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.schedule;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 所有调度入口共享的延迟动作执行器。
 *
 * <p>语言层面的延迟不通过阻塞线程实现：每个动作只是被登记到执行器，
 * 到点后在执行器线程上调用 Java 方法。测试可以注入虚拟时间实现。
 */
@FunctionalInterface
public interface DelayedExecutor extends AutoCloseable {

    /** 已登记延迟动作的可取消句柄。 */
    interface Handle {
        Handle REJECTED = new Handle() {
            @Override public boolean accepted() { return false; }
            @Override public boolean cancel() { return false; }
            @Override public boolean isDone() { return true; }
        };

        /** 执行器是否接受了该动作。 */
        default boolean accepted() { return true; }

        /** 取消尚未执行的动作；若已执行或已取消返回 {@code false}。 */
        boolean cancel();

        /** 动作是否已完成或已取消。 */
        boolean isDone();
    }

    /**
     * 登记一个延迟动作。
     *
     * @param delayMillis 从登记时刻开始的等待时长，0 表示立即进入执行流程
     */
    void schedule(long delayMillis, Runnable action);

    /**
     * 尝试登记一个延迟动作。
     *
     * @param delayMillis 从登记时刻开始的等待时长，0 表示立即进入执行流程
     * @return 执行器接受该动作时返回 {@code true}；正在关闭拒绝接收时返回 {@code false}
     */
    default boolean trySchedule(long delayMillis, Runnable action) {
        schedule(delayMillis, action);
        return true;
    }

    /**
     * 尝试登记一个可取消的延迟动作。
     *
     * @param delayMillis 从登记时刻开始的等待时长，0 表示立即进入执行流程
     * @return 取消句柄；若执行器正在关闭拒绝接收，返回 {@link Handle#REJECTED}
     */
    default Handle scheduleCancellable(long delayMillis, Runnable action) {
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicBoolean done = new AtomicBoolean();
        boolean accepted = trySchedule(delayMillis, () -> {
            if (cancelled.get()) return;
            try {
                action.run();
            } finally {
                done.set(true);
            }
        });
        if (!accepted) return Handle.REJECTED;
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

    @Override
    default void close() {}
}
