// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.lang.check;

import io.github.wjiangzhi.zakobakadsl.cron.CronExpression;
import io.github.wjiangzhi.zakobakadsl.cron.CronParser;
import io.github.wjiangzhi.zakobakadsl.diag.Diagnostic;
import io.github.wjiangzhi.zakobakadsl.diag.DiagnosticException;
import io.github.wjiangzhi.zakobakadsl.diag.Pos;
import io.github.wjiangzhi.zakobakadsl.lang.DateTimeLiterals;
import io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes;
import io.github.wjiangzhi.zakobakadsl.lang.eval.EvalContext;
import io.github.wjiangzhi.zakobakadsl.lang.eval.Evaluator;
import io.github.wjiangzhi.zakobakadsl.lang.eval.Value;
import io.github.wjiangzhi.zakobakadsl.model.ActionCall;
import io.github.wjiangzhi.zakobakadsl.model.ActionKind;
import io.github.wjiangzhi.zakobakadsl.model.CompiledScript;
import io.github.wjiangzhi.zakobakadsl.model.ConditionSpec;
import io.github.wjiangzhi.zakobakadsl.model.CronSpec;
import io.github.wjiangzhi.zakobakadsl.model.EventSpec;
import io.github.wjiangzhi.zakobakadsl.model.IntervalSpec;
import io.github.wjiangzhi.zakobakadsl.model.LifecycleKind;
import io.github.wjiangzhi.zakobakadsl.model.LifecycleSpec;
import io.github.wjiangzhi.zakobakadsl.model.ServerEventType;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 语义检查器：把语法树编译成可注册的模型。
 *
 * <p>检查在加载阶段完成，覆盖：
 * <ul>
 *   <li>动作方法是否已注册、参数数量与类型；</li>
 *   <li>第一个参数是否为合法的 Duration 字面量；</li>
 *   <li>Cron 表达式是否合法（任一非法则整块丢弃）；</li>
 *   <li>生命周期常量与事件名是否已知；</li>
 *   <li>变量具体类型推断、重赋值类型一致性、表达式类型与运算符可用性。</li>
 * </ul>
 *
 * <p>错误以 {@link Diagnostic} 收集而不是直接中断：同一个文件中合法的块仍然会被注册，
 * 单个脚本的问题不会影响其它脚本。
 */
public final class Checker {
    private static final int MAX_MESSAGE_LENGTH = 512;
    private static final Set<String> RESERVED_NAMES = Set.of(
        "date", "time", "idle", "now", "empty", "onlines", "true", "false");

    private static final Set<String> RUNTIME_GLOBALS = Set.of("date", "time", "idle", "empty", "onlines");

    private record DiagKey(Pos pos, String message) {}

    private final String scriptId;
    private final Path file;
    private final Map<String, Nodes.Variable> variables = new LinkedHashMap<>();
    private final Map<String, Type> variableTypes = new LinkedHashMap<>();
    private final Map<String, Value> constValues = new LinkedHashMap<>();
    private final Evaluator constEvaluator = new Evaluator();
    private final Set<DiagKey> seenDiagnostics = new HashSet<>();

    public Checker(String scriptId, Path file) {
        this.scriptId = scriptId;
        this.file = file;
    }

    /** 编译结果：通过校验的块，以及被丢弃块对应的诊断。 */
    public record Result(CompiledScript script, List<Diagnostic> diagnostics) {
        public Result {
            diagnostics = List.copyOf(diagnostics);
        }
    }

