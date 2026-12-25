package com.example.recordingmvp

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs

internal class LocalSpeechTranscriber(
    private val modelDirectory: File,
    private val assets: android.content.res.AssetManager
) : SpeechTranscriber {
    override suspend fun transcribe(request: TranscriptionRequest): TranscriptionOutcome = withContext(Dispatchers.IO) {
        val unavailable = TranscriptionOutcome.Failure(TranscriptionError.ENGINE_UNAVAILABLE, retryable = true)
        if (!hasModelFiles(modelDirectory)) return@withContext unavailable
        val audio = File(request.path)
        if (!audio.isFile || !audio.canRead()) {
            return@withContext TranscriptionOutcome.Failure(TranscriptionError.AUDIO_UNAVAILABLE, retryable = false)
        }
        val recognizer = try {
            OfflineRecognizer(config = OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    senseVoice = OfflineSenseVoiceModelConfig(
                        model = File(modelDirectory, "model.int8.onnx").path, language = request.language.code
                    ),
                    tokens = File(modelDirectory, "tokens.txt").path,
                    numThreads = 2
                )
            ))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: LinkageError) {
            return@withContext unavailable
        } catch (_: Exception) {
            return@withContext unavailable
        }
        var denoiser: com.k2fsa.sherpa.onnx.OfflineSpeechDenoiser? = null
        try {
            if (request.reduceNoise) denoiser = tryDenoise { openDenoiser(assets) }
            val segments = mutableListOf<TranscriptionSegmentDraft>()
            decodeAudio(audio) { samples, startMs, endMs ->
                ensureActive()
                val stream = recognizer.createStream()
                val result = try {
                    val input = if (request.reduceNoise) enhanceSpeech(samples, denoiser) else samples
                    ensureActive()
                    stream.acceptWaveform(input, ASR_RATE)
                    recognizer.decode(stream)
                    ensureActive()
                    recognizer.getResult(stream)
                } finally {
                    stream.release()
                }
                val text = result.text.trim()
                val words = alignWords(text, result.tokens, result.timestamps, startMs, endMs)
                segments.appendSpeech(startMs, endMs, text, words.encodeTimes())
            }
            TranscriptionOutcome.Success(segments)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: IOException) {
            TranscriptionOutcome.Failure(TranscriptionError.AUDIO_UNAVAILABLE, retryable = false)
        } catch (_: LinkageError) {
            unavailable
        } catch (_: Exception) {
            TranscriptionOutcome.Failure(TranscriptionError.TRANSCRIPTION_FAILED, retryable = true)
        } finally {
            try { denoiser?.release() } finally { recognizer.release() }
        }
    }
}

internal suspend fun decodeAudio(file: File, consume: suspend (FloatArray, Long, Long) -> Unit) {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(file.path)
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: throw IOException("Audio track missing")
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val mime = requireNotNull(format.getString(MediaFormat.KEY_MIME))
        format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        val codec = MediaCodec.createDecoderByType(mime)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            readDecodedAudio(extractor, codec, consume)
        } finally {
            codec.release()
        }
    } finally {
        extractor.release()
    }
}

private suspend fun readDecodedAudio(
    extractor: MediaExtractor,
    codec: MediaCodec,
    consume: suspend (FloatArray, Long, Long) -> Unit
) {
    val info = MediaCodec.BufferInfo()
    var inputEnded = false
    var pcm: PcmChunks? = null
    var idlePolls = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        if (!inputEnded) {
            val slot = codec.dequeueInputBuffer(10_000)
            if (slot >= 0) {
                val buffer = requireNotNull(codec.getInputBuffer(slot)).apply { clear() }
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) {
                    inputEnded = true
                    codec.queueInputBuffer(slot, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                } else {
                    codec.queueInputBuffer(slot, 0, size, extractor.sampleTime.coerceAtLeast(0), 0)
                    extractor.advance()
                }
                idlePolls = 0
            }
        }
        when (val slot = codec.dequeueOutputBuffer(info, 10_000)) {
            MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                pcm?.flush()
                pcm = PcmChunks(codec.outputFormat, consume)
                idlePolls = 0
            }
            MediaCodec.INFO_TRY_AGAIN_LATER -> if (++idlePolls >= 500) throw IOException("Audio decoder stalled")
            else -> if (slot >= 0) {
                idlePolls = 0
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val buffer = requireNotNull(codec.getOutputBuffer(slot)).apply {
                            clear()
                            limit(info.offset + info.size)
                            position(info.offset)
                            order(ByteOrder.nativeOrder())
                        }
                        val chunks = pcm ?: PcmChunks(codec.outputFormat, consume).also { pcm = it }
                        chunks.add(buffer, info.presentationTimeUs)
                    }
                } finally {
                    codec.releaseOutputBuffer(slot, false)
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        }
    }
    pcm?.flush()
}

private const val ASR_RATE = 16_000

private class PcmChunks(format: MediaFormat, private val consume: suspend (FloatArray, Long, Long) -> Unit) {
    private val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE).also { require(it in 8_000..192_000) }
    private val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).also { require(it in 1..8) }
    private val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING))
        format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
    private val floating = encoding == AudioFormat.ENCODING_PCM_FLOAT
    private val block = FloatArray(rate * 12)
    private var count = 0
    private var firstLoud = -1
    private var lastLoud = -1
    private var startUs = 0L

    suspend fun add(buffer: ByteBuffer, packetUs: Long) {
        require(floating || encoding == AudioFormat.ENCODING_PCM_16BIT)
        val frameBytes = channels * if (floating) 4 else 2
        val frames = buffer.remaining() / frameBytes
        for (index in 0 until frames) {
            if (count == 0) startUs = (packetUs + index * 1_000_000L / rate).coerceAtLeast(0)
            var mono = 0f
            repeat(channels) {
                mono += if (floating) buffer.float else buffer.short / 32768f
            }
            mono /= channels
            if (abs(mono) >= 0.008f) {
                if (firstLoud < 0) firstLoud = count
                lastLoud = count
            }
            block[count++] = mono
            if (count == block.size || (count >= rate * 2 && count - lastLoud >= rate / 2)) flush()
        }
    }

    suspend fun flush() {
        if (firstLoud >= 0) {
            val start = (firstLoud - rate / 10).coerceAtLeast(0)
            val end = (lastLoud + 1 + rate / 10).coerceAtMost(count)
            val startMs = startUs / 1000 + start * 1000L / rate
            val endMs = startUs / 1000 + end * 1000L / rate
            if (endMs > startMs) consume(resampleMono(block, start, end, rate), startMs, endMs)
        }
        count = 0
        firstLoud = -1
        lastLoud = -1
    }
}

internal fun resampleMono(samples: FloatArray, start: Int, end: Int, rate: Int): FloatArray {
    val length = ((end - start) * ASR_RATE.toLong() / rate).toInt().coerceAtLeast(1)
    return FloatArray(length) { index ->
        val point = start + index * rate.toDouble() / ASR_RATE
        val left = point.toInt().coerceAtMost(end - 1)
        val right = (left + 1).coerceAtMost(end - 1)
        samples[left] + (samples[right] - samples[left]) * (point - left).toFloat()
    }
}
