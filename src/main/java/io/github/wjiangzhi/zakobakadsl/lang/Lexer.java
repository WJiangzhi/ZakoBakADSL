// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.lang;

import io.github.wjiangzhi.zakobakadsl.diag.Diagnostic;
import io.github.wjiangzhi.zakobakadsl.diag.DiagnosticException;
import io.github.wjiangzhi.zakobakadsl.diag.Pos;

import java.util.ArrayDeque;

/**
 * 手写词法器。
 *
 * <p>支持：{@code //} 单行注释、{@code /* ... *}{@code /} 多行注释、双引号字符串（含 {@code ${...}} 插值）、
 * 整数、小数、时长字面量（{@code 500ms} / {@code 30s} / {@code 1m} / {@code 1h30m} / {@code 1d}）以及
 * 语言定义的运算符。
 */
public final class Lexer {
    private final String file;
    private final String source;
    private final ArrayDeque<Integer> interpBraces = new ArrayDeque<>();
    private int index;
    private int line = 1;
    private int column = 1;

    public Lexer(String file, String source) {
        this.file = file;
        this.source = source == null ? "" : source;
    }

    /** 词法分析全部单元，末尾附 EOF。 */
    public java.util.List<Token> tokenize() {
        java.util.List<Token> tokens = new java.util.ArrayList<>();
        while (true) {
            Token token = next();
            tokens.add(token);
            if (token.type() == TokenType.EOF) return tokens;
        }
    }

    private Token next() {
        skipTrivia();
        if (index >= source.length()) return new Token(TokenType.EOF, "<eof>", pos());
        char c = source.charAt(index);
        Pos start = pos();

        if (isIdentStart(c)) return identifier(start);
        if (isAsciiDigit(c)) return number(start);
        if (Character.isDigit(c)) throw nonAsciiDigitError(start, c);
        if (c == '"') return string(start);

        switch (c) {
            case '{':
                advance();
                if (!interpBraces.isEmpty()) {
                    interpBraces.push(interpBraces.pop() + 1);
                }
                return new Token(TokenType.LBRACE, "{", start);
            case '}':
                advance();
                if (!interpBraces.isEmpty()) {
                    int depth = interpBraces.pop();
                    if (depth == 0) {
                        return scanStringSegment(start, true);
                    }
                    interpBraces.push(depth - 1);
                }
                return new Token(TokenType.RBRACE, "}", start);
            case '(':
                advance();
                return new Token(TokenType.LPAREN, "(", start);
            case ')':
                advance();
                return new Token(TokenType.RPAREN, ")", start);
            case '+':
                advance();
                if (peek() == '=') {
                    advance();
                    return new Token(TokenType.PLUS_ASSIGN, "+=", start);
                }
                return new Token(TokenType.PLUS, "+", start);
            case '*':
                advance();
                if (peek() == '=') {
                    advance();
                    return new Token(TokenType.STAR_ASSIGN, "*=", start);
                }
                return new Token(TokenType.STAR, "*", start);
            case '/':
                advance();
                if (peek() == '=') {
                    advance();
                    return new Token(TokenType.SLASH_ASSIGN, "/=", start);
                }
                return new Token(TokenType.SLASH, "/", start);
            case '%':
                advance();
                if (peek() == '=') {
                    advance();
                    return new Token(TokenType.PERCENT_ASSIGN, "%=", start);
                }
                return new Token(TokenType.PERCENT, "%", start);
            case ',':
                advance();
                return new Token(TokenType.COMMA, ",", start);
            case '.':
                advance();
                if (peek() == '.') {
                    advance();
                    return new Token(TokenType.DOTDOT, "..", start);
                }
                return new Token(TokenType.DOT, ".", start);
            case '?':
                advance();
                return new Token(TokenType.QUESTION, "?", start);
            case ':':
                advance();
                return new Token(TokenType.COLON, ":", start);
            case '&':
                advance();
                if (peek() == '&') {
                    advance();
                    return new Token(TokenType.AND, "&&", start);
                }
                throw error(start, "Use '&&' for logical and");
            case '|':
                advance();
                if (peek() == '|') {
                    advance();
                    return new Token(TokenType.OR, "||", start);
                }
                throw error(start, "Use '||' for logical or");
            case '!':
                advance();
                if (peek() == '=') {
                    advance();
                    return new Token(TokenType.NEQ, "!=", start);
                }
                return new Token(TokenType.NOT, "!", start);
            case '=':
                advance();
                if (peek() == '=') {
                    advance();
                    return new Token(TokenType.EQ, "==", start);
                }
                return new Token(TokenType.ASSIGN, "=", start);
            case '>':
                advance();
                if (peek() == '=') {
                    advance();
                    return new Token(TokenType.GTE, ">=", start);
                }
                return new Token(TokenType.GT, ">", start);
            case '<':
                advance();
                if (peek() == '=') {
                    advance();
                    return new Token(TokenType.LTE, "<=", start);
                }
                return new Token(TokenType.LT, "<", start);
            case '-':
                advance();
                if (peek() == '>') {
                    advance();
                    return new Token(TokenType.ARROW, "->", start);
                }
                if (peek() == '=') {
                    advance();
                    return new Token(TokenType.MINUS_ASSIGN, "-=", start);
                }
                return new Token(TokenType.MINUS, "-", start);
            default:
                throw error(start, "Unexpected character '" + c + "'");
        }
    }