    public Result check(Nodes.Program program) {
        List<CronSpec> crons = new ArrayList<>();
        List<IntervalSpec> intervals = new ArrayList<>();
        List<LifecycleSpec> lifecycles = new ArrayList<>();
        List<EventSpec> events = new ArrayList<>();
        List<Diagnostic> diagnostics = new ArrayList<>();

        for (Nodes.Statement statement : program.statements()) {
            if (!(statement instanceof Nodes.Variable variable)) continue;
            try {
                if (RESERVED_NAMES.contains(variable.name()) || variables.containsKey(variable.name())) {
                    throw new DiagnosticException(scriptId, variable.pos(), Diagnostic.Kind.TYPE,
                        "Duplicate or reserved variable: " + variable.name());
                }
                Type type = typeOf(variable.value());
                if (type == Type.LIFECYCLE) {
                    throw new DiagnosticException(scriptId, variable.pos(), Diagnostic.Kind.TYPE,
                        "Unsupported variable value type: " + type.label());
                }
                variables.put(variable.name(), variable);
                variableTypes.put(variable.name(), type);
                if (variable.mode().equals("const")) {
                    Value folded = tryFoldConst(variable.value());
                    if (folded != null) constValues.put(variable.name(), folded);
                }
            } catch (DiagnosticException rejected) {
                recordDiagnostic(diagnostics, rejected.diagnostic());
            }
        }
        int index = 0;
        for (Nodes.Statement statement : program.statements()) {
            if (statement instanceof Nodes.Variable) continue;
            int blockIndex = index++;
            try {
                if (statement instanceof Nodes.CronBlock cron) {
                    crons.add(checkCron(blockIndex, cron));
                } else if (statement instanceof Nodes.IntervalBlock interval) {
                    intervals.add(checkInterval(blockIndex, interval));
                } else if (statement instanceof Nodes.EventBlock event) {
                    events.add(checkEvent(blockIndex, event));
                } else if (statement instanceof Nodes.LifecycleBlock lifecycle) {
                    lifecycles.add(checkLifecycle(blockIndex, lifecycle, diagnostics));
                    for (Nodes.Statement nested : lifecycle.schedules()) {
                        int nestedIndex = index++;
                        try {
                            if (nested instanceof Nodes.CronBlock cron) crons.add(checkCron(nestedIndex, cron));
                            else if (nested instanceof Nodes.EventBlock event) events.add(checkEvent(nestedIndex, event));
                            else if (nested instanceof Nodes.IntervalBlock interval) {
                                intervals.add(checkInterval(nestedIndex, interval));
                            }
                        } catch (DiagnosticException rejected) {
                            recordDiagnostic(diagnostics, rejected.diagnostic());
                        }
                    }
                }
            } catch (DiagnosticException rejected) {
                recordDiagnostic(diagnostics, rejected.diagnostic());
            }
        }
        return new Result(new CompiledScript(scriptId, file, crons, intervals, lifecycles, events,
            List.copyOf(variables.values())), diagnostics);
    }

    private void recordDiagnostic(List<Diagnostic> diagnostics, Diagnostic diagnostic) {
        if (seenDiagnostics.add(new DiagKey(diagnostic.pos(), diagnostic.message()))) {
            diagnostics.add(diagnostic);
        }
    }

    // ------------------------------------------------------------------ 调度块

    private CronSpec checkCron(int index, Nodes.CronBlock block) {
        List<CronExpression> parsed = new ArrayList<>(block.entries().size());
        for (Nodes.CronEntry entry : block.entries()) {
            String text = foldConstString(entry.expression(), "cron expression");
            try {
                parsed.add(CronParser.parse(text));
            } catch (IllegalArgumentException invalid) {
                throw new DiagnosticException(scriptId, entry.pos(), Diagnostic.Kind.CRON,
                    "Invalid cron expression \"" + text + "\": " + invalid.getMessage());
            }
        }
        return new CronSpec(index, parsed, checkAction(block.action(), "cron"), block.pos());
    }

    private IntervalSpec checkInterval(int index, Nodes.IntervalBlock block) {
        long periodMillis = foldConstDuration(block.period(), "interval", true);
        return new IntervalSpec(index, periodMillis, checkAction(block.action(), "interval"), block.pos());
    }

    private EventSpec checkEvent(int index, Nodes.EventBlock block) {
        Set<ServerEventType> events = EnumSet.noneOf(ServerEventType.class);
        for (Nodes.EventEntry entry : block.events()) {
            ServerEventType type = ServerEventType.parse(entry.name());
            if (type == null) {
                throw new DiagnosticException(scriptId, entry.pos(), Diagnostic.Kind.EVENT,
                    "Unknown event: " + entry.name() + " (known events: " + ServerEventType.knownNames() + ")");
            }
            events.add(type);
        }
        Nodes.Expr guard = block.guard();
        boolean usesServerState = false;
        if (guard != null) {
            checkBooleanGuard(guard);
            usesServerState = mentionsName(guard, "empty")
                || mentionsName(guard, "onlines")
                || mentionsName(guard, "idle");
        }
        return new EventSpec(index, events, guard, usesServerState, checkAction(block.action(), "event"), block.pos());
    }

