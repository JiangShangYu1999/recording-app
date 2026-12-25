package com.example.recordingmvp

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(
    foreignKeys = [ForeignKey(
        entity = RecordingEntity::class, parentColumns = ["id"], childColumns = ["recordingId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("recordingId"), Index(value = ["recordingId", "type", "createdAt"])]
)
internal data class AiJobEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val recordingId: Long,
    val type: String,
    val status: String,
    @ColumnInfo(defaultValue = "0") val attemptCount: Int = 0,
    @ColumnInfo(defaultValue = "${AiJobRules.DEFAULT_MAX_ATTEMPTS}") val maxAttempts: Int = AiJobRules.DEFAULT_MAX_ATTEMPTS,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val availableAt: Long? = null
)

@Entity(
    foreignKeys = [ForeignKey(
        entity = AiJobEntity::class, parentColumns = ["id"], childColumns = ["jobId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("jobId"), Index(value = ["jobId", "sequence"], unique = true)]
)
internal data class TranscriptSegmentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val jobId: Long,
    val sequence: Int,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val createdAt: Long,
    @ColumnInfo(defaultValue = "''") val timings: String = ""
)

internal val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE TranscriptSegmentEntity ADD COLUMN timings TEXT NOT NULL DEFAULT ''")
        db.query("PRAGMA foreign_key_check").use { check(!it.moveToFirst()) }
    }
}

internal val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS AiJobEntity (
                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                recordingId INTEGER NOT NULL, type TEXT NOT NULL, status TEXT NOT NULL,
                attemptCount INTEGER NOT NULL DEFAULT 0,
                maxAttempts INTEGER NOT NULL DEFAULT ${AiJobRules.DEFAULT_MAX_ATTEMPTS},
                errorCode TEXT, errorMessage TEXT, createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL,
                startedAt INTEGER, finishedAt INTEGER, availableAt INTEGER,
                FOREIGN KEY(recordingId) REFERENCES RecordingEntity(id) ON UPDATE NO ACTION ON DELETE CASCADE
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS index_AiJobEntity_recordingId ON AiJobEntity(recordingId)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_AiJobEntity_recordingId_type_createdAt ON AiJobEntity(recordingId, type, createdAt)")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS TranscriptSegmentEntity (
                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, jobId INTEGER NOT NULL,
                sequence INTEGER NOT NULL, startMs INTEGER NOT NULL, endMs INTEGER NOT NULL,
                text TEXT NOT NULL, createdAt INTEGER NOT NULL,
                FOREIGN KEY(jobId) REFERENCES AiJobEntity(id) ON UPDATE NO ACTION ON DELETE CASCADE
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS index_TranscriptSegmentEntity_jobId ON TranscriptSegmentEntity(jobId)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_TranscriptSegmentEntity_jobId_sequence ON TranscriptSegmentEntity(jobId, sequence)")
    }
}

private const val LATEST_JOB_QUERY = """
    SELECT * FROM AiJobEntity WHERE recordingId = :recordingId AND type = :type
    ORDER BY id DESC LIMIT 1
"""

@Dao
internal interface TranscriptionDao {
    @Query("UPDATE TranscriptSegmentEntity SET timings=:times WHERE id=:id AND jobId=:job AND timings='' AND text=:text")
    suspend fun fillTimes(id: Long, job: Long, text: String, times: String): Int

    @Query("SELECT EXISTS(SELECT 1 FROM RecordingEntity WHERE id = :id)")
    suspend fun recordingExists(id: Long): Boolean

    @Query("SELECT * FROM RecordingEntity WHERE id = :id")
    suspend fun recording(id: Long): RecordingEntity?

    @Query("SELECT * FROM AiJobEntity WHERE id = :id")
    suspend fun job(id: Long): AiJobEntity?

    @Query("SELECT * FROM AiJobEntity WHERE type = :type AND status = :status")
    suspend fun jobsWithStatus(type: String, status: String): List<AiJobEntity>

    @Query("""
        SELECT * FROM AiJobEntity
        WHERE type = :type AND attemptCount < maxAttempts AND (
            (status = :queued AND (availableAt IS NULL OR availableAt <= :now))
            OR (status = :failed AND availableAt <= :now)
        )
        ORDER BY id ASC
    """)
    suspend fun dueJobs(type: String, queued: String, failed: String, now: Long): List<AiJobEntity>

    @Query("""
        SELECT id FROM AiJobEntity WHERE recordingId = :recordingId AND type = :type AND status IN (:statuses)
        ORDER BY id DESC LIMIT 1
    """)
    suspend fun activeJob(recordingId: Long, type: String, statuses: List<String>): Long?

    @Insert
    suspend fun insertJob(job: AiJobEntity): Long

    @Query(LATEST_JOB_QUERY)
    suspend fun latestJob(recordingId: Long, type: String): AiJobEntity?

    @Query(LATEST_JOB_QUERY)
    fun watchLatest(recordingId: Long, type: String): Flow<AiJobEntity?>

    @Query("""
        SELECT * FROM TranscriptSegmentEntity WHERE jobId = (
            SELECT id FROM AiJobEntity WHERE recordingId = :recordingId AND type = :type AND status = :status
            ORDER BY id DESC LIMIT 1
        ) ORDER BY sequence ASC
    """)
    fun watchSuccessfulSegments(recordingId: Long, type: String, status: String): Flow<List<TranscriptSegmentEntity>>

    @Query("""
        UPDATE AiJobEntity SET status = :status, attemptCount = :attemptCount, updatedAt = :updatedAt,
            startedAt = :startedAt, finishedAt = :finishedAt, availableAt = :availableAt,
            errorCode = :errorCode, errorMessage = :errorMessage
        WHERE id = :id AND status = :expectedStatus AND attemptCount = :expectedAttempt
    """)
    suspend fun updateStatus(
        id: Long, expectedStatus: String, expectedAttempt: Int, status: String, attemptCount: Int,
        updatedAt: Long, startedAt: Long?, finishedAt: Long?, availableAt: Long?,
        errorCode: String?, errorMessage: String?
    ): Int

    @Insert
    suspend fun insertSegments(segments: List<TranscriptSegmentEntity>)
}
