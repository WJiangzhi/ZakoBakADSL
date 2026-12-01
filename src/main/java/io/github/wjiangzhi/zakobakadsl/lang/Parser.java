// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.lang;

import io.github.wjiangzhi.zakobakadsl.diag.Diagnostic;
import io.github.wjiangzhi.zakobakadsl.diag.DiagnosticException;
import io.github.wjiangzhi.zakobakadsl.diag.Pos;
import io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.BoolLit;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.Binary;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.Call;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.CallExpr;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.CondCondition;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.CronBlock;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.CronEntry;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.DurationLit;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.EventBlock;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.EventEntry;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.Expr;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.FunctionCall;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.IfCondition;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.IntLit;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.IntervalBlock;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.LifecycleBlock;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.Name;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.Property;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.StringLit;
import static io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes.Unary;

/**
 * 递归下降语法分析器。
 *
 * <p>顶层调度入口放在 {@code main} 中，生命周期可独立声明并包含调度入口。
 * 类型、动作和 Cron 表达式由语义检查器校验。
 */
public final class Parser {
    private static final Set<String> SCHEDULING_KEYWORDS = Set.of("cron", "interval", "event", "lifecycle");

    private final String file;
    private final List<Token> tokens;
    private int at;
    private boolean inMain;

    public Parser(String file, List<Token> tokens) {
        this.file = file;
        this.tokens = tokens;
    }

    public Nodes.Program parseProgram() {
        List<Nodes.Statement> statements = new ArrayList<>();
        while (!check(TokenType.EOF)) {
            if (peek().type() == TokenType.IDENT && peek().text().equals("main")) {
                advance();
                expect(TokenType.LBRACE, "'{' after main");
                inMain = true;
                while (!check(TokenType.RBRACE)) {
                    if (check(TokenType.EOF)) throw error(peek(), "Unterminated main block");
                    if (peek().type() == TokenType.IDENT && peek().text().equals("lifecycle"))
                        throw error(peek(), "lifecycle must be outside main");
                    statements.add(parseStatement());
                }
                advance();
                inMain = false;
            } else {
                statements.add(parseStatement());
            }
        }
        return new Nodes.Program(statements);
    }

    // ------------------------------------------------------------------ 顶层

    private Nodes.Statement parseStatement() {
        Token token = peek();
        String expectedKeywords = inMain
            ? "Expected one of: cron, interval, event, if, when, val, const, storage but found "
            : "Expected one of: main, lifecycle, val, const, storage but found ";
        if (token.type() != TokenType.IDENT) {
            throw error(token, expectedKeywords + token.describe());
        }
        if (!inMain && Set.of("cron", "event", "interval").contains(token.text())) {
            throw error(token, "Top-level " + token.text() + " must be inside main { ... }");
        }
        return switch (token.text()) {
            case "if" -> {
                if (!inMain) throw error(token, "if outside lifecycle must be inside main");
                yield new LifecycleBlock(token.pos(), "__server_run", parseIfChain());
            }
            case "when" -> {
                if (!inMain) throw error(token, "when outside lifecycle must be inside main");
                yield new LifecycleBlock(token.pos(), "__server_run", List.of(parseWhen()));
            }
            case "val", "const", "storage" -> parseVariable();
            case "cron" -> parseCron();
            case "interval" -> parseInterval();
            case "event" -> parseEvent();
            case "lifecycle" -> parseLifecycle();
            default -> throw error(token, expectedKeywords + token.describe());
        };
    }

    private Nodes.Variable parseVariable() {
        Token start = advance();
        String mode = start.text();
        if (!mode.equals("val")) expectIdent("val");
        Token name = expect(TokenType.IDENT, "a variable name");
        expect(TokenType.ASSIGN, "'=' after variable name");
        return new Nodes.Variable(start.pos(), name.text(), mode, parseExpression());
    }

    private CronBlock parseCron() {
        Token start = expectIdent("cron");
        boolean single = match(TokenType.LPAREN);
        if (!single) expect(TokenType.LBRACE, "'{' or '(' after 'cron'");
        List<CronEntry> entries = new ArrayList<>();
        if (check(single ? TokenType.RPAREN : TokenType.RBRACE)) {
            throw new DiagnosticException(file, start.pos(), Diagnostic.Kind.SYNTAX,
                "A cron block needs at least one expression");
        }
        while (true) {
            rejectSchedulingKeyword("cron");
            Token next = peek();
            if (next.type() != TokenType.STRING && next.type() != TokenType.IDENT && next.type() != TokenType.LPAREN) {
                throw error(next, "Expected a quoted cron expression or const val String but found " + next.describe());
            }
            Expr expression = parseExpression();
            entries.add(new CronEntry(expression.pos(), expression));
            if (!single && match(TokenType.COMMA)) continue;
            break;
        }
        expect(single ? TokenType.RPAREN : TokenType.RBRACE, "closing cron delimiter");
        ScheduleModifiers mods = parseScheduleModifiers("cron");
        Nodes.Action action = parseArrowAction("cron");
        return new CronBlock(start.pos(), entries, mods.guard(), mods.cooldown(), action);
    }

