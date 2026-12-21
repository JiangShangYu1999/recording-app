package com.example.recordingmvp

import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TranscriptionRepositoryTest {
    private lateinit var db: RecordingDb
    private lateinit var repository: TranscriptionRepository
    private val recording = RecordingEntity(
        id = 1001, title = "测试录音", fileName = "1001.m4a", path = "/test/1001.m4a",
        mime = "audio/mp4", durationMs = 100, bytes = 10, createdAt = 1, updatedAt = 1,
        status = "Saved", source = "测试"
    )
    private val success = TranscriptionOutcome.Success(listOf(
        TranscriptionSegmentDraft(1, 10, 20, "第二句"),
        TranscriptionSegmentDraft(0, 0, 10, "第一句")
    ))
    private val failure = TranscriptionOutcome.Failure(TranscriptionError.ENGINE_UNAVAILABLE, retryable = true)

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, RecordingDb::class.java).build()
        repository = TranscriptionRepository(db)
        runBlocking { db.recordings().insert(recording) }
    }

    @After
    fun tearDown() = db.close()

    @Test fun concurrentEnqueueReusesQueuedWaitingAndProcessingJob() = runBlocking {
        val ids = coroutineScope {
            List(8) { async { repository.enqueue(recording.id, 1) } }.awaitAll()
        }
        val id = requireNotNull(ids.first())
        assertEquals(setOf(id), ids.toSet())
        assertTrue(repository.waitForResource(id, 2))
        assertEquals(id, repository.enqueue(recording.id, 3))
        val attempts = coroutineScope { List(4) { async { repository.start(id, 4) } }.awaitAll() }
        assertEquals(listOf(TranscriptionAttempt(id, 1)), attempts.filterNotNull())
        assertEquals(id, repository.enqueue(recording.id, 5))
        assertEquals(1, rowCount("AiJobEntity"))
        assertNull(repository.enqueue(recording.id + 1, 5))
    }

    @Test fun successPublishesOrderedSegmentsAlongsideFinishedTask() = runBlocking {
        val attempt = start()
        assertTrue(repository.complete(attempt, success, 3))
        val latest = requireNotNull(repository.watchLatest(recording.id).first())
        assertEquals(AiJobStatus.SUCCEEDED.name, latest.status)
        assertEquals(1, latest.attemptCount)
        assertEquals(2L, latest.startedAt)
        assertEquals(3L, latest.finishedAt)
        assertEquals(listOf("第一句", "第二句"), repository.watchSuccessfulSegments(recording.id).first().map { it.text })
        assertFalse(repository.complete(attempt, success, 4))
        assertEquals(2, rowCount("TranscriptSegmentEntity"))
        val next = repository.enqueue(recording.id, 5)
        assertNotEquals(attempt.jobId, next)
        assertEquals(next, repository.watchLatest(recording.id).first()?.id)
        assertEquals(2, repository.watchSuccessfulSegments(recording.id).first().size)
    }

    @Test fun latestTaskAndLatestSuccessfulSegmentsFollowInsertionOrderAfterClockRollback() = runBlocking {
        val first = start(100)
        assertTrue(repository.complete(first, success, 102))
        val second = start(10)
        assertTrue(second.jobId > first.jobId)
        assertEquals(second.jobId, repository.watchLatest(recording.id).first()?.id)
        assertEquals(listOf(first.jobId, first.jobId),
            repository.watchSuccessfulSegments(recording.id).first().map { it.jobId })

        val laterSuccess = TranscriptionOutcome.Success(listOf(
            TranscriptionSegmentDraft(1, 10, 20, "新第二句"),
            TranscriptionSegmentDraft(0, 0, 10, "新第一句")
        ))
        assertTrue(repository.complete(second, laterSuccess, 12))
        assertEquals(listOf("新第一句", "新第二句"),
            repository.watchSuccessfulSegments(recording.id).first().map { it.text })
    }

    @Test fun failedSegmentInsertRollsBackStatusAndAllSegments() = runBlocking {
        val attempt = start()
        db.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER reject_second_segment BEFORE INSERT ON TranscriptSegmentEntity
            WHEN NEW.sequence = 1 BEGIN SELECT RAISE(ABORT, 'test segment failure'); END
        """.trimIndent())
        try {
            repository.complete(attempt, success, 3)
            fail("Expected the second insert to abort")
        } catch (_: SQLiteException) {
            assertEquals(AiJobStatus.PROCESSING.name, db.transcription().job(attempt.jobId)?.status)
            assertEquals(0, rowCount("TranscriptSegmentEntity"))
        }
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_second_segment")
        assertTrue(repository.complete(attempt, success, 4))
    }

    @Test fun recordingDeletionCascadesThroughCompletedAndRunningJobs() = runBlocking {
        assertTrue(repository.complete(start(), success, 3))
        val running = start(4)
        assertEquals(2, rowCount("AiJobEntity"))
        assertEquals(2, rowCount("TranscriptSegmentEntity"))
        assertEquals(1, db.library().remove(recording.id, recording.fileName))
        assertEquals(0, rowCount("RecordingEntity"))
        assertEquals(0, rowCount("AiJobEntity"))
        assertEquals(0, rowCount("TranscriptSegmentEntity"))
        assertFalse(repository.complete(running, success, 6))
        assertFalse(repository.fail(running, failure, 6))
        assertNull(repository.enqueue(recording.id, 6))
        assertEquals(0, rowCount("AiJobEntity"))
        assertEquals(0, rowCount("TranscriptSegmentEntity"))
    }

    @Test fun deletedJobCannotWriteBackEvenIfRecordingStillExists() = runBlocking {
        val attempt = start()
        db.openHelper.writableDatabase.execSQL("DELETE FROM AiJobEntity WHERE id = ?", arrayOf(attempt.jobId))
        val replacement = start(3)
        assertNotEquals(attempt.jobId, replacement.jobId)
        assertFalse(repository.complete(attempt, success, 5))
        assertEquals(1, rowCount("RecordingEntity"))
        assertEquals(1, rowCount("AiJobEntity"))
        assertEquals(0, rowCount("TranscriptSegmentEntity"))
    }

    @Test fun cancelledOrWrongAttemptCannotPublish() = runBlocking {
        val attempt = start()
        assertFalse(repository.complete(attempt.copy(number = 0), success, 3))
        assertTrue(repository.cancel(attempt.jobId, 4))
        assertFalse(repository.complete(attempt, success, 5))
        assertFalse(repository.fail(attempt, failure, 5))
        assertNull(repository.start(attempt.jobId, 6))
        assertEquals(AiJobStatus.CANCELLED.name, db.transcription().job(attempt.jobId)?.status)
        assertEquals(0, rowCount("TranscriptSegmentEntity"))
    }

    @Test fun retryRespectsBackoffAndRejectsOldAttemptAfterASecondStart() = runBlocking {
        val first = start()
        assertTrue(repository.fail(first, failure, 3))
        val failed = requireNotNull(db.transcription().job(first.jobId))
        assertEquals("ENGINE_UNAVAILABLE", failed.errorCode)
        assertEquals(TranscriptionError.ENGINE_UNAVAILABLE.displayMessage, failed.errorMessage)
        assertEquals(3L, failed.finishedAt)
        assertEquals(30_003L, failed.availableAt)
        assertEquals(first.jobId, repository.enqueue(recording.id, 4))
        assertEquals(1, rowCount("AiJobEntity"))
        assertEquals(failed, db.transcription().job(first.jobId))
        assertFalse(repository.retry(first.jobId, 30_002))
        assertNull(repository.start(first.jobId, 30_002))
        assertEquals(first.jobId, repository.enqueue(recording.id, 30_003))
        assertEquals(failed, db.transcription().job(first.jobId))
        assertTrue(repository.retry(first.jobId, 30_003))
        assertTrue(repository.waitForResource(first.jobId, 30_003))
        assertTrue(repository.requeueWaiting(first.jobId, 30_003))
        assertNull(repository.start(first.jobId, 30_002))
        val second = requireNotNull(repository.start(first.jobId, 30_003))
        assertEquals(2, second.number)
        assertFalse(repository.complete(first, success, 30_004))
        assertFalse(repository.fail(first, failure, 30_004))
        assertTrue(repository.fail(second, failure, 30_005))
        assertFalse(repository.retry(first.jobId, 90_004))
        assertTrue(repository.retry(first.jobId, 90_005))
        val third = requireNotNull(repository.start(first.jobId, 90_005))
        assertEquals(3, third.number)
        assertTrue(repository.fail(third, failure, 90_006))
        assertNull(db.transcription().job(first.jobId)?.availableAt)
        assertFalse(repository.retry(first.jobId, 190_000))
        assertEquals(first.jobId, repository.enqueue(recording.id, 190_000))
        assertEquals(1, rowCount("AiJobEntity"))
        assertEquals(3, db.transcription().job(first.jobId)?.attemptCount)
        assertEquals(AiJobStatus.FAILED.name, db.transcription().job(first.jobId)?.status)
    }

    @Test fun permanentFailureAndAnotherActiveJobBlockRetry() = runBlocking {
        val first = start()
        assertTrue(repository.fail(first, failure, 3))
        // An older app could create an active job alongside a failed one.
        val secondId = db.transcription().insertJob(AiJobEntity(
            recordingId = recording.id, type = "TRANSCRIPTION", status = AiJobStatus.QUEUED.name,
            createdAt = 4, updatedAt = 4
        ))
        val second = requireNotNull(repository.start(secondId, 5))
        assertEquals(second.jobId, repository.enqueue(recording.id, 30_003))
        assertFalse(repository.retry(first.jobId, 30_003))
        assertTrue(repository.fail(second, failure.copy(retryable = false), 30_004))
        assertNull(db.transcription().job(second.jobId)?.availableAt)
        assertFalse(repository.retry(second.jobId, 30_005))
        assertEquals(second.jobId, repository.enqueue(recording.id, 30_005))
        assertEquals(2, rowCount("AiJobEntity"))
        assertTrue(repository.retry(first.jobId, 30_005))
    }

    private suspend fun start(now: Long = 1): TranscriptionAttempt {
        val id = requireNotNull(repository.enqueue(recording.id, now))
        return requireNotNull(repository.start(id, now + 1))
    }

    private fun rowCount(table: String): Int =
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $table").use { row ->
            check(row.moveToFirst())
            row.getInt(0)
        }
}
