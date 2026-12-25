package com.example.recordingmvp

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal suspend fun speechRanges(assets: AssetManager, pcm: FloatArray, id: Long, duration: Long): List<SpeakerTurn> {
    val vad = Vad(assets, VadModelConfig(sileroVadModelConfig = SileroVadModelConfig(
        model = "models/silero_vad.onnx", threshold = .15f, minSpeechDuration = .2f,
        minSilenceDuration = .32f, windowSize = 512, maxSpeechDuration = 20f)))
    val ranges = mutableListOf<SpeakerTurn>()
    fun drain() {
        while (!vad.empty()) {
            val segment = vad.front()
            val start = maxOf(segment.start / 16, ranges.lastOrNull()?.endMs ?: 0L)
            val end = minOf(duration, (segment.start + segment.samples.size) / 16)
            if (end > start) ranges.add(SpeakerTurn(id, start, end, 0))
            vad.pop()
        }
    }
    try {
        val context = currentCoroutineContext()
        // Gain is for detection only. Embeddings and playback always use the original samples.
        var peak = 0f
        for (sample in pcm) peak = maxOf(peak, kotlin.math.abs(sample))
        val gain = if (peak > 0f) (1f / peak).coerceIn(1f, 8f) else 1f
        val frame = FloatArray(512)
        for (i in 0..pcm.size - frame.size step frame.size) {
            context.ensureActive()
            for (k in frame.indices) frame[k] = pcm[i + k] * gain
            vad.acceptWaveform(frame)
            drain()
        }
        vad.flush()
        drain()
        return ranges
    } finally { vad.release() }
}

internal suspend fun speechVectors(dir: File, pcm: FloatArray, ranges: List<SpeakerTurn>): List<VoiceSample> {
    val engine = SpeakerEmbeddingExtractor(config = SpeakerEmbeddingExtractorConfig(
        model = File(dir, "camp.onnx").path, numThreads = 2))
    val samples = mutableListOf<VoiceSample>()
    try {
        for (span in ranges) {
            val length = span.endMs - span.startMs
            if (length < 400) continue
            val count = maxOf(1L, (length + 1200) / 2400)
            for (index in 0 until count) {
                currentCoroutineContext().ensureActive()
                val start = span.startMs + length * index / count
                val end = span.startMs + length * (index + 1) / count
                val pad = maxOf(0, (2600 - (end - start)) / 2)
                val from = (maxOf(start - pad, span.startMs) * 16).toInt()
                val to = (minOf(end + pad, span.endMs) * 16).toInt()
                val vector = embedding(engine, pcm.copyOfRange(from, to)) ?: continue
                samples.add(VoiceSample(span.copy(startMs = start, endMs = end), vector))
            }
        }
        return samples
    } finally { engine.release() }
}

// An isolated sample can occupy the third slot before two other speakers have
// been separated. Recheck only such cases with independently supported groups.
internal fun checkFragments(samples: List<VoiceSample>, original: List<SpeakerTurn>): List<SpeakerTurn> {
    if (samples.size !in 6..128) return original
    val counts = original.groupBy { it.speaker }
    if (counts.size != 3 || counts.values.none { it.size == 1 && it[0].endMs - it[0].startMs < 3600 }) return original

    val seeds = clusterLabels(samples, .42f, forceLimit = false)
    val supported = samples.indices.groupBy { seeds[it] }.values
        .filter { it.size >= 2 }.sortedByDescending { it.size }.take(3)
    if (supported.size < 2) return original
    val centers = supported.map { members ->
        val sum = FloatArray(samples.first().values.size)
        for (i in members) for (k in sum.indices) sum[k] += samples[i].values[k]
        normalized(sum) ?: return original
    }
    val labels = samples.map { sample ->
        val scores = centers.map { center ->
            center.indices.sumOf { center[it].toDouble() * sample.values[it] }
        }
        val best = scores.indices.maxBy { scores[it] }
        // Do not force an unrelated short voice into an existing group.
        if (scores[best] < .25) return original
        best
    }
    val order = labels.distinct()
    return combineTurns(samples, labels.map { order.indexOf(it) + 1 })
}

