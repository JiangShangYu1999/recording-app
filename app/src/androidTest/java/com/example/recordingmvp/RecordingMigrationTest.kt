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

    @Test fun migrateV3KeepsTranscriptsAndCascadesSpeakerData() {
        helper.createDatabase(databaseName, 3).use { db ->
            db.execSQL("""INSERT INTO RecordingEntity VALUES
                (1,'旧标题','1.m4a','/test/1.m4a','audio/mp4',3000,123,1,2,'Saved','mic',NULL,1)""")
            db.execSQL("""INSERT INTO AiJobEntity
                (id,recordingId,type,status,attemptCount,maxAttempts,createdAt,updatedAt,startedAt,finishedAt)
                VALUES (2,1,'TRANSCRIPTION','SUCCEEDED',2,3,11,15,12,15)""")
            db.execSQL("INSERT INTO TranscriptSegmentEntity VALUES (3,2,0,100,2100,'旧稿',15)")
        }
        helper.runMigrationsAndValidate(databaseName, 4, true, MIGRATION_3_4).use { db ->
            db.execSQL("PRAGMA foreign_keys=ON")
            db.query("""SELECT * FROM RecordingEntity r JOIN AiJobEntity j ON r.id=j.recordingId
                JOIN TranscriptSegmentEntity s ON j.id=s.jobId WHERE r.title='旧标题' AND r.titleIsCustom=1
                AND r.path='/test/1.m4a' AND j.attemptCount=2 AND j.maxAttempts=3 AND j.startedAt=12
                AND j.finishedAt=15 AND j.status='SUCCEEDED' AND s.text='旧稿' AND s.startMs=100
                AND s.endMs=2100""").use { assertEquals(1, it.count) }
            db.execSQL("INSERT INTO SpeakerName VALUES(1,1,'小张')")
            db.execSQL("INSERT INTO SpeakerTurn VALUES(1,100,2100,1,1)")
            db.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
            db.execSQL("DELETE FROM RecordingEntity WHERE id=1")
            for (table in listOf("SpeakerName","SpeakerTurn","AiJobEntity","TranscriptSegmentEntity")) {
                db.query("SELECT * FROM $table").use { assertEquals(0, it.count) }
            }
        }
    }

    @Test fun migrateV4PreservesExistingRowsWithoutInferringIdentities() {
        helper.createDatabase(databaseName, 4).use { db ->
            db.execSQL("""INSERT INTO RecordingEntity VALUES
                (1,'旧标题','1.m4a','/test/1.m4a','audio/mp4',3000,123,1,2,'Saved','mic',NULL,1)""")
            db.execSQL("""INSERT INTO AiJobEntity
                (id,recordingId,type,status,attemptCount,maxAttempts,createdAt,updatedAt,startedAt,finishedAt)
                VALUES (2,1,'TRANSCRIPTION','SUCCEEDED',2,3,11,15,12,15)""")
            db.execSQL("INSERT INTO TranscriptSegmentEntity VALUES (3,2,0,100,2100,'旧稿',15)")
            db.execSQL("INSERT INTO SpeakerName VALUES(1,1,'小张')")
            db.execSQL("INSERT INTO SpeakerTurn VALUES(1,100,2100,1,1)")
        }
        helper.runMigrationsAndValidate(databaseName, 5, true, MIGRATION_4_5).use { db ->
            db.query("""SELECT * FROM RecordingEntity r JOIN AiJobEntity j ON j.recordingId=r.id
                JOIN TranscriptSegmentEntity s ON s.jobId=j.id JOIN SpeakerName n ON n.recordingId=r.id
                JOIN SpeakerTurn t ON t.recordingId=r.id AND t.speaker=n.speaker
                WHERE r.path='/test/1.m4a' AND r.title='旧标题' AND j.status='SUCCEEDED' AND s.text='旧稿'
                AND n.name='小张' AND t.manual=1 AND t.startMs=100 AND t.endMs=2100""").use { assertEquals(1, it.count) }
            for (table in listOf("Person","SpeakerPersonMatch","PersonVoiceprint")) {
                db.query("SELECT * FROM $table").use { assertEquals(0, it.count) }
            }
            db.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
        }
    }

    @Test fun v7KeepsOldTextAndManualSpeakerCorrections() {
        helper.createDatabase(databaseName, 6).use { db ->
            db.execSQL("""INSERT INTO RecordingEntity VALUES
                (1,'旧标题','1.m4a','/test/1.m4a','audio/mp4',3000,123,1,2,'Saved','mic',NULL,1)""")
            db.execSQL("""INSERT INTO AiJobEntity
                (id,recordingId,type,status,attemptCount,maxAttempts,createdAt,updatedAt,startedAt,finishedAt)
                VALUES (2,1,'TRANSCRIPTION','SUCCEEDED',2,3,11,15,12,15)""")
            db.execSQL("INSERT INTO TranscriptSegmentEntity VALUES (3,2,0,100,2100,'旧稿',15)")
            db.execSQL("INSERT INTO SpeakerTurn VALUES(1,100,2100,1,1)")
            db.execSQL("INSERT INTO SpeakerName VALUES(1,1,'小张')")
        }
        helper.runMigrationsAndValidate(databaseName, 7, true, MIGRATION_6_7).use { db ->
            db.query("""SELECT * FROM TranscriptSegmentEntity s JOIN AiJobEntity j ON s.jobId=j.id
                JOIN SpeakerTurn t ON t.recordingId=j.recordingId JOIN SpeakerName n ON n.recordingId=t.recordingId
                WHERE s.text='旧稿' AND s.timings='' AND t.manual=1 AND n.name='小张'""").use { assertEquals(1,it.count) }
            db.query("PRAGMA foreign_key_check").use { assertEquals(0,it.count) }
        }
    }

    @Test fun v6PreservesProfilesLinksAndSampleBytes() {
        helper.createDatabase(databaseName, 5).use { db ->
            db.execSQL("""INSERT INTO RecordingEntity VALUES
                (1,'旧标题','1.m4a','/test/1.m4a','audio/mp4',3000,123,1,2,'Saved','mic',NULL,1)""")
            db.execSQL("INSERT INTO Person VALUES(2,'小张',1,2)")
            db.execSQL("INSERT INTO SpeakerPersonMatch VALUES(1,1,2,'MANUAL',NULL,2)")
            db.execSQL("INSERT INTO PersonVoiceprint VALUES(3,2,1,1,0,3000,X'0000803F',1,'camp','MANUAL_NAME',2)")
        }
        helper.runMigrationsAndValidate(databaseName, 6, true, MIGRATION_5_6).use { db ->
            db.query("""SELECT * FROM Person p JOIN SpeakerPersonMatch m ON p.id=m.personId
                JOIN PersonVoiceprint v ON v.personId=p.id JOIN RecordingEntity r ON r.id=v.recordingId
                WHERE p.name='小张' AND p.note='' AND p.tags='' AND p.color=0 AND p.preference='NORMAL'
                AND m.matchSource='MANUAL' AND r.path='/test/1.m4a' AND hex(v.vector)='0000803F'""")
                .use { assertEquals(1, it.count) }
            db.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
        }
    }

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
