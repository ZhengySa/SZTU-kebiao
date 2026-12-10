package com.classflow.timetable.data.remote.sztu

import com.classflow.timetable.domain.model.SlotSection
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser

/**
 * 正方新版教务（jsxsd）「学期理论课表」解析器。
 *
 * 页面结构（已按真实页面核对）：
 * ```
 * <table id="timetable">
 *   <tr><th>&nbsp;</th><th>星期一</th>…<th>星期日</th></tr>
 *   <tr>
 *     <th>第1 2节<br>(01,02小节)<br>08:30-09:55</th>
 *     <td><div class="kbcontent1">…</div><div class="kbcontent">…</div></td>  × 7
 *   </tr>
 * </table>
 * ```
 * 一格里可能塞了好几门课，用 `----------------------` 分隔；
 * 而且一门跨 3 节的课会在多行里重复出现（第3-4节一行、第5节一行），
 * 所以**真实的节次区间以课程自己写的 [03-04-05节] 为准**，并据此去重。
 *
 * ## 1.1.0 重写：按表格几何位置放课，而不是"第几个格就是星期几"
 *
 * 以前是 `cells.drop(1).forEachIndexed { index, cell -> day = index + 1 }` ——
 * 只要某一行多一个 / 少一个 `<td>`（合并单元格、周末列被隐藏、教务插了一列备注），
 * 这一行之后**所有课都会整体错位一天**，看起来就是"时间地点全乱了"。
 *
 * 现在先把表头的「星期一…星期日」映射成列号，再按 `colspan` / `rowspan`
 * 真正的表格布局逐列落位。结构再变，最多是某格认不出来，不会连累别人。
 */
object ZfKbParser {

    data class ZfSlot(
        val index: Int,
        val startMinute: Int,
        val endMinute: Int,
        val section: SlotSection,
    )

    data class ZfEntry(
        val name: String,
        val className: String?,
        val teacher: String?,
        val weeks: Set<Int>,
        val dayOfWeek: Int,
        val startSlot: Int,
        val endSlot: Int,
        val room: String?,
        val building: String?,
    ) {
        val dedupeKey: String =
            "$name|$teacher|${weeks.sorted()}|$dayOfWeek|$startSlot-$endSlot|$room"
    }

    /**
     * 教务里「无课表课程」：这学期确实选了，但学校没排固定时间
     * （工程实践、实习、网课这类）。
     *
     * 以前这些课被直接丢掉，用户翻课表看不到「工程项目实践1」，
     * 只会觉得"App 漏了我的课"。它们进不了格子，但该进课程列表。
     */
    data class ZfNoScheduleCourse(
        val name: String,
        val teacher: String?,
        val className: String?,
        val category: String?,
        val code: String?,
    )

    data class ZfTimetable(
        val semesterKeys: List<String>,
        val currentSemester: String?,
        val slots: List<ZfSlot>,
        val entries: List<ZfEntry>,
        val noScheduleCourses: List<ZfNoScheduleCourse> = emptyList(),
    ) {
        val maxWeek: Int get() = entries.maxOfOrNull { it.weeks.maxOrNull() ?: 0 } ?: 0
    }

    /** 分行占位符：用不可见控制字符，正文里不可能出现。 */
    private const val SEP = "\u0001"

    private val SLOT_RANGE = Regex("""\((\d{1,2})(?:,(\d{1,2}))?\s*小节\)""")
    private val TIME_RANGE = Regex("""(\d{1,2}):(\d{2})\s*-\s*(\d{1,2}):(\d{2})""")
    private val WEEK_MARK = Regex("""([\d,\-]+)\s*\(?周\)?""")
    private val SLOT_DECL = Regex("""\[([\d,\-]+)节\]""")
    private val DASH_LINE = Regex("""^-{4,}$""")

