package com.example.recordingmvp

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.media.*
import android.os.*
import java.io.File
import kotlinx.coroutines.*

const val MIC_CLOSED = "麦克风权限已关闭，请在系统设置中允许后重试。"

fun microphoneFailure(file: File? = null) = Session(
    Stage.Failed, message = MIC_CLOSED, permissionIssue = true, file = file?.takeIf { it.isFile }
)

interface AudioRecorder {
    fun start(file: File)
    fun peak(): Int
    fun pause()
    fun resume()
    fun stop()
    fun release()
}

@Suppress("DEPRECATION")
private class M4aRecorder(context: Context, interrupt: (String) -> Unit) : AudioRecorder {
    private val media = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
    private val callback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
            if (configs.any { it.isClientSilenced }) interrupt("麦克风暂时被占用，请稍后继续")
        }
    }
    init {
        media.registerAudioRecordingCallback(context.mainExecutor, callback)
        media.setOnErrorListener { _, _, _ -> interrupt("录音中断，请结束并保存") }
    }
    override fun start(file: File) = with(media) {
        setAudioSource(MediaRecorder.AudioSource.MIC)
        setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        setAudioSamplingRate(44100)
        setAudioEncodingBitRate(128000)
        setOutputFile(file)
        prepare()
        start()
    }
    override fun peak() = try { media.maxAmplitude } catch (_: RuntimeException) { -1 }
    override fun pause() = media.pause()
    override fun resume() = media.resume()
    override fun stop() = media.stop()
    override fun release() {
        try { media.unregisterAudioRecordingCallback(callback) } finally { media.release() }
    }
}

class MicService : Service() {
    private val store get() = application as RecordingServiceBridge
    private var state: Session
        get() = store.session.value
        set(value) { store.session.value = value }
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var stopping = false
    private var recorder: AudioRecorder? = null
    private var since = 0L
    private var accumulated = 0L
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setOnAudioFocusChangeListener { if (it < 0) pause("录音已中断，其他应用结束使用后可继续") }.build()
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>) {
            if (removed.any { it.isSource }) pause("输入设备已断开，请检查麦克风后继续")
        }
    }
    private fun notification(label: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .putExtra("showRecorder", true), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, "mic").setSmallIcon(R.drawable.mic)
            .setContentTitle(label).setContentText("点按返回录音页").setOngoing(true).setContentIntent(open).build()
    }
    private fun updateNotification(label: String) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) return
        try {
            notifications.notify(1, notification(label))
        } catch (error: RuntimeException) {
            android.util.Log.w("MicService", "Notification update failed", error)
        }
    }

    private fun micDenied() = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
        android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun unavailable(): String? = when {
        filesDir.lowSpace() -> "存储空间不足"
        audio.mode == AudioManager.MODE_IN_CALL || audio.mode == AudioManager.MODE_IN_COMMUNICATION -> "通话结束后可继续"
        audio.isMicrophoneMute || audio.getDevices(AudioManager.GET_DEVICES_INPUTS).isEmpty() -> "没有可用的麦克风"
        audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> "麦克风暂时不可用"
        else -> null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (stopping) return START_NOT_STICKY
        when (intent?.action) {
            "start" -> if (state.stage == Stage.Starting && recorder == null) begin()
            "pause" -> pause("")
            "resume" -> if (state.stage == Stage.Paused && recorder != null) {
                val reason = try { unavailable() } catch (_: SecurityException) {
                    finishRecording(true)
                    return START_NOT_STICKY
                }
                if (reason != null) state = state.copy(message = reason, lowSpace = filesDir.lowSpace())
                else try {
                    recorder!!.resume()
                    recorder?.peak()
                    since = SystemClock.elapsedRealtime()
                    state = state.copy(stage = Stage.Recording, message = "", lowSpace = false)
                    updateNotification("录音中")
                } catch (error: Exception) { finishRecording(error is SecurityException) }
            }
            "stop" -> finishRecording()
        }
        return START_NOT_STICKY
    }

    private fun begin() {
        val file = File(filesDir, "${System.currentTimeMillis()}.m4a")
        var reason: String? = null
        try {
            notifications.createNotificationChannel(NotificationChannel("mic", "录音状态", NotificationManager.IMPORTANCE_LOW))
            val preparing = notification("正在准备录音")
            if (Build.VERSION.SDK_INT >= 30) startForeground(1, preparing, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(1, preparing)
            reason = unavailable()
            check(reason == null && !file.exists())
            recorder = M4aRecorder(this, ::pause)
            recorder!!.start(file)
        } catch (error: Exception) {
            val pending = file.takeIf { recorder != null && it.isFile }
            state = if (error is SecurityException || micDenied()) microphoneFailure(pending)
                else Session(Stage.Failed, file = pending, message = reason ?: "无法开始录音，请检查麦克风权限或使用情况", lowSpace = filesDir.lowSpace())
            stopSelf()
            return
        }
        since = SystemClock.elapsedRealtime()
        accumulated = 0
        state = Session(Stage.Recording, file = file)
        updateNotification("录音中")
        audio.registerAudioDeviceCallback(devices, null)
        scope.launch {
            while (isActive && !stopping) {
                delay(125)
                if (stopping) break
                if (state.stage == Stage.Recording) {
                    state = state.copy(elapsed = elapsed(), levels = sampleLevels(state.levels, recorder?.peak() ?: -1))
                    if (micDenied()) finishRecording(true)
                    else if (filesDir.lowSpace()) pause("存储空间不足，请先清理空间")
                    else if (audio.isMicrophoneMute || audio.mode in AudioManager.MODE_IN_CALL..AudioManager.MODE_IN_COMMUNICATION) pause("麦克风暂时不可用，请稍后继续")
                }
            }
        }
    }
    private fun elapsed() = accumulated + SystemClock.elapsedRealtime() - since

    private fun pause(reason: String) {
        if (stopping || state.stage != Stage.Recording) return
        try {
            recorder!!.pause()
            accumulated = elapsed()
            state = state.copy(stage = Stage.Paused, levels = emptyList(), elapsed = accumulated, message = reason, lowSpace = filesDir.lowSpace())
            audio.abandonAudioFocusRequest(focus)
            updateNotification("已暂停")
        } catch (error: Exception) { finishRecording(error is SecurityException) }
    }

    private fun finishRecording(permissionLost: Boolean = false) {
        if (stopping || (state.stage != Stage.Recording && state.stage != Stage.Paused)) return
        val active = recorder ?: return
        val file = state.file ?: return
        stopping = true
        recorder = null
        state = Session(Stage.Finalizing, file = file)
        updateNotification("正在保存")
        audio.abandonAudioFocusRequest(focus)
        scope.launch {
            val error = withContext(Dispatchers.IO) {
                val stopError = runCatching { active.stop() }.exceptionOrNull()
                val releaseError = runCatching { active.release() }.exceptionOrNull()
                if (releaseError is SecurityException) releaseError else stopError ?: releaseError
            }
            val denied = permissionLost || error is SecurityException || micDenied()
            if (error == null && !denied) store.finalizeFile(file) { stopSelf() }
            else {
                state = if (denied) microphoneFailure(file)
                    else Session(Stage.Failed, message = "未能正常结束录音，请重试保存", file = file, lowSpace = filesDir.lowSpace())
                stopSelf()
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        audio.unregisterAudioDeviceCallback(devices)
        audio.abandonAudioFocusRequest(focus)
        runCatching { recorder?.release() }
        if (state.stage == Stage.Recording || state.stage == Stage.Paused) store.scan()
        super.onDestroy()
    }
    override fun onBind(intent: Intent?) = null
}

