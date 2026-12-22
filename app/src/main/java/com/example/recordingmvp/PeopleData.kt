package com.example.recordingmvp

import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity
internal data class Person(
    @PrimaryKey(autoGenerate = true) val id: Long = 0, val name: String,
    val createdAt: Long, val updatedAt: Long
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

internal data class PersonRow(val id: Long, val name: String, val samples: Int, val recordings: Int)
internal data class NamedMatch(@Embedded val match: SpeakerPersonMatch, val name: String)

@Dao
internal interface PeopleDao {
    @Query("""SELECT p.id,p.name,
        (SELECT count(*) FROM PersonVoiceprint WHERE personId=p.id) AS samples,
        (SELECT count(DISTINCT recordingId) FROM SpeakerPersonMatch
         WHERE personId=p.id AND matchSource!='CANDIDATE') AS recordings
        FROM Person p ORDER BY p.updatedAt DESC,p.id DESC""")
    fun list(): Flow<List<PersonRow>>

    @Query("""SELECT * FROM RecordingEntity WHERE id IN (SELECT recordingId FROM SpeakerPersonMatch
        WHERE personId=:person AND matchSource!='CANDIDATE') ORDER BY createdAt DESC""")
    fun recordings(person: Long): Flow<List<RecordingEntity>>

    @Query("SELECT m.*,p.name FROM SpeakerPersonMatch m JOIN Person p ON p.id=m.personId WHERE recordingId=:id")
    fun matches(id: Long): Flow<List<NamedMatch>>

    @Query("SELECT * FROM SpeakerTurn WHERE recordingId=:id ORDER BY startMs,endMs,speaker,manual")
    suspend fun snapshot(id: Long): List<SpeakerTurn>

    @Query("""SELECT EXISTS(SELECT 1 FROM SpeakerName WHERE recordingId=:id)
        OR EXISTS(SELECT 1 FROM SpeakerTurn WHERE recordingId=:id AND manual=1)
        OR EXISTS(SELECT 1 FROM SpeakerPersonMatch WHERE recordingId=:id AND matchSource='MANUAL')""")
    suspend fun hasEdits(id: Long): Boolean

    @Query("SELECT * FROM SpeakerPersonMatch WHERE recordingId=:id AND speaker=:speaker")
    suspend fun match(id: Long, speaker: Int): SpeakerPersonMatch?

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

