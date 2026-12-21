package com.example.recordingmvp

import androidx.room.withTransaction

internal data class TranscriptionAttempt(val jobId: Long, val number: Int)

internal class TranscriptionRepository(private val db: RecordingDb) {
    private val dao = db.transcription()
    private val activeStatuses = AiJobRules.activeStatuses.map { it.name }

    fun watchLatest(recordingId: Long) = dao.watchLatest(recordingId, TYPE)

    fun watchSuccessfulSegments(recordingId: Long) =
        dao.watchSuccessfulSegments(recordingId, TYPE, AiJobStatus.SUCCEEDED.name)

    // Checking and inserting in the same write transaction also serializes concurrent enqueues.
    suspend fun enqueue(recordingId: Long, now: Long): Long? = db.withTransaction {
        dao.activeJob(recordingId, TYPE, activeStatuses)?.let { return@withTransaction it }
        if (!dao.recordingExists(recordingId)) return@withTransaction null
        dao.insertJob(AiJobEntity(
            recordingId = recordingId, type = TYPE, status = AiJobStatus.QUEUED.name,
            createdAt = now, updatedAt = now
        ))
    }

    suspend fun waitForResource(jobId: Long, now: Long): Boolean = db.withTransaction {
        val job = job(jobId) ?: return@withTransaction false
        transition(job, AiJobStatus.WAITING_RESOURCE, now, availableAt = job.availableAt)
    }

    suspend fun requeueWaiting(jobId: Long, now: Long): Boolean = db.withTransaction {
        val job = job(jobId)?.takeIf { it.status == AiJobStatus.WAITING_RESOURCE.name }
            ?: return@withTransaction false
        transition(job, AiJobStatus.QUEUED, now, availableAt = job.availableAt)
    }

    suspend fun start(jobId: Long, now: Long): TranscriptionAttempt? = db.withTransaction {
        val job = job(jobId) ?: return@withTransaction null
        if (job.availableAt?.let { now < it } == true) return@withTransaction null
        if (!transition(job, AiJobStatus.PROCESSING, now)) return@withTransaction null
        TranscriptionAttempt(jobId, job.attemptCount + 1)
    }

    suspend fun complete(
        attempt: TranscriptionAttempt, outcome: TranscriptionOutcome.Success, now: Long
    ): Boolean = db.withTransaction {
        val job = processing(attempt) ?: return@withTransaction false
        if (!transition(job, AiJobStatus.SUCCEEDED, now)) return@withTransaction false
        dao.insertSegments(validatedSegments(outcome.segments).map { segment ->
            TranscriptSegmentEntity(
                jobId = job.id, sequence = segment.sequence, startMs = segment.startMs,
                endMs = segment.endMs, text = segment.text, createdAt = now
            )
        })
        true
    }

    suspend fun fail(
        attempt: TranscriptionAttempt, outcome: TranscriptionOutcome.Failure, now: Long
    ): Boolean = db.withTransaction {
        val job = processing(attempt) ?: return@withTransaction false
        val availableAt = AiJobRules.retryAvailableAt(now, job.attemptCount, job.maxAttempts, outcome.retryable)
        transition(job, AiJobStatus.FAILED, now, availableAt, outcome)
    }

    suspend fun retry(jobId: Long, now: Long): Boolean = db.withTransaction {
        val job = job(jobId)?.takeIf { it.status == AiJobStatus.FAILED.name && it.availableAt != null }
            ?: return@withTransaction false
        if (dao.activeJob(job.recordingId, TYPE, activeStatuses) != null) return@withTransaction false
        transition(job, AiJobStatus.QUEUED, now, availableAt = job.availableAt)
    }

    suspend fun cancel(jobId: Long, now: Long): Boolean = db.withTransaction {
        val job = job(jobId) ?: return@withTransaction false
        transition(job, AiJobStatus.CANCELLED, now)
    }

    private suspend fun job(id: Long) = dao.job(id)?.takeIf { it.type == TYPE }

    private suspend fun processing(attempt: TranscriptionAttempt) = job(attempt.jobId)?.takeIf {
        it.status == AiJobStatus.PROCESSING.name && it.attemptCount == attempt.number
    }

    private suspend fun transition(
        job: AiJobEntity, target: AiJobStatus, now: Long, availableAt: Long? = null,
        failure: TranscriptionOutcome.Failure? = null
    ): Boolean {
        if (!AiJobRules.canTransition(AiJobStatus.valueOf(job.status), target, job.attemptCount, job.maxAttempts)) {
            return false
        }
        val starting = target == AiJobStatus.PROCESSING
        val pending = target == AiJobStatus.QUEUED || target == AiJobStatus.WAITING_RESOURCE
        return dao.updateStatus(
            id = job.id, expectedStatus = job.status, expectedAttempt = job.attemptCount, status = target.name,
            attemptCount = if (starting) job.attemptCount + 1 else job.attemptCount, updatedAt = now,
            startedAt = when {
                starting -> now
                pending -> null
                else -> job.startedAt
            },
            finishedAt = if (starting || pending) null else now,
            availableAt = availableAt, errorCode = failure?.errorCode, errorMessage = failure?.errorMessage
        ) == 1
    }

    private companion object {
        const val TYPE = "TRANSCRIPTION"
    }
}
