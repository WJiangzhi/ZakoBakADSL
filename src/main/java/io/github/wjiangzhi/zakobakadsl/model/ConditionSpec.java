// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.model;

import io.github.wjiangzhi.zakobakadsl.diag.Pos;
import io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes;

/**
 * 生命周期块中的一个条件。
 *
 * @param index             块内序号，与块序号一起构成触发记录的唯一键
 * @param guard             条件表达式
 * @param usesServerState   是否依赖 {@code empty}、{@code onlines} 或 {@code idle}
 * @param timeIsCondition   是否包含 {@code time.is(...)}，决定是否参与错过触发回补
 */
public record ConditionSpec(int index, Nodes.Expr guard, boolean usesServerState, boolean timeIsCondition,
                            ActionCall.ActionSpec action, Pos pos, boolean once, Pos chain,
                            long sustainMillis, long cooldownMillis) {

    public ConditionSpec(int index, Nodes.Expr guard, boolean usesServerState, boolean timeIsCondition,
                         ActionCall.ActionSpec action, Pos pos, boolean once, Pos chain) {
        this(index, guard, usesServerState, timeIsCondition, action, pos, once, chain, 0L, 0L);
    }

    public ConditionSpec {
        if (sustainMillis < 0) throw new IllegalArgumentException("negative sustain duration");
        if (cooldownMillis < 0) throw new IllegalArgumentException("negative cooldown");
    }
}
