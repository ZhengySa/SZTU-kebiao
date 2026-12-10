package com.classflow.timetable.domain.usecase

import com.classflow.timetable.data.local.SztuAccountStore
import com.classflow.timetable.domain.imports.ImportOutcome
import com.classflow.timetable.domain.model.ImportMode
import com.classflow.timetable.domain.model.OwnerKey
import com.classflow.timetable.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/**
 * 每周日自动拉一次教务课表，直接写进来。
 *
 * 这里**不做任何确认**：用户的要求是"调课了我要知道，别让我每周自己点一遍"。
 * 所以只要有一条能走的路径就往下走，只在"走不通"的时候才留痕（发通知让人来登录）。
 *
 * 三道闸门，缺一不可：
 * 1. 开关关着 / 从没登录过 → 什么也不做（`Skipped`）
 * 2. 会话失效 → 不写库，发一条"该重新登录了"（`NeedsLogin`）
 *    —— 学校登录带验证码，App 不可能替用户静默登录，这是这条链路唯一需要人的地方
 * 3. 教务这次返回空课表 → 不写库（`Empty`）
 *    —— 宁可这周不更新，也不能因为解析抽风或选错学期把整张课表清空
 *
 * 写库走 [ImportMode.SYNC]：以教务为准，调课后教务已不存在的时段会被删掉，
 * 但用户手建的课、CSV/ICS 导入的课、以及手改过的教室一根汗毛都不动（见 [SessionMergePlan]）。
 */
class AutoSyncUseCase @Inject constructor(
    private val accountStore: SztuAccountStore,
    private val sync: SztuSyncUseCase,
    private val applyImport: ApplySztuImportUseCase,
    private val settingsRepository: SettingsRepository,
) {

    sealed interface Result {
        /** 没登录过 / 开关关着，本来就没什么可做的。 */
        object Skipped : Result

        /**
         * 需要人登录一次。
         *
         * 以前这里只有 SessionExpired，手动点「检查更新」时如果压根没登录过，
         * 走的是 Skipped —— 界面上什么都不发生，用户只能得出"检查更新失败"的结论。
         * 现在把两种情况都显式说出来，并带上原因。
         */
        data class NeedsLogin(val message: String) : Result

        /** 拿到了课表但是空的，这次不写。 */
        object Empty : Result

        data class Updated(
            val outcome: ImportOutcome,
            val semesterName: String,
        ) : Result

        data class Failed(val message: String) : Result
    }

    /**
     * @param manual 是不是用户自己点的「立即检查更新」。
     *   手动触发时不看「每周日自动同步」那个开关 —— 他点都点了，意思就是要拉。
     *   自动触发（闹钟 / 启动补跑）仍然受开关约束，否则用户关不掉。
     */
    suspend operator fun invoke(manual: Boolean = false): Result {
        if (!manual) {
            val enabled = settingsRepository.settings.first().autoSyncEnabled
            if (!enabled) return Result.Skipped
        }

        val username = accountStore.currentUsername()
        if (username.isBlank()) {
            return if (manual) {
                Result.NeedsLogin("还没登录过学校教务系统，登录一次就能开始同步。")
            } else {
                Result.Skipped
            }
        }

        // 会话掉了不代表没救：统一认证那边可能还活着，先静默续一次再判断
        val client = sync.restoreReady(OwnerKey.SELF)
            ?: return Result.NeedsLogin("学校登录已过期，重新登录一次就好，之后继续自动更新。")

        // 顺手把这次续期/请求刷新的 Cookie 落盘，下一次能少一次重新登录
        sync.rememberCookies(client, OwnerKey.SELF)

        val snapshot = runCatching { sync.snapshot(client, null, OwnerKey.SELF) }
            .getOrElse { failure ->
                val message = failure.message.orEmpty()
                // 抓课表时才发现会话失效，也算"要登录"，别让人以为是网络坏了
                return if (failure is com.classflow.timetable.data.remote.sztu.SessionExpiredException ||
                    message.contains("登录") || message.contains("课表表格")
                ) {
                    Result.NeedsLogin("学校登录已失效，重新登录一次就好。")
                } else {
                    Result.Failed(message.ifBlank { "读取课表失败，检查一下网络再试。" })
                }
            }

        if (snapshot.timetable.entries.isEmpty()) return Result.Empty

        return runCatching {
            val preview = sync.preview(snapshot)
            // 先落会话：教务每次请求都可能换 Cookie，不写回去下次就白跑
            sync.persistSession(client, snapshot, OwnerKey.SELF)
            val outcome = applyImport(snapshot, preview, ImportMode.SYNC, OwnerKey.SELF)
            accountStore.markAutoSync()
            Result.Updated(outcome = outcome, semesterName = snapshot.semesterName)
        }.getOrElse { Result.Failed(it.message ?: "写入课表失败") }
    }
}
