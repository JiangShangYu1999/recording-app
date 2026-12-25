package com.example.recordingmvp

import android.media.MediaMetadataRetriever
import android.util.Log
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface RecordingServiceBridge {
    val session: MutableStateFlow<Session>
    fun finalizeFile(file: File, done: () -> Unit = {})
    fun scan()
}

internal class RecordingLifecycle(
    private val filesDir: File,
    private val dao: Recordings,
    private val library: LibraryDao,
    private val clearPlaybackPosition: (RecordingEntity) -> Unit,
    private val transcriptionExecutions: TranscriptionExecutions,
    private val onSaved: (Long) -> Unit = {}
) {
    val session = MutableStateFlow(Session(Stage.Starting))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var scanGeneration = 0
    private val writes = Mutex()
    private var saving = false

    suspend fun deleteSavedRecording(item: RecordingEntity): String? = writes.withLock {
        val current = session.value
        if (current.file?.name == item.fileName &&
            current.stage in listOf(Stage.Recording, Stage.Paused, Stage.Finalizing)) return@withLock DELETE_FAILED
        deleteRecording(filesDir, item, dao::byName, library::remove) {
            transcriptionExecutions.cancelRecording(item.id)
            cleanAfterDeletion("Playback position cleanup failed") { clearPlaybackPosition(item) }
            cleanAfterDeletion("Session cleanup failed") { session.update { it.afterSavedDeletion(item) } }
        }
    }

    private inline fun cleanAfterDeletion(message: String, clean: () -> Unit) {
        try {
            clean()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            Log.w("RecordingLifecycle", message)
        }
    }

    suspend fun renameSavedRecording(item: RecordingEntity, title: String, now: Long) = writes.withLock {
        library.renameRecording(item, title, now)
        session.update { it.afterSavedRename(item, title, now) }
    }

    fun leaveSaved() {
        val previous = session.getAndUpdate { it.leaveSaved() }
        if (previous.stage == Stage.Saved && previous.recovering) scan()
    }

    fun scan() {
        session.update { current ->
            val next = current.beginScan()
            if (next === current) return
            next
        }
        val generation = ++scanGeneration
        scope.launch {
            val result = try {
                val pending = writes.withLock {
                    val known = dao.names().toSet()
                    withContext(Dispatchers.IO) { nextPending(filesDir, known) }
                }
                if (pending == null) Session()
                else Session(Stage.RecoverableInterrupted, recovering = true, message = "发现未正常结束的录音", file = pending)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                Session(Stage.Failed, message = "暂时无法读取录音，请稍后重试")
            }
            session.update { if (generation == scanGeneration && it.stage == Stage.Starting) result else it }
        }
    }

    private fun Session.canProcess(target: File) = file == target && !deleting &&
        (stage == Stage.RecoverableInterrupted || stage == Stage.Failed)

    fun discard(file: File) {
        session.update {
            if (!it.canProcess(file)) return
            it.copy(deleting = true)
        }
        val generation = ++scanGeneration
        scope.launch {
            val removed = try {
                writes.withLock {
                    val current = session.value
                    if (generation != scanGeneration || current.file != file || !current.deleting) return@launch
                    withContext(Dispatchers.IO) {
                        discardPending(filesDir, file, dao.names().toSet())
                    }
                }
            } catch (cancel: CancellationException) {
                session.update { it.discardFailed(file, generation, scanGeneration) }
                throw cancel
            } catch (_: Exception) { false }
            if (removed) {
                val latest = session.value
                if (generation == scanGeneration && latest.deleting && latest.file == file) scan()
            } else session.update { it.discardFailed(file, generation, scanGeneration) }
        }
    }

    fun retry(file: File) {
        if (session.value.canProcess(file)) finalizeFile(file)
    }

    fun finalizeFile(file: File, done: () -> Unit = {}) {
        if (saving) return
        val previous = session.getAndUpdate {
            if (it.file != file || it.deleting) return
            Session(Stage.Finalizing, file = file)
        }
        val generation = ++scanGeneration
        val recovering = previous.recovering
        saving = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                var created: Long? = null
                finalizeSession(writes, session, file, recovering, { generation == scanGeneration }) {
                    val item = withContext(Dispatchers.IO) {
                        require(isRecordingFile(filesDir, file))
                        dao.byName(file.name)?.let { return@withContext it }
                        val ms = MediaMetadataRetriever().use {
                            it.setDataSource(file.path)
                            require(it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes")
                            it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
                        }
                        require(ms > 0 && file.length() > 0)
                        val start = file.nameWithoutExtension.toLong()
                        val finished = System.currentTimeMillis()
                        require(isRecordingFile(filesDir, file))
                        dao.saveOnce(RecordingEntity(start, defaultTitle(start, finished), file.name, file.path,
                            "audio/mp4", ms, file.length(), start, finished, "Saved", "系统默认设备", titleIsCustom = false)).also { created = it.id }
                    }
                    Session(Stage.Saved, result = item, recovering = recovering)
                }
                created?.takeIf { !recovering && session.value.result?.id == it }?.let(onSaved)
            } finally {
                saving = false
                done()
            }
        }
    }
}

internal suspend fun finalizeSession(
    writes: Mutex, session: MutableStateFlow<Session>, file: File,
    recovering: Boolean, isCurrent: () -> Boolean, save: suspend () -> Session
) {
    fun Session.matches() = isCurrent() && stage == Stage.Finalizing && this.file == file
    val fallback = Session(Stage.Failed, file = file, recovering = recovering, message = "保存失败，录音文件已保留")
    try {
        writes.withLock {
            if (!session.value.matches()) return
            val result = try {
                save()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                fallback.copy(
                    message = if (file.exists()) fallback.message else "找不到录音文件",
                    lowSpace = runCatching { file.parentFile?.lowSpace() == true }.getOrDefault(false)
                )
            }
            session.update { if (it.matches()) result else it }
        }
    } finally {
        session.update { if (it.matches()) fallback else it }
    }
}
