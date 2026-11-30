// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.lang.ast;

import io.github.wjiangzhi.zakobakadsl.diag.Pos;

import java.util.List;

/**
 * 脚本抽象语法树。
 *
 * <p>包含调度、条件、变量、动作和表达式；{@code main} 在解析时展开。
 * 生命周期外的条件以内部生命周期节点表示。
 */
public final class Nodes {
    private Nodes() {}

    /** 所有节点共有的位置信息。 */
    public interface Node {
        Pos pos();
    }

    /** 一个脚本文件。 */
    public record Program(List<Statement> statements) {
        public Program {
            statements = List.copyOf(statements);
        }
    }

    public sealed interface Statement extends Node {}

    public record Variable(Pos pos, String name, String mode, Expr value) implements Statement {}

    /** {@code cron { "..." } -> action} */
    public record CronBlock(Pos pos, List<CronEntry> entries, Action action) implements Statement {
        public CronBlock {
            entries = List.copyOf(entries);
        }
    }

    public record CronEntry(Pos pos, Expr expression) {
        public CronEntry(Pos pos, String expression) {
            this(pos, new StringLit(pos, expression));
        }
    }

    /** {@code interval(4h) -> action} */
    public record IntervalBlock(Pos pos, Expr period, Action action) implements Statement {
        public IntervalBlock(Pos pos, long periodMillis, Action action) {
            this(pos, new DurationLit(pos, periodMillis), action);
        }
    }

    /** {@code event(a, b) [if (guard)] -> action} 与 {@code event { a, b } [if (guard)] -> action} */
    public record EventBlock(Pos pos, List<EventEntry> events, Expr guard, Action action) implements Statement {
        public EventBlock(Pos pos, List<EventEntry> events, Action action) {
            this(pos, events, null, action);
        }
        public EventBlock {
            events = List.copyOf(events);
        }
    }

    public record EventEntry(Pos pos, String name) {}

    /** {@code lifecycle(day) { ... }} */
    public record LifecycleBlock(Pos pos, String kind, Expr period, List<ConditionNode> conditions,
                                 List<Statement> schedules) implements Statement {
        public LifecycleBlock(Pos pos, String kind, List<ConditionNode> conditions) {
            this(pos, kind, null, conditions, List.of());
        }
        public LifecycleBlock(Pos pos, String kind, List<ConditionNode> conditions, List<Statement> schedules) {
            this(pos, kind, null, conditions, schedules);
        }
        public LifecycleBlock {
            conditions = List.copyOf(conditions);
            schedules = List.copyOf(schedules);
        }
    }

    public sealed interface ConditionNode extends Node {}

    /** {@code if (guard) { actions }} */
    public record IfCondition(Pos pos, Expr guard, Action action, boolean once, Pos chain) implements ConditionNode {
        public IfCondition(Pos pos, Expr guard, Action action, boolean once) {
            this(pos, guard, action, once, null);
        }
    }

    /** {@code cond { guard } -> action} */
    public record CondCondition(Pos pos, Expr guard, Action action) implements ConditionNode {}

    /** 动作组；单动作与多动作统一表示。 */
    public record Action(Pos pos, List<Call> calls) {
        public Action {
            calls = List.copyOf(calls);
        }
    }

    /** {@code namespace.method(delay, args...)} */
    public record Call(Pos pos, String namespace, String method, List<Expr> args) {
        public Call {
            args = List.copyOf(args);
        }

        public String qualifiedName() {
            return namespace + "." + method;
        }
    }

    public sealed interface Expr extends Node {}

    public record BoolLit(Pos pos, boolean value) implements Expr {}

    public record IntLit(Pos pos, long value) implements Expr {}

    public record DecimalLit(Pos pos, double value) implements Expr {}

    public record StringLit(Pos pos, String value) implements Expr {}

    public record DurationLit(Pos pos, long millis) implements Expr {}

    /** 标识符引用：内置变量、生命周期常量或全局函数名。 */
    public record Name(Pos pos, String name) implements Expr {}

    /** 只读属性访问：{@code time.hour}、{@code date.year}。 */
    public record Property(Pos pos, Expr target, String name) implements Expr {}

    /** 全局函数调用：{@code Date(2027, 1, 1)}。 */
    public record FunctionCall(Pos pos, String name, List<Expr> args) implements Expr {
        public FunctionCall {
            args = List.copyOf(args);
        }
    }

    /** 方法调用：{@code time.is(20, 0, 0)}。 */
    public record CallExpr(Pos pos, Expr target, String method, List<Expr> args) implements Expr {
        public CallExpr {
            args = List.copyOf(args);
        }
    }

    public record Unary(Pos pos, String op, Expr operand) implements Expr {}

    public record Binary(Pos pos, String op, Expr left, Expr right) implements Expr {}
}
