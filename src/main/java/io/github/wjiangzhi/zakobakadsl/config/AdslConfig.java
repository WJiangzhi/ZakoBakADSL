// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.config;

import java.nio.file.Path;
import java.time.ZoneId;

/**
 * 运行配置。
 *
 * @param enabled           关闭后扩展不加载任何脚本，也不启动调度
 * @param zone              统一时区，Cron、生命周期边界、date 与 time 都使用它
 * @param home              游戏根目录（或 {@code -Dzakobakadsl.home} 指定的目录）
 * @param configFile        本文件路径
 * @param directory         脚本目录，默认 {@code config/zakobakadsl/scripts}
 * @param stateFile         触发记录文件
 * @param tickMillis        调度的检查间隔；与 Minecraft Tick 无关
 * @param catchUp           是否对 {@code time.is(...)} 条件执行错过触发回补
 * @param messagePrefix     消息前缀，空字符串表示不加前缀
 * @param repository        备份仓库标识，空字符串表示使用 API 报告的唯一仓库
 * @param source            宿主要求的备份来源标识
 * @param guardMaxTriggers  事件链保护：窗口内允许的最大触发次数
 * @param guardWindowSeconds 事件链保护的滑动窗口长度
 * @param guardSuspend      达到上限后是否暂停该事件块（false 时仅告警）
 * @param persistenceEnabled 是否持久化触发记录
 * @param hotReload         是否监视脚本目录并在变化时重载
 * @param hotReloadSeconds  目录检查间隔
 * @param slpFallback       Server List Ping 回退地址（host:port），空表示禁用
 */
public record AdslConfig(boolean enabled, ZoneId zone, Path home, Path configFile, Path directory, Path stateFile,
                         int tickMillis, boolean catchUp, String messagePrefix, String repository, String source,
                         int guardMaxTriggers, int guardWindowSeconds, boolean guardSuspend,
                         boolean persistenceEnabled, boolean hotReload, int hotReloadSeconds, String slpFallback) {

    public AdslConfig {
        if (tickMillis < 100) throw new IllegalArgumentException("tickMillis too small");
        if (guardMaxTriggers < 1) throw new IllegalArgumentException("guardMaxTriggers must be positive");
        if (guardWindowSeconds < 1) throw new IllegalArgumentException("guardWindowSeconds must be positive");
        if (hotReloadSeconds < 1) throw new IllegalArgumentException("hotReloadSeconds must be positive");
    }

    /** 日志与诊断使用的可读摘要。 */
    public String describe() {
        return "enabled=" + enabled + ", zone=" + zone + ", scripts=" + directory
            + ", tick=" + tickMillis + "ms, catchUp=" + catchUp + ", hotReload=" + hotReload;
    }
}