    private IntervalBlock parseInterval() {
        Token start = expectIdent("interval");
        expect(TokenType.LPAREN, "'(' after 'interval'");
        Token periodToken = peek();
        if (periodToken.type() != TokenType.DURATION && periodToken.type() != TokenType.IDENT
            && periodToken.type() != TokenType.LPAREN && periodToken.type() != TokenType.INTEGER
            && periodToken.type() != TokenType.DECIMAL) {
            throw new DiagnosticException(file, periodToken.pos(), Diagnostic.Kind.SYNTAX,
                "interval expects a duration literal such as 30s, 10m, 4h or 1d");
        }
        Expr period = parseExpression();
        if (period instanceof Name name && name.name().equals("now")) {
            throw new DiagnosticException(file, name.pos(), Diagnostic.Kind.SYNTAX,
                "interval(now) is not allowed; use a fixed duration such as 30s, 10m, 4h or 1d");
        }
        if (period instanceof DurationLit literal && literal.millis() <= 0) {
            throw new DiagnosticException(file, literal.pos(), Diagnostic.Kind.SYNTAX,
                "interval duration must be greater than zero");
        }
        if (period instanceof IntLit || period instanceof Nodes.DecimalLit) {
            throw new DiagnosticException(file, period.pos(), Diagnostic.Kind.SYNTAX,
                "interval expects a duration literal such as 30s, 10m, 4h or 1d");
        }
        Expr initialDelay = null;
        Expr nextFlag = null;
        while (match(TokenType.COMMA)) {
            Token option = expect(TokenType.IDENT, "an interval option ('after' or 'next')");
            expect(TokenType.ASSIGN, "'=' after '" + option.text() + "'");
            Expr value = parseExpression();
            switch (option.text()) {
                case "after" -> {
                    if (initialDelay != null) throw error(option, "Duplicate interval option: after");
                    if (nextFlag != null) throw error(option, "Cannot specify both 'after' and 'next' in interval");
                    initialDelay = value;
                }
                case "next" -> {
                    if (nextFlag != null) throw error(option, "Duplicate interval option: next");
                    if (initialDelay != null) throw error(option, "Cannot specify both 'after' and 'next' in interval");
                    nextFlag = value;
                }
                default -> throw error(option, "Unknown interval option: " + option.text() + " (expected 'after' or 'next')");
            }
        }
        expect(TokenType.RPAREN, "')' after the interval duration");
        ScheduleModifiers mods = parseScheduleModifiers("interval");
        Nodes.Action action = parseArrowAction("interval");
        return new IntervalBlock(start.pos(), period, initialDelay, nextFlag, mods.guard(), mods.cooldown(), action);
    }

    private EventBlock parseEvent() {
        Token start = expectIdent("event");
        List<EventEntry> entries = new ArrayList<>();
        if (match(TokenType.LPAREN)) {
            if (check(TokenType.RPAREN)) {
                throw new DiagnosticException(file, start.pos(), Diagnostic.Kind.SYNTAX,
                    "An event block needs at least one event name");
            }
            parseEventNames(entries);
            expect(TokenType.RPAREN, "')' to close the event list");
        } else if (match(TokenType.LBRACE)) {
            if (check(TokenType.RBRACE)) {
                throw new DiagnosticException(file, start.pos(), Diagnostic.Kind.SYNTAX,
                    "An event block needs at least one event name");
            }
            parseEventNames(entries);
            expect(TokenType.RBRACE, "'}' to close the event list");
        } else {
            throw error(peek(), "Expected '(' or '{' after 'event'");
        }
        ScheduleModifiers mods = parseScheduleModifiers("event");
        Nodes.Action action = parseArrowAction("event");
        return new EventBlock(start.pos(), entries, mods.guard(), mods.cooldown(), action);
    }

    private record ScheduleModifiers(Expr guard, Expr cooldown) {}

    private ScheduleModifiers parseScheduleModifiers(String owner) {
        Expr guard = null;
        Expr cooldown = null;
        while (peek().type() == TokenType.IDENT) {
            String kw = peek().text();
            if (kw.equals("if")) {
                if (guard != null) throw error(peek(), "Duplicate 'if' guard on " + owner);
                advance();
                guard = parseParenthesizedGuard(owner);
            } else if (kw.equals("cooldown")) {
                if (cooldown != null) throw error(peek(), "Duplicate 'cooldown' on " + owner);
                advance();
                expect(TokenType.LPAREN, "'(' after cooldown");
                cooldown = parseExpression();
                expect(TokenType.RPAREN, "')' after cooldown duration");
            } else {
                break;
            }
        }
        return new ScheduleModifiers(guard, cooldown);
    }

