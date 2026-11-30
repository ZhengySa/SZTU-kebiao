package com.classflow.timetable.domain.usecase

import com.classflow.timetable.domain.imports.ImportedSession
import com.classflow.timetable.domain.model.ImportMode
import com.classflow.timetable.domain.model.WeekMask

/**
 * 合并导入时，一门同名课程的已有时段该怎么改。
 *
 * 单独抽出来是因为这里的规则很容易写错，而写错的代价很高：
 * 1.0.2 之前「同名就整门跳过」，导致教室只存在课程级的那些课**永远修不好**，
 * 用户重新同步多少次都是「地点待填」，只能自己一个个手输。
 *
 * 两条路，都是保守的：
 *
 * **[ImportMode.MERGE]**（手动导入、补教室）
 * - 只补空地点，不覆盖用户手填过的地点（他可能就是为了备注「换到别的大楼」才改的）
 * - 不删已有时段（可能是用户自己加的）
 * - 教务新出现的时段才插入
 *
 * **[ImportMode.SYNC]**（每周自动同步，以教务为准）
 * - 上面全部照做，另外把教务里**已经不存在**的时段删掉 —— 调课的残留就在这儿清
 * - 周次也以教务为准（调课常伴随"后 8 周不上"这种变化）
 * - 只有 [pruneStale] 为 true 的课程才会删；调用方靠这个保证
 *   "用户手建的课、CSV/ICS 导入的课"永远不会被教务擦掉
 */
internal object SessionMergePlan {

    /** 已有时段里参与比对的最小信息（不依赖数据库实体，好单测）。 */
    data class Existing(
        val id: Long,
        val dayOfWeek: Int,
        val startSlot: Int,
        val endSlot: Int,
        val location: String?,
        /** 现有周次位图；0 表示调用方不关心（手动导入路径）。 */
        val weekMask: Long = 0L,
    )

    /**
     * 一处就地修改。
     *
     * 字段为 null 表示"这一项不动"，而不是"清空" —— 这样同一个 patch
     * 既能表达"补教室"，也能表达"改周次"，还不会误清另一个字段。
     */
    data class Patch(
        val sessionId: Long,
        val location: String? = null,
        /** 新周次；null 表示周次不动。 */
        val weeks: Set<Int>? = null,
    )

    data class Result(
        val patches: List<Patch>,
        val inserts: List<ImportedSession>,
        /** 要删掉的时段 id（只有 [pruneStale] 时可能非空）。 */
        val stales: List<Long> = emptyList(),
    ) {
        val isEmpty: Boolean get() = patches.isEmpty() && inserts.isEmpty() && stales.isEmpty()
    }

    fun plan(
        existing: List<Existing>,
        incoming: List<ImportedSession>,
        /** 以教务为准：删掉 incoming 里没有的已有时段。 */
        pruneStale: Boolean = false,
        /** 周次也以 incoming 为准。只在有教务数据可比时打开。 */
        syncWeeks: Boolean = false,
    ): Result {
        val bySlot = existing.associateBy { SessionKey(it.dayOfWeek, it.startSlot, it.endSlot) }
        val incomingKeys = incoming.mapTo(HashSet()) {
            SessionKey(it.dayOfWeek, it.startSlot, it.endSlot)
        }
        val patches = mutableListOf<Patch>()
        val inserts = mutableListOf<ImportedSession>()

        incoming.forEach { session ->
            val match = bySlot[SessionKey(session.dayOfWeek, session.startSlot, session.endSlot)]
            val room = session.location?.takeIf { it.isNotBlank() }
            if (match == null) {
                inserts += session
                return@forEach
            }

            val patchRoom = room != null && match.location.isNullOrBlank()
            // 周次比对只在"两边都有值"时做：weekMask == 0 说明调用方没查周次（老路径），
            // 拿 0 去比会把每一段都误判成"周次变了"，然后每门课每次同步都被算成"有更新"。
            val incomingMask = WeekMask.fromWeeks(session.weeks).bits
            val patchWeeks = syncWeeks && match.weekMask != 0L && match.weekMask != incomingMask
            if (patchRoom || patchWeeks) {
                patches += Patch(
                    sessionId = match.id,
                    location = if (patchRoom) room else null,
                    weeks = if (patchWeeks) session.weeks else null,
                )
            }
        }

        val stales = if (pruneStale) {
            existing.filterNot { SessionKey(it.dayOfWeek, it.startSlot, it.endSlot) in incomingKeys }
                .map { it.id }
        } else {
            emptyList()
        }

        return Result(patches = patches, inserts = inserts, stales = stales)
    }

    private data class SessionKey(val day: Int, val start: Int, val end: Int)
}
