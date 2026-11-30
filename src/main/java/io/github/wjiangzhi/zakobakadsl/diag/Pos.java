// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.diag;

/**
 * 源码位置。行号与列号均从 1 开始，列以字符（码点前的 char）计数。
 */
public record Pos(int line, int column, int offset) {
    public static final Pos NONE = new Pos(0, 0, -1);

    public Pos {
        if (line < 0 || column < 0) throw new IllegalArgumentException("negative position");
    }

    @Override
    public String toString() {
        return line + ":" + column;
    }
}
