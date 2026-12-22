package com.example.recordingmvp

import com.k2fsa.sherpa.onnx.*
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class InsufficientSpeech : IllegalStateException()

internal suspend fun separate(directory: File, audio: File, id: Long, durationMs: Long): List<SpeakerTurn> {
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
    val context = currentCoroutineContext()
    context.ensureActive()
    val engine = OfflineSpeakerDiarization(config = OfflineSpeakerDiarizationConfig(
        segmentation = OfflineSpeakerSegmentationModelConfig(
            pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(
                model = File(directory, "model.int8.onnx").path), numThreads = 2),
        embedding = SpeakerEmbeddingExtractorConfig(model = File(directory, "camp.onnx").path, numThreads = 2),
        clustering = FastClusteringConfig(numClusters = -1, threshold = .45f, computeConfidence = true)
    ))
    try {
        check(engine.sampleRate() == 16000)
        val results = engine.process(waveform)
        context.ensureActive()
        val ids = mutableMapOf<Int, Int>()
        val singleCluster = results.isNotEmpty() && results.all { it.speaker == results.first().speaker }
        return results.sortedBy { it.start }.mapNotNull { segment ->
            val start = (segment.start * 1000).toLong().coerceAtLeast(0)
            val end = (segment.end * 1000).toLong().coerceAtMost(durationMs)
            if (end <= start) return@mapNotNull null
            // A single cluster has no comparison score (-2), not a negative match.
            val single = segment.confidence == -2f && singleCluster
            val who = if (segment.speaker >= 0 && (single || segment.confidence >= .25f) && end - start >= 250)
                ids.getOrPut(segment.speaker) { ids.size + 1 } else 0
            SpeakerTurn(id, start, end, if (who <= 3) who else 0)
        }.also { if (it.isEmpty()) throw InsufficientSpeech() }
    } finally {
        engine.release()
    }
}
