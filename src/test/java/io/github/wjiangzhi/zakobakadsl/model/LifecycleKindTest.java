// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.model;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class LifecycleKindTest {
    private static final ZoneId UTC = ZoneOffset.UTC;

    private static ZonedDateTime at(String isoLocal) {
        return LocalDateTime.parse(isoLocal).atZone(UTC);
    }

    @Test
    void parsesEveryDocumentedConstant() {
        assertEquals(LifecycleKind.SEC, LifecycleKind.parse("sec"));
        assertEquals(LifecycleKind.WEEK_UNISO, LifecycleKind.parse("week_uniso"));
        assertEquals(LifecycleKind.CENTURY, LifecycleKind.parse("century"));
        assertNull(LifecycleKind.parse("second"));
    }

    @Test
    void buildsNaturalPeriodKeys() {
        ZonedDateTime moment = at("2026-11-28T21:12:03.500");
        assertEquals("2026-11-28T21:12:03Z", LifecycleKind.SEC.periodKey(moment));
        assertEquals("2026-11-28T21:12Z", LifecycleKind.MIN.periodKey(moment));
        assertEquals("2026-11-28T21Z", LifecycleKind.HOUR.periodKey(moment));
        assertEquals("2026-11-28", LifecycleKind.DAY.periodKey(moment));
        assertEquals("2026-11", LifecycleKind.MONTH.periodKey(moment));
        assertEquals("2026", LifecycleKind.YEAR.periodKey(moment));
    }

    @Test
    void distinguishesRepeatedHoursDuringDstFallback() {
        ZoneId newYork = ZoneId.of("America/New_York");
        ZonedDateTime firstHour = java.time.Instant.parse("2026-11-01T05:30:05Z").atZone(newYork);
        ZonedDateTime repeatedHour = java.time.Instant.parse("2026-11-01T06:30:05Z").atZone(newYork);

        assertEquals("2026-11-01T01-04:00", LifecycleKind.HOUR.periodKey(firstHour));
        assertEquals("2026-11-01T01-05:00", LifecycleKind.HOUR.periodKey(repeatedHour));
        assertNotEquals(LifecycleKind.HOUR.periodKey(firstHour), LifecycleKind.HOUR.periodKey(repeatedHour));

        assertEquals("2026-11-01T01:30-04:00", LifecycleKind.MIN.periodKey(firstHour));
        assertEquals("2026-11-01T01:30-05:00", LifecycleKind.MIN.periodKey(repeatedHour));
        assertNotEquals(LifecycleKind.MIN.periodKey(firstHour), LifecycleKind.MIN.periodKey(repeatedHour));

        assertEquals("2026-11-01T01:30:05-04:00", LifecycleKind.SEC.periodKey(firstHour));
        assertEquals("2026-11-01T01:30:05-05:00", LifecycleKind.SEC.periodKey(repeatedHour));
        assertNotEquals(LifecycleKind.SEC.periodKey(firstHour), LifecycleKind.SEC.periodKey(repeatedHour));

        assertEquals("2026-11-01", LifecycleKind.DAY.periodKey(firstHour));
        assertEquals("2026-11-01", LifecycleKind.DAY.periodKey(repeatedHour));
    }

    @Test
    void separatesIsoAndNonIsoWeeks() {
        // 2026-11-28 是周六：ISO 周从周一开始，非 ISO 周从周日开始
        ZonedDateTime saturday = at("2026-11-28T12:00:00");
        assertEquals("2026-W48", LifecycleKind.WEEK.periodKey(saturday));
        assertEquals("S2026-11-22", LifecycleKind.WEEK_UNISO.periodKey(saturday));

        ZonedDateTime sunday = at("2026-11-29T00:00:00");
        assertEquals("2026-W48", LifecycleKind.WEEK.periodKey(sunday));
        assertEquals("S2026-11-29", LifecycleKind.WEEK_UNISO.periodKey(sunday));

        ZonedDateTime monday = at("2026-11-30T00:00:00");
        assertEquals("2026-W49", LifecycleKind.WEEK.periodKey(monday));
        assertEquals("S2026-11-29", LifecycleKind.WEEK_UNISO.periodKey(monday));
    }

    @Test
    void handlesWeek53AndWeekBasedYearRollover() {
        assertEquals("2020-W53", LifecycleKind.WEEK.periodKey(at("2020-12-31T10:00:00")));
        assertEquals("2021-W01", LifecycleKind.WEEK.periodKey(at("2021-01-04T10:00:00")));
        assertEquals("2020-W53", LifecycleKind.WEEK.periodKey(at("2021-01-03T10:00:00")));
    }

    @Test
    void centuryFollowsTheGregorianDefinition() {
        assertEquals("C21", LifecycleKind.CENTURY.periodKey(at("2026-11-28T00:00:00")));
        assertEquals("C21", LifecycleKind.CENTURY.periodKey(at("2001-01-01T00:00:00")));
        assertEquals("C20", LifecycleKind.CENTURY.periodKey(at("2000-12-31T23:59:59")));
        assertEquals("C19", LifecycleKind.CENTURY.periodKey(at("1900-05-05T00:00:00")));
    }

    @Test
    void resetsAtCalendarBoundaries() {
        assertNotEquals(LifecycleKind.DAY.periodKey(at("2026-11-28T23:59:59")),
            LifecycleKind.DAY.periodKey(at("2026-11-29T00:00:00")));
        assertNotEquals(LifecycleKind.MONTH.periodKey(at("2026-11-30T23:59:59")),
            LifecycleKind.MONTH.periodKey(at("2026-12-01T00:00:00")));
        assertNotEquals(LifecycleKind.YEAR.periodKey(at("2026-12-31T23:59:59")),
            LifecycleKind.YEAR.periodKey(at("2027-01-01T00:00:00")));
        assertNotEquals(LifecycleKind.WEEK.periodKey(at("2026-11-29T23:59:59")),
            LifecycleKind.WEEK.periodKey(at("2026-11-30T00:00:00")));
    }

    @Test
    void isIndependentOfTheJvmLocale() {
        Locale original = Locale.getDefault();
        try {
            ZonedDateTime moment = at("2026-11-28T12:00:00");
            String iso = LifecycleKind.WEEK.periodKey(moment);
            String nonIso = LifecycleKind.WEEK_UNISO.periodKey(moment);
            Locale.setDefault(Locale.forLanguageTag("th-TH"));
            assertEquals(iso, LifecycleKind.WEEK.periodKey(moment));
            Locale.setDefault(Locale.forLanguageTag("ar-SA"));
            assertEquals(iso, LifecycleKind.WEEK.periodKey(moment));
            assertEquals(nonIso, LifecycleKind.WEEK_UNISO.periodKey(moment));
        } finally {
            Locale.setDefault(original);
        }
    }

    @Test
    void computesPeriodStarts() {
        assertEquals(at("2026-11-28T00:00:00"), LifecycleKind.DAY.start(at("2026-11-28T21:12:03")));
        assertEquals(at("2026-11-23T00:00:00"), LifecycleKind.WEEK.start(at("2026-11-28T21:12:03")));
        assertEquals(at("2026-11-22T00:00:00"), LifecycleKind.WEEK_UNISO.start(at("2026-11-28T21:12:03")));
        assertEquals(at("2026-11-01T00:00:00"), LifecycleKind.MONTH.start(at("2026-11-28T21:12:03")));
        assertEquals(at("2026-01-01T00:00:00"), LifecycleKind.YEAR.start(at("2026-11-28T21:12:03")));
        assertEquals(at("2001-01-01T00:00:00"), LifecycleKind.CENTURY.start(at("2026-11-28T21:12:03")));
    }

    @Test
    void keepsLeapDayInsideItsOwnDay() {
        assertEquals("2028-02-29", LifecycleKind.DAY.periodKey(at("2028-02-29T23:59:59")));
        assertEquals("2028-02", LifecycleKind.MONTH.periodKey(at("2028-02-29T12:00:00")));
    }
}
