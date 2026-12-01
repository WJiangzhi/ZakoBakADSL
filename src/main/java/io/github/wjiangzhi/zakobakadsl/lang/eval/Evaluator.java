// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.lang.eval;

import io.github.wjiangzhi.zakobakadsl.lang.DateTimeLiterals;
import io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 表达式求值器。
 *
 * <p>语义要点：
 * <ul>
 *   <li>{@code Time.is(...)} 使用秒级匹配，忽略毫秒与纳秒；</li>
 *   <li>回补模式下仅正极性的 {@code time.is(...)} 变为“当前时间已到达或越过目标”，
 *       处于 {@code !} 取反下的 {@code time.is(...)} 始终按整秒精确匹配；</li>
 *   <li>服务器状态不可用时求值失败，由调度器跳过条件，绝不按“无人在线”处理。</li>
 * </ul>
 */
public final class Evaluator {
    private final Map<String, LocalTime> timeLiterals = new ConcurrentHashMap<>();

    /** 求值一个条件表达式，要求结果必须是 Boolean。 */
    public boolean test(Nodes.Expr guard, EvalContext context) {
        Value value = eval(guard, context, true);
        if (!(value instanceof Value.BooleanValue bool)) {
            throw new EvalException("Condition did not evaluate to a Boolean: " + value.type().label());
        }
        return bool.value();
    }

    public Value eval(Nodes.Expr expression, EvalContext context) {
        return eval(expression, context, true);
    }

    private Value eval(Nodes.Expr expression, EvalContext context, boolean positive) {
        if (expression instanceof Nodes.BoolLit literal) return new Value.BooleanValue(literal.value());
        if (expression instanceof Nodes.IntLit literal) return new Value.IntegerValue(literal.value());
        if (expression instanceof Nodes.DecimalLit literal) return new Value.DecimalValue(literal.value());
        if (expression instanceof Nodes.StringLit literal) return new Value.StringValue(literal.value());
        if (expression instanceof Nodes.DurationLit literal) return new Value.DurationValue(literal.millis());
        if (expression instanceof Nodes.Name name) return evalName(name, context);
        if (expression instanceof Nodes.Property property) return evalProperty(property, context);
        if (expression instanceof Nodes.FunctionCall call) return evalFunction(call, context);
        if (expression instanceof Nodes.CallExpr call) return evalMethod(call, context, positive);
        if (expression instanceof Nodes.Unary unary) {
            if (unary.op().equals("-")) {
                Value operand = eval(unary.operand(), context, false);
                if (operand instanceof Value.IntegerValue integer) {
                    try {
                        return new Value.IntegerValue(Math.negateExact(integer.value()));
                    } catch (ArithmeticException overflow) {
                        throw new EvalException("Integer overflow in unary minus");
                    }
                }
                if (operand instanceof Value.DecimalValue decimal) {
                    double negated = -decimal.value();
                    return new Value.DecimalValue(negated == 0.0d ? 0.0d : negated);
                }
                throw new EvalException("Unary minus expects a number");
            }
            return new Value.BooleanValue(!asBoolean(eval(unary.operand(), context, !positive), unary.op()));
        }
        if (expression instanceof Nodes.Binary binary) return evalBinary(binary, context, positive);
        if (expression instanceof Nodes.Ternary ternary) {
            boolean cond = asBoolean(eval(ternary.condition(), context, false), "?:");
            return eval(cond ? ternary.thenExpr() : ternary.elseExpr(), context, positive);
        }
        if (expression instanceof Nodes.InRange range) return evalInRange(range, context);
        if (expression instanceof Nodes.InSet set) return evalInSet(set, context);
        if (expression instanceof Nodes.BlockExpr block) return evalBlockExpr(block, context);
        throw new EvalException("Unsupported expression node");
    }

