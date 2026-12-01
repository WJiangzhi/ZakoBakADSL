// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.model;

import io.github.wjiangzhi.zakobakadsl.diag.Pos;
import io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes;

import java.util.Set;

/**
 * 一个事件调度块。块内任意事件发生且可选守卫条件满足即触发动作，不受生命周期单次触发规则约束。
 */
public record EventSpec(int index, Set<ServerEventType> events, Nodes.Expr guard, boolean usesServerState,
                        long cooldownMillis, ActionCall.ActionSpec action, Pos pos) {

    public EventSpec(int index, Set<ServerEventType> events, ActionCall.ActionSpec action, Pos pos) {
        this(index, events, null, false, 0L, action, pos);
    }

    public EventSpec(int index, Set<ServerEventType> events, Nodes.Expr guard, boolean usesServerState,
                     ActionCall.ActionSpec action, Pos pos) {
        this(index, events, guard, usesServerState, 0L, action, pos);
    }

    public EventSpec {
        events = Set.copyOf(events);
        if (events.isEmpty()) throw new IllegalArgumentException("event block without events");
        if (cooldownMillis < 0) throw new IllegalArgumentException("negative cooldown");
    }
}
