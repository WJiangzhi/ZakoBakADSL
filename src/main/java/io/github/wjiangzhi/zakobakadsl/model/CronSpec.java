// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.model;

import io.github.wjiangzhi.zakobakadsl.cron.CronExpression;
import io.github.wjiangzhi.zakobakadsl.diag.Pos;

import java.util.List;

/**
 * 一个已通过校验的 cron 块。
 *
 * <p>块内任意表达式命中即可触发；同一时刻命中多个表达式时只执行一次动作。
 * 块内存在非法表达式时整块不会被注册。
 */
public record CronSpec(int index, List<CronExpression> expressions, ActionCall.ActionSpec action, Pos pos) {

    public CronSpec {
        expressions = List.copyOf(expressions);
        if (expressions.isEmpty()) throw new IllegalArgumentException("cron block without expressions");
    }

    public List<String> sources() {
        return expressions.stream().map(CronExpression::source).toList();
    }
}
