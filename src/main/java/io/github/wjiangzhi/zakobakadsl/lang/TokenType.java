// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.lang;

/** 词法单元类型。 */
public enum TokenType {
    IDENT,
    STRING,
    INTEGER,
    DECIMAL,
    PLUS,
    MINUS,
    STAR,
    SLASH,
    PERCENT,
    ASSIGN,
    DURATION,
    LBRACE,
    RBRACE,
    LPAREN,
    RPAREN,
    ARROW,
    COMMA,
    DOT,
    AND,
    OR,
    NOT,
    EQ,
    NEQ,
    GT,
    LT,
    GTE,
    LTE,
    EOF
}
