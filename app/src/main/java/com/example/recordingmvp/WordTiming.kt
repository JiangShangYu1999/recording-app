package com.example.recordingmvp

import kotlin.math.roundToLong

internal data class WordTime(val from: Int, val to: Int, val ms: Long)

private fun Char.isAsciiLetter() = this in 'a'..'z' || this in 'A'..'Z'

internal fun alignWords(text: String, tokens: Array<String>, times: FloatArray, start: Long, end: Long): List<WordTime> {
    if (tokens.size != times.size) return emptyList()
    val result = mutableListOf<WordTime>()
    var cursor = 0
    for ((index, raw) in tokens.withIndex()) {
        val token = raw.removePrefix("▁").trim()
        if (!token.hasSpeechText()) continue
        val offset = text.indexOf(token, cursor, ignoreCase = true)
        if (offset < 0 || text.substring(cursor, offset).hasSpeechText() || !times[index].isFinite()) return emptyList()
        val ms = start + (times[index] * 1000.0).roundToLong()
        if (ms !in start until end || ms < (result.lastOrNull()?.ms ?: start)) return emptyList()
        val last = result.lastOrNull()
        cursor = offset + token.length
        if (last != null && last.to == offset && token.first().isAsciiLetter() && text[offset - 1].isAsciiLetter()) {
            result[result.lastIndex] = last.copy(to = cursor)
        } else result.add(WordTime(offset, cursor, ms))
    }
    return if (text.substring(cursor).hasSpeechText()) emptyList() else result
}

internal fun List<WordTime>.encodeTimes() = joinToString(";") { "${it.from},${it.to},${it.ms}" }

internal fun TranscriptSegmentEntity.words(): List<WordTime> {
    if (timings.isEmpty()) return emptyList()
    val result = mutableListOf<WordTime>()
    for (part in timings.split(';')) {
        val fields = part.split(',')
        if (fields.size != 3) return emptyList()
        val from = fields[0].toIntOrNull() ?: return emptyList()
        val to = fields[1].toIntOrNull() ?: return emptyList()
        val ms = fields[2].toLongOrNull() ?: return emptyList()
        if (from < (result.lastOrNull()?.to ?: 0) || to <= from || to > text.length ||
            ms !in (result.lastOrNull()?.ms ?: startMs) until endMs) return emptyList()
        result.add(WordTime(from, to, ms))
    }
    return result
}

// Split the view at a change of speaker, keeping the original transcript and its ID intact.
internal fun TranscriptSegmentEntity.bySpeaker(turns: List<SpeakerTurn>): List<TranscriptSegmentEntity> {
    if (turns.isEmpty()) return listOf(this)
    val words = words()
    if (words.size < 2) return listOf(this)
    val localTurns = turns.filter { it.startMs < endMs && it.endMs > startMs }
    if (localTurns.isEmpty()) return listOf(this)
    val parts = mutableListOf<TranscriptSegmentEntity>()
    var first = 0
    var previous = 0
    fun emit(limit: Int) {
        val from = if (first == 0) 0 else words[first].from
        val to = words.getOrNull(limit)?.from ?: text.length
        parts.add(copy(startMs = if (first == 0) startMs else words[first].ms,
            endMs = words.getOrNull(limit)?.ms ?: endMs, text = text.substring(from, to),
            timings = words.subList(first, limit).map { it.copy(from = it.from - from, to = it.to - from) }.encodeTimes()))
        first = limit
    }
    for ((i, word) in words.withIndex()) {
        val who = localTurns.speakerAt(word.ms, minOf(word.ms + 100, endMs))
        if (who == 0) continue
        if (previous != 0 && previous != who && word.ms > words[first].ms) emit(i)
        previous = who
    }
    if (first == 0) return listOf(this)
    emit(words.size)
    return parts
}

internal fun List<WordTime>.atOffset(offset: Int) = lastOrNull { it.from <= offset } ?: firstOrNull()
