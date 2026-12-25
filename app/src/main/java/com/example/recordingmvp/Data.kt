package com.example.recordingmvp

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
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

@Database(
    entities = [RecordingEntity::class, AiJobEntity::class, TranscriptSegmentEntity::class,
        SpeakerName::class, SpeakerTurn::class, Person::class, PersonVoiceprint::class, SpeakerPersonMatch::class],
    version = 7,
    exportSchema = true
)
abstract class RecordingDb : RoomDatabase() {
    abstract fun recordings(): Recordings
    abstract fun library(): LibraryDao
    internal abstract fun transcription(): TranscriptionDao
    internal abstract fun people(): PeopleDao
    internal abstract fun speakers(): SpeakerDao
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

class RecorderApp : Application(), RecordingServiceBridge {
    private val db by lazy { Room.databaseBuilder(this, RecordingDb::class.java, "recordings.db")
        .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7).build() }
    val dao by lazy { db.recordings() }
    val library by lazy { db.library() }
    private val transcriptionExecutions = TranscriptionExecutions()
    private val transcriptionDrain = Mutex()
    private val transcriptionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val localModel by lazy { LocalTranscriptionModel(filesDir, transcriptionScope) }
    internal val speakerModel by lazy { LocalTranscriptionModel(filesDir, transcriptionScope, speakers = true) { assets.open(it) } }
    internal val speakers by lazy {
        SpeakerTasks(db, transcriptionExecutions, transcriptionDrain, transcriptionScope, filesDir, speakerModel, assets) {
            transcriptionStartup.await()
        }
    }
    private val manualTranscription by lazy { transcriptionCoordinator(LocalSpeechTranscriber(localModel.directory, assets)) }
    private val submission = MutableStateFlow<Map<Long, Boolean>>(emptyMap())
    private val transcriptionStartup = transcriptionScope.async(start = CoroutineStart.LAZY) {
            val startup = TranscriptionRepository.Startup(db)
            startup.recoverInterruptedJobs(System.currentTimeMillis())
            db.speakers().finish(null, AiJobStatus.FAILED.name, System.currentTimeMillis(), "上次处理被中断")
            startup.repository
        }
    val playbackPositions = PlaybackPositions()
    private val lifecycle by lazy {
        RecordingLifecycle(filesDir, dao, library, playbackPositions::remove, transcriptionExecutions, ::processSaved)
    }
    override val session get() = lifecycle.session

    override fun onCreate() {
        super.onCreate()
        transcriptionStartup.start()
        scan()
    }

    internal suspend fun transcriptionRepository() = transcriptionStartup.await()

    internal fun transcriptionCoordinator(transcriber: SpeechTranscriber) = TranscriptionCoordinator(
        ::transcriptionRepository, transcriptionExecutions, transcriptionDrain, filesDir, transcriber
    )

    internal fun observeTranscript(recordingId: Long): Flow<TranscriptDetail> = flow {
        val repository = transcriptionRepository()
        emitAll(combine(
            repository.watchLatest(recordingId),
            repository.watchSuccessfulSegments(recordingId),
            submission.map { it[recordingId] }.distinctUntilChanged()
        ) { job, segments, submitting ->
            TranscriptDetail(job, segments, submitting == true, submitting == false)
        })
    }.catch {
        if (it is CancellationException) throw it
        emit(TranscriptDetail(readFailed = true))
    }

    private val speechPreferences by lazy { getSharedPreferences("transcription", MODE_PRIVATE) }
    internal var speechLanguage: SpeechLanguage
        get() = SpeechLanguage.fromCode(speechPreferences.getString("language", null))
        set(value) { speechPreferences.edit().putString("language", value.code).apply() }

    internal var autoTranscript: Boolean
        get() = speechPreferences.getBoolean("autoTranscript", true)
        set(value) { speechPreferences.edit().putBoolean("autoTranscript", value).apply() }

    private fun processSaved(id: Long) {
        if (!autoTranscript) return
        transcriptionScope.launch {
            if (localModel.state.first { it != ModelState.Checking } == ModelState.Ready) {
                generateTranscript(id, null)
            }
        }
    }

    internal suspend fun fillWordTimes(item: RecordingEntity): Int = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val repo = transcriptionRepository()
        transcriptionExecutions.track(item.id) {
            transcriptionDrain.withLock {
                val file = File(item.path)
                if (item.fileName != "${item.id}.m4a" || file.name != item.fileName ||
                    !isRecordingFile(filesDir, file)) return@withLock 0
                val old = repo.watchSuccessfulSegments(item.id).first().filter { it.timings.isEmpty() }
                if (old.isEmpty()) return@withLock 0
                val result = LocalSpeechTranscriber(localModel.directory, assets).transcribe(
                    TranscriptionRequest(old.first().jobId, item.id, item.fileName, item.path, item.mime,
                        item.durationMs, speechLanguage, DEFAULT_TRANSCRIPT_DENOISE))
                if (result !is TranscriptionOutcome.Success) return@withLock 0
                val byStart = result.segments.associateBy { it.startMs }
                old.sumOf { line ->
                    val fresh = byStart[line.startMs]
                    if (fresh == null || fresh.text != line.text || fresh.endMs != line.endMs ||
                        fresh.timings.isEmpty()) 0
                    else db.transcription().fillTimes(line.id, line.jobId, line.text, fresh.timings)
                }
            }
        }
    }

    internal fun generateTranscript(recordingId: Long, expectedJobId: Long?, reduceNoise: Boolean = DEFAULT_TRANSCRIPT_DENOISE) {
        if (localModel.state.value != ModelState.Ready) return
        do {
            val current = submission.value
            if (current[recordingId] == true) return
        } while (!submission.compareAndSet(current, current + (recordingId to true)))
        val language = speechLanguage
        transcriptionScope.launch {
            var failed = false
            try {
                if (manualTranscription.runRequestedJob(recordingId, expectedJobId, language, reduceNoise)) {
                    if (speakerModel.state.first { it != ModelState.Checking } == ModelState.Missing) {
                        speakerModel.download() // Installs the bundled models locally.
                    }
                    if (speakerModel.state.first { it != ModelState.Installing } == ModelState.Ready) {
                        speakers.start(recordingId)
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed = true
            } finally {
                submission.update {
                    if (failed) it + (recordingId to false) else it - recordingId
                }
            }
        }
    }

    override fun scan() = lifecycle.scan()
    override fun finalizeFile(file: File, done: () -> Unit) = lifecycle.finalizeFile(file, done)
    fun leaveSaved() = lifecycle.leaveSaved()
    fun discard(file: File) = lifecycle.discard(file)
    fun retry(file: File) = lifecycle.retry(file)
    suspend fun deleteSavedRecording(item: RecordingEntity): String? =
        lifecycle.deleteSavedRecording(item).also { error ->
            if (error == null) submission.update { it - item.id }
        }
    suspend fun renameSavedRecording(item: RecordingEntity, title: String, now: Long) =
        lifecycle.renameSavedRecording(item, title, now)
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

