package com.classflow.timetable.domain.usecase

import com.classflow.timetable.data.local.SztuAccountStore
import com.classflow.timetable.data.remote.sztu.SztuAuthClient
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 让学校那边"记得你还登着"。
 *
 * 为什么会掉线：正方教务的 JSESSIONID 是标准的 servlet 会话，**几十分钟不点就过期**。
 * 学校并不关心你是不是"上周刚登过"—— 它就是按最后一次访问时间算的。
 * 所以「App 每次都让我重新登录」不是登录逻辑写错了，而是会话真的死了。
 *
 * 两条出路，这里都用上：
 *
 * 1. **保活**：隔一段时间发一个最小请求，把最后访问时间往后推。
 *    只要推得比超时周期勤，会话就一直活着。
 * 2. **静默续期**：万一会话还是掉了，先走一遍统一认证入口。
 *    统一认证的会话活得比教务久，很多时候票据会自动发回来 —— 那就不用输密码。
 *
 * 只在真登录过（有学号 + 有 Cookie）时才动，绝不为了"保活"去构造一次假登录。
 */
@Singleton
class SztuKeepAlive @Inject constructor(
    private val sync: SztuSyncUseCase,
    private val accountStore: SztuAccountStore,
) {

    enum class Outcome {
        /** 从没登录过，没什么可保的。 */
        NoLogin,

        /** 刚探过，这次跳过（前台回得太频繁时节流用）。 */
        Skipped,

        /** 会话还活着，已刷新最后访问时间。 */
        Alive,

        /** 教务会话掉了，但统一认证的会话还在，已经悄悄续上。 */
        Recovered,

        /** 两边都过期了，得让用户登录一次。 */
        Expired,
    }

    /**
     * @param minIntervalMillis 大于 0 时做节流：距离上次探针不够久就直接返回 [Outcome.Skipped]。
     *   前台回一次就敲一次教务没有必要，也会让服务器那边看起来像在刷接口。
     */
    suspend fun run(
        minIntervalMillis: Long = 0L,
        now: Long = System.currentTimeMillis(),
    ): Outcome {
        if (accountStore.currentUsername().isBlank()) return Outcome.NoLogin
        if (accountStore.savedCookies().isBlank()) return Outcome.NoLogin

        val last = accountStore.lastKeepAliveAt()
        if (minIntervalMillis > 0 && last > 0 && now - last in 0 until minIntervalMillis) {
            return Outcome.Skipped
        }

        val client: SztuAuthClient = sync.restoreClient()
        if (client.ping()) {
            sync.rememberCookies(client)
            accountStore.markKeepAlive(now)
            return Outcome.Alive
        }
        if (client.trySilentRecovery()) {
            sync.rememberCookies(client)
            accountStore.markKeepAlive(now)
            return Outcome.Recovered
        }
        return Outcome.Expired
    }
}
