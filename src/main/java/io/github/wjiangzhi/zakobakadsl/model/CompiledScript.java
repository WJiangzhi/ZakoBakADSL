// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.model;

import io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes;

import java.nio.file.Path;
import java.util.List;

/**
 * 一个脚本中通过校验的块和变量。
 *
 * <p>{@code id} 是相对脚本目录的路径，用于诊断与触发记录的键；
 * 顶层块序号在文件内从 0 开始，重载前后保持稳定。
 */
public record CompiledScript(String id, Path file, List<CronSpec> crons, List<IntervalSpec> intervals,
                             List<LifecycleSpec> lifecycles, List<EventSpec> events, List<Nodes.Variable> variables) {

    public CompiledScript {
        crons = List.copyOf(crons);
        intervals = List.copyOf(intervals);
        lifecycles = List.copyOf(lifecycles);
        events = List.copyOf(events);
        variables = List.copyOf(variables);
    }

    public boolean isEmpty() {
        return crons.isEmpty() && intervals.isEmpty() && lifecycles.isEmpty() && events.isEmpty();
    }

    /** 该脚本登记的调度入口总数，用于日志。 */
    public int blockCount() {
        return crons.size() + intervals.size() + lifecycles.size() + events.size();
    }
}
