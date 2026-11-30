// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.util;

import java.text.MessageFormat;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 统一日志出口。
 *
 * <p>宿主日志（{@code BackupService.log}）在集成交付后接入，这样 Forge/NeoForge
 * 客户端也能在 latest.log 里看到扩展的输出；未接入时退回 System.Logger。
 */
public final class Log {
    private static final System.Logger ROOT = System.getLogger("ZakoBakADSL");

    /** 宿主日志通道；主模组 1.2.0 起提供。 */
    @FunctionalInterface
    public interface HostSink {
        void log(String level, String message);
    }

    private static volatile HostSink hostSink;

    private Log() {}

    public static void setHostSink(HostSink sink) {
        hostSink = sink;
    }

    public static void info(String message, Object... args) {
        // 已有宿主通道时不再写 System.Logger：否则同一行会在控制台出现两遍
        if (!forward("INFO", message, args)) ROOT.log(System.Logger.Level.INFO, message, args);
    }

    public static void warn(String message, Object... args) {
        if (!forward("WARN", message, args)) ROOT.log(System.Logger.Level.WARNING, message, args);
    }

    public static void error(String message) {
        if (!forward("ERROR", message)) ROOT.log(System.Logger.Level.ERROR, message);
    }

    public static void error(String message, Throwable failure) {
        // 宿主的日志接口只收单行文本，附带异常消息、首个栈帧与根因链以便生产环境排查。
        String detail = failure == null ? message : message + " (" + describeFailure(failure) + ")";
        if (forward("ERROR", detail)) {
            return;
        }
        ROOT.log(System.Logger.Level.ERROR, message, failure);
    }

    public static void debug(Supplier<String> message) {
        if (message == null) return;
        HostSink sink = hostSink;
        if (sink != null) {
            String text = message.get();
            try {
                sink.log("DEBUG", text);
                return;
            } catch (RuntimeException | LinkageError ignored) {
                if (ROOT.isLoggable(System.Logger.Level.DEBUG)) {
                    ROOT.log(System.Logger.Level.DEBUG, text);
                }
                return;
            }
        }
        if (ROOT.isLoggable(System.Logger.Level.DEBUG)) ROOT.log(System.Logger.Level.DEBUG, message.get());
    }

    private static String describeFailure(Throwable failure) {
        StringBuilder out = new StringBuilder();
        appendThrowable(out, failure);
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        seen.add(failure);
        Throwable cause = failure.getCause();
        int depth = 0;
        while (cause != null && seen.add(cause) && depth++ < 4) {
            out.append("; caused by ");
            appendThrowable(out, cause);
            cause = cause.getCause();
        }
        return out.toString();
    }

    private static void appendThrowable(StringBuilder out, Throwable failure) {
        String type = failure.getClass().getSimpleName();
        if (type.isEmpty()) type = failure.getClass().getName();
        out.append(type);
        String text = failure.getMessage();
        if (text != null && !text.isBlank()) {
            out.append(": ").append(text.strip());
        }
        StackTraceElement[] stack = failure.getStackTrace();
        if (stack != null && stack.length > 0) {
            out.append(" @ ").append(stack[0]);
        }
    }

    /** @return 是否已交给宿主日志通道（失败时调用方退回 System.Logger） */
    private static boolean forward(String level, String message, Object... args) {
        HostSink sink = hostSink;
        if (sink == null) return false;
        String text = args == null || args.length == 0 ? message : format(message, args);
        try {
            sink.log(level, text);
            return true;
        } catch (RuntimeException | LinkageError ignored) {
            // 宿主不支持日志通道时保持 System.Logger 输出即可
            return false;
        }
    }

    private static String format(String message, Object[] args) {
        try {
            return MessageFormat.format(message, args);
        } catch (IllegalArgumentException malformed) {
            return message;
        }
    }
}