    private val WEEKDAY_NAMES = listOf(
        "星期一" to 1,
        "星期二" to 2, "星期三" to 3, "星期四" to 4,
        "星期五" to 5, "星期六" to 6, "星期日" to 7, "星期天" to 7,
    )

    fun parse(html: String): ZfTimetable {
        val doc = Jsoup.parse(html)
        val table = doc.selectFirst("table#timetable")
            ?: error("没找到课表表格，可能登录状态已失效")

        val dayByColumn = headerDays(table)
        val slots = sortedMapOf<Int, ZfSlot>()
        val collected = LinkedHashMap<String, ZfEntry>()

        // rowspan 挂账：某一列被上一行的单元格占着，这一行的对应 td 要往后挪
        val pending = HashMap<Int, Int>()
        var lastRowStart = 1
        var lastRowEnd = 1

        for (row in table.select("tr")) {
            val cells = row.children()
            if (cells.isEmpty()) continue
            val headText = cells[0].text()
            val slotMatch = SLOT_RANGE.find(headText)

            // 只有"第X节 (NN小节) HH:mm-HH:mm"这种行才是节次行；表头、备注行直接跳过
            if (slotMatch == null) continue

            val rowStart = slotMatch.groupValues[1].toIntOrNull() ?: continue
            val second = slotMatch.groupValues[2].toIntOrNull()
            val rowEnd = second ?: rowStart
            lastRowStart = rowStart
            lastRowEnd = rowEnd

            val timeMatch = TIME_RANGE.find(headText)
            val startMin = timeMatch?.let { it.groupValues[1].toInt() * 60 + it.groupValues[2].toInt() }
            val endMin = timeMatch?.let { it.groupValues[3].toInt() * 60 + it.groupValues[4].toInt() }
            if (startMin != null && endMin != null) {
                splitRow(rowStart, rowEnd, startMin, endMin).forEach { (index, range) ->
                    slots[index] = ZfSlot(index, range.first, range.second, sectionOf(range.first))
                }
            }

            // 按真实列号落位：始终从第 1 列（第一个教学日列）开始数
            val queue = ArrayDeque(cells.drop(1))
            var col = 1
            while (col <= 7) {
                val occupied = pending[col]
                if (occupied != null) {
                    if (occupied <= 1) pending.remove(col) else pending[col] = occupied - 1
                    col++
                    continue
                }
                val cell = queue.removeFirstOrNull() ?: break
                val span = (cell.attr("colspan").toIntOrNull() ?: 1).coerceIn(1, 7)
                val day = dayByColumn[col] ?: col.takeIf { it in 1..7 }
                if (day != null) {
                    parseCell(cell, day, rowStart, rowEnd) { entry ->
                        collected.putIfAbsent(entry.dedupeKey, entry)
                    }
                }
                val rowspan = cell.attr("rowspan").toIntOrNull() ?: 1
                if (rowspan > 1) pending[col] = rowspan - 1
                col += span
            }
        }

        val semesterKeys = doc.select("select#xnxq01id option")
            .mapNotNull { it.attr("value").takeIf { v -> v.isNotBlank() } }
        val currentSemester = doc.selectFirst("select#xnxq01id option[selected]")
            ?.attr("value")
            ?.takeIf { it.isNotBlank() }

        return ZfTimetable(
            semesterKeys = semesterKeys,
            currentSemester = currentSemester,
            slots = slots.values.toList(),
            entries = collected.values.sortedWith(compareBy({ it.startSlot }, { it.name })),
            noScheduleCourses = parseNoScheduleCourses(doc),
        )
    }

    /**
     * 表头里「星期一…星期日」在第几列。
     *
     * 拿不到就退回"第 1…7 列"，至少和以前的算法一致，不会比原来更差。
     */
    private fun headerDays(table: Element): Map<Int, Int> {
        val header = table.select("tr").firstOrNull { row ->
            row.text().contains("星期")
        } ?: return emptyMap()

        val result = HashMap<Int, Int>()
        var col = 0
        header.children().forEach { cell ->
            val text = cell.text()
            WEEKDAY_NAMES.firstOrNull { text.contains(it.first) }?.let { result[col] = it.second }
            col += (cell.attr("colspan").toIntOrNull() ?: 1).coerceIn(1, 7)
        }
        return result
    }