    private record ConditionModifiers(Expr sustain, Expr cooldown) {}

    private ConditionModifiers parseConditionModifiers() {
        Expr sustain = null;
        Expr cooldown = null;
        while (peek().type() == TokenType.IDENT) {
            String kw = peek().text();
            if (kw.equals("in")) {
                if (sustain != null) throw error(peek(), "Duplicate 'in' sustain modifier");
                advance();
                if (match(TokenType.LPAREN)) {
                    sustain = parseExpression();
                    expect(TokenType.RPAREN, "')' after sustain duration");
                } else {
                    sustain = parseAdditive();
                }
            } else if (kw.equals("cooldown")) {
                if (cooldown != null) throw error(peek(), "Duplicate 'cooldown' modifier");
                advance();
                expect(TokenType.LPAREN, "'(' after cooldown");
                cooldown = parseExpression();
                expect(TokenType.RPAREN, "')' after cooldown duration");
            } else {
                break;
            }
        }
        return new ConditionModifiers(sustain, cooldown);
    }

    private void parseEventNames(List<EventEntry> entries) {
        while (true) {
            rejectSchedulingKeyword("event");
            Token namespace = expect(TokenType.IDENT, "an event name such as server.empty");
            expect(TokenType.DOT, "'.' between the event group and the event name");
            Token name = expect(TokenType.IDENT, "an event name after '.'");
            entries.add(new EventEntry(namespace.pos(), namespace.text() + "." + name.text()));
            if (match(TokenType.COMMA)) continue;
            return;
        }
    }

    private LifecycleBlock parseLifecycle() {
        Token start = expectIdent("lifecycle");
        expect(TokenType.LPAREN, "'(' after 'lifecycle'");
        Token kindToken = peek();
        String kind;
        Expr periodExpr = null;
        if (kindToken.type() != TokenType.IDENT && kindToken.type() != TokenType.DURATION
            && kindToken.type() != TokenType.LPAREN && kindToken.type() != TokenType.INTEGER
            && kindToken.type() != TokenType.DECIMAL) {
            throw error(kindToken, "Expected a lifecycle duration or calendar unit");
        }
        Expr expr = parseExpression();
        if (expr instanceof DurationLit literal) {
            if (literal.millis() <= 0) {
                throw error(kindToken, "Lifecycle duration must be greater than zero");
            }
            kind = "duration:" + literal.millis();
        } else if (expr instanceof Name name) {
            kind = name.name();
        } else {
            kind = "";
            periodExpr = expr;
        }
        expect(TokenType.RPAREN, "')' after the lifecycle constant");
        expect(TokenType.LBRACE, "'{' to open the lifecycle block");

        List<Nodes.ConditionNode> conditions = new ArrayList<>();
        List<Nodes.Statement> schedules = new ArrayList<>();
        while (!check(TokenType.RBRACE)) {
            if (check(TokenType.EOF)) {
                throw error(peek(), "Unterminated lifecycle block");
            }
            Token token = peek();
            if (token.type() != TokenType.IDENT) {
                throw error(token, "Expected one of: if, when, cond, cron, interval, event but found " + token.describe());
            }
            switch (token.text()) {
                case "cron" -> schedules.add(parseCron());
                case "event" -> schedules.add(parseEvent());
                case "interval" -> schedules.add(parseInterval());
                case "if" -> conditions.addAll(parseIfChain());
                case "when" -> conditions.add(parseWhen());
                case "cond" -> conditions.add(parseCond());
                default -> throw error(token, "Expected one of: if, when, cond, cron, interval, event but found "
                    + token.describe());
            }
        }
        expect(TokenType.RBRACE, "'}' to close the lifecycle block");
        return new LifecycleBlock(start.pos(), kind, periodExpr, conditions, schedules);
    }

    private List<Nodes.ConditionNode> parseIfChain() {
        List<Nodes.ConditionNode> branches = new ArrayList<>();
        Token start = expectIdent("if");
        Expr guard = parseParenthesizedGuard("if");
        ConditionModifiers mods = parseConditionModifiers();
        boolean once = match(TokenType.ARROW);
        branches.add(new IfCondition(start.pos(), guard, parseCallBlock("if"), once, start.pos(),
            mods.sustain(), mods.cooldown()));
        Expr previous = guard;
        while (peek().type() == TokenType.IDENT
            && (peek().text().equals("elif") || peek().text().equals("elseif") || peek().text().equals("else"))) {
            Token branch = advance();
            boolean otherwise = branch.text().equals("else");
            if (otherwise && peek().type() == TokenType.IDENT && peek().text().equals("if")) {
                advance();
                otherwise = false;
            }
            Expr selected;
            if (otherwise) {
                selected = new Unary(branch.pos(), "!", previous);
            } else {
                Expr next = parseParenthesizedGuard(branch.text());
                selected = new Binary(branch.pos(), "&&", new Unary(branch.pos(), "!", previous), next);
                previous = new Binary(branch.pos(), "||", previous, next);
            }
            ConditionModifiers branchMods = parseConditionModifiers();
            boolean branchOnce = match(TokenType.ARROW);
            branches.add(new IfCondition(branch.pos(), selected, parseCallBlock(branch.text()), branchOnce,
                start.pos(), branchMods.sustain(), branchMods.cooldown()));
            if (otherwise) break;
        }
        return branches;
    }

