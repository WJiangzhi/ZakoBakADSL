// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.model;

import io.github.wjiangzhi.zakobakadsl.diag.Pos;
import io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes;

import java.util.List;

/** 已校验的动作；消息表达式和赋值表达式在执行时求值。 */
public record ActionCall(ActionKind kind, long delayMillis, String message, Pos pos, String variable, Nodes.Expr expression) {

    public ActionCall(ActionKind kind, long delayMillis, String message, Pos pos) {
        this(kind, delayMillis, message, pos, null, null);
    }

    public ActionCall {
        if (delayMillis < 0) throw new IllegalArgumentException("negative action delay");
    }

    public String describe() {
        return kind.literal() + "(" + delayMillis + "ms" + (message == null ? "" : ", \"" + message + "\"") + ")";
    }

    /** 一组动作；单动作与多动作在运行时完全一致。 */
    public record ActionSpec(List<ActionCall> calls, Pos pos) {
        public ActionSpec {
            calls = List.copyOf(calls);
        }

        public static ActionSpec empty(Pos pos) {
            return new ActionSpec(List.of(), pos);
        }

        public boolean isEmpty() {
            return calls.isEmpty();
        }
    }
}