    private fun parseCell(
        cell: Element,
        dayOfWeek: Int,
        rowStart: Int,
        rowEnd: Int,
        collect: (ZfEntry) -> Unit,
    ) {
        var found = false
        cell.select("div.kbcontent").forEach { div ->
            parseBlocks(div.html(), dayOfWeek, rowStart, rowEnd).forEach { entry ->
                collect(entry)
                found = true
            }
        }
        if (found) return

        // 有的部署只渲染简化块 kbcontent1（没有教师、没有 [03-04-05节]）。
        // 以前只认 kbcontent，遇到这种页面就是整张课表全空。
        cell.select("div.kbcontent1").forEach { div ->
            parseBlocks(div.html(), dayOfWeek, rowStart, rowEnd).forEach { entry ->
                collect(entry)
                found = true
            }
        }
        if (found) return

        // 再退一步：课程直接写在 td 里，没有任何 div 容器
        if (cell.select("div.kbcontent, div.kbcontent1").isEmpty()) {
            parseBlocks(cell.html(), dayOfWeek, rowStart, rowEnd).forEach(collect)
        }
    }

    /**
     * 把一个格子里的多个课程块拆开并解析。
     * 这里不用 jsoup 二次 parse（一页有近 200 个格子，会明显拖慢），
     * 直接把 HTML 里的 `<br>` 当换行、把标签剥掉。
     *
     * 一个坑：教学楼（`font[name=jxlmc]`）和教室（`font[title=教室]`）之间**没有 `<br>`**，
     * 如果只按 `<br>` 分行，两者会被粘成一行「【C-5公共教学楼】C-5-225」，教室就丢了。
     * 所以每个 `<font>` 前后也补一个换行符——一个 font 就是一个字段，本来就是这个页面的约定。
     */
    private fun parseBlocks(
        rawHtml: String,
        dayOfWeek: Int,
        rowStart: Int,
        rowEnd: Int,
    ): List<ZfEntry> {
        val cleaned = rawHtml
            .replace(Regex("""(?is)<div[^>]*class=['"]item-box['"][^>]*>.*?</div>"""), "")
        val lines = cleaned
            .replace(Regex("""(?is)<br\s*/?>"""), SEP)
            .replace(Regex("""(?is)<font\b"""), "$SEP<font")
            .replace(Regex("""(?is)</font>"""), SEP)
            .replace(Regex("""<[^>]+>"""), "")
            .let { Parser.unescapeEntities(it, false) }
            .split(SEP[0])
            .map { it.replace('\u00A0', ' ').trim() }
            .filter { it.isNotEmpty() }

        if (lines.isEmpty()) return emptyList()

        val blocks = mutableListOf<List<String>>()
        var current = mutableListOf<String>()
        lines.forEach { line ->
            if (DASH_LINE.matches(line)) {
                if (current.isNotEmpty()) blocks += current
                current = mutableListOf()
            } else {
                current += line
            }
        }
        if (current.isNotEmpty()) blocks += current

        return blocks.mapNotNull { parseOneBlock(it, dayOfWeek, rowStart, rowEnd) }
    }

