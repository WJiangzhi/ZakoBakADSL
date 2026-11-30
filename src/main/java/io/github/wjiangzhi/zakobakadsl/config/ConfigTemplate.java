// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** 首次运行时写入带注释的配置模板；已存在的文件绝不覆盖。 */
public final class ConfigTemplate {
    private ConfigTemplate() {}

    public static final String DEFAULT_TEXT = """
        # ZakoBak Automation DSL configuration
        # ZakoBak Automation DSL 配置
        #
        # Every key is optional; the value shown is the default.
        # 所有键都可省略，下面列出的是默认值。

        # Master switch. When false no script is loaded and the scheduler never starts.
        # 总开关。关闭后不加载任何脚本，调度器也不会启动。
        enabled: true

        # Time zone for cron, lifecycle boundaries, date and time.
        # Leave empty to use the JVM default; an IANA id such as Asia/Shanghai pins it.
        # Cron、生命周期边界、date 与 time 统一使用的时区。
        # 留空表示跟随 JVM 默认时区；填写 Asia/Shanghai 之类的 IANA 标识可固定时区。
        timezone: ""

        # Directory that holds *.bsza scripts, relative to the game root.
        # 脚本目录（*.bsza），相对于游戏根目录。
        directory: config/zakobakadsl/scripts

        # Scheduler check interval in milliseconds, 100-5000. Independent of the Minecraft tick.
        # 调度检查间隔（毫秒），100-5000，与 Minecraft Tick 无关。
        tickMillis: 500

        # Catch up time.is(...) conditions when a check was missed inside the current lifecycle.
        # 当前生命周期内错过检查时，对 time.is(...) 条件执行回补。
        catchUp: true

        # Prefix prepended to every message sent by scripts. Empty means no prefix.
        # 脚本发送消息时统一添加的前缀。留空表示不加。
        messagePrefix: ""

        integration:
          # Backup repository id. Empty means "use the repository reported by the API".
          # 备份仓库标识。留空表示使用 API 报告的唯一仓库。
          repository: ""

          # Backup source id expected by the host.
          # 宿主要求的备份来源标识。
          source: world

        events:
          chainGuard:
            # Suspend an event block that fires more than maxTriggers times inside windowSeconds.
            # 事件块在 windowSeconds 内触发超过 maxTriggers 次时暂停该块。
            maxTriggers: 8
            windowSeconds: 60

            # suspend: stop the block; notify: keep firing but warn once per window.
            # suspend：暂停该块；notify：继续触发，但每个窗口只告警一次。
            action: suspend

        persistence:
          # Persist trigger records and storage variables across restarts.
          # 持久化触发记录与 storage val 变量，避免服务器重启后丢失或重复触发。
          enabled: true

          # State file; empty means config/zakobakadsl/state.txt.
          # 状态文件；留空表示 config/zakobakadsl/state.txt。
          file: ""

        hotReload:
          # Re-scan the script directory and reload changed scripts.
          # 重新扫描脚本目录并重载发生变化的脚本。
          enabled: true
          intervalSeconds: 5

        server:
          # Optional Server List Ping fallback (host:port) used only when the host provides no
          # GameContext. Empty disables it; player counts come from the in-process server otherwise.
          # 可选的 Server List Ping 回退地址（host:port），仅在宿主未提供 GameContext 时使用。
          # 留空表示禁用；否则玩家数量直接来自进程内的服务器。
          slpFallback: ""
        """;

    /** 文件不存在时写入模板。 */
    public static Path createIfMissing(Path file) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        if (Files.exists(file)) return file;
        Files.writeString(file, DEFAULT_TEXT, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE);
        return file;
    }
}