    private Expr parseParenthesizedGuard(String owner) {
        expect(TokenType.LPAREN, "'(' after " + owner);
        Expr guard = parseExpression();
        expect(TokenType.RPAREN, "')' after the condition");
        return guard;
    }

    private IfCondition parseWhen() {
        Token start = expectIdent("when");
        expect(TokenType.LPAREN, "'(' after when");
        Token pattern = expect(TokenType.STRING, "a quoted date or time pattern");
        expect(TokenType.RPAREN, "')' after when pattern");
        Expr guard = parseWhenPattern(pattern);
        ConditionModifiers mods = parseConditionModifiers();
        boolean once = match(TokenType.ARROW);
        return new IfCondition(start.pos(), guard, parseCallBlock("when"), once, null,
            mods.sustain(), mods.cooldown());
    }

    private Expr parseWhenPattern(Token pattern) {
        String text = pattern.text();
        if (text.isEmpty() || !text.equals(text.trim())) {
            throw error(pattern, "when expects year/month/day or hour:minute:second");
        }
        String[] segments = text.split("\\s+");
        Expr guard;
        if (segments.length == 1) {
            boolean hasDateSep = segments[0].indexOf('/') >= 0 || segments[0].indexOf('-') >= 0;
            boolean hasColon = segments[0].indexOf(':') >= 0;
            if (hasDateSep == hasColon) {
                throw error(pattern, "when expects year/month/day or hour:minute:second");
            }
            guard = hasDateSep ? parseWhenDate(pattern, segments[0]) : parseWhenTime(pattern, segments[0]);
        } else if (segments.length == 2) {
            Expr dateExpr = parseWhenDate(pattern, segments[0]);
            Expr timeExpr = parseWhenTime(pattern, segments[1]);
            guard = andGuard(pattern.pos(), dateExpr, timeExpr);
        } else {
            throw error(pattern, "when expects year/month/day, hour:minute:second, or both");
        }
        return guard != null ? guard : new BoolLit(pattern.pos(), true);
    }

    private Expr parseWhenDate(Token pattern, String segment) {
        boolean hasSlash = segment.indexOf('/') >= 0;
        boolean hasDash = segment.indexOf('-') >= 0;
        if (hasSlash == hasDash) {
            throw error(pattern, "when expects year/month/day or year-month-day");
        }
        String[] parts = segment.split(hasSlash ? "/" : "-", -1);
        if (parts.length != 3) {
            throw error(pattern, "when expects year/month/day or hour:minute:second");
        }
        String[] names = {"year", "month", "day"};
        int[] minimum = {1, 1, 1};
        int[] maximum = {DateTimeLiterals.MAX_YEAR, 12, 31};
        int[] maxDigits = {9, 2, 2};
        Integer[] values = new Integer[3];
        Expr guard = null;
        for (int i = 0; i < 3; i++) {
            if (parts[i].equals("*") || parts[i].equals("any")) continue;
            int value = parseWhenComponent(pattern, parts[i], maxDigits[i], minimum[i], maximum[i]);
            values[i] = value;
            Expr property = new Property(pattern.pos(), new Name(pattern.pos(), "date"), names[i]);
            Expr eq = new Binary(pattern.pos(), "==", property, new IntLit(pattern.pos(), value));
            guard = andGuard(pattern.pos(), guard, eq);
        }
        try {
            DateTimeLiterals.validateWhenDate(values[0], values[1], values[2]);
        } catch (IllegalArgumentException invalid) {
            throw error(pattern, invalid.getMessage());
        }
        return guard;
    }

    private Expr parseWhenTime(Token pattern, String segment) {
        if (segment.indexOf('/') >= 0 || segment.indexOf('-') >= 0) {
            throw error(pattern, "when expects hour:minute:second");
        }
        String[] parts = segment.split(":", -1);
        if (parts.length != 3) {
            throw error(pattern, "when expects year/month/day or hour:minute:second");
        }
        String[] names = {"hour", "minute", "second"};
        int[] maximum = {23, 59, 59};
        Integer[] values = new Integer[3];
        for (int i = 0; i < 3; i++) {
            if (parts[i].equals("*") || parts[i].equals("any")) continue;
            values[i] = parseWhenComponent(pattern, parts[i], 2, 0, maximum[i]);
        }
        if (values[0] != null && values[1] != null && values[2] != null) {
            return new CallExpr(pattern.pos(), new Name(pattern.pos(), "time"), "is", List.of(
                new IntLit(pattern.pos(), values[0]),
                new IntLit(pattern.pos(), values[1]),
                new IntLit(pattern.pos(), values[2])));
        }
        Expr guard = null;
        for (int i = 0; i < 3; i++) {
            if (values[i] == null) continue;
            Expr property = new Property(pattern.pos(), new Name(pattern.pos(), "time"), names[i]);
            Expr eq = new Binary(pattern.pos(), "==", property, new IntLit(pattern.pos(), values[i]));
            guard = andGuard(pattern.pos(), guard, eq);
        }
        return guard;
    }

