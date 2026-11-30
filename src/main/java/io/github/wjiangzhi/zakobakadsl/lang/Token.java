// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.lang;

import io.github.wjiangzhi.zakobakadsl.diag.Pos;

/**
 * 词法单元。{@code text} 保留原始字面量，{@code value} 只在整型与时长上有意义。
 */
public record Token(TokenType type, String text, Pos pos, long value) {

    public Token(TokenType type, String text, Pos pos) {
        this(type, text, pos, 0L);
    }

    /** 便于断言的可读形式。 */
    public String describe() {
        return switch (type) {
            case EOF -> "end of file";
            case STRING -> "string \"" + text + "\"";
            case INTEGER -> "integer " + text;
            case DURATION -> "duration " + text;
            case IDENT -> "'" + text + "'";
            default -> "'" + text + "'";
        };
    }
}
