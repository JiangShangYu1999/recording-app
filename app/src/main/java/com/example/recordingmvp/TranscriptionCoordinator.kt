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
            repository.dueJobs(clock()).count { job -> execute(repository, job) != null }
        }
    }

    /** True only for newly committed, usable text from this explicit request. */
    suspend fun runRequestedJob(
        recordingId: Long, expectedJobId: Long?, language: SpeechLanguage = SpeechLanguage.Chinese,
        reduceNoise: Boolean = DEFAULT_TRANSCRIPT_DENOISE
    ): Boolean = withContext(Dispatchers.IO) {
        val repository = repositoryAfterStartup()
        val id = repository.requestManual(recordingId, expectedJobId, clock()) ?: return@withContext false
        drain.withLock {
            val job = repository.dueJobs(clock()).firstOrNull { it.id == id && it.status == AiJobStatus.QUEUED.name }
                ?: return@withLock false
            val outcome = execute(repository, job, language, reduceNoise)
            outcome is TranscriptionOutcome.Success && outcome.segments.any { it.text.hasSpeechText() }
        }
    }

    private suspend fun execute(
        repository: TranscriptionRepository, job: AiJobEntity, language: SpeechLanguage = SpeechLanguage.Chinese,
        reduceNoise: Boolean = false
    ): TranscriptionOutcome? =
        executions.track(job.recordingId) {
            if (job.status == AiJobStatus.FAILED.name && !repository.retry(job.id, clock())) return@track null
            // Keep the claim and receipt of its token together if the caller cancels.
            val attempt = withContext(NonCancellable) { repository.start(job.id, clock()) } ?: return@track null
            try {
                ensureActive()
                val recording = repository.recording(job.recordingId)
                val outcome = if (recording == null || !readableAudio(recording)) {
                    TranscriptionOutcome.Failure(TranscriptionError.AUDIO_UNAVAILABLE, retryable = false)
                } else {
                    transcribe(job.id, recording, language, reduceNoise)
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

    private suspend fun transcribe(jobId: Long, recording: RecordingEntity, language: SpeechLanguage, reduceNoise: Boolean): TranscriptionOutcome = try {
        transcriber.transcribe(TranscriptionRequest(
            jobId, recording.id, recording.fileName, recording.path, recording.mime, recording.durationMs, language, reduceNoise
        ))
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        TranscriptionOutcome.Failure(TranscriptionError.TRANSCRIPTION_FAILED, retryable = true)
    }

    private suspend fun publish(
        repository: TranscriptionRepository, attempt: TranscriptionAttempt, outcome: TranscriptionOutcome
    ): TranscriptionOutcome? {
        val failure = when (outcome) {
            is TranscriptionOutcome.Failure -> outcome
            is TranscriptionOutcome.Success -> try {
                return outcome.takeIf { repository.complete(attempt, outcome, clock()) }
            } catch (_: IllegalArgumentException) {
                TranscriptionOutcome.Failure(TranscriptionError.TRANSCRIPTION_FAILED, retryable = false)
            } catch (_: SQLiteException) {
                TranscriptionOutcome.Failure(TranscriptionError.TRANSCRIPTION_FAILED, retryable = true)
            }
        }
        return failure.takeIf { repository.fail(attempt, failure, clock()) }
    }
}
