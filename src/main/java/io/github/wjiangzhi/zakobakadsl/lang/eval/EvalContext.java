// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.lang.eval;

import io.github.wjiangzhi.zakobakadsl.model.ServerState;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.function.IntPredicate;

/**
 * 一次条件求值的上下文。
 *
 * <p>{@code date} 与 {@code time} 必须来自同一个时刻，{@code catchUp} 只在需要回补
 * {@code time.is(...)} 时由调度器打开。
 */
public record EvalContext(LocalDate date, LocalTime time, ServerState state, boolean catchUp, Long idleMillis, Map<String, Value> variables, IntPredicate catchUpTarget) {

    public static EvalContext of(Instant moment, ZoneId zone, ServerState state, boolean catchUp) {
        return of(moment, zone, state, catchUp, null, Map.of());
    }

    public static EvalContext of(Instant moment, ZoneId zone, ServerState state, boolean catchUp, Long idleMillis) {
        return of(moment, zone, state, catchUp, idleMillis, Map.of());
    }

    public static EvalContext of(Instant moment, ZoneId zone, ServerState state, boolean catchUp,
                                 Long idleMillis, Map<String, Value> variables) {
        LocalTime time = LocalTime.ofInstant(moment, zone);
        return new EvalContext(LocalDate.ofInstant(moment, zone), time, state, catchUp, idleMillis, variables,
            target -> time.toSecondOfDay() >= target);
    }

    public EvalContext withCatchUpTarget(IntPredicate target) {
        return new EvalContext(date, time, state, catchUp, idleMillis, variables, target);
    }
}
