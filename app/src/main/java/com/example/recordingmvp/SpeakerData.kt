package com.example.recordingmvp

import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

internal const val SPEAKER_TYPE = "SPEAKER_DIARIZATION"

@Entity(primaryKeys = ["recordingId", "speaker"], foreignKeys = [
    ForeignKey(entity = RecordingEntity::class, parentColumns = ["id"], childColumns = ["recordingId"],
        onDelete = ForeignKey.CASCADE)
])
internal data class SpeakerName(val recordingId: Long, val speaker: Int, val name: String)

// 0 means uncertain. Manual intervals survive replacement of transcript jobs.
@Entity(primaryKeys = ["recordingId", "startMs", "endMs", "speaker", "manual"], foreignKeys = [
    ForeignKey(entity = RecordingEntity::class, parentColumns = ["id"], childColumns = ["recordingId"],
        onDelete = ForeignKey.CASCADE)
])
internal data class SpeakerTurn(
    val recordingId: Long, val startMs: Long, val endMs: Long, val speaker: Int, val manual: Boolean = false
)

internal val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TABLE SpeakerName (recordingId INTEGER NOT NULL, speaker INTEGER NOT NULL,
            name TEXT NOT NULL, PRIMARY KEY(recordingId,speaker),
            FOREIGN KEY(recordingId) REFERENCES RecordingEntity(id) ON DELETE CASCADE)""")
        db.execSQL("""CREATE TABLE SpeakerTurn (recordingId INTEGER NOT NULL, startMs INTEGER NOT NULL,
            endMs INTEGER NOT NULL, speaker INTEGER NOT NULL, manual INTEGER NOT NULL,
            PRIMARY KEY(recordingId,startMs,endMs,speaker,manual),
            FOREIGN KEY(recordingId) REFERENCES RecordingEntity(id) ON DELETE CASCADE)""")
    }
}

@Dao
internal interface SpeakerDao {
    @Query("SELECT * FROM SpeakerName WHERE recordingId=:id")
    fun names(id: Long): Flow<List<SpeakerName>>

    @Query("SELECT * FROM SpeakerTurn WHERE recordingId=:id ORDER BY startMs")
    fun turns(id: Long): Flow<List<SpeakerTurn>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun rename(name: SpeakerName)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(turns: List<SpeakerTurn>)

    @Query("""SELECT * FROM SpeakerTurn WHERE recordingId=:id AND manual=1
        AND startMs < :end AND endMs > :start""")
    suspend fun overlapping(id: Long, start: Long, end: Long): List<SpeakerTurn>

    @Delete
    suspend fun remove(turns: List<SpeakerTurn>)

    @Transaction
    suspend fun correct(id: Long, start: Long, end: Long, speaker: Int) {
        require(speaker in 0..3 && end > start)
        val previous = overlapping(id, start, end)
        remove(previous)
        val edits = mutableListOf(SpeakerTurn(id, start, end, speaker, true))
        for (turn in previous) {
            if (turn.startMs < start) edits.add(turn.copy(endMs = start))
            if (turn.endMs > end) edits.add(turn.copy(startMs = end))
        }
        insert(edits)
    }

    @Query("""SELECT EXISTS(SELECT 1 FROM TranscriptSegmentEntity s JOIN AiJobEntity j ON j.id=s.jobId
        WHERE j.recordingId=:id AND j.type='TRANSCRIPTION' AND j.status='SUCCEEDED')""")
    suspend fun hasTranscript(id: Long): Boolean

    @Query("""UPDATE AiJobEntity SET status=:status, finishedAt=:now, updatedAt=:now, errorMessage=:error
        WHERE type='SPEAKER_DIARIZATION' AND status='PROCESSING' AND (id=:job OR :job IS NULL)""")
    suspend fun finish(job: Long?, status: String, now: Long, error: String?): Int
}

internal fun Map<Int, String>.label(who: Int): String =
    if (who in 1..3) this[who] ?: "说话人 ${'A' + (who - 1)}" else "说话人不确定"

internal fun List<SpeakerTurn>.speakerAt(start: Long, end: Long): Int {
    if (end <= start) return 0
    val automatic = LongArray(4)
    val manual = LongArray(4)
    for (turn in this) {
        val overlap = minOf(end, turn.endMs) - maxOf(start, turn.startMs)
        if (overlap > 0) (if (turn.manual) manual else automatic)[turn.speaker] += overlap
    }
    val duration = end - start
    val weights = if (manual.sum() >= duration * .5) manual else automatic
    val best = weights.indices.maxBy { weights[it] }
    return if (weights[best] >= duration * .35 && weights[best] >= weights.sum() * .65) best else 0
}