    private fun parseOneBlock(
        lines: List<String>,
        dayOfWeek: Int,
        rowStart: Int,
        rowEnd: Int,
    ): ZfEntry? {
        val weekIndex = lines.indexOfFirst { looksLikeWeekLine(it) }
        if (weekIndex < 1) return null

        val weekLine = lines[weekIndex].replace(" ", "")
        val weekMatch = WEEK_MARK.find(weekLine) ?: return null
        var weeks = parseWeeks(weekMatch.groupValues[1])
        // 「1-16周(单)」这种：单双周已经写在周次里，解析完再筛一遍
        if (weekLine.contains("单周") || weekLine.contains("(单)")) {
            weeks = weeks.filter { it % 2 == 1 }.toSet()
        } else if (weekLine.contains("双周") || weekLine.contains("(双)")) {
            weeks = weeks.filter { it % 2 == 0 }.toSet()
        }
        if (weeks.isEmpty()) return null

        // 节次：优先用课程自己声明的 [03-04-05节]
        val declaredSlots = SLOT_DECL.find(weekLine.substringAfter("周"))
            ?.groupValues?.get(1)
            ?.split('[', ',', '-', ' ')
            ?.mapNotNull { it.toIntOrNull() }
            ?.filter { it > 0 }
            .orEmpty()
        val startSlot = declaredSlots.minOrNull() ?: rowStart
        val endSlot = declaredSlots.maxOrNull() ?: rowEnd

        // 周次行之前的字段顺序是：课程名 → (教学班) → 教师。
        // 但"教学班"和"教师"都可能缺，所以不能死按位置取，按形态判断更稳。
        val name = lines.first().trim()
        if (!looksLikeCourseName(name)) return null

        val headLines = lines.subList(1, weekIndex)
        val classLine = headLines.firstOrNull { it.startsWith("(") && it.endsWith(")") }
        val className = classLine?.removeSurrounding("(", ")")?.takeIf { it.isNotBlank() }
        val teacher = headLines
            .firstOrNull { it != classLine && !it.startsWith("(") && it.isNotBlank() }

        val tailLines = lines.drop(weekIndex + 1)
        val building = tailLines.firstOrNull { it.startsWith("【") }
            ?.removeSurrounding("【", "】")
        val room = tailLines
            .filterNot { it.startsWith("【") }
            .firstOrNull {
                it.isNotBlank() &&
                    !it.startsWith("通知单") &&
                    !it.startsWith("班级") &&
                    !it.startsWith("备注") &&
                    !it.startsWith("(")
            }

        return ZfEntry(
            name = name,
            className = className,
            teacher = teacher,
            weeks = weeks,
            dayOfWeek = dayOfWeek,
            startSlot = startSlot,
            endSlot = endSlot,
            room = room,
            building = building,
        )
    }

    /** 一行里既有"周"、又有周次数字，才算周次行。 */
    private fun looksLikeWeekLine(line: String): Boolean =
        line.contains("周") &&
            !line.startsWith("【") &&
            WEEK_MARK.find(line.replace(" ", "")) != null

    private fun looksLikeCourseName(name: String): Boolean {
        if (name.isBlank() || name == "\u00A0") return false
        if (name.startsWith("【") || name.startsWith("(")) return false
        if (name.startsWith("通知单") || name.startsWith("班级") || name.startsWith("备注")) return false
        if (name.contains("周次") || name.contains("节次")) return false
        if (DASH_LINE.matches(name)) return false
        return name.length <= 60
    }

