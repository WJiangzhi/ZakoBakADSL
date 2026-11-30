// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl;

import io.github.wjiangzhi.zakobakadsl.config.AdslConfig;
import io.github.wjiangzhi.zakobakadsl.config.ConfigLoader;
import io.github.wjiangzhi.zakobakadsl.config.ConfigTemplate;
import io.github.wjiangzhi.zakobakadsl.host.GameContextAdapter;
import io.github.wjiangzhi.zakobakadsl.host.HostGateway;
import io.github.wjiangzhi.zakobakadsl.host.ServerStateService;
import io.github.wjiangzhi.zakobakadsl.host.SlpProbe;
import io.github.wjiangzhi.zakobakadsl.model.ServerEventType;
import io.github.wjiangzhi.zakobakadsl.persist.StateStore;
import io.github.wjiangzhi.zakobakadsl.schedule.SchedulerEngine;
import io.github.wjiangzhi.zakobakadsl.schedule.ThreadedDelayedExecutor;
import io.github.wjiangzhi.zakobakadsl.script.ScriptLoader;
import io.github.wjiangzhi.zakobakadsl.util.Log;
import io.github.zct_studio.barusikozako.api.BackupService;
import io.github.zct_studio.barusikozako.api.GameContext;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 扩展的生命周期与装配。
 *
 * <p>只依赖公共 API 与 JDK：不引用任何加载器或 Minecraft 类，因此同一份产物可以放进
 * Fabric、Quilt、Forge 与 NeoForge。<b>不依赖 Minecraft Tick</b>：调度由独立守护线程驱动，
 * 服务器暂停或无人时时间与任务状态照常维护。
 */
public final class ZakoBakAdsl {
    private static final ZakoBakAdsl INSTANCE = new ZakoBakAdsl();
    private static final String DEFAULT_CONFIG = "config/zakobakadsl/config.yml";
    private static final long TICK_FAILURE_LOG_INTERVAL = 60_000L;

    private final Object lifecycle = new Object();
    private boolean running;
    private boolean shutdownHookInstalled;

    private volatile AdslConfig config;
    private StateStore stateStore;
    private volatile ServerStateService serverState;
    private GameContextAdapter gameContext;
    private GameContext activeContext;
    private SlpProbe slpProbe;
    private HostGateway host;
    private volatile SchedulerEngine engine;
    private ThreadedDelayedExecutor delayed;
    private ScheduledExecutorService ticker;
    private volatile ScriptLoader loader;
    private GameContext pendingContext;
    private volatile long fingerprint;
    private volatile long configFingerprint;
    private volatile int scriptCount;
    private volatile long lastTickFailureLog;

    private ZakoBakAdsl() {}

    /** 由加载器集成调用。 */
    public static void attach(BackupService service) {
        INSTANCE.install(service);
    }

    /** 由宿主在交付 GameContext 时调用。 */
    public static void attachGameContext(GameContext context) {
        INSTANCE.installGameContext(context);
    }

    public static ZakoBakAdsl instance() {
        return INSTANCE;
    }

    /** 返回当前调度器的只读状态快照（未启动时返回空）。 */
    public Optional<SchedulerEngine.StatusSnapshot> statusSnapshot() {
        SchedulerEngine current = engine;
        return current == null ? Optional.empty() : Optional.of(current.statusSnapshot());
    }

    private void install(BackupService service) {
        if (service == null) return;
        synchronized (lifecycle) {
            GameContext carryOver = pendingContext;
            boolean reattaching = running;
            if (running) {
                // 单人存档退出/重进、或同一进程内的新服务端会话会再次交付服务。
                // 若新会话先交付了健康的 GameContext 再交付 BackupService，需要保留该引用并在新会话上重新绑定。
                if (carryOver == null && activeContext != null && canCarryOverContextLocked(activeContext)) {
                    carryOver = activeContext;
                }
                running = false;
                stopLocked();
            }
            pendingContext = carryOver;
            // 先接上宿主日志通道：第一条会话日志与 "starting" 都要能出现在 latest.log 里，
            // 否则脚本诊断与会话状态只有控制台可见，用户无法排查。
            Log.setHostSink((level, text) -> service.log(logLevel(level), text));
            if (reattaching) {
                Log.info("A new host session delivered a backup service; re-attaching the automation runtime");
            }
            try {
                running = start(service);
            } catch (Throwable failure) {
                Log.error("ZakoBakADSL did not start", failure);
                stopLocked();
            }
        }
    }

