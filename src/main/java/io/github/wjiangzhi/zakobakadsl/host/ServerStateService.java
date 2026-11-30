// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.host;

import io.github.wjiangzhi.zakobakadsl.model.ServerEventType;
import io.github.wjiangzhi.zakobakadsl.model.ServerState;
import io.github.wjiangzhi.zakobakadsl.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * 服务器状态读取与边沿检测。
 *
 * <p>状态来源按优先级选择：宿主提供的 {@code GameContext}（进程内读取）优先，
 * 其次是可选的 Server List Ping 回退。查询失败一律视为“状态不可用”，
 * 由调度器跳过依赖该状态的条件；绝不把查询失败当成“无人在线”。
 */
public final class ServerStateService {

    /** 状态读取端口；实现必须及时返回，不得阻塞。 */
    @FunctionalInterface
    public interface Port {
        ServerState read();
    }

    /** 一次刷新得到的状态与由状态推导出的事件。 */
    public record Refresh(ServerState state, List<ServerEventType> events) {
        public Refresh {
            events = List.copyOf(events);
        }
    }

    /** 首次失败立即记录，之后每 5 分钟最多一条，避免长期不可用时刷屏。 */
    private static final long FAILURE_LOG_INTERVAL_MILLIS = 300_000L;
    /**
     * 连续读取失败多少次后判定宿主会话已经结束。
     * 以默认 500ms 的检查间隔计算约 15 秒，足够区分短暂抖动与真正的会话结束。
     */
    private static final int SESSION_LOST_FAILURES = 30;

    private final Object lock = new Object();
    private volatile Port port;
    private volatile String portName = "none";
    private volatile boolean externalEdges;

    private volatile ServerState lastAvailable;
    private volatile boolean startedEmitted;
    private long lastFailureLogAt;
    private long failureCount;
    /** 连续读取失败次数；成功一次即清零 */
    private volatile int consecutiveFailures;

    /** 安装状态读取端口。重复安装时后者的优先级更高。 */
    public void attachPort(String name, Port source) {
        String resolvedName = name == null ? "unknown" : name;
        synchronized (lock) {
            this.port = source;
            this.portName = resolvedName;
            this.consecutiveFailures = 0;
        }
        Log.info("Server state source: {0}", resolvedName);
    }

    public boolean attached() {
        return port != null;
    }

    public String sourceName() {
        return portName;
    }

    /**
     * 宿主是否已经通过事件回调发布在线人数边沿。
     *
     * <p>为 true 时本类不再重复推导 {@code server.empty} / {@code server.occupied}，
     * 避免同一次变化产生两条事件。
     */
    public void markExternalEdges(boolean available) {
        this.externalEdges = available;
    }

    /** 最近一次成功读取的状态；没有可用状态时返回不可用。 */
    public ServerState current() {
        ServerState state = lastAvailable;
        return state == null ? ServerState.unavailable() : state;
    }

    /**
     * 读取一次状态并推导事件。
     *
     * <p>{@code server.started} 以“首次观察到世界已加载”为准，无论边沿是否由宿主发布，
     * 这样即使宿主只提供状态、不提供启动回调，事件仍然可用。
     */
    public Refresh refresh() {
        Port source;
        String sourceLabel;
        synchronized (lock) {
            source = port;
            sourceLabel = portName;
        }
        if (source == null) {
            return new Refresh(ServerState.unavailable(), List.of());
        }

        ServerState state;
        Throwable readFailure = null;
        try {
            state = source.read();
            if (state == null) state = ServerState.unavailable();
        } catch (RuntimeException | LinkageError failure) {
            readFailure = failure;
            state = ServerState.unavailable();
        }

        List<ServerEventType> events = new ArrayList<>(2);
        long logCount = 0;
        synchronized (lock) {
            if (readFailure != null) {
                if (port == source) {
                    consecutiveFailures++;
                    failureCount++;
                    long now = System.currentTimeMillis();
                    boolean first = failureCount == 1;
                    if (first || now - lastFailureLogAt >= FAILURE_LOG_INTERVAL_MILLIS) {
                        lastFailureLogAt = now;
                        logCount = failureCount;
                    }
                }
            } else if (state.available()) {
                if (port == source) {
                    consecutiveFailures = 0;
                }
                if (!externalEdges && lastAvailable != null) {
                    if (lastAvailable.onlineCount() > 0 && state.onlineCount() == 0) {
                        events.add(ServerEventType.SERVER_EMPTY);
                    }
                    if (lastAvailable.onlineCount() == 0 && state.onlineCount() > 0) {
                        events.add(ServerEventType.SERVER_OCCUPIED);
                    }
                }
                if (!startedEmitted && state.worldLoaded()) {
                    startedEmitted = true;
                    events.add(ServerEventType.SERVER_STARTED);
                }
                lastAvailable = state;
            }
        }
        if (logCount > 0 && readFailure != null) {
            String message = readFailure.getMessage();
            Log.warn("Server state is unavailable ({0} failed read(s), source {1}): {2}. "
                + "Conditions that depend on empty/onlines are skipped; this is expected while the server "
                + "is stopping, and recovers with the next session.",
                logCount, sourceLabel, message == null ? readFailure.getClass().getSimpleName() : message);
        }
        return new Refresh(state, events);
    }

    public boolean startedEmitted() {
        return startedEmitted;
    }

    /**
     * 宿主会话是否已经结束。
     *
     * <p>判定依据是状态来源连续读取失败：世界卸载或服务端停止后，宿主上下文会拒绝查询。
     * 会话结束后调度器应暂停派发，直到新会话重新交付服务与上下文。
     */
    public boolean sessionLost() {
        synchronized (lock) {
            return port != null && consecutiveFailures >= SESSION_LOST_FAILURES;
        }
    }

    public void markStarted() {
        synchronized (lock) {
            startedEmitted = true;
        }
    }
}
