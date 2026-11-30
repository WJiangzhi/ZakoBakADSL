// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.host;

import io.github.zct_studio.barusikozako.api.TaskId;

/**
 * 由宿主任务事件推导出的备份事件。
 *
 * @param id   任务标识，用于去重与日志
 * @param kind 事件类型
 */
public record BackupEvent(TaskId id, Kind kind) {

    public enum Kind {
        STARTED,
        COMPLETED,
        FAILED,
        CANCELLED
    }
}
