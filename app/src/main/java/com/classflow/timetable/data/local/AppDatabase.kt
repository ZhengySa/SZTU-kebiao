package com.classflow.timetable.data.local

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

/**
 * 数据库版本 2。
 *
 * 迁移纪律：以后任何字段变更都必须写 Migration 并配迁移测试。
 * 绝对禁止 fallbackToDestructiveMigration()——它会静默清空用户的课表。
 *
 * v2：course 增加 owner_key（见 MIGRATION_1_2），用于「情侣课表」。
 * v3：节次表换成学校真实作息 15 节（见 MIGRATION_2_3），修掉晚课下课时间算错的问题。
 * v4：清掉课程级地点里的拼接串（见 MIGRATION_3_4），地点改为按时段存。
 * v5：时段增加 location_manual（见 MIGRATION_4_5），区分"教务给的教室"和"用户手填的"。
 */
@Database(
    entities = [
        SemesterEntity::class,
        TimeSlotEntity::class,
        ImportSourceEntity::class,
        CourseEntity::class,
        CourseSessionEntity::class,
    ],
    version = 5,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun semesterDao(): SemesterDao
    abstract fun timeSlotDao(): TimeSlotDao
    abstract fun courseDao(): CourseDao
    abstract fun courseSessionDao(): CourseSessionDao
    abstract fun importSourceDao(): ImportSourceDao
}
