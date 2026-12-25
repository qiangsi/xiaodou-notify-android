package com.xiaodou.notify.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlinx.coroutines.runBlocking
import java.io.File

/** v1.0.32：Room 迁移回归测试（v1→v2），需 ./gradlew connectedAndroidTest 执行。 */
@RunWith(AndroidJUnit4::class)
class AppDatabaseMigrationTest {

    private val v1CreateSql = """
        CREATE TABLE notifications (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            packageName TEXT NOT NULL,
            appName TEXT NOT NULL,
            titleEnc TEXT NOT NULL,
            textEnc TEXT NOT NULL,
            timestamp INTEGER NOT NULL,
            channel TEXT,
            result TEXT NOT NULL,
            filterReason TEXT,
            score INTEGER NOT NULL,
            marked INTEGER,
            removedReason TEXT,
            bigTextEnc TEXT
        )
    """.trimIndent()

    @Test
    fun migrateV1ToV2KeepsHistory() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val name = "migration_v1_to_v2.db"
        ctx.deleteDatabase(name)
        val path = File(ctx.filesDir.parentFile, "databases/$name")
        path.parentFile?.mkdirs()
        val legacy = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(path, null)
        legacy.execSQL(v1CreateSql)
        legacy.execSQL("CREATE INDEX index_notifications_timestamp ON notifications(timestamp)")
        legacy.execSQL("CREATE INDEX index_notifications_packageName ON notifications(packageName)")
        legacy.execSQL("INSERT INTO notifications (packageName, appName, titleEnc, textEnc, timestamp, result, score) VALUES ('com.demo', 'Demo', 'enc', 'enc', 1000, 'kept', 0)")
        legacy.execSQL("CREATE TABLE rules (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, enabled INTEGER NOT NULL, packageNames TEXT NOT NULL, keywordInclude TEXT NOT NULL, keywordExclude TEXT NOT NULL, timeStartMin INTEGER NOT NULL, timeEndMin INTEGER NOT NULL, daysOfWeek TEXT NOT NULL, chargingOnly INTEGER NOT NULL, screenOffOnly INTEGER NOT NULL, action TEXT NOT NULL, actionParam TEXT NOT NULL, priority INTEGER NOT NULL, createdAt INTEGER NOT NULL)")
        legacy.execSQL("CREATE TABLE ai_feedback (id INTEGER PRIMARY KEY AUTOINCREMENT, packageName TEXT NOT NULL, textEnc TEXT NOT NULL, label INTEGER NOT NULL, timestamp INTEGER NOT NULL)")
        legacy.execSQL("PRAGMA user_version = 1")
        legacy.close()

        val db = Room.databaseBuilder(ctx, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_1_2)
            .build()
        try {
            assertEquals(1, runBlocking { db.notificationDao().countAll() })
            val cols = db.query("PRAGMA table_info(notifications)", null)
            cols.use { c ->
                val names = mutableSetOf<String>()
                while (c.moveToNext()) names.add(c.getString(c.getColumnIndexOrThrow("name")))
                assertTrue(names.contains("sysKey"))
                assertTrue(names.contains("category"))
            }
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }
}
