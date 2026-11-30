// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl;

import io.github.wjiangzhi.zakobakadsl.integration.AdslEntrypoint;
import io.github.wjiangzhi.zakobakadsl.testing.FakeBackupService;
import io.github.wjiangzhi.zakobakadsl.util.Log;
import io.github.zct_studio.barusikozako.api.GameContext;
import io.github.zct_studio.barusikozako.api.ServerEventListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 装配层的冒烟测试：配置模板、脚本目录、默认资源、调度器与宿主网关一起启动。
 *
 * <p>只断言与时间无关的结果，避免依赖真实时钟。
 */
class ZakoBakAdslSmokeTest {
    @TempDir
    Path home;

    private String previousHome;
    private String previousConfig;

    @AfterEach
    void tearDown() {
        ZakoBakAdsl.stop();
        Log.setHostSink(null);
        restore("zakobakadsl.home", previousHome);
        restore("zakobakadsl.config", previousConfig);
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }

    @Test
    void startsLoadsScriptsAndReleasesTemplates() throws IOException {
        previousHome = System.getProperty("zakobakadsl.home");
        previousConfig = System.getProperty("zakobakadsl.config");
        System.setProperty("zakobakadsl.home", home.toString());
        System.setProperty("zakobakadsl.config", "config/zakobakadsl/config.yml");

        Path scripts = home.resolve("config/zakobakadsl/scripts");
        Files.createDirectories(scripts);
        Files.writeString(scripts.resolve("daily.bsza"), """
            main { cron { "0 0 4 29 2 *" } -> backupJob.commit(now) }

            main { event(backup.failed) -> sendMessage.toAdmins(now, "backup failed") }

            lifecycle(day) {
                cond { empty } -> backupJob.commit(now)
            }
            """, StandardCharsets.UTF_8);

        FakeBackupService service = new FakeBackupService();
        ZakoBakAdsl.attach(service);

        assertTrue(ZakoBakAdsl.instance().running(), "the extension should be running");
        String summary = ZakoBakAdsl.instance().summary();
        assertTrue(summary.contains("1 cron"), () -> "unexpected summary: " + summary);
        assertTrue(summary.contains("1 lifecycle"), () -> "unexpected summary: " + summary);
        assertTrue(summary.contains("1 event"), () -> "unexpected summary: " + summary);

        assertTrue(Files.exists(home.resolve("config/zakobakadsl/config.yml")));
        assertTrue(Files.exists(scripts.resolve("README.md")));
        assertTrue(Files.exists(scripts.resolve("default.bsza.example")));
        assertTrue(service.submissions.isEmpty(), "loading a script must not start a backup");

        ZakoBakAdsl.stop();
        assertFalse(ZakoBakAdsl.instance().running());
        assertTrue(service.subscriptionClosed, "the task subscription should be released on shutdown");
    }

    @Test
    void reattachesWhenTheHostDeliversANewSession() throws IOException {
        previousHome = System.getProperty("zakobakadsl.home");
        System.setProperty("zakobakadsl.home", home.toString());

        Path scripts = home.resolve("config/zakobakadsl/scripts");
        Files.createDirectories(scripts);
        Files.writeString(scripts.resolve("daily.bsza"), """
            main { cron { "0 0 4 29 2 *" } -> backupJob.commit(now) }
            """, StandardCharsets.UTF_8);

        FakeBackupService first = new FakeBackupService();
        ZakoBakAdsl.attach(first);
        assertTrue(ZakoBakAdsl.instance().running());
        assertTrue(first.listener != null, "the first session should be subscribed");

        // 单人存档退出再进入：宿主会在同一 JVM 内再次交付服务与上下文
        FakeBackupService second = new FakeBackupService();
        ZakoBakAdsl.attach(second);

        assertTrue(ZakoBakAdsl.instance().running(), "the extension should run on the new session");
        assertTrue(first.subscriptionClosed, "the previous session must be released");
        assertTrue(second.listener != null, "the new session should be subscribed");
        assertTrue(ZakoBakAdsl.instance().summary().contains("1 cron"),
            () -> "scripts should be reloaded: " + ZakoBakAdsl.instance().summary());
    }

