# ZakoBak Automation DSL

Scripts in this folder drive BaruSikoZako backups. Each `*.bsza` file is a small,
purpose-built language: no JavaScript, no Groovy, no loops, no user-defined
functions. Everything is scheduling: cron, fixed interval, lifecycle condition and
server event.

本目录中的脚本用于驱动 BaruSikoZako 的备份。每个 `.bsza` 文件都是一门专用的轻量语言：
不是 JavaScript 或 Groovy，没有循环，也没有自定义函数，只描述“什么时候、在什么条件下、
执行哪些动作”。

---

## Files / 文件

| Path | Purpose / 用途 |
| --- | --- |
| `config/zakobakadsl/scripts/*.bsza` | Scripts. Sub-folders are scanned up to four levels. / 脚本；子目录最多扫描四层。 |
| `config/zakobakadsl/scripts/README.md` | This file; released on first start and never overwritten. / 本文件，首次启动时释放，之后不会覆盖。 |
| `config/zakobakadsl/scripts/default.bsza.example` | Commented template; it never starts a task by itself. / 注释状态的模板，不会主动启用任务。 |
| `config/zakobakadsl/config.yml` | Time zone, tick interval, repository, event guard. / 时区、检查间隔、仓库、事件保护。 |
| `config/zakobakadsl/state.txt` | Trigger records and interval progress. / 条件触发记录与间隔进度。 |

The folder is scanned on startup and every few seconds afterwards; editing a script
reloads it without restarting the server. Interval schedules and trigger records are
kept across reloads.

目录会在启动时扫描，之后每隔几秒检查一次；修改脚本无需重启服务器。重载不会重置
`interval` 的计时，也不会丢失触发记录。

---

顶层 `cron`、`event` 和 `interval` 必须放在 `main { ... }` 中；`lifecycle` 直接放在顶层，并可包含这三种调度。

Top-level `cron`, `event`, and `interval` must be inside `main { ... }`; `lifecycle` belongs outside `main` and may contain these schedules.

## Basics / 基础

Values / 值：`Boolean`, `Integer`, `Decimal`, `String`, `Date`, `Time`, `Duration`.

Read-only built-ins / 内置只读变量：

| Name | Type | Meaning / 含义 |
| --- | --- | --- |
| `empty` | Boolean | `true` when no player is online / 无人在线时为 `true` |
| `onlines` | Integer | current player count / 当前在线人数 |
| `date` | Date | current local date (`date.isWeekend` for Sat/Sun) / 当前日期（`date.isWeekend` 判断周末） |
| `time` | Time | current local time / 当前时间 |
| `now` | Duration | zero delay (not a timestamp) / 零时长，不是时间戳 |
| `idle` | Duration | continuously observed empty time / 观察到的连续空服时长 |
| `backup.running` | Boolean | `true` while a backup task is active / 有备份任务正在运行 |
| `backup.sinceLast` | Duration | elapsed time since last completed backup (or uptime) / 距上次完成备份的时长 |
| `backup.lastResult` | String | `"none"`, `"completed"`, `"failed"` or `"cancelled"` / 上次备份结果 |
| `backup.failStreak` | Integer | consecutive failed backup count / 连续备份失败次数 |
| `server.uptime` | Duration | elapsed time since scheduler startup / 本次开服已运行时长 |
| `MON`–`SUN` | Integer | weekday constants `1`–`7` / 星期常量 `1`–`7` |

Operators / 运算符: `+`, `-`, `*`, `/`, `%`, `&&`, `||`, `!`, `==`, `!=`, `>`, `<`, `>=`, `<=`, `in` (`a..b` / `{a, b}`), `?:`.
`+` concatenates when either operand is a String, and adds numbers or Durations otherwise.
Direct `time == time` / `time != time` comparisons are rejected (use `time.is(...)`), while `<`, `<=`, `>`, `>=` and `in start..end` (including cross-midnight ranges such as `Time("23:00:00")..Time("05:00:00")`) compare second-precisely.
`Date` supports comparison and ordering. String interpolation `"online=${onlines}"` is supported (`\$` escapes `$`).

Comments / 注释: `// line` and `/* block */`.

## Variables and patterns / 变量与模式

