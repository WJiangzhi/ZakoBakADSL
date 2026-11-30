// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.model;

/**
 * DSL 可以调用的 Java 动作。
 *
 * <p>宿主动作可使用首参数指定延迟；省略时立即执行。
 * ASSIGN 是解释器内部的变量赋值动作。
 */
public enum ActionKind {
    ASSIGN("__variable.assign", false),
    SEND_ADMINS("sendMessage.toAdmins", true),
    SEND_PLAYERS("sendMessage.toPlayers", true),
    COMMIT("backupJob.commit", false),
    CANCEL("backupJob.cancel", false),
    CANCEL_ALL("backupJob.cancelAll", false);

    private final String literal;
    private final boolean requiresMessage;

    ActionKind(String literal, boolean requiresMessage) {
        this.literal = literal;
        this.requiresMessage = requiresMessage;
    }

    public String literal() {
        return literal;
    }

    public boolean requiresMessage() {
        return requiresMessage;
    }

    /** 按 {@code namespace.method} 查找；未注册的返回 {@code null}。 */
    public static ActionKind parse(String namespace, String method) {
        String qualified = (namespace.equals("backupJobs") ? "backupJob" : namespace) + "." + method;
        for (ActionKind kind : values()) {
            if (kind == ASSIGN) continue;
            if (kind.literal.equals(qualified)) return kind;
        }
        return null;
    }

    public static String knownNames() {
        StringBuilder out = new StringBuilder();
        for (ActionKind kind : values()) {
            if (kind == ASSIGN) continue;
            if (out.length() > 0) out.append(", ");
            out.append(kind.literal);
        }
        return out.toString();
    }
}
