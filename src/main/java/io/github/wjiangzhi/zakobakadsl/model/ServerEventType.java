// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.model;

import java.util.Locale;

/**
 * 语言可用的服务器与备份事件。
 *
 * <p>名称在脚本里以 {@code group.name} 形式出现，加载阶段校验；未知事件不会被注册。
 */
public enum ServerEventType {
    SERVER_STARTED("server.started"),
    SERVER_EMPTY("server.empty"),
    SERVER_OCCUPIED("server.occupied"),
    BACKUP_STARTED("backup.started"),
    BACKUP_COMPLETED("backup.completed"),
    BACKUP_FAILED("backup.failed"),
    BACKUP_CANCELLED("backup.cancelled");

    private final String literal;

    ServerEventType(String literal) {
        this.literal = literal;
    }

    public String literal() {
        return literal;
    }

    public boolean isBackupEvent() {
        return literal.startsWith("backup.");
    }

    public static ServerEventType parse(String text) {
        if (text == null) return null;
        String normalized = text.trim().toLowerCase(Locale.ROOT);
        for (ServerEventType type : values()) {
            if (type.literal.equals(normalized)) return type;
        }
        return null;
    }

    /** 用于错误提示的完整列表。 */
    public static String knownNames() {
        StringBuilder out = new StringBuilder();
        for (ServerEventType type : values()) {
            if (out.length() > 0) out.append(", ");
            out.append(type.literal);
        }
        return out.toString();
    }
}