    @Test
    void staysIdleWhenDisabled() throws IOException {
        previousHome = System.getProperty("zakobakadsl.home");
        previousConfig = System.getProperty("zakobakadsl.config");
        System.setProperty("zakobakadsl.home", home.toString());

        Path config = home.resolve("config/zakobakadsl/config.yml");
        Files.createDirectories(config.getParent());
        Files.writeString(config, "enabled: false\n", StandardCharsets.UTF_8);

        FakeBackupService service = new FakeBackupService();
        SimpleGameContext staged = new SimpleGameContext();
        ZakoBakAdsl.attachGameContext(staged);
        ZakoBakAdsl.attach(service);

        assertFalse(ZakoBakAdsl.instance().running(), "a disabled extension must not report itself as running");
        assertTrue(ZakoBakAdsl.instance().summary().contains("stopped"));
        assertFalse(Files.exists(home.resolve("config/zakobakadsl/scripts/README.md")),
            "a disabled extension must not touch the script directory");
        int logCountAfterDisable = service.logs.size();
        Log.info("after disabled startup");
        assertEquals(logCountAfterDisable, service.logs.size(),
            "disabled startup must release Log.hostSink");
    }

    @Test
    void preservesGameContextDeliveredBeforeNewBackupServiceSession() throws Exception {
        previousHome = System.getProperty("zakobakadsl.home");
        System.setProperty("zakobakadsl.home", home.toString());

        Path scripts = home.resolve("config/zakobakadsl/scripts");
        Files.createDirectories(scripts);
        Files.writeString(scripts.resolve("events.bsza"), """
            main { event(server.empty) -> backupJob.commit(now) }
            """, StandardCharsets.UTF_8);

        AdslEntrypoint entrypoint = new AdslEntrypoint();
        FakeBackupService firstService = new FakeBackupService();
        SimpleGameContext firstContext = new SimpleGameContext();
        entrypoint.onBackupService(firstService);
        entrypoint.onGameContext(firstContext);
        assertEquals(1, firstContext.listeners.size());

        // 新会话先交付 ctx2，再交付 svc2
        SimpleGameContext secondContext = new SimpleGameContext();
        entrypoint.onGameContext(secondContext);
        assertEquals(0, firstContext.listeners.size(), "first context subscription must be closed");

        CountDownLatch submitted = new CountDownLatch(1);
        FakeBackupService secondDelegate = new FakeBackupService();
        io.github.zct_studio.barusikozako.api.BackupService secondService =
            (io.github.zct_studio.barusikozako.api.BackupService) java.lang.reflect.Proxy.newProxyInstance(
                FakeBackupService.class.getClassLoader(),
                new Class<?>[]{io.github.zct_studio.barusikozako.api.BackupService.class},
                (proxy, method, args) -> {
                    Object result = method.invoke(secondDelegate, args);
                    if ("submit".equals(method.getName())) submitted.countDown();
                    return result;
                });
        entrypoint.onBackupService(secondService);

        assertTrue(ZakoBakAdsl.instance().running());
        assertTrue(ZakoBakAdsl.instance().summary().contains("state source: game-context"),
            () -> "expected game-context on second session, got: " + ZakoBakAdsl.instance().summary());
        assertEquals(1, secondContext.listeners.size(),
            "ctx2 must have exactly one active listener bound to the new session");

        secondContext.players = 0;
        secondContext.fireEmpty();
        assertTrue(submitted.await(2, TimeUnit.SECONDS), "ctx2 events must drive the new session");
        assertEquals(0, firstService.submissions.size(), "old session must receive no submissions");
        assertEquals(1, secondDelegate.submissions.size(), "ctx2 events must submit to the new session");
    }

    @Test
    void doesNotCarryOverDeadGameContextToNewSession() throws IOException {
        previousHome = System.getProperty("zakobakadsl.home");
        System.setProperty("zakobakadsl.home", home.toString());

        FakeBackupService firstService = new FakeBackupService();
        SimpleGameContext deadContext = new SimpleGameContext();
        ZakoBakAdsl.attach(firstService);
        ZakoBakAdsl.attachGameContext(deadContext);
        assertTrue(ZakoBakAdsl.instance().summary().contains("state source: game-context"));

        // 旧世界已卸载：上下文读取开始抛异常
        deadContext.dead = true;
        FakeBackupService secondService = new FakeBackupService();
        ZakoBakAdsl.attach(secondService);

        assertTrue(ZakoBakAdsl.instance().running());
        assertTrue(ZakoBakAdsl.instance().summary().contains("state source: none"),
            () -> "dead context must not carry over: " + ZakoBakAdsl.instance().summary());
    }