    private int parseWhenComponent(Token pattern, String part, int maxDigits, int min, int max) {
        if (!DateTimeLiterals.isAsciiDigits(part, 1, maxDigits)) {
            if (DateTimeLiterals.isAsciiDigits(part, 1, part.length())) {
                throw error(pattern, "when pattern component out of range: " + part);
            }
            throw error(pattern, "Invalid when pattern component: " + part);
        }
        int value;
        try {
            value = Integer.parseInt(part);
        } catch (NumberFormatException overflow) {
            throw error(pattern, "when pattern component out of range: " + part);
        }
        if (value < min || value > max) {
            throw error(pattern, "when pattern component out of range: " + part);
        }
        return value;
    }

    private static Expr andGuard(Pos pos, Expr left, Expr right) {
        if (left == null) return right;
        if (right == null) return left;
        return new Binary(pos, "&&", left, right);
    }

    private CondCondition parseCond() {
        Token start = expectIdent("cond");
        expect(TokenType.LBRACE, "'{' after 'cond'");
        Expr guard;
        if (isCondBlockStart()) {
            List<Nodes.CondStmt> statements = parseCondBlockBody();
            expect(TokenType.RBRACE, "'}' after the condition");
            guard = new Nodes.BlockExpr(start.pos(), statements);
        } else {
            guard = parseExpression();
            if (!check(TokenType.RBRACE)) {
                throw error(peek(), "Expected '}' after condition expression (multi-statement cond blocks require 'return <expr>')");
            }
            advance();
        }
        ConditionModifiers mods = parseConditionModifiers();
        Nodes.Action action = parseArrowAction("cond");
        return new CondCondition(start.pos(), guard, action, mods.sustain(), mods.cooldown());
    }

    private boolean isCondBlockStart() {
        Token token = peek();
        if (token.type() != TokenType.IDENT) return false;
        String text = token.text();
        if (text.equals("val") || text.equals("const") || text.equals("storage")
            || text.equals("if") || text.equals("return")) {
            return true;
        }
        return at + 1 < tokens.size() && isAssignToken(tokens.get(at + 1).type());
    }

    private List<Nodes.CondStmt> parseCondBlockBody() {
        List<Nodes.CondStmt> statements = new ArrayList<>();
        while (!check(TokenType.RBRACE)) {
            if (check(TokenType.EOF)) throw error(peek(), "Unterminated cond block");
            statements.add(parseCondStmt());
        }
        return statements;
    }

    private Nodes.CondStmt parseCondStmt() {
        Token token = peek();
        if (token.type() != TokenType.IDENT) {
            throw error(token, "Expected val, const, if, return or variable assignment in cond block but found "
                + token.describe());
        }
        switch (token.text()) {
            case "val", "const", "storage" -> {
                Token start = advance();
                String mode = start.text();
                if (!mode.equals("val")) expectIdent("val");
                Token name = expect(TokenType.IDENT, "a variable name");
                expect(TokenType.ASSIGN, "'=' after variable name");
                return new Nodes.CondVar(start.pos(), name.text(), mode, parseExpression());
            }
            case "return" -> {
                Token ret = advance();
                return new Nodes.CondReturn(ret.pos(), parseExpression());
            }
            case "if" -> {
                return parseCondIf();
            }
            default -> {
                if (at + 1 < tokens.size() && isAssignToken(tokens.get(at + 1).type())) {
                    Token name = advance();
                    Expr value = parseAssignedValue(name);
                    return new Nodes.CondAssign(name.pos(), name.text(), value);
                }
                throw error(token, "Expected val, const, if, return or variable assignment in cond block (use 'return <expr>' to return a Boolean)");
            }
        }
    }

    private Nodes.CondIf parseCondIf() {
        Token start = expectIdent("if");
        Expr guard = parseParenthesizedGuard("if");
        expect(TokenType.LBRACE, "'{' to open cond if branch");
        List<Nodes.CondStmt> thenBranch = parseCondBlockBody();
        expect(TokenType.RBRACE, "'}' to close cond if branch");
        List<Nodes.CondStmt> elseBranch = List.of();
        if (peek().type() == TokenType.IDENT) {
            String next = peek().text();
            if (next.equals("elif") || next.equals("elseif")) {
                elseBranch = List.of(parseCondElif());
            } else if (next.equals("else")) {
                advance();
                if (peek().type() == TokenType.IDENT && peek().text().equals("if")) {
                    elseBranch = List.of(parseCondIf());
                } else {
                    expect(TokenType.LBRACE, "'{' after else");
                    elseBranch = parseCondBlockBody();
                    expect(TokenType.RBRACE, "'}' to close cond else branch");
                }
            }
        }
        return new Nodes.CondIf(start.pos(), guard, thenBranch, elseBranch);
    }