    private Value evalInRange(Nodes.InRange range, EvalContext context) {
        Value value = eval(range.value(), context, false);
        Value start = eval(range.start(), context, false);
        Value end = eval(range.end(), context, false);
        if (value instanceof Value.TimeValue v && start instanceof Value.TimeValue s && end instanceof Value.TimeValue e) {
            LocalTime vt = v.value().truncatedTo(ChronoUnit.SECONDS);
            LocalTime st = s.value().truncatedTo(ChronoUnit.SECONDS);
            LocalTime et = e.value().truncatedTo(ChronoUnit.SECONDS);
            boolean matched = !st.isAfter(et)
                ? (!vt.isBefore(st) && !vt.isAfter(et))
                : (!vt.isBefore(st) || !vt.isAfter(et));
            return new Value.BooleanValue(matched);
        }
        return new Value.BooleanValue(compare(value, start) >= 0 && compare(value, end) <= 0);
    }

    private Value evalInSet(Nodes.InSet set, EvalContext context) {
        Value value = eval(set.value(), context, false);
        for (Nodes.Expr element : set.elements()) {
            if (equalsValue(value, eval(element, context, false))) {
                return new Value.BooleanValue(true);
            }
        }
        return new Value.BooleanValue(false);
    }

    private Value evalBlockExpr(Nodes.BlockExpr block, EvalContext context) {
        Map<String, Value> localVars = new HashMap<>(context.variables());
        EvalContext localCtx = new EvalContext(context.date(), context.time(), context.state(),
            context.catchUp(), context.idleMillis(), localVars, context.catchUpTarget(),
            context.backupRunning(), context.sinceLastBackupMillis(), context.uptimeMillis(),
            context.lastBackupResult(), context.backupFailStreak());
        Value returned = executeCondStmts(block.statements(), localCtx, localVars);
        if (returned == null) throw new EvalException("cond block did not return a Boolean");
        return returned;
    }

    private Value executeCondStmts(List<Nodes.CondStmt> statements, EvalContext context, Map<String, Value> localVars) {
        for (Nodes.CondStmt stmt : statements) {
            if (stmt instanceof Nodes.CondVar varDecl) {
                localVars.put(varDecl.name(), eval(varDecl.value(), context, false));
            } else if (stmt instanceof Nodes.CondAssign assign) {
                localVars.put(assign.name(), eval(assign.value(), context, false));
            } else if (stmt instanceof Nodes.CondReturn ret) {
                return eval(ret.value(), context, false);
            } else if (stmt instanceof Nodes.CondIf condIf) {
                boolean matched = asBoolean(eval(condIf.guard(), context, false), "if");
                List<Nodes.CondStmt> branch = matched ? condIf.thenBranch() : condIf.elseBranch();
                Value returned = executeCondStmts(branch, context, localVars);
                if (returned != null) return returned;
            }
        }
        return null;
    }

    private Value evalName(Nodes.Name name, EvalContext context) {
        return switch (name.name()) {
            case "empty" -> new Value.BooleanValue(requireState(context).empty());
            case "onlines" -> new Value.IntegerValue(requireState(context).onlineCount());
            case "date" -> new Value.DateValue(context.date());
            case "time" -> new Value.TimeValue(context.time());
            case "now" -> new Value.DurationValue(0L);
            case "idle" -> {
                if (context.idleMillis() == null) throw new EvalException("Idle time is unavailable");
                yield new Value.DurationValue(context.idleMillis());
            }
            case "MON" -> new Value.IntegerValue(1L);
            case "TUE" -> new Value.IntegerValue(2L);
            case "WED" -> new Value.IntegerValue(3L);
            case "THU" -> new Value.IntegerValue(4L);
            case "FRI" -> new Value.IntegerValue(5L);
            case "SAT" -> new Value.IntegerValue(6L);
            case "SUN" -> new Value.IntegerValue(7L);
            default -> {
                Value variable = context.variables().get(name.name());
                if (variable == null) throw new EvalException("Unknown identifier at runtime: " + name.name());
                yield variable;
            }
        };
    }

