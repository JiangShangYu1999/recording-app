package com.example.recordingmvp

import android.app.Application
import android.media.MediaMetadataRetriever
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Entity
data class RecordingEntity(
    @PrimaryKey val id: Long,
    val title: String,
    val fileName: String,
    val path: String,
    val mime: String,
    val durationMs: Long,
    val bytes: Long,
    val createdAt: Long,
    val updatedAt: Long,
    val status: String,
    val source: String,
    val error: String? = null,
    @ColumnInfo(defaultValue = "0") val titleIsCustom: Boolean = false
)

@Dao
interface Recordings {
    @Query("SELECT * FROM RecordingEntity ORDER BY createdAt DESC")
    fun watch(): Flow<List<RecordingEntity>>

    @Query("SELECT fileName FROM RecordingEntity")
    suspend fun names(): List<String>

    @Query("SELECT * FROM RecordingEntity WHERE fileName = :name LIMIT 1")
    suspend fun byName(name: String): RecordingEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(item: RecordingEntity): Long

    @Transaction
    suspend fun saveOnce(item: RecordingEntity): RecordingEntity {
        byName(item.fileName)?.let { return it }
        check(insert(item) != -1L)
        return item
    }
}

const val TITLE_MIGRATION_SQL = "ALTER TABLE RecordingEntity ADD COLUMN titleIsCustom INTEGER NOT NULL DEFAULT 0"
val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) = db.execSQL(TITLE_MIGRATION_SQL)
}

@Database(entities = [RecordingEntity::class], version = 2, exportSchema = true)
abstract class RecordingDb : RoomDatabase() {
    abstract fun recordings(): Recordings
    abstract fun library(): LibraryDao
}

enum class Stage { Idle, RequestingPermission, Starting, Recording, Paused, Finalizing, Saved, Failed, RecoverableInterrupted }

data class Session(
    val stage: Stage = Stage.Idle,
    val elapsed: Long = 0,
    val message: String = "",
    val file: File? = null,
    val result: RecordingEntity? = null,
    val lowSpace: Boolean = false,
    val levels: List<Float> = emptyList(),
    val recovering: Boolean = false,
    val deleting: Boolean = false,
    val permissionIssue: Boolean = false
)

fun Session.beginScan() = when (stage) {
    Stage.Finalizing, Stage.Saved -> this
    else -> Session(Stage.Starting)
}

fun Session.leaveSaved() = if (stage == Stage.Saved) Session() else this

internal fun Session.afterSavedDeletion(item: RecordingEntity) =
    if (stage == Stage.Saved && item.sameRecording(result)) Session() else this

internal fun Session.afterSavedRename(item: RecordingEntity, title: String, now: Long): Session {
    val saved = result ?: return this
    if (stage != Stage.Saved || !item.sameRecording(saved)) return this
    return copy(result = saved.copy(title = title.trim(), titleIsCustom = true, updatedAt = now))
}

fun Session.discardFailed(target: File, generation: Int, latest: Int) =
    if (generation == latest && file == target && deleting)
        copy(deleting = false, message = DELETE_FAILED)
    else this

fun Session.afterPermissionCheck(granted: Boolean): Session {
    if (!granted || stage != Stage.Failed || !permissionIssue) return this
    return if (file == null) Session()
    else copy(permissionIssue = false, message = "录音已中断，请重试保存。")
}

fun date(time: Long, pattern: String) = SimpleDateFormat(pattern, Locale.getDefault()).format(Date(time))
// During continuous capture count only immediately writable space, without evicting caches.
fun File.lowSpace() = android.os.StatFs(absolutePath).availableBytes < 8L * 1024 * 1024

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

class RecorderApp : Application() {
    private val db by lazy { Room.databaseBuilder(this, RecordingDb::class.java, "recordings.db")
        .addMigrations(MIGRATION_1_2).build() }
    val dao by lazy { db.recordings() }
    val library by lazy { db.library() }
    val playbackPositions = PlaybackPositions()
    val session = MutableStateFlow(Session(Stage.Starting))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        scan()
    }

    private var scanGeneration = 0
    private val writes = Mutex()
    private var saving = false

    suspend fun deleteSavedRecording(item: RecordingEntity): String? = writes.withLock {
        val current = session.value
        if (current.file?.name == item.fileName &&
            current.stage in listOf(Stage.Recording, Stage.Paused, Stage.Finalizing)) return@withLock DELETE_FAILED
        deleteRecording(filesDir, item, dao::byName, library::remove) {
            playbackPositions.remove(item)
            session.update { it.afterSavedDeletion(item) }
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
                            "audio/mp4", ms, file.length(), start, finished, "Saved", "系统默认设备", titleIsCustom = false))
                    }
                    Session(Stage.Saved, result = item, recovering = recovering)
                }
            } finally {
                saving = false
                done()
            }
        }
    }
}

class RecorderViewModel(app: Application) : AndroidViewModel(app) {
    val store = app as RecorderApp
    val recordings = store.dao.watch().catch { emit(emptyList()) }
    val session = store.session.asStateFlow()
    private val active = MutableStateFlow<Management?>(null)
    val management = active.asStateFlow()

    fun show(value: Management?) {
        if (active.value?.busy != true) active.value = value
    }

    suspend fun closeIfMissing(action: Management) {
        val current = try {
            store.dao.byName(action.record.fileName)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return
        }
        if (!action.record.sameRecording(current)) active.compareAndSet(action, null)
    }

    fun submit(text: String? = null) {
        val action = active.value?.beginSubmit() ?: return
        val item = action.record
        val deleting = action.panel == Panel.Delete
        active.value = action
        viewModelScope.launch {
            val error = if (deleting) DELETE_FAILED else "保存失败，标题已保留。"
            try {
                if (deleting) {
                    store.deleteSavedRecording(item)?.let { failure ->
                        active.value = action.copy(busy = false, error = failure)
                        return@launch
                    }
                } else {
                    store.renameSavedRecording(item, requireNotNull(text), System.currentTimeMillis())
                }
                active.value = null
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                active.value = action.copy(busy = false, error = error)
            }
        }
    }
}

