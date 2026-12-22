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

internal class QuickStart<T : Any> {
    private var pending: T? = null

    private fun Session.ready() = stage == Stage.Idle && file == null && result == null &&
        !recovering && !deleting && !lowSpace

    fun request(page: T, session: Session) {
        pending = page.takeIf { session.ready() }
    }

    fun consume(page: T, session: Session): Boolean {
        if (pending !== page) return false
        pending = null
        return session.ready()
    }
}

internal fun Session.startRecording(granted: Boolean, permissionResult: Boolean = false): Session {
    if (file != null || result != null || recovering || deleting) return this
    if (permissionResult) {
        if (stage != Stage.RequestingPermission) return this
        if (!granted) return Session(Stage.Failed, permissionIssue = true,
            message = "需要麦克风权限才能录音，请允许访问麦克风。")
    } else if (stage != Stage.Idle && stage != Stage.Failed) return this
    return Session(if (granted) Stage.Starting else Stage.RequestingPermission)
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
