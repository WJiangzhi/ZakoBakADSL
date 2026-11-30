# Changelog / 更新日志

This file documents player-facing changes to ZakoBak Automation DSL.
<br> 本文件记录 ZakoBak Automation DSL 面向使用者的改动。

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and follows [Semantic Versioning](https://semver.org/).
<br> 本更新日志格式基于 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，并遵循[语义化版本](https://semver.org/lang/zh-CN/)。

Sections appear in this order when applicable: **Added / 新增**, **Changed / 变更**, **Deprecated / 弃用**, **Removed / 移除**, **Fixed / 修复**, **Security / 安全**.
<br> 各分类按以上顺序排列，空分类省略。

## [0.1.0] - Unreleased / 未发布

### Added / 新增

- Introduced `.bsza` backup automation with six-field Cron expressions, fixed intervals, lifecycle conditions, and server or backup events. Top-level `cron`, `interval`, and `event` are placed in `main`, while `lifecycle` is declared outside it and can contain schedules.
  <br> 引入 `.bsza` 备份自动化语言，支持六字段 Cron、固定间隔、生命周期条件以及服务器和备份事件。顶层 `cron`、`interval` 和 `event` 放在 `main` 内，`lifecycle` 在外部声明，并可包含调度。
- Added `if`, `elif`, `elseif`, `else if`, `else`, and date or time matching with `when`, including `*` and `any` wildcards. A branch with `->` executes at most once per lifecycle or server run, while a branch without it runs on each matching check.
  <br> 新增 `if`、`elif`、`elseif`、`else if`、`else` 和日期时间匹配 `when`，支持 `*` 与 `any` 通配符。带 `->` 的分支在每个生命周期或本次服务器运行中最多执行一次，不带箭头的分支在每次检查满足条件时执行。
- Added mutable `val`, immutable `const val`, and persistent `storage val`. Values support integers, decimals, strings, dates, times, and durations, with `Date()` and `Time()` string conversion and string concatenation.
  <br> 新增可修改的 `val`、不可修改的 `const val` 和持久化的 `storage val`。支持整数、小数、字符串、日期、时间与时长，以及 `Date()`、`Time()` 字符串转换和字符串拼接。
- Added date and time fields and the observed empty-server duration `idle`, with unit conversion and optional `.roundOff` rounding.
  <br> 新增日期、时间字段和观察到的连续空服时长 `idle`，支持单位换算及可选的 `.roundOff` 四舍五入。
- Added backup submission and cancellation, player and administrator messages, and optional delayed execution. With persistence enabled, pending delayed actions resume after a normal restart.
  <br> 新增备份提交、取消、玩家与管理员消息和可选的延迟执行。开启持久化时，待执行的延迟动作会在正常重启后恢复。
- Added an independent scheduler, missed-trigger handling, event-chain protection, script hot reload, persistent trigger and interval state, and first-run examples. The default script directory is `config/zakobakadsl/scripts`.
  <br> 新增独立调度器、错过触发处理、事件链保护、脚本热重载、触发与间隔状态持久化以及首次启动示例。默认脚本目录为 `config/zakobakadsl/scripts`。
- Added load-time diagnostics and integration logging, host server-event subscription, player-state polling fallback, and reattachment for new host sessions.
  <br> 新增加载时诊断与集成日志、宿主服务器事件订阅、玩家状态轮询回退，以及新宿主会话的重新接入。
- Requires BaruSikoZako and `barusikozako_api` 1.3.0 or later, plus Java 17 or later.
  <br> 要求 BaruSikoZako 和 `barusikozako_api` 1.3.0 或更高版本，以及 Java 17 或更高版本。