    /**
     * 「无课表课程」：dataTables 这张表里列了、但课表格子里没有的课。
     *
     * 只取课程名/教师/教学班/课程性质，不造假时段 ——
     * 它们的正确状态是「这学期有这门课，但没有固定上课时间」，不是"漏了"。
     */
    private fun parseNoScheduleCourses(doc: Document): List<ZfNoScheduleCourse> {
        val table = doc.selectFirst("table#dataTables") ?: return emptyList()
        if (!table.text().contains("无课表课程")) return emptyList()

        val rows = table.select("tr")
        val header = rows.firstOrNull { row ->
            row.children().any { it.text().contains("课程名称") }
        } ?: return emptyList()

        val headers = header.children().map { it.text().trim() }
        fun indexOf(vararg keys: String): Int =
            headers.indexOfFirst { h -> keys.any { h.contains(it) } }

        val nameIdx = indexOf("课程名称")
        if (nameIdx < 0) return emptyList()
        val teacherIdx = indexOf("授课教师", "教师")
        val classIdx = indexOf("上课班级", "班级")
        val categoryIdx = indexOf("课程性质")
        val codeIdx = indexOf("课程编号", "课程号")

        return rows.dropWhile { it !== header }
            .drop(1)
            .mapNotNull { row ->
                val cells = row.children().map { it.text().trim() }
                val name = cells.getOrNull(nameIdx)?.takeIf { looksLikeCourseName(it) }
                    ?: return@mapNotNull null
                ZfNoScheduleCourse(
                    name = name,
                    teacher = cells.getOrNull(teacherIdx)?.takeIf { it.isNotBlank() && it != "-" },
                    className = cells.getOrNull(classIdx)?.takeIf { it.isNotBlank() && it != "-" },
                    category = cells.getOrNull(categoryIdx)?.takeIf { it.isNotBlank() && it != "-" },
                    code = cells.getOrNull(codeIdx)?.takeIf { it.isNotBlank() && it != "-" },
                )
            }
            .distinctBy { it.name }
    }

    internal fun parseWeeks(raw: String): Set<Int> {
        val result = mutableSetOf<Int>()
        raw.split(',').forEach { part ->
            val p = part.trim()
            if (p.isEmpty()) return@forEach
            val range = Regex("""^(\d+)\s*-\s*(\d+)$""").find(p)
            if (range != null) {
                val a = range.groupValues[1].toInt()
                val b = range.groupValues[2].toInt()
                if (a in 1..60 && b in 1..60) {
                    if (a <= b) (a..b).forEach { result += it } else (b..a).forEach { result += it }
                }
            } else {
                p.toIntOrNull()?.takeIf { it in 1..60 }?.let { result += it }
            }
        }
        return result
    }

    private fun sectionOf(startMinute: Int): SlotSection = when {
        startMinute < 12 * 60 + 30 -> SlotSection.MORNING
        startMinute < 18 * 60 -> SlotSection.AFTERNOON
        else -> SlotSection.EVENING
    }

    /**
     * 教务课表把相邻小节压成一行：「第11 12节 19:00-20:20」「第13 14节 20:30-21:50」。
     *
     * 以前两节都直接抄这行的时间，于是单上第 13 节的课会显示成 20:30-**21:50** ——
     * 把第 14 节的时间也算进去了。真实是第 13 节 20:30-21:10 就下课。
     *
     * 学校每节 40 分钟，整行时长减去每节课剩下的就是课间，均摊到节与节之间：
     *   19:00-20:20（80 分钟 / 2 节）→ 19:00-19:40、19:40-20:20，连着上，没课间
     *   08:30-09:55（85 分钟 / 2 节）→ 08:30-09:10、09:15-09:55，中间 5 分钟
     * 万一遇到总时长凑不满 40×节数 的作息，退回平均分配，保证不崩也不越界。
     */
    private fun splitRow(
        first: Int,
        last: Int,
        startMin: Int,
        endMin: Int,
    ): List<Pair<Int, Pair<Int, Int>>> {
        val count = (last - first + 1).coerceAtLeast(1)
        if (count == 1) return listOf(first to (startMin to endMin))

        val span = (endMin - startMin).coerceAtLeast(count)
        val perSlot: Int
        val gap: Int
        if (span >= PER_SLOT_MINUTES * count) {
            perSlot = PER_SLOT_MINUTES
            gap = (span - perSlot * count) / (count - 1)
        } else {
            perSlot = span / count
            gap = 0
        }

        val result = ArrayList<Pair<Int, Pair<Int, Int>>>(count)
        var cursor = startMin
        for (index in first..last) {
            result += index to (cursor to (cursor + perSlot))
            cursor += perSlot + gap
        }
        return result
    }

    /** 学校每节课 40 分钟（15 节的作息表，见 DefaultData.SLOT_SEEDS）。 */
    private const val PER_SLOT_MINUTES = 40
}
