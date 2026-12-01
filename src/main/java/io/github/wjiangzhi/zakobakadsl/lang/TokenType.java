// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.lang;

/** 词法单元类型。 */
public enum TokenType {
    IDENT,
    STRING,
    STRING_START,
    STRING_MID,
    STRING_END,
    INTEGER,
    DECIMAL,
    PLUS,
    MINUS,
    STAR,
    SLASH,
    PERCENT,
    ASSIGN,
    PLUS_ASSIGN,
    MINUS_ASSIGN,
    STAR_ASSIGN,
    SLASH_ASSIGN,
    PERCENT_ASSIGN,
    DURATION,
    LBRACE,
    RBRACE,
    LPAREN,
    RPAREN,
    ARROW,
    COMMA,
    DOT,
    DOTDOT,
    QUESTION,
    COLON,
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
