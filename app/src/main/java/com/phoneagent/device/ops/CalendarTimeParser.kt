@file:Suppress("MagicNumber")

package com.phoneagent.device.ops

import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 日历时间解析，只负责把模型给出的文本转成本地毫秒时间戳。
 *
 * 完整日期尊重用户写出的年份；缺少年份的 `MM-dd` / `M月d日` 不能直接交给
 * [SimpleDateFormat]——它会默认补 1970。无年份日期按最近的未来日期处理，
 * 仅时分则按今天/明天处理。非法月日严格拒绝，不做宽松进位。
 */
internal class CalendarTimeParser(
    private val now: () -> Long = System::currentTimeMillis,
) {

    fun parseTime(raw: String): Long? {
        val text = raw.trim()
        text.toLongOrNull()?.let { return it }
        val nowMs = now()
        val fullDate = FULL_DATE_PATTERNS.firstNotNullOfOrNull { pattern ->
            runCatching {
                val position = ParsePosition(0)
                val parsed = SimpleDateFormat(pattern, Locale.getDefault())
                    .apply { isLenient = false }
                    .parse(text, position)
                parsed?.takeIf { position.index == text.length }?.time
            }.getOrNull()
        }
        return fullDate ?: parseShortDate(text, nowMs) ?: parseTimeOfDay(text, nowMs)
    }

    /**
     * 解析结束时间。仅 `HH:mm` 时以开始时间所在日期为锚，而不是以“现在”为锚：
     * 例如开始 23:00、结束 01:00，应落到次日 01:00。显式日期/时间戳仍走 [parseTime]。
     */
    fun parseEndTime(raw: String, startMs: Long, rolloverIfNotLater: Boolean = true): Long? {
        val text = raw.trim()
        return if (isTimeOfDay(text)) {
            parseTimeOfDay(text, startMs, rolloverIfNotLater)
        } else {
            parseTime(text)
        }
    }

    /** 是否只有 `HH:mm`；这种结束时间需要开始时间作为日期锚点。 */
    fun isTimeOfDay(raw: String): Boolean = TIME_OF_DAY_PATTERN.matches(raw.trim())

    /** 解析 `MM-dd [HH:mm]` / `M月d日 [HH:mm]`，并补最近的未来年份。 */
    private fun parseShortDate(text: String, nowMs: Long): Long? {
        val match = SHORT_DATE_PATTERNS.firstNotNullOfOrNull { it.matchEntire(text) }
        val month = match?.groupValues?.get(1)?.toIntOrNull()
        val day = match?.groupValues?.get(2)?.toIntOrNull()
        if (match == null || month == null || day == null) return null
        val hasTime = match.groupValues[3].isNotEmpty()
        val hour = match.groupValues[3].toIntOrNull() ?: 0
        val minute = match.groupValues[4].toIntOrNull() ?: 0
        val today = Calendar.getInstance().apply { timeInMillis = nowMs }
        val startOfToday = Calendar.getInstance().apply {
            clear()
            set(today.get(Calendar.YEAR), today.get(Calendar.MONTH), today.get(Calendar.DAY_OF_MONTH))
        }.timeInMillis
        val currentYear = today.get(Calendar.YEAR)
        // 闰年 2 月 29 日可能要多找几年；普通日期在当前年或下一年必有一个可解析。
        return (0..MAX_YEAR_LOOKAHEAD).firstNotNullOfOrNull { yearOffset ->
            val candidate = calendarAt(currentYear + yearOffset, month, day, hour, minute)
            val isFuture = candidate != null && if (hasTime) candidate > nowMs else candidate >= startOfToday
            candidate?.takeIf { isFuture }
        }
    }

    /** 解析 `HH:mm`，保留当天日期；时刻已过则顺延一天。 */
    private fun parseTimeOfDay(text: String, nowMs: Long, rolloverIfNotLater: Boolean = true): Long? {
        val match = TIME_OF_DAY_PATTERN.matchEntire(text)
        val hour = match?.groupValues?.get(1)?.toIntOrNull()
        val minute = match?.groupValues?.get(2)?.toIntOrNull()
        if (match == null || hour == null || minute == null) return null
        val today = Calendar.getInstance().apply { timeInMillis = nowMs }
        return calendarAt(
            today.get(Calendar.YEAR),
            today.get(Calendar.MONTH) + 1,
            today.get(Calendar.DAY_OF_MONTH),
            hour,
            minute,
        )?.let { candidate ->
            if (candidate > nowMs || !rolloverIfNotLater) {
                candidate
            } else {
                Calendar.getInstance().apply {
                    timeInMillis = candidate
                    add(Calendar.DAY_OF_YEAR, 1)
                }.timeInMillis
            }
        }
    }

    /** 严格构造本地时间；非法月日（如 2 月 30 日）返回 null，不做宽松进位。 */
    private fun calendarAt(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long? =
        runCatching {
            Calendar.getInstance().apply {
                isLenient = false
                clear()
                set(year, month - 1, day, hour, minute, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }.getOrNull()

    private companion object {
        private val FULL_DATE_PATTERNS = listOf(
            "yyyy-MM-dd HH:mm:ss",
            "yyyy-MM-dd HH:mm",
            "yyyy-MM-dd",
        )

        /** 无年份月日的两种常见写法；第 3/4 组是可选时分。 */
        private val SHORT_DATE_PATTERNS = listOf(
            Regex("""(\d{1,2})-(\d{1,2})(?:\s+(\d{1,2}):(\d{2}))?"""),
            Regex("""(\d{1,2})月(\d{1,2})日(?:\s+(\d{1,2}):(\d{2}))?"""),
        )
        private val TIME_OF_DAY_PATTERN = Regex("""(\d{1,2}):(\d{2})""")
        private const val MAX_YEAR_LOOKAHEAD = 8
    }
}
