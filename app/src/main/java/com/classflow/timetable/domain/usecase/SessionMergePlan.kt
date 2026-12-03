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
 * ## 1.0.9 重写：一门课在同一个时间可以有**好几段**
 *
 * 老实现按 `(星期, 起始节, 结束节)` 唯一匹配，于是下面这种情况必错：
 *
 * ```
 * 人工智能算法导论  周二 3-5 节
 *   · 1-9 周          C-5-222     龚子丹
 *   · 11,13,15 周     C-5-360机房  杨旭
 * ```
 *
 * 两段的 key 完全一样，`associateBy` 只会留下后一条。结果教务第一条（1-9 周）
 * 把「11,13,15 周」那条的周次改成了 1-9，教室却是机房 —— 用户看到的就是
 * **同一门课出现在不该出现的周次、配着别人那间教室**，而 11/13/15 周直接没课了。
 *
 * 现在的规则：**周次是时段身份的一部分**。先按 `(星期, 起止节, 周次)` 精确配对，
 * 配不上的再按「同一时间、周次有重叠」兜底（调课只改了几周的情况），
 * 还配不上的才是新时段。这样多段同时间的课各归各位。
 *
 * 两条路，都是保守的：
 *
 * **[ImportMode.MERGE]**（手动导入、补教室）
 * - 只补空地点，不覆盖用户手填过的地点
 * - 不删已有时段（可能是用户自己加的）
 * - 周次以用户现有数据为准，绝不改
 *
 * **[ImportMode.SYNC]**（每周自动同步，以教务为准）
 * - 教室、周次都以教务为准 —— 但**用户手动改过的教室例外**（[Existing.manualLocation]）
 * - 教务里已经没有的时段会被删掉 = 调课的残留在这儿清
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
        /** 这个地点是不是用户自己改的。改过就永远不让教务盖掉。 */
        val manualLocation: Boolean = false,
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
        /** 周次与教室也以 incoming 为准。只在有教务数据可比时打开。 */
        syncWeeks: Boolean = false,
    ): Result {
        // 教务同一格有时会把同一条重复展示（跨行的课），先把完全重复的去掉，
        // 否则会凭空多插一个时段
        val incomingUnique = incoming.distinctBy { it.identityKey() }

        val pools = existing.groupBy { SlotKey(it.dayOfWeek, it.startSlot, it.endSlot) }
            .mapValues { (_, list) -> list.toMutableList() }
        val used = HashSet<Long>()
        val patches = mutableListOf<Patch>()
        val inserts = mutableListOf<ImportedSession>()

        fun take(session: ImportedSession, candidate: Existing?) {
            if (candidate == null) {
                inserts += session
                return
            }
            used += candidate.id
            val room = session.location?.trim()?.takeIf { it.isNotEmpty() }
            val incomingMask = WeekMask.fromWeeks(session.weeks).bits

            // 教室：教务给了就以教务为准，但用户自己改过的不动（SYNC）；
            // MERGE 只补空位，绝不覆盖已有内容。
            val patchRoom = room != null && room != candidate.location && when {
                syncWeeks -> !candidate.manualLocation
                else -> candidate.location.isNullOrBlank()
            }
            // 周次：只有 SYNC 才改；weekMask == 0 说明调用方没查周次，不能拿 0 去比，
            // 否则每门课每次同步都会被算成"有更新"
            val patchWeeks = syncWeeks && candidate.weekMask != 0L && candidate.weekMask != incomingMask

            if (patchRoom || patchWeeks) {
                patches += Patch(
                    sessionId = candidate.id,
                    location = if (patchRoom) room else null,
                    weeks = if (patchWeeks) session.weeks else null,
                )
            }
        }

        fun candidatesOf(session: ImportedSession): List<Existing> =
            pools[SlotKey(session.dayOfWeek, session.startSlot, session.endSlot)]
                .orEmpty()
                .filter { it.id !in used }

        // 第一轮：周次也完全一致的，一定就是同一段，优先配给它
        val leftover = mutableListOf<ImportedSession>()
        incomingUnique.forEach { session ->
            val mask = WeekMask.fromWeeks(session.weeks).bits
            val exact = candidatesOf(session).firstOrNull { it.weekMask == mask }
            if (exact != null) take(session, exact) else leftover += session
        }

        // 第二轮：同一时间、周次有重叠 → 调课只改了周次，就地改周次／教室
        val stillLeft = mutableListOf<ImportedSession>()
        leftover.forEach { session ->
            val mask = WeekMask.fromWeeks(session.weeks).bits
            val candidates = candidatesOf(session)
            val overlapping = candidates
                .filter { it.weekMask != 0L && it.weekMask and mask != 0L }
                .maxByOrNull { java.lang.Long.bitCount(it.weekMask and mask) }
            // 周次完全不重叠但"这个时间只有一段旧数据"时，也认为是同一段被挪了周次，
            // 否则会变成"旧的留着 + 新的插进来"两条
            val fallback = candidates.singleOrNull()
            val pick = overlapping ?: fallback
            if (pick != null) take(session, pick) else stillLeft += session
        }

        // 第三轮：教务新排出来的时段
        stillLeft.forEach { inserts += it }

        val stales = if (pruneStale) {
            existing.filterNot { it.id in used }.map { it.id }
        } else {
            emptyList()
        }

        return Result(patches = patches, inserts = inserts, stales = stales)
    }

    private fun ImportedSession.identityKey(): String =
        "$dayOfWeek-$startSlot-$endSlot-${weeks.sorted()}-$location"

    private data class SlotKey(val day: Int, val start: Int, val end: Int)
}
