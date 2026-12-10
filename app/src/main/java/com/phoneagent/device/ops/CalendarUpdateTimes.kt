package com.phoneagent.device.ops

/** 日历更新的最终区间；时间错误放在 [error]，由调用方转成失败结果。 */
internal data class CalendarUpdateTimes(
    val startMs: Long? = null,
    val endMs: Long? = null,
    val error: String? = null,
)

/**
 * 解析日历更新参数，并按“修改后的最终 start/end”校验区间。
 *
 * 只改一端时必须从当前事件补齐另一端，不能只比较两个新值。
 * 仅时分的 end 在更新场景不自动跨天，避免把短时事件误改成近 24 小时；
 * 需要跨天时调用方应提供完整日期。
 */
internal class CalendarUpdateTimesResolver(
    private val parser: CalendarTimeParser,
    private val findCurrent: suspend (String) -> String?,
) {

    // 各参数错误需要紧邻具体原因返回，统一装成错误结果反而增加分支。
    @Suppress("ReturnCount")
    suspend fun resolve(id: String, args: Map<String, String>): CalendarUpdateTimes {
        val startText = args["start"]?.trim()?.takeIf { it.isNotEmpty() }
        val endText = args["end"]?.trim()?.takeIf { it.isNotEmpty() }
        val newStart = startText?.let { parser.parseTime(it) }
        if (startText != null && newStart == null) {
            return failure("读不懂 start=$startText；请写成「YYYY-MM-DD HH:mm」")
        }

        val current = if ((newStart == null) != (endText == null)) findCurrent(id) else null
        val currentStart = current?.let { field(it, "dtstart") }
        val timeOnlyEnd = endText != null && parser.isTimeOfDay(endText)
        if (timeOnlyEnd && newStart == null) {
            if (currentStart == null) {
                return failure("无法回查当前事件开始时间，不能推断 end 的日期；请同时给出完整 start 和 end")
            }
        }

        val newEnd = parseEnd(endText, newStart, currentStart)
        if (endText != null && newEnd == null) {
            return failure("读不懂 end=$endText；请写成「YYYY-MM-DD HH:mm」")
        }
        return validate(newStart, newEnd, current)
    }

    @Suppress("ReturnCount")
    private fun parseEnd(endText: String?, newStart: Long?, currentStart: Long?): Long? {
        if (endText == null) return null
        if (!parser.isTimeOfDay(endText)) return parser.parseTime(endText)
        val anchor = newStart ?: currentStart ?: return null
        return parser.parseEndTime(endText, anchor, rolloverIfNotLater = false)
    }

    private fun validate(newStart: Long?, newEnd: Long?, current: String?): CalendarUpdateTimes {
        if (newStart == null && newEnd == null) return CalendarUpdateTimes()
        val finalStart = newStart ?: current?.let { field(it, "dtstart") }
        val finalEnd = newEnd ?: current?.let { field(it, "dtend") }
        return when {
            finalStart == null || finalEnd == null ->
                failure("无法回查当前事件的完整开始/结束时间，不能安全校验修改后的区间；请同时给出 start 和 end")

            finalEnd <= finalStart ->
                failure("修改后的结束时间必须晚于开始时间；跨天的仅时分结束时间会自动算到次日")

            else -> CalendarUpdateTimes(startMs = newStart, endMs = newEnd)
        }
    }

    private fun failure(message: String) = CalendarUpdateTimes(error = message)

    private fun field(row: String, name: String): Long? =
        Regex("""(?:^|[,\s])${Regex.escape(name)}=(\d+)(?=,|\s|$)""")
            .find(row)
            ?.groupValues
            ?.get(1)
            ?.toLongOrNull()
}
