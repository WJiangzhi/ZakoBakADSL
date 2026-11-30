// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.host;

import io.github.wjiangzhi.zakobakadsl.model.ServerEventType;
import io.github.wjiangzhi.zakobakadsl.model.ServerState;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerStateServiceTest {

    @Test
    void tracksCurrentStateAndDerivesStartedEmptyAndOccupiedEdges() {
        ServerStateService service = new ServerStateService();
        assertFalse(service.attached());
        assertFalse(service.current().available());

        AtomicReference<ServerState> live = new AtomicReference<>(new ServerState(true, 2, true, true));
        service.attachPort("test-port", live::get);
        assertTrue(service.attached());
        assertEquals("test-port", service.sourceName());

        ServerStateService.Refresh first = service.refresh();
        assertTrue(first.state().available());
        assertEquals(2, service.current().onlineCount());
        assertEquals(List.of(ServerEventType.SERVER_STARTED), first.events());
        assertTrue(service.startedEmitted());

        live.set(new ServerState(true, 0, true, true));
        ServerStateService.Refresh second = service.refresh();
        assertEquals(List.of(ServerEventType.SERVER_EMPTY), second.events());

        live.set(new ServerState(true, 1, true, true));
        ServerStateService.Refresh third = service.refresh();
        assertEquals(List.of(ServerEventType.SERVER_OCCUPIED), third.events());
    }

    @Test
    void concurrentPortReplacementDoesNotCarryOverInFlightFailureFromOldPort() throws Exception {
        ServerStateService service = new ServerStateService();
        CountDownLatch inRead = new CountDownLatch(1);
        CountDownLatch proceedFail = new CountDownLatch(1);

        service.attachPort("old-port", () -> {
            inRead.countDown();
            try {
                proceedFail.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("old session ended");
        });

        Thread reader = new Thread(service::refresh, "old-port-refresh");
        reader.start();
        assertTrue(inRead.await(2, TimeUnit.SECONDS));

        // 在旧端口阻塞读取期间切换到新端口，随后让旧端口抛异常返回
        service.attachPort("new-port", () -> new ServerState(true, 3, true, true));
        proceedFail.countDown();
        reader.join(2_000L);

        assertEquals("new-port", service.sourceName());
        assertFalse(service.sessionLost());

        // 连续再失败 29 次也不会误触发 sessionLost（阈值 30，说明旧端口那次失败没有污染新端口计数）
        service.attachPort("failing-port", () -> {
            throw new IllegalStateException("transient");
        });
        for (int i = 0; i < 29; i++) {
            service.refresh();
        }
        assertFalse(service.sessionLost());
        service.refresh();
        assertTrue(service.sessionLost());
    }
}
