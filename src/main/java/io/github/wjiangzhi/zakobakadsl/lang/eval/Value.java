// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.lang.eval;

import io.github.wjiangzhi.zakobakadsl.lang.check.Type;

import java.time.LocalDate;
import java.time.LocalTime;

/** 不可变的运行时值；可变变量通过替换所持有的值实现。 */
public sealed interface Value {

    Type type();

    record BooleanValue(boolean value) implements Value {
        @Override public Type type() { return Type.BOOLEAN; }
    }

    record IntegerValue(long value) implements Value {
        @Override public Type type() { return Type.INTEGER; }
    }

    record DecimalValue(double value) implements Value {
        public DecimalValue {
            if (value == 0.0d) value = 0.0d;
        }
        @Override public Type type() { return Type.DECIMAL; }
    }

    record StringValue(String value) implements Value {
        @Override public Type type() { return Type.STRING; }
    }

    record DateValue(LocalDate value) implements Value {
        @Override public Type type() { return Type.DATE; }
    }

    record TimeValue(LocalTime value) implements Value {
        @Override public Type type() { return Type.TIME; }
    }

    record DurationValue(long millis) implements Value {
        @Override public Type type() { return Type.DURATION; }
    }
}