    private LifecycleSpec checkLifecycle(int index, Nodes.LifecycleBlock block, List<Diagnostic> diagnostics) {
        LifecycleKind kind = block.kind().isEmpty() ? null : LifecycleKind.parse(block.kind());
        long periodMillis = block.kind().equals("__server_run") ? -1L
            : block.kind().startsWith("duration:") ? Long.parseLong(block.kind().substring(9)) : 0L;
        if (kind == null && periodMillis == 0) {
            if (block.period() != null) {
                periodMillis = foldConstDuration(block.period(), "lifecycle", true);
            } else if (constValues.containsKey(block.kind())) {
                Value folded = constValues.get(block.kind());
                if (!(folded instanceof Value.DurationValue duration)) {
                    throw new DiagnosticException(scriptId, block.pos(), Diagnostic.Kind.LIFECYCLE,
                        "lifecycle(" + block.kind() + ") expects a Duration constant but found "
                            + folded.type().label());
                }
                if (duration.millis() <= 0) {
                    throw new DiagnosticException(scriptId, block.pos(), Diagnostic.Kind.LIFECYCLE,
                        "Lifecycle duration must be greater than zero");
                }
                periodMillis = duration.millis();
            } else {
                throw new DiagnosticException(scriptId, block.pos(), Diagnostic.Kind.LIFECYCLE,
                    "Unknown lifecycle constant: " + block.kind() + " (expected sec, min, hour, day, week_uniso, "
                        + "week, month, year, century or a positive Duration constant)");
            }
        }
        List<ConditionSpec> conditions = new ArrayList<>(block.conditions().size());
        Set<Pos> brokenChains = new HashSet<>();
        int conditionIndex = 0;
        for (Nodes.ConditionNode node : block.conditions()) {
            int position = conditionIndex++;
            Nodes.Expr guard;
            Nodes.Action action;
            Pos pos;
            Pos chain = null;
            if (node instanceof Nodes.IfCondition branch) {
                guard = branch.guard();
                action = branch.action();
                pos = branch.pos();
                chain = branch.chain();
            } else if (node instanceof Nodes.CondCondition branch) {
                guard = branch.guard();
                action = branch.action();
                pos = branch.pos();
            } else {
                continue;
            }
            if (chain != null && brokenChains.contains(chain)) {
                checkBrokenChainFollowUp(guard, action, diagnostics);
                continue;
            }
            try {
                checkBooleanGuard(guard);
            } catch (DiagnosticException rejected) {
                if (chain != null) brokenChains.add(chain);
                recordDiagnostic(diagnostics, rejected.diagnostic());
                try {
                    checkAction(action, "condition");
                } catch (DiagnosticException actionRejected) {
                    recordDiagnostic(diagnostics, actionRejected.diagnostic());
                }
                continue;
            }
            try {
                ActionCall.ActionSpec checkedAction = checkAction(action, "condition");
                conditions.add(new ConditionSpec(position, guard, mentionsName(guard, "empty")
                    || mentionsName(guard, "onlines") || mentionsName(guard, "idle"), mentionsTimeIs(guard),
                    checkedAction, pos, !(node instanceof Nodes.IfCondition branch) || branch.once(),
                    chain));
            } catch (DiagnosticException rejected) {
                recordDiagnostic(diagnostics, rejected.diagnostic());
            }
        }
        return new LifecycleSpec(index, kind, conditions, block.pos(), periodMillis);
    }

    /** 前序分支条件已损坏时，仅检查当前 elif 自身的条件与动作，避免对合成的 !previous 重复报错。 */
    private void checkBrokenChainFollowUp(Nodes.Expr guard, Nodes.Action action, List<Diagnostic> diagnostics) {
        if (guard instanceof Nodes.Binary binary && binary.op().equals("&&")
            && binary.left() instanceof Nodes.Unary unary && unary.op().equals("!")) {
            try {
                checkBooleanGuard(binary.right());
            } catch (DiagnosticException rejected) {
                recordDiagnostic(diagnostics, rejected.diagnostic());
            }
        }
        try {
            checkAction(action, "condition");
        } catch (DiagnosticException rejected) {
            recordDiagnostic(diagnostics, rejected.diagnostic());
        }
    }

    private void checkBooleanGuard(Nodes.Expr guard) {
        Type type = typeOf(guard);
        if (type != Type.BOOLEAN) {
            throw new DiagnosticException(scriptId, guard.pos(), Diagnostic.Kind.TYPE,
                "The condition must be a Boolean expression but found " + type.label());
        }
    }

    // ------------------------------------------------------------------ 动作

