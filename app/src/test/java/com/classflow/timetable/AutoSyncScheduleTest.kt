package com.classflow.timetable

import com.classflow.timetable.domain.sync.AutoSyncSchedule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 「每周日中午自动同步」的时间规则。
 *
 * 这组用例值得写，是因为这类时间逻辑的错误没法靠"跑一次看看"发现：
 * 错一天就得等一周才知道，而错的那一周恰好是调课的那一周。
 */
class AutoSyncScheduleTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun at(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int = 0,
    ): ZonedDateTime = ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone)

    @Test
    fun `今天是周日 还没到中午 就是今天中午`() {
        // 2026-11-29 是周日
        val now = at(2026, 11, 29, 11, 0)
        assertEquals(DayOfWeek.SUNDAY, now.dayOfWeek)
        assertEquals(at(2026, 11, 29, 12), AutoSyncSchedule.nextTriggerAt(now))
    }

    @Test
    fun `周日中午已过 就排到下周日`() {
        val now = at(2026, 11, 29, 13, 0)
        assertEquals(at(2026, 12, 6, 12), AutoSyncSchedule.nextTriggerAt(now))
    }

    @Test
    fun `周三算出来的下一次是本周日中午`() {
        val now = at(2026, 11, 25, 9, 0)
        assertEquals(DayOfWeek.WEDNESDAY, now.dayOfWeek)
        assertEquals(at(2026, 11, 29, 12), AutoSyncSchedule.nextTriggerAt(now))
    }

    @Test
    fun `周一算出来的下一次是六天后`() {
        val now = at(2026, 11, 30, 8, 0)
        assertEquals(DayOfWeek.MONDAY, now.dayOfWeek)
        assertEquals(at(2026, 12, 6, 12), AutoSyncSchedule.nextTriggerAt(now))
    }

    @Test
    fun `周日中午刚过 但还没同步过 应该补跑`() {
        val now = at(2026, 11, 29, 12, 30)
        val lastSync = at(2026, 11, 22, 12, 3).toInstant().toEpochMilli() // 上周日跑过
        assertTrue(AutoSyncSchedule.isDue(now, lastSync))
    }

    @Test
    fun `这周日已经同步过 就不该再跑`() {
        val now = at(2026, 11, 29, 18, 0)
        val lastSync = at(2026, 11, 29, 12, 3).toInstant().toEpochMilli()
        assertFalse(AutoSyncSchedule.isDue(now, lastSync))
    }

    @Test
    fun `整周没打开过 App 周中打开时补一次`() {
        // 12-02 周三打开，上次同步还是 11-22 那次 ——
        // 说明 11-29（周日）那一枪被系统掐掉了，现在要补
        val now = at(2026, 12, 2, 20, 0)
        val lastSync = at(2026, 11, 22, 12, 3).toInstant().toEpochMilli()
        assertTrue(AutoSyncSchedule.isDue(now, lastSync))
    }

    @Test
    fun `本周日已经同步过 周中打开不该再跑一次`() {
        val now = at(2026, 12, 2, 20, 0)
        val lastSync = at(2026, 11, 29, 12, 3).toInstant().toEpochMilli()
        assertFalse(AutoSyncSchedule.isDue(now, lastSync))
    }

    @Test
    fun `周六还没到周日 上周日已经同步过 就不跑`() {
        val now = at(2026, 12, 5, 15, 0)
        val lastSync = at(2026, 11, 29, 12, 3).toInstant().toEpochMilli()
        assertFalse(AutoSyncSchedule.isDue(now, lastSync))
    }

    @Test
    fun `从没同步过 任何时刻都该跑一次`() {
        assertTrue(AutoSyncSchedule.isDue(at(2026, 11, 25, 10, 0), 0L))
    }
}
