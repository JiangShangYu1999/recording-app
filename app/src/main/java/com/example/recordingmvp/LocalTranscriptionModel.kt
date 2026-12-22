package com.example.recordingmvp

import java.io.File
import java.io.IOException
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

internal sealed interface ModelState {
    data object Checking : ModelState
    data object Missing : ModelState
    data class Downloading(val bytes: Long, val total: Long?) : ModelState
    data object Installing : ModelState
    data object Ready : ModelState
    data class Failed(val message: String) : ModelState
}

internal class LocalTranscriptionModel(filesDir: File, private val scope: CoroutineScope, val speakers: Boolean = false) {
    private val models = File(filesDir, "models")
    val directory = File(models, if (speakers) "speakers-v1" else "sense-voice-int8")
    private val mutableState = MutableStateFlow<ModelState>(ModelState.Checking)
    val state = mutableState.asStateFlow()

    init {
        scope.launch {
            val ready = if (speakers) hasSpeakerFiles(directory) else hasModelFiles(directory)
            mutableState.value = if (ready) ModelState.Ready else ModelState.Missing
        }
    }

    fun download() {
        val current = state.value
        if (current !is ModelState.Failed && current != ModelState.Missing) return
        if (!mutableState.compareAndSet(current, ModelState.Downloading(0, null))) return
        scope.launch {
            var stage: File? = null
            try {
                Files.createDirectories(models.toPath())
                stage = File(models, if (speakers) ".speakers-install" else ".sense-voice-install")
                clearModelStaging(stage)
                Files.createDirectory(stage.toPath())
                val archive = File(stage, "download")
                val extracted = File(stage, "model").apply { check(mkdir()) }
                if (speakers) {
                    downloadArchive(archive, SEG_URL, SEG_SIZE, SEG_HASH)
                    downloadArchive(File(extracted, "camp.onnx"), CAMP_URL, CAMP_SIZE, CAMP_HASH, SEG_SIZE)
                    mutableState.value = ModelState.Installing
                    extractModelArchive(archive, extracted, speakers = true)
                } else {
                    downloadArchive(archive, ARCHIVE_URL, ARCHIVE_SIZE, ARCHIVE_SHA256)
                    mutableState.value = ModelState.Installing
                    extractModelArchive(archive, extracted)
                }
                val previous = File(stage, "previous")
                if (directory.exists()) Files.move(directory.toPath(), previous.toPath(), ATOMIC_MOVE)
                try {
                    Files.move(extracted.toPath(), directory.toPath(), ATOMIC_MOVE)
                } catch (error: Exception) {
                    if (previous.exists()) Files.move(previous.toPath(), directory.toPath(), ATOMIC_MOVE)
                    throw error
                }
                mutableState.value = ModelState.Ready
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: ModelArchiveMismatch) {
                mutableState.value = ModelState.Failed("模型文件校验失败，请重新下载。")
            } catch (_: Exception) {
                mutableState.value = ModelState.Failed(
                    if (state.value == ModelState.Installing) "模型安装失败，请检查剩余空间后重试。"
                    else "下载失败，请检查网络或手机存储空间后重试。"
                )
            } finally {
                stage?.let { temporary ->
                    runCatching { clearModelStaging(temporary) }
                }
            }
        }
    }

