package com.classflow.timetable.domain.sync

import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

/**
 * 「每周日自动同步」的时间规则。
 *
 * 抽成纯函数是因为这里最容易出现"看起来对、实际跑偏"的 bug：
 * 周日当天到底该不该算下一次、闹钟延迟到周一之后要不要补跑，
 * 用两个断言就能钉死，比在真机上等一周强。
 *
 * 为什么是周日中午 12:00，不是凌晨：
 * 调课通知是教务处白天发的，凌晨跑等于拿到上一版；太晚又赶不上周一早上第一节。
 * 中午这一枪既能吃到"周五周六临时改"的那批，又给学生留了半天空看。
 */
object AutoSyncSchedule {

    val TRIGGER_TIME: LocalTime = LocalTime.of(12, 0)

    /**
     * 下一次该跑的时刻。
     *
     * - 今天就是周日且还没到 12:00 → 今天 12:00
     * - 今天就是周日且已经过了 → 下周日 12:00
     * - 其他日子 → 最近的那个周日 12:00
     */
    fun nextTriggerAt(now: ZonedDateTime): ZonedDateTime {
        val todayNoon = now.toLocalDate().atTime(TRIGGER_TIME).atZone(now.zone)
        val thisSundayNoon = if (now.dayOfWeek == DayOfWeek.SUNDAY) {
            todayNoon
        } else {
            now.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY))
                .toLocalDate().atTime(TRIGGER_TIME).atZone(now.zone)
        }
        return if (thisSundayNoon.isAfter(now)) thisSundayNoon else thisSundayNoon.plusWeeks(1)
    }

    /**
     * 现在是否该补跑一次。
     *
     * 判据不是"现在恰好是周日中午"——AlarmManager 在 Doze 里可能晚几小时，
     * 用户也可能整周都没打开 App。真正的问题是：
     * **最近那个周日 12:00 之后，有没有跑过一次？** 没跑就该跑。
     */
    fun isDue(now: ZonedDateTime, lastSyncAtMillis: Long): Boolean {
        val lastDeadline = latestTriggerAt(now)
        return lastSyncAtMillis < lastDeadline.toInstant().toEpochMilli()
    }

    /** 已经过去的最近一个周日 12:00（今天还没到 12:00 就是上周那个）。 */
    fun latestTriggerAt(now: ZonedDateTime): ZonedDateTime =
        nextTriggerAt(now).minusWeeks(1)
}
