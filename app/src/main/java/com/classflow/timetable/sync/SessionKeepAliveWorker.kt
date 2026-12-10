package com.classflow.timetable.sync

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.ListenableWorker.Result as WorkResult
import com.classflow.timetable.domain.usecase.SztuKeepAlive
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.time.LocalTime
import java.util.concurrent.TimeUnit

@EntryPoint
@InstallIn(SingletonComponent::class)
interface KeepAliveEntryPoint {
    fun keepAlive(): SztuKeepAlive
}

/**
 * 后台保活。
 *
 * 周期取 20 分钟：正方默认的会话超时通常是半小时级别，20 分钟探一次就够续上，
 * 又不会把手机的唤醒次数堆得太高（WorkManager 的周期下限本身就是 15 分钟）。
 *
 * 夜里（0–7 点）直接跳过：这时候人不会用 App，为了保一个用不上的会话把网络叫醒不划算。
 * 代价是第二天早上第一次打开会掉线一次 —— 那时候一条静默续期通常也能接上。
 */
class SessionKeepAliveWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): WorkResult {
        if (LocalTime.now().hour in 0..6) return WorkResult.success()

        val keepAlive = EntryPointAccessors
            .fromApplication(applicationContext, KeepAliveEntryPoint::class.java)
            .keepAlive()

        val outcome = keepAlive.run()
        Log.i(TAG, "session keep alive -> $outcome")
        // 掉线不是"任务失败"：重试也不会自己好，等用户下次打开 App 时再说。
        return WorkResult.success()
    }

    companion object {
        private const val TAG = "ClassFlowSync"
    }
}

object SessionKeepAliveScheduler {

    private const val WORK_NAME = "sztu_session_keep_alive"

    /** 幂等：开就保证有、关就撤掉。 */
    fun sync(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        runCatching {
            val manager = WorkManager.getInstance(app)
            if (!enabled) {
                manager.cancelUniqueWork(WORK_NAME)
                return@runCatching
            }
            val request = PeriodicWorkRequestBuilder<SessionKeepAliveWorker>(
                20, TimeUnit.MINUTES,
            )
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .build()
            // KEEP：已经在跑就别每个前台都重置计时，否则永远等不到第一次执行
            manager.enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }
}
