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

    @Test
    fun migratesV2CustomTitleAndCreatesEmptyV3Tables() = verifyMigration(null, from = 2, to = 3)

    @Test
    fun migratesV1RecordingThroughV2ToV3() = verifyMigration("保存中断", from = 1, to = 3)

    private fun verifyMigration(error: String?, from: Int = 1, to: Int = 2) {
        val legacy = RecordingEntity(
            id = 1001L, title = "迁移验证录音", fileName = "1001.m4a",
            path = "/test-fixtures/1001.m4a", mime = "audio/mp4", durationMs = 12345L,
            bytes = 98765L, createdAt = 1001L, updatedAt = 13346L,
            status = if (error == null) "Saved" else "Failed",
            source = "系统默认设备", error = error, titleIsCustom = from == 2
        )

        helper.createDatabase(databaseName, from).use { db ->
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
            if (legacy.titleIsCustom) db.execSQL("UPDATE RecordingEntity SET titleIsCustom = 1")
        }

        val migrations = when {
            from == 2 -> arrayOf(MIGRATION_2_3)
            to == 3 -> arrayOf(MIGRATION_1_2, MIGRATION_2_3)
            else -> arrayOf(MIGRATION_1_2)
        }
        helper.runMigrationsAndValidate(databaseName, to, true, *migrations).use { db ->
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
                assertEquals(if (legacy.titleIsCustom) 1L else 0L, long("titleIsCustom"))
            }
            db.query("PRAGMA user_version").use { row ->
                row.moveToFirst()
                assertEquals(to, row.getInt(0))
            }
            if (to == 3) {
                for (table in listOf("AiJobEntity", "TranscriptSegmentEntity")) {
                    db.query("SELECT COUNT(*) FROM $table").use { row ->
                        row.moveToFirst()
                        assertEquals(0, row.getInt(0))
                    }
                }
            }
        }
    }
}