    private Value evalProperty(Nodes.Property property, EvalContext context) {
        if (property.target() instanceof Nodes.Name namespace) {
            if (namespace.name().equals("backup")) {
                return switch (property.name()) {
                    case "running" -> new Value.BooleanValue(context.backupRunning());
                    case "sinceLast" -> new Value.DurationValue(context.sinceLastBackupMillis() != null
                        ? context.sinceLastBackupMillis() : context.uptimeMillis());
                    case "lastResult" -> new Value.StringValue(context.lastBackupResult());
                    case "failStreak" -> new Value.IntegerValue(context.backupFailStreak());
                    default -> throw new EvalException("Unknown property: backup." + property.name());
                };
            }
            if (namespace.name().equals("server")) {
                if (property.name().equals("uptime")) {
                    return new Value.DurationValue(context.uptimeMillis());
                }
                throw new EvalException("Unknown property: server." + property.name());
            }
        }
        Value target = eval(property.target(), context, false);
        if (target instanceof Value.DurationValue duration) {
            double divisor = switch (property.name()) {
                case "second" -> 1000d;
                case "minute" -> 60000d;
                case "hour" -> 3600000d;
                case "day" -> 86400000d;
                case "week" -> 604800000d;
                case "month" -> 2592000000d;
                case "year" -> 31536000000d;
                default -> throw new EvalException("Unknown duration property: " + property.name());
            };
            return new Value.DecimalValue(duration.millis() / divisor);
        }
        if (target instanceof Value.DecimalValue decimal && property.name().equals("roundOff")) {
            return new Value.IntegerValue(Math.round(decimal.value()));
        }
        if (target instanceof Value.TimeValue time) {
            return switch (property.name()) {
                case "hour" -> new Value.IntegerValue(time.value().getHour());
                case "minute" -> new Value.IntegerValue(time.value().getMinute());
                case "second" -> new Value.IntegerValue(time.value().getSecond());
                default -> throw new EvalException("Unknown property: time." + property.name());
            };
        }
        if (target instanceof Value.DateValue date) {
            return switch (property.name()) {
                case "year" -> new Value.IntegerValue(date.value().getYear());
                case "month" -> new Value.IntegerValue(date.value().getMonthValue());
                case "day" -> new Value.IntegerValue(date.value().getDayOfMonth());
                case "weekday" -> new Value.IntegerValue(date.value().getDayOfWeek().getValue());
                case "century" -> new Value.IntegerValue(Math.floorDiv(date.value().getYear() - 1, 100) + 1);
                case "isWeekend" -> new Value.BooleanValue(date.value().getDayOfWeek().getValue() >= 6);
                default -> throw new EvalException("Unknown property: date." + property.name());
            };
        }
        throw new EvalException("Properties are not available on " + target.type().label());
    }

    private Value evalFunction(Nodes.FunctionCall call, EvalContext context) {
        boolean date = call.name().equals("Date");
        if (!date && !call.name().equals("Time")) throw new EvalException("Unknown function: " + call.name());
        try {
            if (call.args().size() == 1) {
                Value value = eval(call.args().get(0), context, false);
                if (!(value instanceof Value.StringValue text)) {
                    throw new EvalException(call.name() + " expects a string");
                }
                return date
                    ? new Value.DateValue(DateTimeLiterals.parseDate(text.value()))
                    : new Value.TimeValue(DateTimeLiterals.parseTime(text.value()));
            }
            if (call.args().size() == 3) {
                int a = asInteger(eval(call.args().get(0), context, false), call.name());
                int b = asInteger(eval(call.args().get(1), context, false), call.name());
                int c = asInteger(eval(call.args().get(2), context, false), call.name());
                return date
                    ? new Value.DateValue(DateTimeLiterals.ofDate(a, b, c))
                    : new Value.TimeValue(DateTimeLiterals.ofTime(a, b, c));
            }
            throw new EvalException(call.name() + " expects a string or three integers");
        } catch (IllegalArgumentException invalid) {
            throw new EvalException("Invalid " + call.name() + " value: " + invalid.getMessage());
        }
    }

    private Value evalMethod(Nodes.CallExpr call, EvalContext context, boolean positive) {
        Value target = eval(call.target(), context, false);
        if (target instanceof Value.TimeValue time && call.method().equals("is")) {
            return new Value.BooleanValue(timeMatches(time.value(), call, context, positive));
        }
        if (target instanceof Value.DateValue date && call.method().equals("is")) {
            return new Value.BooleanValue(date.value().equals(dateArgument(call, context)));
        }
        throw new EvalException("Unknown method at runtime: " + call.method());
    }

