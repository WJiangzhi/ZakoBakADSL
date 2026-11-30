// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.model;

import io.github.wjiangzhi.zakobakadsl.diag.Pos;

/**
 * 一个固定间隔调度块。周期从注册时刻开始计算，与自然日历边界无关。
 */
public record IntervalSpec(int index, long periodMillis, ActionCall.ActionSpec action, Pos pos) {

    public IntervalSpec {
        if (periodMillis <= 0) throw new IllegalArgumentException("interval must be positive");
    }
}
