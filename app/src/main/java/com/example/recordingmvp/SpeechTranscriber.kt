package com.example.recordingmvp

internal fun interface SpeechTranscriber {
    suspend fun transcribe(request: TranscriptionRequest): TranscriptionOutcome
}

internal enum class SpeechLanguage(val code: String, val label: String) {
    Chinese("zh", "中文"), Auto("auto", "多语言自动");

    companion object {
        fun fromCode(code: String?) = entries.firstOrNull { it.code == code } ?: Chinese
    }
}

internal fun String.hasSpeechText() = codePoints().anyMatch { Character.isLetterOrDigit(it) }

internal fun MutableList<TranscriptionSegmentDraft>.appendSpeech(start: Long, end: Long, text: String, timings: String = "") {
    if (text.hasSpeechText()) add(TranscriptionSegmentDraft(size, start, end, text, timings))
}

internal data class TranscriptionRequest(
    val jobId: Long,
    val recordingId: Long,
    val fileName: String,
    val path: String,
    val mime: String,
    val durationMs: Long,
    val language: SpeechLanguage = SpeechLanguage.Chinese,
    val reduceNoise: Boolean = false
)

internal data class TranscriptionSegmentDraft(
    val sequence: Int,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val timings: String = ""
)

// Each category maps to fixed text so a provider's exception or response cannot reach the database.
internal enum class TranscriptionError(val displayMessage: String) {
    AUDIO_UNAVAILABLE("录音无法读取。"),
    ENGINE_UNAVAILABLE("暂时无法转写。"),
    TRANSCRIPTION_FAILED("转写失败。")
}

internal sealed interface TranscriptionOutcome {
    data class Success(val segments: List<TranscriptionSegmentDraft>) : TranscriptionOutcome
    data class Failure(val error: TranscriptionError, val retryable: Boolean) : TranscriptionOutcome {
        val errorCode get() = error.name
        val errorMessage get() = error.displayMessage
    }
}

internal fun validatedSegments(segments: List<TranscriptionSegmentDraft>): List<TranscriptionSegmentDraft> {
    val ordered = segments.sortedBy { it.sequence }
    ordered.forEachIndexed { index, segment ->
        require(segment.sequence == index) { "Segment sequences must be contiguous and start at zero." }
        require(segment.startMs >= 0 && segment.endMs >= segment.startMs) { "Invalid segment time range." }
    }
    return ordered
}