    private Nodes.CondIf parseCondElif() {
        Token branch = advance();
        Expr guard = parseParenthesizedGuard(branch.text());
        expect(TokenType.LBRACE, "'{' to open cond " + branch.text() + " branch");
        List<Nodes.CondStmt> thenBranch = parseCondBlockBody();
        expect(TokenType.RBRACE, "'}' to close cond " + branch.text() + " branch");
        List<Nodes.CondStmt> elseBranch = List.of();
        if (peek().type() == TokenType.IDENT) {
            String next = peek().text();
            if (next.equals("elif") || next.equals("elseif")) {
                elseBranch = List.of(parseCondElif());
            } else if (next.equals("else")) {
                advance();
                if (peek().type() == TokenType.IDENT && peek().text().equals("if")) {
                    elseBranch = List.of(parseCondIf());
                } else {
                    expect(TokenType.LBRACE, "'{' after else");
                    elseBranch = parseCondBlockBody();
                    expect(TokenType.RBRACE, "'}' to close cond else branch");
                }
            }
        }
        return new Nodes.CondIf(branch.pos(), guard, thenBranch, elseBranch);
    }

    // ------------------------------------------------------------------ 动作

    private static boolean isAssignToken(TokenType type) {
        return type == TokenType.ASSIGN || type == TokenType.PLUS_ASSIGN || type == TokenType.MINUS_ASSIGN
            || type == TokenType.STAR_ASSIGN || type == TokenType.SLASH_ASSIGN || type == TokenType.PERCENT_ASSIGN;
    }

    private Expr parseAssignedValue(Token name) {
        Token op = advance();
        Expr rhs = parseExpression();
        return switch (op.type()) {
            case ASSIGN -> rhs;
            case PLUS_ASSIGN -> new Binary(op.pos(), "+", new Name(name.pos(), name.text()), rhs);
            case MINUS_ASSIGN -> new Binary(op.pos(), "-", new Name(name.pos(), name.text()), rhs);
            case STAR_ASSIGN -> new Binary(op.pos(), "*", new Name(name.pos(), name.text()), rhs);
            case SLASH_ASSIGN -> new Binary(op.pos(), "/", new Name(name.pos(), name.text()), rhs);
            case PERCENT_ASSIGN -> new Binary(op.pos(), "%", new Name(name.pos(), name.text()), rhs);
            default -> throw error(op, "Unexpected assignment operator: " + op.text());
        };
    }

    private Call parseAssignmentCall() {
        Token name = advance();
        return new Call(name.pos(), "__variable", name.text(), List.of(parseAssignedValue(name)));
    }

    /** 消费 {@code ->} 之后解析动作组、单条赋值或单个动作。 */
    private Nodes.Action parseArrowAction(String owner) {
        expect(TokenType.ARROW, "'->' after the " + owner + " block");
        if (match(TokenType.LBRACE)) return parseCallBlockBody(owner, true);
        if (peek().type() == TokenType.IDENT && at + 1 < tokens.size() && isAssignToken(tokens.get(at + 1).type())) {
            Call assign = parseAssignmentCall();
            return new Nodes.Action(assign.pos(), List.of(assign));
        }
        Call call = parseCall();
        return new Nodes.Action(call.pos(), List.of(call));
    }

    /** 解析 {@code { calls }}，用于 {@code if} 的动作体。 */
    private Nodes.Action parseCallBlock(String owner) {
        expect(TokenType.LBRACE, "'{' to open the action block");
        boolean allowActionIf = !owner.equals("if") && !owner.equals("elif")
            && !owner.equals("elseif") && !owner.equals("else") && !owner.equals("when");
        return parseCallBlockBody(owner, allowActionIf);
    }

    private Nodes.Action parseCallBlockBody(String owner, boolean allowActionIf) {
        Pos start = peek().pos();
        List<Call> calls = new ArrayList<>();
        while (!check(TokenType.RBRACE)) {
            if (check(TokenType.EOF)) throw error(peek(), "Unterminated action block");
            Token token = peek();
            if (token.type() == TokenType.IDENT && token.text().equals("if")) {
                if (!allowActionIf) {
                    throw error(token, "Nested if is not allowed inside " + owner);
                }
                calls.add(parseActionIf());
                continue;
            }
            if (token.type() == TokenType.IDENT
                && (token.text().equals("when") || token.text().equals("cond")
                    || SCHEDULING_KEYWORDS.contains(token.text()))) {
                throw error(token, "Nested " + token.text() + " is not allowed inside " + owner);
            }
            if (token.type() == TokenType.IDENT && at + 1 < tokens.size() && isAssignToken(tokens.get(at + 1).type())) {
                calls.add(parseAssignmentCall());
            } else {
                calls.add(parseCall());
            }
        }
        expect(TokenType.RBRACE, "'}' to close the action block");
        return new Nodes.Action(start, calls);
    }

