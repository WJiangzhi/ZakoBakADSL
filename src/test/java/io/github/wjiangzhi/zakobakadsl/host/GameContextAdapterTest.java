// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.host;

import io.github.wjiangzhi.zakobakadsl.model.ServerEventType;
import io.github.wjiangzhi.zakobakadsl.model.ServerState;
import io.github.zct_studio.barusikozako.api.GameContext;
import io.github.zct_studio.barusikozako.api.ServerEventListener;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 宿主交付的 GameContext 适配检查：使用真实公共 API 类型，覆盖正式接入后的读取与订阅路径。
 */
class GameContextAdapterTest {

    /** 模拟宿主的 GameContext 实现。 */
    private static class HostContext implements GameContext {
        private final List<ServerEventListener> listeners = new CopyOnWriteArrayList<>();
        private final AtomicBoolean closed = new AtomicBoolean();
        int players = 3;
        boolean dedicated = true;
        boolean worldLoaded = true;
        boolean failCounts;

        @Override public int getOnlinePlayerCount() {
            if (failCounts) throw new IllegalStateException("world unloading");
            return players;
        }

        @Override public boolean isDedicatedServer() { return dedicated; }

        @Override public boolean isWorldLoaded() { return worldLoaded; }

        @Override public void sendMessageToAdmins(String message) { }

        @Override public void sendMessageToPlayers(String message) { }

        @Override public AutoCloseable subscribeServerEvents(ServerEventListener listener) {
            listeners.add(listener);
            return () -> {
                listeners.remove(listener);
                closed.set(true);
            };
        }

        void fireEmpty() { listeners.forEach(ServerEventListener::onServerEmpty); }

        void fireOccupied() { listeners.forEach(ServerEventListener::onServerOccupied); }

        void fireStarted() { listeners.forEach(ServerEventListener::onServerStarted); }
    }

    @Test
    void readsTheHostState() {
        HostContext host = new HostContext();
        GameContextAdapter adapter = new GameContextAdapter(host);
        ServerState state = adapter.read();
        assertTrue(state.available());
        assertEquals(3, state.onlineCount());
        assertTrue(state.dedicated());
        assertTrue(state.worldLoaded());

        host.players = 0;
        host.dedicated = false;
        host.worldLoaded = false;
        ServerState updated = adapter.read();
        assertEquals(0, updated.onlineCount());
        assertFalse(updated.dedicated());
        assertFalse(updated.worldLoaded());
    }

    @Test
    void propagatesHostFailuresInsteadOfReportingAnEmptyServer() {
        HostContext host = new HostContext();
        host.failCounts = true;
        GameContextAdapter adapter = new GameContextAdapter(host);
        assertThrows(IllegalStateException.class, adapter::read);
    }

    @Test
    void subscribesToNativeServerEvents() {
        HostContext host = new HostContext();
        GameContextAdapter adapter = new GameContextAdapter(host);
        List<ServerEventType> received = new ArrayList<>();

        assertTrue(adapter.subscribeEvents(received::add), "the host listener should be accepted");
        host.fireStarted();
        host.fireEmpty();
        host.fireOccupied();

        assertEquals(List.of(ServerEventType.SERVER_STARTED, ServerEventType.SERVER_EMPTY,
            ServerEventType.SERVER_OCCUPIED), received);
    }

    @Test
    void closingTheAdapterReleasesTheHostSubscription() {
        HostContext host = new HostContext();
        GameContextAdapter adapter = new GameContextAdapter(host);
        List<ServerEventType> received = new ArrayList<>();
        adapter.subscribeEvents(received::add);

        adapter.close();
        host.fireEmpty();

        assertTrue(received.isEmpty(), "no event may be delivered after closing");
        assertTrue(host.closed.get(), "the host subscription should be released");
    }

    @Test
    void fallsBackWhenTheHostRejectsTheListener() {
        GameContext rejecting = new HostContext() {
            @Override public AutoCloseable subscribeServerEvents(ServerEventListener listener) {
                throw new UnsupportedOperationException("events unavailable");
            }
        };
        GameContextAdapter adapter = new GameContextAdapter(rejecting);
        assertFalse(adapter.subscribeEvents(type -> { }), "a rejected listener must report failure");
    }

    @Test
    void resolvesInterfaceMethodAcrossAbstractSuperclassAndSubinterface() {
        var subscriptions = new java.util.concurrent.atomic.AtomicInteger();
        GameContext context = io.github.wjiangzhi.zakobakadsl.fixture.HostFixtures
            .inheritedPrivateContext(subscriptions);
        assertEquals(0, context.getClass().getInterfaces().length,
            "fixture must exercise superclass/superinterface traversal");
        try (GameContextAdapter adapter = new GameContextAdapter(context)) {
            assertTrue(adapter.subscribeEvents(type -> { }));
            assertEquals(1, subscriptions.get());
        }
    }
}
