package com.classflow.timetable.sync

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.classflow.timetable.data.local.SztuAccountStore
import com.classflow.timetable.domain.sync.AutoSyncSchedule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.ZonedDateTime
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 每周日中午的那一枪。
 *
 * 用 AlarmManager 而不是纯 WorkManager 周期任务：周期任务只能表达"每 N 天"，
 * 表达不了"每周日 12:00"，而调课通知是跟着周走的。闹钟只负责**叫醒**，
 * 真正联网的活在 [AutoSyncWorker] 里 —— 闹钟被厂商后台策略掐掉时，
 * 打开 App 还有一层补跑（见 [AutoSyncBootstrap]）。
 */
object AutoSyncScheduler {

    private const val REQUEST_CODE = 0x5359_0001
    private const val TAG = "ClassFlowSync"

    /** 闹钟不要求精确：周日下午早一小时晚一小时都不影响什么，别为此要精确闹钟权限。 */
    private const val WINDOW_MILLIS = 60L * 60L * 1000L

    /** 幂等：重复调用只是把同一个闹钟换成新的触发时间。 */
    fun ensureScheduled(context: Context) {
        val app = context.applicationContext
        val manager = app.getSystemService(AlarmManager::class.java) ?: return
        val triggerAt = AutoSyncSchedule.nextTriggerAt(ZonedDateTime.now())
            .toInstant().toEpochMilli()

        runCatching {
            manager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAt,
                pendingIntent(app),
            )
        }
    }

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, AutoSyncTickReceiver::class.java).apply {
            action = AutoSyncTickReceiver.ACTION_WEEKLY_SYNC
        }
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    internal fun log(message: String) = Log.i(TAG, message)
}

/** 闹钟到点：先排下一周（闹钟是一次性的），再让 Worker 去干活。 */
class AutoSyncTickReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        AutoSyncScheduler.log("weekly tick received")
        AutoSyncScheduler.ensureScheduled(context)
        AutoSyncWorker.enqueue(context)
    }

    companion object {
        const val ACTION_WEEKLY_SYNC = "com.classflow.timetable.action.WEEKLY_SYNC"
    }
}

/**
 * 打开 App 时的补跑。
 *
 * 为什么需要它：小米/华为/OPPO 的后台策略会把定期闹钟直接掐掉，
 * 而"每周自动更新"这件事被掐掉时用户是不会知道的 —— 直到某天走错教室。
 * 所以再加一层：**只要最近那个周日中午已经过去，而这周还没同步过，就补一次。**
 * 这样即使闹钟从没响过，用户每周至少打开一次 App 也能拿到新课表。
 */
@Singleton
class AutoSyncBootstrap @Inject constructor(
    private val accountStore: SztuAccountStore,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start(context: Context) {
        val app = context.applicationContext
        AutoSyncScheduler.ensureScheduled(app)

        scope.launch {
            runCatching {
                // 没登录过就别排活了，省得每周空跑一次网络
                if (accountStore.currentUsername().isBlank()) {
                    AutoSyncScheduler.log("catch-up skip: not logged in")
                    return@runCatching
                }
                val due = AutoSyncSchedule.isDue(
                    now = ZonedDateTime.now(),
                    lastSyncAtMillis = accountStore.lastAutoSyncAt(),
                )
                if (!due) return@runCatching
                AutoSyncScheduler.log("catch-up enqueue (missed weekly tick)")
                AutoSyncWorker.enqueue(app)
            }
        }
    }

    /*
     * 这里以前还有一个 syncNow()：直接往 WorkManager 丢一个任务。
     * 1.0.9 删掉了 —— 设置页的「立即检查更新」改成在页面里直接跑，
     * 结果能立刻写回界面。留两条"手动同步"的路，只会让人再遇到一次
     * "点了没反应"的静默失败。
     */
}