    @Test
    void closesSlpProbeWhenGameContextArrivesLater() throws Exception {
        previousHome = System.getProperty("zakobakadsl.home");
        System.setProperty("zakobakadsl.home", home.toString());

        Path config = home.resolve("config/zakobakadsl/config.yml");
        Files.createDirectories(config.getParent());
        Files.writeString(config, "server:\n  slpFallback: 127.0.0.1:65534\n", StandardCharsets.UTF_8);

        FakeBackupService service = new FakeBackupService();
        ZakoBakAdsl.attach(service);
        assertTrue(ZakoBakAdsl.instance().summary().contains("state source: server-list-ping"));
        assertTrue(hasLiveSlpThread(), "SLP probe thread should be running before GameContext arrives");

        SimpleGameContext context = new SimpleGameContext();
        assertDoesNotThrow(() -> ZakoBakAdsl.attachGameContext(context));
        assertTrue(ZakoBakAdsl.instance().summary().contains("state source: game-context"));

        long deadline = System.nanoTime() + 2_000_000_000L;
        while (hasLiveSlpThread() && System.nanoTime() < deadline) {
            Thread.sleep(20L);
        }
        assertFalse(hasLiveSlpThread(), "SLP probe thread must terminate once GameContext replaces it");
    }

    @Test
    void toleratesInvalidConfigPathOverrideAndFormatsActionableHostLogs() throws IOException {
        previousHome = System.getProperty("zakobakadsl.home");
        previousConfig = System.getProperty("zakobakadsl.config");
        System.setProperty("zakobakadsl.home", home.toString());
        System.setProperty("zakobakadsl.config", "bad\0config.yml");

        FakeBackupService service = new FakeBackupService();
        assertDoesNotThrow(() -> ZakoBakAdsl.attach(service));
        assertTrue(ZakoBakAdsl.instance().running());
        assertTrue(service.logs.stream().anyMatch(line -> line.startsWith("WARN ") && line.contains("zakobakadsl.config")),
            () -> "logs: " + service.logs);

        List<String> captured = new ArrayList<>();
        Log.setHostSink((level, message) -> captured.add(level + " " + message));
        AtomicInteger debugEvaluations = new AtomicInteger();
        Log.debug(() -> {
            debugEvaluations.incrementAndGet();
            return "diagnostic details";
        });
        Exception root = new IOException("disk full");
        RuntimeException top = new IllegalStateException("cannot write state", root);
        Log.error("Persist failed", top);

        assertEquals(1, debugEvaluations.get());
        assertTrue(captured.contains("DEBUG diagnostic details"), () -> "captured: " + captured);
        String errorLine = captured.stream().filter(line -> line.startsWith("ERROR ")).findFirst().orElse("");
        assertTrue(errorLine.contains("IllegalStateException: cannot write state"), () -> "errorLine: " + errorLine);
        assertTrue(errorLine.contains("ZakoBakAdslSmokeTest"), () -> "errorLine: " + errorLine);
        assertTrue(errorLine.contains("caused by IOException: disk full"), () -> "errorLine: " + errorLine);
    }

    @Test
    void exposesStatusSnapshotWhileRunning() {
        previousHome = System.getProperty("zakobakadsl.home");
        System.setProperty("zakobakadsl.home", home.toString());

        FakeBackupService service = new FakeBackupService();
        ZakoBakAdsl.attach(service);
        var snapshot = ZakoBakAdsl.instance().statusSnapshot();
        assertTrue(snapshot.isPresent());
        assertFalse(snapshot.get().closed());
        assertTrue(snapshot.get().formatReport().contains("ZakoBakADSL Status @"));
    }

    private static boolean hasLiveSlpThread() {
        return Thread.getAllStackTraces().keySet().stream()
            .anyMatch(thread -> thread.isAlive() && "ZakoBakADSL SLP probe".equals(thread.getName()));
    }

    private static final class SimpleGameContext implements GameContext {
        final List<ServerEventListener> listeners = new CopyOnWriteArrayList<>();
        volatile int players = 1;
        volatile boolean dead;

        @Override
        public int getOnlinePlayerCount() {
            if (dead) throw new IllegalStateException("world stopped");
            return players;
        }

        @Override public boolean isDedicatedServer() { return true; }

        @Override public boolean isWorldLoaded() { return !dead; }

        @Override public void sendMessageToAdmins(String message) { }

        @Override public void sendMessageToPlayers(String message) { }

        @Override
        public AutoCloseable subscribeServerEvents(ServerEventListener listener) {
            listeners.add(listener);
            return () -> listeners.remove(listener);
        }

        void fireEmpty() {
            listeners.forEach(ServerEventListener::onServerEmpty);
        }
    }
}