    private ActionCall.ActionSpec checkAction(Nodes.Action action, String owner) {
        List<ActionCall> calls = new ArrayList<>(action.calls().size());
        for (Nodes.Call call : action.calls()) {
            if (call.namespace().equals("__variable")) {
                Nodes.Variable variable = variables.get(call.method());
                if (variable == null) {
                    throw new DiagnosticException(scriptId, call.pos(), Diagnostic.Kind.TYPE,
                        "Unknown variable: " + call.method());
                }
                if (variable.mode().equals("const")) {
                    throw new DiagnosticException(scriptId, call.pos(), Diagnostic.Kind.TYPE,
                        "Cannot assign to const val: " + call.method());
                }
                Type type = typeOf(call.args().get(0));
                if (type == Type.LIFECYCLE) {
                    throw new DiagnosticException(scriptId, call.pos(), Diagnostic.Kind.TYPE,
                        "Unsupported variable value type: " + type.label());
                }
                Type expected = variableTypes.get(call.method());
                if (type != expected) {
                    throw new DiagnosticException(scriptId, call.pos(), Diagnostic.Kind.TYPE,
                        "Cannot assign " + type.label() + " to variable '" + call.method()
                            + "' of type " + expected.label());
                }
                calls.add(new ActionCall(ActionKind.ASSIGN, 0, null, call.pos(), call.method(), call.args().get(0)));
                continue;
            }
            ActionKind kind = ActionKind.parse(call.namespace(), call.method());
            if (kind == null) {
                throw new DiagnosticException(scriptId, call.pos(), Diagnostic.Kind.METHOD,
                    "Unknown method: " + call.qualifiedName() + " (registered methods: "
                        + ActionKind.knownNames() + ")");
            }
            int required = kind.requiresMessage() ? 1 : 0;
            int count = call.args().size();
            if (count != required && count != required + 1) {
                throw new DiagnosticException(scriptId, call.pos(), Diagnostic.Kind.METHOD,
                    call.qualifiedName() + " expects " + required + " argument(s), optionally preceded by a delay");
            }
            boolean hasDelay = count == required + 1;
            long delay = hasDelay ? delayOf(call.args().get(0), call.qualifiedName()) : 0L;
            Nodes.Expr messageExpression = kind.requiresMessage() ? call.args().get(hasDelay ? 1 : 0) : null;
            String message = null;
            if (messageExpression != null) {
                Type messageType = typeOf(messageExpression);
                if (messageType != Type.STRING) {
                    throw new DiagnosticException(scriptId, messageExpression.pos(), Diagnostic.Kind.TYPE,
                        "The message argument of " + call.qualifiedName() + " must be a string literal or expression");
                }
                if (messageExpression instanceof Nodes.StringLit) {
                    message = messageOf(messageExpression, call.qualifiedName());
                } else if (tryFoldConst(messageExpression) instanceof Value.StringValue folded) {
                    if (folded.value().length() > MAX_MESSAGE_LENGTH) {
                        throw new DiagnosticException(scriptId, messageExpression.pos(), Diagnostic.Kind.TYPE,
                            "The message is longer than " + MAX_MESSAGE_LENGTH + " characters");
                    }
                    message = folded.value();
                }
            }
            calls.add(new ActionCall(kind, delay, message, call.pos(), null, message == null ? messageExpression : null));
        }
        return new ActionCall.ActionSpec(calls, action.pos());
    }

    /** 第一个参数必须是 Duration 字面量或编译期可折叠的 {@code const val} Duration：{@code now}、{@code 0s}、{@code 30s}、{@code 1h} 等。 */
    private long delayOf(Nodes.Expr argument, String method) {
        if (argument instanceof Nodes.DurationLit literal) return literal.millis();
        if (argument instanceof Nodes.Name name && name.name().equals("now")) return 0L;
        Type type = typeOf(argument);
        if (type == Type.DURATION) {
            Value folded = tryFoldConst(argument);
            if (folded instanceof Value.DurationValue duration) {
                if (duration.millis() < 0L) {
                    throw new DiagnosticException(scriptId, argument.pos(), Diagnostic.Kind.TYPE,
                        "The delay of " + method + " cannot be negative");
                }
                return duration.millis();
            }
        }
        throw new DiagnosticException(scriptId, argument.pos(), Diagnostic.Kind.TYPE,
            "The first argument of " + method
                + " must be a duration literal or const val Duration (now, 0s, 1s, 1m, 1h or 1d)");
    }

    private String foldConstString(Nodes.Expr expr, String owner) {
        Type type = typeOf(expr);
        if (type != Type.STRING) {
            throw new DiagnosticException(scriptId, expr.pos(), Diagnostic.Kind.TYPE,
                owner + " expects a String literal or const val String but found " + type.label());
        }
        Value folded = tryFoldConst(expr);
        if (folded instanceof Value.StringValue text) return text.value();
        throw new DiagnosticException(scriptId, expr.pos(), Diagnostic.Kind.TYPE,
            owner + " must be a compile-time String constant");
    }

    private long foldConstDuration(Nodes.Expr expr, String owner, boolean mustBePositive) {
        if (expr instanceof Nodes.DurationLit literal) {
            if (mustBePositive && literal.millis() <= 0L) {
                throw new DiagnosticException(scriptId, expr.pos(), Diagnostic.Kind.TYPE,
                    owner + " duration must be greater than zero");
            }
            return literal.millis();
        }
        Type type = typeOf(expr);
        if (type != Type.DURATION) {
            throw new DiagnosticException(scriptId, expr.pos(), Diagnostic.Kind.TYPE,
                owner + " expects a Duration literal or const val Duration but found " + type.label());
        }
        Value folded = tryFoldConst(expr);
        if (!(folded instanceof Value.DurationValue duration)) {
            throw new DiagnosticException(scriptId, expr.pos(), Diagnostic.Kind.TYPE,
                owner + " expects a compile-time Duration constant");
        }
        if (mustBePositive && duration.millis() <= 0L) {
            throw new DiagnosticException(scriptId, expr.pos(), Diagnostic.Kind.TYPE,
                owner + " duration must be greater than zero");
        }
        return duration.millis();
    }

