// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.testing;

import io.github.wjiangzhi.zakobakadsl.host.ActionSink;

import java.util.ArrayList;
import java.util.List;

/** 记录动作调用，用于断言触发次数与消息内容。 */
public final class RecordingSink implements ActionSink {
    public final List<String> adminMessages = new ArrayList<>();
    public final List<String> playerMessages = new ArrayList<>();
    public final List<String> causes = new ArrayList<>();
    public int commits;
    public int cancels;
    public int cancelAlls;

    @Override
    public void sendAdmins(String message, String cause) {
        adminMessages.add(message);
        causes.add(cause);
    }

    @Override
    public void sendPlayers(String message, String cause) {
        playerMessages.add(message);
        causes.add(cause);
    }

    @Override
    public void commit(String cause) {
        commits++;
        causes.add(cause);
    }

    @Override
    public void cancelLatest(String cause) {
        cancels++;
        causes.add(cause);
    }

    @Override
    public void cancelAll(String cause) {
        cancelAlls++;
        causes.add(cause);
    }

    public int total() {
        return commits + cancels + cancelAlls + adminMessages.size() + playerMessages.size();
    }

    public void reset() {
        adminMessages.clear();
        playerMessages.clear();
        causes.clear();
        commits = 0;
        cancels = 0;
        cancelAlls = 0;
    }
}
