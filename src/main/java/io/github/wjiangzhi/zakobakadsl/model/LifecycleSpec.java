// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.model;

import io.github.wjiangzhi.zakobakadsl.diag.Pos;

import java.util.List;

/**
 * 一个生命周期块。
 *
 * <p>带单次标记的条件在周期内最多执行一次，其余条件每次匹配时执行。
 * 固定时长周期使用正数毫秒，日历周期使用零，服务器运行期使用负数。
 */
public record LifecycleSpec(int index, LifecycleKind kind, List<ConditionSpec> conditions, Pos pos, long periodMillis) {

    public LifecycleSpec {
        conditions = List.copyOf(conditions);
    }
}
