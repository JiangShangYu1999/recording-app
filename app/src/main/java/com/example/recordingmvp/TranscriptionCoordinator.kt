package com.example.recordingmvp

import android.database.sqlite.SQLiteException
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class TranscriptionCoordinator(
    private val repositoryAfterStartup: suspend () -> TranscriptionRepository,
    private val executions: TranscriptionExecutions,
    private val drain: Mutex,
    private val filesDir: File,
    private val transcriber: SpeechTranscriber,
    private val clock: () -> Long = System::currentTimeMillis
) {
    /** Runs a snapshot of due jobs and returns how many attempts committed an outcome. */
    suspend fun runDueJobsOnce(): Int = withContext(Dispatchers.IO) {
        drain.withLock {
            val repository = repositoryAfterStartup()
            repository.dueJobs(clock()).count { job -> execute(repository, job) }
        }
    }

    /** Explicit generation runs the selected recording without scheduling unrelated recordings. */
    suspend fun runRequestedJob(recordingId: Long, expectedJobId: Long?): Boolean = withContext(Dispatchers.IO) {
        val repository = repositoryAfterStartup()
        val id = repository.requestManual(recordingId, expectedJobId, clock()) ?: return@withContext false
        drain.withLock {
            val job = repository.dueJobs(clock()).firstOrNull { it.id == id && it.status == AiJobStatus.QUEUED.name }
                ?: return@withLock false
            execute(repository, job)
        }
    }

    private suspend fun execute(repository: TranscriptionRepository, job: AiJobEntity): Boolean =
        executions.track(job.recordingId) {
            if (job.status == AiJobStatus.FAILED.name && !repository.retry(job.id, clock())) return@track false
            // Keep the claim and receipt of its token together if the caller cancels.
            val attempt = withContext(NonCancellable) { repository.start(job.id, clock()) } ?: return@track false
            try {
                ensureActive()
                val recording = repository.recording(job.recordingId)
                val outcome = if (recording == null || !readableAudio(recording)) {
                    TranscriptionOutcome.Failure(TranscriptionError.AUDIO_UNAVAILABLE, retryable = false)
                } else {
                    transcribe(job.id, recording)
                }
                ensureActive()
                publish(repository, attempt, outcome)
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) {
                    try {
                        repository.cancelAttempt(attempt, clock())
                    } catch (cleanup: Exception) {
                        cancel.addSuppressed(cleanup)
                    }
                }
                throw cancel
            }
        }

    private fun readableAudio(recording: RecordingEntity): Boolean {
        val file = File(recording.path)
        return try {
            recording.fileName == "${recording.id}.m4a" && file.name == recording.fileName &&
                isRecordingFile(filesDir, file) && file.canRead()
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private suspend fun transcribe(jobId: Long, recording: RecordingEntity): TranscriptionOutcome = try {
        transcriber.transcribe(TranscriptionRequest(
            jobId, recording.id, recording.fileName, recording.path, recording.mime, recording.durationMs
        ))
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        TranscriptionOutcome.Failure(TranscriptionError.TRANSCRIPTION_FAILED, retryable = true)
    }

    private suspend fun publish(
        repository: TranscriptionRepository, attempt: TranscriptionAttempt, outcome: TranscriptionOutcome
    ): Boolean = when (outcome) {
        is TranscriptionOutcome.Failure -> repository.fail(attempt, outcome, clock())
        is TranscriptionOutcome.Success -> try {
            repository.complete(attempt, outcome, clock())
        } catch (_: IllegalArgumentException) {
            repository.fail(attempt, TranscriptionOutcome.Failure(
                TranscriptionError.TRANSCRIPTION_FAILED, retryable = false
            ), clock())
        } catch (_: SQLiteException) {
            repository.fail(attempt, TranscriptionOutcome.Failure(
                TranscriptionError.TRANSCRIPTION_FAILED, retryable = true
            ), clock())
        }
    }
}
