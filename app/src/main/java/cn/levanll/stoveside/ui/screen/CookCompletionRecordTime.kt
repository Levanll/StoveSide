package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

internal sealed interface CookCompletionRecordTime {
    data object NotShown : CookCompletionRecordTime
    data object Unavailable : CookCompletionRecordTime
    data class Recorded(val localTimestamp: String) : CookCompletionRecordTime
}

internal data class CookCompletionRecordText(val label: String, val timestamp: String?)

/** A recorded completion belongs only to a coherent terminal session snapshot. */
internal fun cookCompletionRecordTime(
    cook: Cook,
    steps: List<CookStep>,
    zone: TimeZone?,
): CookCompletionRecordTime {
    if (cook.status != "done" || cook.id <= 0L || cook.recipeId <= 0L || steps.isEmpty()) {
        return CookCompletionRecordTime.NotShown
    }
    val rowIds = HashSet<Long>()
    val templateStepIds = HashSet<Long>()
    val orderNumbers = HashSet<Int>()
    if (steps.any {
            it.cookId != cook.id || it.id <= 0L || it.stepId <= 0L || it.orderNo < 0 ||
                (it.status != "done" && it.status != "skipped") ||
                !rowIds.add(it.id) || !templateStepIds.add(it.stepId) || !orderNumbers.add(it.orderNo)
        }
    ) return CookCompletionRecordTime.NotShown

    val finished = cook.finishedAt ?: return CookCompletionRecordTime.Unavailable
    if (zone == null) return CookCompletionRecordTime.Unavailable
    // No fallback to another timestamp or to the current time. A backwards
    // wall-clock change is not something this record can resolve.
    if (cook.createdAt <= 0L || finished < cook.createdAt || finished > 253402300799999L) {
        return CookCompletionRecordTime.Unavailable
    }

    return try {
        // Explicit device display zone, not a claim about the original zone.
        val displayZone = zone.clone() as TimeZone
        val offsetMs = displayZone.getOffset(finished).toLong()
        if (offsetMs !in -64800000L..64800000L || offsetMs % 60000L != 0L) {
            return CookCompletionRecordTime.Unavailable
        }
        val calendar = GregorianCalendar(displayZone, Locale.ROOT).apply {
            isLenient = false
            timeInMillis = finished
        }
        val year = calendar.get(Calendar.YEAR)
        val observedOffset = calendar.get(Calendar.ZONE_OFFSET).toLong() +
            calendar.get(Calendar.DST_OFFSET).toLong()
        if (calendar.get(Calendar.ERA) != GregorianCalendar.AD || year !in 1..9999 ||
            calendar.timeInMillis != finished || observedOffset != offsetMs
        ) {
            return CookCompletionRecordTime.Unavailable
        }

        val offsetMinutes = offsetMs / 60000L
        val absoluteMinutes = kotlin.math.abs(offsetMinutes)
        val text = String.format(
            Locale.ROOT,
            "%04d-%02d-%02d %02d:%02d %s%02d%02d",
            year, calendar.get(Calendar.MONTH) + 1, calendar.get(Calendar.DAY_OF_MONTH),
            calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE),
            if (offsetMinutes < 0L) "-" else "+", absoluteMinutes / 60L, absoluteMinutes % 60L,
        )
        if (!text.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2} [+-][0-9]{4}"))) {
            CookCompletionRecordTime.Unavailable
        } else CookCompletionRecordTime.Recorded(text)
    } catch (_: RuntimeException) {
        CookCompletionRecordTime.Unavailable
    }
}

internal fun cookCompletionRecordText(
    record: CookCompletionRecordTime,
    translate: (String, String) -> String,
): CookCompletionRecordText? = when (record) {
    CookCompletionRecordTime.NotShown -> null
    CookCompletionRecordTime.Unavailable -> CookCompletionRecordText(
        translate("记录完成时间无法确认", "Recorded completion time unavailable"),
        null,
    )
    is CookCompletionRecordTime.Recorded -> CookCompletionRecordText(
        translate("记录的完成时间（设备时区）", "Recorded completion (device time zone)"),
        record.localTimestamp,
    )
}
