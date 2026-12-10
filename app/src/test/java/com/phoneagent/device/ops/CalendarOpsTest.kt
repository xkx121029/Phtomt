package com.phoneagent.device.ops

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/** 日历写入前的区间校验；不访问真实 Provider。 */
class CalendarOpsTest {

    @Test
    fun `结束时间早于开始时间时拒绝写入且不执行insert`() = runTest {
        val commands = mutableListOf<String>()
        val ops = CalendarOps(
            shell = { command ->
                commands += command
                "ok"
            },
            channelAdvice = { "" },
        )

        val result = ops.run(
            "create",
            mapOf(
                "title" to "测试日程",
                "start" to "2026-12-05 23:00",
                "end" to "2026-12-05 22:00",
            ),
        )

        assertTrue("反向时间区间应失败：$result", result is OpsResult.Fail)
        assertTrue(commands.none { it.startsWith("content insert") })
    }

    private fun timestamp(hour: Int, minute: Int): Long =
        Calendar.getInstance().apply {
            clear()
            set(2026, Calendar.DECEMBER, 5, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    @Test
    fun `只改结束时间为同日更早时刻时按最终区间拒绝`() = runTest {
        val commands = mutableListOf<String>()
        val start = timestamp(23, 0)
        val end = timestamp(23, 30)
        val ops = CalendarOps(
            shell = { command ->
                commands += command
                when {
                    command.startsWith("content query") ->
                        "Row: 0 _id=10, dtstart=$start, dtend=$end"
                    else -> "1 row updated"
                }
            },
            channelAdvice = { "" },
        )

        val result = ops.run("update", mapOf("event_id" to "10", "end" to "22:00"))

        assertTrue("旧 start=23:00 + 新 end=22:00 必须拒绝：$result", result is OpsResult.Fail)
        assertTrue(commands.none { it.startsWith("content update") })
    }

    @Test
    fun `只改开始时间晚于原结束时间时按最终区间拒绝`() = runTest {
        val commands = mutableListOf<String>()
        val start = timestamp(9, 0)
        val end = timestamp(10, 0)
        val ops = CalendarOps(
            shell = { command ->
                commands += command
                when {
                    command.startsWith("content query") ->
                        "Row: 0 _id=10, dtstart=$start, dtend=$end"
                    else -> "1 row updated"
                }
            },
            channelAdvice = { "" },
        )

        val result = ops.run("update", mapOf("event_id" to "10", "start" to "2026-12-05 11:00"))

        assertTrue("新 start=11:00 + 旧 end=10:00 必须拒绝：$result", result is OpsResult.Fail)
        assertTrue(commands.none { it.startsWith("content update") })
    }

    @Test
    fun `跨天的仅时分结束时间会写入次日时间戳`() = runTest {
        val commands = mutableListOf<String>()
        val start = CalendarTimeParser().parseTime("2026-12-05 23:00")!!
        val expectedEnd = CalendarTimeParser().parseEndTime("01:00", start)!!
        val ops = CalendarOps(
            shell = { command ->
                commands += command
                when {
                    command.startsWith("content insert") -> "Row: 0 _id=1"
                    command.startsWith("content query") ->
                        "Row: 0 _id=1, title=测试, dtstart=$start, dtend=$expectedEnd"
                    else -> null
                }
            },
            channelAdvice = { "" },
        )

        val result = ops.run(
            "create",
            mapOf("title" to "测试", "start" to "2026-12-05 23:00", "end" to "01:00"),
        )

        assertTrue("跨天结束时间应允许创建并回查：$result", result is OpsResult.Ok)
        val insert = commands.single { it.startsWith("content insert") }
        assertTrue(insert.contains("dtend:l:$expectedEnd"))
        assertEquals(start + 2 * 60 * 60_000L, expectedEnd)
    }
}
