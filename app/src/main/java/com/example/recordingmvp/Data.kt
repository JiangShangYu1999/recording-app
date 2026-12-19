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

fun Session.discardFailed(target: File, generation: Int, latest: Int) =
    if (generation == latest && file == target && deleting)
        copy(deleting = false, message = "删除失败，录音仍保留。")
    else this

fun Session.afterPermissionCheck(granted: Boolean): Session {
    if (!granted || stage != Stage.Failed || !permissionIssue) return this
    return if (file == null) Session()
    else copy(permissionIssue = false, message = "录音已中断，请重试保存。")
}

fun date(time: Long, pattern: String) = SimpleDateFormat(pattern, Locale.getDefault()).format(Date(time))
// During continuous capture count only immediately writable space, without evicting caches.
fun File.lowSpace() = android.os.StatFs(absolutePath).availableBytes < 8L * 1024 * 1024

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
    private var saving = false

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
                val known = dao.names().toSet()
                val pending = withContext(Dispatchers.IO) { nextPending(filesDir, known) }
                if (pending == null) Session()
                else Session(Stage.RecoverableInterrupted, recovering = true, message = "发现未正常结束的录音", file = pending)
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
                withContext(Dispatchers.IO) {
                    discardPending(filesDir, file, dao.names().toSet())
                }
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
        saving = true
        val generation = ++scanGeneration
        val recovering = previous.recovering
        scope.launch {
            val result = try {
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
            } catch (_: Exception) {
                Session(Stage.Failed, recovering = recovering, message = if (file.exists()) "保存失败，录音文件已保留" else "找不到录音文件", file = file, lowSpace = filesDir.lowSpace())
            }
            session.update {
                if (generation == scanGeneration && it.stage == Stage.Finalizing && it.file == file) result else it
            }
            saving = false
            done()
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
            val now = System.currentTimeMillis()
            var error = if (deleting) "删除失败，录音仍保留。" else "保存失败，标题已保留。"
            try {
                if (deleting) {
                    withContext(Dispatchers.IO) {
                        val current = store.dao.byName(item.fileName)
                        check(item.sameRecording(current))
                        check(removeSavedAudio(store.filesDir, item))
                        error = "录音文件已移除，记录删除失败，请重试。"
                        // Future transcript and speaker rows belong in the same Room deletion transaction.
                        check(store.library.remove(item.id, item.fileName) == 1)
                    }
                    store.playbackPositions.remove(item)
                } else {
                    store.library.renameRecording(item, requireNotNull(text), now)
                }
                // A background save may still have a result screen waiting to be opened.
                store.session.update { current ->
                    val saved = current.result
                    when {
                        saved == null || !item.sameRecording(saved) -> current
                        deleting -> Session()
                        else -> current.copy(result = saved.copy(title = requireNotNull(text).trim(), titleIsCustom = true, updatedAt = now))
                    }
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