    /** 启动装配；配置关闭时返回 {@code false}，表示没有真正运行。 */
    private boolean start(BackupService service) throws IOException {
        Path base = resolveBaseDirectory();
        Path home = base;
        String homeOverride = System.getProperty("zakobakadsl.home");
        if (homeOverride != null && !homeOverride.isBlank()) {
            home = resolve(base, homeOverride, base, "zakobakadsl.home");
        }

        Path defaultConfig = home.resolve(DEFAULT_CONFIG).normalize();
        String configOverride = System.getProperty("zakobakadsl.config");
        Path configFile = (configOverride == null || configOverride.isBlank())
            ? defaultConfig
            : resolve(home, configOverride, defaultConfig, "zakobakadsl.config");
        ConfigTemplate.createIfMissing(configFile);

        config = ConfigLoader.load(configFile, home);
        Log.info("ZakoBakADSL {0} starting ({1})", version(), config.describe());
        if (!config.enabled()) {
            Log.info("Automation is disabled in {0}", configFile);
            stopLocked();
            return false;
        }

        stateStore = StateStore.open(config.stateFile(), config.persistenceEnabled());
        serverState = new ServerStateService();

        if (pendingContext != null) {
            GameContext initialContext = pendingContext;
            pendingContext = null;
            attachContextLocked(initialContext);
        } else if (!config.slpFallback().isBlank()) {
            SlpProbe.create(config.slpFallback(), Math.max(5_000L, config.tickMillis() * 4L)).ifPresent(probe -> {
                slpProbe = probe;
                probe.start();
                serverState.attachPort("server-list-ping", probe);
            });
        }
        if (!serverState.attached()) {
            Log.warn("No server state source is available yet. Conditions that use empty/onlines stay inactive "
                + "until the host delivers a GameContext.");
        }

        host = new HostGateway(service, config);
        delayed = new ThreadedDelayedExecutor("ZakoBakADSL delayed actions");
        engine = new SchedulerEngine(config, Clock.systemUTC(), host, serverState, delayed, stateStore);
        host.bindBackupEvents(engine::onBackupEvent);
        host.start();

        loader = new ScriptLoader(config.directory());
        configFingerprint = fingerprintConfig(config.configFile());
        reload(true);
        engine.setHotReload(config.hotReload() ? config.hotReloadSeconds() : 0, this::reloadIfChanged);

        ticker = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ZakoBakADSL scheduler");
            thread.setDaemon(true);
            return thread;
        });
        ticker.scheduleWithFixedDelay(this::safeTick, 0L, config.tickMillis(), TimeUnit.MILLISECONDS);
        installShutdownHook();
        Log.info("ZakoBakADSL is ready: {0} script(s), {1} block(s)", scriptCount, engine.summary());
        return true;
    }

    // ------------------------------------------------------------------ 脚本

    private void reload(boolean initial) {
        ScriptLoader current = loader;
        SchedulerEngine scheduler = engine;
        if (current == null || scheduler == null) return;
        ScriptLoader.Loaded loaded = current.load();
        if (!initial && engine != scheduler) return;
        fingerprint = loaded.fingerprint();
        scriptCount = loaded.scripts().size();
        scheduler.recordDiagnostics(loaded.diagnostics());
        scheduler.load(loaded.scripts());
        if (initial) {
            Log.info("Loaded {0} automation script(s) with {1} diagnostic(s)", scriptCount,
                loaded.diagnostics().size());
        } else {
            Log.info("Reloaded automation scripts: {0} script(s), {1} diagnostic(s)", scriptCount,
                loaded.diagnostics().size());
        }
    }

    private void reloadIfChanged() {
        reloadConfigIfChanged();
        ScriptLoader current = loader;
        if (current == null) return;
        long observed = current.fingerprint();
        if (observed == fingerprint) return;
        Log.info("Automation directory changed; reloading");
        reload(false);
    }

    private void reloadConfigIfChanged() {
        AdslConfig active = config;
        SchedulerEngine scheduler = engine;
        if (active == null || scheduler == null || active.configFile() == null) return;
        long observed = fingerprintConfig(active.configFile());
        if (observed == 0L || observed == configFingerprint) return;
        configFingerprint = observed;
        try {
            AdslConfig reloaded = ConfigLoader.load(active.configFile(), active.home());
            if (engine != scheduler) return;
            scheduler.updateConfig(reloaded);
            this.config = new AdslConfig(
                active.enabled(), active.zone(), active.home(), active.configFile(),
                active.directory(), active.stateFile(), active.tickMillis(),
                reloaded.catchUp(), reloaded.messagePrefix(), reloaded.repository(), reloaded.source(),
                reloaded.guardMaxTriggers(), reloaded.guardWindowSeconds(), reloaded.guardSuspend(),
                active.persistenceEnabled(), reloaded.hotReload(), reloaded.hotReloadSeconds(),
                active.slpFallback());
            Log.info("Hot-reloaded configuration: catchUp={0}, messagePrefix=\"{1}\", guard={2}/{3}s({4}), hotReload={5}({6}s)",
                reloaded.catchUp(), reloaded.messagePrefix(), reloaded.guardMaxTriggers(),
                reloaded.guardWindowSeconds(), reloaded.guardSuspend() ? "suspend" : "notify",
                reloaded.hotReload(), reloaded.hotReloadSeconds());
        } catch (IOException | RuntimeException failure) {
            Log.warn("Unable to hot-reload configuration {0}: {1}", active.configFile(), failure.getMessage());
        }
    }

    private static long fingerprintConfig(Path file) {
        if (file == null || Files.notExists(file)) return 0L;
        try {
            byte[] bytes = Files.readAllBytes(file);
            long hash = 1_469_598_103_934_665_603L;
            for (byte b : bytes) {
                hash ^= (b & 0xffL);
                hash *= 1_099_511_628_211L;
            }
            return hash == 0L ? 1L : hash;
        } catch (IOException failure) {
            return 0L;
        }
    }

    private void safeTick() {
        SchedulerEngine current = engine;
        if (current == null) return;
        try {
            current.tick();
        } catch (RuntimeException | LinkageError failure) {
            long now = System.currentTimeMillis();
            if (now - lastTickFailureLog < TICK_FAILURE_LOG_INTERVAL) return;
            lastTickFailureLog = now;
            Log.error("Scheduler tick failed; the scheduler keeps running", failure);
        }
    }

    // ------------------------------------------------------------------ 服务器状态

    private void installGameContext(GameContext context) {
        if (context == null) return;
        boolean refresh = false;
        synchronized (lifecycle) {
            if (!running || serverState == null) {
                pendingContext = context;
                Log.info("Game context received; it will be used as soon as automation starts");
                return;
            }
            attachContextLocked(context);
            pendingContext = null;
            refresh = true;
        }
        if (refresh) {
            safeTick();
        }
    }

    private void attachContextLocked(GameContext context) {
        if (slpProbe != null) {
            slpProbe.close();
            slpProbe = null;
        }
        if (gameContext != null) gameContext.close();
        activeContext = context;
        gameContext = new GameContextAdapter(context);
        serverState.attachPort("game-context", gameContext);
        boolean hostEvents = gameContext.subscribeEvents(this::onHostServerEvent);
        serverState.markExternalEdges(hostEvents);
        Log.info(hostEvents
            ? "Server events are published by the host"
            : "Server events are derived from the player count reported by the host");
    }

    private boolean canCarryOverContextLocked(GameContext context) {
        ServerStateService states = serverState;
        if (states != null && states.sessionLost()) return false;
        try {
            context.getOnlinePlayerCount();
            context.isDedicatedServer();
            context.isWorldLoaded();
            return true;
        } catch (RuntimeException | LinkageError deadContext) {
            return false;
        }
    }

    private void onHostServerEvent(ServerEventType type) {
        SchedulerEngine current = engine;
        if (current == null) return;
        try {
            current.onServerEvent(type);
        } catch (RuntimeException | LinkageError failure) {
            Log.warn("Unable to handle the server event {0}: {1}", type.literal(),
                failure.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------ 收尾

    private void installShutdownHook() {
        if (shutdownHookInstalled) return;
        shutdownHookInstalled = true;
        Thread hook = new Thread(ZakoBakAdsl::stop, "ZakoBakADSL shutdown");
        hook.setDaemon(false);
        try {
            Runtime.getRuntime().addShutdownHook(hook);
        } catch (IllegalStateException alreadyStopping) {
            Log.debug(() -> "JVM is already shutting down; the shutdown hook was not installed");
        }
    }

    /** 释放调度线程并落盘触发记录；可重复调用。 */
    public static void stop() {
        INSTANCE.stopInternal();
    }

    private void stopInternal() {
        synchronized (lifecycle) {
            running = false;
            stopLocked();
        }
    }

    private void stopLocked() {
        if (ticker != null) {
            ticker.shutdownNow();
            ticker = null;
        }
        if (engine != null) {
            engine.close();
            engine = null;
        }
        if (host != null) {
            host.close();
            host = null;
        }
        if (delayed != null) {
            delayed.close();
            delayed = null;
        }
        if (slpProbe != null) {
            slpProbe.close();
            slpProbe = null;
        }
        if (gameContext != null) {
            gameContext.close();
            gameContext = null;
        }
        activeContext = null;
        if (stateStore != null) {
            stateStore.close();
            stateStore = null;
        }
        serverState = null;
        loader = null;
        config = null;
        scriptCount = 0;
        // 上一个会话的上下文与日志句柄都可能已经失效，不能留给下一个会话
        pendingContext = null;
        Log.setHostSink(null);
    }

    /** 把扩展内部的日志级别映射到宿主 API 的级别。 */
    private static BackupService.LogLevel logLevel(String level) {
        if (level == null) return BackupService.LogLevel.INFO;
        return switch (level) {
            case "WARN" -> BackupService.LogLevel.WARN;
            case "ERROR" -> BackupService.LogLevel.ERROR;
            case "DEBUG" -> BackupService.LogLevel.DEBUG;
            case "TRACE" -> BackupService.LogLevel.TRACE;
            default -> BackupService.LogLevel.INFO;
        };
    }

    public boolean running() {
        synchronized (lifecycle) {
            return running;
        }
    }

    public String summary() {
        synchronized (lifecycle) {
            if (!running || engine == null) return "stopped";
            return engine.summary() + ", state source: " + serverState.sourceName();
        }
    }

    /**
     * 已发布版本以构建产物为准：优先读清单，其次读生成的资源，
     * 从裸 classpath 运行时回退到内置版本号。
     */
    public static String version() {
        String manifest = ZakoBakAdsl.class.getPackage().getImplementationVersion();
        if (manifest != null && !manifest.isBlank()) return manifest.strip();
        try (InputStream in = ZakoBakAdsl.class.getResourceAsStream("/zakobakadsl-version.properties")) {
            if (in != null) {
                Properties properties = new Properties();
                properties.load(in);
                String value = properties.getProperty("version");
                if (value != null && !value.isBlank()) return value.strip();
            }
        } catch (IOException ignored) {
            // 回退到内置版本
        }
        return "0.1.0";
    }

    private static Path resolveBaseDirectory() {
        String userDir = System.getProperty("user.dir", ".");
        try {
            return Path.of(userDir).toAbsolutePath().normalize();
        } catch (InvalidPathException invalid) {
            Path fallback = Path.of(".").toAbsolutePath().normalize();
            Log.warn("Invalid path in user.dir (''{0}''); falling back to {1}", userDir, fallback);
            return fallback;
        }
    }

    private static Path resolve(Path base, String path, Path fallback, String property) {
        try {
            Path candidate = Path.of(path);
            return candidate.isAbsolute() ? candidate.normalize() : base.resolve(candidate).normalize();
        } catch (InvalidPathException invalid) {
            Log.warn("Invalid path in {0} (''{1}''); falling back to {2}", property, path, fallback);
            return fallback;
        }
    }
}