`val` is mutable in memory, `const val` is immutable (and folds at compile time into `cron`, `interval`, `lifecycle`, and delays), and `storage val` is persisted.
Variables infer their concrete type (`Boolean`, `Integer`, `Decimal`, `String`, `Date`, `Time`, `Duration`). Use
`Date("2026/11/29")` and `Time("01:02:03")` to convert strings; `1` and `1.0`
retain distinct integer and decimal types. Compound assignments (`+=`, `-=`, `*=`, `/=`, `%=`) and single-statement arrow assignments (`event(...) -> count += 1`) are supported.

`val` 可在内存中修改，`const val` 不可修改（支持在 `cron`、`interval`、`lifecycle` 和延迟参数中编译期折叠），`storage val` 会持久保存。变量在声明处推断具体类型，支持 `Boolean`、整数、小数、字符串、日期、时间和时长；支持 `+=` 等复合赋值以及单行箭头赋值。

```bsza
storage val count = 1
const val label = "count: "
lifecycle(1h) {
    if (idle.minute >= 1.5) -> { sendMessage.toAdmins(label + count) }
    when ("*:any:00") -> { count = 2 }
}
```

`idle.second`, `.minute`, `.hour`, `.day`, `.week`, `.month` and `.year` return decimals;
append `.roundOff` to round. A month is 30 days and a year is 365 days. `when` accepts
`*` or `any` in date and time fields. `elif`, `elseif`, `else if` and `else` form branches.

`idle` 转换为秒至年时保留小数，再接 `.roundOff` 可四舍五入；月按 30 天、年按 365 天。
`when` 的日期和时间字段支持 `*` 与 `any`。条件分支支持 `elif`、`elseif` 和 `else`。

---

## Delay / 延迟

An optional first argument specifies the delay: `now`, `500ms`, `0s`, `1s`, `1m`, `1h30m`, `1d`, or a `Duration` expression (such as `empty ? now : 1m`).
`Duration` is a fixed elapsed time, not a calendar period. Delays are registered and
executed by the scheduler; nothing blocks a thread. Pending delayed actions are cancelled automatically if the script is removed or if an empty/idle-triggered countdown is interrupted by a player joining.

动作可选的第一个参数表示延迟：`now`、`500ms`、`0s`、`1s`、`1m`、`1h30m`、`1d` 或 `Duration` 表达式（如 `empty ? now : 1m`）。`Duration` 表示固定经过时长，不是自然日历周期。延迟由调度器登记执行，不会阻塞线程；当脚本被移除或空服倒计时期间有玩家上线时，尚未执行的延迟动作会自动取消。

动作可选的第一个参数表示延迟：`now`、`0s`、`1s`、`1m`、`1h`、`1d`。`Duration` 表示固定
经过时长，不是自然日历周期。延迟由调度器登记执行，不会阻塞线程。

Message expressions are evaluated when an action is registered. With `persistence.enabled`,
pending delayed actions are restored after a normal shutdown. Actions already due run at startup.
An abrupt shutdown between state writes can lose pending changes or replay a previously dispatched action.

消息表达式在登记动作时求值。开启 `persistence.enabled` 后，正常重启会恢复尚未执行的延迟动作，
已到期的动作会在启动时执行。异常退出可能丢失尚未落盘的变化，或重复派发已执行的动作。

```bsza
main {
cron { "0 0 4 * * *" } -> {
    sendMessage.toPlayers(now, "Backup starts in one minute / 一分钟后备份")
    backupJob.commit(1m)
}
}
```

---

## Cron

Six fields: `second minute hour day-of-month month day-of-week` (Spring dialect).
Supported: `*`, numbers, lists `1,2`, ranges `1-5`, steps `*/15`, `0-30/10`, month
names `JAN`–`DEC`, weekday names `SUN`–`SAT` (both `0` and `7` are Sunday).
`?`, `L`, `W`, `#` are Quartz-specific and rejected while loading.

六个字段：`秒 分 时 日 月 周`（Spring 方言）。支持通配符、数值、列表、范围、步长以及英文
月份与星期名（`0` 与 `7` 都表示周日）。`?`、`L`、`W`、`#` 属于 Quartz 语法，加载阶段直接报错。

```bsza
main {
cron {
    "0 0 4 * * *",
    "0 0 12 * * *",
    "0 0 20 * * *"
} -> backupJob.commit(now)
}
```

Any expression triggers the block; several expressions hitting the same instant still
run the block once. If one expression is invalid, the whole block is dropped and the
rest of the file still loads.

任意表达式命中即可触发；同一时刻命中多个表达式也只执行一次。块内只要有一条表达式非法，
整块都不会注册，文件中的其它块不受影响。

---

## Lifecycle

