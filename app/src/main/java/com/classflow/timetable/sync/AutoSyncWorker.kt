package com.classflow.timetable.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import android.util.Log
import androidx.work.ListenableWorker.Result as WorkResult
import com.classflow.timetable.domain.usecase.AutoSyncUseCase
import com.classflow.timetable.reminder.NotificationHelper
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit

/**
 * 真正联网的那一步。
 *
 * 放在 Worker 里而不是广播里直接干，是因为三件事广播给不了：
 * 1. **网络约束** —— 没网时等着，来网了自己跑，不用用户再等一周；
 * 2. **进程被回收也无所谓** —— WorkManager 有落盘的任务记录，重开机会接着做；
 * 3. **失败重试** —— 教务抽风一次不至于让这周白过。
 *
 * 依赖用 EntryPoint 取，而不是引入 hilt-work：
 * 这个 App 只有这一个 Worker，为它配 HiltWorkerFactory 要改 Application 里的
 * WorkManager 配置，改动面比收益大。
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface AutoSyncEntryPoint {
    fun autoSync(): AutoSyncUseCase
}

class AutoSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): WorkResult {
        val useCase = EntryPointAccessors
            .fromApplication(applicationContext, AutoSyncEntryPoint::class.java)
            .autoSync()

        val result = useCase()
        // 后台任务最难排查的地方就是"它到底跑没跑"。
        // 一行日志，`adb logcat -s ClassFlowSync` 就能回答。
        Log.i(TAG, "auto sync -> $result")

        return when (result) {
            AutoSyncUseCase.Result.Skipped,
            AutoSyncUseCase.Result.Empty,
            -> WorkResult.success()

            is AutoSyncUseCase.Result.NeedsLogin -> {
                // 这是唯一需要人来的情况，必须说出来，否则"每周自动更新"就悄悄失效了
                NotificationHelper.notifySyncNeedsLogin(applicationContext, result.message)
                WorkResult.success()
            }

            is AutoSyncUseCase.Result.Updated -> {
                notifyIfChanged(result)
                WorkResult.success()
            }

            is AutoSyncUseCase.Result.Failed -> {
                // 网络抖动、教务 502 之类，退避重试几次；还不行就等下周
                if (runAttemptCount < MAX_ATTEMPTS) WorkResult.retry() else WorkResult.success()
            }
        }
    }

    /**
     * 只在真的变了的时候通知。
     *
     * 「每周日提醒你一次已同步」等于训练用户忽略通知 —— 等到真调课那次反而不看了。
     */
    private fun notifyIfChanged(result: AutoSyncUseCase.Result.Updated) {
        val o = result.outcome
        val changed = o.insertedCourses + o.updatedCourses + o.removedSessions > 0
        if (!changed) return

        val parts = buildList {
            if (o.insertedCourses > 0) add("新增 ${o.insertedCourses} 门")
            if (o.removedSessions > 0) add("改掉 ${o.removedSessions} 个时段")
            if (o.repairedSessions > 0) add("补上 ${o.repairedSessions} 个教室")
            if (o.updatedCourses > 0) add("更新 ${o.updatedCourses} 门")
        }
        NotificationHelper.notifyCourseUpdated(
            context = applicationContext,
            title = "课表有变动 · ${result.semesterName}",
            body = parts.joinToString("，") + "。点开看一眼，别走错教室。",
        )
    }

    companion object {
        private const val TAG = "ClassFlowSync"
        private const val MAX_ATTEMPTS = 3
        private const val WORK_NAME = "weekly_timetable_sync"

        /**
         * 排一次同步。KEEP：已经在队列里就不重复加。
         *
         * 闹钟、App 启动补跑、设置页的「立即同步」三条路都会调这里，
         * 用同一个唯一名字就不会因为同时触发而跑三遍。
         */
        fun enqueue(context: Context, replace: Boolean = false) {
            val request = OneTimeWorkRequestBuilder<AutoSyncWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
                .build()

            runCatching {
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    WORK_NAME,
                    if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                    request,
                )
            }
        }
    }
}
