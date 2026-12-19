package com.example.recordingmvp

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecordingMigrationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val databaseName = "migration-test-${UUID.randomUUID()}.db"

    @get:Rule
    val helper = MigrationTestHelper(instrumentation, RecordingDb::class.java)

    @After
    fun deleteTestDatabase() {
        instrumentation.targetContext.deleteDatabase(databaseName)
    }

    @Test
    fun preservesRecordingWithError() = verifyMigration("保存中断")

    @Test
    fun preservesRecordingWithNullError() = verifyMigration(null)

    private fun verifyMigration(error: String?) {
        val legacy = RecordingEntity(
            id = 1001L, title = "迁移验证录音", fileName = "1001.m4a",
            path = "/test-fixtures/1001.m4a", mime = "audio/mp4", durationMs = 12345L,
            bytes = 98765L, createdAt = 1001L, updatedAt = 13346L,
            status = if (error == null) "Saved" else "Failed",
            source = "系统默认设备", error = error
        )

        helper.createDatabase(databaseName, 1).use { db ->
            db.execSQL(
                """
                INSERT INTO RecordingEntity
                (id, title, fileName, path, mime, durationMs, bytes, createdAt, updatedAt, status, source, error)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                arrayOf(
                    legacy.id, legacy.title, legacy.fileName, legacy.path, legacy.mime,
                    legacy.durationMs, legacy.bytes, legacy.createdAt, legacy.updatedAt,
                    legacy.status, legacy.source, legacy.error
                )
            )
        }

        helper.runMigrationsAndValidate(databaseName, 2, true, MIGRATION_1_2).use { db ->
            db.query("SELECT * FROM RecordingEntity").use { row ->
                assertEquals(1, row.count)
                row.moveToFirst()
                fun string(column: String) = row.getString(row.getColumnIndexOrThrow(column))
                fun long(column: String) = row.getLong(row.getColumnIndexOrThrow(column))
                assertEquals(legacy.id, long("id"))
                assertEquals(legacy.title, string("title"))
                assertEquals(legacy.fileName, string("fileName"))
                assertEquals(legacy.path, string("path"))
                assertEquals(legacy.mime, string("mime"))
                assertEquals(legacy.durationMs, long("durationMs"))
                assertEquals(legacy.bytes, long("bytes"))
                assertEquals(legacy.createdAt, long("createdAt"))
                assertEquals(legacy.updatedAt, long("updatedAt"))
                assertEquals(legacy.status, string("status"))
                assertEquals(legacy.source, string("source"))
                assertEquals(legacy.error, string("error"))
                assertEquals(0L, long("titleIsCustom"))
            }
        }
    }
}
