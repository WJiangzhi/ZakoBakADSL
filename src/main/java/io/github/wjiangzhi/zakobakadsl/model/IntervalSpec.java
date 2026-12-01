// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.model;

import io.github.wjiangzhi.zakobakadsl.diag.Pos;
import io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes;

/**
 * 一个固定间隔调度块。周期从注册时刻开始计算，与自然日历边界无关。
 */
public record IntervalSpec(int index, long periodMillis, long initialDelayMillis, Nodes.Expr guard,
                           boolean usesServerState, long cooldownMillis, ActionCall.ActionSpec action, Pos pos) {

    public IntervalSpec(int index, long periodMillis, ActionCall.ActionSpec action, Pos pos) {
        this(index, periodMillis, periodMillis, null, false, 0L, action, pos);
    }

    public IntervalSpec {
        if (periodMillis <= 0) throw new IllegalArgumentException("interval must be positive");
        if (initialDelayMillis < 0) throw new IllegalArgumentException("negative initial delay");
        if (cooldownMillis < 0) throw new IllegalArgumentException("negative cooldown");
    }
}
