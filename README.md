# ZakoBak Automation DSL

A scheduling extension for BaruSikoZako that uses `.bsza` scripts to automate backup actions.

<details>
<summary>简体中文</summary>

## 简介

ZakoBak Automation DSL（ZakoBakADSL）是 [BaruSikoZako](https://github.com/ZCT-Studio/BaruSikoZako) 的自动化扩展。通过 `.bsza` 脚本，可以按时间、服务器状态或备份事件提交任务和发送消息。

扩展使用主模组的公开集成 API；备份捕获、仓库和权限仍由主模组管理。

## 功能

- **定时调度：** 使用六字段 Cron 或固定间隔触发动作。
- **生命周期：** 按日历周期或固定时长组织条件，并可嵌套 Cron、间隔和事件。
- **事件触发：** 响应服务器启动、玩家进出及备份任务状态变化。
- **条件与变量：** 支持 `if`、`elif`、`else`、日期和时间模式，以及内存变量、常量和持久变量。
- **空服时间：** 根据观察到的在线人数计算 `idle`，支持时长换算和四舍五入。
- **动作与通知：** 提交或取消本扩展发起的备份，向在线玩家或管理员发送消息，并可设置延迟。
- **运行状态：** 支持脚本热重载、触发记录和间隔进度持久化，以及事件触发频率保护。

## 兼容性

需要 BaruSikoZako 与 `barusikozako_api` **1.3.0 或更高版本**，以及 Java 17 或更高版本。请按目标 Minecraft 版本使用所需 Java 版本和对应的主模组、API 文件。

扩展 JAR 不引用 Minecraft 或加载器类，提供 Fabric、Quilt（通过 Fabric 兼容层）、Forge 和 NeoForge 的加载元数据。实际兼容性以对应主模组和 API 为准，不代表所有版本组合均已实测。

已在 **Minecraft 1.20.1 / Forge 47.4.29** 的独立服务器与单人游戏中进行部分实机验证；失败、进行中任务取消、异常断电和长期运行等场景尚未完成实机验证。

## 下载与安装

1. 安装与游戏版本及加载器匹配的 BaruSikoZako 和 `barusikozako_api`。
2. 将 `zakobakadsl-<版本>.jar` 放入相应客户端实例或独立服务器的 `mods` 目录。
3. 启动世界或服务器一次，在 `config/zakobakadsl/scripts/` 中编辑 `.bsza` 文件。

如果启用了主模组的集成授权检查，请在 `config/barusikozako/api.yml` 中允许集成 `zakobakadsl`，并按所需功能授予权限。

**迁移提示：** 当前 0.1.0 语法与旧脚本不兼容。顶层 `cron`、`interval` 和 `event` 需要放进 `main { ... }`，`lifecycle` 放在 `main` 外。默认脚本目录改为 `config/zakobakadsl/scripts`；已有配置中显式指定的目录仍会生效，旧文件不会自动移动。

## 快速开始

```bsza
main {
    // 每六小时提交一次备份
    interval(6h) -> { backupJob.commit() }

    // 备份失败时通知管理员
    event(backup.failed) -> { sendMessage.toAdmins("备份失败，请检查日志") }
}

lifecycle(day) {
    // 每个周期最多在首次观察到空服时提交一次备份
    if (empty) -> { backupJob.commit() }
}
```

将脚本保存为 `config/zakobakadsl/scripts/` 下的 `.bsza` 文件。默认启用热重载；动作是否成功以及任务最终结果以主模组日志和任务事件为准。

### 条件与变量

```bsza
storage val notice = "服务器已空闲"

lifecycle(1h) {
    if (idle.minute >= 30) -> {
        sendMessage.toAdmins(notice)
    }
    when ("*:any:00") -> {
        backupJob.commit()
    }
}
```

带 `->` 的条件分支在当前生命周期内最多执行一次；不带箭头的 `if` 每次检查满足条件时都会执行。生命周期外可在 `main` 中使用条件，带箭头的分支在本次服务器运行期间最多执行一次。

`idle` 是扩展根据在线人数观察到的连续空服时间；状态不可用时不会视为空服。更多语法、变量作用域和固定时长换算见[语言参考](src/main/resources/assets/zakobakadsl/automation/README.md)。

## 配置与文件

以下路径相对于游戏根目录；已有配置可覆盖脚本目录。

| 路径 | 用途 |
| --- | --- |
| `config/zakobakadsl/config.yml` | 时区、脚本目录、调度间隔、事件保护及集成配置 |
| `config/zakobakadsl/scripts/` | `.bsza` 脚本及首次启动时释放的模板 |
| `config/zakobakadsl/state.txt` | 条件触发记录和间隔进度 |
| `config/zakobakadsl/variables.txt` | `storage val` 持久变量 |

如果宿主提供 `GameContext` 但不支持事件回调，扩展会轮询状态；没有 `GameContext` 时可配置 `server.slpFallback`。轮询可能漏掉两次采样之间的变化。

## 开发与测试

构建需要包含 `GameContext` 的正式 BaruSikoZako 公共 API JAR。默认从同级 `BaruSikoZako/api/common/build/libs/` 查找，也可通过 `-PzakobakApiJar=<路径>` 或 `ZAKOBAK_API_JAR` 指定。

```sh
./gradlew build
./gradlew test
```

自动测试使用虚拟时钟、虚拟执行器和模拟宿主，不代替各平台的实机验证。

## 开源许可证

本项目采用 MIT 许可证。

[更新日志](CHANGELOG.md) · [问题反馈](https://github.com/WJiangzhi/ZakoBakADSL/issues) · [许可证](LICENSE)

---

* _注：本模组为基于 `BaruSikoZako` API 独立开发与维护的扩展，请 __不要__ 在上游项目提交与本扩展相关的 Issue。_

</details>

## About

ZakoBak Automation DSL (ZakoBakADSL) is an automation extension for [BaruSikoZako](https://github.com/ZCT-Studio/BaruSikoZako). Write `.bsza` scripts to schedule backup actions and notifications from time, server state, or backup events.

The extension uses the host's public integration API. Backup capture, repositories, and authorization remain the responsibility of BaruSikoZako.

## Features

- **Scheduling:** Trigger actions using six-field Cron expressions or fixed intervals.
- **Lifecycles:** Group conditions by calendar period or fixed duration, with nested Cron, interval, and event schedules.
- **Events:** React to server startup, player-count edges, and backup task states.
- **Conditions and variables:** Use `if`, `elif`, `else`, date and time patterns, mutable values, constants, and persistent values.
- **Idle time:** Calculate observed empty-server duration and convert or round it.
- **Actions and notifications:** Submit or cancel this extension's backup tasks and notify online players or administrators, optionally after a delay.
- **Runtime state:** Reload scripts, persist trigger records and interval progress, and protect against event-trigger loops.

## Compatibility

Requires BaruSikoZako and `barusikozako_api` **1.3.0 or later**, and Java 17 or later. Use the Java version and host/API artifacts required for the target Minecraft version and loader.

The extension JAR references no Minecraft or loader classes and provides metadata for Fabric, Quilt through its Fabric compatibility layer, Forge, and NeoForge. Actual compatibility depends on the host and API; not every version combination has been tested.

Partial real-game testing has been performed on **Minecraft 1.20.1 / Forge 47.4.29**, using a dedicated server and a single-player world. Failure, in-flight cancellation, abrupt shutdown, and long-running scenarios remain unverified in-game.

## Installation

1. Install the matching BaruSikoZako and `barusikozako_api` for your game version and loader.
2. Put `zakobakadsl-<version>.jar` in the client instance or dedicated server's `mods` directory.
3. Start a world or server once, then edit `.bsza` scripts in `config/zakobakadsl/scripts/`.

If integration authorization is enabled, allow `zakobakadsl` and grant the required permissions in the host's `config/barusikozako/api.yml`.

**Migration:** The current 0.1.0 language is incompatible with older scripts. Top-level `cron`, `interval`, and `event` belong inside `main { ... }`; `lifecycle` belongs outside it. The default script directory is now `config/zakobakadsl/scripts`; an existing explicit directory setting still takes precedence, and old files are not moved automatically.

## Quick Start

```bsza
main {
    // Submit a backup every six hours.
    interval(6h) -> { backupJob.commit() }

    // Notify administrators if a backup fails.
    event(backup.failed) -> { sendMessage.toAdmins("Backup failed; check the log") }
}

lifecycle(day) {
    // Submit once per period when the server is first observed empty.
    if (empty) -> { backupJob.commit() }
}
```

Save the script as a `.bsza` file under `config/zakobakadsl/scripts/`. Hot reload is enabled by default. Check the host's logs and task events for actual submission and completion results.

### Conditions and Variables

```bsza
storage val notice = "The server has been idle"

lifecycle(1h) {
    if (idle.minute >= 30) -> {
        sendMessage.toAdmins(notice)
    }
    when ("*:any:00") -> {
        backupJob.commit()
    }
}
```

A branch with `->` fires at most once per lifecycle; an `if` without the arrow runs on each matching check. Outside a lifecycle, conditions belong inside `main`, and an arrow branch fires at most once per server run.

`idle` is the continuously observed empty-server duration based on online player count; unavailable state is not treated as empty. See the [language reference](src/main/resources/assets/zakobakadsl/automation/README.md) for syntax and conversion details.

## Configuration and Files

Paths are relative to the game root. An existing configuration can override the script directory.

| Path | Purpose |
| --- | --- |
| `config/zakobakadsl/config.yml` | Time zone, script directory, scheduler interval, event guard, and integration settings |
| `config/zakobakadsl/scripts/` | `.bsza` scripts and first-run templates |
| `config/zakobakadsl/state.txt` | Trigger records and interval progress |
| `config/zakobakadsl/variables.txt` | Persistent `storage val` values |

If the host provides `GameContext` without event callbacks, the extension polls state. Without `GameContext`, an optional `server.slpFallback` can provide player counts. Polling can miss transitions between samples.

## Development and Testing

Builds require an official BaruSikoZako public API JAR containing `GameContext`. The build looks under sibling `BaruSikoZako/api/common/build/libs/` by default; use `-PzakobakApiJar=<path>` or `ZAKOBAK_API_JAR` to select a JAR explicitly.

```sh
./gradlew build
./gradlew test
```

Automated tests use a virtual clock, virtual executor, and mock host; they do not replace real-game testing on each platform.

## License

This project is licensed under the MIT License.

[Changelog](CHANGELOG.md) · [Issues](https://github.com/WJiangzhi/ZakoBakADSL/issues) · [License](LICENSE)

* _Note: This mod is an independently developed and maintained extension based on the `BaruSikoZako` API. Please __do not__ submit issues related to this extension to the upstream project._