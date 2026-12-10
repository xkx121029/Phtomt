package com.phoneagent.device.ops

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

/** 闹钟写后回查必须命中同一行、同一字段值，不能靠跨记录的子串拼接判断。 */
class AlarmOpsTest {

    private fun opsWithQuery(vararg rows: String): AlarmOps = AlarmOps { command ->
        if (command.startsWith("content query")) rows.joinToString("\n")
        else "1 row deleted"
    }

    private suspend fun delete(ops: AlarmOps): OpsResult =
        ops.run("delete", mapOf("hour" to "7", "minute" to "3"))

    @Test
    fun `不会把7点30分误判成7点03分`() = runTest {
        val result = delete(opsWithQuery("Row: 0 _id=1, hour=7, minutes=30, enabled=1"))

        assertTrue("目标已删除，相似时间不应导致误报：$result", result is OpsResult.Ok)
    }

    @Test
    fun `小时和分钟必须来自同一条记录`() = runTest {
        val result = delete(
            opsWithQuery(
                "Row: 0 _id=1, hour=7, minutes=30, enabled=1",
                "Row: 1 _id=2, hour=8, minutes=3, enabled=1",
            ),
        )

        assertTrue("两条不同记录不能拼成目标闹钟：$result", result is OpsResult.Ok)
    }

    @Test
    fun `启用回查只读取目标行的enabled字段`() = runTest {
        val ops = opsWithQuery(
            "Row: 0 _id=1, hour=7, minutes=3, enabled=0",
            "Row: 1 _id=2, hour=8, minutes=30, enabled=1",
        )

        val result = ops.run("enable", mapOf("hour" to "7", "minute" to "3", "enable" to "true"))

        assertTrue("目标行 enabled=0，不能因其他行 enabled=1 误报成功：$result", result is OpsResult.Fail)
    }

    private suspend fun updateTime(ops: AlarmOps): OpsResult =
        ops.run(
            "update",
            mapOf("hour" to "7", "minute" to "3", "new_hour" to "8", "new_minute" to "15"),
        )

    @Test
    fun `改时间后旧记录仍在时不能只凭新时间存在就报成功`() = runTest {
        val ops = opsWithQuery(
            "Row: 0 _id=1, hour=7, minutes=3, enabled=1",
            "Row: 1 _id=2, hour=8, minutes=15, enabled=1",
        )

        val result = updateTime(ops)

        assertTrue("旧时间仍存在，可能是另一条同时间闹钟：$result", result is OpsResult.Fail)
        assertTrue((result as OpsResult.Fail).dispatched)
    }

    @Test
    fun `改时间后旧记录消失且新记录存在才确认成功`() = runTest {
        val ops = opsWithQuery("Row: 0 _id=1, hour=8, minutes=15, enabled=1")

        val result = updateTime(ops)

        assertTrue(result is OpsResult.Ok)
    }

    @Test
    fun `删除后回查失败不能误报为已删除`() = runTest {
        var queryCount = 0
        val ops = AlarmOps { command ->
            when {
                !command.startsWith("content query") -> "1 row deleted"
                queryCount++ == 0 -> "Row: 0 _id=1, hour=8, minutes=0, enabled=1"
                else -> "Error: provider unavailable"
            }
        }

        val result = delete(ops)

        assertTrue("回查失败属于已下发未确认，不是删除成功：$result", result is OpsResult.Fail)
        assertTrue((result as OpsResult.Fail).dispatched)
    }

    @Test
    fun `目标行落在2000字符之后仍能参与回查`() = runTest {
        val padding = "x".repeat(2_500)
        val result = delete(
            opsWithQuery(
                "Row: 0 _id=1, hour=8, minutes=0, label=$padding",
                "Row: 1 _id=2, hour=7, minutes=3, enabled=1",
            ),
        )

        assertTrue("回查不能先截断输出再判断目标是否存在：$result", result is OpsResult.Fail)
        assertTrue((result as OpsResult.Fail).dispatched)
    }

    @Test
    fun `同一行存在精确目标时仍如实报未确认`() = runTest {
        val result = delete(
            opsWithQuery(
                "Row: 0 _id=1, hour=7, minutes=30, enabled=1",
                "Row: 1 _id=2, hour=7, minutes=3, enabled=1",
            ),
        )

        assertTrue("精确匹配的目标仍存在时不能报删除成功：$result", result is OpsResult.Fail)
        assertTrue((result as OpsResult.Fail).dispatched)
    }
}
