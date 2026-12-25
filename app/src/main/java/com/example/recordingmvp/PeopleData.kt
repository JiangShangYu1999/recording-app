package com.example.recordingmvp

import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity
internal data class Person(
    @PrimaryKey(autoGenerate = true) val id: Long = 0, val name: String,
    val createdAt: Long, val updatedAt: Long,
    @ColumnInfo(defaultValue = "''") val note: String = "",
    @ColumnInfo(defaultValue = "''") val tags: String = "",
    @ColumnInfo(defaultValue = "0") val color: Int = 0,
    @ColumnInfo(defaultValue = "'NORMAL'") val preference: String = "NORMAL"
)

@Entity(foreignKeys = [
    ForeignKey(entity = Person::class, parentColumns = ["id"], childColumns = ["personId"], onDelete = ForeignKey.CASCADE),
    ForeignKey(entity = RecordingEntity::class, parentColumns = ["id"], childColumns = ["recordingId"], onDelete = ForeignKey.CASCADE)
], indices = [Index("recordingId"), Index(value = ["personId", "recordingId", "startMs", "endMs"], unique = true)])
internal data class PersonVoiceprint(
    @PrimaryKey(autoGenerate = true) val id: Long = 0, val personId: Long, val recordingId: Long,
    val speaker: Int, val startMs: Long, val endMs: Long, val vector: ByteArray,
    val dimension: Int, val modelVersion: String, val source: String, val createdAt: Long
)

@Entity(primaryKeys = ["recordingId", "speaker"], foreignKeys = [
    ForeignKey(entity = Person::class, parentColumns = ["id"], childColumns = ["personId"], onDelete = ForeignKey.CASCADE),
    ForeignKey(entity = RecordingEntity::class, parentColumns = ["id"], childColumns = ["recordingId"], onDelete = ForeignKey.CASCADE)
], indices = [Index("personId")])
internal data class SpeakerPersonMatch(
    val recordingId: Long, val speaker: Int, val personId: Long, val matchSource: String,
    val confidence: Float?, val updatedAt: Long
)

internal data class PersonRow(val id: Long, val name: String, val samples: Int, val recordings: Int,
    val note: String, val tags: String, val color: Int, val preference: String, val sampleMs: Long, val sources: Int)
internal data class SampleRow(val id: Long, val recordingId: Long, val title: String,
    val startMs: Long, val endMs: Long, val source: String)
internal data class PersonLine(val recordingId: Long, val title: String, val speaker: Int,
    val segmentId: Long, val startMs: Long, val endMs: Long, val text: String, val timings: String,
    @Relation(parentColumn = "recordingId", entityColumn = "recordingId") val turns: List<SpeakerTurn>)
internal data class NamedMatch(@Embedded val match: SpeakerPersonMatch, val name: String, val preference: String = "NORMAL")

@Dao
internal interface PeopleDao {
    @Query("""SELECT p.id,p.name,p.note,p.tags,p.color,p.preference,
        (SELECT COALESCE(sum(endMs-startMs),0) FROM PersonVoiceprint WHERE personId=p.id) AS sampleMs,
        (SELECT count(DISTINCT recordingId) FROM PersonVoiceprint WHERE personId=p.id) AS sources,
        (SELECT count(*) FROM PersonVoiceprint WHERE personId=p.id) AS samples,
        (SELECT count(DISTINCT recordingId) FROM SpeakerPersonMatch
         WHERE personId=p.id AND matchSource!='CANDIDATE') AS recordings
        FROM Person p ORDER BY p.updatedAt DESC,p.id DESC""")
    fun list(): Flow<List<PersonRow>>

    @Query("""SELECT * FROM RecordingEntity WHERE id IN (SELECT recordingId FROM SpeakerPersonMatch
        WHERE personId=:person AND matchSource!='CANDIDATE') ORDER BY createdAt DESC""")
    fun recordings(person: Long): Flow<List<RecordingEntity>>

    @Query("SELECT m.*,p.name,p.preference FROM SpeakerPersonMatch m JOIN Person p ON p.id=m.personId WHERE recordingId=:id")
    fun matches(id: Long): Flow<List<NamedMatch>>

    @Query("SELECT * FROM SpeakerTurn WHERE recordingId=:id ORDER BY startMs,endMs,speaker,manual")
    suspend fun snapshot(id: Long): List<SpeakerTurn>

    @Query("""SELECT EXISTS(SELECT 1 FROM SpeakerName WHERE recordingId=:id)
        OR EXISTS(SELECT 1 FROM SpeakerTurn WHERE recordingId=:id AND manual=1)
        OR EXISTS(SELECT 1 FROM SpeakerPersonMatch WHERE recordingId=:id AND matchSource='MANUAL')""")
    suspend fun hasEdits(id: Long): Boolean

    @Query("SELECT * FROM SpeakerPersonMatch WHERE recordingId=:id AND speaker=:speaker")
    suspend fun match(id: Long, speaker: Int): SpeakerPersonMatch?

    @Query("""UPDATE Person SET name=:name,note=:note,tags=:tags,color=:color,preference=:preference,
        updatedAt=:now WHERE id=:id""")
    suspend fun edit(id: Long, name: String, note: String, tags: String, color: Int, preference: String, now: Long): Int

    @Query("""SELECT v.id,v.recordingId,r.title,v.startMs,v.endMs,v.source FROM PersonVoiceprint v
        JOIN RecordingEntity r ON v.recordingId=r.id WHERE personId=:person ORDER BY v.id DESC""")
    fun samples(person: Long): Flow<List<SampleRow>>

