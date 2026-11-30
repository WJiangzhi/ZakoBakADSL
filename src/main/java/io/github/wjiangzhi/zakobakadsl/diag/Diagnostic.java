// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.diag;

/**
 * 一条脚本诊断。
 *
 * <p>输出格式与规范一致：
 * <pre>
 * [Automation/ERROR]
 * default.bsza.example:12:5 [UnknownMethod]
 * Unknown method: backupJob.start
 * </pre>
 */
public record Diagnostic(String file, Pos pos, Kind kind, String message) {

    /** 错误类型，用于区分语法、类型、注册与方法错误。 */
    public enum Kind {
        SYNTAX("Syntax"),
        TYPE("Type"),
        CRON("Cron"),
        EVENT("Event"),
        METHOD("Method"),
        LIFECYCLE("Lifecycle"),
        DATE("Date"),
        RESOURCE("Resource");

        private final String label;

        Kind(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public static Diagnostic of(String file, Pos pos, Kind kind, String message) {
        return new Diagnostic(file, pos == null ? Pos.NONE : pos, kind, message);
    }

    /** 三行文本形式，供日志与日志文件使用。 */
    public String format() {
        String where = pos.line() > 0 ? file + ":" + pos.line() + ":" + pos.column() : file;
        return "[Automation/ERROR]\n" + where + " [" + kind.label() + "]\n" + message;
    }

    /** 单行形式，适合写入宿主的单行日志通道。 */
    public String formatSingleLine() {
        String where = pos.line() > 0 ? file + ":" + pos.line() + ":" + pos.column() : file;
        return "[Automation/ERROR] " + where + " [" + kind.label() + "] " + message.replace('\n', ' ');
    }
}
