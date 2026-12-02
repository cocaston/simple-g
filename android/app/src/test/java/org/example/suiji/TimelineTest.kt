package org.example.suiji

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class TimelineTest {
    @Test fun ordersDatedEntriesByLocalTimeAndLeavesUnknownTimesBlank() {
        val zone = ZoneId.of("Asia/Shanghai")
        val day = LocalDate.of(2026, 12, 2)
        val base = Entry("unknown", day, "expense", 100, "food", "")
        val backdated = base.copy(id = "backdated", createdAt = Instant.parse("2026-12-03T02:00:00Z"))
        val early = base.copy(id = "early", createdAt = Instant.parse("2026-12-01T16:15:00Z"))
        val late = base.copy(id = "late", createdAt = Instant.parse("2026-12-02T05:30:00Z"))

        assertEquals(LocalTime.of(0, 15), early.timeOnDate(zone))
        assertEquals(LocalTime.of(13, 30), late.timeOnDate(zone))
        assertNull(base.timeOnDate(zone))
        assertNull(backdated.timeOnDate(zone))
        assertEquals(listOf(late, early, backdated, base), listOf(early, base, backdated, late).inTimelineOrder(zone))
    }
}