    private Value tryFoldConst(Nodes.Expr expr) {
        if (!isPureConst(expr)) return null;
        try {
            EvalContext context = EvalContext.of(Instant.EPOCH, ZoneOffset.UTC, null, false, null, constValues);
            return constEvaluator.eval(expr, context);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private boolean isPureConst(Nodes.Expr expr) {
        if (expr instanceof Nodes.BoolLit || expr instanceof Nodes.IntLit || expr instanceof Nodes.DecimalLit
            || expr instanceof Nodes.StringLit || expr instanceof Nodes.DurationLit) {
            return true;
        }
        if (expr instanceof Nodes.Name name) {
            if (name.name().equals("now")) return true;
            if (RUNTIME_GLOBALS.contains(name.name())) return false;
            return constValues.containsKey(name.name());
        }
        if (expr instanceof Nodes.Property property) return isPureConst(property.target());
        if (expr instanceof Nodes.Unary unary) return isPureConst(unary.operand());
        if (expr instanceof Nodes.Binary binary) return isPureConst(binary.left()) && isPureConst(binary.right());
        if (expr instanceof Nodes.FunctionCall call) {
            for (Nodes.Expr arg : call.args()) {
                if (!isPureConst(arg)) return false;
            }
            return true;
        }
        if (expr instanceof Nodes.CallExpr call) {
            if (!isPureConst(call.target())) return false;
            for (Nodes.Expr arg : call.args()) {
                if (!isPureConst(arg)) return false;
            }
            return true;
        }
        return false;
    }

    private String messageOf(Nodes.Expr argument, String method) {
        if (!(argument instanceof Nodes.StringLit literal)) {
            throw new DiagnosticException(scriptId, argument.pos(), Diagnostic.Kind.TYPE,
                "The message argument of " + method + " must be a string literal");
        }
        if (literal.value().length() > MAX_MESSAGE_LENGTH) {
            throw new DiagnosticException(scriptId, argument.pos(), Diagnostic.Kind.TYPE,
                "The message is longer than " + MAX_MESSAGE_LENGTH + " characters");
        }
        return literal.value();
    }

    // ------------------------------------------------------------------ 表达式类型

    private Type typeOf(Nodes.Expr expression) {
        if (expression instanceof Nodes.BoolLit) return Type.BOOLEAN;
        if (expression instanceof Nodes.IntLit) return Type.INTEGER;
        if (expression instanceof Nodes.DecimalLit) return Type.DECIMAL;
        if (expression instanceof Nodes.StringLit) return Type.STRING;
        if (expression instanceof Nodes.DurationLit) return Type.DURATION;
        if (expression instanceof Nodes.Name name) return typeOfName(name);
        if (expression instanceof Nodes.Property property) return typeOfProperty(property);
        if (expression instanceof Nodes.FunctionCall call) return typeOfFunction(call);
        if (expression instanceof Nodes.CallExpr call) return typeOfMethod(call);
        if (expression instanceof Nodes.Unary unary) {
            Type operand = typeOf(unary.operand());
            if (unary.op().equals("-")) {
                if (operand == Type.INTEGER || operand == Type.DECIMAL) return operand;
                throw new DiagnosticException(scriptId, unary.pos(), Diagnostic.Kind.TYPE,
                    "Unary minus expects a number");
            }
            if (operand != Type.BOOLEAN) {
                throw new DiagnosticException(scriptId, unary.pos(), Diagnostic.Kind.TYPE,
                    "Operator '!' expects Boolean but found " + operand.label());
            }
            return Type.BOOLEAN;
        }
        if (expression instanceof Nodes.Binary binary) return typeOfBinary(binary);
        throw new DiagnosticException(scriptId, expression.pos(), Diagnostic.Kind.TYPE,
            "Unsupported expression");
    }

    private Type typeOfName(Nodes.Name name) {
        return switch (name.name()) {
            case "empty" -> Type.BOOLEAN;
            case "onlines" -> Type.INTEGER;
            case "date" -> Type.DATE;
            case "time" -> Type.TIME;
            case "now", "idle" -> Type.DURATION;
            default -> {
                Type variableType = variableTypes.get(name.name());
                if (variableType != null) yield variableType;
                if (LifecycleKind.parse(name.name()) != null) {
                    throw new DiagnosticException(scriptId, name.pos(), Diagnostic.Kind.TYPE,
                        "Lifecycle constants are only allowed in lifecycle(...), not in expressions");
                }
                throw new DiagnosticException(scriptId, name.pos(), Diagnostic.Kind.TYPE,
                    "Unknown identifier: " + name.name());
            }
        };
    }

    private Type typeOfProperty(Nodes.Property property) {
        Type target = typeOf(property.target());
        if (target == Type.DURATION
            && Set.of("second", "minute", "hour", "day", "week", "month", "year").contains(property.name())) {
            return Type.DECIMAL;
        }
        if (target == Type.DECIMAL && property.name().equals("roundOff")) return Type.INTEGER;
        String receiver = property.target() instanceof Nodes.Name name
            ? name.name()
            : target.label().toLowerCase(Locale.ROOT);
        if (target == Type.TIME) {
            return switch (property.name()) {
                case "hour", "minute", "second" -> Type.INTEGER;
                default -> throw new DiagnosticException(scriptId, property.pos(), Diagnostic.Kind.TYPE,
                    "Unknown property: " + receiver + "." + property.name() + " (expected hour, minute or second)");
            };
        }
        if (target == Type.DATE) {
            return switch (property.name()) {
                case "year", "month", "day", "weekday", "century" -> Type.INTEGER;
                default -> throw new DiagnosticException(scriptId, property.pos(), Diagnostic.Kind.TYPE,
                    "Unknown property: " + receiver + "." + property.name()
                        + " (expected year, month, day, weekday or century)");
            };
        }
        throw new DiagnosticException(scriptId, property.pos(), Diagnostic.Kind.TYPE,
            "Properties are not available on " + target.label());
    }

    private Type typeOfFunction(Nodes.FunctionCall call) {
        boolean date = call.name().equals("Date");
        boolean time = call.name().equals("Time");
        if (!date && !time) {
            throw new DiagnosticException(scriptId, call.pos(), Diagnostic.Kind.TYPE,
                "Unknown function: " + call.name());
        }
        if (call.args().size() == 1 && typeOf(call.args().get(0)) == Type.STRING) {
            if (call.args().get(0) instanceof Nodes.StringLit literal) {
                if (date) validateDateLiteral(literal);
                else validateTimeLiteral(literal);
            }
            return date ? Type.DATE : Type.TIME;
        }
        if (call.args().size() != 3) {
            throw new DiagnosticException(scriptId, call.pos(), Diagnostic.Kind.TYPE,
                call.name() + " expects a string or three integers");
        }
        for (Nodes.Expr argument : call.args()) requireInteger(argument, call.name());
        if (date) validateDate(call.args(), call.pos());
        else validateTime(call.args(), call.pos());
        return date ? Type.DATE : Type.TIME;
    }

    private Type typeOfMethod(Nodes.CallExpr call) {
        Type target = typeOf(call.target());
        if (target == Type.TIME && call.method().equals("is")) {
            checkTimeArguments(call);
            return Type.BOOLEAN;
        }
        if (target == Type.DATE && call.method().equals("is")) {
            checkDateArguments(call);
            return Type.BOOLEAN;
        }
        String receiver = call.target() instanceof Nodes.Name name
            ? name.name()
            : target.label().toLowerCase(Locale.ROOT);
        throw new DiagnosticException(scriptId, call.pos(), Diagnostic.Kind.TYPE,
            "Unknown method: " + receiver + "." + call.method());
    }

    private void checkTimeArguments(Nodes.CallExpr call) {
        List<Nodes.Expr> args = call.args();
        if (args.size() == 1) {
            Type argType = typeOf(args.get(0));
            if (argType == Type.STRING) {
                if (args.get(0) instanceof Nodes.StringLit literal) validateTimeLiteral(literal);
                return;
            }
            if (argType == Type.TIME) return;
        }
        if (args.size() == 3) {
            for (Nodes.Expr argument : args) requireInteger(argument, "time.is");
            validateTime(args, call.pos());
            return;
        }
        throw new DiagnosticException(scriptId, call.pos(), Diagnostic.Kind.TYPE,
            "time.is(...) expects three integers (hour, minute, second), one \"HH:mm:ss\" string, or one Time value");
    }

    private void checkDateArguments(Nodes.CallExpr call) {
        List<Nodes.Expr> args = call.args();
        if (args.size() == 1) {
            Type argType = typeOf(args.get(0));
            if (argType == Type.DATE) return;
            if (argType == Type.STRING) {
                if (args.get(0) instanceof Nodes.StringLit literal) validateDateLiteral(literal);
                return;
            }
        }
        if (args.size() == 3) {
            for (Nodes.Expr argument : args) requireInteger(argument, "date.is");
            validateDate(args, call.pos());
            return;
        }
        throw new DiagnosticException(scriptId, call.pos(), Diagnostic.Kind.TYPE,
            "date.is(...) expects three integers (year, month, day), one Date value, or one date string");
    }

    private void validateDateLiteral(Nodes.StringLit literal) {
        try {
            DateTimeLiterals.parseDate(literal.value());
        } catch (IllegalArgumentException invalid) {
            throw new DiagnosticException(scriptId, literal.pos(), Diagnostic.Kind.DATE,
                "Invalid date literal: \"" + literal.value() + "\" (expected YYYY/MM/DD or YYYY-MM-DD)");
        }
    }

    private void validateTimeLiteral(Nodes.StringLit literal) {
        try {
            DateTimeLiterals.parseTime(literal.value());
        } catch (IllegalArgumentException invalid) {
            throw new DiagnosticException(scriptId, literal.pos(), Diagnostic.Kind.TYPE,
                "Invalid time literal: \"" + literal.value() + "\" (expected HH:mm:ss)");
        }
    }

    /** 只在三个参数都是整型常量字面量（含一元负号）时做加载期校验，运行期参数交给求值器。 */
    private void validateDate(List<Nodes.Expr> args, Pos pos) {
        Long y = constantInteger(args.get(0));
        Long m = constantInteger(args.get(1));
        Long d = constantInteger(args.get(2));
        if (y == null || m == null || d == null) return;
        try {
            DateTimeLiterals.ofDate(y.intValue(), m.intValue(), d.intValue());
        } catch (IllegalArgumentException invalid) {
            throw new DiagnosticException(scriptId, pos, Diagnostic.Kind.DATE, invalid.getMessage());
        }
    }

    /** 只在三个参数都是整型常量字面量（含一元负号）时做加载期校验，运行期参数交给求值器。 */
    private void validateTime(List<Nodes.Expr> args, Pos pos) {
        Long h = constantInteger(args.get(0));
        Long m = constantInteger(args.get(1));
        Long s = constantInteger(args.get(2));
        if (h == null || m == null || s == null) return;
        try {
            DateTimeLiterals.ofTime(h.intValue(), m.intValue(), s.intValue());
        } catch (IllegalArgumentException invalid) {
            throw new DiagnosticException(scriptId, pos, Diagnostic.Kind.TYPE, invalid.getMessage());
        }
    }

    private void requireInteger(Nodes.Expr argument, String owner) {
        Type type = typeOf(argument);
        if (type != Type.INTEGER) {
            throw new DiagnosticException(scriptId, argument.pos(), Diagnostic.Kind.TYPE,
                owner + " expects integer arguments but found " + type.label());
        }
        Long constant = constantInteger(argument);
        if (constant != null && (constant < Integer.MIN_VALUE || constant > Integer.MAX_VALUE)) {
            throw new DiagnosticException(scriptId, argument.pos(), Diagnostic.Kind.TYPE,
                owner + " argument is out of range: " + constant);
        }
    }

    private Long constantInteger(Nodes.Expr expression) {
        if (expression instanceof Nodes.IntLit literal) return literal.value();
        if (expression instanceof Nodes.Unary unary && unary.op().equals("-")) {
            Long inner = constantInteger(unary.operand());
            if (inner == null) return null;
            try {
                return Math.negateExact(inner);
            } catch (ArithmeticException overflow) {
                return null;
            }
        }
        Value folded = tryFoldConst(expression);
        return folded instanceof Value.IntegerValue integer ? integer.value() : null;
    }

    private Type typeOfBinary(Nodes.Binary binary) {
        String op = binary.op();
        Type left = typeOf(binary.left());
        Type right = typeOf(binary.right());
        switch (op) {
            case "+":
                if (left == Type.STRING || right == Type.STRING) {
                    if (left == Type.LIFECYCLE || right == Type.LIFECYCLE) {
                        throw new DiagnosticException(scriptId, binary.pos(), Diagnostic.Kind.TYPE,
                            "Cannot concatenate Lifecycle");
                    }
                    return Type.STRING;
                }
                if (isNumeric(left) && isNumeric(right)) {
                    return (left == Type.DECIMAL || right == Type.DECIMAL) ? Type.DECIMAL : Type.INTEGER;
                }
                if (left == Type.DURATION && right == Type.DURATION) return Type.DURATION;
                throw new DiagnosticException(scriptId, binary.pos(), Diagnostic.Kind.TYPE,
                    "Operator '+' expects numeric, Duration or String operands, but found "
                        + left.label() + " and " + right.label());
            case "-":
                if (isNumeric(left) && isNumeric(right)) {
                    return (left == Type.DECIMAL || right == Type.DECIMAL) ? Type.DECIMAL : Type.INTEGER;
                }
                if (left == Type.DURATION && right == Type.DURATION) return Type.DURATION;
                throw new DiagnosticException(scriptId, binary.pos(), Diagnostic.Kind.TYPE,
                    "Operator '-' expects numeric or Duration operands, but found "
                        + left.label() + " and " + right.label());
            case "*":
                if (isNumeric(left) && isNumeric(right)) {
                    return (left == Type.DECIMAL || right == Type.DECIMAL) ? Type.DECIMAL : Type.INTEGER;
                }
                if ((left == Type.DURATION && isNumeric(right)) || (isNumeric(left) && right == Type.DURATION)) {
                    return Type.DURATION;
                }
                throw new DiagnosticException(scriptId, binary.pos(), Diagnostic.Kind.TYPE,
                    "Operator '*' expects numeric operands or Duration * number, but found "
                        + left.label() + " and " + right.label());
            case "/":
                if (isNumeric(left) && isNumeric(right)) {
                    return (left == Type.DECIMAL || right == Type.DECIMAL) ? Type.DECIMAL : Type.INTEGER;
                }
                if (left == Type.DURATION && isNumeric(right)) return Type.DURATION;
                if (left == Type.DURATION && right == Type.DURATION) return Type.DECIMAL;
                throw new DiagnosticException(scriptId, binary.pos(), Diagnostic.Kind.TYPE,
                    "Operator '/' expects numeric operands or Duration / number or Duration / Duration, but found "
                        + left.label() + " and " + right.label());
            case "%":
                if (isNumeric(left) && isNumeric(right)) {
                    return (left == Type.DECIMAL || right == Type.DECIMAL) ? Type.DECIMAL : Type.INTEGER;
                }
                if (left == Type.DURATION && right == Type.DURATION) return Type.DURATION;
                throw new DiagnosticException(scriptId, binary.pos(), Diagnostic.Kind.TYPE,
                    "Operator '%' expects numeric or Duration operands, but found "
                        + left.label() + " and " + right.label());
            case "&&", "||":
                if (left != Type.BOOLEAN || right != Type.BOOLEAN) {
                    throw new DiagnosticException(scriptId, binary.pos(), Diagnostic.Kind.TYPE,
                        "Operator '" + op + "' expects Boolean operands but found "
                            + left.label() + " and " + right.label());
                }
                return Type.BOOLEAN;
            case "==", "!=":
                if (left == Type.TIME || right == Type.TIME) {
                    throw new DiagnosticException(scriptId, binary.pos(), Diagnostic.Kind.TYPE,
                        "Time does not support '" + op + "'; use time.is(hour, minute, second)");
                }
                if (left != right && !(isNumeric(left) && isNumeric(right))) {
                    throw new DiagnosticException(scriptId, binary.pos(), Diagnostic.Kind.TYPE,
                        "Operator '" + op + "' cannot compare " + left.label() + " and " + right.label());
                }
                if (left == Type.LIFECYCLE) {
                    throw new DiagnosticException(scriptId, binary.pos(), Diagnostic.Kind.TYPE,
                        "Operator '" + op + "' is not available for " + left.label());
                }
                return Type.BOOLEAN;
            case ">", "<", ">=", "<=":
                if (!(isNumeric(left) && isNumeric(right))
                    && !(left == right && (left == Type.DATE || left == Type.TIME || left == Type.DURATION))) {
                    throw new DiagnosticException(scriptId, binary.pos(), Diagnostic.Kind.TYPE,
                        "Operator '" + op + "' expects Integer, Decimal, Duration, Date or Time operands, but found "
                            + left.label() + " and " + right.label());
                }
                return Type.BOOLEAN;
            default:
                throw new DiagnosticException(scriptId, binary.pos(), Diagnostic.Kind.TYPE,
                    "Unknown operator: " + op);
        }
    }

    private static boolean isNumeric(Type type) {
        return type == Type.INTEGER || type == Type.DECIMAL;
    }

    // ------------------------------------------------------------------ 遍历辅助

    private boolean mentionsName(Nodes.Expr expression, String name) {
        if (expression instanceof Nodes.Name candidate) return candidate.name().equals(name);
        if (expression instanceof Nodes.Property property) return mentionsName(property.target(), name);
        if (expression instanceof Nodes.CallExpr call) {
            if (mentionsName(call.target(), name)) return true;
            for (Nodes.Expr argument : call.args()) {
                if (mentionsName(argument, name)) return true;
            }
            return false;
        }
        if (expression instanceof Nodes.FunctionCall call) {
            for (Nodes.Expr argument : call.args()) {
                if (mentionsName(argument, name)) return true;
            }
            return false;
        }
        if (expression instanceof Nodes.Unary unary) return mentionsName(unary.operand(), name);
        if (expression instanceof Nodes.Binary binary) {
            return mentionsName(binary.left(), name) || mentionsName(binary.right(), name);
        }
        return false;
    }

    /** 仅当 {@code time.is(...)} 出现在正极性位置时启用错过触发回补。 */
    private boolean mentionsTimeIs(Nodes.Expr expression) {
        return mentionsTimeIs(expression, true);
    }

    private boolean mentionsTimeIs(Nodes.Expr expression, boolean positive) {
        if (expression instanceof Nodes.CallExpr call) {
            return positive && call.method().equals("is")
                && call.target() instanceof Nodes.Name name && name.name().equals("time");
        }
        if (expression instanceof Nodes.Unary unary && unary.op().equals("!")) {
            return mentionsTimeIs(unary.operand(), !positive);
        }
        if (expression instanceof Nodes.Binary binary
            && (binary.op().equals("&&") || binary.op().equals("||"))) {
            return mentionsTimeIs(binary.left(), positive) || mentionsTimeIs(binary.right(), positive);
        }
        return false;
    }
}