    @Query("DELETE FROM PersonVoiceprint WHERE id=:sample AND personId=:person")
    suspend fun removeSample(person: Long, sample: Long): Int

    @Transaction
    @Query("""SELECT r.id AS recordingId,r.title,m.speaker,s.id AS segmentId,s.startMs,s.endMs,s.text,s.timings
        FROM SpeakerPersonMatch m JOIN RecordingEntity r ON m.recordingId=r.id
        JOIN TranscriptSegmentEntity s ON s.jobId=(SELECT MAX(id) FROM AiJobEntity
        WHERE recordingId=r.id AND type='TRANSCRIPTION' AND status='SUCCEEDED')
        WHERE m.personId=:person AND m.matchSource!='CANDIDATE' AND s.text LIKE :pattern ESCAPE '!'
        ORDER BY r.createdAt DESC,s.startMs""")
    fun lines(person: Long, pattern: String): Flow<List<PersonLine>>

    @Query("UPDATE SpeakerPersonMatch SET personId=:target WHERE personId=:from")
    suspend fun moveLinks(from: Long, target: Long)

    @Query("UPDATE PersonVoiceprint SET personId=:target WHERE personId=:from")
    suspend fun moveSamples(from: Long, target: Long)

    @Query("SELECT * FROM Person WHERE id=:id")
    suspend fun person(id: Long): Person?

    @Transaction
    suspend fun merge(from: Long, target: Long) {
        require(from != target && person(target) != null && person(from) != null)
        moveLinks(from, target)
        moveSamples(from, target)
        prune(excessTemplates(templates(target)))
        check(remove(from) == 1)
    }

    @Insert suspend fun create(person: Person): Long
    @Query("UPDATE Person SET name=:name,updatedAt=:now WHERE id=:person")
    suspend fun rename(person: Long, name: String, now: Long): Int
    @Query("DELETE FROM Person WHERE id=:person")
    suspend fun remove(person: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun link(match: SpeakerPersonMatch)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun suggest(match: SpeakerPersonMatch)

    @Query("DELETE FROM SpeakerPersonMatch WHERE recordingId=:id AND speaker=:speaker")
    suspend fun unlink(id: Long, speaker: Int)

    @Query("DELETE FROM SpeakerName WHERE recordingId=:id AND speaker=:speaker")
    suspend fun clearName(id: Long, speaker: Int)

    @Query("SELECT * FROM PersonVoiceprint WHERE recordingId!=:id AND modelVersion=:version")
    suspend fun references(id: Long, version: String): List<PersonVoiceprint>

    @Query("SELECT * FROM PersonVoiceprint WHERE personId=:person")
    suspend fun templates(person: Long): List<PersonVoiceprint>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun add(sample: PersonVoiceprint)
    @Delete suspend fun prune(samples: List<PersonVoiceprint>)

    @Query("DELETE FROM PersonVoiceprint WHERE recordingId=:id AND speaker=:speaker")
    suspend fun forgetGroup(id: Long, speaker: Int)

    @Query("DELETE FROM PersonVoiceprint WHERE recordingId=:id AND speaker!=:speaker AND startMs<:end AND endMs>:start")
    suspend fun forgetConflict(id: Long, speaker: Int, start: Long, end: Long)
}

internal val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE Person ADD COLUMN note TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE Person ADD COLUMN tags TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE Person ADD COLUMN color INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE Person ADD COLUMN preference TEXT NOT NULL DEFAULT 'NORMAL'")
        db.query("PRAGMA foreign_key_check").use { check(!it.moveToFirst()) }
    }
}

internal val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TABLE Person (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            name TEXT NOT NULL, createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL)""")
        val parents = """FOREIGN KEY(personId) REFERENCES Person(id) ON DELETE CASCADE,
            FOREIGN KEY(recordingId) REFERENCES RecordingEntity(id) ON DELETE CASCADE"""
        db.execSQL("""CREATE TABLE PersonVoiceprint (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            personId INTEGER NOT NULL, recordingId INTEGER NOT NULL, speaker INTEGER NOT NULL,
            startMs INTEGER NOT NULL, endMs INTEGER NOT NULL, vector BLOB NOT NULL,
            dimension INTEGER NOT NULL, modelVersion TEXT NOT NULL, source TEXT NOT NULL,
            createdAt INTEGER NOT NULL, $parents)""")
        db.execSQL("CREATE INDEX index_PersonVoiceprint_recordingId ON PersonVoiceprint(recordingId)")
        db.execSQL("""CREATE UNIQUE INDEX index_PersonVoiceprint_personId_recordingId_startMs_endMs
            ON PersonVoiceprint(personId,recordingId,startMs,endMs)""")
        db.execSQL("""CREATE TABLE SpeakerPersonMatch (recordingId INTEGER NOT NULL, speaker INTEGER NOT NULL,
            personId INTEGER NOT NULL, matchSource TEXT NOT NULL, confidence REAL, updatedAt INTEGER NOT NULL,
            PRIMARY KEY(recordingId,speaker), $parents)""")
        db.execSQL("CREATE INDEX index_SpeakerPersonMatch_personId ON SpeakerPersonMatch(personId)")
        db.query("PRAGMA foreign_key_check").use { check(!it.moveToFirst()) }
    }
}
