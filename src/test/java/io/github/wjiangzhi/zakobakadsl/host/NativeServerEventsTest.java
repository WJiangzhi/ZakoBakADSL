// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.host;

import io.github.wjiangzhi.zakobakadsl.config.AdslConfig;
import io.github.wjiangzhi.zakobakadsl.model.ServerEventType;
import io.github.wjiangzhi.zakobakadsl.persist.StateStore;
import io.github.wjiangzhi.zakobakadsl.schedule.SchedulerEngine;
import io.github.wjiangzhi.zakobakadsl.testing.Fixtures;
import io.github.wjiangzhi.zakobakadsl.testing.MutableClock;
import io.github.wjiangzhi.zakobakadsl.testing.RecordingSink;
import io.github.wjiangzhi.zakobakadsl.testing.VirtualExecutor;
import io.github.zct_studio.barusikozako.api.GameContext;
import io.github.zct_studio.barusikozako.api.ServerEventListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 原生事件路径的联合测试：真实公共 API 类型 + 宿主适配器 + 调度引擎。
 *
 * <p>验证的是双方约定的契约，而不是宿主的实现细节：事件只从宿主到来、
 * 轮询不再重复推导同一次变化、解除订阅后不再投递。
 */
class NativeServerEventsTest {
    @TempDir
    Path home;

    private MutableClock clock;
    private RecordingSink sink;
    private VirtualExecutor executor;
    private ServerStateService states;
    private StateStore store;
    private SchedulerEngine engine;
    private HostContext host;
    private GameContextAdapter adapter;

    /** 与宿主实现等价的最小模拟：人数、世界状态、事件订阅。 */
    private static final class HostContext implements GameContext {
        final List<ServerEventListener> listeners = new CopyOnWriteArrayList<>();
        final AtomicBoolean subscriptionClosed = new AtomicBoolean();
        volatile int players;
        volatile boolean worldLoaded = true;

        @Override public int getOnlinePlayerCount() { return players; }

        @Override public boolean isDedicatedServer() { return true; }

        @Override public boolean isWorldLoaded() { return worldLoaded; }

        @Override public void sendMessageToAdmins(String message) { }

        @Override public void sendMessageToPlayers(String message) { }

        @Override public AutoCloseable subscribeServerEvents(ServerEventListener listener) {
            listeners.add(listener);
            return () -> {
                listeners.remove(listener);
                subscriptionClosed.set(true);
            };
        }

        void fire(ServerEventType type) {
            for (var listener : listeners) {
                switch (type) {
                    case SERVER_STARTED -> listener.onServerStarted();
                    case SERVER_EMPTY -> listener.onServerEmpty();
                    case SERVER_OCCUPIED -> listener.onServerOccupied();
                    default -> { }
                }
            }
        }
    }

    @BeforeEach
    void setUp() {
        clock = MutableClock.utc("2026-11-28T20:00:00Z");
        sink = new RecordingSink();
        executor = new VirtualExecutor();
        states = new ServerStateService();
        AdslConfig config = Fixtures.config(ZoneOffset.UTC, home);
        store = StateStore.open(home.resolve("state.txt"), true);
        engine = new SchedulerEngine(config, clock, sink, states, executor, store);
        host = new HostContext();
        adapter = new GameContextAdapter(host);
        states.attachPort("game-context", adapter);
    }

    @AfterEach
    void tearDown() {
        adapter.close();
        engine.close();
        store.close();
    }

    private void load(String source) {
        engine.load(List.of(Fixtures.script(source)));
    }

    @Test
    void nativeEmptyEventTriggersTheRuleOnce() {
        load("main { event(server.empty) -> backupJob.commit(now) }");
        assertTrue(adapter.subscribeEvents(engine::onServerEvent), "native subscription should be available");
        states.markExternalEdges(true);

        host.players = 2;
        engine.tick();
        assertEquals(0, sink.commits);

        host.players = 0;
        host.fire(ServerEventType.SERVER_EMPTY);
        assertEquals(1, sink.commits, "the host event should trigger the rule immediately");

        // 轮询刷新不得把同一次变化再推导一遍
        engine.tick();
        assertEquals(1, sink.commits);
        host.fire(ServerEventType.SERVER_EMPTY);
        assertEquals(2, sink.commits, "each independent host event is delivered");
    }

    @Test
    void nativeStartedAndPolledStartedDoNotDuplicate() {
        load("main { event(server.started) -> sendMessage.toAdmins(now, \"ready\") }");
        adapter.subscribeEvents(engine::onServerEvent);
        states.markExternalEdges(true);

        host.worldLoaded = true;
        host.fire(ServerEventType.SERVER_STARTED);
        assertEquals(1, sink.adminMessages.size());

        engine.tick(); // 状态刷新也会观察到“已加载”，必须被去重
        assertEquals(1, sink.adminMessages.size());
    }

    @Test
    void pollingRemainsTheFallbackWhenNativeEventsAreUnavailable() {
        load("main { event(server.empty) -> backupJob.commit(now) }");
        // 未订阅：等价于宿主没有提供事件能力
        states.markExternalEdges(false);

        host.players = 1;
        engine.tick();
        host.players = 0;
        engine.tick();
        assertEquals(1, sink.commits, "polling fallback should still detect the edge");
    }

    @Test
    void subscribesThroughAPrivateHostImplementation() {
        // 宿主把 GameContext 实现成公共适配层里的私有内部类；跨包反射必须走接口方法
        var subscriptions = new java.util.concurrent.atomic.AtomicInteger();
        var adapter = new GameContextAdapter(
            io.github.wjiangzhi.zakobakadsl.fixture.HostFixtures.privateContext(subscriptions));
        try {
            assertTrue(adapter.subscribeEvents(type -> { }),
                "a private host implementation must still accept the listener");
            assertEquals(1, subscriptions.get());
        } finally {
            adapter.close();
        }
    }

    @Test
    void closingTheAdapterStopsDelivery() {
        load("main { event(server.empty) -> backupJob.commit(now) }");
        adapter.subscribeEvents(engine::onServerEvent);
        states.markExternalEdges(true);

        host.players = 1;
        engine.tick();
        adapter.close();

        host.players = 0;
        host.fire(ServerEventType.SERVER_EMPTY);
        assertTrue(sink.commits == 0, "no event may be delivered after the adapter is closed");
        assertTrue(host.subscriptionClosed.get(), "the host subscription should be released");
    }
}
