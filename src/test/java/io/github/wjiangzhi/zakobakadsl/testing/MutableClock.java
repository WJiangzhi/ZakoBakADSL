// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.testing;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** 可推进的虚拟时钟：测试不需要真的等待自然时间流逝。 */
public final class MutableClock extends Clock {
    private Instant instant;
    private final ZoneId zone;

    public MutableClock(Instant instant, ZoneId zone) {
        this.instant = instant;
        this.zone = zone;
    }

    public static MutableClock utc(String isoInstant) {
        return new MutableClock(Instant.parse(isoInstant), ZoneOffset.UTC);
    }

    public static MutableClock at(String isoLocalDateTime, ZoneId zone) {
        return new MutableClock(java.time.LocalDateTime.parse(isoLocalDateTime).atZone(zone).toInstant(), zone);
    }

    public void set(Instant moment) {
        this.instant = moment;
    }

    public void advance(Duration amount) {
        this.instant = instant.plus(amount);
    }

    public void advanceSeconds(long seconds) {
        advance(Duration.ofSeconds(seconds));
    }

    public void advanceMinutes(long minutes) {
        advance(Duration.ofMinutes(minutes));
    }

    public void advanceDays(long days) {
        advance(Duration.ofDays(days));
    }

    public void advanceTo(String isoInstant) {
        this.instant = Instant.parse(isoInstant);
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId replacement) {
        return new MutableClock(instant, replacement);
    }

    @Override
    public Instant instant() {
        return instant;
    }
}
