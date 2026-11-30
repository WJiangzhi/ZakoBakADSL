// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.host;

/**
 * 调度器可以执行的动作。实现负责把调用交给宿主，且必须立即返回：
 * 提交备份、发送消息都不允许阻塞调用线程。
 */
public interface ActionSink {

    void sendAdmins(String message, String cause);

    void sendPlayers(String message, String cause);

    void commit(String cause);

    /** 取消本扩展最近一次尚未完成的备份。 */
    void cancelLatest(String cause);

    /** 取消本扩展全部在途备份。 */
    void cancelAll(String cause);
}
