package com.classflow.timetable.data.repository

import androidx.room.withTransaction
import com.classflow.timetable.data.local.AppDatabase
import com.classflow.timetable.data.local.CourseDao
import com.classflow.timetable.data.local.CourseEntity
import com.classflow.timetable.data.local.CourseSessionDao
import com.classflow.timetable.data.local.CourseSessionEntity
import com.classflow.timetable.data.local.DefaultData
import com.classflow.timetable.data.local.ImportSourceDao
import com.classflow.timetable.data.local.ImportSourceEntity
import com.classflow.timetable.data.local.SemesterDao
import com.classflow.timetable.data.local.SemesterEntity
import com.classflow.timetable.data.local.TimeSlotDao
import com.classflow.timetable.data.mapper.toDomain
import com.classflow.timetable.data.mapper.toEntity
import com.classflow.timetable.domain.imports.ImportOutcome
import com.classflow.timetable.domain.imports.ImportedCourse
import com.classflow.timetable.domain.model.Course
import com.classflow.timetable.domain.model.CourseSession
import com.classflow.timetable.domain.model.ImportMode
import com.classflow.timetable.domain.model.ImportSourceType
import com.classflow.timetable.domain.model.ScheduledSession
import com.classflow.timetable.domain.model.Semester
import com.classflow.timetable.domain.model.TimeSlot
import com.classflow.timetable.domain.model.WeekMask
import com.classflow.timetable.domain.model.WeekRuleType
import com.classflow.timetable.domain.repository.TimetableRepository
import com.classflow.timetable.domain.sync.ScheduleChangeNotifier
import com.classflow.timetable.domain.usecase.SessionMergePlan
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TimetableRepositoryImpl @Inject constructor(
    private val db: AppDatabase,
    private val semesterDao: SemesterDao,
    private val timeSlotDao: TimeSlotDao,
    private val courseDao: CourseDao,
    private val sessionDao: CourseSessionDao,
    private val importSourceDao: ImportSourceDao,
    private val notifier: ScheduleChangeNotifier,
) : TimetableRepository {

    // ---------- 学期 ----------
    override fun observeActiveSemester(): Flow<Semester?> =
        semesterDao.observeActive().map { it?.toDomain() }

    override fun observeSemesters(): Flow<List<Semester>> =
        semesterDao.observeAll().map { list -> list.map { it.toDomain() } }

    override suspend fun getActiveSemester(): Semester? = semesterDao.getActive()?.toDomain()

    override suspend fun upsertSemester(semester: Semester): Long {
        val id = db.withTransaction {
            if (semester.id == 0L) {
                semesterDao.insert(semester.toEntity())
            } else {
                semesterDao.update(semester.toEntity())
                semester.id
            }
        }
        notifier.notifyScheduleChanged()
        return id
    }

    override suspend fun setWeekOverride(semesterId: Long, week: Int?) {
        semesterDao.setWeekOverride(semesterId, week, System.currentTimeMillis())
        notifier.notifyScheduleChanged()
    }

    override suspend fun switchActiveSemester(semesterId: Long) {
        db.withTransaction {
            semesterDao.clearActive()
            semesterDao.activate(semesterId)
        }
        notifier.notifyScheduleChanged()
    }

    override suspend fun createSemester(name: String, startDate: LocalDate, totalWeeks: Int): Long {
        val id = db.withTransaction {
            semesterDao.insert(
                SemesterEntity(
                    name = name,
                    startDate = startDate,
                    totalWeeks = totalWeeks,
                    isActive = false,
                )
            )
        }
        notifier.notifyScheduleChanged()
        return id
    }

    // ---------- 节次 ----------
    override fun observeTimeSlots(): Flow<List<TimeSlot>> =
        timeSlotDao.observeAll().map { list -> list.map { it.toDomain() } }

    override suspend fun getTimeSlots(): List<TimeSlot> = timeSlotDao.getAll().map { it.toDomain() }

    override suspend fun upsertTimeSlot(slot: TimeSlot) {
        if (slot.id == 0L) {
            timeSlotDao.insert(slot.toEntity())
        } else {
            timeSlotDao.update(slot.toEntity())
        }
        notifier.notifyScheduleChanged()
    }

    override suspend fun upsertTimeSlots(slots: List<TimeSlot>) {
        timeSlotDao.insertAll(slots.map { it.toEntity() })
        notifier.notifyScheduleChanged()
    }

    override suspend fun resetTimeSlots() {
        db.withTransaction {
            timeSlotDao.deleteAll()
            timeSlotDao.insertAll(DefaultData.defaultSlots())
        }
        notifier.notifyScheduleChanged()
    }

    override suspend fun replaceTimeSlots(slots: List<TimeSlot>) {
        if (slots.isEmpty()) return
        db.withTransaction {
            timeSlotDao.deleteAll()
            timeSlotDao.insertAll(slots.map { it.toEntity().copy(id = 0L) })
        }
        notifier.notifyScheduleChanged()
    }

    // ---------- 课程 / 时段 ----------
    override fun observeSchedule(
        semesterId: Long,
        ownerKey: String,
    ): Flow<List<ScheduledSession>> =
        sessionDao.observeSchedule(semesterId, ownerKey).map { rows -> rows.map { it.toDomain() } }

    override fun observeCourse(courseId: Long): Flow<Course?> =
        courseDao.observeById(courseId).map { it?.toDomain() }

    override fun observeSessionsOfCourse(courseId: Long): Flow<List<CourseSession>> =
        sessionDao.observeByCourse(courseId).map { list -> list.map { it.toDomain() } }

    override suspend fun getCourse(courseId: Long): Course? = courseDao.getById(courseId)?.toDomain()

    override suspend fun getSessionsOfCourse(courseId: Long): List<CourseSession> =
        sessionDao.getByCourse(courseId).map { it.toDomain() }

    /**
     * 保存课程 + 整体替换它的时段，全程在一个事务里：
     * 中途失败不会留下「课程存了但时段没存」的半条数据。
     *
     * 时段 id 会被保留（显式 id 插入），这样提醒的 PendingIntent requestCode 不会漂移。
     */
    override suspend fun saveCourse(course: Course, sessions: List<CourseSession>): Long {
        val courseId = db.withTransaction {
            val now = System.currentTimeMillis()
            val id = if (course.id == 0L) {
                courseDao.insert(course.toEntity(now))
            } else {
                courseDao.update(course.toEntity(now))
                course.id
            }

            // 先留一份旧的：用来判断这次的教室是"用户改的"还是"原样保存"。
            // 用户在编辑页只是把课程名改了个字，不该把所有教室都标成"手填"，
            // 否则以后教务真改了教室，自动同步就再也跟不过来了。
            val previous = sessionDao.getByCourse(id)
            sessionDao.deleteByCourse(id)
            if (sessions.isNotEmpty()) {
                sessionDao.insertAll(
                    sessions.map { session ->
                        val old = previous.firstOrNull {
                            it.dayOfWeek == session.dayOfWeek &&
                                it.startSlot == session.startSlot &&
                                it.endSlot == session.endSlot
                        }
                        val manual = when {
                            old == null -> !session.locationOverride.isNullOrBlank()
                            old.locationManual -> true
                            else -> old.locationOverride?.trim() != session.locationOverride?.trim()
                        }
                        session.toEntity(id, now).copy(locationManual = manual)
                    },
                )
            }
            id
        }
        notifier.notifyScheduleChanged()
        return courseId
    }

    override suspend fun deleteCourse(courseId: Long) {
        // 外键 ON DELETE CASCADE 会连带删掉 course_session
        courseDao.deleteById(courseId)
        notifier.notifyScheduleChanged()
    }

    // ---------- 导入 ----------

    override suspend fun importCourses(
        semesterId: Long,
        courses: List<ImportedCourse>,
        mode: ImportMode,
        sourceType: ImportSourceType,
        sourceName: String,
        ownerKey: String,
    ): ImportOutcome {
        val outcome = db.withTransaction {
            val now = System.currentTimeMillis()

            val existingByName = if (mode == ImportMode.MERGE || mode == ImportMode.SYNC) {
                courseDao.getAllInSemester(semesterId, ownerKey).associateBy { it.name }
            } else {
                emptyMap()
            }
            if (mode == ImportMode.OVERWRITE) {
                // 只清同一个归属的：给 TA 导入课表不能把自己的课删了
                courseDao.deleteBySemester(semesterId, ownerKey)
            }

            val sourceId = importSourceDao.insert(
                ImportSourceEntity(
                    type = sourceType.name,
                    displayName = sourceName,
                    importedAt = now,
                    mode = mode.name,
                    itemCount = courses.size,
                )
            )

            var insertedCourses = 0
            var insertedSessions = 0
            var updatedCourses = 0
            var repairedSessions = 0
            var removedSessions = 0
            var skipped = 0

            // 「以教务为准」只对教务自己写进来的课生效（CSV / ICS / 手动新建都不算）。
            val providerSource = mode == ImportMode.SYNC &&
                sourceType == ImportSourceType.PROVIDER

            courses.forEachIndexed { index, imported ->
                if (imported.sessions.isEmpty()) {
                    skipped++
                    return@forEachIndexed
                }

                val existing = existingByName[imported.name]
                if (existing != null) {
                    // 同名视为同一门课：不新增课程，但要把这次拿到的信息补上去。
                    //
                    // 这条以前是「直接跳过」，于是 1.0.2 之前导入的课永远修不好：
                    // 那些课的教室只存在课程级，时段的 location_override 是空的，
                    // 用户重新同步多少次都还是「地点待填」，只能自己一个个手输。
                    // 具体补哪些由 SessionMergePlan 决定（只补空地点、不删不改用户填过的）。
                    // 这门课本身是不是教务写进来的？
                    // 只有教务的课才允许被教务删时段 —— 用户手建的、CSV/ICS 导入的课
                    // 哪怕跟教务某门课同名，也不能因为教务没写就把它清掉。
                    val courseFromProvider = existing.importSourceId?.let { id ->
                        importSourceDao.getById(id)?.type == ImportSourceType.PROVIDER.name
                    } ?: false
                    val prune = providerSource && courseFromProvider

                    val oldSessions = sessionDao.getByCourse(existing.id)
                    val plan = SessionMergePlan.plan(
                        existing = oldSessions.map {
                            SessionMergePlan.Existing(
                                id = it.id,
                                dayOfWeek = it.dayOfWeek,
                                startSlot = it.startSlot,
                                endSlot = it.endSlot,
                                location = it.locationOverride,
                                weekMask = it.weekMask,
                                manualLocation = it.locationManual,
                            )
                        },
                        incoming = imported.sessions,
                        pruneStale = prune,
                        syncWeeks = prune,
                    )
                    var touched = false

                    if (existing.teacher.isNullOrBlank() && !imported.teacher.isNullOrBlank()) {
                        courseDao.update(existing.copy(teacher = imported.teacher, updatedAt = now))
                        touched = true
                    }

                    // 调课的残留：教务里已经没有这个时间了，删掉。
                    // 与下面的插入互不冲突（stale 的定义就是"不在 incoming 里"）。
                    plan.stales.forEach { sessionId ->
                        sessionDao.deleteById(sessionId)
                        removedSessions++
                        touched = true
                    }

                    plan.patches.forEach { patch ->
                        val session = oldSessions.firstOrNull { it.id == patch.sessionId }
                            ?: return@forEach
                        var next = session
                        if (patch.location != null) {
                            // 教务补上的教室：从此归属教务，下次它改了还能跟过来
                            next = next.copy(locationOverride = patch.location, locationManual = false)
                            repairedSessions++
                        }
                        if (patch.weeks != null) {
                            next = next.copy(
                                weekMask = WeekMask.fromWeeks(patch.weeks).bits,
                                weekRule = guessRule(patch.weeks).name,
                            )
                        }
                        if (next !== session) {
                            sessionDao.update(next.copy(updatedAt = now))
                            touched = true
                        }
                    }

                    plan.inserts.forEach { session ->
                        // 教务新排出来的时段，上次导入时还没有
                        sessionDao.insert(
                            CourseSessionEntity(
                                courseId = existing.id,
                                dayOfWeek = session.dayOfWeek,
                                startSlot = session.startSlot,
                                endSlot = session.endSlot,
                                weekRule = guessRule(session.weeks).name,
                                weekMask = WeekMask.fromWeeks(session.weeks).bits,
                                locationOverride = session.location,
                                createdAt = now,
                                updatedAt = now,
                            )
                        )
                        insertedSessions++
                        touched = true
                    }

                    // 课程级地点只在这门课所有时段同地点时才有意义。
                    // 「人工智能算法导论」这种 1-9 周在 C-5-222、11/13/15 周在 C-5-360机房的课，
                    // 挂任何一个单值都是在骗人 —— 有分歧就清空，让每个时段自己说。
                    val rooms = sessionDao.getByCourse(existing.id)
                        .map { it.locationOverride?.trim()?.takeIf(String::isNotEmpty) }
                    val shared = rooms.distinct().singleOrNull()
                        ?.takeIf { rooms.isNotEmpty() && rooms.all { room -> room != null } }
                    if (shared != existing.defaultLocation) {
                        courseDao.getById(existing.id)?.let { fresh ->
                            courseDao.update(fresh.copy(defaultLocation = shared, updatedAt = now))
                            touched = true
                        }
                    }

                    if (touched) updatedCourses++ else skipped++
                    return@forEachIndexed
                }

                val courseId = courseDao.insert(
                    CourseEntity(
                        semesterId = semesterId,
                        name = imported.name,
                        teacher = imported.teacher,
                        defaultLocation = imported.location,
                        colorArgb = IMPORT_PALETTE[index % IMPORT_PALETTE.size],
                        note = imported.note,
                        importSourceId = sourceId,
                        ownerKey = ownerKey,
                        createdAt = now,
                        updatedAt = now,
                    )
                )

                val sessions = imported.sessions.map { session ->
                    CourseSessionEntity(
                        courseId = courseId,
                        dayOfWeek = session.dayOfWeek,
                        startSlot = session.startSlot,
                        endSlot = session.endSlot,
                        weekRule = guessRule(session.weeks).name,
                        weekMask = WeekMask.fromWeeks(session.weeks).bits,
                        // 每个时段自己的教室；为空说明课表没写，回落到课程级地点
                        locationOverride = session.location,
                        createdAt = now,
                        updatedAt = now,
                    )
                }
                sessionDao.insertAll(sessions)
                insertedCourses++
                insertedSessions += sessions.size
            }

            ImportOutcome(
                insertedCourses = insertedCourses,
                insertedSessions = insertedSessions,
                skippedCourses = skipped,
                mode = mode,
                updatedCourses = updatedCourses,
                repairedSessions = repairedSessions,
                removedSessions = removedSessions,
            )
        }
        notifier.notifyScheduleChanged()
        return outcome
    }

    override suspend fun clearCourses(semesterId: Long, ownerKey: String) {
        db.withTransaction { courseDao.deleteBySemester(semesterId, ownerKey) }
        notifier.notifyScheduleChanged()
    }

    override suspend fun countCourses(semesterId: Long, ownerKey: String): Int =
        courseDao.countInSemester(semesterId, ownerKey)

    override suspend fun countSessionsMissingLocation(semesterId: Long, ownerKey: String): Int =
        sessionDao.countMissingLocation(semesterId, ownerKey)

    /** 只用于「编辑页回显」：把周次集合反推成最简单的那条规则。 */
    private fun guessRule(weeks: Set<Int>): WeekRuleType = when {
        weeks.isEmpty() -> WeekRuleType.CUSTOM
        weeks.all { it % 2 == 1 } -> WeekRuleType.ODD
        weeks.all { it % 2 == 0 } -> WeekRuleType.EVEN
        else -> WeekRuleType.CUSTOM
    }

    private companion object {
        /** 导入时按顺序分配颜色，保证同一批导入的课一眼能区分。 */
        val IMPORT_PALETTE = longArrayOf(
            0xFF3A5BF0, 0xFF00897B, 0xFFE65100, 0xFF8E24AA,
            0xFFC2185B, 0xFF00838F, 0xFF558B2F, 0xFF6D4C41,
        )
    }
}
