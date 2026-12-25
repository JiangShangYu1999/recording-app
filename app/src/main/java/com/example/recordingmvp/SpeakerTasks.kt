package com.example.recordingmvp

import androidx.room.withTransaction
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class SpeakerTasks(
    private val db: RecordingDb, private val executions: TranscriptionExecutions,
    private val drain: Mutex, private val scope: CoroutineScope, private val files: File,
    private val model: LocalTranscriptionModel, private val assets: android.content.res.AssetManager,
    private val startup: suspend () -> Unit
) {
    val memory = VoiceMemory(db, files, model, drain)
    val dao = db.speakers()
    private val jobs = db.transcription()
    private val active = MutableStateFlow<Map<Long, Job>>(emptyMap())
    private val failures = MutableStateFlow<Set<Long>>(emptySet())

    fun observe(id: Long) = combine(jobs.watchLatest(id, SPEAKER_TYPE), dao.turns(id),
        combine(dao.names(id), memory.people.matches(id)) { local, matches -> speakerLabels(local, matches) to matches },
        active, failures) { job, turns, names, running, failed ->
        SpeakerDetail(turns, names.first, id in running,
            if (id in failed) "处理失败，请重试" else job?.errorMessage, names.second)
    }.catch { emit(SpeakerDetail(error = "暂时无法读取说话人")) }

    fun cancel(id: Long) { active.value[id]?.cancel() }

    fun start(id: Long) {
        if (model.state.value != ModelState.Ready) return
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                startup()
                executions.track(id) {
                    drain.withLock {
                        val item = jobs.recording(id) ?: return@withLock
                        val audio = File(item.path)
                        check(audio.name == item.fileName && item.fileName == "$id.m4a" &&
                            isRecordingFile(files, audio) && audio.canRead())
                        val job = withContext(NonCancellable) { claim(id) } ?: return@withLock
                        try {
                            ensureActive()
                            val turns = separate(model.directory, audio, id, item.durationMs, assets)
                            ensureActive()
                            if (publish(job, turns)) {
                                try {
                                    memory.recognize(id, turns)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    // Optional identification must not invalidate successful diarization.
                                } catch (_: LinkageError) {
                                    // Keep A/B/C if the embedding engine is unavailable.
                                }
                            }
                        } catch (cancel: CancellationException) {
                            withContext(NonCancellable) { finish(job, AiJobStatus.CANCELLED, "已取消") }
                            throw cancel
                        } catch (error: Throwable) {
                            if (error !is Exception && error !is LinkageError) throw error
                            finish(job, AiJobStatus.FAILED, speakerFailure(item.durationMs, error))
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failures.update { it + id }
            }
        }
        do {
            val current = active.value
            if (id in current) {
                task.cancel()
                return
            }
        } while (!active.compareAndSet(current, current + (id to task)))
        failures.update { it - id }
        task.invokeOnCompletion { active.update { it - id } }
        task.start()
    }

    // One attempt per request. Never enqueue a background rerun or overwrite a completed track.
    internal suspend fun claim(id: Long): Long? = db.withTransaction {
        if (!dao.hasTranscript(id)) return@withTransaction null
        val latest = jobs.latestJob(id, SPEAKER_TYPE)
        if (latest?.status in listOf("PROCESSING", "SUCCEEDED")) return@withTransaction null
        val now = System.currentTimeMillis()
        jobs.insertJob(AiJobEntity(recordingId = id, type = SPEAKER_TYPE, status = AiJobStatus.PROCESSING.name,
            attemptCount = 1, maxAttempts = 1, createdAt = now, updatedAt = now, startedAt = now))
    }

    private suspend fun finish(job: Long, status: AiJobStatus, message: String?) =
        dao.finish(job, status.name, System.currentTimeMillis(), message)

    internal suspend fun publish(job: Long, turns: List<SpeakerTurn>): Boolean = db.withTransaction {
        val owner = jobs.job(job) ?: return@withTransaction false
        require(turns.isNotEmpty() && turns.all { it.recordingId == owner.recordingId && !it.manual })
        if (finish(job, AiJobStatus.SUCCEEDED, null) != 1) return@withTransaction false
        dao.insert(turns)
        true
    }
}

internal fun speakerFailure(durationMs: Long, error: Throwable): String = when {
    error is InsufficientSpeech || (durationMs in 1..3000 && error !is LinkageError) ->
        "录音较短或有效人声不足，暂时无法区分说话人。请尝试录制更长的对话。"
    else -> "暂时无法区分说话人，请稍后重试。"
}

internal data class SpeakerDetail(
    val turns: List<SpeakerTurn> = emptyList(), val names: Map<Int, String> = emptyMap(),
    val busy: Boolean = false, val error: String? = null, val matches: List<NamedMatch> = emptyList()
)
