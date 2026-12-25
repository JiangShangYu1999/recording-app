package com.example.recordingmvp

import androidx.room.withTransaction

internal data class TranscriptionAttempt(val jobId: Long, val number: Int)

internal class TranscriptionRepository(private val db: RecordingDb) {
    private val dao = db.transcription()
    private val activeStatuses = AiJobRules.activeStatuses.map { it.name }

    fun watchLatest(recordingId: Long) = dao.watchLatest(recordingId, TYPE)

    fun watchSuccessfulSegments(recordingId: Long) =
        dao.watchSuccessfulSegments(recordingId, TYPE, AiJobStatus.SUCCEEDED.name)

    // Only the app's startup Deferred and recovery tests construct this entry point.
    class Startup(db: RecordingDb) {
        val repository = TranscriptionRepository(db)

        suspend fun recoverInterruptedJobs(now: Long): Int = repository.recoverInterruptedJobs(now)
    }

    private suspend fun recoverInterruptedJobs(now: Long): Int = db.withTransaction {
        val interrupted = TranscriptionOutcome.Failure(TranscriptionError.ENGINE_UNAVAILABLE, retryable = true)
        dao.jobsWithStatus(TYPE, AiJobStatus.PROCESSING.name).count { job ->
            markFailed(job, interrupted, now)
        }
    }

    suspend fun dueJobs(now: Long) =
        dao.dueJobs(TYPE, AiJobStatus.QUEUED.name, AiJobStatus.FAILED.name, now)

    suspend fun recording(id: Long) = dao.recording(id)

    /**
     * Reuses an active task or the latest failed task for automatic scheduling.
     * Retry a failed task through [retry] when its delay has elapsed. No background
     * timer runs here. A user-requested new attempt chain would need a separate entry point.
     */
    suspend fun enqueue(recordingId: Long, now: Long): Long? = db.withTransaction {
        // Keep the checks and insert in one transaction to serialize concurrent enqueues.
        dao.activeJob(recordingId, TYPE, activeStatuses)?.let { return@withTransaction it }
        val latest = dao.latestJob(recordingId, TYPE)
        if (latest?.status == AiJobStatus.FAILED.name) return@withTransaction latest.id
        insertQueued(recordingId, now)
    }

    /** Applies a tap to the task the user saw. Repeated taps cannot create another active attempt. */
    suspend fun requestManual(recordingId: Long, expectedJobId: Long?, now: Long): Long? = db.withTransaction {
        dao.activeJob(recordingId, TYPE, activeStatuses)?.let { active ->
            val job = dao.job(active)
            if (job?.status == AiJobStatus.WAITING_RESOURCE.name && job.id == expectedJobId) {
                transition(job, AiJobStatus.QUEUED, now)
            }
            return@withTransaction active
        }
        val latest = dao.latestJob(recordingId, TYPE)
        if (latest?.id != expectedJobId) return@withTransaction null
        if (latest?.status == AiJobStatus.FAILED.name && latest.availableAt != null &&
            transition(latest, AiJobStatus.QUEUED, now)) return@withTransaction latest.id
        // A deliberate tap can start a new chain after cancellation or permanent failure.
        insertQueued(recordingId, now)
    }

    private suspend fun insertQueued(recordingId: Long, now: Long): Long? {
        if (!dao.recordingExists(recordingId)) return null
        return dao.insertJob(AiJobEntity(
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
                endMs = segment.endMs, text = segment.text, createdAt = now, timings = segment.timings
            )
        })
        true
    }

    suspend fun fail(
        attempt: TranscriptionAttempt, outcome: TranscriptionOutcome.Failure, now: Long
    ): Boolean = db.withTransaction {
        val job = processing(attempt) ?: return@withTransaction false
        markFailed(job, outcome, now)
    }

    suspend fun retry(jobId: Long, now: Long): Boolean = db.withTransaction {
        val job = job(jobId)?.takeIf { it.status == AiJobStatus.FAILED.name }
            ?: return@withTransaction false
        val availableAt = job.availableAt ?: return@withTransaction false
        if (now < availableAt) return@withTransaction false
        if (dao.activeJob(job.recordingId, TYPE, activeStatuses) != null) return@withTransaction false
        transition(job, AiJobStatus.QUEUED, now, availableAt = availableAt)
    }

    suspend fun cancel(jobId: Long, now: Long): Boolean = db.withTransaction {
        val job = job(jobId) ?: return@withTransaction false
        transition(job, AiJobStatus.CANCELLED, now)
    }

    suspend fun cancelAttempt(attempt: TranscriptionAttempt, now: Long): Boolean = db.withTransaction {
        val job = processing(attempt) ?: return@withTransaction false
        transition(job, AiJobStatus.CANCELLED, now)
    }

    private suspend fun job(id: Long) = dao.job(id)?.takeIf { it.type == TYPE }

    private suspend fun processing(attempt: TranscriptionAttempt) = job(attempt.jobId)?.takeIf {
        it.status == AiJobStatus.PROCESSING.name && it.attemptCount == attempt.number
    }

    private suspend fun markFailed(job: AiJobEntity, outcome: TranscriptionOutcome.Failure, now: Long): Boolean {
        val availableAt = AiJobRules.retryAvailableAt(now, job.attemptCount, job.maxAttempts, outcome.retryable)
        return transition(job, AiJobStatus.FAILED, now, availableAt, outcome)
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
