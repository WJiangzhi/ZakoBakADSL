// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.fixture;

import io.github.zct_studio.barusikozako.api.GameContext;
import io.github.zct_studio.barusikozako.api.ServerEventListener;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 跨包宿主模拟。
 *
 * <p>真实宿主的 {@code GameContext} 实现是公共适配层里的私有内部类，跨包反射调用它的
 * public 方法会抛 {@code IllegalAccessException}。这里刻意复现同样的可见性结构，
 * 避免适配层退回“按实现类解析方法”的写法。
 */
public final class HostFixtures {

    private HostFixtures() {}

    /** 注册成功次数，用于断言事件订阅确实发生。 */
    public static GameContext privateContext(AtomicInteger subscriptions) {
        return new PrivateContext(subscriptions);
    }

    /** 私有子类继承自非公开抽象基类与私有子接口（自身 getInterfaces() 为空）。 */
    public static GameContext inheritedPrivateContext(AtomicInteger subscriptions) {
        return new InheritedPrivateContext(subscriptions);
    }

    private interface InternalGameContext extends GameContext {}

    private static abstract class AbstractHostContext implements InternalGameContext {
        private final AtomicInteger subscriptions;

        private AbstractHostContext(AtomicInteger subscriptions) {
            this.subscriptions = subscriptions;
        }

        @Override public int getOnlinePlayerCount() { return 2; }

        @Override public boolean isDedicatedServer() { return true; }

        @Override public boolean isWorldLoaded() { return true; }

        @Override public void sendMessageToAdmins(String message) { }

        @Override public void sendMessageToPlayers(String message) { }

        @Override public AutoCloseable subscribeServerEvents(ServerEventListener listener) {
            subscriptions.incrementAndGet();
            return () -> { };
        }
    }

    private static final class InheritedPrivateContext extends AbstractHostContext {
        private InheritedPrivateContext(AtomicInteger subscriptions) {
            super(subscriptions);
        }
    }

    private static final class PrivateContext implements GameContext {
        private final AtomicInteger subscriptions;

        private PrivateContext(AtomicInteger subscriptions) {
            this.subscriptions = subscriptions;
        }

        @Override public int getOnlinePlayerCount() { return 0; }

        @Override public boolean isDedicatedServer() { return true; }

        @Override public boolean isWorldLoaded() { return true; }

        @Override public void sendMessageToAdmins(String message) { }

        @Override public void sendMessageToPlayers(String message) { }

        @Override public AutoCloseable subscribeServerEvents(ServerEventListener listener) {
            subscriptions.incrementAndGet();
            return () -> { };
        }
    }
}