`lifecycle(<period>) { ... }` groups conditions and schedules. An `if (...) ->` or
`cond { ... } ->` condition fires at most once per period; `if (...) { ... }` fires on
each matching check. Each single-fire condition has its own trigger record.

`lifecycle(<周期>) { ... }` 中，带 `->` 的 `if` 和 `cond` 每周期最多触发一次；
不带箭头的 `if` 每次检查满足条件时都会触发。生命周期也可包含 cron、interval 和 event。

| Constant | Period | Reset at / 重置时刻 |
| --- | --- | --- |
| `sec` | second | start of each second |
| `min` | minute | start of each minute |
| `hour` | hour | every full hour |
| `day` | day | local midnight |
| `week_uniso` | week starting Sunday | Sunday 00:00 |
| `week` | ISO week | Monday 00:00 |
| `month` | month | first day 00:00 |
| `year` | year | January 1st 00:00 |
| `century` | century | first day of the century (2001–2100 = 21st) |

Calendar periods follow the configured time zone and not the JVM locale. A fixed duration
such as `1h` uses Unix-epoch boundaries. Nested schedules keep their own timing.

日历周期按配置时区划分；`1h` 等固定时长周期按 Unix 时间戳边界划分。嵌套调度独立计时。

Condition forms / 条件写法：

`if` and `cond` support steady-state debounce `in <Duration>` (must remain true continuously) and `cooldown(<Duration>)`.
`cond { ... }` accepts either a single Boolean expression or a multi-statement block with local `val`/`const val`, `if`/`else`, and mandatory `return <Boolean>`.

`if` 与 `cond` 支持稳态防抖 `in <Duration>`（条件连续保持为真才触发）以及 `cooldown(<Duration>)`。
`cond { ... }` 既可直接写布尔表达式，也可写多语句块（支持局部 `val`/`const val`、`if`/`else` 并必须通过 `return` 返回布尔值）。

```bsza
lifecycle(day) {
    if (empty) in 10m -> {
        backupJob.commit(now)
    }

    cond {
        val threshold = backup.running ? 20 : 10
        if (onlines >= threshold) {
            return true
        }
        return false
    } cooldown(1h) -> {
        sendMessage.toAdmins(now, "10 players online / 在线人数达到 10 人")
    }
}
```

Time matching is second-precise: `20:00:00.999` matches `20:00:00`, `20:00:01.000`
does not. When a check was missed inside the current period (lag, pause, restart),
single-fire `time.is(...)` conditions are caught up once.

`time.is()` 按秒匹配：`20:00:00.999` 命中 `20:00:00`，`20:00:01.000` 不命中。当前周期内
错过检查时（卡顿、暂停、重启），带单次标记的 `time.is(...)` 条件会补触发一次。

```bsza
lifecycle(day) {
    if (time.is("20:00:00")) -> {
        backupJob.commit(4h)
    }
}

lifecycle(year) {
    if (date == Date(2027, 1, 1)) -> {
        backupJob.commit(now)
    }
}
```

`time.hour`, `time.minute`, `time.second`, `date.year`, `date.month`, `date.day`,
`date.weekday`, and `date.century` are
read-only properties, so `time.is(time.hour, 0, 0)` is valid.

---

## Interval

```bsza
main {
    interval(4h) -> backupJob.commit(now)
    interval(4h, after = 15m) -> backupJob.commit()
    interval(4h, next = false) if (!empty) -> backupJob.commit()
}
```

The first fire happens one period after registration (or after `after = <Duration>`, or immediately with `next = false`; `next = true` matches the default). `cron`, `interval`, and `event` all accept optional `if (<expr>)` guards and `cooldown(<Duration>)`, and action blocks inside `cron`/`interval`/`event`/`cond` support single-level `if`/`elif`/`else`.

首次触发默认发生在注册后经过一个周期（可用 `after = <Duration>` 指定首次延迟，或用 `next = false` 立即触发一次；`next = true` 表示无初始执行）。`cron`、`interval` 与 `event` 均支持可选的 `if (<expr>)` 守卫与 `cooldown(<Duration>)`，动作块内支持单层 `if`/`elif`/`else`。

The first fire happens one period after registration, then every period. Periods do
not follow the calendar, and a long action never shifts the next schedule. Zero and
`now` are rejected. Missed periods are merged into a single catch-up.

首次触发发生在注册后经过一个周期时，之后按固定间隔触发；不受日期切换影响，动作耗时也不会
改变下一次计划时刻。零时长与 `now` 会被拒绝；错过多个周期时只回补一次。