    /**
     * 秒级匹配。仅正极性下的 {@code time.is(...)} 在回补模式中比较“已到达或越过”，其余情况要求整秒相等。
     */
    private boolean timeMatches(LocalTime now, Nodes.CallExpr call, EvalContext context, boolean positive) {
        int target = targetSecondOfDay(call, context);
        int current = now.toSecondOfDay();
        if (current == target) return true;
        return positive
            && context.catchUp()
            && call.target() instanceof Nodes.Name name
            && name.name().equals("time")
            && context.catchUpTarget().test(target);
    }

    private int targetSecondOfDay(Nodes.CallExpr call, EvalContext context) {
        if (call.args().size() == 1) {
            if (call.args().get(0) instanceof Nodes.StringLit literal) {
                LocalTime parsed = timeLiterals.computeIfAbsent(literal.value(), text -> {
                    try {
                        return DateTimeLiterals.parseTime(text);
                    } catch (IllegalArgumentException invalid) {
                        throw new EvalException("Invalid time literal: " + text);
                    }
                });
                return parsed.toSecondOfDay();
            }
            Value value = eval(call.args().get(0), context, false);
            if (value instanceof Value.StringValue text) {
                try {
                    return DateTimeLiterals.parseTime(text.value()).toSecondOfDay();
                } catch (IllegalArgumentException invalid) {
                    throw new EvalException("Invalid time literal: " + text.value());
                }
            }
            if (value instanceof Value.TimeValue time) {
                return time.value().toSecondOfDay();
            }
            throw new EvalException("time.is(...) expects a Time, an \"HH:mm:ss\" string, or three integers");
        }
        if (call.args().size() == 3) {
            int hour = asInteger(eval(call.args().get(0), context, false), "time.is");
            int minute = asInteger(eval(call.args().get(1), context, false), "time.is");
            int second = asInteger(eval(call.args().get(2), context, false), "time.is");
            try {
                return DateTimeLiterals.ofTime(hour, minute, second).toSecondOfDay();
            } catch (IllegalArgumentException invalid) {
                throw new EvalException(invalid.getMessage());
            }
        }
        throw new EvalException("time.is(...) expects a Time, an \"HH:mm:ss\" string, or three integers");
    }

    private LocalDate dateArgument(Nodes.CallExpr call, EvalContext context) {
        if (call.args().size() == 1) {
            Value value = eval(call.args().get(0), context, false);
            if (value instanceof Value.DateValue date) return date.value();
            if (value instanceof Value.StringValue text) {
                try {
                    return DateTimeLiterals.parseDate(text.value());
                } catch (IllegalArgumentException invalid) {
                    throw new EvalException(invalid.getMessage());
                }
            }
            throw new EvalException("date.is(...) expects a Date, a date string, or three integers");
        }
        if (call.args().size() == 3) {
            int year = asInteger(eval(call.args().get(0), context, false), "date.is");
            int month = asInteger(eval(call.args().get(1), context, false), "date.is");
            int day = asInteger(eval(call.args().get(2), context, false), "date.is");
            try {
                return DateTimeLiterals.ofDate(year, month, day);
            } catch (IllegalArgumentException invalid) {
                throw new EvalException(invalid.getMessage());
            }
        }
        throw new EvalException("date.is(...) expects a Date, a date string, or three integers");
    }

