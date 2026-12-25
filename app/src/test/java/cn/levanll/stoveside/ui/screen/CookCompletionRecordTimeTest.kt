package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import java.time.Instant
import java.util.SimpleTimeZone
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CookCompletionRecordTimeTest {
    private fun epoch(iso: String) = Instant.parse(iso).toEpochMilli()
    private val doneAt = epoch("2026-12-25T01:30:00Z")
    private val cook = Cook(
        id = 11L, recipeId = 21L, label = "#2", status = "done",
        createdAt = doneAt - 60000L, finishedAt = doneAt,
    )
    private val steps = listOf(
        CookStep(
            id = 31L, cookId = 11L, stepId = 41L, orderNo = 0,
            title = "Synthetic A", durationSec = 13, note = "Synthetic note",
            status = "done", startedAt = doneAt - 50000L, dueAt = doneAt - 37000L,
            finishedAt = doneAt,
        ),
        CookStep(
            id = 32L, cookId = 11L, stepId = 42L, orderNo = 1,
            title = "Synthetic B", durationSec = 0, status = "skipped",
        ),
    )
    private val utc = TimeZone.getTimeZone("UTC")

    private fun read(
        session: Cook = cook,
        rows: List<CookStep> = steps,
        zone: TimeZone? = utc,
    ) = cookCompletionRecordTime(session, rows, zone)

    private fun at(finished: Long, zone: TimeZone): CookCompletionRecordTime =
        read(cook.copy(createdAt = 1L, finishedAt = finished), zone = zone)

    @Test fun coherentDoneAndSkippedRecordUsesOnlyStoredCompletion() {
        val originalCook = cook.copy()
        val originalRows = steps.map { it.copy() }
        assertEquals(CookCompletionRecordTime.Recorded("2026-12-25 01:30 +0000"), read())
        assertEquals(CookCompletionRecordTime.Recorded("2026-12-25 09:30 +0800"),
            read(zone = TimeZone.getTimeZone("GMT+08:00")))
        assertEquals(originalCook, cook)
        assertEquals(originalRows, steps)
        // Completed steps may retain old dueAt, and skipped steps need not have
        // their own timestamp. Do not use those fields to invent a cook time.
        assertEquals(read(), read(rows = steps.map { it.copy(dueAt = null, finishedAt = null) }))
    }

    @Test fun activeArchivedUnknownAndMalformedSessionIdentityAreNotShown() {
        for (status in listOf("running", "archived", "pending", "", "DONE")) {
            assertEquals(CookCompletionRecordTime.NotShown, read(cook.copy(status = status)))
        }
        assertEquals(CookCompletionRecordTime.NotShown, read(cook.copy(id = 0L)))
        assertEquals(CookCompletionRecordTime.NotShown, read(cook.copy(recipeId = -1L)))
    }

    @Test fun nonterminalEmptyCrossCookAndDuplicatedRowsAreNotShown() {
        assertEquals(CookCompletionRecordTime.NotShown, read(rows = emptyList()))
        for (status in listOf("running", "pending", "unknown", "DONE")) {
            assertEquals(CookCompletionRecordTime.NotShown, read(rows = listOf(steps[0].copy(status = status), steps[1])))
        }
        for (row in listOf(
            steps[1].copy(cookId = 99L), steps[1].copy(id = 0L), steps[1].copy(stepId = -1L),
            steps[1].copy(orderNo = -1), steps[1].copy(id = steps[0].id),
            steps[1].copy(stepId = steps[0].stepId), steps[1].copy(orderNo = steps[0].orderNo),
        )) {
            assertEquals(CookCompletionRecordTime.NotShown, read(rows = listOf(steps[0], row)))
        }
    }

    @Test fun invalidMissingOrReversedTimestampsAreUnavailableNotGuessed() {
        for (finished in listOf(null, 0L, -1L, cook.createdAt - 1L, Long.MAX_VALUE, 253402300800000L)) {
            assertEquals(CookCompletionRecordTime.Unavailable, read(cook.copy(finishedAt = finished)))
        }
        for (created in listOf(0L, -1L, Long.MIN_VALUE, Long.MAX_VALUE)) {
            assertEquals(CookCompletionRecordTime.Unavailable, read(cook.copy(createdAt = created)))
        }
        assertEquals(CookCompletionRecordTime.Recorded("2026-12-25 01:30 +0000"),
            read(cook.copy(createdAt = doneAt)))
        assertEquals(CookCompletionRecordTime.Unavailable, read(zone = null))
        assertEquals(CookCompletionRecordTime.NotShown, read(cook.copy(status = "running"), zone = null))
    }

    @Test fun exactOffsetsDoNotRoundSubminuteOrExceedEighteenHours() {
        val plus18 = SimpleTimeZone(64800000, "Synthetic+18")
        val minus18 = SimpleTimeZone(-64800000, "Synthetic-18")
        assertEquals(CookCompletionRecordTime.Recorded("2026-12-25 19:30 +1800"), read(zone = plus18))
        assertEquals(CookCompletionRecordTime.Recorded("2026-12-24 07:30 -1800"), read(zone = minus18))
        assertEquals(CookCompletionRecordTime.Recorded("2026-12-24 22:00 -0330"),
            read(zone = SimpleTimeZone(-12600000, "Synthetic-0330")))
        for (millis in listOf(1, -1, 90000, -90000, 64860000, -64860000)) {
            assertEquals(CookCompletionRecordTime.Unavailable,
                read(zone = SimpleTimeZone(millis, "Synthetic invalid offset")))
        }
    }

    @Test fun repeatedDaylightSavingLocalTimeHasDifferentNumericOffsets() {
        val la = TimeZone.getTimeZone("America/Los_Angeles")
        assertEquals(CookCompletionRecordTime.Recorded("2026-11-01 01:30 -0700"),
            at(epoch("2026-11-01T08:30:00Z"), la))
        assertEquals(CookCompletionRecordTime.Recorded("2026-11-01 01:30 -0800"),
            at(epoch("2026-11-01T09:30:00Z"), la))
    }

    @Test fun displayZoneCrossesDayAndYearWithoutChangingStoredInstant() {
        val instant = epoch("2027-01-01T02:20:00Z")
        val minus8 = SimpleTimeZone(-28800000, "Synthetic-08")
        assertEquals(CookCompletionRecordTime.Recorded("2027-01-01 02:20 +0000"), at(instant, utc))
        assertEquals(CookCompletionRecordTime.Recorded("2026-12-31 18:20 -0800"), at(instant, minus8))
        assertEquals(CookCompletionRecordTime.Recorded("9999-12-31 23:59 +0000"), at(253402300799999L, utc))
        assertEquals(CookCompletionRecordTime.Unavailable,
            at(253402300799999L, SimpleTimeZone(60000, "Synthetic+1minute")))
    }

    @Test fun bilingualLabelsNeverImplyPhysicalCompletionAndUnavailableDoesNotShowTime() {
        val zh: (String, String) -> String = { cn, _ -> cn }
        val en: (String, String) -> String = { _, english -> english }
        val timestamp = "2026-12-25 01:30 +0000"
        assertEquals(CookCompletionRecordText("记录的完成时间（设备时区）", timestamp),
            cookCompletionRecordText(read(), zh))
        assertEquals(CookCompletionRecordText("Recorded completion (device time zone)", timestamp),
            cookCompletionRecordText(read(), en))
        assertEquals(CookCompletionRecordText("记录完成时间无法确认", null),
            cookCompletionRecordText(CookCompletionRecordTime.Unavailable, zh))
        assertEquals(CookCompletionRecordText("Recorded completion time unavailable", null),
            cookCompletionRecordText(CookCompletionRecordTime.Unavailable, en))
        assertNull(cookCompletionRecordText(CookCompletionRecordTime.NotShown, en))
    }
}
