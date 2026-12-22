package com.example.recordingmvp

import androidx.room.*
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.text.BreakIterator
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

data class SearchHit(val segmentId: Long, val startMs: Long, val text: String)
data class SearchResult(@Embedded val record: RecordingEntity, @Embedded val hit: SearchHit?)

internal fun searchExcerpt(text: String, query: String): String {
    val match = text.indexOf(query.trim(), ignoreCase = true)
    val start = (match - 6).coerceAtLeast(0)
    return (if (start > 0) "…" else "") + text.drop(start).replace('\n', ' ')
}

@Dao
interface LibraryDao {
    @Query("SELECT * FROM RecordingEntity WHERE id=:id")
    fun detail(id: Long): Flow<RecordingEntity?>

    @Query("""
        SELECT r.*, s.id AS segmentId, s.startMs, s.text
        FROM RecordingEntity r
        LEFT JOIN TranscriptSegmentEntity s ON s.id = (
            SELECT candidate.id FROM TranscriptSegmentEntity candidate
            WHERE candidate.jobId = (
                SELECT id FROM AiJobEntity
                WHERE recordingId = r.id AND type = 'TRANSCRIPTION' AND status = 'SUCCEEDED'
                ORDER BY id DESC LIMIT 1
            ) AND candidate.text LIKE :pattern ESCAPE '!'
            ORDER BY candidate.startMs, candidate.sequence LIMIT 1
        )
        WHERE s.id IS NOT NULL OR r.title LIKE :pattern ESCAPE '!'
        ORDER BY r.createdAt DESC, r.id DESC
    """)
    fun search(pattern: String): Flow<List<SearchResult>>

    @Query("UPDATE RecordingEntity SET title=:title, titleIsCustom=1, updatedAt=:now WHERE id=:id AND fileName=:name")
    suspend fun rename(id: Long, name: String, title: String, now: Long): Int

    @Query("DELETE FROM RecordingEntity WHERE id=:id AND fileName=:name")
    suspend fun remove(id: Long, name: String): Int
}

fun searchPattern(query: String): String = "%" +
    query.trim().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%"

fun titleLength(text: String): Int {
    val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
    iterator.setText(text.trim())
    var count = 0
    while (iterator.next() != BreakIterator.DONE) count++
    return count
}

fun titleError(title: String): String? = when (titleLength(title)) {
    0 -> "请输入录音标题"
    in 1..30 -> null
    else -> "标题最多 30 个字"
}

suspend fun LibraryDao.renameRecording(item: RecordingEntity, text: String, now: Long) {
    require(titleError(text) == null)
    check(rename(item.id, item.fileName, text.trim(), now) == 1)
}

fun dayGroup(timestamp: Long, today: LocalDate): String =
    when (Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()).toLocalDate()) {
        today -> "今天"
        today.minusDays(1) -> "昨天"
        else -> "更早"
    }

fun fileSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1048576 -> "%.1f KB".format(Locale.ROOT, bytes / 1024.0)
    else -> "%.1f MB".format(Locale.ROOT, bytes / 1048576.0)
}

fun removeSavedAudio(dir: File, item: RecordingEntity): Boolean {
    val file = File(item.path)
    if (item.fileName != "${item.id}.m4a" || file != File(dir, item.fileName)) return false
    if (isRecordingFile(dir, file) && file.delete()) return true
    return Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
}

internal const val DELETE_FAILED = "删除失败，录音仍保留。"
private const val DELETE_ROW_FAILED = "录音文件已移除，记录删除失败，请重试。"

internal suspend fun deleteRecording(
    dir: File,
    item: RecordingEntity,
    lookup: suspend (String) -> RecordingEntity?,
    remove: suspend (Long, String) -> Int,
    onDeleted: () -> Unit
): String? = withContext(NonCancellable) {
    var error = DELETE_FAILED
    try {
        withContext(Dispatchers.IO) {
            val current = checkNotNull(lookup(item.fileName))
            check(item.sameRecording(current))
            check(removeSavedAudio(dir, current))
            error = DELETE_ROW_FAILED
            // Removing the recording row also cascades to its AI jobs and segments.
            check(remove(item.id, item.fileName) == 1)
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        return@withContext error
    }
    onDeleted()
    null
}

enum class Panel { Menu, Info, Rename, Delete }
fun RecordingEntity.sameRecording(other: RecordingEntity?) = id == other?.id && fileName == other.fileName

data class Management(
    val record: RecordingEntity,
    val panel: Panel = Panel.Menu,
    val busy: Boolean = false,
    val error: String? = null
) {
    fun beginSubmit() = if (busy || (panel != Panel.Delete && panel != Panel.Rename)) null
        else copy(busy = true, error = null)

    fun checkMissing(items: List<RecordingEntity>) = !busy && error == null && items.none(record::sameRecording)
}