    private Value evalBinary(Nodes.Binary binary, EvalContext context, boolean positive) {
        // 逻辑运算短路：右侧表达式可能引用服务器状态，不必要时不触发读取。
        if (binary.op().equals("&&")) {
            boolean left = asBoolean(eval(binary.left(), context, positive), "&&");
            if (!left) return new Value.BooleanValue(false);
            return new Value.BooleanValue(asBoolean(eval(binary.right(), context, positive), "&&"));
        }
        if (binary.op().equals("||")) {
            boolean left = asBoolean(eval(binary.left(), context, positive), "||");
            if (left) return new Value.BooleanValue(true);
            return new Value.BooleanValue(asBoolean(eval(binary.right(), context, positive), "||"));
        }
        Value left = eval(binary.left(), context, false);
        Value right = eval(binary.right(), context, false);
        return switch (binary.op()) {
            case "+" -> evalAdd(left, right);
            case "-" -> evalSubtract(left, right);
            case "*" -> evalMultiply(left, right);
            case "/" -> evalDivide(left, right);
            case "%" -> evalModulo(left, right);
            case "==" -> new Value.BooleanValue(equalsValue(left, right));
            case "!=" -> new Value.BooleanValue(!equalsValue(left, right));
            case ">" -> new Value.BooleanValue(compare(left, right) > 0);
            case "<" -> new Value.BooleanValue(compare(left, right) < 0);
            case ">=" -> new Value.BooleanValue(compare(left, right) >= 0);
            case "<=" -> new Value.BooleanValue(compare(left, right) <= 0);
            default -> throw new EvalException("Unknown operator: " + binary.op());
        };
    }

    private Value evalAdd(Value left, Value right) {
        if (left instanceof Value.StringValue || right instanceof Value.StringValue) {
            return new Value.StringValue(stringValue(left) + stringValue(right));
        }
        if (left instanceof Value.IntegerValue a && right instanceof Value.IntegerValue b) {
            try {
                return new Value.IntegerValue(Math.addExact(a.value(), b.value()));
            } catch (ArithmeticException overflow) {
                throw new EvalException("Integer overflow in '+'");
            }
        }
        if (isNumber(left) && isNumber(right)) {
            return new Value.DecimalValue(finiteDecimal(asDouble(left) + asDouble(right)));
        }
        if (left instanceof Value.DurationValue a && right instanceof Value.DurationValue b) {
            try {
                return new Value.DurationValue(Math.addExact(a.millis(), b.millis()));
            } catch (ArithmeticException overflow) {
                throw new EvalException("Duration overflow in '+'");
            }
        }
        throw new EvalException("Operator '+' is not available for " + left.type().label()
            + " and " + right.type().label());
    }

    private Value evalSubtract(Value left, Value right) {
        if (left instanceof Value.IntegerValue a && right instanceof Value.IntegerValue b) {
            try {
                return new Value.IntegerValue(Math.subtractExact(a.value(), b.value()));
            } catch (ArithmeticException overflow) {
                throw new EvalException("Integer overflow in '-'");
            }
        }
        if (isNumber(left) && isNumber(right)) {
            return new Value.DecimalValue(finiteDecimal(asDouble(left) - asDouble(right)));
        }
        if (left instanceof Value.DurationValue a && right instanceof Value.DurationValue b) {
            long result;
            try {
                result = Math.subtractExact(a.millis(), b.millis());
            } catch (ArithmeticException overflow) {
                throw new EvalException("Duration overflow in '-'");
            }
            if (result < 0L) throw new EvalException("Duration cannot be negative");
            return new Value.DurationValue(result);
        }
        throw new EvalException("Operator '-' is not available for " + left.type().label()
            + " and " + right.type().label());
    }

    private Value evalMultiply(Value left, Value right) {
        if (left instanceof Value.IntegerValue a && right instanceof Value.IntegerValue b) {
            try {
                return new Value.IntegerValue(Math.multiplyExact(a.value(), b.value()));
            } catch (ArithmeticException overflow) {
                throw new EvalException("Integer overflow in '*'");
            }
        }
        if (isNumber(left) && isNumber(right)) {
            return new Value.DecimalValue(finiteDecimal(asDouble(left) * asDouble(right)));
        }
        if (left instanceof Value.DurationValue d && isNumber(right)) {
            return scaleDuration(d.millis(), right);
        }
        if (isNumber(left) && right instanceof Value.DurationValue d) {
            return scaleDuration(d.millis(), left);
        }
        throw new EvalException("Operator '*' is not available for " + left.type().label()
            + " and " + right.type().label());
    }

