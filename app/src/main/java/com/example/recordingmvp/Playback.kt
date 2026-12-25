package com.example.recordingmvp

import android.content.*
import android.media.*
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import java.io.File

data class Playback(
    val duration: Long = 0,
    val position: Long = 0,
    val playing: Boolean = false,
    val error: String? = null
) {
    val step get() = if (duration < 300_000L) 3_000L else 15_000L
    val ready get() = duration > 0 && error == null
    fun seek(target: Long) = copy(position = target.coerceIn(0, duration.coerceAtLeast(0)))
    fun end() = copy(position = duration, playing = false)
}

fun preparedPlayback(duration: Long, exists: Boolean = true) = when {
    !exists -> Playback(error = "找不到这段录音，请检查文件后重试。")
    duration <= 0 -> Playback(error = "无法播放这段录音，请重试。")
    else -> Playback(duration)
}

// Removing an entry also detaches any late release callback from the deleted recording.
class PlaybackPositions {
    private val entries = mutableMapOf<Pair<Long, String>, PlaybackPosition>()

    fun forRecording(item: RecordingEntity) = entries.getOrPut(item.id to item.fileName) { PlaybackPosition() }

    fun remove(item: RecordingEntity) {
        entries.remove(item.id to item.fileName)
    }
}

class PlaybackPosition {
    private var millis = 0L

    fun save(state: Playback) {
        millis = if (state.ready && state.position in 1L until state.duration) state.position else 0L
    }

    fun restore(duration: Long): Playback {
        val prepared = preparedPlayback(duration)
        if (millis >= prepared.duration) millis = 0L
        return prepared.seek(millis)
    }
}

fun Stage.blocksPlayback() = this in listOf(Stage.RequestingPermission, Stage.Starting,
    Stage.Recording, Stage.Paused, Stage.Finalizing)

// Owned by the resumed detail destination. All callbacks run on the main thread.
class LocalPlayback(private val context: Context, private val position: PlaybackPosition) {
    var state by mutableStateOf(Playback())
        private set
    private var player: MediaPlayer? = null
    var speed by mutableFloatStateOf(1f)
        private set

    fun changeSpeed(value: Float) {
        if (state.playing) {
            val media = player ?: return
            try { media.playbackParams = media.playbackParams.setSpeed(value) }
            catch (_: IllegalArgumentException) { return }
            catch (_: IllegalStateException) { return }
        }
        speed = value
    }

    private var seeking = false
    private var output: Int? = null
    private var listening = false
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes).setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener { if (it < 0) pause() }.build()
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pause()
        }
    }

    fun prepare(item: RecordingEntity) {
        release()
        state = Playback()
        guard {
            val file = File(item.path)
            if (item !== demoRecording && (file.name != item.fileName || item.fileName != "${item.id}.m4a" ||
                !isRecordingFile(context.filesDir, file))) {
                state = preparedPlayback(0, exists = false)
                position.save(state)
                return@guard
            }
            val media = MediaPlayer()
            player = media
            media.setAudioAttributes(attributes)
            media.setOnPreparedListener {
                if (player === it) guard {
                    state = position.restore(it.duration.toLong())
                    if (!state.ready) release()
                    else if (state.position > 0) seek(state.position)
                }
            }
            media.setOnErrorListener { source, _, _ ->
                if (player === source) fail()
                true
            }
            media.setOnCompletionListener {
                if (player === it) {
                    state = state.end()
                    position.save(state)
                    seeking = false
                    audio.abandonAudioFocusRequest(focus)
                }
            }
            media.setOnSeekCompleteListener {
                if (player === it) {
                    seeking = false
                    rememberPosition(it)
                }
            }
            media.addOnRoutingChangedListener(AudioRouting.OnRoutingChangedListener { route ->
                if (player === media && state.playing) {
                    val next = route.routedDevice?.id
                    if (output != null && output != next) pause()
                    output = next
                }
            }, null)
            ContextCompat.registerReceiver(context, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED)
            listening = true
            if (item === demoRecording) context.assets.openFd("nature.wav").use {
                media.setDataSource(it.fileDescriptor, it.startOffset, it.length)
            } else media.setDataSource(file.path)
            media.prepareAsync()
        }
    }

    fun toggle() {
        val media = player ?: return
        if (!state.ready) return
        if (state.playing) return pause()
        guard {
            if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                release()
                state = Playback(error = "暂时无法播放，请稍后重试。")
                return@guard
            }
            if (state.position == state.duration) seek(0)
            output = null
            media.start()
            state = state.copy(playing = true)
            if (speed != 1f) changeSpeed(speed)
        }
    }

    private fun pause() {
        if (!state.playing) return
        guard {
            player?.pause()
            player?.let(::rememberPosition)
            state = state.copy(playing = false)
            audio.abandonAudioFocusRequest(focus)
        }
    }

    fun refresh() {
        val media = player ?: return
        if (state.playing && !seeking) guard { state = state.seek(media.currentPosition.toLong()) }
    }

    fun seek(target: Long) {
        val media = player ?: return
        if (!state.ready) return
        guard {
            state = state.seek(target)
            seeking = true
            media.seekTo(state.position, MediaPlayer.SEEK_CLOSEST)
        }
    }

    private fun rememberPosition(media: MediaPlayer) {
        if (!state.ready) return
        // A pending seek still reports the old clock. Keep the committed target instead.
        if (!seeking && state.position != state.duration) {
            val actual = runCatching { media.currentPosition.toLong() }.getOrNull()
            if (actual != null && actual >= 0) state = state.seek(actual)
        }
        position.save(state)
    }

    fun release() {
        val media = player ?: return
        runCatching { rememberPosition(media) }
        player = null
        seeking = false
        state = state.copy(playing = false)
        if (listening) {
            listening = false
            runCatching { context.unregisterReceiver(noisy) }
        }
        runCatching { audio.abandonAudioFocusRequest(focus) }
        runCatching { media.release() }
    }

    private fun guard(block: () -> Unit) {
        try { block() } catch (_: Exception) { runCatching { fail() } }
    }

    private fun fail() {
        state = preparedPlayback(0)
        runCatching { position.save(state) }
        runCatching { release() }
    }
}
