// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.lang.check;

/** DSL 静态类型；变量在声明处推断具体类型。 */
public enum Type {
    BOOLEAN("Boolean"),
    INTEGER("Integer"),
    DECIMAL("Decimal"),
    STRING("String"),
    DATE("Date"),
    TIME("Time"),
    DURATION("Duration"),
    LIFECYCLE("Lifecycle");

    private final String label;

    Type(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