---

## Event

```bsza
main {
event(server.empty) -> backupJob.commit(now)

event {
    backup.failed,
    backup.cancelled
} -> sendMessage.toAdmins(now, "Backup did not finish / 备份未正常完成")
}
```

| Event | When / 触发时机 |
| --- | --- |
| `server.started` | the world finished loading |
| `server.empty` | player count went from > 0 to 0 |
| `server.occupied` | player count went from 0 to > 0 |
| `backup.started` | a backup task started running |
| `backup.completed` | a backup committed successfully |
| `backup.failed` | a backup task failed |
| `backup.cancelled` | a backup task was cancelled (or its commit is uncertain) |

Events come from the host: `server.*` are published on the host's own player-count
edges (sampled every game tick), and `backup.*` from the backup task stream. They are
never replayed for the time before the listener existed, and a stable empty (or
occupied) server does not repeat the event. If a host cannot publish events, the
extension reads the player count itself; that fallback can miss a change that starts
and ends between two samples. Each event block is rate-limited to protect against
`event(backup.completed) -> backupJob.commit(now)` style loops; the limit is
`events.chainGuard` in the config, and crossing it suspends the block.

不会补发监听器注册之前的历史事件；持续无人在线或持续有人在线都不会重复产生事件。

`server.*` 事件由宿主在玩家数边沿发布（每个游戏 tick 采样）；宿主不支持事件时
扩展自行读取人数，此时可能漏掉两次采样之间完成的变化。两种路径都不补发历史事件。
每个事件块有频率保护，用于阻止 `event(backup.completed) -> backupJob.commit(now)`
这类递归链；上限见配置中的 `events.chainGuard`，超过后暂停该块。

---

## Actions

| Action | Signature | Notes / 说明 |
| --- | --- | --- |
| `sendMessage.toAdmins` | `(Duration, "message")` | online administrators |
| `sendMessage.toPlayers` | `(Duration, "message")` | all online players |
| `backupJob.commit` | `(Duration)` | submit a backup task |
| `backupJob.cancel` | `(Duration)` | cancel the most recent unfinished backup of this extension |
| `backupJob.cancelAll` | `(Duration)` | cancel every in-flight backup of this extension |
| `schedule.cancelPending` | `(Duration)` | cancel pending delayed actions queued by the current script |
| `schedule.cancelAllPending` | `(Duration)` | cancel all pending delayed actions across all scripts |

The delay may be omitted, for example `backupJob.commit()` or `sendMessage.toPlayers("hello")`.

延迟可省略，例如 `backupJob.commit()` 或 `sendMessage.toPlayers("hello")`。

Submitting a task is not the same as finishing it: use `event(backup.completed)` or
`event(backup.failed)` for results. Concurrency limits and safety checks of
BaruSikoZako are never bypassed.

提交任务不等于备份完成；结果请使用 `event(backup.completed)` / `event(backup.failed)`。
不会绕过主模组自身的并发限制与安全检查。

---

## Errors / 错误

A broken script never stops the scheduler or the other scripts. Errors are reported
as a three-line block with file, line, column and reason:

单个脚本出错不会影响调度器与其它脚本。错误以三行格式给出文件名、行号、列号与原因：

```
[Automation/ERROR]
default.bsza:12:5 [Method]
Unknown method: backupJob.start (registered methods: ...)
```

If the server state is unavailable (host query failed), conditions that use `empty`
or `onlines` are skipped instead of being treated as an empty server.

服务器状态不可用时（宿主查询失败），依赖 `empty` / `onlines` 的条件会被跳过，
而不会被当成“无人在线”。

---

## Complete example / 完整示例

```bsza
// Daily backups at fixed hours / 每天固定时间备份
main {
cron {
    "0 0 4 * * *",
    "0 0 16 * * *"
} -> backupJob.commit(now)

// Every six hours from startup / 从启动起每六小时
interval(6h) -> backupJob.commit(now)
}

// One extra backup per day while nobody is online / 每天无人在线时额外备份
lifecycle(day) {
    cond { empty } -> backupJob.commit(now)
}

// After the last player leaves / 最后一名玩家离开后
main {
event(server.empty) -> backupJob.commit(now)

// Results / 结果通知
event(backup.completed) -> sendMessage.toAdmins(now, "Backup completed / 备份成功")
event(backup.failed) -> sendMessage.toAdmins(now, "Backup failed / 备份失败")
}
```