    private Token identifier(Pos start) {
        int begin = index;
        while (index < source.length()) {
            char c = source.charAt(index);
            if (!isIdentPart(c)) break;
            advance();
        }
        return new Token(TokenType.IDENT, source.substring(begin, index), start);
    }

    private Token number(Pos start) {
        int begin = index;
        while (index < source.length() && isAsciiDigit(source.charAt(index))) advance();
        if (index < source.length() && Character.isDigit(source.charAt(index))) {
            throw nonAsciiDigitError(pos(), source.charAt(index));
        }
        if (index + 1 < source.length() && source.charAt(index) == '.'
            && (isAsciiDigit(source.charAt(index + 1)) || Character.isDigit(source.charAt(index + 1)))) {
            advance();
            if (!isAsciiDigit(source.charAt(index))) {
                throw nonAsciiDigitError(pos(), source.charAt(index));
            }
            while (index < source.length() && isAsciiDigit(source.charAt(index))) advance();
            if (index < source.length() && Character.isDigit(source.charAt(index))) {
                throw nonAsciiDigitError(pos(), source.charAt(index));
            }
            String decimal = source.substring(begin, index);
            double parsed;
            try {
                parsed = Double.parseDouble(decimal);
            } catch (NumberFormatException invalid) {
                throw error(start, "Decimal literal is too large: " + decimal);
            }
            if (!Double.isFinite(parsed)) throw error(start, "Decimal literal is too large: " + decimal);
            return new Token(TokenType.DECIMAL, decimal, start);
        }
        String digits = source.substring(begin, index);
        long value;
        try {
            value = Long.parseLong(digits);
        } catch (NumberFormatException overflow) {
            throw error(start, "Integer literal is too large: " + digits);
        }
        // 数字后面紧挨字母时按“时长字面量”处理（支持 500ms 及复合时长如 1h30m）。
        if (index < source.length() && isIdentStart(source.charAt(index))) {
            long totalMillis = 0L;
            long partValue = value;
            Pos partPos = start;
            while (true) {
                int unitStart = index;
                while (index < source.length() && Character.isLetter(source.charAt(index))) advance();
                String unit = source.substring(unitStart, index);
                long millis = unitMillis(unit, partPos);
                try {
                    totalMillis = Math.addExact(totalMillis, Math.multiplyExact(partValue, millis));
                } catch (ArithmeticException overflow) {
                    throw error(start, "Duration literal is too large: " + source.substring(begin, index));
                }
                if (index >= source.length()) break;
                char next = source.charAt(index);
                if (isAsciiDigit(next)) {
                    partPos = pos();
                    int segBegin = index;
                    while (index < source.length() && isAsciiDigit(source.charAt(index))) advance();
                    if (index < source.length() && Character.isDigit(source.charAt(index))) {
                        throw nonAsciiDigitError(pos(), source.charAt(index));
                    }
                    String segDigits = source.substring(segBegin, index);
                    try {
                        partValue = Long.parseLong(segDigits);
                    } catch (NumberFormatException overflow) {
                        throw error(partPos, "Duration literal is too large: " + source.substring(begin, index));
                    }
                    if (index >= source.length() || !isIdentStart(source.charAt(index))) {
                        throw error(partPos, "Duration segment is missing a unit: " + segDigits);
                    }
                    continue;
                }
                if (Character.isDigit(next)) {
                    throw nonAsciiDigitError(pos(), next);
                }
                break;
            }
            return new Token(TokenType.DURATION, source.substring(begin, index), start, totalMillis);
        }
        return new Token(TokenType.INTEGER, digits, start, value);
    }