    private Value evalDivide(Value left, Value right) {
        if (left instanceof Value.IntegerValue a && right instanceof Value.IntegerValue b) {
            if (b.value() == 0L) throw new EvalException("Division by zero");
            if (a.value() == Long.MIN_VALUE && b.value() == -1L) {
                throw new EvalException("Integer overflow in '/'");
            }
            return new Value.IntegerValue(a.value() / b.value());
        }
        if (isNumber(left) && isNumber(right)) {
            double divisor = finiteDecimal(asDouble(right));
            if (divisor == 0.0d) throw new EvalException("Division by zero");
            return new Value.DecimalValue(finiteDecimal(asDouble(left) / divisor));
        }
        if (left instanceof Value.DurationValue d && right instanceof Value.IntegerValue n) {
            if (n.value() <= 0L) throw new EvalException("Duration divisor must be positive");
            return new Value.DurationValue(d.millis() / n.value());
        }
        if (left instanceof Value.DurationValue d && right instanceof Value.DecimalValue n) {
            double divisor = finiteDecimal(n.value());
            if (divisor <= 0.0d) throw new EvalException("Duration divisor must be positive");
            double result = d.millis() / divisor;
            if (!Double.isFinite(result) || result > Long.MAX_VALUE) {
                throw new EvalException("Duration overflow in '/'");
            }
            return new Value.DurationValue(Math.round(result));
        }
        if (left instanceof Value.DurationValue a && right instanceof Value.DurationValue b) {
            if (b.millis() <= 0L) throw new EvalException("Division by zero duration");
            return new Value.DecimalValue(finiteDecimal((double) a.millis() / (double) b.millis()));
        }
        throw new EvalException("Operator '/' is not available for " + left.type().label()
            + " and " + right.type().label());
    }

    private Value evalModulo(Value left, Value right) {
        if (left instanceof Value.IntegerValue a && right instanceof Value.IntegerValue b) {
            if (b.value() == 0L) throw new EvalException("Modulo by zero");
            return new Value.IntegerValue(a.value() % b.value());
        }
        if (isNumber(left) && isNumber(right)) {
            double divisor = finiteDecimal(asDouble(right));
            if (divisor == 0.0d) throw new EvalException("Modulo by zero");
            return new Value.DecimalValue(finiteDecimal(asDouble(left) % divisor));
        }
        if (left instanceof Value.DurationValue a && right instanceof Value.DurationValue b) {
            if (b.millis() <= 0L) throw new EvalException("Modulo by zero duration");
            return new Value.DurationValue(a.millis() % b.millis());
        }
        throw new EvalException("Operator '%' is not available for " + left.type().label()
            + " and " + right.type().label());
    }

    private static Value.DurationValue scaleDuration(long millis, Value factor) {
        if (factor instanceof Value.IntegerValue n) {
            if (n.value() < 0L) throw new EvalException("Duration cannot be multiplied by a negative number");
            try {
                return new Value.DurationValue(Math.multiplyExact(millis, n.value()));
            } catch (ArithmeticException overflow) {
                throw new EvalException("Duration overflow in '*'");
            }
        }
        double scale = finiteDecimal(asDouble(factor));
        if (scale < 0.0d) throw new EvalException("Duration cannot be multiplied by a negative number");
        double result = millis * scale;
        if (!Double.isFinite(result) || result > Long.MAX_VALUE) {
            throw new EvalException("Duration overflow in '*'");
        }
        return new Value.DurationValue(Math.round(result));
    }

    private static double asDouble(Value value) {
        if (value instanceof Value.IntegerValue integer) return integer.value();
        if (value instanceof Value.DecimalValue decimal) return finiteDecimal(decimal.value());
        throw new EvalException("Expected a number but found " + value.type().label());
    }

    private boolean equalsValue(Value left, Value right) {
        if (isNumber(left) && isNumber(right)) return compareNumbers(left, right) == 0;
        if (left instanceof Value.DurationValue a && right instanceof Value.DurationValue b) return a.millis() == b.millis();
        if (left instanceof Value.BooleanValue a && right instanceof Value.BooleanValue b) return a.value() == b.value();
        if (left instanceof Value.StringValue a && right instanceof Value.StringValue b) return a.value().equals(b.value());
        if (left instanceof Value.DateValue a && right instanceof Value.DateValue b) return a.value().equals(b.value());
        if (left instanceof Value.TimeValue a && right instanceof Value.TimeValue b) {
            return a.value().truncatedTo(ChronoUnit.SECONDS).equals(b.value().truncatedTo(ChronoUnit.SECONDS));
        }
        throw new EvalException("Operator '==' is not available for " + left.type().label()
            + " and " + right.type().label());
    }

