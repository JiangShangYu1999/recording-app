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
import kotlinx.coroutines.flow.Flow

@Dao
interface LibraryDao {
    @Query("SELECT * FROM RecordingEntity WHERE id=:id")
    fun detail(id: Long): Flow<RecordingEntity?>

    @Query("SELECT * FROM RecordingEntity WHERE title LIKE :pattern ESCAPE '!' ORDER BY createdAt DESC")
    fun search(pattern: String): Flow<List<RecordingEntity>>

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

