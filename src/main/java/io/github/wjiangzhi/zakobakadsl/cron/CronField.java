// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.cron;

import java.util.BitSet;

/**
 * Cron 的单个字段：一组取值加上“是否为通配符”的标记。
 *
 * <p>通配符标记只影响“日”与“星期”同时受限时的合并语义，与匹配本身无关。
 */
final class CronField {
    private final BitSet values;
    private final int min;
    private final int max;
    private final boolean star;
    private final String source;

    CronField(BitSet values, int min, int max, boolean star, String source) {
        this.values = (BitSet) values.clone();
        this.min = min;
        this.max = max;
        this.star = star;
        this.source = source;
    }

    boolean matches(int value) {
        if (value < min || value > max) return false;
        return values.get(value - min);
    }

    boolean star() {
        return star;
    }

    String source() {
        return source;
    }

    @Override
    public String toString() {
        return source;
    }
}
