// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.lang;

import io.github.wjiangzhi.zakobakadsl.diag.DiagnosticException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LexerTest {

    private static List<Token> tokens(String source) {
        return new Lexer("test.bsza", source).tokenize();
    }

    @Test
    void keepsLineAndColumnForEveryToken() {
        List<Token> tokens = tokens("main { cron { \"0 0 4 * * *\" } -> backupJob.commit(now) }");
        assertEquals(TokenType.IDENT, tokens.get(0).type());
        assertEquals(1, tokens.get(0).pos().line());
        assertEquals(1, tokens.get(0).pos().column());
        assertEquals(TokenType.LBRACE, tokens.get(1).type());
        assertEquals(6, tokens.get(1).pos().column());
    }

    @Test
    void skipsLineAndBlockComments() {
        List<Token> tokens = tokens("""
            // leading comment
            /* block
               comment */
            backupJob.commit(now)
            """);
        assertEquals(TokenType.IDENT, tokens.get(0).type());
        assertEquals("backupJob", tokens.get(0).text());
        assertEquals(4, tokens.get(0).pos().line());
    }

    @Test
    void readsDurationsAndIntegers() {
        List<Token> tokens = tokens("1s 30s 1m 1h 1d 2026");
        assertEquals(1_000L, tokens.get(0).value());
        assertEquals(30_000L, tokens.get(1).value());
        assertEquals(60_000L, tokens.get(2).value());
        assertEquals(3_600_000L, tokens.get(3).value());
        assertEquals(86_400_000L, tokens.get(4).value());
        assertEquals(TokenType.DURATION, tokens.get(4).type());
        assertEquals(TokenType.INTEGER, tokens.get(5).type());
        assertEquals(2026L, tokens.get(5).value());
    }

    @Test
    void understandsEscapesInStrings() {
        List<Token> tokens = tokens("\"a\\\"b\\\\c\\nd\"");
        assertEquals(TokenType.STRING, tokens.get(0).type());
        assertEquals("a\"b\\c\nd", tokens.get(0).text());
    }

    @Test
    void rejectsUnknownDurationUnit() {
        DiagnosticException failure = assertThrows(DiagnosticException.class, () -> tokens("5x"));
        assertTrue(failure.getMessage().contains("Unknown duration unit"));
    }

    @Test
    void rejectsUnterminatedConstructs() {
        assertThrows(DiagnosticException.class, () -> tokens("\"open"));
        assertThrows(DiagnosticException.class, () -> tokens("/* open"));
        assertEquals(TokenType.ASSIGN, tokens("a = b").get(1).type());
    }

    @Test
    void rejectsMultiLineStrings() {
        assertThrows(DiagnosticException.class, () -> tokens("\"a\nb\""));
    }

    @Test
    void rejectsNonAsciiDigitsWithExactPositionAndHint() {
        DiagnosticException fullwidth = assertThrows(DiagnosticException.class, () -> tokens("  １０s"));
        assertEquals(1, fullwidth.diagnostic().pos().line());
        assertEquals(3, fullwidth.diagnostic().pos().column());
        assertTrue(fullwidth.getMessage().contains("ASCII"));

        DiagnosticException mixedInt = assertThrows(DiagnosticException.class, () -> tokens("1０"));
        assertEquals(2, mixedInt.diagnostic().pos().column());
        assertTrue(mixedInt.getMessage().contains("ASCII"));

        DiagnosticException mixedDecimal = assertThrows(DiagnosticException.class, () -> tokens("1.０"));
        assertEquals(3, mixedDecimal.diagnostic().pos().column());
        assertTrue(mixedDecimal.getMessage().contains("ASCII"));

        DiagnosticException afterIdent = assertThrows(DiagnosticException.class, () -> tokens("val x１ = 1"));
        assertEquals(6, afterIdent.diagnostic().pos().column());
        assertTrue(afterIdent.getMessage().contains("ASCII"));
    }

    @Test
    void rejectsOverflowingIntegerAndDecimalLiteralsAtTokenPosition() {
        DiagnosticException intOverflow = assertThrows(DiagnosticException.class,
            () -> tokens("   99999999999999999999"));
        assertEquals(1, intOverflow.diagnostic().pos().line());
        assertEquals(4, intOverflow.diagnostic().pos().column());
        assertTrue(intOverflow.getMessage().contains("Integer literal is too large"));

        String hugeDecimal = "  1" + "0".repeat(310) + ".0";
        DiagnosticException decOverflow = assertThrows(DiagnosticException.class, () -> tokens(hugeDecimal));
        assertEquals(1, decOverflow.diagnostic().pos().line());
        assertEquals(3, decOverflow.diagnostic().pos().column());
        assertTrue(decOverflow.getMessage().contains("Decimal literal is too large"));
    }

    @Test
    void readsCompoundDurationsMillisecondsOperatorsAndStringInterpolation() {
        List<Token> dur = tokens("500ms 1h30m 2m30s500ms");
        assertEquals(TokenType.DURATION, dur.get(0).type());
        assertEquals(500L, dur.get(0).value());
        assertEquals(5_400_000L, dur.get(1).value());
        assertEquals(150_500L, dur.get(2).value());
        assertThrows(DiagnosticException.class, () -> tokens("1h30"));

        List<Token> ops = tokens(".. ? : += -= *= /= %=");
        assertEquals(TokenType.DOTDOT, ops.get(0).type());
        assertEquals(TokenType.QUESTION, ops.get(1).type());
        assertEquals(TokenType.COLON, ops.get(2).type());
        assertEquals(TokenType.PLUS_ASSIGN, ops.get(3).type());
        assertEquals(TokenType.MINUS_ASSIGN, ops.get(4).type());
        assertEquals(TokenType.STAR_ASSIGN, ops.get(5).type());
        assertEquals(TokenType.SLASH_ASSIGN, ops.get(6).type());
        assertEquals(TokenType.PERCENT_ASSIGN, ops.get(7).type());

        List<Token> interp = tokens("\"a=${x + 1}, \\$b=${y}\"");
        assertEquals(TokenType.STRING_START, interp.get(0).type());
        assertEquals("a=", interp.get(0).text());
        assertEquals(TokenType.IDENT, interp.get(1).type());
        assertEquals(TokenType.STRING_MID, interp.get(4).type());
        assertEquals(", $b=", interp.get(4).text());
        assertEquals(TokenType.STRING_END, interp.get(6).type());
        assertEquals("", interp.get(6).text());
    }
}
