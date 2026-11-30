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
 * 2. 会话失效 → 不写库，发一条"该重新登录了"（`SessionExpired`）
 *    —— 学校登录带验证码，App 不可能替用户静默登录，这是这条链路唯一需要人的地方
 * 3. 教务这次返回空课表 → 不写库（`Empty`）
 *    —— 宁可这周不更新，也不能因为解析抽风或选错学期把整张课表清空
 *
 * 写库走 [ImportMode.SYNC]：以教务为准，调课后教务已不存在的时段会被删掉，
 * 但用户手建的课、CSV/ICS 导入的课一根汗毛都不动（见 [SessionMergePlan]）。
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

        /** 会话过期，需要用户自己去学校页面登录一次。 */
        object SessionExpired : Result

        /** 拿到了课表但是空的，这次不写。 */
        object Empty : Result

        data class Updated(
            val outcome: ImportOutcome,
            val semesterName: String,
        ) : Result

        data class Failed(val message: String) : Result
    }

    suspend operator fun invoke(): Result {
        val enabled = settingsRepository.settings.first().autoSyncEnabled
        if (!enabled) return Result.Skipped

        val username = accountStore.currentUsername()
        if (username.isBlank()) return Result.Skipped

        val client = sync.restoreClient(OwnerKey.SELF)
        if (!client.hasValidSession()) return Result.SessionExpired

        val snapshot = runCatching { sync.snapshot(client, null, OwnerKey.SELF) }
            .getOrElse { return Result.Failed(it.message ?: "读取课表失败") }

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
