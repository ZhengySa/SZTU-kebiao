package com.classflow.timetable

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.classflow.timetable.data.local.AppDatabase
import com.classflow.timetable.data.local.CourseEntity
import com.classflow.timetable.data.local.CourseSessionEntity
import com.classflow.timetable.data.local.ImportSourceEntity
import com.classflow.timetable.data.local.SemesterEntity
import com.classflow.timetable.data.repository.TimetableRepositoryImpl
import com.classflow.timetable.domain.imports.ImportedCourse
import com.classflow.timetable.domain.imports.ImportedSession
import com.classflow.timetable.domain.model.ImportMode
import com.classflow.timetable.domain.model.ImportSourceType
import com.classflow.timetable.domain.model.OwnerKey
import com.classflow.timetable.domain.model.WeekMask
import com.classflow.timetable.domain.sync.NoopScheduleChangeNotifier
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

/**
 * 自动同步（[ImportMode.SYNC]）在真实 Room 库上的行为。
 *
 * 单测能验规则，验不了「删了哪些行」——而调课这件事最怕的就是旧时段没删干净：
 * 学生按课表跑到教室发现没人，比课表根本不对还气人。
 */
@RunWith(AndroidJUnit4::class)
class AutoSyncRoomTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: TimetableRepositoryImpl
    private var semesterId: Long = 0L

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = TimetableRepositoryImpl(
            db = db,
            semesterDao = db.semesterDao(),
            timeSlotDao = db.timeSlotDao(),
            courseDao = db.courseDao(),
            sessionDao = db.courseSessionDao(),
            importSourceDao = db.importSourceDao(),
            notifier = NoopScheduleChangeNotifier,
        )
        semesterId = db.semesterDao().insert(
            SemesterEntity(
                name = "2026-2027 第 1 学期",
                startDate = LocalDate.of(2026, 9, 1),
                totalWeeks = 18,
                isActive = true,
            ),
        )
    }

    @After
    fun tearDown() = db.close()

    private suspend fun providerSource(): Long = db.importSourceDao().insert(
        ImportSourceEntity(
            type = ImportSourceType.PROVIDER.name,
            displayName = "教务系统",
            importedAt = System.currentTimeMillis(),
            mode = ImportMode.OVERWRITE.name,
        ),
    )

    /** 造一门"上次从教务同步进来的课"。 */
    private suspend fun seedProviderCourse(
        name: String,
        slots: List<Triple<Int, Int, Int>>,
        sourceId: Long? = null,
    ): Long {
        val source = sourceId ?: providerSource()
        val courseId = db.courseDao().insert(
            CourseEntity(
                semesterId = semesterId,
                name = name,
                colorArgb = 0xFF3A5BF0,
                ownerKey = OwnerKey.SELF,
                importSourceId = source,
            ),
        )
        db.courseSessionDao().insertAll(
            slots.map { (day, start, end) ->
                CourseSessionEntity(
                    courseId = courseId,
                    dayOfWeek = day,
                    startSlot = start,
                    endSlot = end,
                    weekRule = "ALL",
                    weekMask = WeekMask.fromWeeks((1..16).toSet()).bits,
                )
            },
        )
        return courseId
    }

    /** 造一门用户自己建的课（没有导入来源）。 */
    private suspend fun seedManualCourse(name: String, slots: List<Triple<Int, Int, Int>>): Long {
        val courseId = db.courseDao().insert(
            CourseEntity(
                semesterId = semesterId,
                name = name,
                colorArgb = 0xFF00897B,
                ownerKey = OwnerKey.SELF,
                importSourceId = null,
            ),
        )
        db.courseSessionDao().insertAll(
            slots.map { (day, start, end) ->
                CourseSessionEntity(
                    courseId = courseId,
                    dayOfWeek = day,
                    startSlot = start,
                    endSlot = end,
                    weekRule = "ALL",
                    weekMask = WeekMask.fromWeeks((1..16).toSet()).bits,
                )
            },
        )
        return courseId
    }

    private fun session(day: Int, start: Int, end: Int, room: String? = null) = ImportedSession(
        dayOfWeek = day,
        startSlot = start,
        endSlot = end,
        weeks = (1..16).toSet(),
        location = room,
    )

    private fun coursesOf(courseId: Long) = runBlocking { repo.getSessionsOfCourse(courseId) }

    @Test
    fun 调课之后旧时段被清掉_不会留下幽灵课() = runBlocking {
        val courseId = seedProviderCourse("数据库原理", listOf(Triple(3, 3, 4)))

        val outcome = repo.importCourses(
            semesterId = semesterId,
            courses = listOf(
                ImportedCourse(
                    name = "数据库原理",
                    sessions = listOf(session(4, 3, 4, "C-5-215")), // 周三 → 周四
                ),
            ),
            mode = ImportMode.SYNC,
            sourceType = ImportSourceType.PROVIDER,
            sourceName = "教务系统",
            ownerKey = OwnerKey.SELF,
        )

        assertEquals("旧的那节要算进删除数", 1, outcome.removedSessions)
        assertEquals("新的那节要插进来", 1, outcome.insertedSessions)

        val sessions = coursesOf(courseId)
        assertEquals("只剩一节，不能同时留着周三和周四", 1, sessions.size)
        assertEquals(4, sessions.single().dayOfWeek)
        assertEquals("C-5-215", sessions.single().locationOverride)
    }

    @Test
    fun 用户手建的课_教务没写也不会被删() = runBlocking {
        // 用户自己加的「考研自习」，教务系统里当然没有
        val manualId = seedManualCourse("考研自习", listOf(Triple(6, 1, 4)))

        repo.importCourses(
            semesterId = semesterId,
            courses = listOf(
                ImportedCourse(
                    name = "数据库原理",
                    sessions = listOf(session(4, 3, 4)),
                ),
            ),
            mode = ImportMode.SYNC,
            sourceType = ImportSourceType.PROVIDER,
            sourceName = "教务系统",
            ownerKey = OwnerKey.SELF,
        )

        assertEquals("手建的课一节都不能少", 1, coursesOf(manualId).size)
    }

    @Test
    fun 同名的手建课_也不会被教务顺手清空() = runBlocking {
        // 极端情况：用户自己建了一门跟教务同名的课（教务系统里还没这门）
        val manualId = seedManualCourse("大学物理", listOf(Triple(1, 5, 6)))

        val outcome = repo.importCourses(
            semesterId = semesterId,
            courses = listOf(
                ImportedCourse(
                    name = "大学物理",
                    sessions = listOf(session(2, 5, 6, "D-3-321")),
                ),
            ),
            mode = ImportMode.SYNC,
            sourceType = ImportSourceType.PROVIDER,
            sourceName = "教务系统",
            ownerKey = OwnerKey.SELF,
        )

        // 这门课本身不是教务来的 → 走合并语义：新时段加上，旧的不动
        assertEquals(0, outcome.removedSessions)
        val days = coursesOf(manualId).map { it.dayOfWeek }.sorted()
        assertEquals("用户自己那节 + 教务新增的一节", listOf(1, 2), days)
    }

    @Test
    fun 周次变短时以教务为准() = runBlocking {
        val courseId = seedProviderCourse("数字电路", listOf(Triple(2, 5, 6)))

        repo.importCourses(
            semesterId = semesterId,
            courses = listOf(
                ImportedCourse(
                    name = "数字电路",
                    sessions = listOf(
                        ImportedSession(
                            dayOfWeek = 2,
                            startSlot = 5,
                            endSlot = 6,
                            weeks = (1..8).toSet(), // 后 8 周不上
                        ),
                    ),
                ),
            ),
            mode = ImportMode.SYNC,
            sourceType = ImportSourceType.PROVIDER,
            sourceName = "教务系统",
            ownerKey = OwnerKey.SELF,
        )

        val session = coursesOf(courseId).single()
        assertEquals(
            WeekMask.fromWeeks((1..8).toSet()).bits,
            session.weekMask.bits,
        )
    }

    @Test
    fun 合并模式仍然不删_老行为保持不变() = runBlocking {
        val courseId = seedProviderCourse("数据库原理", listOf(Triple(3, 3, 4)))

        val outcome = repo.importCourses(
            semesterId = semesterId,
            courses = listOf(
                ImportedCourse(
                    name = "数据库原理",
                    sessions = listOf(session(4, 3, 4)),
                ),
            ),
            mode = ImportMode.MERGE,
            sourceType = ImportSourceType.PROVIDER,
            sourceName = "教务系统",
            ownerKey = OwnerKey.SELF,
        )

        assertEquals(0, outcome.removedSessions)
        assertEquals("合并模式会把两节都留着", 2, coursesOf(courseId).size)
    }

    @Test
    fun 教务退回的课_整门都不会被自动删() = runBlocking {
        // 这学期退了一门课，教务课表里没有它了。自动同步不该替用户决定删课 ——
        // 各种"临时停开""学期切换"都可能让解析结果少一门，删课是不可逆的。
        val courseId = seedProviderCourse("已退的选修", listOf(Triple(5, 9, 10)))
        val outcome = repo.importCourses(
            semesterId = semesterId,
            courses = listOf(
                ImportedCourse(
                    name = "数据库原理",
                    sessions = listOf(session(3, 3, 4)),
                ),
            ),
            mode = ImportMode.SYNC,
            sourceType = ImportSourceType.PROVIDER,
            sourceName = "教务系统",
            ownerKey = OwnerKey.SELF,
        )

        assertTrue("没有删任何东西", outcome.removedSessions == 0)
        assertEquals("退掉的课还在，用户自己决定删", 1, coursesOf(courseId).size)
    }

    @Test
    fun 同一时间的多段课_自动同步后各归各位() = runBlocking {
        // 这一条是 1.0.9 的正题：人工智能算法导论 周二 3-5 节有两段，
        // 一段 1-9 周在 C-5-222，一段 11/13/15 周在 C-5-360机房。
        // 老版本按「星期+节次」唯一匹配，会把后一段的周次改成 1-9、教室还留着机房的，
        // 于是 11/13/15 周直接没课、1-9 周又跑错教室。
        val source = providerSource()
        val courseId = db.courseDao().insert(
            CourseEntity(
                semesterId = semesterId,
                name = "人工智能算法导论",
                colorArgb = 0xFF3A5BF0,
                ownerKey = OwnerKey.SELF,
                importSourceId = source,
            ),
        )
        // 老版本写坏之后的样子：两段都成了 1-9 周
        db.courseSessionDao().insertAll(
            listOf(
                CourseSessionEntity(
                    courseId = courseId, dayOfWeek = 2, startSlot = 3, endSlot = 5,
                    weekRule = "CUSTOM",
                    weekMask = WeekMask.fromWeeks((1..9).toSet()).bits,
                    locationOverride = "C-5-360机房",
                ),
                CourseSessionEntity(
                    courseId = courseId, dayOfWeek = 2, startSlot = 3, endSlot = 5,
                    weekRule = "CUSTOM",
                    weekMask = WeekMask.fromWeeks((1..9).toSet()).bits,
                    locationOverride = "C-5-222",
                ),
            ),
        )

        repo.importCourses(
            semesterId = semesterId,
            courses = listOf(
                ImportedCourse(
                    name = "人工智能算法导论",
                    sessions = listOf(
                        ImportedSession(2, 3, 5, (1..9).toSet(), "C-5-222"),
                        ImportedSession(2, 3, 5, setOf(11, 13, 15), "C-5-360机房"),
                    ),
                ),
            ),
            mode = ImportMode.SYNC,
            sourceType = ImportSourceType.PROVIDER,
            sourceName = "教务系统",
            ownerKey = OwnerKey.SELF,
        )

        val sessions = coursesOf(courseId).sortedBy { it.weekMask.bits }
        assertEquals("还是两段，不多不少", 2, sessions.size)

        val first = sessions.first { 11 in it.weekMask && 13 in it.weekMask }
        assertEquals("11/13/15 周那段该在机房", "C-5-360机房", first.locationOverride)

        val second = sessions.first { 9 in it.weekMask && 10 !in it.weekMask }
        assertEquals("1-9 周那段该在 222", "C-5-222", second.locationOverride)
    }

    @Test
    fun 用户手改过的教室_自动同步不覆盖() = runBlocking {
        val source = providerSource()
        val courseId = db.courseDao().insert(
            CourseEntity(
                semesterId = semesterId,
                name = "数字电路",
                colorArgb = 0xFF3A5BF0,
                ownerKey = OwnerKey.SELF,
                importSourceId = source,
            ),
        )
        db.courseSessionDao().insertAll(
            listOf(
                CourseSessionEntity(
                    courseId = courseId, dayOfWeek = 2, startSlot = 5, endSlot = 6,
                    weekRule = "ALL",
                    weekMask = WeekMask.fromWeeks((1..16).toSet()).bits,
                    locationOverride = "临时换到 D-1-101",
                    locationManual = true,
                ),
            ),
        )

        repo.importCourses(
            semesterId = semesterId,
            courses = listOf(
                ImportedCourse(
                    name = "数字电路",
                    sessions = listOf(session(2, 5, 6, "C-5-215")),
                ),
            ),
            mode = ImportMode.SYNC,
            sourceType = ImportSourceType.PROVIDER,
            sourceName = "教务系统",
            ownerKey = OwnerKey.SELF,
        )

        assertEquals(
            "用户自己写的教室是他的备注，教务不许盖",
            "临时换到 D-1-101",
            coursesOf(courseId).single().locationOverride,
        )
    }

    @Test
    fun 同一时间重复的幽灵时段_自动同步后只留教务那一条() = runBlocking {
        // 老版本按「星期+节次」唯一匹配，把同时间的另一段周次改坏，
        // 反复同步几次之后库里会留下两条 (周二 3-5, 1-9 周) 只差教室的记录。
        // 现在 SYNC 是整段重写：教务说只有一条，库里就只能有一条。
        val source = providerSource()
        val courseId = db.courseDao().insert(
            CourseEntity(
                semesterId = semesterId,
                name = "人工智能算法导论",
                colorArgb = 0xFF3A5BF0,
                ownerKey = OwnerKey.SELF,
                importSourceId = source,
            ),
        )
        db.courseSessionDao().insertAll(
            listOf(
                CourseSessionEntity(
                    courseId = courseId, dayOfWeek = 2, startSlot = 3, endSlot = 5,
                    weekRule = "CUSTOM",
                    weekMask = WeekMask.fromWeeks((1..9).toSet()).bits,
                    locationOverride = "C-5-222",
                ),
                CourseSessionEntity(
                    courseId = courseId, dayOfWeek = 2, startSlot = 3, endSlot = 5,
                    weekRule = "CUSTOM",
                    weekMask = WeekMask.fromWeeks((1..9).toSet()).bits,
                    locationOverride = "C-5-360机房",
                ),
            ),
        )

        repo.importCourses(
            semesterId = semesterId,
            courses = listOf(
                ImportedCourse(
                    name = "人工智能算法导论",
                    sessions = listOf(ImportedSession(2, 3, 5, (1..9).toSet(), "C-5-222")),
                ),
            ),
            mode = ImportMode.SYNC,
            sourceType = ImportSourceType.PROVIDER,
            sourceName = "教务系统",
            ownerKey = OwnerKey.SELF,
        )

        val sessions = coursesOf(courseId)
        assertEquals("幽灵时段要清掉，只留教务那一条", 1, sessions.size)
        assertEquals("C-5-222", sessions.single().locationOverride)
    }

    @Test
    fun 无课表课程_会进课程列表但没有时段() = runBlocking {
        // 「工程项目实践1」这学期选了、教务没排时间。
        // 以前导入时被直接跳过，用户翻课表找不到，只能认为 App 漏课。
        repo.importCourses(
            semesterId = semesterId,
            courses = listOf(
                ImportedCourse(
                    name = "工程项目实践1",
                    teacher = "郑斯凯",
                    note = "无课表课程（实践课程）",
                    sessions = emptyList(),
                    scheduled = false,
                ),
            ),
            mode = ImportMode.SYNC,
            sourceType = ImportSourceType.PROVIDER,
            sourceName = "教务系统",
            ownerKey = OwnerKey.SELF,
        )

        val courses = db.courseDao().getAllInSemester(semesterId, OwnerKey.SELF)
        assertEquals("课程本身要留下", 1, courses.size)
        assertEquals("工程项目实践1", courses.single().name)
        assertEquals("没有固定时间就该是 0 个时段", 0, coursesOf(courses.single().id).size)
    }
}