    private Call parseActionIf() {
        Token start = expectIdent("if");
        List<Nodes.ActionBranch> branches = new ArrayList<>();
        Expr guard = parseParenthesizedGuard("if");
        expect(TokenType.LBRACE, "'{' to open action if branch");
        List<Call> calls = parseCallBlockBody("action if", false).calls();
        branches.add(new Nodes.ActionBranch(start.pos(), guard, calls));
        while (peek().type() == TokenType.IDENT
            && (peek().text().equals("elif") || peek().text().equals("elseif") || peek().text().equals("else"))) {
            Token branch = advance();
            boolean otherwise = branch.text().equals("else");
            if (otherwise && peek().type() == TokenType.IDENT && peek().text().equals("if")) {
                advance();
                otherwise = false;
            }
            Expr branchGuard = otherwise ? null : parseParenthesizedGuard(branch.text());
            expect(TokenType.LBRACE, "'{' to open action " + branch.text() + " branch");
            List<Call> branchCalls = parseCallBlockBody("action " + branch.text(), false).calls();
            branches.add(new Nodes.ActionBranch(branch.pos(), branchGuard, branchCalls));
            if (otherwise) break;
        }
        return new Call(start.pos(), "__if", "", List.of(), branches);
    }

    private Call parseCall() {
        Token namespace = expect(TokenType.IDENT, "an action namespace such as backupJob");
        expect(TokenType.DOT, "'.' between the namespace and the method");
        Token method = expect(TokenType.IDENT, "a method name such as commit");
        expect(TokenType.LPAREN, "'(' after the method name");
        List<Expr> args = new ArrayList<>();
        if (!check(TokenType.RPAREN)) {
            while (true) {
                args.add(parseExpression());
                if (match(TokenType.COMMA)) continue;
                break;
            }
        }
        expect(TokenType.RPAREN, "')' to close the argument list");
        return new Call(namespace.pos(), namespace.text(), method.text(), args);
    }

    // ------------------------------------------------------------------ 表达式

    public Expr parseExpression() {
        return parseTernary();
    }

    private Expr parseTernary() {
        Expr condition = parseOr();
        if (match(TokenType.QUESTION)) {
            Expr thenExpr = parseTernary();
            expect(TokenType.COLON, "':' in ternary expression");
            Expr elseExpr = parseTernary();
            return new Nodes.Ternary(condition.pos(), condition, thenExpr, elseExpr);
        }
        return condition;
    }

    private Expr parseOr() {
        Expr left = parseAnd();
        while (check(TokenType.OR)) {
            Token op = advance();
            left = new Binary(op.pos(), "||", left, parseAnd());
        }
        return left;
    }

    private Expr parseAnd() {
        Expr left = parseEquality();
        while (check(TokenType.AND)) {
            Token op = advance();
            left = new Binary(op.pos(), "&&", left, parseEquality());
        }
        return left;
    }

    private Expr parseEquality() {
        Expr left = parseComparison();
        while (check(TokenType.EQ) || check(TokenType.NEQ)) {
            Token op = advance();
            left = new Binary(op.pos(), op.text(), left, parseComparison());
        }
        return left;
    }

    private Expr parseComparison() {
        Expr left = parseAdditive();
        while (check(TokenType.GT) || check(TokenType.LT) || check(TokenType.GTE) || check(TokenType.LTE)
            || (check(TokenType.IDENT) && peek().text().equals("in"))) {
            Token op = advance();
            if (op.type() == TokenType.IDENT && op.text().equals("in")) {
                if (match(TokenType.LBRACE)) {
                    if (check(TokenType.RBRACE)) {
                        throw error(op, "Set after 'in' must contain at least one element");
                    }
                    List<Expr> elements = new ArrayList<>();
                    while (true) {
                        elements.add(parseExpression());
                        if (match(TokenType.COMMA)) continue;
                        break;
                    }
                    expect(TokenType.RBRACE, "'}' to close set in 'in' expression");
                    left = new Nodes.InSet(op.pos(), left, elements);
                } else {
                    Expr start = parseAdditive();
                    expect(TokenType.DOTDOT, "'..' between range start and end");
                    Expr end = parseAdditive();
                    left = new Nodes.InRange(op.pos(), left, start, end);
                }
            } else {
                left = new Binary(op.pos(), op.text(), left, parseAdditive());
            }
        }
        return left;
    }

