package com.guicedee.tests;

import static org.junit.jupiter.api.Assertions.*;

import com.guicedee.guicedinjection.CronExpression;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class CronExpressionTest {
    @Test
    void schedulesStrictlyAfterTheReferenceAndExpandsListsRangesAndSteps() {
        var cron = CronExpression.parse("0,10-30/10,45 8-10 * dEc MON-FRI");
        assertNext(cron, "2026-12-14T08:10:00Z", "2026-12-14T08:20:00Z");
        assertNext(cron, "2026-12-14T08:29:50Z", "2026-12-14T08:30:00Z");
        assertNext(cron, "2026-12-14T08:30:00Z", "2026-12-14T08:45:00Z");
        assertNext(cron, "2026-12-18T10:45:00Z", "2026-12-21T08:00:00Z");
        assertNext(cron, "2026-11-30T10:45:00Z", "2026-12-01T08:00:00Z");
        assertNext(CronExpression.parse("*/15 * * * *"), "2026-12-14T08:45:00Z", "2026-12-14T09:00:00Z");
        assertNext(CronExpression.parse("5/15 * * * *"), "2026-12-14T08:05:00Z", "2026-12-14T08:20:00Z");
    }

    @Test
    void appliesOrMatchingForRestrictedDaysAndNormalizesSunday() {
        var cron = CronExpression.parse("0 9 15 * 7");
        assertNext(cron, "2026-12-14T08:00:00Z", "2026-12-15T09:00:00Z");
        assertNext(cron, "2026-12-15T09:00:00Z", "2026-12-20T09:00:00Z");
        assertNext(CronExpression.parse("0 9 * * SUN"), "2026-12-19T08:00:00Z", "2026-12-20T09:00:00Z");
        assertNext(CronExpression.parse("0 9 15 * *"), "2026-12-15T08:00:00Z", "2026-12-15T09:00:00Z");
    }

    @Test
    void checksLeapDayAndReportsNoOccurrenceForImpossibleDate() {
        assertNext(CronExpression.parse("0 0 29 FEB *"), "2026-12-14T00:00:00Z", "2028-02-29T00:00:00Z");
        var impossible = CronExpression.parse("0 0 31 FEB *");
        var reference = ZonedDateTime.parse("2026-01-01T00:00:00Z");
        assertTrue(impossible.nextExecution(reference).isEmpty());
        assertTrue(impossible.timeToNextExecution(reference).isEmpty());
    }

    @Test
    void rejectsInvalidFieldsAndStepSizes() {
        for (String invalid : List.of("* * * *", "60 * * * *", "0 24 * * *",
                "0 0 0 * *", "0 0 * * 8", "0 0 * SUM *", "*/0 * * * *", "*/-2 * * * *")) {
            assertThrows(IllegalArgumentException.class, () -> CronExpression.parse(invalid), invalid);
        }
        assertThrows(NullPointerException.class, () -> CronExpression.parse(null));
    }

    private static void assertNext(CronExpression cron, String from, String expected) {
        var reference = ZonedDateTime.parse(from);
        var next = ZonedDateTime.parse(expected);
        assertEquals(next, cron.nextExecution(reference).orElseThrow());
        assertEquals(Duration.between(reference, next), cron.timeToNextExecution(reference).orElseThrow());
    }
}