    private int compare(Value left, Value right) {
        if (isNumber(left) && isNumber(right)) return compareNumbers(left, right);
        if (left instanceof Value.DurationValue a && right instanceof Value.DurationValue b) {
            return Long.compare(a.millis(), b.millis());
        }
        if (left instanceof Value.TimeValue a && right instanceof Value.TimeValue b) {
            return a.value().truncatedTo(ChronoUnit.SECONDS).compareTo(b.value().truncatedTo(ChronoUnit.SECONDS));
        }
        if (left instanceof Value.DateValue a && right instanceof Value.DateValue b) {
            return a.value().compareTo(b.value());
        }
        throw new EvalException("Ordering is not available for " + left.type().label()
            + " and " + right.type().label());
    }

    private static int compareNumbers(Value left, Value right) {
        if (left instanceof Value.IntegerValue a && right instanceof Value.IntegerValue b) {
            return Long.compare(a.value(), b.value());
        }
        if (left instanceof Value.DecimalValue a && right instanceof Value.DecimalValue b) {
            double da = finiteDecimal(a.value());
            double db = finiteDecimal(b.value());
            return Double.compare(da, db);
        }
        if (left instanceof Value.IntegerValue a && right instanceof Value.DecimalValue b) {
            double db = finiteDecimal(b.value());
            return BigDecimal.valueOf(a.value()).compareTo(new BigDecimal(db));
        }
        if (left instanceof Value.DecimalValue a && right instanceof Value.IntegerValue b) {
            double da = finiteDecimal(a.value());
            return new BigDecimal(da).compareTo(BigDecimal.valueOf(b.value()));
        }
        throw new EvalException("Numeric comparison expects Integer or Decimal");
    }

    private static double finiteDecimal(double value) {
        if (!Double.isFinite(value)) {
            throw new EvalException("Non-finite decimal value: " + value);
        }
        return value == 0.0d ? 0.0d : value;
    }

    private static boolean isNumber(Value value) {
        return value instanceof Value.IntegerValue || value instanceof Value.DecimalValue;
    }

    private static String stringValue(Value value) {
        if (value instanceof Value.StringValue text) return text.value();
        if (value instanceof Value.BooleanValue bool) return Boolean.toString(bool.value());
        if (value instanceof Value.IntegerValue integer) return Long.toString(integer.value());
        if (value instanceof Value.DecimalValue decimal) {
            double normalized = decimal.value() == 0.0d ? 0.0d : decimal.value();
            return Double.toString(normalized);
        }
        if (value instanceof Value.DurationValue duration) return duration.millis() + "ms";
        if (value instanceof Value.DateValue date) return date.value().toString();
        if (value instanceof Value.TimeValue time) return time.value().toString();
        throw new EvalException("Cannot concatenate " + value.type().label());
    }

    private static boolean asBoolean(Value value, String operator) {
        if (value instanceof Value.BooleanValue bool) return bool.value();
        throw new EvalException("Operator '" + operator + "' expects Boolean but found " + value.type().label());
    }

    private static int asInteger(Value value, String owner) {
        if (value instanceof Value.IntegerValue integer) {
            if (integer.value() < Integer.MIN_VALUE || integer.value() > Integer.MAX_VALUE) {
                throw new EvalException(owner + " argument is out of range: " + integer.value());
            }
            return (int) integer.value();
        }
        throw new EvalException(owner + " expects Integer but found " + value.type().label());
    }

    private static io.github.wjiangzhi.zakobakadsl.model.ServerState requireState(EvalContext context) {
        if (context.state() == null || !context.state().available()) {
            throw new EvalException("Server state is unavailable");
        }
        return context.state();
    }
}
