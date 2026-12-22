package com.example.recordingmvp

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

internal const val VOICE_VERSION = "camp-e6af4d4c444f"
internal const val MAX_TEMPLATES = 30
private const val MIN_WINDOW = 1500L
private const val MAX_WINDOW = 4000L

internal fun windows(turns: List<SpeakerTurn>, speaker: Int): List<SpeakerTurn> {
    if (speaker !in 1..3) return emptyList()
    val chosen = mutableListOf<SpeakerTurn>()
    for (turn in turns.filter { it.speaker == speaker }.sortedByDescending { it.endMs - it.startMs }) {
        var start = turn.startMs
        while (turn.endMs - start >= MIN_WINDOW) {
            val remaining = turn.endMs - start
            val end = start + if (remaining in (MAX_WINDOW + 1) until MAX_WINDOW + MIN_WINDOW)
                remaining / 2 else minOf(MAX_WINDOW, remaining)
            if (turns.none { it.speaker != speaker && it.startMs < end && it.endMs > start } &&
                chosen.none { it.startMs < end && it.endMs > start }) {
                chosen.add(turn.copy(startMs = start, endMs = end))
                if (chosen.size == 4) return chosen
            }
            start = end
        }
    }
    return chosen
}

// A corrected sentence supersedes its old cluster. Other manual turns and simultaneous
// automatic speakers still disqualify the sample.
internal fun correctionWindows(turns: List<SpeakerTurn>, correction: SpeakerTurn): List<SpeakerTurn> {
    if (correction !in turns || !correction.manual) return emptyList()
    val overlapping = turns.filter { it.startMs < correction.endMs && it.endMs > correction.startMs }
    val automatic = overlapping.filterNot { it.manual }
    if (automatic.map { it.speaker }.distinct().size > 1) return emptyList()
    return windows(overlapping.filter { it.manual && (it == correction || it.speaker != correction.speaker) },
        correction.speaker)
}

internal fun normalized(values: FloatArray): FloatArray? {
    val norm = sqrt(values.sumOf { it.toDouble() * it })
    if (!norm.isFinite() || norm < 1e-8) return null
    return FloatArray(values.size) { (values[it] / norm).toFloat() }
}

internal data class VoiceSample(val turn: SpeakerTurn, val values: FloatArray) {
    fun template(person: Long, correction: Boolean, now: Long): PersonVoiceprint {
        val bytes = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asFloatBuffer().put(values)
        return PersonVoiceprint(personId = person, recordingId = turn.recordingId, speaker = turn.speaker,
            startMs = turn.startMs, endMs = turn.endMs, vector = bytes.array(), dimension = values.size,
            modelVersion = VOICE_VERSION, source = if (correction) "MANUAL_CORRECTION" else "MANUAL_NAME", createdAt = now)
    }
}

internal fun excessTemplates(samples: List<PersonVoiceprint>): List<PersonVoiceprint> {
    val ranked = samples.sortedWith(compareByDescending<PersonVoiceprint> { it.modelVersion == VOICE_VERSION }
        .thenByDescending { it.endMs - it.startMs >= 2500 }
        .thenByDescending { it.createdAt }.thenByDescending { it.id })
    val keep = (ranked.distinctBy { it.recordingId } + ranked).distinctBy { it.id }.take(MAX_TEMPLATES)
    return ranked.filter { it !in keep }
}

internal data class Prediction(val person: Long, val score: Float, val source: String)

private fun List<Double>.median(): Double = sorted().let { (it[(size - 1) / 2] + it[size / 2]) / 2 }

// Conservative starting values only. Calibrate on consented real conversations before release.
internal fun predict(query: List<VoiceSample>, templates: List<PersonVoiceprint>): Prediction? {
    val first = query.firstOrNull() ?: return null
    val duration = query.sumOf { it.turn.endMs - it.turn.startMs }
    if (duration < 3000 || query.any { it.values.size != first.values.size }) return null
    val scores = templates.filter { it.modelVersion == VOICE_VERSION && it.recordingId != first.turn.recordingId &&
        it.dimension == first.values.size && it.vector.size == it.dimension * 4 && it.endMs - it.startMs >= MIN_WINDOW }
        .groupBy { it.personId }.mapNotNull { (person, rows) ->
            val refs = rows.mapNotNull { row ->
                val vector = FloatArray(row.dimension)
                ByteBuffer.wrap(row.vector).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(vector)
                normalized(vector)
            }
            if (refs.isEmpty()) return@mapNotNull null
            val score = query.map { sample ->
                refs.map { ref -> ref.indices.sumOf { ref[it].toDouble() * sample.values[it] } }.median()
            }.median()
            Triple(person, score, refs.size)
        }.sortedByDescending { it.second }
    val (person, best, count) = scores.firstOrNull() ?: return null
    val margin = best - (scores.getOrNull(1)?.second ?: 0.0)
    if (best < .55 || margin < .08) return null
    val auto = best >= .78 && margin >= .14 && duration >= 6000 && query.size >= 2 && count >= 2
    return Prediction(person, best.toFloat(), if (auto) "AUTO" else "CANDIDATE")
}

internal fun speakerLabels(local: List<SpeakerName>, matches: List<NamedMatch>) =
    matches.filter { it.match.matchSource != "CANDIDATE" }.associate { it.match.speaker to it.name } +
        local.associate { it.speaker to it.name }

