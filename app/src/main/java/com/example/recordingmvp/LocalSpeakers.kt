package com.example.recordingmvp

import com.k2fsa.sherpa.onnx.*
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class InsufficientSpeech : IllegalStateException()

internal suspend fun separate(directory: File, audio: File, id: Long, durationMs: Long,
                              assets: android.content.res.AssetManager): List<SpeakerTurn> {
    check(hasSpeakerFiles(directory))
    // The native API consumes one full waveform. Leave room for JNI and the playback UI.
    val runtime = Runtime.getRuntime()
    val free = runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()
    require(durationMs in 500..(free / 3 / 64 - 1000))
    val waveform = FloatArray((durationMs.toInt() + 1000) * 16)
    var audible = false
    decodeAudio(audio) { samples, start, _ ->
        // ASR trims silence. Restore the original timeline before clustering.
        samples.copyInto(waveform, (start * 16).toInt())
        audible = true
    }
    if (!audible) throw InsufficientSpeech()
    val clusters = clusterSpeakers(directory, waveform, .45f)
    val initial = if (clusters.isEmpty()) emptyList() else clusters.adaptiveTurns(id, durationMs) {
        clusterSpeakers(directory, waveform, .65f)
    }
    return recoverSpeech(assets, directory, waveform, id, durationMs, initial)
        .ifEmpty { throw InsufficientSpeech() }
}

internal data class ClusterTurn(val start: Long, val end: Long, val label: Int, val confidence: Float)

internal suspend fun clusterSpeakers(directory: File, waveform: FloatArray, threshold: Float): List<ClusterTurn> {
    val context = currentCoroutineContext()
    context.ensureActive()
    val engine = OfflineSpeakerDiarization(config = OfflineSpeakerDiarizationConfig(
        segmentation = OfflineSpeakerSegmentationModelConfig(
            pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(
                model = File(directory, "model.int8.onnx").path), numThreads = 2),
        embedding = SpeakerEmbeddingExtractorConfig(model = File(directory, "camp.onnx").path, numThreads = 2),
        clustering = FastClusteringConfig(numClusters = -1, threshold = threshold, computeConfidence = true)
    ))
    try {
        check(engine.sampleRate() == 16000)
        val results = engine.process(waveform)
        context.ensureActive()
        return results.sortedBy { it.start }.map {
            ClusterTurn((it.start * 1000).toLong(), (it.end * 1000).toLong(), it.speaker, it.confidence)
        }
    } finally {
        engine.release()
    }
}

// Re-cluster once only if the first pass exceeds the three supported labels.
// Require at least two speakers and a larger total attributed duration.
internal suspend fun List<ClusterTurn>.adaptiveTurns(
    id: Long, durationMs: Long, retry: suspend () -> List<ClusterTurn>
): List<SpeakerTurn> {
    val initial = toTurns(id, durationMs)
    if (asSequence().filter { it.end - it.start >= 250 && it.label >= 0 }.map { it.label }.distinct().take(4).count() <= 3)
        return initial
    val merged = try {
        retry().toTurns(id, durationMs)
    } catch (cancel: kotlinx.coroutines.CancellationException) {
        throw cancel
    } catch (_: Exception) {
        return initial
    }
    fun List<SpeakerTurn>.attributed() = filter { it.speaker != 0 }.sumOf { it.endMs - it.startMs }
    if (merged.filter { it.speaker != 0 }.map { it.speaker }.distinct().size < 2) return initial
    return if (merged.attributed() > initial.attributed()) merged else initial
}

internal fun List<ClusterTurn>.toTurns(id: Long, durationMs: Long): List<SpeakerTurn> {
    val ids = mutableMapOf<Int, Int>()
    val single = all { it.label == first().label }
    return mapNotNull {
        val start = it.start.coerceAtLeast(0)
        val end = it.end.coerceAtMost(durationMs)
        if (end <= start) return@mapNotNull null
        val who = if (it.label >= 0 && (single && it.confidence == -2f || it.confidence >= .25f) && end-start >= 250)
            ids.getOrPut(it.label) { ids.size + 1 } else 0
        SpeakerTurn(id, start, end, if (who <= 3) who else 0)
    }.also { if (it.isEmpty()) throw InsufficientSpeech() }
}