    private Expr parseAdditive() {
        Expr left = parseMultiplicative();
        while (check(TokenType.PLUS) || check(TokenType.MINUS)) {
            Token op = advance();
            left = new Binary(op.pos(), op.text(), left, parseMultiplicative());
        }
        return left;
    }

    private Expr parseMultiplicative() {
        Expr left = parseUnary();
        while (check(TokenType.STAR) || check(TokenType.SLASH) || check(TokenType.PERCENT)) {
            Token op = advance();
            left = new Binary(op.pos(), op.text(), left, parseUnary());
        }
        return left;
    }

    private Expr parseUnary() {
        if (check(TokenType.NOT) || check(TokenType.MINUS)) {
            Token op = advance();
            return new Unary(op.pos(), op.text(), parseUnary());
        }
        return parsePostfix();
    }

    private Expr parsePostfix() {
        Expr target = parsePrimary();
        while (check(TokenType.DOT)) {
            Token dot = advance();
            Token name = expect(TokenType.IDENT, "a member name after '.'");
            if (match(TokenType.LPAREN)) {
                List<Expr> args = new ArrayList<>();
                if (!check(TokenType.RPAREN)) {
                    while (true) {
                        args.add(parseExpression());
                        if (match(TokenType.COMMA)) continue;
                        break;
                    }
                }
                expect(TokenType.RPAREN, "')' to close the argument list");
                target = new CallExpr(dot.pos(), target, name.text(), args);
            } else {
                target = new Property(dot.pos(), target, name.text());
            }
        }
        return target;
    }

    private Expr parsePrimary() {
        Token token = peek();
        switch (token.type()) {
            case INTEGER:
                advance();
                return new IntLit(token.pos(), token.value());
            case DECIMAL:
                advance();
                return new Nodes.DecimalLit(token.pos(), Double.parseDouble(token.text()));
            case DURATION:
                advance();
                return new DurationLit(token.pos(), token.value());
            case STRING:
                advance();
                return new StringLit(token.pos(), token.text());
            case STRING_START: {
                advance();
                Expr result = new StringLit(token.pos(), token.text());
                while (true) {
                    Expr part = parseExpression();
                    result = new Binary(part.pos(), "+", result, part);
                    if (check(TokenType.STRING_MID)) {
                        Token mid = advance();
                        if (!mid.text().isEmpty()) {
                            result = new Binary(mid.pos(), "+", result, new StringLit(mid.pos(), mid.text()));
                        }
                        continue;
                    }
                    if (check(TokenType.STRING_END)) {
                        Token end = advance();
                        if (!end.text().isEmpty()) {
                            result = new Binary(end.pos(), "+", result, new StringLit(end.pos(), end.text()));
                        }
                        break;
                    }
                    throw error(peek(), "Expected '}' and continuation of interpolated string");
                }
                return result;
            }
            case LPAREN: {
                advance();
                Expr inner = parseExpression();
                expect(TokenType.RPAREN, "')' after the expression");
                return inner;
            }
            case IDENT: {
                advance();
                if (token.text().equals("true")) return new BoolLit(token.pos(), true);
                if (token.text().equals("false")) return new BoolLit(token.pos(), false);
                if (match(TokenType.LPAREN)) {
                    List<Expr> args = new ArrayList<>();
                    if (!check(TokenType.RPAREN)) {
                        while (true) {
                            args.add(parseExpression());
                            if (match(TokenType.COMMA)) continue;
                            break;
                        }
                    }
                    expect(TokenType.RPAREN, "')' to close the argument list");
                    return new FunctionCall(token.pos(), token.text(), args);
                }
                return new Name(token.pos(), token.text());
            }
            default:
                throw error(token, "Expected an expression but found " + token.describe());
        }
    }

    // ------------------------------------------------------------------ 工具

    private void rejectSchedulingKeyword(String owner) {
        Token token = peek();
        if (token.type() == TokenType.IDENT && SCHEDULING_KEYWORDS.contains(token.text())) {
            throw error(token, "Nested " + token.text() + " is not allowed inside " + owner);
        }
    }

    private Token expectIdent(String text) {
        Token token = expect(TokenType.IDENT, "'" + text + "'");
        if (!token.text().equals(text)) {
            throw error(token, "Expected '" + text + "' but found " + token.describe());
        }
        return token;
    }

    private Token expect(TokenType type, String what) {
        Token token = peek();
        if (token.type() != type) {
            throw error(token, "Expected " + what + " but found " + token.describe());
        }
        return advance();
    }

    private boolean match(TokenType type) {
        if (!check(type)) return false;
        advance();
        return true;
    }

    private boolean check(TokenType type) {
        return peek().type() == type;
    }

    private Token peek() {
        return tokens.get(at);
    }

    private Token advance() {
        Token token = tokens.get(at);
        if (token.type() != TokenType.EOF) at++;
        return token;
    }

    private DiagnosticException error(Token token, String message) {
        return new DiagnosticException(file, token.pos(), Diagnostic.Kind.SYNTAX, message);
    }

}