// Average-link clustering over normalized CAM++ samples. No stored identity is used.
internal fun regroup(samples: List<VoiceSample>, threshold: Float): List<SpeakerTurn> {
    // Bound the similarity matrix on long recordings. Classify intervening windows
    // against the mean vectors of uniformly sampled anchors.
    if (samples.size > 128) {
        val anchors = List(128) { samples[it * (samples.size - 1) / 127] }
        val turns = clusterLabels(anchors, threshold)
        val groups = anchors.indices.groupBy { turns[it] }
        val centers = groups.mapValues { (_, indices) ->
            val sum = FloatArray(anchors.first().values.size)
            for (i in indices) for (k in sum.indices) sum[k] += anchors[i].values[k]
            normalized(sum) ?: anchors[indices.first()].values
        }
        val labels = samples.map { sample -> centers.maxBy { (_, center) ->
            center.indices.sumOf { center[it].toDouble() * sample.values[it] }
        }.key }
        return combineTurns(samples, labels)
    }
    return combineTurns(samples, clusterLabels(samples, threshold))
}

private fun clusterLabels(samples: List<VoiceSample>, threshold: Float, forceLimit: Boolean = true): List<Int> {
    val n = samples.size
    val sim = Array(n) { FloatArray(n) }
    val labels = IntArray(n) { it }
    val size = IntArray(n) { 1 }
    for (i in samples.indices) for (j in 0 until i) {
        val a = samples[i].values
        val b = samples[j].values
        var dot = 0f
        for (k in a.indices) dot += a[k] * b[k]
        sim[i][j] = dot
        sim[j][i] = dot
    }
    for (remaining in n downTo 2) {
        var best = -2f
        var keep = 0
        var drop = 0
        for (i in samples.indices) if (size[i] > 0) for (j in 0 until i) {
            if (size[j] > 0 && sim[i][j] > best) {
                best = sim[i][j]
                keep = j
                drop = i
            }
        }
        if ((!forceLimit || remaining <= 3) && best < threshold) break
        for (k in samples.indices) {
            if (labels[k] == drop) labels[k] = keep
            val value = (sim[keep][k] * size[keep] + sim[drop][k] * size[drop]) / (size[keep] + size[drop])
            sim[keep][k] = value
            sim[k][keep] = value
        }
        size[keep] += size[drop]
        size[drop] = 0
    }
    val ids = labels.distinct()
    return labels.map { ids.indexOf(it) + 1 }
}

private fun combineTurns(samples: List<VoiceSample>, labels: List<Int>): List<SpeakerTurn> {
    val turns = mutableListOf<SpeakerTurn>()
    for ((i, sample) in samples.withIndex()) {
        val turn = sample.turn.copy(speaker = labels[i])
        val last = turns.lastOrNull()
        if (last != null && last.speaker == turn.speaker && last.endMs == turn.startMs)
            turns[turns.lastIndex] = last.copy(endMs = turn.endMs)
        else turns.add(turn)
    }
    return turns
}

// Measure the union, not the sum: two simultaneous turns should not hide a missed passage.
internal fun coverage(turns: List<SpeakerTurn>): Long {
    var end = 0L
    var total = 0L
    for (turn in turns) {
        total += (turn.endMs - maxOf(end, turn.startMs)).coerceAtLeast(0)
        end = maxOf(end, turn.endMs)
    }
    return total
}

internal suspend fun recoverSpeech(assets: AssetManager, directory: File, pcm: FloatArray, id: Long,
                                   duration: Long, initial: List<SpeakerTurn>): List<SpeakerTurn> {
    // Keep well-covered conversations, especially where speakers overlap.
    val covered = coverage(initial.filter { it.speaker > 0 })
    if (duration < 12000 || covered * 4 >= duration * 3) return initial
    try {
        val ranges = speechRanges(assets, pcm, id, duration)
        val detected = coverage(ranges)
        if (detected < 8000 || detected - covered < 4000 || covered * 4 >= detected * 3) return initial
        val vectors = speechVectors(directory, pcm, ranges)
        if (vectors.size < 3) return initial
        val result = checkFragments(vectors, regroup(vectors, .4f))
        if (coverage(result) <= covered) return initial
        val labels = result.groupBy { it.speaker }.values.count { coverage(it) >= 2000 }
        if (labels < 2 && initial.filter { it.speaker > 0 }.groupBy { it.speaker }.values.count { coverage(it) >= 2000 } >= 2)
            return initial
        return result
    } catch (cancel: kotlinx.coroutines.CancellationException) {
        throw cancel
    } catch (_: Exception) {
        return initial
    } catch (_: LinkageError) {
        return initial
    }
}
