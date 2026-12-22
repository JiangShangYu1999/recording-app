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
    private val model: LocalTranscriptionModel, private val startup: suspend () -> Unit
) {
    val dao = db.speakers()
    private val jobs = db.transcription()
    private val active = MutableStateFlow<Map<Long, Job>>(emptyMap())
    private val failures = MutableStateFlow<Set<Long>>(emptySet())

    fun observe(id: Long) = combine(jobs.watchLatest(id, SPEAKER_TYPE), dao.turns(id), dao.names(id),
        active, failures) { job, turns, names, running, failed ->
        SpeakerDetail(turns, names.associate { it.speaker to it.name }, id in running,
            if (id in failed) "处理失败，请重试" else job?.errorMessage)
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
                            val turns = separate(model.directory, audio, id, item.durationMs)
                            ensureActive()
                            publish(job, turns)
                        } catch (cancel: CancellationException) {
                            withContext(NonCancellable) { finish(job, AiJobStatus.CANCELLED, "已取消") }
                            throw cancel
                        } catch (error: Throwable) {
                            if (error !is Exception && error !is LinkageError) throw error
                            finish(job, AiJobStatus.FAILED, "无法区分说话人，请检查语音是否清晰或录音是否过长")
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

    // One attempt per explicit tap. Never enqueue a background rerun or overwrite a completed track.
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

internal data class SpeakerDetail(
    val turns: List<SpeakerTurn> = emptyList(), val names: Map<Int, String> = emptyMap(),
    val busy: Boolean = false, val error: String? = null
)