    /** 只支持规范列出的固定单位，不接受大小写混写。 */
    private long unitMillis(String unit, Pos pos) {
        return switch (unit) {
            case "ms" -> 1L;
            case "s" -> 1_000L;
            case "m" -> 60_000L;
            case "h" -> 3_600_000L;
            case "d" -> 86_400_000L;
            default -> throw new DiagnosticException(file, pos, Diagnostic.Kind.SYNTAX,
                "Unknown duration unit: " + unit + " (expected ms, s, m, h or d)");
        };
    }

    private Token string(Pos start) {
        advance(); // 开引号
        return scanStringSegment(start, false);
    }

    private Token scanStringSegment(Pos start, boolean continuing) {
        StringBuilder out = new StringBuilder();
        while (true) {
            if (index >= source.length()) {
                throw new DiagnosticException(file, start, Diagnostic.Kind.SYNTAX, "Unterminated string literal");
            }
            char c = source.charAt(index);
            if (c == '"') {
                advance();
                return new Token(continuing ? TokenType.STRING_END : TokenType.STRING, out.toString(), start);
            }
            if (c == '\n') {
                throw new DiagnosticException(file, start, Diagnostic.Kind.SYNTAX,
                    "String literals cannot span multiple lines");
            }
            if (c == '$' && index + 1 < source.length() && source.charAt(index + 1) == '{') {
                advance();
                advance();
                interpBraces.push(0);
                return new Token(continuing ? TokenType.STRING_MID : TokenType.STRING_START, out.toString(), start);
            }
            if (c == '\\') {
                Pos escape = pos();
                advance();
                if (index >= source.length()) {
                    throw new DiagnosticException(file, escape, Diagnostic.Kind.SYNTAX, "Unterminated string literal");
                }
                char escaped = source.charAt(index);
                advance();
                switch (escaped) {
                    case '"' -> out.append('"');
                    case '\\' -> out.append('\\');
                    case '$' -> out.append('$');
                    case 'n' -> out.append('\n');
                    case 't' -> out.append('\t');
                    case 'r' -> out.append('\r');
                    default -> throw new DiagnosticException(file, escape, Diagnostic.Kind.SYNTAX,
                        "Unknown escape sequence: \\" + escaped);
                }
                continue;
            }
            out.append(c);
            advance();
        }
    }

    private void skipTrivia() {
        while (index < source.length()) {
            char c = source.charAt(index);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\uFEFF') {
                advance();
                continue;
            }
            if (c == '/' && index + 1 < source.length()) {
                char n = source.charAt(index + 1);
                if (n == '/') {
                    while (index < source.length() && source.charAt(index) != '\n') advance();
                    continue;
                }
                if (n == '*') {
                    Pos start = pos();
                    advance();
                    advance();
                    boolean closed = false;
                    while (index < source.length()) {
                        if (source.charAt(index) == '*' && index + 1 < source.length()
                            && source.charAt(index + 1) == '/') {
                            advance();
                            advance();
                            closed = true;
                            break;
                        }
                        advance();
                    }
                    if (!closed) {
                        throw new DiagnosticException(file, start, Diagnostic.Kind.SYNTAX,
                            "Unterminated block comment");
                    }
                    continue;
                }
            }
            return;
        }
    }

    private void advance() {
        char c = source.charAt(index++);
        if (c == '\n') {
            line++;
            column = 1;
        } else {
            column++;
        }
    }

    private char peek() {
        return index < source.length() ? source.charAt(index) : '\0';
    }

    private Pos pos() {
        return new Pos(line, column, index);
    }

    private static boolean isAsciiDigit(char c) {
        return DateTimeLiterals.isAsciiDigit(c);
    }

    private static boolean isIdentStart(char c) {
        return Character.isLetter(c) || c == '_';
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || isAsciiDigit(c);
    }

    private DiagnosticException nonAsciiDigitError(Pos pos, char digit) {
        return error(pos, "Non-ASCII digit '" + digit + "' is not allowed; use half-width ASCII digits 0-9");
    }

    private DiagnosticException error(Pos pos, String message) {
        return new DiagnosticException(file, pos, Diagnostic.Kind.SYNTAX, message);
    }
}
