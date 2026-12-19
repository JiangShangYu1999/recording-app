package com.example.recordingmvp

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.sqrt

private fun localTime(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
private val shortTitle = DateTimeFormatter.ofPattern("录音 HH:mm", Locale.CHINA)
private val datedTitle = DateTimeFormatter.ofPattern("录音 M月d日 HH:mm", Locale.CHINA)

fun defaultTitle(created: Long, now: Long = System.currentTimeMillis()): String {
    val time = localTime(created)
    return time.format(if (time.toLocalDate() == localTime(now).toLocalDate()) shortTitle else datedTitle)
}

data class Today(val count: Int, val durationMs: Long)

fun todayStats(items: List<RecordingEntity>, now: Long): Today {
    val day = localTime(now).toLocalDate()
    val entries = items.filter { localTime(it.createdAt).toLocalDate() == day }
    return Today(entries.size, entries.sumOf { it.durationMs })
}

fun overviewTime(ms: Long) = if (ms < 60000) ms / 1000 to "秒" else ms / 60000 to "分钟"
fun clock(ms: Long) = "%02d:%02d".format(Locale.ROOT, ms / 60000, ms / 1000 % 60)
fun durationText(ms: Long) = when {
    ms < 1000 -> "不足 1 秒"
    ms < 60000 -> "${ms / 1000}秒"
    else -> "${ms / 60000}分${ms / 1000 % 60}秒"
}

fun isRecordingFile(dir: File, file: File): Boolean {
    val id = file.nameWithoutExtension.toLongOrNull() ?: return false
    return id > 0 && file.name == "$id.m4a" && file.parentFile == dir &&
        file.isFile && file.canonicalFile == File(dir.canonicalFile, file.name)
}

fun isPending(dir: File, file: File, saved: Set<String>) =
    file.name !in saved && isRecordingFile(dir, file)

fun discardPending(dir: File, file: File, saved: Set<String>): Boolean {
    if (file.name in saved || file.parentFile != dir) return false
    if (isRecordingFile(dir, file) && file.delete()) return true
    return java.nio.file.Files.notExists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
}

fun nextPending(dir: File, saved: Set<String>) = checkNotNull(dir.listFiles())
    .filter { isPending(dir, it, saved) }.minByOrNull { it.nameWithoutExtension.toLong() }

fun sampleLevels(history: List<Float>, peak: Int): List<Float> {
    if (peak < 0) return emptyList()
    val normalized = sqrt(((peak - 180f) / 32587f).coerceIn(0f, 1f))
    val previous = history.lastOrNull() ?: 0f
    val level = previous + (normalized - previous) * 0.55f
    return history.takeLast(14) + if (level < .015f) 0f else level
}