    private suspend fun downloadArchive(file: File, url: String, size: Long, hash: String, offset: Long = 0) {
        val connection = openModelConnection(url)
        try {
            val responseSize = connection.contentLengthLong.takeIf { it > 0 }
            if (responseSize != null && responseSize != size) throw ModelArchiveMismatch()
            val digest = MessageDigest.getInstance("SHA-256")
            var received = 0L
            var nextUpdate = 0L
            connection.inputStream.use { input ->
                file.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        received += count
                        if (received > size) throw ModelArchiveMismatch()
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        if (received >= nextUpdate) {
                            mutableState.value = ModelState.Downloading(offset + received,
                                if (speakers) SEG_SIZE + CAMP_SIZE else responseSize)
                            nextUpdate = received + 256 * 1024
                        }
                    }
                }
            }
            verifyModelDownload(received, digest.digest(), size, hash)
        } finally {
            connection.disconnect()
        }
    }

    private fun openModelConnection(source: String): HttpsURLConnection {
        var url = URL(source)
        repeat(5) {
            check(url.protocol == "https" && url.host in MODEL_HOSTS && url.userInfo == null)
            val connection = (url.openConnection() as HttpsURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("Accept-Encoding", "identity")
            }
            try {
                val status = connection.responseCode
                if (status == 200) return connection
                if (status !in setOf(301, 302, 303, 307, 308)) throw IOException("Model server response")
                url = URL(url, connection.getHeaderField("Location") ?: throw IOException("Missing redirect"))
            } catch (error: Exception) {
                connection.disconnect()
                throw error
            }
            connection.disconnect()
        }
        throw IOException("Too many redirects")
    }

    companion object {
        internal const val ARCHIVE_FOLDER = "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17"
        private const val ARCHIVE_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/$ARCHIVE_FOLDER.tar.bz2"
        private const val ARCHIVE_SIZE = 163_002_883L
        private const val ARCHIVE_SHA256 = "7d1efa2138a65b0b488df37f8b89e3d91a60676e416f515b952358d83dfd347e"
        private val MODEL_HOSTS = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")
    }
}

private fun clearModelStaging(directory: File) {
    val path = directory.toPath()
    if (!Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
    Files.walk(path).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }
}

internal class ModelArchiveMismatch : IOException()

internal fun verifyModelDownload(bytes: Long, digest: ByteArray, expectedBytes: Long, expectedSha256: String) {
    if (bytes != expectedBytes || digest.joinToString("") { "%02x".format(it) } != expectedSha256) {
        throw ModelArchiveMismatch()
    }
}

private const val RELEASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download"
private const val SEG_FOLDER = "sherpa-onnx-pyannote-segmentation-3-0"
private const val SEG_URL = "$RELEASE/speaker-segmentation-models/$SEG_FOLDER.tar.bz2"
private const val SEG_SIZE = 6958444L
private const val SEG_HASH = "24615ee884c897d9d2ba09bb4d30da6bb1b15e685065962db5b02e76e4996488"
private const val CAMP_URL = "$RELEASE/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx"
private const val CAMP_SIZE = 28281139L
private const val CAMP_HASH = "e6af4d4c444f3dab01d991bb9b7d5af98eb979e329f6c8880a19d5553561ed25"
private val requiredModelFiles = setOf("model.int8.onnx", "tokens.txt", "LICENSE")

internal fun hasSpeakerFiles(directory: File) = File(directory, "camp.onnx").length() == CAMP_SIZE &&
    File(directory, "model.int8.onnx").length() == 1540506L && File(directory, "LICENSE").isFile

internal fun hasModelFiles(directory: File) = requiredModelFiles.all { name ->
    val file = File(directory, name)
    file.isFile && file.canRead() && file.length() > 0
}

internal fun extractModelArchive(archive: File, destination: File, speakers: Boolean = false) {
    val folder = if (speakers) SEG_FOLDER else LocalTranscriptionModel.ARCHIVE_FOLDER
    val written = mutableSetOf<String>()
    archive.inputStream().buffered().use { input ->
        TarArchiveInputStream(BZip2CompressorInputStream(input)).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                val path = entry.name.removePrefix("./")
                check(!path.startsWith('/') && '\\' !in path && ':' !in path && ".." !in path.split('/'))
                val name = path.removePrefix("$folder/")
                if (name !in requiredModelFiles && name != "README.md") continue
                val limit = if (name == "model.int8.onnx") 260L * 1024 * 1024 else 1024L * 1024
                check(entry.isFile && entry.size in 1..limit && written.add(name))
                File(destination, name).outputStream().buffered().use { output ->
                    check(tar.copyTo(output) == entry.size)
                }
            }
        }
    }
    check(if (speakers) hasSpeakerFiles(destination) else hasModelFiles(destination))
}
