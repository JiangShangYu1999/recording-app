package com.example.recordingmvp

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserGtcrnModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserModelConfig
import kotlinx.coroutines.CancellationException

internal const val DEFAULT_TRANSCRIPT_DENOISE = true

internal fun openDenoiser(assets: AssetManager) = OfflineSpeechDenoiser(
    assets, OfflineSpeechDenoiserConfig(model = OfflineSpeechDenoiserModelConfig(
        gtcrn = OfflineSpeechDenoiserGtcrnModelConfig(model = "models/gtcrn_simple.onnx"),
        numThreads = 2
    ))
)

internal inline fun <T> tryDenoise(action: () -> T): T? = try {
    action()
} catch (cancel: CancellationException) {
    throw cancel
} catch (_: LinkageError) {
    null
} catch (_: Exception) {
    null
}

// GTCRN can drop an incomplete final frame. Pad beyond the speech and crop only the added tail.
internal fun enhanceSpeech(samples: FloatArray, engine: OfflineSpeechDenoiser?): FloatArray {
    if (engine == null) return reduceRumble(samples)
    return tryDenoise {
        val out = engine.run(samples.copyOf(samples.size + 512), 16000)
        check(out.sampleRate == 16000 && out.samples.size >= samples.size)
        out.samples.copyOf(samples.size).also { audio ->
            check(audio.all { it.isFinite() } && audio.any { it != 0f })
        }
    } ?: reduceRumble(samples)
}

// Two cascaded first-order 80 Hz high-pass sections at 16 kHz, applied only to ASR input.
internal fun reduceRumble(samples: FloatArray): FloatArray {
    var previous = 0f
    var first = 0f
    var second = 0f
    return FloatArray(samples.size) { index ->
        val old = first
        first = .969f * (first + samples[index] - previous)
        previous = samples[index]
        second = .969f * (second + first - old)
        second.coerceIn(-1f, 1f)
    }
}

internal fun SpeakerDetail.preferenceFor(start: Long, end: Long): String {
    val who = turns.speakerAt(start, end)
    if (who == 0) return "NORMAL"
    if (turns.any { it.speaker != who && it.startMs < end && it.endMs > start }) return "NORMAL"
    return matches.firstOrNull { it.match.speaker == who && it.match.matchSource != "CANDIDATE" }
        ?.preference ?: "NORMAL"
}
