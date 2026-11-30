// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.model;

/**
 * 一次条件求值使用的服务器状态快照。
 *
 * <p>同一次求值必须使用同一份快照，避免在一次判断中读到不同的玩家数量。
 * {@code available=false} 表示状态不可用（宿主未提供、查询超时或查询失败），
 * 此时依赖服务器状态的条件必须整体跳过，而不是按“无人在线”处理。
 */
public record ServerState(boolean available, int onlineCount, boolean dedicated, boolean worldLoaded) {

    public ServerState {
        if (onlineCount < 0) throw new IllegalArgumentException("negative player count");
    }

    public static ServerState unavailable() {
        return new ServerState(false, 0, false, false);
    }

    public boolean empty() {
        return available && onlineCount == 0;
    }
}
